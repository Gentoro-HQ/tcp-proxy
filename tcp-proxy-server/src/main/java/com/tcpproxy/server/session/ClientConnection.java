// SPDX-License-Identifier: Apache-2.0
package com.tcpproxy.server.session;

import com.tcpproxy.protocol.Frame;
import io.netty.channel.Channel;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * One connected client's tunnel channel, plus its live streams. All server-originated streams
 * for this client are allocated and tracked here; frame sends are thread-safe (Netty channels
 * accept writes from any thread).
 */
public final class ClientConnection {

    private final String clientId;
    private final Channel channel;
    private final AtomicInteger streamIds = new AtomicInteger();
    private final Map<Integer, StreamHandler> streams = new ConcurrentHashMap<>();

    public ClientConnection(String clientId, Channel channel) {
        this.clientId = clientId;
        this.channel = channel;
    }

    public String clientId() {
        return clientId;
    }

    public Channel channel() {
        return channel;
    }

    /** Allocates a fresh, per-connection stream id. */
    public int nextStreamId() {
        return streamIds.incrementAndGet();
    }

    public void registerStream(int streamId, StreamHandler handler) {
        streams.put(streamId, handler);
    }

    public StreamHandler stream(int streamId) {
        return streams.get(streamId);
    }

    public StreamHandler removeStream(int streamId) {
        return streams.remove(streamId);
    }

    /** True when the tunnel channel can accept more writes without unbounded buffering. */
    public boolean writable() {
        return channel.isWritable();
    }

    /** Sends a frame down the tunnel. Safe to call from any thread. */
    public void send(Frame frame) {
        channel.writeAndFlush(frame);
    }

    /** Fails every open stream (client tunnel dropped). */
    public void failAllStreams(String reason) {
        for (Integer id : streams.keySet()) {
            StreamHandler handler = streams.remove(id);
            if (handler != null) {
                handler.onReset(reason);
            }
        }
    }
}