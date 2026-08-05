// SPDX-License-Identifier: Apache-2.0
package com.tcpproxy.common.tls;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.List;

/**
 * Builds a JDK {@link SSLContext} for mutual TLS from PEM files. Used by the client to dial the
 * server's tunnel listener with a certificate the server validates against its CA.
 */
public final class TlsSupport {

    private TlsSupport() {
    }

    /**
     * Constructs a TLS 1.3 mutual-auth context: this side presents {@code certPem}/{@code keyPem},
     * and validates the peer against {@code trustStorePem}.
     */
    public static SSLContext mutualTlsContext(MtlsFiles files) {
        try {
            PrivateKey key = PemSupport.readPrivateKey(Path.of(files.keyPem()));
            List<X509Certificate> chain = PemSupport.readCertificates(Path.of(files.certPem()));
            List<X509Certificate> ca = PemSupport.readCertificates(Path.of(files.trustStorePem()));

            KeyStore identity = emptyKeyStore();
            identity.setKeyEntry("identity", key, new char[0], chain.toArray(X509Certificate[]::new));
            KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(identity, new char[0]);

            KeyStore trust = emptyKeyStore();
            for (int i = 0; i < ca.size(); i++) {
                trust.setCertificateEntry("ca-" + i, ca.get(i));
            }
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(trust);

            SSLContext context = SSLContext.getInstance("TLSv1.3");
            context.init(kmf.getKeyManagers(), tmf.getTrustManagers(), null);
            return context;
        } catch (Exception e) {
            throw new IllegalStateException("Failed building mTLS context from " + files, e);
        }
    }

    private static KeyStore emptyKeyStore() throws Exception {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        ks.load(null, null);
        return ks;
    }
}