// SPDX-License-Identifier: Apache-2.0
package com.tcpproxy.client;

import com.tcpproxy.protocol.Frame;
import com.tcpproxy.protocol.FrameCodec;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;

/**
 * Serializes tunnel frames onto the single mTLS connection. Many virtual threads (stream pumps,
 * the heartbeat) write concurrently, so every send is synchronized to keep frames intact.
 */
final class FrameWriter {

    private final DataOutputStream out;

    FrameWriter(OutputStream socketOut) {
        this.out = new DataOutputStream(new BufferedOutputStream(socketOut));
    }

    synchronized void write(Frame frame) throws IOException {
        FrameCodec.writeTo(out, frame);
        out.flush();
    }

    /** Best-effort send that swallows I/O errors (used on teardown paths). */
    void writeQuietly(Frame frame) {
        try {
            write(frame);
        } catch (IOException ignored) {
            // the connection is going away anyway
        }
    }
}