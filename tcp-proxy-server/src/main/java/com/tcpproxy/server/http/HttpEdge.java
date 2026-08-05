// SPDX-License-Identifier: Apache-2.0
package com.tcpproxy.server.http;

import com.tcpproxy.common.config.ServerConfig;
import com.tcpproxy.server.ServerContext;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http2.Http2FrameCodecBuilder;
import io.netty.handler.codec.http2.Http2MultiplexHandler;
import io.netty.handler.codec.http2.Http2StreamChannel;
import io.netty.handler.codec.http2.Http2StreamFrameToHttpObjectCodec;
import io.netty.handler.ssl.ApplicationProtocolNames;
import io.netty.handler.ssl.ApplicationProtocolNegotiationHandler;
import io.netty.handler.ssl.SslContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The public HTTP(S) edge. Terminates TLS, negotiates HTTP/1.1 vs HTTP/2 via ALPN, and hands both
 * to a common {@link HttpEdgeHandler} that streams responses. For HTTP/2 each request is a
 * multiplexed child channel translated to/from the HTTP object model, so streaming (SSE) works
 * per-stream. TLS is mandatory (a PEM bundle supplies the cert + key).
 */
public final class HttpEdge {

    private static final Logger log = LoggerFactory.getLogger(HttpEdge.class);

    private final EventLoopGroup bossGroup;
    private final EventLoopGroup workerGroup;
    private final ServerConfig.Http config;
    private final SslContext sslContext;
    private final ServerContext context;

    private Channel channel;

    public HttpEdge(EventLoopGroup bossGroup, EventLoopGroup workerGroup, ServerConfig.Http config,
                    SslContext sslContext, ServerContext context) {
        this.bossGroup = bossGroup;
        this.workerGroup = workerGroup;
        this.config = config;
        this.sslContext = sslContext;
        this.context = context;
    }

    public void start() throws InterruptedException {
        ServerBootstrap bootstrap = new ServerBootstrap()
                .group(bossGroup, workerGroup)
                .channel(NioServerSocketChannel.class)
                .childOption(ChannelOption.TCP_NODELAY, true) // flush streamed chunks promptly
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {
                        ch.pipeline().addLast(sslContext.newHandler(ch.alloc()));
                        ch.pipeline().addLast(new ProtocolNegotiator(context));
                    }
                });
        String host = config.bind() == null ? "0.0.0.0" : config.bind();
        channel = bootstrap.bind(host, config.port()).sync().channel();
        log.info("HTTP edge listening on {}:{} (http/1.1{})", host, boundPort(),
                config.http2Enabled() ? " + http/2" : "");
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

    /** Configures the per-connection pipeline once ALPN has selected a protocol. */
    private static final class ProtocolNegotiator extends ApplicationProtocolNegotiationHandler {

        private final ServerContext context;

        ProtocolNegotiator(ServerContext context) {
            super(ApplicationProtocolNames.HTTP_1_1);
            this.context = context;
        }

        @Override
        protected void configurePipeline(io.netty.channel.ChannelHandlerContext ctx, String protocol) {
            ChannelPipeline pipeline = ctx.pipeline();
            if (ApplicationProtocolNames.HTTP_2.equals(protocol)) {
                configureHttp2(pipeline);
            } else if (ApplicationProtocolNames.HTTP_1_1.equals(protocol)) {
                configureHttp1(pipeline);
            } else {
                throw new IllegalStateException("Unsupported ALPN protocol: " + protocol);
            }
        }

        private void configureHttp1(ChannelPipeline pipeline) {
            pipeline.addLast(new HttpServerCodec());
            pipeline.addLast(new HttpObjectAggregator(context.httpMaxContentLength()));
            pipeline.addLast(new HttpEdgeHandler(context));
        }

        private void configureHttp2(ChannelPipeline pipeline) {
            pipeline.addLast(Http2FrameCodecBuilder.forServer().build());
            pipeline.addLast(new Http2MultiplexHandler(new ChannelInitializer<Http2StreamChannel>() {
                @Override
                protected void initChannel(Http2StreamChannel ch) {
                    ch.pipeline().addLast(new Http2StreamFrameToHttpObjectCodec(true));
                    ch.pipeline().addLast(new HttpObjectAggregator(context.httpMaxContentLength()));
                    ch.pipeline().addLast(new HttpEdgeHandler(context));
                }
            }));
        }
    }
}