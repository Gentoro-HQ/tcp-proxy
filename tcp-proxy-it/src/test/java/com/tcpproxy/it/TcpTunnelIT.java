// SPDX-License-Identifier: Apache-2.0
package com.tcpproxy.it;

import com.tcpproxy.client.TunnelClient;
import com.tcpproxy.common.config.ClientConfig;
import com.tcpproxy.server.TunnelProxyServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * End-to-end raw-TCP tunnelling: the server auto-assigns a public port for a tcp service, and bytes
 * are relayed verbatim to the local upstream. Also verifies sticky ids — the same uuid and public
 * port are restored after the client reconnects.
 */
class TcpTunnelIT {

    @TempDir
    Path storageDir;
    @TempDir
    Path clientDir;

    private IntegrationSupport.TcpEcho echo;
    private TunnelProxyServer server;

    @BeforeEach
    void setUp() throws Exception {
        echo = IntegrationSupport.startTcpEcho();
        server = new TunnelProxyServer(IntegrationSupport.serverConfig(storageDir));
        server.start();
    }

    @AfterEach
    void tearDown() throws IOException {
        if (server != null) {
            server.stop();
        }
        if (echo != null) {
            echo.close();
        }
    }

    @Test
    void relaysBytesThroughAutoAssignedPort() throws Exception {
        try (TunnelClient client = startClient("client-tcp")) {
            TunnelClient.Registration registration = client.registrations().get("Echo");
            assertThat(registration.publicPort()).as("auto-assigned public port").isNotNull();

            String echoed = roundTrip(registration.publicPort(), "hello over raw tcp");
            assertThat(echoed).isEqualTo("hello over raw tcp");
        }
    }

    @Test
    void restoresStickyUuidAndPortAfterReconnect() throws Exception {
        String uuid;
        int port;
        try (TunnelClient first = startClient("sticky-client")) {
            TunnelClient.Registration registration = first.registrations().get("Echo");
            uuid = registration.uuid();
            port = registration.publicPort();
            assertThat(roundTrip(port, "first")).isEqualTo("first");
        }

        // Wait for the server to fully tear the first client down (so its port frees up).
        awaitClientsZero();

        try (TunnelClient second = startClient("sticky-client")) {
            TunnelClient.Registration registration = second.registrations().get("Echo");
            assertThat(registration.uuid()).as("sticky uuid").isEqualTo(uuid);
            assertThat(registration.publicPort()).as("sticky port").isEqualTo(port);
            assertThat(roundTrip(port, "again")).isEqualTo("again");
        }
    }

    private TunnelClient startClient(String clientId) throws InterruptedException {
        ClientConfig config = IntegrationSupport.clientConfig(clientId, server.boundTunnelPort(),
                List.of(IntegrationSupport.tcpService("Echo", echo.port())));
        TunnelClient client = new TunnelClient(config, clientDir.resolve(clientId + "-correlations.yaml"));
        client.start();
        assertThat(client.awaitRegistered(Duration.ofSeconds(10))).isTrue();
        return client;
    }

    private String roundTrip(int publicPort, String message) throws IOException {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", publicPort), 5_000);
            byte[] payload = message.getBytes(StandardCharsets.UTF_8);
            socket.getOutputStream().write(payload);
            socket.getOutputStream().flush();

            byte[] response = new byte[payload.length];
            int read = 0;
            while (read < response.length) {
                int n = socket.getInputStream().read(response, read, response.length - read);
                if (n < 0) {
                    break;
                }
                read += n;
            }
            return new String(response, 0, read, StandardCharsets.UTF_8);
        }
    }

    private void awaitClientsZero() {
        HttpClient http = HttpClient.newHttpClient();
        URI health = URI.create("http://127.0.0.1:" + server.boundActuatorPort() + "/actuator/health");
        await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(100)).until(() -> {
            HttpResponse<String> response = http.send(
                    HttpRequest.newBuilder(health).build(), HttpResponse.BodyHandlers.ofString());
            return response.body().contains("\"clients\" : 0");
        });
    }
}