// SPDX-License-Identifier: Apache-2.0
package com.tcpproxy.client;

import com.tcpproxy.common.config.ClientConfig;
import com.tcpproxy.common.tls.TlsSupport;
import com.tcpproxy.common.util.MacAddress;
import com.tcpproxy.protocol.Frame;
import com.tcpproxy.protocol.FrameCodec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The local tunnel client. Dials the server over mTLS, registers the configured services, and pumps
 * traffic between server-opened streams and the corresponding {@code localhost} upstreams — a pure
 * TCP tunnel. Reconnects with exponential backoff and keeps the link warm with heartbeats.
 */
public final class TunnelClient implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(TunnelClient.class);
    private static final int PROTOCOL_VERSION = 1;
    private static final long MAX_BACKOFF_MILLIS = 30_000L;

    /** The public identity the server assigned to a service. */
    public record Registration(String uuid, Integer publicPort) {
    }

    private final ClientConfig config;
    private final String clientId;
    private final long heartbeatInterval;
    private final SSLContext sslContext;
    private final CorrelationStore correlations;

    private final Map<String, ClientConfig.ServiceConfig> serviceByUuid = new ConcurrentHashMap<>();
    private final Map<Integer, ClientStream> streams = new ConcurrentHashMap<>();
    private final Map<String, Registration> registrations = new ConcurrentHashMap<>();
    private final Set<String> acked = ConcurrentHashMap.newKeySet();
    private final CountDownLatch registrationLatch;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile SSLSocket currentSocket;
    private volatile Thread loopThread;

    public TunnelClient(ClientConfig config) {
        this(config, defaultCorrelationsPath());
    }

    public TunnelClient(ClientConfig config, java.nio.file.Path correlationsFile) {
        this.config = config;
        this.clientId = resolveClientId(config);
        this.heartbeatInterval = config.client().heartbeat() != null
                ? config.client().heartbeat().interval() : 15_000L;
        this.sslContext = TlsSupport.mutualTlsContext(config.client().server().mtls());
        this.correlations = new CorrelationStore(correlationsFile);
        this.registrationLatch = new CountDownLatch(config.services().size());
    }

    public String clientId() {
        return clientId;
    }

    /** Registrations learned from the server, keyed by service name. */
    public Map<String, Registration> registrations() {
        return Collections.unmodifiableMap(registrations);
    }

    /** Blocks until every configured service has been registered, or the timeout elapses. */
    public boolean awaitRegistered(Duration timeout) throws InterruptedException {
        return registrationLatch.await(timeout.toMillis(), TimeUnit.MILLISECONDS);
    }

    /** Starts the connect/serve/reconnect loop on a background virtual thread. */
    public void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        loopThread = Thread.ofVirtual().name("tunnel-client-" + clientId).start(this::runLoop);
    }

    private void runLoop() {
        long backoff = 500;
        while (running.get()) {
            try {
                connectAndServe();
                backoff = 500;
            } catch (Exception e) {
                if (!running.get()) {
                    break;
                }
                log.warn("Tunnel connection to {}:{} lost: {}",
                        config.client().server().host(), config.client().server().port(), e.toString());
            }
            if (!running.get()) {
                break;
            }
            sleepWithJitter(backoff);
            backoff = Math.min(backoff * 2, MAX_BACKOFF_MILLIS);
        }
        log.info("Tunnel client stopped");
    }

    private void connectAndServe() throws IOException {
        ClientConfig.ServerRef server = config.client().server();
        SSLSocket socket = (SSLSocket) sslContext.getSocketFactory().createSocket();
        socket.setTcpNoDelay(true); // low latency for streaming frames (e.g. SSE events)
        socket.setEnabledProtocols(new String[]{"TLSv1.3"});
        SSLParameters params = socket.getSSLParameters();
        params.setEndpointIdentificationAlgorithm("HTTPS"); // verify the server hostname
        socket.setSSLParameters(params);
        socket.connect(new InetSocketAddress(server.host(), server.port()), 10_000);
        socket.startHandshake();
        currentSocket = socket;

        DataInputStream in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
        FrameWriter writer = new FrameWriter(socket.getOutputStream());

        writer.write(new Frame.Hello(clientId, PROTOCOL_VERSION, Set.of("http", "tcp")));
        Frame ack = FrameCodec.readFrom(in);
        if (!(ack instanceof Frame.HelloAck helloAck) || !helloAck.accepted()) {
            throw new IOException("Handshake rejected by server");
        }
        log.info("Connected to {}:{} as client {}", server.host(), server.port(), clientId);

        for (ClientConfig.ServiceConfig service : config.services()) {
            writer.write(new Frame.Register(service.name(), service.kind(), service.port(),
                    service.host(), settingsMap(service)));
        }

        Thread heartbeat = startHeartbeat(socket, writer);
        try {
            while (running.get()) {
                handle(FrameCodec.readFrom(in), writer);
            }
        } finally {
            heartbeat.interrupt();
            abortAllStreams();
            closeQuietly(socket);
        }
    }

    private void handle(Frame frame, FrameWriter writer) throws IOException {
        switch (frame) {
            case Frame.RegisterAck ack -> onRegisterAck(ack);
            case Frame.StreamOpen open -> onStreamOpen(open, writer);
            case Frame.StreamData data -> {
                ClientStream stream = streams.get(data.streamId());
                if (stream != null) {
                    stream.deliver(data.data());
                }
            }
            case Frame.StreamClose close -> {
                ClientStream stream = streams.get(close.streamId());
                if (stream != null) {
                    stream.halfCloseWrite();
                }
            }
            case Frame.StreamReset reset -> {
                ClientStream stream = streams.remove(reset.streamId());
                if (stream != null) {
                    stream.abort();
                }
            }
            case Frame.WindowUpdate window -> {
                ClientStream stream = streams.get(window.streamId());
                if (stream != null) {
                    stream.grantCredit(window.credit());
                }
            }
            case Frame.Ping ping -> writer.writeQuietly(new Frame.Pong(ping.nonce()));
            case Frame.Pong pong -> { /* liveness confirmed */ }
            case Frame.Goodbye goodbye -> throw new IOException("Server closed tunnel: " + goodbye.reason());
            default -> log.debug("Ignoring unexpected frame from server: {}", frame.type());
        }
    }

    private void onRegisterAck(Frame.RegisterAck ack) {
        ClientConfig.ServiceConfig service = serviceByName(ack.serviceName());
        if (service != null) {
            serviceByUuid.put(ack.uuid(), service);
        }
        registrations.put(ack.serviceName(), new Registration(ack.uuid(), ack.publicPort()));
        correlations.put(ack.serviceName(), ack.uuid(), ack.publicPort());
        if (acked.add(ack.serviceName())) {
            registrationLatch.countDown();
        }
        log.info("Service '{}' registered: uuid={} publicPort={} sticky={}",
                ack.serviceName(), ack.uuid(), ack.publicPort(), ack.sticky());
    }

    private void onStreamOpen(Frame.StreamOpen open, FrameWriter writer) {
        ClientConfig.ServiceConfig service = serviceByUuid.get(open.uuid());
        if (service == null) {
            writer.writeQuietly(new Frame.StreamReset(open.streamId(), "unknown uuid " + open.uuid()));
            return;
        }
        try {
            ClientStream stream = ClientStream.open(open.streamId(), service, writer, streams::remove);
            streams.put(open.streamId(), stream);
        } catch (IOException e) {
            log.warn("Failed connecting upstream localhost:{} for '{}': {}",
                    service.port(), service.name(), e.toString());
            writer.writeQuietly(new Frame.StreamReset(open.streamId(), "connect failed: " + e.getMessage()));
        }
    }

    private Thread startHeartbeat(SSLSocket socket, FrameWriter writer) {
        return Thread.ofVirtual().name("tunnel-heartbeat-" + clientId).start(() -> {
            try {
                while (running.get() && !socket.isClosed()) {
                    Thread.sleep(heartbeatInterval);
                    writer.writeQuietly(new Frame.Ping(System.nanoTime()));
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }

    private void abortAllStreams() {
        streams.values().forEach(ClientStream::abort);
        streams.clear();
    }

    @Override
    public void close() {
        running.set(false);
        closeQuietly(currentSocket);
        if (loopThread != null) {
            loopThread.interrupt();
        }
    }

    private Map<String, String> settingsMap(ClientConfig.ServiceConfig service) {
        Map<String, String> map = new LinkedHashMap<>();
        if (service.settings() != null) {
            service.settings().forEach(s -> map.put(s.name(), s.value()));
        }
        return map;
    }

    private ClientConfig.ServiceConfig serviceByName(String name) {
        return config.services().stream()
                .filter(s -> s.name().equalsIgnoreCase(name))
                .findFirst()
                .orElse(null);
    }

    private static void sleepWithJitter(long baseMillis) {
        try {
            long jitter = ThreadLocalRandom.current().nextLong(baseMillis / 2 + 1);
            Thread.sleep(baseMillis + jitter);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void closeQuietly(SSLSocket socket) {
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
                // best effort
            }
        }
    }

    private static String resolveClientId(ClientConfig config) {
        String configured = config.client().id();
        return (configured == null || configured.isBlank()) ? MacAddress.resolve() : configured;
    }

    private static java.nio.file.Path defaultCorrelationsPath() {
        return java.nio.file.Path.of(System.getProperty("user.home"), ".tcp-proxy", "correlations.yaml");
    }
}