// SPDX-License-Identifier: Apache-2.0
package com.tcpproxy.server.tcp;

import com.tcpproxy.protocol.Frame;
import com.tcpproxy.server.session.ClientConnection;
import com.tcpproxy.server.session.Session;
import com.tcpproxy.server.session.SessionRegistry;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;

/**
 * Per-connection handler for an auto-assigned public TCP port. Each external connection opens a
 * logical stream to the owning client and pumps bytes verbatim in both directions.
 */
public final class TcpPublicHandler extends ChannelInboundHandlerAdapter {

    private static final Logger log = LoggerFactory.getLogger(TcpPublicHandler.class);

    private final SessionRegistry registry;
    private final String uuid;

    private ClientConnection client;
    private Session session;
    private int streamId = -1;
    private TcpBridge bridge;

    public TcpPublicHandler(SessionRegistry registry, String uuid) {
        this.registry = registry;
        this.uuid = uuid;
    }

    @Override
    public void channelActive(ChannelHandlerContext ctx) {
        SessionRegistry.Binding binding = registry.byUuid(uuid);
        if (binding == null) {
            log.warn("Inbound TCP connection for unknown/closed uuid {}, closing", uuid);
            ctx.close();
            return;
        }
        this.client = binding.client();
        this.session = binding.session();
        this.streamId = client.nextStreamId();
        this.bridge = new TcpBridge(ctx.channel(), session, client, streamId);
        client.registerStream(streamId, bridge);
        session.streamOpened();

        String remoteIp = remoteIp(ctx);
        client.send(new Frame.StreamOpen(streamId, uuid, remoteIp));
        log.debug("Opened tcp stream {} for uuid {} from {}", streamId, uuid, remoteIp);
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
        ByteBuf buf = (ByteBuf) msg;
        try {
            if (client == null) {
                return;
            }
            byte[] bytes = ByteBufUtil.getBytes(buf);
            session.addBytesToClient(bytes.length);
            client.send(new Frame.StreamData(streamId, bytes));
        } finally {
            buf.release();
        }
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) {
        if (client != null && streamId >= 0) {
            client.removeStream(streamId);
            // Only notify the client if the close originated on the public side.
            if (bridge == null || !bridge.upstreamClosed()) {
                client.send(new Frame.StreamClose(streamId));
            }
        }
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        log.debug("TCP public connection error on uuid {}: {}", uuid, cause.toString());
        ctx.close();
    }

    private static String remoteIp(ChannelHandlerContext ctx) {
        if (ctx.channel().remoteAddress() instanceof InetSocketAddress addr) {
            return addr.getAddress().getHostAddress();
        }
        return "unknown";
    }
}