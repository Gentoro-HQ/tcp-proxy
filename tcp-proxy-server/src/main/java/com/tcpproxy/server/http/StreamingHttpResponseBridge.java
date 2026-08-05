// SPDX-License-Identifier: Apache-2.0
package com.tcpproxy.server.http;

import com.tcpproxy.protocol.Frame;
import com.tcpproxy.server.session.ClientConnection;
import com.tcpproxy.server.session.Session;
import com.tcpproxy.server.session.StreamHandler;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpContent;
import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.DefaultLastHttpContent;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpObject;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseDecoder;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.handler.codec.http2.Http2StreamChannel;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.ReferenceCountUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;

/**
 * Streams a tunnelled HTTP response back to the public client <em>incrementally</em>. Bytes arriving
 * from the client are fed into a streaming {@link HttpResponseDecoder}; the response head is written
 * as soon as it is parsed and each body chunk is forwarded the moment it arrives — so Server-Sent
 * Events (e.g. MCP's Streamable HTTP transport) reach the caller in real time rather than being
 * buffered until the upstream closes.
 *
 * <p>Flow control: after each batch of bytes is handed to the public channel, the same number of
 * bytes is granted back to the client via {@code WINDOW_UPDATE}, so a slow public reader throttles
 * the upstream (via the client) instead of letting memory grow without bound.</p>
 *
 * <p>All callbacks are serialized on the tunnel event loop; {@code onTimeout} may fire from the
 * public event loop, so every entry point is synchronized.</p>
 */
public final class StreamingHttpResponseBridge implements StreamHandler {

    private static final Logger log = LoggerFactory.getLogger(StreamingHttpResponseBridge.class);

    private final Channel publicChannel;
    private final ClientConnection client;
    private final int streamId;
    private final Session session;
    private final boolean keepAlive;
    private final EmbeddedChannel decoder = new EmbeddedChannel(new HttpResponseDecoder());

    private boolean headWritten = false;
    private boolean finished = false;
    private boolean decoderReleased = false;
    private ChannelFuture lastWrite;
    private Runnable cancelTimeout = () -> { };

    public StreamingHttpResponseBridge(Channel publicChannel, ClientConnection client, int streamId,
                                       Session session, boolean keepAlive) {
        this.publicChannel = publicChannel;
        this.client = client;
        this.streamId = streamId;
        this.session = session;
        this.keepAlive = keepAlive;
    }

    /** Registers the TTFB-timeout canceller; runs it immediately if a head already went out. */
    public synchronized void setCancelTimeout(Runnable canceller) {
        this.cancelTimeout = canceller;
        if (headWritten || finished) {
            canceller.run();
        }
    }

    @Override
    public synchronized void onData(byte[] data) {
        if (finished) {
            return;
        }
        session.addBytesFromClient(data.length);
        ChannelFuture before = lastWrite;
        try {
            decoder.writeInbound(Unpooled.wrappedBuffer(data));
            drain();
        } catch (RuntimeException e) {
            fail("response decode failed: " + e.getMessage());
            return;
        }
        grantWindow(data.length, before);
    }

    @Override
    public synchronized void onClose() {
        if (finished) {
            return;
        }
        try {
            decoder.finish(); // fire EOF so a close-delimited body completes
            drain();
        } catch (RuntimeException ignored) {
            // fall through to completion handling
        }
        if (!headWritten) {
            fail("upstream closed before responding");
            return;
        }
        if (!finished) {
            // No terminating LastHttpContent was emitted; close the response out.
            lastWrite = publicChannel.writeAndFlush(new DefaultLastHttpContent(Unpooled.EMPTY_BUFFER));
            complete(lastWrite);
        }
    }

    @Override
    public synchronized void onReset(String reason) {
        if (finished) {
            return;
        }
        if (!headWritten) {
            fail("upstream stream reset: " + reason);
        } else {
            complete(null); // truncate: end the response and drop the connection
        }
    }

