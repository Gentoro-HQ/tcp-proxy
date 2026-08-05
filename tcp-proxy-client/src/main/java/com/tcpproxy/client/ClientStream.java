// SPDX-License-Identifier: Apache-2.0
package com.tcpproxy.client;

import com.tcpproxy.common.config.ClientConfig;
import com.tcpproxy.protocol.Frame;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.Arrays;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntConsumer;

/**
 * One logical stream bridged to a local upstream socket. A writer virtual thread drains inbound
 * tunnel bytes to the socket (so a slow upstream never blocks the shared tunnel reader), and a
 * reader virtual thread pumps the socket's response back as {@code STREAM_DATA} frames.
 *
 * <p>The reader is <strong>flow-controlled</strong>: it may only send up to its remaining credit,
 * which the server replenishes with {@code WINDOW_UPDATE} as it flushes bytes to the public client.
 * This gives true end-to-end backpressure and makes long-lived streaming responses (e.g. MCP SSE)
 * safe against unbounded buffering.</p>
 */
final class ClientStream {

    private static final Logger log = LoggerFactory.getLogger(ClientStream.class);
    /** Queue markers (compared by identity). */
    private static final byte[] HALF_CLOSE = new byte[0];
    private static final byte[] STOP = new byte[0];
    private static final int READ_BUFFER = 16 * 1024;
    /** Bytes the reader may send before the first server grant arrives. */
    static final int INITIAL_WINDOW = 256 * 1024;

    private final int streamId;
    private final Socket socket;
    private final FrameWriter writer;
    private final IntConsumer onClosed;
    private final BlockingQueue<byte[]> outbound = new LinkedBlockingQueue<>();
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private final Object creditLock = new Object();
    private long credit = INITIAL_WINDOW;

    private ClientStream(int streamId, Socket socket, FrameWriter writer, IntConsumer onClosed) {
        this.streamId = streamId;
        this.socket = socket;
        this.writer = writer;
        this.onClosed = onClosed;
    }

    /** Connects to {@code localhost:<service.port>} and starts both pump threads. */
    static ClientStream open(int streamId, ClientConfig.ServiceConfig service,
                             FrameWriter writer, IntConsumer onClosed) throws IOException {
        Socket socket = new Socket();
        socket.setTcpNoDelay(true);
        socket.setKeepAlive(service.settingBool("keep-alive", false));
        int connectTimeout = service.settingInt("connection-timeout", 10_000);
        socket.connect(new InetSocketAddress("localhost", service.port()), connectTimeout);

        ClientStream stream = new ClientStream(streamId, socket, writer, onClosed);
        Thread.ofVirtual().name("stream-" + streamId + "-writer").start(stream::runWriter);
        Thread.ofVirtual().name("stream-" + streamId + "-reader").start(stream::runReader);
        return stream;
    }

    /** Inbound tunnel bytes destined for the upstream. */
    void deliver(byte[] data) {
        if (!closed.get()) {
            outbound.add(data);
        }
    }

    /** Server finished sending on this stream: half-close our write side to the upstream. */
    void halfCloseWrite() {
        if (!closed.get()) {
            outbound.add(HALF_CLOSE);
        }
    }

    /** Server granted more send credit (it has drained bytes to the public client). */
    void grantCredit(long bytes) {
        synchronized (creditLock) {
            credit += bytes;
            creditLock.notifyAll();
        }
    }

    /** Abnormal termination requested by the server (RST) or tunnel loss. */
    void abort() {
        close();
    }

    private void runWriter() {
        try {
            OutputStream out = socket.getOutputStream();
            while (true) {
                byte[] item = outbound.take();
                if (item == STOP) {
                    return;
                }
                if (item == HALF_CLOSE) {
                    try {
                        socket.shutdownOutput();
                    } catch (IOException ignored) {
                        // upstream already gone
                    }
                    continue;
                }
                out.write(item);
                out.flush();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            writer.writeQuietly(new Frame.StreamReset(streamId, "upstream write failed: " + e.getMessage()));
            close();
        }
    }

    private void runReader() {
        byte[] buffer = new byte[READ_BUFFER];
        try {
            InputStream in = socket.getInputStream();
            while (true) {
                int limit = awaitCredit(buffer.length);
                if (limit < 0) {
                    return; // stream closed while waiting
                }
                int n = in.read(buffer, 0, limit);
                if (n == -1) {
                    writer.write(new Frame.StreamClose(streamId)); // upstream EOF
                    return;
                }
                consumeCredit(n);
                writer.write(new Frame.StreamData(streamId, Arrays.copyOf(buffer, n)));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            writer.writeQuietly(new Frame.StreamReset(streamId, "upstream read failed: " + e.getMessage()));
        } finally {
            close();
        }
    }

    /** Blocks until credit is available, returning how many bytes may be read (or -1 if closed). */
    private int awaitCredit(int max) throws InterruptedException {
        synchronized (creditLock) {
            while (credit <= 0 && !closed.get()) {
                creditLock.wait();
            }
            if (closed.get()) {
                return -1;
            }
            return (int) Math.min(max, credit);
        }
    }

    private void consumeCredit(int n) {
        synchronized (creditLock) {
            credit -= n;
        }
    }

    private void close() {
        if (closed.compareAndSet(false, true)) {
            outbound.add(STOP);
            synchronized (creditLock) {
                creditLock.notifyAll(); // wake a reader blocked on credit
            }
            try {
                socket.close();
            } catch (IOException ignored) {
                // best effort
            }
            onClosed.accept(streamId);
            log.debug("Closed stream {}", streamId);
        }
    }
}