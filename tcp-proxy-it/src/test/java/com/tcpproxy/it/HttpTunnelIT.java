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

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end HTTP tunnelling: a public HTTPS request to {@code /{uuid}/...} is routed over the mTLS
 * tunnel to a local upstream, with path rewrite, Host override, and {@code X-Forwarded-*} injection.
 * Exercised over both HTTP/1.1 and HTTP/2.
 */
class HttpTunnelIT {

    @TempDir
    Path storageDir;
    @TempDir
    Path clientDir;

    private HttpServer upstream;
    private TunnelProxyServer server;
    private TunnelClient client;
    private String uuid;
    private int httpPort;

    @BeforeEach
    void setUp() throws Exception {
        upstream = IntegrationSupport.startHttpEcho();
        server = new TunnelProxyServer(IntegrationSupport.serverConfig(storageDir));
        server.start();
        httpPort = server.boundHttpPort();

        ClientConfig config = IntegrationSupport.clientConfig("client-http", server.boundTunnelPort(),
                List.of(IntegrationSupport.httpService("Http Service",
                        upstream.getAddress().getPort(), "override.example.com")));
        client = new TunnelClient(config, clientDir.resolve("correlations.yaml"));
        client.start();
        assertThat(client.awaitRegistered(Duration.ofSeconds(10))).isTrue();
        uuid = client.registrations().get("Http Service").uuid();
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

    @Test
    void routesHttp1RequestWithRewriteAndForwardedHeaders() throws Exception {
        HttpResponse<String> response = get(HttpClient.Version.HTTP_1_1, "/hello/world?q=1");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.version()).isEqualTo(HttpClient.Version.HTTP_1_1);
        String body = response.body();
        assertThat(body).contains("path=/hello/world?q=1");          // /{uuid} stripped, remainder forwarded
        assertThat(body).contains("host=override.example.com");      // Host override applied
        assertThat(body).contains("xff=127.0.0.1");                  // client IP propagated
        assertThat(body).contains("xfproto=https");                  // edge is TLS
        assertThat(body).contains("uuid=" + uuid);
    }

    @Test
    void routesHttp2Request() throws Exception {
        HttpResponse<String> response = get(HttpClient.Version.HTTP_2, "/over/h2");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.version()).isEqualTo(HttpClient.Version.HTTP_2);
        assertThat(response.body()).contains("path=/over/h2");
        assertThat(response.body()).contains("host=override.example.com");
    }

    @Test
    void returns404ForUnknownUuid() throws Exception {
        HttpResponse<String> response = getRaw(HttpClient.Version.HTTP_1_1, "/no-such-uuid/path");
        assertThat(response.statusCode()).isEqualTo(404);
    }

    @Test
    void actuatorListsTheActiveSession() throws Exception {
        HttpClient plain = HttpClient.newHttpClient();
        HttpResponse<String> sessions = plain.send(
                HttpRequest.newBuilder(URI.create(
                        "http://127.0.0.1:" + server.boundActuatorPort() + "/actuator/sessions")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(sessions.statusCode()).isEqualTo(200);
        assertThat(sessions.body()).contains(uuid).contains("Http Service").contains("\"kind\" : \"http\"");
    }

    private HttpResponse<String> get(HttpClient.Version version, String pathAndQuery) throws Exception {
        HttpResponse<String> response = getRaw(version, "/" + uuid + pathAndQuery);
        return response;
    }

    private HttpResponse<String> getRaw(HttpClient.Version version, String absolutePath) throws Exception {
        HttpClient http = HttpClient.newBuilder()
                .sslContext(IntegrationSupport.edgeTrustContext())
                .version(version)
                .connectTimeout(Duration.ofSeconds(5))
                .build();
        HttpRequest request = HttpRequest.newBuilder(
                        URI.create("https://localhost:" + httpPort + absolutePath))
                .timeout(Duration.ofSeconds(10))
                .GET()
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }
}