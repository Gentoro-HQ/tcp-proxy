// SPDX-License-Identifier: Apache-2.0
package com.tcpproxy.client;

import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Persists the correlation between local services and the public ids/ports the server assigned, so
 * it is visible on disk and available across restarts (no database — a single YAML file).
 */
final class CorrelationStore {

    private static final Logger log = LoggerFactory.getLogger(CorrelationStore.class);

    private final YAMLMapper yaml = new YAMLMapper();
    private final Path file;
    private final Map<String, Map<String, Object>> data = new ConcurrentHashMap<>();

    /** A remembered assignment for a service. */
    record Correlation(String uuid, Integer publicPort) {
    }

    CorrelationStore(Path file) {
        this.file = file;
        load();
    }

    synchronized void put(String serviceName, String uuid, Integer publicPort) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("uuid", uuid);
        entry.put("publicPort", publicPort);
        data.put(serviceName, entry);
        save();
    }

    Correlation get(String serviceName) {
        Map<String, Object> entry = data.get(serviceName);
        if (entry == null) {
            return null;
        }
        Object port = entry.get("publicPort");
        return new Correlation(
                String.valueOf(entry.get("uuid")),
                port == null ? null : ((Number) port).intValue());
    }

    private void load() {
        if (!Files.isRegularFile(file)) {
            return;
        }
        try {
            @SuppressWarnings("unchecked")
            Map<String, Map<String, Object>> loaded = yaml.readValue(Files.readAllBytes(file), Map.class);
            if (loaded != null) {
                data.putAll(loaded);
            }
        } catch (IOException e) {
            log.warn("Failed loading correlations from {}; starting fresh", file, e);
        }
    }

    private void save() {
        try {
            Files.createDirectories(file.getParent());
            Path tmp = Files.createTempFile(file.getParent(), "correlations", ".tmp");
            Files.write(tmp, yaml.writeValueAsBytes(data));
            try {
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException atomicUnsupported) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            log.warn("Failed saving correlations to {}", file, e);
        }
    }
}