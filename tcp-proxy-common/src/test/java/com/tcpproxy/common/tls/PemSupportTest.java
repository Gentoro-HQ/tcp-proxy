// SPDX-License-Identifier: Apache-2.0
package com.tcpproxy.common.tls;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PemSupportTest {

    // Structural PEM blocks — the split methods are label-driven and don't decode the contents.
    private static final String CERT_A = "-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----";
    private static final String CERT_B = "-----BEGIN CERTIFICATE-----\nBBBB\n-----END CERTIFICATE-----";
    private static final String KEY = "-----BEGIN PRIVATE KEY-----\nCCCC\n-----END PRIVATE KEY-----";

    @Test
    void splitsBundleIntoFullCertChainAndKey() {
        String bundle = CERT_A + "\n" + CERT_B + "\n" + KEY + "\n";

        String chain = PemSupport.extractCertificateChain(bundle);
        assertThat(chain).contains("AAAA").contains("BBBB");
        assertThat(chain).doesNotContain("PRIVATE KEY");

        String key = PemSupport.extractPrivateKey(bundle);
        assertThat(key).contains("PRIVATE KEY").contains("CCCC");
        assertThat(key).doesNotContain("CERTIFICATE");
    }

    @Test
    void failsWhenABundleIsMissingAPart() {
        assertThatThrownBy(() -> PemSupport.extractPrivateKey(CERT_A))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("PRIVATE KEY");
        assertThatThrownBy(() -> PemSupport.extractCertificateChain(KEY))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("CERTIFICATE");
    }
}