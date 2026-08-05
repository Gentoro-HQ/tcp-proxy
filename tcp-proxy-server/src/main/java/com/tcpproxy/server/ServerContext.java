// SPDX-License-Identifier: Apache-2.0
package com.tcpproxy.server;

import com.tcpproxy.server.session.SessionRegistry;
import com.tcpproxy.server.storage.StorageService;
import com.tcpproxy.server.tcp.TcpEdge;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * Shared singletons and tunables handed to the per-connection Netty handlers, so they avoid long
 * constructor chains and circular wiring.
 */
public final class ServerContext {

    private final SessionRegistry registry;
    private final StorageService storage;
    private final MeterRegistry meters;
    private final int httpMaxContentLength;
    private final boolean edgeHttps;
    private final long httpExchangeTimeoutMillis;
    private final long heartbeatIntervalMillis;
    private final long heartbeatTimeoutMillis;

    private volatile TcpEdge tcpEdge; // set once, after both are constructed

    public ServerContext(SessionRegistry registry, StorageService storage, MeterRegistry meters,
                         int httpMaxContentLength, boolean edgeHttps, long httpExchangeTimeoutMillis,
                         long heartbeatIntervalMillis, long heartbeatTimeoutMillis) {
        this.registry = registry;
        this.storage = storage;
        this.meters = meters;
        this.httpMaxContentLength = httpMaxContentLength;
        this.edgeHttps = edgeHttps;
        this.httpExchangeTimeoutMillis = httpExchangeTimeoutMillis;
        this.heartbeatIntervalMillis = heartbeatIntervalMillis;
        this.heartbeatTimeoutMillis = heartbeatTimeoutMillis;
    }

    public SessionRegistry registry() { return registry; }
    public StorageService storage() { return storage; }
    public MeterRegistry meters() { return meters; }
    public int httpMaxContentLength() { return httpMaxContentLength; }
    public boolean edgeHttps() { return edgeHttps; }
    public long httpExchangeTimeoutMillis() { return httpExchangeTimeoutMillis; }
    public long heartbeatIntervalMillis() { return heartbeatIntervalMillis; }
    public long heartbeatTimeoutMillis() { return heartbeatTimeoutMillis; }

    public TcpEdge tcpEdge() { return tcpEdge; }
    public void tcpEdge(TcpEdge edge) { this.tcpEdge = edge; }
}