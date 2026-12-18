/*
 * ShareBridge - Android local-network file transfer
 * Copyright (C) 2026 liufan-eats-code
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */
package com.sharebridge.app;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;

/**
 * Line-oriented control channel layered on one blocking SocketChannel.
 *
 * Every control frame is a single line terminated by \n: "CMD payload...".
 * Payload strings are %-escaped so spaces/newlines cannot break framing.
 *
 * IMPORTANT: the line reader keeps its own byte buffer instead of wrapping the
 * socket in a BufferedReader. A BufferedReader may read ahead past the "OK n"
 * line into the binary range payload, which would silently corrupt transfers.
 * {@link #readRaw(ByteBuffer)} drains exactly what the line reader buffered
 * before reading from the channel, so control and data can share a connection.
 */
public final class LineChannel implements Closeable {
    public static final int HANDSHAKE = 22; // bytes of "sharebridge/channel/v2|"

    private final SocketChannel channel;
    private final ByteBuffer in = ByteBuffer.allocate(128 * 1024);

    public LineChannel(SocketChannel channel) throws IOException {
        this.channel = channel;
        channel.socket().setTcpNoDelay(true);
        try { channel.socket().setSendBufferSize(2 * 1024 * 1024); } catch (Exception ignored) { }
        try { channel.socket().setReceiveBufferSize(2 * 1024 * 1024); } catch (Exception ignored) { }
        in.limit(0);
    }

    public SocketChannel channel() { return channel; }

    /** Sends {@code s} verbatim and flushes. */
    public void sendRaw(String s) throws IOException {
        // Scene pushes control lines from several threads at once
        // (parallel digesters emit HASH while the transfer thread writes
        // DONE/SKIP). A half-written line would desync the peer reader,
        // so one line is made atomic here instead of per call site.
        synchronized (this) {
            writeFully(ByteBuffer.wrap(s.getBytes(StandardCharsets.UTF_8)));
        }
    }

    public void send(String line) throws IOException {
        sendRaw(line + "\n");
    }

    private void writeFully(ByteBuffer b) throws IOException {
        while (b.hasRemaining()) {
            int n = channel.write(b);
            if (n < 0) throw new IOException("peer closed");
        }
    }

    /** Reads one line; returns null at clean EOF. */
    public String read() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(128);
        while (true) {
            if (!in.hasRemaining()) {
                in.clear();
                int r = channel.read(in);
                if (r < 0) return out.size() == 0 ? null : new String(out.toByteArray(), StandardCharsets.UTF_8);
                if (r == 0) continue;
                in.flip();
            }
            byte b = in.get();
            if (b == '\n') {
                String s = new String(out.toByteArray(), StandardCharsets.UTF_8);
                if (s.endsWith("\r")) s = s.substring(0, s.length() - 1);
                return s;
            }
            out.write(b);
            if (out.size() > 8192) throw new IOException("line too long");
        }
    }

    public String readRequired() throws IOException {
        String s = read();
        if (s == null) throw new IOException("peer closed");
        return s;
    }

    /**
     * Reads binary payload bytes. Any bytes the line reader already pulled
     * into its buffer are returned first, so no data is lost between an
     * "OK n" control line and the raw range bytes that follow it.
     */
    public int readRaw(ByteBuffer dst) throws IOException {
        int total = 0;
        if (in.hasRemaining()) {
            int n = Math.min(in.remaining(), dst.remaining());
            int oldLimit = in.limit();
            in.limit(in.position() + n);
            dst.put(in);
            in.limit(oldLimit);
            total += n;
        }
        if (dst.hasRemaining()) {
            int r = channel.read(dst);
            if (r < 0) return total == 0 ? -1 : total;
            total += r;
        }
        return total;
    }

    @Override
    public void close() {
        try { channel.close(); } catch (Exception ignored) { }
    }

    public static SocketChannel connectChannel(String host, int port, int timeoutMs) throws IOException {
        SocketChannel ch = SocketChannel.open();
        try {
            ch.configureBlocking(true);
            ch.socket().setTcpNoDelay(true);
            // 2 MB windows: with 512 KB the receiver's write stalls shrink the
            // TCP window and throttle the sender on fast links. Set before
            // connect so window scaling negotiates the larger size.
            ch.socket().setReceiveBufferSize(2 * 1024 * 1024);
            ch.socket().setSendBufferSize(2 * 1024 * 1024);
            ch.socket().connect(new InetSocketAddress(host, port), timeoutMs);
            return ch;
        } catch (IOException e) {
            try { ch.close(); } catch (IOException ignored) { }
            throw e;
        }
    }
}
