// SPDX-License-Identifier: Apache-2.0
package com.tcpproxy.protocol;

/**
 * Wire type of a {@link Frame}. The numeric {@link #code()} is what travels on the wire;
 * the enum ordinal is intentionally <em>not</em> used so frame types can be reordered
 * without breaking compatibility.
 */
public enum FrameType {
    /** Client → server handshake (identity, protocol version, capabilities). */
    HELLO(1),
    /** Server → client handshake acknowledgement. */
    HELLO_ACK(2),
    /** Client → server: declare a service to expose. */
    REGISTER(3),
    /** Server → client: assigned uuid and/or public TCP port for a service. */
    REGISTER_ACK(4),
    /** Client → server: tear down a previously registered service. */
    UNREGISTER(5),

    /** Server → client: a new external connection arrived; opens a logical stream. */
    STREAM_OPEN(10),
    /** Bidirectional: payload bytes for a stream. */
    STREAM_DATA(11),
    /** Bidirectional: graceful end-of-stream (FIN). */
    STREAM_CLOSE(12),
    /** Bidirectional: abnormal stream termination (RST) with a reason. */
    STREAM_RESET(13),
    /** Bidirectional: per-stream flow-control credit replenishment. */
    WINDOW_UPDATE(14),

    /** Bidirectional heartbeat request. */
    PING(20),
    /** Bidirectional heartbeat response echoing the ping nonce. */
    PONG(21),

    /** Bidirectional graceful shutdown notice. */
    GOODBYE(30);

    private final byte code;

    FrameType(int code) {
        this.code = (byte) code;
    }

    /** The single byte written on the wire for this type. */
    public byte code() {
        return code;
    }

    /**
     * Resolves a wire byte back to its {@link FrameType}.
     *
     * @throws IllegalArgumentException if the byte does not map to a known type
     */
    public static FrameType fromCode(byte code) {
        for (FrameType t : values()) {
            if (t.code == code) {
                return t;
            }
        }
        throw new IllegalArgumentException("Unknown frame type code: " + code);
    }
}