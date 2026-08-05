// SPDX-License-Identifier: Apache-2.0
package com.tcpproxy.server.protocol;

import com.tcpproxy.protocol.Frame;
import com.tcpproxy.protocol.FrameCodec;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.ByteToMessageDecoder;
import io.netty.handler.codec.CorruptedFrameException;

import java.util.List;

/**
 * Netty inbound decoder that turns the tunnel byte stream into {@link Frame}s using the shared
 * {@link FrameCodec}. Waits for a full frame before emitting, so callers see whole messages.
 */
public final class FrameDecoder extends ByteToMessageDecoder {

    @Override
    protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) {
        while (in.readableBytes() >= FrameCodec.HEADER_LENGTH) {
            int length = in.getInt(in.readerIndex() + FrameCodec.LENGTH_FIELD_OFFSET);
            if (length < 0 || length > FrameCodec.MAX_PAYLOAD) {
                throw new CorruptedFrameException("Illegal frame length: " + length);
            }
            int total = FrameCodec.HEADER_LENGTH + length;
            if (in.readableBytes() < total) {
                return; // wait for the rest of the frame
            }
            byte[] frame = new byte[total];
            in.readBytes(frame);
            out.add(FrameCodec.decode(frame));
        }
    }
}