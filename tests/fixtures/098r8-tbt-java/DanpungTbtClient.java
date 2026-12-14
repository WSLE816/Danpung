// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import android.net.Credentials;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Pre-migration oracle. Compiled only with the isolated socket fixture. */
public final class DanpungTbtClient implements Runnable {
    static final int SENT = 0, LOCAL = 1, UNKNOWN = -1;
    private static final String CONTROL = "/data/nemesis/danpung-control";
    private static final String NAME = "danpung.tbt.primary.v1";
    private static final long READY_NS = 25000000L, TOTAL_NS = 75000000L;
    private static final long BACKOFF_NS = 5000000000L;
    private static DanpungTbtClient active;
    private static volatile long retryAfter;

    private final File control;
    private final byte[] request;
    private final long started;
    private final Thread worker;
    private final Object closeLock = new Object();
    private volatile LocalSocket socket;
    // Exactly one side wins commit vs. cancellation. Never hold this monitor over I/O.
    private boolean cancelled, submitted, done;
    private int outcome = LOCAL;

    private DanpungTbtClient(File dir, byte[] data, long start) {
        control = dir;
        request = data;
        started = start;
        worker = new Thread(this, "Danpung-TBT");
        worker.setDaemon(true);
    }

    static byte[] encode(int type, int side, float direction, float distance,
                         int a5, int a6, int unit, int bar, int error) {
        return ByteBuffer.allocate(40).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(0x31505444) // DTP1
                .putInt(type).putInt(side).putInt(Float.floatToRawIntBits(direction))
                .putInt(Float.floatToRawIntBits(distance)).putInt(a5).putInt(a6)
                .putInt(unit).putInt(bar).putInt(error).array();
    }

    /** Positive means the original invocation is required. Zero alone permits a success receipt. */
    public static int submit(Object cluster, int type, int side, float direction, float distance,
                             int a5, int a6, int unit, int bar, int error) {
        if (cluster == null) return LOCAL;
        final File dir;
        final byte[] data;
        final long start = System.nanoTime();
        try {
            if (cooling(start)) return LOCAL;
            dir = new File(CONTROL);
            data = encode(type, side, direction, distance, a5, a6, unit, bar, error);
        } catch (Throwable ignored) { return LOCAL; }
        return exchange(dir, data, start);
    }

    static int submitClear(Object cluster) {
        return submit(cluster, 0, 0, 0f, 0f, -1, 0, 0, 0, -1);
    }

    private static boolean cooling(long now) {
        long until = retryAfter;
        return until != 0L && now - until < 0L;
    }

    static int exchange(File dir, byte[] data, long start) {
        final DanpungTbtClient task;
        try {
            task = new DanpungTbtClient(dir, data, start);
            synchronized (DanpungTbtClient.class) {
                if (active != null || cooling(start)) return LOCAL;
                active = task;
            }
        } catch (Throwable ignored) { return LOCAL; }
        try {
            task.worker.start();
        } catch (Throwable ignored) {
            task.retire();
            return LOCAL;
        }
        return task.await();
    }

    private void retire() {
        synchronized (DanpungTbtClient.class) {
            if (active == this) active = null;
        }
    }

    private int await() {
        boolean interrupted = false;
        int result;
        synchronized (this) {
            while (!done) {
                long remaining = TOTAL_NS - (System.nanoTime() - started);
                if (remaining <= 0L) break;
                try {
                    wait(remaining / 1000000L, (int) (remaining % 1000000L));
                } catch (InterruptedException stop) {
                    interrupted = true;
                    break;
                }
            }
            if (done) result = outcome;
            else {
                cancelled = true;
                result = submitted ? UNKNOWN : LOCAL;
                if (submitted) retryAfter = System.nanoTime() + BACKOFF_NS;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
        if (cancelled && socket != null) {
            // A connect or write can block even with SO_RCVTIMEO. Never close under the caller lock.
            try {
                Thread closer = new Thread(this, "Danpung-TBT-close");
                closer.setDaemon(true);
                closer.start();
            } catch (Throwable ignored) { }
        }
        return result;
    }

    private boolean enabled() {
        // DCore independently checks the current build token and ACC before accepting a request.
        return new File(control, "dev.mode").isFile()
                && !new File(control, "D.off").exists() && !new File(control, "D.off.safemode").exists()
                && !new File(control, "DCore.off").exists() && !new File(control, "DTbt.off").exists();
    }

    private synchronized boolean prepare(boolean commit) {
        if (cancelled || System.nanoTime() - started >= READY_NS) return false;
        if (commit) submitted = true;
        return true;
    }

    private int send() throws Exception {
        if (!enabled()) {
            retryAfter = System.nanoTime() + 1000000000L;
            return LOCAL;
        }
        LocalSocket s = new LocalSocket();
        socket = s;
        if (!prepare(false)) return LOCAL;
        s.connect(new LocalSocketAddress(NAME, LocalSocketAddress.Namespace.ABSTRACT));
        Credentials peer = s.getPeerCredentials();
        if (peer == null || peer.getUid() != 0) return LOCAL;
        // On KitKat the descriptor exists only after connect().
        s.setSoTimeout(50);
        DataInputStream in = new DataInputStream(s.getInputStream());
        if (in.readInt() != 0x44545231) return LOCAL; // DTR1, big-endian read
        OutputStream out = s.getOutputStream();
        if (!enabled() || !prepare(true)) return LOCAL;
        out.write(request);
        out.flush();
        int ack = in.read();
        if (ack == 0) return SENT;
        return ack == 1 || ack == 2 ? LOCAL : UNKNOWN;
    }

    public void run() {
        if (Thread.currentThread() != worker) {
            closeSocket(socket);
            return;
        }
        int status;
        try {
            status = send();
        } catch (Throwable failure) {
            status = submitted ? UNKNOWN : LOCAL;
        }
        synchronized (this) {
            if (!cancelled && status == UNKNOWN) retryAfter = System.nanoTime() + BACKOFF_NS;
            outcome = status;
            done = true;
            notifyAll();
        }
        try { closeSocket(socket); }
        finally { retire(); }
    }

    // KitKat LocalSocket can leave an internally created descriptor valid after close.
    // Serialize the deadline and normal close on the same descriptor, outside the task monitor.
    private void closeSocket(LocalSocket s) {
        if (s == null) return;
        // connect() can hold the socket monitor. The watchdog must not queue behind it.
        synchronized (closeLock) {
            FileDescriptor fd = null;
            try { fd = s.getFileDescriptor(); } catch (Throwable ignored) { }
            try { s.close(); } catch (Throwable ignored) { }
            if (fd == null || !fd.valid()) return;
            try {
                Class.forName("libcore.io.IoUtils").getMethod("closeQuietly", FileDescriptor.class)
                        .invoke(null, fd);
            } catch (Throwable ignored) { }
            if (!fd.valid()) return;
            try {
                Object os = Class.forName("libcore.io.Libcore").getField("os").get(null);
                Class.forName("libcore.io.Os").getMethod("close", FileDescriptor.class).invoke(os, fd);
            } catch (Throwable ignored) { }
        }
    }
}
