// SPDX-License-Identifier: Apache-2.0
package com.tcpproxy.common.config;

import com.tcpproxy.common.tls.MtlsFiles;

import java.util.List;

/**
 * Server configuration, deserialized from the {@code server:} block of {@code server.yaml}.
 * All nested sections are immutable records; missing optional sections default sensibly at load.
 */
public record ServerConfig(
        Tunnel tunnel,
        Http http,
        Tcp tcp,
        Heartbeat heartbeat,
        Storage storage,
        Observability observability) {

    /** mTLS tunnel listener that clients dial out to. */
    public record Tunnel(String bind, int port, MtlsFiles mtls) {
    }

    /** Public HTTP(S) edge terminating HTTP/1.1 + HTTP/2 over TLS. */
    public record Http(String bind, int port, Tls tls, List<String> protocols, String publicHost) {
        public boolean http2Enabled() {
            return protocols == null || protocols.stream().anyMatch("http2"::equalsIgnoreCase);
        }
    }

    /** Public edge TLS material: a single PEM bundle containing the cert chain + private key. */
    public record Tls(String pemBundle) {
    }

    /** Raw-TCP edge: auto-assigns a public port per tcp service from {@code portRange}. */
    public record Tcp(String bind, String portRange) {
    }

    /** Keep-alive timings for the tunnel (milliseconds). */
    public record Heartbeat(long interval, long timeout) {
    }

    /** Filesystem storage root (no database). */
    public record Storage(String dir) {
    }

    /** Logging + actuator management endpoint. */
    public record Observability(String logDir, boolean logJson, Actuator actuator) {
    }

    /** Private management HTTP endpoint exposing {@code /actuator/*}. */
    public record Actuator(boolean enabled, String bind, int port) {
    }
}