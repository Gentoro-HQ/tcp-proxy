// SPDX-License-Identifier: Apache-2.0
package com.tcpproxy.common.config;

import com.tcpproxy.common.tls.MtlsFiles;

import java.util.List;
import java.util.Optional;

/**
 * Client configuration, deserialized from the whole {@code client.yaml} document (which has a
 * top-level {@code client:} block plus a {@code services:} list).
 */
public record ClientConfig(Node client, List<ServiceConfig> services) {

    /** The {@code client:} block. */
    public record Node(String id, ServerRef server, Heartbeat heartbeat) {
    }

    /** How to reach the server tunnel listener, including this client's mTLS identity. */
    public record ServerRef(String host, int port, MtlsFiles mtls) {
    }

    /** Client-side heartbeat interval (milliseconds). */
    public record Heartbeat(long interval) {
    }

    /**
     * A single service the client exposes.
     *
     * @param name     stable service name (keys sticky ids together with the client id)
     * @param kind     {@code "http"} or {@code "tcp"}
     * @param port     local port dialed on {@code localhost}
     * @param host     HTTP-only {@code Host}-header override (ignored for tcp; may be null)
     * @param settings opaque per-service settings
     */
    public record ServiceConfig(String name, String kind, int port, String host, List<Setting> settings) {

        public boolean isHttp() {
            return "http".equalsIgnoreCase(kind);
        }

        public boolean isTcp() {
            return "tcp".equalsIgnoreCase(kind);
        }

        /** Looks up a setting value by name. */
        public Optional<String> setting(String settingName) {
            if (settings == null) {
                return Optional.empty();
            }
            return settings.stream()
                    .filter(s -> s.name().equalsIgnoreCase(settingName))
                    .map(Setting::value)
                    .findFirst();
        }

        public int settingInt(String settingName, int defaultValue) {
            return setting(settingName).map(Integer::parseInt).orElse(defaultValue);
        }

        public boolean settingBool(String settingName, boolean defaultValue) {
            return setting(settingName).map(Boolean::parseBoolean).orElse(defaultValue);
        }
    }

    /** A single named setting. {@code value} is stored as text and coerced on demand. */
    public record Setting(String name, String value) {
    }
}