// SPDX-License-Identifier: Apache-2.0
package com.tcpproxy.common.util;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PortRangeTest {

    @Test
    void parsesInclusiveRange() {
        PortRange range = PortRange.parse("20000-20999");
        assertThat(range.min()).isEqualTo(20000);
        assertThat(range.max()).isEqualTo(20999);
        assertThat(range.size()).isEqualTo(1000);
        assertThat(range.contains(20000)).isTrue();
        assertThat(range.contains(20999)).isTrue();
        assertThat(range.contains(21000)).isFalse();
    }

    @Test
    void rejectsMalformedOrInvertedRanges() {
        assertThatThrownBy(() -> PortRange.parse("nope")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PortRange.parse("100-50")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PortRange.parse("0-10")).isInstanceOf(IllegalArgumentException.class);
    }
}