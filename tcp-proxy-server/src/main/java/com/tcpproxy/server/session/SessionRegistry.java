// SPDX-License-Identifier: Apache-2.0
package com.tcpproxy.server.session;

import com.tcpproxy.protocol.Frame;
import com.tcpproxy.server.storage.StorageService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory source of truth for connected clients and their exposed services. Assigns sticky
 * uuids/ports (restored from {@link StorageService}) and provides the lookups the HTTP and TCP
 * edges use to route inbound traffic.
 */
public final class SessionRegistry {

    private static final Logger log = LoggerFactory.getLogger(SessionRegistry.class);

    private final StorageService storage;
    private final PortAllocator portAllocator;

    private final Map<String, ClientConnection> clientsById = new ConcurrentHashMap<>();
    private final Map<String, Binding> byUuid = new ConcurrentHashMap<>();
    private final Map<String, Set<String>> uuidsByClientId = new ConcurrentHashMap<>();

    /** A live service: the session metadata plus the client that owns it. */
    public record Binding(Session session, ClientConnection client) {
    }

    /** Result of a {@code REGISTER}: the created session and whether its id/port were restored. */
    public record RegistrationResult(Session session, boolean sticky) {
    }

    public SessionRegistry(StorageService storage, PortAllocator portAllocator) {
        this.storage = storage;
        this.portAllocator = portAllocator;
    }

    public void addClient(ClientConnection client) {
        clientsById.put(client.clientId(), client);
        uuidsByClientId.computeIfAbsent(client.clientId(), k -> ConcurrentHashMap.newKeySet());
    }

    /**
     * Registers a service for a client, assigning (or restoring) its public identity.
     *
     * @param assignPort supplier of a real bound port for tcp services (null for http)
     */
    public RegistrationResult register(ClientConnection client, Frame.Register request) {
        boolean tcp = "tcp".equalsIgnoreCase(request.kind());
        StorageService.StickyEntry prior = storage.sticky(client.clientId(), request.serviceName());
        boolean sticky = prior != null;

        String uuid = sticky ? prior.uuid() : UUID.randomUUID().toString();
        Integer publicPort = null;
        if (tcp) {
            publicPort = portAllocator.allocate(prior == null ? null : prior.publicPort());
        }

        Session session = new Session(uuid, client.clientId(), request.serviceName(), request.kind(),
                request.hostOverride(), publicPort, Instant.now());
        byUuid.put(uuid, new Binding(session, client));
        uuidsByClientId.computeIfAbsent(client.clientId(), k -> ConcurrentHashMap.newKeySet()).add(uuid);

        storage.putSticky(client.clientId(), request.serviceName(), uuid, publicPort);
        storage.saveSession(session);
        storage.appendEvent("register", Map.of(
                "clientId", client.clientId(),
                "service", request.serviceName(),
                "kind", request.kind(),
                "uuid", uuid,
                "publicPort", String.valueOf(publicPort),
                "sticky", sticky));
        log.info("Registered service '{}' ({}) for client {} -> uuid={} port={} sticky={}",
                request.serviceName(), request.kind(), client.clientId(), uuid, publicPort, sticky);
        return new RegistrationResult(session, sticky);
    }

    /** Removes all state for a disconnected client, returning the sessions to tear down. */
    public List<Session> removeClient(ClientConnection client) {
        clientsById.remove(client.clientId(), client);
        Set<String> uuids = uuidsByClientId.remove(client.clientId());
        List<Session> removed = new ArrayList<>();
        if (uuids != null) {
            for (String uuid : uuids) {
                Binding binding = byUuid.remove(uuid);
                if (binding != null) {
                    Session session = binding.session();
                    removed.add(session);
                    if (session.publicPort() != null) {
                        portAllocator.release(session.publicPort());
                    }
                    storage.deleteSession(uuid);
                    storage.appendEvent("unregister", Map.of(
                            "clientId", client.clientId(), "uuid", uuid, "service", session.serviceName()));
                }
            }
        }
        return removed;
    }

    /** Removes a single service by (client, service) name, returning it for port/listener teardown. */
    public Session unregister(String clientId, String serviceName) {
        for (Map.Entry<String, Binding> entry : byUuid.entrySet()) {
            Session session = entry.getValue().session();
            if (session.clientId().equals(clientId) && session.serviceName().equals(serviceName)) {
                byUuid.remove(entry.getKey());
                Set<String> uuids = uuidsByClientId.get(clientId);
                if (uuids != null) {
                    uuids.remove(entry.getKey());
                }
                if (session.publicPort() != null) {
                    portAllocator.release(session.publicPort());
                }
                storage.deleteSession(session.uuid());
                storage.appendEvent("unregister", Map.of(
                        "clientId", clientId, "uuid", session.uuid(), "service", serviceName));
                return session;
            }
        }
        return null;
    }

    public Binding byUuid(String uuid) {
        return byUuid.get(uuid);
    }

    public Collection<Session> activeSessions() {
        return byUuid.values().stream().map(Binding::session).toList();
    }

    public int clientCount() {
        return clientsById.size();
    }

    public int sessionCount() {
        return byUuid.size();
    }

    public int portsInUse() {
        return portAllocator.usedCount();
    }
}