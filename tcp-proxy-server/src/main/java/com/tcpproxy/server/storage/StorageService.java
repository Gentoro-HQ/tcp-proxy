// SPDX-License-Identifier: Apache-2.0
package com.tcpproxy.server.storage;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import com.tcpproxy.server.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Filesystem persistence (no database). Stores sticky id/port assignments so they survive client
 * reconnects, snapshots of live sessions for observability, and an append-only event log that
 * backs the {@code /actuator/sessions} view.
 *
 * <p>All writes are atomic (write-temp + atomic move) to stay crash-safe.</p>
 */
public final class StorageService {

    private static final Logger log = LoggerFactory.getLogger(StorageService.class);

    private final YAMLMapper yaml = (YAMLMapper) new YAMLMapper().disable(SerializationFeature.FAIL_ON_EMPTY_BEANS);
    private final ObjectMapper json = new ObjectMapper();

    private final Path root;
    private final Path sessionsDir;
    private final Path stickyFile;
    private final Path eventsFile;

    /** clientId|serviceName -> sticky assignment. Loaded on startup, persisted on change. */
    private final Map<String, StickyEntry> sticky = new ConcurrentHashMap<>();

    /** A restored public identity for a (client, service): stable across reconnects. */
    public record StickyEntry(String uuid, Integer publicPort) {
    }

    public StorageService(Path storageDir) {
        this.root = storageDir.resolve("server");
        this.sessionsDir = root.resolve("sessions");
        this.stickyFile = root.resolve("sticky.yaml");
        this.eventsFile = root.resolve("events.log.jsonl");
        try {
            Files.createDirectories(sessionsDir);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot create storage dir " + sessionsDir, e);
        }
        loadSticky();
    }

    public static String stickyKey(String clientId, String serviceName) {
        return clientId + "|" + serviceName;
    }

    /** Sticky assignment for a (client, service), or empty if this is the first registration. */
    public StickyEntry sticky(String clientId, String serviceName) {
        return sticky.get(stickyKey(clientId, serviceName));
    }

    /** Records (and persists) the sticky assignment for a (client, service). */
    public synchronized void putSticky(String clientId, String serviceName, String uuid, Integer publicPort) {
        sticky.put(stickyKey(clientId, serviceName), new StickyEntry(uuid, publicPort));
        saveSticky();
    }

    /** Writes a session snapshot to {@code sessions/<uuid>.yaml}. */
    public void saveSession(Session session) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("uuid", session.uuid());
        data.put("clientId", session.clientId());
        data.put("serviceName", session.serviceName());
        data.put("kind", session.kind());
        data.put("hostOverride", session.hostOverride());
        data.put("publicPort", session.publicPort());
        data.put("createdAt", session.createdAt().toString());
        atomicWrite(sessionsDir.resolve(session.uuid() + ".yaml"), yamlBytes(data));
    }

    public void deleteSession(String uuid) {
        try {
            Files.deleteIfExists(sessionsDir.resolve(uuid + ".yaml"));
        } catch (IOException e) {
            log.warn("Failed deleting session file for {}", uuid, e);
        }
    }

    /** Appends one lifecycle event as a JSON line. */
    public void appendEvent(String event, Map<String, Object> fields) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("ts", Instant.now().toString());
        line.put("event", event);
        line.putAll(fields);
        try {
            byte[] bytes = (json.writeValueAsString(line) + System.lineSeparator()).getBytes(StandardCharsets.UTF_8);
            synchronized (this) {
                Files.write(eventsFile, bytes, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            }
        } catch (IOException e) {
            log.warn("Failed appending event {}", event, e);
        }
    }

    private void loadSticky() {
        if (!Files.isRegularFile(stickyFile)) {
            return;
        }
        try {
            @SuppressWarnings("unchecked")
            Map<String, Map<String, Object>> raw = yaml.readValue(Files.readAllBytes(stickyFile), Map.class);
            if (raw != null) {
                raw.forEach((key, value) -> {
                    Object uuid = value.get("uuid");
                    Object port = value.get("publicPort");
                    sticky.put(key, new StickyEntry(
                            uuid == null ? null : uuid.toString(),
                            port == null ? null : ((Number) port).intValue()));
                });
            }
            log.info("Loaded {} sticky id assignment(s) from {}", sticky.size(), stickyFile);
        } catch (Exception e) {
            log.warn("Failed loading sticky assignments from {}; starting empty", stickyFile, e);
        }
    }

    private void saveSticky() {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        sticky.forEach((key, entry) -> {
            Map<String, Object> value = new LinkedHashMap<>();
            value.put("uuid", entry.uuid());
            value.put("publicPort", entry.publicPort());
            out.put(key, value);
        });
        atomicWrite(stickyFile, yamlBytes(out));
    }

    private byte[] yamlBytes(Object data) {
        try {
            return yaml.writeValueAsBytes(data);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void atomicWrite(Path target, byte[] bytes) {
        try {
            Path tmp = Files.createTempFile(target.getParent(), target.getFileName().toString(), ".tmp");
            Files.write(tmp, bytes);
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException atomicUnsupported) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            log.warn("Failed writing {}", target, e);
        }
    }
}