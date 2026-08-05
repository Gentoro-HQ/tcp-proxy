// SPDX-License-Identifier: Apache-2.0
package com.tcpproxy.common.tls;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Minimal PEM parsing helpers built on the JDK only (no BouncyCastle). Reads X.509 certificate
 * chains and PKCS#8 private keys, and splits a combined "PEM bundle" (cert chain + key in one
 * file) into its parts for the public TLS edge.
 */
public final class PemSupport {

    private static final Pattern BLOCK =
            Pattern.compile("-----BEGIN ([^-]+)-----(.*?)-----END \\1-----", Pattern.DOTALL);

    private PemSupport() {
    }

    /** Reads all X.509 certificates from a PEM file, in file order (leaf first by convention). */
    public static List<X509Certificate> readCertificates(Path pem) {
        return parseCertificates(readString(pem), pem.toString());
    }

    /** Reads a PKCS#8 private key ({@code -----BEGIN PRIVATE KEY-----}) from a PEM file. */
    public static PrivateKey readPrivateKey(Path pem) {
        String key = extractFirstBlock(readString(pem), "PRIVATE KEY");
        if (key == null) {
            throw new IllegalArgumentException("No PKCS#8 PRIVATE KEY block in " + pem);
        }
        return parsePkcs8(key);
    }

    /** Returns the concatenated certificate blocks of a bundle as PEM text. */
    public static String extractCertificateChain(String bundlePem) {
        StringBuilder chain = new StringBuilder();
        Matcher m = BLOCK.matcher(bundlePem);
        while (m.find()) {
            if (m.group(1).contains("CERTIFICATE")) {
                chain.append(m.group(0)).append('\n');
            }
        }
        if (chain.isEmpty()) {
            throw new IllegalArgumentException("PEM bundle contains no CERTIFICATE block");
        }
        return chain.toString();
    }

    /** Returns the private-key block of a bundle as PEM text. */
    public static String extractPrivateKey(String bundlePem) {
        Matcher m = BLOCK.matcher(bundlePem);
        while (m.find()) {
            if (m.group(1).contains("PRIVATE KEY")) {
                return m.group(0) + "\n";
            }
        }
        throw new IllegalArgumentException("PEM bundle contains no PRIVATE KEY block");
    }

    static List<X509Certificate> parseCertificates(String pem, String source) {
        try {
            CertificateFactory cf = CertificateFactory.getInstance("X.509");
            List<X509Certificate> certs = new ArrayList<>();
            Matcher m = BLOCK.matcher(pem);
            while (m.find()) {
                if (!m.group(1).contains("CERTIFICATE")) {
                    continue;
                }
                byte[] der = Base64.getMimeDecoder().decode(m.group(2).replaceAll("\\s", ""));
                certs.add((X509Certificate) cf.generateCertificate(new ByteArrayInputStream(der)));
            }
            if (certs.isEmpty()) {
                throw new IllegalArgumentException("No CERTIFICATE block in " + source);
            }
            return certs;
        } catch (CertificateException e) {
            throw new IllegalArgumentException("Failed parsing certificates from " + source, e);
        }
    }

    private static PrivateKey parsePkcs8(String keyPem) {
        String base64 = extractBase64(keyPem, "PRIVATE KEY");
        byte[] der = Base64.getMimeDecoder().decode(base64);
        PKCS8EncodedKeySpec spec = new PKCS8EncodedKeySpec(der);
        // The bundle does not tell us the algorithm; try the common ones.
        for (String algorithm : List.of("EC", "RSA", "Ed25519")) {
            try {
                return KeyFactory.getInstance(algorithm).generatePrivate(spec);
            } catch (Exception ignored) {
                // try next algorithm
            }
        }
        throw new IllegalArgumentException("Unsupported PKCS#8 private key (not EC/RSA/Ed25519)");
    }

    private static String extractFirstBlock(String pem, String label) {
        Matcher m = BLOCK.matcher(pem);
        while (m.find()) {
            if (m.group(1).contains(label)) {
                return m.group(0);
            }
        }
        return null;
    }

    private static String extractBase64(String pem, String label) {
        Matcher m = BLOCK.matcher(pem);
        while (m.find()) {
            if (m.group(1).contains(label)) {
                return m.group(2).replaceAll("\\s", "");
            }
        }
        throw new IllegalArgumentException("No " + label + " block found");
    }

    private static String readString(Path path) {
        try {
            return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed reading PEM file: " + path, e);
        }
    }
}