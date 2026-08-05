// SPDX-License-Identifier: Apache-2.0
package com.tcpproxy.server;

import com.tcpproxy.common.config.ServerConfig;
import com.tcpproxy.common.util.PortRange;
import com.tcpproxy.server.actuator.ActuatorServer;
import com.tcpproxy.server.http.HttpEdge;
import com.tcpproxy.server.protocol.FrameDecoder;
import com.tcpproxy.server.protocol.FrameEncoder;
import com.tcpproxy.server.session.PortAllocator;
import com.tcpproxy.server.session.SessionRegistry;
import com.tcpproxy.server.storage.StorageService;
import com.tcpproxy.server.tcp.TcpEdge;
import com.tcpproxy.server.tls.ServerTlsContexts;
import com.tcpproxy.server.tunnel.TunnelServerHandler;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.timeout.IdleStateHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Wires and runs the whole server: the mTLS tunnel listener, the public HTTP(S) edge, dynamic
 * raw-TCP listeners, the actuator endpoint, and the shared registry/storage/metrics. Ports may be
 * configured as {@code 0} to bind ephemerally (used by tests); the actual ports are then readable.
 */
public final class TunnelProxyServer {

    private static final Logger log = LoggerFactory.getLogger(TunnelProxyServer.class);
    private static final int MAX_HTTP_CONTENT = 16 * 1024 * 1024;

    private final ServerConfig config;

    private EventLoopGroup bossGroup;
    private EventLoopGroup workerGroup;
    private PrometheusMeterRegistry meters;
    private TcpEdge tcpEdge;
    private HttpEdge httpEdge;
    private ActuatorServer actuator;
    private Channel tunnelChannel;

    public TunnelProxyServer(ServerConfig config) {
        this.config = config;
    }

    public synchronized void start() throws InterruptedException {
        meters = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        StorageService storage = new StorageService(Path.of(config.storage().dir()));

        PortRange range = tcpRange();
        PortAllocator portAllocator = new PortAllocator(range);
        SessionRegistry registry = new SessionRegistry(storage, portAllocator);
        registerGauges(registry);

        bossGroup = new NioEventLoopGroup(1);
        workerGroup = new NioEventLoopGroup();

        String tcpBind = config.tcp() != null ? config.tcp().bind() : "0.0.0.0";
        tcpEdge = new TcpEdge(bossGroup, workerGroup, tcpBind, registry);

        long hbInterval = config.heartbeat() != null ? config.heartbeat().interval() : 15_000L;
        long hbTimeout = config.heartbeat() != null ? config.heartbeat().timeout() : 45_000L;

        ServerContext context = new ServerContext(registry, storage, meters, MAX_HTTP_CONTENT,
                true, 30_000L, hbInterval, hbTimeout);
        context.tcpEdge(tcpEdge);

        startTunnelListener(context, hbInterval, hbTimeout);
        startHttpEdge(context);
        startActuator(registry);

        log.info("tcp-proxy server started");
    }

    private void startTunnelListener(ServerContext context, long hbInterval, long hbTimeout)
            throws InterruptedException {
        SslContext ssl = ServerTlsContexts.tunnelServerContext(config.tunnel().mtls());
        ServerBootstrap bootstrap = new ServerBootstrap()
                .group(bossGroup, workerGroup)
                .channel(NioServerSocketChannel.class)
                .childOption(ChannelOption.TCP_NODELAY, true) // low-latency multiplexed frames
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {
                        ch.pipeline().addLast(ssl.newHandler(ch.alloc()));
                        // Reader-idle (timeout) closes a silent peer; writer-idle (interval) triggers a ping.
                        ch.pipeline().addLast(new IdleStateHandler(
                                hbTimeout, hbInterval, 0, TimeUnit.MILLISECONDS));
                        ch.pipeline().addLast(new FrameDecoder());
                        ch.pipeline().addLast(new FrameEncoder());
                        ch.pipeline().addLast(new TunnelServerHandler(context));
                    }
                });
        String host = config.tunnel().bind() == null ? "0.0.0.0" : config.tunnel().bind();
        tunnelChannel = bootstrap.bind(host, config.tunnel().port()).sync().channel();
        log.info("Tunnel (mTLS) listening on {}:{}", host, boundTunnelPort());
    }

    private void startHttpEdge(ServerContext context) throws InterruptedException {
        if (config.http() == null || config.http().tls() == null) {
            log.info("No http edge configured; skipping");
            return;
        }
        SslContext ssl = ServerTlsContexts.httpEdgeContext(config.http());
        httpEdge = new HttpEdge(bossGroup, workerGroup, config.http(), ssl, context);
        httpEdge.start();
    }

    private void startActuator(SessionRegistry registry) throws InterruptedException {
        ServerConfig.Observability obs = config.observability();
        if (obs == null || obs.actuator() == null || !obs.actuator().enabled()) {
            log.info("Actuator disabled");
            return;
        }
        Map<String, Object> info = Map.of(
                "name", "tcp-proxy-server",
                "version", getClass().getPackage().getImplementationVersion() == null
                        ? "dev" : getClass().getPackage().getImplementationVersion());
        actuator = new ActuatorServer(bossGroup, workerGroup, obs.actuator(), registry, meters, info);
        actuator.start();
    }

    private void registerGauges(SessionRegistry registry) {
        Gauge.builder("tcpproxy.clients.active", registry, SessionRegistry::clientCount).register(meters);
        Gauge.builder("tcpproxy.sessions.active", registry, SessionRegistry::sessionCount).register(meters);
        Gauge.builder("tcpproxy.tcp.ports.used", registry, SessionRegistry::portsInUse).register(meters);
    }

    private PortRange tcpRange() {
        if (config.tcp() != null && config.tcp().portRange() != null) {
            return PortRange.parse(config.tcp().portRange());
        }
        return new PortRange(20_000, 20_999);
    }

    public int boundTunnelPort() {
        return ((InetSocketAddress) tunnelChannel.localAddress()).getPort();
    }

    public int boundHttpPort() {
        return httpEdge == null ? -1 : httpEdge.boundPort();
    }

    public int boundActuatorPort() {
        return actuator == null ? -1 : actuator.boundPort();
    }

    public synchronized void stop() {
        if (httpEdge != null) {
            httpEdge.stop();
        }
        if (actuator != null) {
            actuator.stop();
        }
        if (tcpEdge != null) {
            tcpEdge.shutdown();
        }
        if (tunnelChannel != null) {
            tunnelChannel.close();
        }
        if (bossGroup != null) {
            bossGroup.shutdownGracefully();
        }
        if (workerGroup != null) {
            workerGroup.shutdownGracefully();
        }
        if (meters != null) {
            meters.close();
        }
        log.info("tcp-proxy server stopped");
    }
}