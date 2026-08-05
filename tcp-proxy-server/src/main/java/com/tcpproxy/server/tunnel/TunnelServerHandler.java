// SPDX-License-Identifier: Apache-2.0
package com.tcpproxy.server.tunnel;

import com.tcpproxy.protocol.Frame;
import com.tcpproxy.server.ServerContext;
import com.tcpproxy.server.session.ClientConnection;
import com.tcpproxy.server.session.Session;
import com.tcpproxy.server.session.SessionRegistry;
import com.tcpproxy.server.session.StreamHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.timeout.IdleState;
import io.netty.handler.timeout.IdleStateEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;

/**
 * Per-tunnel handler: processes control and stream frames from one connected client, drives
 * heartbeats, and routes client → server stream data to the matching {@link StreamHandler}.
 * A fresh instance is created per channel (it holds that channel's {@link ClientConnection}).
 */
public final class TunnelServerHandler extends SimpleChannelInboundHandler<Frame> {

    private static final Logger log = LoggerFactory.getLogger(TunnelServerHandler.class);
    private static final int PROTOCOL_VERSION = 1;

    private final ServerContext context;
    private ClientConnection client;

    public TunnelServerHandler(ServerContext context) {
        this.context = context;
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, Frame frame) {
        switch (frame) {
            case Frame.Hello hello -> onHello(ctx, hello);
            case Frame.Register register -> onRegister(ctx, register);
            case Frame.Unregister unregister -> onUnregister(unregister);
            case Frame.StreamData data -> dispatch(data.streamId(), h -> h.onData(data.data()));
            case Frame.StreamClose close -> dispatch(close.streamId(), StreamHandler::onClose);
            case Frame.StreamReset reset -> onReset(reset);
            case Frame.Ping ping -> ctx.writeAndFlush(new Frame.Pong(ping.nonce()));
            case Frame.Pong pong -> { /* liveness confirmed; the read-idle timer reset on receipt */ }
            case Frame.Goodbye goodbye -> {
                log.info("Client {} said goodbye: {}", clientId(), goodbye.reason());
                ctx.close();
            }
            default -> log.debug("Ignoring server-directed frame received from client: {}", frame.type());
        }
    }

    private void onHello(ChannelHandlerContext ctx, Frame.Hello hello) {
        if (hello.protocolVersion() != PROTOCOL_VERSION) {
            ctx.writeAndFlush(new Frame.HelloAck(false, "unsupported protocol version", System.currentTimeMillis()));
            ctx.close();
            return;
        }
        this.client = new ClientConnection(hello.clientId(), ctx.channel());
        context.registry().addClient(client);
        context.storage().appendEvent("client-connected", Map.of("clientId", hello.clientId()));
        ctx.writeAndFlush(new Frame.HelloAck(true, "welcome", System.currentTimeMillis()));
        log.info("Client connected: {} (capabilities={})", hello.clientId(), hello.capabilities());
    }

    private void onRegister(ChannelHandlerContext ctx, Frame.Register register) {
        if (client == null) {
            log.warn("REGISTER before HELLO; closing tunnel");
            ctx.close();
            return;
        }
        SessionRegistry.RegistrationResult result = context.registry().register(client, register);
        Session session = result.session();
        if (session.publicPort() != null) {
            try {
                context.tcpEdge().bind(session.uuid(), session.publicPort());
            } catch (RuntimeException e) {
                log.error("Failed binding public TCP port {} for {}: {}",
                        session.publicPort(), session.uuid(), e.toString());
                context.registry().unregister(client.clientId(), register.serviceName());
                ctx.close();
                return;
            }
        }
        ctx.writeAndFlush(new Frame.RegisterAck(
                register.serviceName(), session.uuid(), session.publicPort(), result.sticky()));
    }

    private void onUnregister(Frame.Unregister unregister) {
        if (client == null) {
            return;
        }
        Session removed = context.registry().unregister(client.clientId(), unregister.serviceName());
        if (removed != null && removed.publicPort() != null) {
            context.tcpEdge().unbind(removed.uuid());
        }
    }

    private void onReset(Frame.StreamReset reset) {
        if (client == null) {
            return;
        }
        StreamHandler handler = client.removeStream(reset.streamId());
        if (handler != null) {
            handler.onReset(reset.reason());
        }
    }

    private void dispatch(int streamId, java.util.function.Consumer<StreamHandler> action) {
        if (client == null) {
            return;
        }
        StreamHandler handler = client.stream(streamId);
        if (handler != null) {
            action.accept(handler);
        }
    }

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object evt) {
        if (evt instanceof IdleStateEvent idle) {
            if (idle.state() == IdleState.WRITER_IDLE) {
                // Nothing sent for a while: probe the client to keep the link warm.
                ctx.writeAndFlush(new Frame.Ping(System.nanoTime()));
            } else if (idle.state() == IdleState.READER_IDLE) {
                log.warn("No heartbeat from client {} within timeout; closing tunnel", clientId());
                ctx.close();
            }
        }
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) {
        if (client == null) {
            return;
        }
        List<Session> removed = context.registry().removeClient(client);
        for (Session session : removed) {
            if (session.publicPort() != null && context.tcpEdge() != null) {
                context.tcpEdge().unbind(session.uuid());
            }
        }
        client.failAllStreams("client tunnel closed");
        context.storage().appendEvent("client-disconnected", Map.of("clientId", client.clientId()));
        log.info("Client disconnected: {}", client.clientId());
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        log.debug("Tunnel error for client {}: {}", clientId(), cause.toString());
        ctx.close();
    }

    private String clientId() {
        return client == null ? "<unregistered>" : client.clientId();
    }
}