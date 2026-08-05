// SPDX-License-Identifier: Apache-2.0
package com.tcpproxy.it;

import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import com.tcpproxy.common.config.ClientConfig;
import com.tcpproxy.common.config.ServerConfig;
import com.tcpproxy.common.tls.MtlsFiles;
import com.tcpproxy.common.tls.PemSupport;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.List;

/**
 * Shared helpers for the end-to-end tests: resolves the test PKI, builds server/client configs on
 * ephemeral ports, and provides tiny local upstreams (an HTTP echo server and a raw TCP echo server).
 */
final class IntegrationSupport {

    private IntegrationSupport() {
    }

    // ---- PKI ------------------------------------------------------------------------

    static Path pki(String name) {
        try {
            return Path.of(IntegrationSupport.class.getClassLoader().getResource("pki/" + name).toURI());
        } catch (Exception e) {
            throw new IllegalStateException("Missing test PKI resource: pki/" + name, e);
        }
    }

    static MtlsFiles serverMtls() {
        return new MtlsFiles(pki("ca.crt").toString(), pki("server.crt").toString(), pki("server.key").toString());
    }

    static MtlsFiles clientMtls() {
        return new MtlsFiles(pki("ca.crt").toString(), pki("client.crt").toString(), pki("client.key").toString());
    }

    /** An SSLContext that trusts the test CA (for the public HTTPS edge; no client cert needed). */
    static SSLContext edgeTrustContext() {
        try {
            List<X509Certificate> ca = PemSupport.readCertificates(pki("ca.crt"));
            KeyStore trust = KeyStore.getInstance("PKCS12");
            trust.load(null, null);
            for (int i = 0; i < ca.size(); i++) {
                trust.setCertificateEntry("ca-" + i, ca.get(i));
            }
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(trust);
            SSLContext ctx = SSLContext.getInstance("TLSv1.3");
            ctx.init(null, tmf.getTrustManagers(), null);
            return ctx;
        } catch (Exception e) {
            throw new IllegalStateException("Failed building edge trust context", e);
        }
    }

    // ---- Configs --------------------------------------------------------------------

    static ServerConfig serverConfig(Path storageDir) {
        return new ServerConfig(
                new ServerConfig.Tunnel("127.0.0.1", 0, serverMtls()),
                new ServerConfig.Http("127.0.0.1", 0,
                        new ServerConfig.Tls(pki("edge-bundle.pem").toString()),
                        List.of("http1", "http2"), "localhost"),
                new ServerConfig.Tcp("127.0.0.1", "24000-24999"),
                new ServerConfig.Heartbeat(1_000, 10_000),
                new ServerConfig.Storage(storageDir.toString()),
                new ServerConfig.Observability(storageDir.toString(), false,
                        new ServerConfig.Actuator(true, "127.0.0.1", 0)));
    }

    static ClientConfig clientConfig(String clientId, int tunnelPort, List<ClientConfig.ServiceConfig> services) {
        return new ClientConfig(
                new ClientConfig.Node(clientId,
                        new ClientConfig.ServerRef("localhost", tunnelPort, clientMtls()),
                        new ClientConfig.Heartbeat(1_000)),
                services);
    }

    static ClientConfig.ServiceConfig httpService(String name, int localPort, String hostOverride) {
        return new ClientConfig.ServiceConfig(name, "http", localPort, hostOverride, List.of());
    }

    static ClientConfig.ServiceConfig tcpService(String name, int localPort) {
        return new ClientConfig.ServiceConfig(name, "tcp", localPort, null, List.of());
    }

    // ---- Local upstreams ------------------------------------------------------------

    /** Starts an HTTP upstream that echoes request path and selected headers. Caller stops it. */
    static HttpServer startHttpEcho() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String body = "path=" + exchange.getRequestURI()
                    + "\nhost=" + exchange.getRequestHeaders().getFirst("Host")
                    + "\nxff=" + exchange.getRequestHeaders().getFirst("X-Forwarded-For")
                    + "\nxfhost=" + exchange.getRequestHeaders().getFirst("X-Forwarded-Host")
                    + "\nxfproto=" + exchange.getRequestHeaders().getFirst("X-Forwarded-Proto")
                    + "\nuuid=" + exchange.getRequestHeaders().getFirst("X-Tunnel-Uuid") + "\n";
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        return server;
    }

    /** Starts a raw TCP echo server on an ephemeral port; returns it for lifecycle control. */
    static TcpEcho startTcpEcho() throws IOException {
        return new TcpEcho();
    }

    /** Starts an HTTP upstream with a caller-supplied handler (for streaming/SSE scenarios). */
    static HttpServer startStreamingServer(HttpHandler handler) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        // A small pool so handlers that sleep between events don't starve each other.
        server.setExecutor(java.util.concurrent.Executors.newFixedThreadPool(4));
        server.createContext("/", handler);
        server.start();
        return server;
    }

    /**
     * An SSE (text/event-stream) handler that emits {@code count} events with {@code gapMillis}
     * between each, flushing after every event, then closes the stream.
     */
    static HttpHandler sseHandler(int count, long gapMillis) {
        return exchange -> {
            exchange.getRequestBody().readAllBytes(); // drain any request body (POST → SSE)
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.getResponseHeaders().set("Cache-Control", "no-cache");
            exchange.sendResponseHeaders(200, 0); // 0 => chunked/streamed
            try (OutputStream out = exchange.getResponseBody()) {
                for (int i = 1; i <= count; i++) {
                    out.write(("id: " + i + "\nevent: message\ndata: event-" + i + "\n\n")
                            .getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    sleepQuietly(gapMillis);
                }
            }
        };
    }

    /** Streams {@code totalBytes} of filler in {@code chunkBytes} pieces (exercises flow control). */
    static HttpHandler largeStreamHandler(int totalBytes, int chunkBytes) {
        return exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().set("Content-Type", "application/octet-stream");
            exchange.sendResponseHeaders(200, 0);
            byte[] chunk = new byte[chunkBytes];
            java.util.Arrays.fill(chunk, (byte) 'x');
            try (OutputStream out = exchange.getResponseBody()) {
                int written = 0;
                while (written < totalBytes) {
                    int n = Math.min(chunkBytes, totalBytes - written);
                    out.write(chunk, 0, n);
                    written += n;
                }
                out.flush();
            }
        };
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Minimal single-threaded-per-connection TCP echo server. */
    static final class TcpEcho implements AutoCloseable {
        private final ServerSocket serverSocket;
        private volatile boolean running = true;

        TcpEcho() throws IOException {
            serverSocket = new ServerSocket();
            serverSocket.bind(new InetSocketAddress("127.0.0.1", 0));
            Thread.ofVirtual().name("tcp-echo-accept").start(this::acceptLoop);
        }

        int port() {
            return serverSocket.getLocalPort();
        }

        private void acceptLoop() {
            while (running) {
                try {
                    Socket socket = serverSocket.accept();
                    Thread.ofVirtual().start(() -> echo(socket));
                } catch (IOException e) {
                    return; // socket closed
                }
            }
        }

        private void echo(Socket socket) {
            try (socket) {
                byte[] buffer = new byte[8192];
                int n;
                while ((n = socket.getInputStream().read(buffer)) != -1) {
                    socket.getOutputStream().write(buffer, 0, n);
                    socket.getOutputStream().flush();
                }
            } catch (IOException ignored) {
                // connection closed
            }
        }

        @Override
        public void close() throws IOException {
            running = false;
            serverSocket.close();
        }
    }
}