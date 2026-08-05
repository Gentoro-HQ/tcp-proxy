// SPDX-License-Identifier: Apache-2.0
package com.tcpproxy.common.util;

import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.Enumeration;

/**
 * Resolves a stable client identifier from the host's MAC address, as used for {@code client.id}.
 */
public final class MacAddress {

    private MacAddress() {
    }

    /**
     * Returns the first usable interface MAC formatted as {@code aa:bb:cc:dd:ee:ff}, or a
     * deterministic {@code host-<name>} fallback when no hardware address is available.
     */
    public static String resolve() {
        try {
            Enumeration<NetworkInterface> nics = NetworkInterface.getNetworkInterfaces();
            while (nics != null && nics.hasMoreElements()) {
                NetworkInterface nic = nics.nextElement();
                if (nic.isLoopback() || nic.isVirtual() || !nic.isUp()) {
                    continue;
                }
                byte[] mac = nic.getHardwareAddress();
                if (mac != null && mac.length == 6) {
                    return format(mac);
                }
            }
        } catch (SocketException ignored) {
            // fall through to hostname-based fallback
        }
        return "host-" + hostFallback();
    }

    private static String format(byte[] mac) {
        StringBuilder sb = new StringBuilder(17);
        for (int i = 0; i < mac.length; i++) {
            if (i > 0) {
                sb.append(':');
            }
            sb.append(String.format("%02x", mac[i]));
        }
        return sb.toString();
    }

    private static String hostFallback() {
        try {
            return java.net.InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            return "unknown";
        }
    }
}