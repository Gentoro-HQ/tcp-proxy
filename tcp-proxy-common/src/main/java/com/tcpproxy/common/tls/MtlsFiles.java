// SPDX-License-Identifier: Apache-2.0
package com.tcpproxy.common.tls;

/**
 * File locations for a mutual-TLS identity, shared by the server tunnel listener and the client.
 *
 * @param trustStorePem PEM file with the CA certificate(s) used to validate the peer
 * @param certPem       PEM file with this side's certificate chain
 * @param keyPem        PEM file with this side's PKCS#8 private key
 */
public record MtlsFiles(String trustStorePem, String certPem, String keyPem) {
}