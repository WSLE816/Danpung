// SPDX-License-Identifier: GPL-3.0-or-later
package android.net;

import java.io.ByteArrayOutputStream;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** One deterministic, in-memory server for the primary turn transport. */
public final class LocalSocket {
    public static int uid, stalls, connects, closes, ack, writes, timeout;
    public static byte[] ready;
    public static ByteArrayOutputStream request;
    public static CountDownLatch reached, unblock, finished;
    private boolean closed;
    private int pos;

    public static void reset(int response) {
        uid = stalls = connects = closes = timeout = writes = 0;
        ack = response;
        ready = new byte[]{'D','T','R','1'};
        request = new ByteArrayOutputStream();
        reached = new CountDownLatch(1);
        unblock = new CountDownLatch(1);
        finished = new CountDownLatch(1);
    }

    private void waitAt(int phase) throws IOException {
        if (stalls != phase) return;
        reached.countDown();
        try {
            if (!unblock.await(3, TimeUnit.SECONDS)) throw new IOException("test timeout");
        } catch (InterruptedException ex) { throw new IOException(ex); }
    }

    public synchronized void connect(LocalSocketAddress address) throws IOException {
        if (!"danpung.tbt.primary.v1".equals(address.name)
                || address.space != LocalSocketAddress.Namespace.ABSTRACT) throw new IOException();
        connects++;
        waitAt(1);
    }

    public void setSoTimeout(int ms) {
        if (connects == 0) throw new IllegalStateException("timeout before connect");
        timeout = ms;
    }

    public Credentials getPeerCredentials() {
        return uid < 0 ? null : new Credentials(uid);
    }

    public InputStream getInputStream() {
        return new InputStream() {
            public int read() throws IOException {
                if (pos < ready.length) {
                    if (pos == 0) waitAt(2);
                    return ready[pos++] & 255;
                }
                if (pos < 4) return -1;
                waitAt(4);
                return ack;
            }
        };
    }

    public OutputStream getOutputStream() {
        return new OutputStream() {
            public void write(int b) throws IOException { throw new IOException("expected one request"); }
            public void write(byte[] data) throws IOException {
                writes++;
                waitAt(3);
                if (stalls == 5) throw new IOException("write outcome unknown");
                request.write(data, 0, data.length);
            }
        };
    }

    public FileDescriptor getFileDescriptor() { return null; }
    public void close() {
        if (!closed) {
            closed = true;
            closes++;
            unblock.countDown();
            finished.countDown();
        }
    }
}
