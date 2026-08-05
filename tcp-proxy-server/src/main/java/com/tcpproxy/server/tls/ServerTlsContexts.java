// SPDX-License-Identifier: Apache-2.0
package com.tcpproxy.server.tls;

import com.tcpproxy.common.config.ServerConfig;
import com.tcpproxy.common.tls.MtlsFiles;
import com.tcpproxy.common.tls.PemSupport;
import io.netty.handler.ssl.ApplicationProtocolConfig;
import io.netty.handler.ssl.ApplicationProtocolNames;
import io.netty.handler.ssl.ClientAuth;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslProvider;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Builds the two Netty {@link SslContext}s the server needs: the mutual-TLS context for the
 * client tunnel listener, and the public edge context (server auth only, ALPN for HTTP/2).
 *
 * <p>Uses the JDK SSL provider so no native (tcnative) library is required — ALPN is handled by
 * the platform on Java 9+.</p>
 */
public final class ServerTlsContexts {

    private ServerTlsContexts() {
    }

    /** mTLS server context: presents the server cert and <em>requires</em> a valid client cert. */
    public static SslContext tunnelServerContext(MtlsFiles mtls) {
        try {
            return SslContextBuilder
                    .forServer(new File(mtls.certPem()), new File(mtls.keyPem()))
                    .trustManager(new File(mtls.trustStorePem()))
                    .clientAuth(ClientAuth.REQUIRE)
                    .sslProvider(SslProvider.JDK)
                    .protocols("TLSv1.3")
                    .build();
        } catch (Exception e) {
            throw new IllegalStateException("Failed building tunnel mTLS context", e);
        }
    }

    /** Public edge context from a combined PEM bundle; advertises h2 + http/1.1 via ALPN when enabled. */
    public static SslContext httpEdgeContext(ServerConfig.Http http) {
        try {
            String bundle = Files.readString(Path.of(http.tls().pemBundle()), StandardCharsets.UTF_8);
            var certChain = new ByteArrayInputStream(
                    PemSupport.extractCertificateChain(bundle).getBytes(StandardCharsets.UTF_8));
            var privateKey = new ByteArrayInputStream(
                    PemSupport.extractPrivateKey(bundle).getBytes(StandardCharsets.UTF_8));

            SslContextBuilder builder = SslContextBuilder
                    .forServer(certChain, privateKey)
                    .sslProvider(SslProvider.JDK)
                    .protocols("TLSv1.3", "TLSv1.2");

            if (http.http2Enabled()) {
                builder.applicationProtocolConfig(new ApplicationProtocolConfig(
                        ApplicationProtocolConfig.Protocol.ALPN,
                        ApplicationProtocolConfig.SelectorFailureBehavior.NO_ADVERTISE,
                        ApplicationProtocolConfig.SelectedListenerFailureBehavior.ACCEPT,
                        ApplicationProtocolNames.HTTP_2,
                        ApplicationProtocolNames.HTTP_1_1));
            }
            return builder.build();
        } catch (Exception e) {
            throw new IllegalStateException("Failed building public HTTP edge TLS context", e);
        }
    }
}