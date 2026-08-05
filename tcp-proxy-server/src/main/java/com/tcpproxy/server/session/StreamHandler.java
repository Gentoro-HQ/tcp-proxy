// SPDX-License-Identifier: Apache-2.0
package com.tcpproxy.server.session;

/**
 * Sink for the client → server half of a logical stream. Each open stream on a
 * {@link ClientConnection} has exactly one handler; the tunnel dispatches inbound
 * {@code STREAM_DATA}/{@code STREAM_CLOSE}/{@code STREAM_RESET} frames to it.
 *
 * <p>Implementations: an HTTP exchange (accumulates the upstream response) or a raw-TCP bridge
 * (writes bytes straight to the public connection).</p>
 */
public interface StreamHandler {

    /** Bytes arrived from the client for this stream. */
    void onData(byte[] data);

    /** The client half-closed / finished this stream (graceful FIN). */
    void onClose();

    /** The stream failed abnormally (RST) or the client tunnel dropped. */
    void onReset(String reason);
}