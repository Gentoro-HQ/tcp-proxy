// SPDX-License-Identifier: Apache-2.0
package com.tcpproxy.server.session;

import com.tcpproxy.common.util.PortRange;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PortAllocatorTest {

    @Test
    void allocatesDistinctPortsUntilExhausted() {
        PortAllocator allocator = new PortAllocator(new PortRange(24000, 24002));
        int a = allocator.allocate(null);
        int b = allocator.allocate(null);
        int c = allocator.allocate(null);

        assertThat(a).isNotEqualTo(b).isNotEqualTo(c);
        assertThat(allocator.usedCount()).isEqualTo(3);
        assertThatThrownBy(() -> allocator.allocate(null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("exhausted");
    }

    @Test
    void prefersStickyPortWhenFree() {
        PortAllocator allocator = new PortAllocator(new PortRange(24000, 24010));
        assertThat(allocator.allocate(24005)).isEqualTo(24005);

        allocator.release(24005);
        // After release the sticky port is available again and is preferred.
        assertThat(allocator.allocate(24005)).isEqualTo(24005);
    }

    @Test
    void fallsBackWhenPreferredPortIsTaken() {
        PortAllocator allocator = new PortAllocator(new PortRange(24000, 24010));
        int taken = allocator.allocate(24000);
        int other = allocator.allocate(24000); // preferred already in use -> different port

        assertThat(taken).isEqualTo(24000);
        assertThat(other).isNotEqualTo(24000);
    }
}