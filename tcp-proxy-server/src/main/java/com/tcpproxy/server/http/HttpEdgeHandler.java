// SPDX-License-Identifier: Apache-2.0
package com.tcpproxy.server.http;

import com.tcpproxy.protocol.Frame;
import com.tcpproxy.server.ServerContext;
import com.tcpproxy.server.session.ClientConnection;
import com.tcpproxy.server.session.Session;
import com.tcpproxy.server.session.SessionRegistry;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.util.concurrent.ScheduledFuture;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * Terminates a public HTTP request, routes it over the tunnel to the owning client, and
 * <em>streams</em> the upstream response back via {@link StreamingHttpResponseBridge}. Works
 * identically for HTTP/1.1 and HTTP/2: the request is an aggregated {@link FullHttpRequest} and the
 * response is written as head + streamed chunks, which the H1 codec chunk-encodes and the H2
 * child channel frames as DATA — so SSE flows incrementally in both.
 */
public final class HttpEdgeHandler extends SimpleChannelInboundHandler<FullHttpRequest> {

    private static final Logger log = LoggerFactory.getLogger(HttpEdgeHandler.class);

    private final ServerContext context;

    public HttpEdgeHandler(ServerContext context) {
        this.context = context;
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest request) {
        String uri = request.uri();
        String path = uri;
        String query = null;
        int q = uri.indexOf('?');
        if (q >= 0) {
            path = uri.substring(0, q);
            query = uri.substring(q + 1);
        }

        String trimmed = path.startsWith("/") ? path.substring(1) : path;
        int slash = trimmed.indexOf('/');
        String uuid = slash < 0 ? trimmed : trimmed.substring(0, slash);
        String rest = slash < 0 ? "" : trimmed.substring(slash); // begins with '/'
        if (uuid.isEmpty()) {
            respondError(ctx, request, HttpResponseStatus.NOT_FOUND, "Missing /{uuid} prefix");
            return;
        }

        SessionRegistry.Binding binding = context.registry().byUuid(uuid);
        if (binding == null || !"http".equalsIgnoreCase(binding.session().kind())) {
            respondError(ctx, request, HttpResponseStatus.NOT_FOUND, "No http tunnel for uuid " + uuid);
            return;
        }

        Session session = binding.session();
        ClientConnection client = binding.client();
        String upstreamUri = (rest.isEmpty() ? "/" : rest) + (query != null ? "?" + query : "");
        String clientIp = remoteIp(ctx);
        boolean keepAlive = HttpUtil.isKeepAlive(request);

        byte[] requestBytes = HttpMessages.encodeUpstreamRequest(
                request, upstreamUri, session.hostOverride(), clientIp, context.edgeHttps(), uuid);

        int streamId = client.nextStreamId();
        StreamingHttpResponseBridge bridge =
                new StreamingHttpResponseBridge(ctx.channel(), client, streamId, session, keepAlive);
        client.registerStream(streamId, bridge);
        session.streamOpened();
        session.addBytesToClient(requestBytes.length);

        client.send(new Frame.StreamOpen(streamId, uuid, clientIp));
        client.send(new Frame.StreamData(streamId, requestBytes));
        client.send(new Frame.StreamClose(streamId)); // request fully sent (server → client half-close)

        // Time-to-first-byte guard: fires only if no response head arrives; long-lived SSE is unaffected.
        ScheduledFuture<?> timeout = ctx.executor().schedule(
                bridge::onTimeout, context.httpExchangeTimeoutMillis(), TimeUnit.MILLISECONDS);
        bridge.setCancelTimeout(() -> timeout.cancel(false));
    }

    private void respondError(ChannelHandlerContext ctx, FullHttpRequest request,
                              HttpResponseStatus status, String message) {
        byte[] body = (message + "\n").getBytes(StandardCharsets.UTF_8);
        FullHttpResponse response = new DefaultFullHttpResponse(
                HttpVersion.HTTP_1_1, status, Unpooled.wrappedBuffer(body));
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, "text/plain; charset=utf-8");
        HttpUtil.setContentLength(response, body.length);
        boolean keepAlive = HttpUtil.isKeepAlive(request);
        HttpUtil.setKeepAlive(response, keepAlive);
        ChannelFuture write = ctx.writeAndFlush(response);
        if (!keepAlive) {
            write.addListener(ChannelFutureListener.CLOSE);
        }
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        log.debug("HTTP edge error: {}", cause.toString());
        ctx.close();
    }

    private static String remoteIp(ChannelHandlerContext ctx) {
        if (ctx.channel().remoteAddress() instanceof InetSocketAddress addr) {
            return addr.getAddress().getHostAddress();
        }
        // On an HTTP/2 stream channel the remote address lives on the parent channel.
        if (ctx.channel().parent() != null
                && ctx.channel().parent().remoteAddress() instanceof InetSocketAddress parentAddr) {
            return parentAddr.getAddress().getHostAddress();
        }
        return "unknown";
    }
}