// SPDX-License-Identifier: Apache-2.0
package com.tcpproxy.protocol;

import java.util.Map;
import java.util.Set;

/**
 * A single tunnel-protocol message. Sealed so the codec and handlers can pattern-match
 * exhaustively over every frame kind.
 *
 * <p>Control frames carry a JSON payload; the sole exception is {@link StreamData}, whose
 * payload is the raw byte stream (never JSON-encoded) so bulk transfer stays zero-overhead.
 * Every frame reports the {@code streamId} it belongs to ({@code 0} for connection-level
 * control frames).</p>
 */
public sealed interface Frame
        permits Frame.Hello, Frame.HelloAck, Frame.Register, Frame.RegisterAck, Frame.Unregister,
                Frame.StreamOpen, Frame.StreamData, Frame.StreamClose, Frame.StreamReset,
                Frame.WindowUpdate, Frame.Ping, Frame.Pong, Frame.Goodbye {

    /** Wire type of this frame. */
    FrameType type();

    /** Logical stream this frame belongs to; {@code 0} for connection-level control frames. */
    int streamId();

    // ---- Handshake -------------------------------------------------------------------

    /** Client → server handshake. Identity is also cryptographically bound by the mTLS cert. */
    record Hello(String clientId, int protocolVersion, Set<String> capabilities) implements Frame {
        @Override public FrameType type() { return FrameType.HELLO; }
        @Override public int streamId() { return 0; }
    }

    /** Server → client handshake acknowledgement. */
    record HelloAck(boolean accepted, String reason, long serverTimeMillis) implements Frame {
        @Override public FrameType type() { return FrameType.HELLO_ACK; }
        @Override public int streamId() { return 0; }
    }

    // ---- Service registration --------------------------------------------------------

    /**
     * Client → server request to expose a service.
     *
     * @param serviceName  stable name used with {@code clientId} to key sticky ids
     * @param kind         {@code "http"} or {@code "tcp"}
     * @param localPort    the port the client will dial on {@code localhost}
     * @param hostOverride HTTP-only: overrides the upstream {@code Host} header (may be null/blank)
     * @param settings     opaque per-service settings (timeouts, keep-alive, ...)
     */
    record Register(String serviceName, String kind, int localPort, String hostOverride,
                    Map<String, String> settings) implements Frame {
        @Override public FrameType type() { return FrameType.REGISTER; }
        @Override public int streamId() { return 0; }
    }

    /**
     * Server → client registration result.
     *
     * @param serviceName the service being acknowledged
     * @param uuid        stable public id used in {@code /{uuid}/...} routing
     * @param publicPort  auto-assigned public TCP port (null for http services)
     * @param sticky      true when the uuid/port were restored from a prior session
     */
    record RegisterAck(String serviceName, String uuid, Integer publicPort, boolean sticky) implements Frame {
        @Override public FrameType type() { return FrameType.REGISTER_ACK; }
        @Override public int streamId() { return 0; }
    }

    /** Client → server: remove a service mapping. */
    record Unregister(String serviceName) implements Frame {
        @Override public FrameType type() { return FrameType.UNREGISTER; }
        @Override public int streamId() { return 0; }
    }

    // ---- Stream lifecycle ------------------------------------------------------------

    /**
     * Server → client: a new external connection opened a stream.
     *
     * @param streamId      per-connection stream identifier
     * @param uuid          the target service's public id (client maps it to a local port)
     * @param remoteAddress the public caller's address, propagated as {@code X-Forwarded-For}
     */
    record StreamOpen(int streamId, String uuid, String remoteAddress) implements Frame {
        @Override public FrameType type() { return FrameType.STREAM_OPEN; }
    }

    /** Bidirectional payload bytes for a stream. The only frame whose payload is raw (not JSON). */
    record StreamData(int streamId, byte[] data) implements Frame {
        @Override public FrameType type() { return FrameType.STREAM_DATA; }
    }

    /** Bidirectional graceful end-of-stream. */
    record StreamClose(int streamId) implements Frame {
        @Override public FrameType type() { return FrameType.STREAM_CLOSE; }
    }

    /** Bidirectional abnormal stream termination. */
    record StreamReset(int streamId, String reason) implements Frame {
        @Override public FrameType type() { return FrameType.STREAM_RESET; }
    }

    /** Bidirectional per-stream flow-control credit (bytes the peer may now send). */
    record WindowUpdate(int streamId, int credit) implements Frame {
        @Override public FrameType type() { return FrameType.WINDOW_UPDATE; }
    }

    // ---- Keep-alive / shutdown -------------------------------------------------------

    /** Heartbeat request carrying a nonce to correlate the matching {@link Pong}. */
    record Ping(long nonce) implements Frame {
        @Override public FrameType type() { return FrameType.PING; }
        @Override public int streamId() { return 0; }
    }

    /** Heartbeat response echoing the ping nonce. */
    record Pong(long nonce) implements Frame {
        @Override public FrameType type() { return FrameType.PONG; }
        @Override public int streamId() { return 0; }
    }

    /** Graceful shutdown notice. */
    record Goodbye(String reason) implements Frame {
        @Override public FrameType type() { return FrameType.GOODBYE; }
        @Override public int streamId() { return 0; }
    }
}