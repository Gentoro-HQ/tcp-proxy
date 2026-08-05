// SPDX-License-Identifier: Apache-2.0
package com.tcpproxy.server.tcp;

import com.tcpproxy.protocol.Frame;
import com.tcpproxy.server.session.ClientConnection;
import com.tcpproxy.server.session.Session;
import com.tcpproxy.server.session.StreamHandler;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Bridges the client → server half of a raw-TCP stream onto the public connection: bytes the
 * client returns are written straight to the external socket, and a client close tears the
 * public connection down. Replenishes the client's send window once bytes are flushed to the
 * public socket, giving the same end-to-end backpressure the HTTP path uses.
 */
public final class TcpBridge implements StreamHandler {

    private final Channel publicChannel;
    private final Session session;
    private final ClientConnection client;
    private final int streamId;
    private final AtomicBoolean upstreamClosed = new AtomicBoolean(false);

    public TcpBridge(Channel publicChannel, Session session, ClientConnection client, int streamId) {
        this.publicChannel = publicChannel;
        this.session = session;
        this.client = client;
        this.streamId = streamId;
    }

    /** True once the client (upstream) side closed, so the public handler won't echo a redundant close. */
    public boolean upstreamClosed() {
        return upstreamClosed.get();
    }

    @Override
    public void onData(byte[] data) {
        session.addBytesFromClient(data.length);
        publicChannel.writeAndFlush(Unpooled.wrappedBuffer(data))
                .addListener(f -> client.send(new Frame.WindowUpdate(streamId, data.length)));
    }

    @Override
    public void onClose() {
        upstreamClosed.set(true);
        publicChannel.close();
    }

    @Override
    public void onReset(String reason) {
        upstreamClosed.set(true);
        publicChannel.close();
    }
}