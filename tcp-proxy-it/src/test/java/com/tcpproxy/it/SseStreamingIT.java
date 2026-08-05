// SPDX-License-Identifier: Apache-2.0
package com.tcpproxy.it;

import com.sun.net.httpserver.HttpServer;
import com.tcpproxy.client.TunnelClient;
import com.tcpproxy.common.config.ClientConfig;
import com.tcpproxy.server.TunnelProxyServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end streaming tests — the critical MCP "Streamable HTTP + SSE" use case. Verifies that
 * Server-Sent Events are relayed to the public caller <em>incrementally</em> (observed with real
 * time gaps, not buffered-until-close), over both HTTP/1.1 and HTTP/2, for GET and POST, and that a
 * large streamed body is relayed intact under flow control without deadlock.
 */
class SseStreamingIT {

    @TempDir
    Path storageDir;
    @TempDir
    Path clientDir;

    private TunnelProxyServer server;
    private TunnelClient client;
    private HttpServer upstream;
    private int httpPort;
    private String uuid;

    @BeforeEach
    void setUp() throws Exception {
        server = new TunnelProxyServer(IntegrationSupport.serverConfig(storageDir));
        server.start();
        httpPort = server.boundHttpPort();
    }

    @AfterEach
    void tearDown() {
        if (client != null) {
            client.close();
        }
        if (server != null) {
            server.stop();
        }
        if (upstream != null) {
            upstream.stop(0);
        }
    }

    private void deploy(HttpServer up) throws InterruptedException {
        this.upstream = up;
        ClientConfig config = IntegrationSupport.clientConfig("sse-client", server.boundTunnelPort(),
                List.of(IntegrationSupport.httpService("Stream", up.getAddress().getPort(), null)));
        client = new TunnelClient(config, clientDir.resolve("correlations.yaml"));
        client.start();
        assertThat(client.awaitRegistered(Duration.ofSeconds(10))).isTrue();
        uuid = client.registrations().get("Stream").uuid();
    }

    @Test
    void sseStreamsIncrementallyOverHttp1() throws Exception {
        deploy(IntegrationSupport.startStreamingServer(IntegrationSupport.sseHandler(5, 200)));

        Result result = stream(HttpClient.Version.HTTP_1_1, "GET", null);

        assertThat(result.status).isEqualTo(200);
        assertThat(result.version).isEqualTo(HttpClient.Version.HTTP_1_1);
        assertThat(result.contentType).contains("text/event-stream");
        assertThat(result.body).contains("data: event-1").contains("data: event-5");
        // Buffered delivery would arrive in one burst (~0ms spread); streaming spans the event gaps.
        assertThat(result.spreadMillis)
                .as("events must arrive incrementally, not buffered")
                .isGreaterThanOrEqualTo(300);
    }

    @Test
    void sseStreamsIncrementallyOverHttp2() throws Exception {
        deploy(IntegrationSupport.startStreamingServer(IntegrationSupport.sseHandler(5, 200)));

        Result result = stream(HttpClient.Version.HTTP_2, "GET", null);

        assertThat(result.status).isEqualTo(200);
        assertThat(result.version).isEqualTo(HttpClient.Version.HTTP_2);
        assertThat(result.contentType).contains("text/event-stream");
        assertThat(result.body).contains("data: event-1").contains("data: event-5");
        assertThat(result.spreadMillis)
                .as("events must arrive incrementally over h2")
                .isGreaterThanOrEqualTo(300);
    }

    @Test
    void postThatReturnsSseStreamsIncrementally() throws Exception {
        // Mirrors MCP: client POSTs a JSON-RPC message, server replies with an event stream.
        deploy(IntegrationSupport.startStreamingServer(IntegrationSupport.sseHandler(4, 200)));

        Result result = stream(HttpClient.Version.HTTP_1_1, "POST",
                "{\"jsonrpc\":\"2.0\",\"method\":\"ping\",\"id\":1}");

        assertThat(result.status).isEqualTo(200);
        assertThat(result.contentType).contains("text/event-stream");
        assertThat(result.body).contains("data: event-1").contains("data: event-4");
        assertThat(result.spreadMillis).isGreaterThanOrEqualTo(300);
    }

    @Test
    void largeStreamedBodyIsRelayedIntactUnderFlowControl() throws Exception {
        int total = 4 * 1024 * 1024; // 16x the 256 KiB stream window → many WINDOW_UPDATE cycles
        deploy(IntegrationSupport.startStreamingServer(IntegrationSupport.largeStreamHandler(total, 32 * 1024)));

        HttpClient http = HttpClient.newBuilder()
                .sslContext(IntegrationSupport.edgeTrustContext())
                .version(HttpClient.Version.HTTP_1_1)
                .build();
        HttpResponse<byte[]> response = http.send(
                HttpRequest.newBuilder(URI.create("https://localhost:" + httpPort + "/" + uuid + "/big"))
                        .timeout(Duration.ofSeconds(20))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofByteArray());

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).hasSize(total);
        // spot-check integrity
        assertThat(response.body()[0]).isEqualTo((byte) 'x');
        assertThat(response.body()[total - 1]).isEqualTo((byte) 'x');
    }

    // ---- streaming request helper ---------------------------------------------------

    private Result stream(HttpClient.Version version, String method, String body) throws Exception {
        HttpClient http = HttpClient.newBuilder()
                .sslContext(IntegrationSupport.edgeTrustContext())
                .version(version)
                .connectTimeout(Duration.ofSeconds(5))
                .build();

        HttpRequest.Builder builder = HttpRequest.newBuilder(
                        URI.create("https://localhost:" + httpPort + "/" + uuid + "/mcp"))
                .timeout(Duration.ofSeconds(15))
                .header("Accept", "text/event-stream");
        HttpRequest request = "POST".equals(method)
                ? builder.header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body)).build()
                : builder.GET().build();

        HttpResponse<Flow.Publisher<List<ByteBuffer>>> response =
                http.send(request, HttpResponse.BodyHandlers.ofPublisher());

        Collector collector = new Collector();
        response.body().subscribe(collector);
        collector.done.get(15, TimeUnit.SECONDS);

        return new Result(
                response.statusCode(),
                response.version(),
                response.headers().firstValue("content-type").orElse(""),
                collector.text(),
                collector.spreadMillis());
    }

    private record Result(int status, HttpClient.Version version, String contentType,
                          String body, long spreadMillis) {
    }

    /** Subscribes to the streamed body, recording the arrival time of each chunk. */
    private static final class Collector implements Flow.Subscriber<List<ByteBuffer>> {
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        private final List<Long> chunkNanos = Collections.synchronizedList(new ArrayList<>());
        private final CompletableFuture<Void> done = new CompletableFuture<>();

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(List<ByteBuffer> items) {
            for (ByteBuffer item : items) {
                byte[] bytes = new byte[item.remaining()];
                item.get(bytes);
                synchronized (buffer) {
                    buffer.writeBytes(bytes);
                }
            }
            chunkNanos.add(System.nanoTime());
        }

        @Override
        public void onError(Throwable throwable) {
            done.completeExceptionally(throwable);
        }

        @Override
        public void onComplete() {
            done.complete(null);
        }

        String text() {
            synchronized (buffer) {
                return buffer.toString(StandardCharsets.UTF_8);
            }
        }

        long spreadMillis() {
            synchronized (chunkNanos) {
                if (chunkNanos.size() < 2) {
                    return 0;
                }
                long first = chunkNanos.get(0);
                long last = chunkNanos.get(chunkNanos.size() - 1);
                return TimeUnit.NANOSECONDS.toMillis(last - first);
            }
        }
    }
}