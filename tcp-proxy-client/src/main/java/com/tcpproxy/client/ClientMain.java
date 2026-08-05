// SPDX-License-Identifier: Apache-2.0
package com.tcpproxy.client;

import com.tcpproxy.common.config.ClientConfig;
import com.tcpproxy.common.config.ConfigLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.bridge.SLF4JBridgeHandler;

import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;

/**
 * Entry point for the local tunnel client. Usage: {@code java -jar tcp-proxy-client.jar client.yaml}.
 */
public final class ClientMain {

    private static final Logger log = LoggerFactory.getLogger(ClientMain.class);

    private ClientMain() {
    }

    public static void main(String[] args) throws Exception {
        SLF4JBridgeHandler.removeHandlersForRootLogger();
        SLF4JBridgeHandler.install();

        if (args.length < 1) {
            System.err.println("Usage: tcp-proxy-client <config.yaml>");
            System.exit(2);
        }
        ClientConfig config = ConfigLoader.loadClient(Path.of(args[0]));
        TunnelClient client = new TunnelClient(config);
        client.start();
        log.info("tcp-proxy client started for {} service(s)", config.services().size());

        CountDownLatch shutdown = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            client.close();
            shutdown.countDown();
        }, "client-shutdown"));
        shutdown.await();
    }
}