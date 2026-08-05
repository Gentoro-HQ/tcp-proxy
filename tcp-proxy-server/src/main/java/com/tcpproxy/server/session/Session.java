// SPDX-License-Identifier: Apache-2.0
package com.tcpproxy.server.session;

import java.time.Instant;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Server-side view of one exposed service: its public identity ({@code uuid} and, for tcp, a
 * {@code publicPort}), the owning client, and live counters surfaced by the actuator endpoint.
 */
public final class Session {

    private final String uuid;
    private final String clientId;
    private final String serviceName;
    private final String kind;
    private final String hostOverride;
    private final Integer publicPort;
    private final Instant createdAt;

    private final AtomicLong bytesToClient = new AtomicLong();
    private final AtomicLong bytesFromClient = new AtomicLong();
    private final AtomicLong streamsOpened = new AtomicLong();
    private volatile Instant lastActivity;

    public Session(String uuid, String clientId, String serviceName, String kind,
                   String hostOverride, Integer publicPort, Instant createdAt) {
        this.uuid = uuid;
        this.clientId = clientId;
        this.serviceName = serviceName;
        this.kind = kind;
        this.hostOverride = hostOverride;
        this.publicPort = publicPort;
        this.createdAt = createdAt;
        this.lastActivity = createdAt;
    }

    public String uuid() { return uuid; }
    public String clientId() { return clientId; }
    public String serviceName() { return serviceName; }
    public String kind() { return kind; }
    public String hostOverride() { return hostOverride; }
    public Integer publicPort() { return publicPort; }
    public Instant createdAt() { return createdAt; }
    public Instant lastActivity() { return lastActivity; }

    public long bytesToClient() { return bytesToClient.get(); }
    public long bytesFromClient() { return bytesFromClient.get(); }
    public long streamsOpened() { return streamsOpened.get(); }

    public void addBytesToClient(long n) { bytesToClient.addAndGet(n); touch(); }
    public void addBytesFromClient(long n) { bytesFromClient.addAndGet(n); touch(); }
    public void streamOpened() { streamsOpened.incrementAndGet(); touch(); }

    private void touch() { lastActivity = Instant.now(); }
}