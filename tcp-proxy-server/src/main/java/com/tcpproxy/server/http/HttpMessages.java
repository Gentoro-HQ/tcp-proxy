// SPDX-License-Identifier: Apache-2.0
package com.tcpproxy.server.http;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpRequestEncoder;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;

/**
 * Rewrites a public HTTP request into the upstream HTTP/1.1 bytes carried over the tunnel: path and
 * Host rewrite, {@code X-Forwarded-*} injection, and a forced {@code Connection: close} so the
 * pure-byte client sees a clean EOF. The response travels the other way and is decoded incrementally
 * by {@link StreamingHttpResponseBridge}, so nothing here buffers a whole response.
 */
public final class HttpMessages {

    private HttpMessages() {
    }

    /**
     * Rewrites and serializes a public request into upstream HTTP/1.1 bytes.
     *
     * @param request      the aggregated public request (any protocol version)
     * @param upstreamUri  path + query with the {@code /{uuid}} prefix stripped
     * @param hostOverride service {@code host} config (overrides Host), or null to keep the original
     * @param clientIp     public caller IP, appended to {@code X-Forwarded-For}
     * @param https        whether the public edge is TLS (drives {@code X-Forwarded-Proto})
     * @param uuid         the target service uuid (echoed as {@code X-Tunnel-Uuid})
     */
    public static byte[] encodeUpstreamRequest(FullHttpRequest request, String upstreamUri,
                                               String hostOverride, String clientIp, boolean https, String uuid) {
        byte[] body = ByteBufUtil.getBytes(request.content());
        DefaultFullHttpRequest upstream = new DefaultFullHttpRequest(
                HttpVersion.HTTP_1_1, request.method(), upstreamUri, Unpooled.wrappedBuffer(body));
        upstream.headers().set(request.headers());

        // Strip synthetic HTTP/2 conversion headers so they never leak upstream.
        upstream.headers().remove("x-http2-stream-id");
        upstream.headers().remove("x-http2-scheme");

        String originalHost = request.headers().get(HttpHeaderNames.HOST);
        String upstreamHost = (hostOverride != null && !hostOverride.isBlank()) ? hostOverride : originalHost;
        if (upstreamHost != null) {
            upstream.headers().set(HttpHeaderNames.HOST, upstreamHost);
        }

        String existingXff = request.headers().get("X-Forwarded-For");
        upstream.headers().set("X-Forwarded-For",
                existingXff == null || existingXff.isBlank() ? clientIp : existingXff + ", " + clientIp);
        if (originalHost != null) {
            upstream.headers().set("X-Forwarded-Host", originalHost);
        }
        upstream.headers().set("X-Forwarded-Proto", https ? "https" : "http");
        upstream.headers().set("X-Tunnel-Uuid", uuid);

        // EOF-delimited exchange: force the upstream to close so the byte-pump client sees a clean end.
        upstream.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE);
        HttpUtil.setContentLength(upstream, body.length);
        HttpUtil.setTransferEncodingChunked(upstream, false);

        EmbeddedChannel encoder = new EmbeddedChannel(new HttpRequestEncoder());
        try {
            encoder.writeOutbound(upstream);
            ByteBuf aggregate = Unpooled.buffer();
            ByteBuf part;
            while ((part = encoder.readOutbound()) != null) {
                aggregate.writeBytes(part);
                part.release();
            }
            byte[] out = ByteBufUtil.getBytes(aggregate);
            aggregate.release();
            return out;
        } finally {
            encoder.finishAndReleaseAll();
        }
    }
}