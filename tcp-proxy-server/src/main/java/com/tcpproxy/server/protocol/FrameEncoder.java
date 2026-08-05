// SPDX-License-Identifier: Apache-2.0
package com.tcpproxy.server.protocol;

import com.tcpproxy.protocol.Frame;
import com.tcpproxy.protocol.FrameCodec;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.MessageToByteEncoder;

/**
 * Netty outbound encoder that serializes {@link Frame}s to the tunnel wire format.
 */
public final class FrameEncoder extends MessageToByteEncoder<Frame> {

    @Override
    protected void encode(ChannelHandlerContext ctx, Frame msg, ByteBuf out) {
        out.writeBytes(FrameCodec.encode(msg));
    }
}