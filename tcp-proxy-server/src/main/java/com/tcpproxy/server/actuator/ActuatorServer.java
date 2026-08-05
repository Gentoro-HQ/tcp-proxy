// SPDX-License-Identifier: Apache-2.0
package com.tcpproxy.server.actuator;

import com.tcpproxy.common.config.ServerConfig;
import com.tcpproxy.server.session.SessionRegistry;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;

/**
 * A lightweight, hand-rolled actuator-style HTTP server (no Spring). Bound to a private management
 * interface, it exposes {@code /actuator/*} so operators can watch active sessions and scrape metrics.
 */
public final class ActuatorServer {

    private static final Logger log = LoggerFactory.getLogger(ActuatorServer.class);

    private final EventLoopGroup bossGroup;
    private final EventLoopGroup workerGroup;
    private final ServerConfig.Actuator config;
    private final SessionRegistry registry;
    private final PrometheusMeterRegistry prometheus;
    private final Map<String, Object> info;

    private Channel channel;

    public ActuatorServer(EventLoopGroup bossGroup, EventLoopGroup workerGroup, ServerConfig.Actuator config,
                          SessionRegistry registry, PrometheusMeterRegistry prometheus, Map<String, Object> info) {
        this.bossGroup = bossGroup;
        this.workerGroup = workerGroup;
        this.config = config;
        this.registry = registry;
        this.prometheus = prometheus;
        this.info = info;
    }

    public void start() throws InterruptedException {
        ServerBootstrap bootstrap = new ServerBootstrap()
                .group(bossGroup, workerGroup)
                .channel(NioServerSocketChannel.class)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {
                        ch.pipeline().addLast(new HttpServerCodec());
                        ch.pipeline().addLast(new HttpObjectAggregator(1 << 20));
                        ch.pipeline().addLast(new ActuatorHandler(registry, prometheus, info));
                    }
                });
        String host = config.bind() == null ? "127.0.0.1" : config.bind();
        channel = bootstrap.bind(host, config.port()).sync().channel();
        log.info("Actuator listening on {}:{} (/actuator/health|sessions|metrics|info)", host, config.port());
    }

    /** The port actually bound (useful when the config requested an ephemeral port). */
    public int boundPort() {
        return ((java.net.InetSocketAddress) channel.localAddress()).getPort();
    }

    public void stop() {
        if (channel != null) {
            channel.close();
        }
    }
}