    /** Time-to-first-byte expired: only meaningful before the response head has been sent. */
    public synchronized void onTimeout() {
        if (finished || headWritten) {
            return;
        }
        log.debug("HTTP exchange for {} timed out before any response", session.uuid());
        client.send(new Frame.StreamReset(streamId, "edge time-to-first-byte timeout"));
        fail("upstream timed out");
    }

    // ---- internals ------------------------------------------------------------------

    private void drain() {
        HttpObject msg;
        while ((msg = (HttpObject) decoder.readInbound()) != null) {
            try {
                if (msg instanceof HttpResponse head && !headWritten) {
                    writeHead(head);
                }
                if (msg instanceof HttpContent content) {
                    writeContent(content);
                }
            } finally {
                ReferenceCountUtil.release(msg);
            }
        }
    }

    private void writeHead(HttpResponse head) {
        DefaultHttpResponse out = new DefaultHttpResponse(HttpVersion.HTTP_1_1, head.status());
        out.headers().set(head.headers());
        // Recompute framing for the public hop; preserve Content-Type (incl. text/event-stream).
        out.headers().remove(HttpHeaderNames.CONNECTION);
        out.headers().remove(HttpHeaderNames.KEEP_ALIVE);
        if (out.headers().contains(HttpHeaderNames.CONTENT_LENGTH)) {
            out.headers().remove(HttpHeaderNames.TRANSFER_ENCODING);
        } else {
            out.headers().remove(HttpHeaderNames.TRANSFER_ENCODING);
            HttpUtil.setTransferEncodingChunked(out, true); // stream to the public client; H2 codec strips this
        }
        HttpUtil.setKeepAlive(out, keepAlive);

        headWritten = true;
        cancelTimeout.run();
        lastWrite = publicChannel.writeAndFlush(out);
    }

    private void writeContent(HttpContent content) {
        boolean last = content instanceof LastHttpContent;
        byte[] bytes = ByteBufUtil.getBytes(content.content());
        HttpObject out = last
                ? new DefaultLastHttpContent(Unpooled.wrappedBuffer(bytes))
                : new DefaultHttpContent(Unpooled.wrappedBuffer(bytes));
        lastWrite = publicChannel.writeAndFlush(out);
        if (last) {
            complete(lastWrite);
        }
    }

    /** Grants {@code n} bytes back to the client once this batch has been flushed to the public side. */
    private void grantWindow(int n, ChannelFuture before) {
        if (lastWrite != null && lastWrite != before) {
            lastWrite.addListener(f -> client.send(new Frame.WindowUpdate(streamId, n)));
        } else {
            client.send(new Frame.WindowUpdate(streamId, n));
        }
    }

    private void complete(ChannelFuture lastWriteFuture) {
        if (finished) {
            return;
        }
        finished = true;
        client.removeStream(streamId);
        cancelTimeout.run();
        boolean close = !keepAlive || (publicChannel instanceof Http2StreamChannel);
        if (close) {
            if (lastWriteFuture != null) {
                lastWriteFuture.addListener(ChannelFutureListener.CLOSE);
            } else {
                publicChannel.close();
            }
        }
        releaseDecoder();
    }

    private void fail(String reason) {
        if (finished) {
            return;
        }
        // Only reachable before the head was written, so a full error response is safe.
        byte[] body = ("502 Bad Gateway: " + reason + "\n").getBytes(StandardCharsets.UTF_8);
        FullHttpResponse response = new DefaultFullHttpResponse(
                HttpVersion.HTTP_1_1, HttpResponseStatus.BAD_GATEWAY, Unpooled.wrappedBuffer(body));
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, "text/plain; charset=utf-8");
        HttpUtil.setContentLength(response, body.length);
        HttpUtil.setKeepAlive(response, false);

        finished = true;
        client.removeStream(streamId);
        cancelTimeout.run();
        publicChannel.writeAndFlush(response).addListener(ChannelFutureListener.CLOSE);
        releaseDecoder();
    }

    private void releaseDecoder() {
        if (!decoderReleased) {
            decoderReleased = true;
            try {
                decoder.finishAndReleaseAll();
            } catch (RuntimeException ignored) {
                // already finished
            }
        }
    }
}