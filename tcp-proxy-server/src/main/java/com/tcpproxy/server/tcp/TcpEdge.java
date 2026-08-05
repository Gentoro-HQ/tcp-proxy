// SPDX-License-Identifier: Apache-2.0
package com.tcpproxy.server.tcp;

import com.tcpproxy.server.session.SessionRegistry;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Manages the auto-assigned public TCP listeners — one bound port per tcp-kind {@code uuid}.
 * Binding happens at registration; unbinding on client disconnect or unregister.
 */
public final class TcpEdge {

    private static final Logger log = LoggerFactory.getLogger(TcpEdge.class);

    private final EventLoopGroup bossGroup;
    private final EventLoopGroup workerGroup;
    private final String bindHost;
    private final SessionRegistry registry;
    private final Map<String, Channel> boundByUuid = new ConcurrentHashMap<>();

    public TcpEdge(EventLoopGroup bossGroup, EventLoopGroup workerGroup, String bindHost, SessionRegistry registry) {
        this.bossGroup = bossGroup;
        this.workerGroup = workerGroup;
        this.bindHost = bindHost == null ? "0.0.0.0" : bindHost;
        this.registry = registry;
    }

    /** Binds a public listener on {@code port} that routes to the given service uuid. */
    public void bind(String uuid, int port) {
        ServerBootstrap bootstrap = new ServerBootstrap()
                .group(bossGroup, workerGroup)
                .channel(NioServerSocketChannel.class)
                .childOption(ChannelOption.TCP_NODELAY, true)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {
                        ch.pipeline().addLast(new TcpPublicHandler(registry, uuid));
                    }
                });
        try {
            Channel channel = bootstrap.bind(bindHost, port).sync().channel();
            boundByUuid.put(uuid, channel);
            log.info("Bound public TCP port {} -> uuid {}", port, uuid);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted binding TCP port " + port, e);
        }
    }

    /** Unbinds the listener for a uuid, if any. */
    public void unbind(String uuid) {
        Channel channel = boundByUuid.remove(uuid);
        if (channel != null) {
            channel.close();
            log.info("Unbound public TCP listener for uuid {}", uuid);
        }
    }

    public void shutdown() {
        boundByUuid.values().forEach(Channel::close);
        boundByUuid.clear();
    }
}