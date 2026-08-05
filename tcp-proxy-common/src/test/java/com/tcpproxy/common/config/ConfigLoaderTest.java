// SPDX-License-Identifier: Apache-2.0
package com.tcpproxy.common.config;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ConfigLoaderTest {

    @Test
    void loadsClientConfigMatchingTheRequirementShape() throws IOException {
        ClientConfig config = ConfigLoader.loadClient(copyResource("sample-client.yaml"));

        assertThat(config.client().id()).isEqualTo("aa:bb:cc:dd:ee:ff");
        assertThat(config.client().server().host()).isEqualTo("proxy.acme.com");
        assertThat(config.client().server().mtls().certPem()).isEqualTo("/etc/tcp-proxy/client-cert.pem");
        assertThat(config.client().heartbeat().interval()).isEqualTo(15000L);
        assertThat(config.services()).hasSize(2);

        ClientConfig.ServiceConfig http = config.services().get(0);
        assertThat(http.isHttp()).isTrue();
        assertThat(http.port()).isEqualTo(8080);
        assertThat(http.host()).isEqualTo("web.hostname.acme.com");
        assertThat(http.settingInt("connection-timeout", 0)).isEqualTo(10000);

        ClientConfig.ServiceConfig tcp = config.services().get(1);
        assertThat(tcp.isTcp()).isTrue();
        // Scalar 'true' is coerced to text and read back as a boolean.
        assertThat(tcp.settingBool("keep-alive", false)).isTrue();
    }

    @Test
    void loadsServerConfig() throws IOException {
        ServerConfig config = ConfigLoader.loadServer(copyResource("sample-server.yaml"));

        assertThat(config.tunnel().port()).isEqualTo(9443);
        assertThat(config.tunnel().mtls().trustStorePem()).isEqualTo("/etc/tcp-proxy/ca.pem");
        assertThat(config.http().http2Enabled()).isTrue();
        assertThat(config.tcp().portRange()).isEqualTo("20000-20999");
        assertThat(config.storage().dir()).isEqualTo("/var/lib/tcp-proxy");
        assertThat(config.observability().actuator().port()).isEqualTo(9000);
    }

    @Test
    void rejectsTcpServiceWithHostOverride(@org.junit.jupiter.api.io.TempDir Path dir) throws IOException {
        Path file = dir.resolve("bad.yaml");
        Files.writeString(file, """
                client:
                  server:
                    host: h
                    port: 1
                    mtls: { trustStorePem: a, certPem: b, keyPem: c }
                services:
                  - name: bad
                    kind: tcp
                    port: 10
                    host: nope.example.com
                """);
        assertThatThrownBy(() -> ConfigLoader.loadClient(file))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Host override is http-only");
    }

    private Path copyResource(String name) throws IOException {
        Path tmp = Files.createTempFile("cfg-", "-" + name);
        try (InputStream in = getClass().getClassLoader().getResourceAsStream(name)) {
            assertThat(in).as("resource %s", name).isNotNull();
            Files.copy(in, tmp, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
        return tmp;
    }
}