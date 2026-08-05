// SPDX-License-Identifier: Apache-2.0
package com.tcpproxy.common.config;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Loads and validates YAML configuration for both sides. Scalar settings such as
 * {@code value: true} are coerced to text, matching {@link ClientConfig.Setting}.
 */
public final class ConfigLoader {

    private static final ObjectMapper YAML = new YAMLMapper()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    private ConfigLoader() {
    }

    /** Loads {@code server.yaml}; the document's {@code server:} block maps to {@link ServerConfig}. */
    public static ServerConfig loadServer(Path file) {
        JsonNode root = readTree(file);
        JsonNode server = root.get("server");
        if (server == null || server.isNull()) {
            throw new IllegalArgumentException("Missing top-level 'server:' block in " + file);
        }
        ServerConfig config = convert(server, ServerConfig.class, file);
        validateServer(config, file);
        return config;
    }

    /** Loads {@code client.yaml}; the whole document maps to {@link ClientConfig}. */
    public static ClientConfig loadClient(Path file) {
        ClientConfig config = convert(readTree(file), ClientConfig.class, file);
        validateClient(config, file);
        return config;
    }

    private static JsonNode readTree(Path file) {
        try {
            if (!Files.isRegularFile(file)) {
                throw new IllegalArgumentException("Config file not found: " + file);
            }
            return YAML.readTree(Files.readAllBytes(file));
        } catch (IOException e) {
            throw new UncheckedIOException("Failed reading config: " + file, e);
        }
    }

    private static <T> T convert(JsonNode node, Class<T> type, Path file) {
        try {
            return YAML.treeToValue(node, type);
        } catch (IOException e) {
            throw new IllegalArgumentException("Invalid config in " + file + ": " + e.getMessage(), e);
        }
    }

    private static void validateServer(ServerConfig c, Path file) {
        require(c.tunnel() != null, file, "server.tunnel is required");
        require(c.tunnel().mtls() != null, file, "server.tunnel.mtls is required (mTLS is mandatory)");
        require(c.storage() != null && c.storage().dir() != null, file, "server.storage.dir is required");
        if (c.tcp() != null && c.tcp().portRange() != null) {
            // Fail fast on a malformed range rather than at first tcp registration.
            com.tcpproxy.common.util.PortRange.parse(c.tcp().portRange());
        }
    }

    private static void validateClient(ClientConfig c, Path file) {
        require(c.client() != null && c.client().server() != null, file, "client.server is required");
        require(c.client().server().mtls() != null, file, "client.server.mtls is required (mTLS is mandatory)");
        List<ClientConfig.ServiceConfig> services = c.services();
        require(services != null && !services.isEmpty(), file, "at least one service must be configured");
        for (ClientConfig.ServiceConfig s : services) {
            require(s.name() != null && !s.name().isBlank(), file, "each service needs a name");
            require(s.isHttp() || s.isTcp(), file, "service '" + s.name() + "' kind must be http or tcp");
            require(s.port() > 0, file, "service '" + s.name() + "' needs a positive port");
            // 'host' is an HTTP-only Host override; reject it on tcp to avoid silent misconfiguration.
            require(!(s.isTcp() && s.host() != null && !s.host().isBlank()), file,
                    "service '" + s.name() + "' is tcp but sets 'host' (Host override is http-only)");
        }
    }

    private static void require(boolean condition, Path file, String message) {
        if (!condition) {
            throw new IllegalArgumentException("Invalid config in " + file + ": " + message);
        }
    }
}