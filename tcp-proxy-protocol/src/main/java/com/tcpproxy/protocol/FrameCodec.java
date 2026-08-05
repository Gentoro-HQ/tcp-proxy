// SPDX-License-Identifier: Apache-2.0
package com.tcpproxy.protocol;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInput;
import java.io.DataInputStream;
import java.io.DataOutput;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.UncheckedIOException;

/**
 * Encodes and decodes {@link Frame}s to and from the tunnel wire format. The codec is
 * transport-agnostic (no Netty on the API) — the server wraps it in a Netty pipeline and the
 * client drives it directly over blocking streams.
 *
 * <p>Wire layout (big-endian):</p>
 * <pre>
 *   magic(2)=0x54,0x50 | version(1) | type(1) | flags(1) | streamId(4) | length(4) | payload(length)
 * </pre>
 *
 * <p>Every control frame carries a compact JSON payload; {@link Frame.StreamData} alone carries
 * the raw byte stream so bulk transfer incurs no encoding overhead.</p>
 */
public final class FrameCodec {

    /** ASCII "TP". */
    public static final int MAGIC = 0x5450;
    public static final byte VERSION = 1;
    /** Fixed header size in bytes. */
    public static final int HEADER_LENGTH = 13;
    /** Byte offset of the 4-byte payload length field (used by Netty's frame decoder). */
    public static final int LENGTH_FIELD_OFFSET = 9;
    /** Hard cap on a single frame payload (16 MiB) to bound memory on malformed input. */
    public static final int MAX_PAYLOAD = 16 * 1024 * 1024;

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    private FrameCodec() {
    }

    /** Serializes a frame to a standalone byte array. */
    public static byte[] encode(Frame frame) {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(HEADER_LENGTH + 64);
        try {
            writeTo(new DataOutputStream(buffer), frame);
        } catch (IOException e) {
            throw new UncheckedIOException(e); // ByteArrayOutputStream never throws
        }
        return buffer.toByteArray();
    }

    /** Deserializes a frame from a complete frame byte array (header + payload). */
    public static Frame decode(byte[] fullFrame) {
        try {
            return readFrom(new DataInputStream(new ByteArrayInputStream(fullFrame)));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Writes one frame to a blocking output. */
    public static void writeTo(DataOutput out, Frame frame) throws IOException {
        byte[] payload = (frame instanceof Frame.StreamData data)
                ? data.data()
                : toJson(frame);
        if (payload.length > MAX_PAYLOAD) {
            throw new IOException("Frame payload exceeds max size: " + payload.length);
        }
        out.writeShort(MAGIC);
        out.writeByte(VERSION);
        out.writeByte(frame.type().code());
        out.writeByte(0); // flags reserved
        out.writeInt(frame.streamId());
        out.writeInt(payload.length);
        out.write(payload);
    }

    /**
     * Reads exactly one frame from a blocking input.
     *
     * @throws EOFException if the stream ends before a full frame is available
     */
    public static Frame readFrom(DataInput in) throws IOException {
        int magic = in.readUnsignedShort();
        if (magic != MAGIC) {
            throw new IOException("Bad frame magic: 0x" + Integer.toHexString(magic));
        }
        byte version = in.readByte();
        if (version != VERSION) {
            throw new IOException("Unsupported protocol version: " + version);
        }
        FrameType type = FrameType.fromCode(in.readByte());
        in.readByte(); // flags, reserved
        int streamId = in.readInt();
        int length = in.readInt();
        if (length < 0 || length > MAX_PAYLOAD) {
            throw new IOException("Illegal frame length: " + length);
        }
        byte[] payload = new byte[length];
        in.readFully(payload);
        return fromParts(type, streamId, payload);
    }

    /** Reconstructs a frame from a decoded header + payload; {@code streamId} authoritative for DATA frames. */
    public static Frame fromParts(FrameType type, int streamId, byte[] payload) throws IOException {
        if (type == FrameType.STREAM_DATA) {
            return new Frame.StreamData(streamId, payload);
        }
        return MAPPER.readValue(payload, classFor(type));
    }

    private static byte[] toJson(Frame frame) throws IOException {
        return MAPPER.writeValueAsBytes(frame);
    }

    private static Class<? extends Frame> classFor(FrameType type) {
        return switch (type) {
            case HELLO -> Frame.Hello.class;
            case HELLO_ACK -> Frame.HelloAck.class;
            case REGISTER -> Frame.Register.class;
            case REGISTER_ACK -> Frame.RegisterAck.class;
            case UNREGISTER -> Frame.Unregister.class;
            case STREAM_OPEN -> Frame.StreamOpen.class;
            case STREAM_CLOSE -> Frame.StreamClose.class;
            case STREAM_RESET -> Frame.StreamReset.class;
            case WINDOW_UPDATE -> Frame.WindowUpdate.class;
            case PING -> Frame.Ping.class;
            case PONG -> Frame.Pong.class;
            case GOODBYE -> Frame.Goodbye.class;
            case STREAM_DATA -> throw new IllegalStateException("STREAM_DATA is decoded from raw bytes");
        };
    }
}