// SPDX-License-Identifier: Apache-2.0
package com.tcpproxy.common.util;

/**
 * An inclusive TCP port range parsed from a {@code "min-max"} string (e.g. {@code "20000-20999"}).
 */
public record PortRange(int min, int max) {

    public PortRange {
        if (min < 1 || max > 65535 || min > max) {
            throw new IllegalArgumentException("Invalid port range: " + min + "-" + max);
        }
    }

    /** Parses {@code "min-max"}; throws {@link IllegalArgumentException} on malformed input. */
    public static PortRange parse(String text) {
        if (text == null || !text.contains("-")) {
            throw new IllegalArgumentException("Port range must look like 'min-max': " + text);
        }
        String[] parts = text.split("-", 2);
        try {
            return new PortRange(Integer.parseInt(parts[0].trim()), Integer.parseInt(parts[1].trim()));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Port range must be numeric: " + text, e);
        }
    }

    public boolean contains(int port) {
        return port >= min && port <= max;
    }

    public int size() {
        return max - min + 1;
    }
}