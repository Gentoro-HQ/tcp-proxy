// SPDX-License-Identifier: Apache-2.0
package com.tcpproxy.server;

import com.tcpproxy.common.config.ConfigLoader;
import com.tcpproxy.common.config.ServerConfig;
import io.netty.util.internal.logging.InternalLoggerFactory;
import io.netty.util.internal.logging.Slf4JLoggerFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.bridge.SLF4JBridgeHandler;

import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;

/**
 * Entry point for the public proxy server. Usage: {@code java -jar tcp-proxy-server.jar server.yaml}.
 */
public final class ServerMain {

    private static final Logger log = LoggerFactory.getLogger(ServerMain.class);

    private ServerMain() {
    }

    public static void main(String[] args) throws Exception {
        installLoggingBridges();

        if (args.length < 1) {
            System.err.println("Usage: tcp-proxy-server <config.yaml>");
            System.exit(2);
        }
        ServerConfig config = ConfigLoader.loadServer(Path.of(args[0]));
        TunnelProxyServer server = new TunnelProxyServer(config);
        server.start();

        CountDownLatch shutdown = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            log.info("Shutdown requested");
            server.stop();
            shutdown.countDown();
        }, "server-shutdown"));
        shutdown.await();
    }

    /** Routes JUL and Netty's internal logging through SLF4J so everything lands in Logback (§9.1). */
    private static void installLoggingBridges() {
        SLF4JBridgeHandler.removeHandlersForRootLogger();
        SLF4JBridgeHandler.install();
        InternalLoggerFactory.setDefaultFactory(Slf4JLoggerFactory.INSTANCE);
    }
}