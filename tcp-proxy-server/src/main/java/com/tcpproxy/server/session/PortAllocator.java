// SPDX-License-Identifier: Apache-2.0
package com.tcpproxy.server.session;

import com.tcpproxy.common.util.PortRange;

import java.util.HashSet;
import java.util.Set;

/**
 * Allocates public TCP ports for tcp-kind services from a configured {@link PortRange}. Prefers a
 * previously-assigned (sticky) port when it is still free, so reconnecting clients keep their port.
 */
public final class PortAllocator {

    private final PortRange range;
    private final Set<Integer> used = new HashSet<>();

    public PortAllocator(PortRange range) {
        this.range = range;
    }

    /**
     * Allocates a port, preferring {@code preferred} (a sticky port) when in range and free.
     *
     * @return the allocated port
     * @throws IllegalStateException if the pool is exhausted
     */
    public synchronized int allocate(Integer preferred) {
        if (preferred != null && range.contains(preferred) && !used.contains(preferred)) {
            used.add(preferred);
            return preferred;
        }
        for (int port = range.min(); port <= range.max(); port++) {
            if (!used.contains(port)) {
                used.add(port);
                return port;
            }
        }
        throw new IllegalStateException("TCP port pool exhausted for range " + range.min() + "-" + range.max());
    }

    public synchronized void release(int port) {
        used.remove(port);
    }

    public synchronized int usedCount() {
        return used.size();
    }
}