// SPDX-License-Identifier: GPL-3.0-or-later
// Adapted 2026-11-11 for Danpung from CPUL ClusterSink and UiSyncChannel.
// Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI).
package kr.danpung.cpc;

import android.os.SystemClock;
import android.util.Log;
import java.io.File;
import java.io.InputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Arrays;

import kr.danpung.dnative.DCarPlayBridge;

/** Two bounded, local-link listeners required by the phone's theme layout. */
final class ThemeChannels {
    /** lane 3 (7135): libDCarPlay.so's in-memory key and AEAD slot, wiped on disconnect. */
    static final int SYNC_LANE = 3;
    static final int MAX_FRAME_PAYLOAD = 0x4000;
    /** Active-send poll period when no policy/day-night kick arrives (the center DDP retry clock). */
    static final long UI_SYNC_POLL_MS = 250L;
    /** libDCarPlay.so UI_SYNC_OUT_MAX: one poll never produces more. */
    static final int UI_SYNC_POLL_BYTES = 8192;
    private static final Object SYNC_CIPHER_LOCK = new Object();
    private static long syncCipherGen;
    private static final long[] SYNC_CIPHER_GEN_CELL = new long[1];
    private static int uiSyncSeq;

    final Listener cluster;
    final Listener sync;

    ThemeChannels(File dir) {
        cluster = new Listener(dir, 7132, false);
        sync = new Listener(dir, 7135, true);
    }

    void start() { cluster.start(); sync.start(); }
    boolean ready() { return cluster.server != null && sync.server != null; }
    boolean alive() { return cluster.isAlive() && sync.isAlive(); }
    void endSession() { cluster.endSession(); sync.endSession(); cluster.count = new Count(); sync.count = new Count(); }
    void close() { cluster.shutdown(); sync.shutdown(); }

    static final class Count {
        volatile int accepted, refused, key = -1, resets, ready, messages;
        volatile long bytes;
    }

    static final class Listener extends Thread {
        final File dir;
        final int port;
        final boolean uiSync;
        volatile ServerSocket server;
        volatile boolean running = true;
        volatile Count count = new Count();
        Socket current;
        private long currentCipherGen;

        Listener(File dir, int port, boolean uiSync) {
            super("danpung-theme-" + port);
            this.dir = dir;
            this.port = port;
            this.uiSync = uiSync;
            setDaemon(true);
        }

        void endSession() {
            long[] endGen = new long[1];
            Socket old = detachSession(endGen);
            // Only the lane generation captured with the detached socket is retired: a connection that was accepted
            // and installed its own cipher after the detach keeps its keys and its pump.
            if (uiSync) retireSyncCipher(endGen[0]);
            if (old != null) VsChannel.close(old);
        }

        /**
         * Detaches the current socket. For the 7135 listener the lane generation is captured in the same critical
         * section (SYNC_CIPHER_LOCK, then this monitor: the order serveSync uses), so endGen[0] is the generation the
         * detached session may own and never one installed afterwards.
         */
        Socket detachSession(long[] endGen) {
            if (!uiSync) {
                synchronized (this) {
                    Socket old = current;
                    current = null;
                    return old;
                }
            }
            synchronized (SYNC_CIPHER_LOCK) {
                synchronized (this) {
                    Socket old = current;
                    current = null;
                    endGen[0] = currentCipherGen;
                    currentCipherGen = 0L;
                    return old;
                }
            }
        }

        synchronized void clearCurrent(Socket sock) {
            if (current == sock) {
                current = null;
                currentCipherGen = 0L;
            }
        }

        void shutdown() {
            synchronized (this) {
                running = false;
            }
            endSession();
            ServerSocket s = server;
            if (s != null) try { s.close(); } catch (IOException ignored) { }
            server = null;
        }

        @Override public void run() {
            ServerSocket s = null;
            try {
                s = new ServerSocket();
                s.setReuseAddress(true);
                s.bind(new InetSocketAddress(port));
                if (!running) return;
                server = s;
                while (running) {
                    final Socket sock = s.accept();
                    if (!running || !DanpungTheme.enabled() || !VsChannel.localPeer(sock)) {
                        VsChannel.close(sock);
                        count.refused++;
                        continue;
                    }
                    VsChannel.configureSocket(sock);
                    synchronized (this) {
                        if (!running) {
                            VsChannel.close(sock);
                            break;
                        }
                        if (current != null) {
                            VsChannel.close(current);
                            current = null;
                        }
                        current = sock;
                        currentCipherGen = 0L;
                    }
                    final Count seen = count;
                    seen.accepted++;
                    Thread connection = new Thread("danpung-theme-connection-" + port) {
                        @Override public void run() {
                            try {
                                if (uiSync) serveSync(sock, dir, seen, Listener.this);
                                else drain(sock, seen);
                            } catch (OutOfMemoryError exhausted) {
                                DanpungTheme.log("theme stream closed: low memory");
                            } catch (Exception e) {
                                DanpungTheme.log("theme stream " + port + " ended: " + e.getClass().getSimpleName());
                            } finally {
                                clearCurrent(sock);
                                VsChannel.close(sock);
                            }
                        }
                    };
                    connection.setDaemon(true);
                    connection.start();
                }
            } catch (Exception e) {
                if (running) DanpungTheme.log("theme listener " + port + " unavailable");
            } finally {
                synchronized (this) {
                    running = false;
                }
                server = null;
                if (s != null) try { s.close(); } catch (IOException ignored) { }
                endSession();
            }
        }
    }

    static void drain(Socket sock, Count seen) throws IOException {
        InputStream in = sock.getInputStream();
        byte[] buffer = new byte[65536];
        int got;
        while ((got = in.read(buffer)) >= 0) seen.bytes += got;
    }

    static void serveSync(Socket sock, File dir) throws IOException {
        serveSync(sock, dir, new Count(), null);
    }

    static void serveSync(Socket sock, File dir, Count seen) throws IOException {
        serveSync(sock, dir, seen, null);
    }

    /**
     * 64-byte key pair (readKey[0..32] + writeKey[32..64]) for this connection, or null.
     * The in-memory key comes first; the 72-byte r1 key file is read only by host JVM tests (VsChannel.hostKeyFiles).
     */
    static byte[] syncKeys(File dir) throws IOException {
        byte[] keys64 = new byte[DCarPlayBridge.KEY_BYTES];
        boolean ok = false;
        try {
            if (DCarPlayBridge.takeStreamKey(SYNC_LANE, keys64) == DCarPlayBridge.KEY_BYTES) {
                ok = true;
                return keys64;
            }
            if (!VsChannel.hostKeyFiles) return null;
            DCarPlayBridge.tryInstallHostStreamEngine();
            if (DCarPlayBridge.takeStreamKey(SYNC_LANE, keys64) == DCarPlayBridge.KEY_BYTES) {
                ok = true;
                return keys64;
            }
            byte[] keys = dir == null ? null : StartSession.readBounded(new File(dir, "danpung-theme.key"), 72);
            if (keys == null && dir != null) {
                keys = StartSession.readBounded(new File(dir, DanpungTheme.KEY), 72);
            }
            if (keys == null || keys.length != 72) {
                if (keys != null) Arrays.fill(keys, (byte) 0);
                return null;
            }
            try {
                System.arraycopy(keys, 8, keys64, 0, DCarPlayBridge.KEY_BYTES);
            } finally {
                Arrays.fill(keys, (byte) 0);
            }
            ok = true;
            return keys64;
        } finally {
            if (!ok) Arrays.fill(keys64, (byte) 0);
        }
    }

    /**
     * Installs this connection's keys on lane 3 and reopens the native uiSync state, unless {@code sock} is no longer
     * the listener's current socket. Returns the connection's lane generation (0 when no cipher was installed); the cipher
     * result is stored in {@code rc[0]}.
     */
    static long installSyncCipher(Listener owner, Socket sock, byte[] keys64, int[] rc) {
        synchronized (SYNC_CIPHER_LOCK) {
            synchronized (owner != null ? owner : SYNC_CIPHER_LOCK) {
                if (!canInstallSyncCipher(owner, sock)) return 0L;
                return installSyncCipherLocked(owner, keys64, rc);
            }
        }
    }

    /** Called with the socket's listener monitor held during eligibility, key take and install. */
    private static boolean canInstallSyncCipher(Listener owner, Socket sock) {
        if (sock.isClosed()) return false;
        return owner == null || (owner.running && owner.current == sock);
    }

    private static long installSyncCipherLocked(Listener owner, byte[] keys64, int[] rc) {
        long gen = ++syncCipherGen;
        SYNC_CIPHER_GEN_CELL[0] = gen;
        rc[0] = DCarPlayBridge.streamCipherInit(SYNC_LANE, keys64);
        if (rc[0] < 0) {
            retireSyncCipher(gen);
            return 0L;
        }
        if (owner != null) owner.currentCipherGen = gen;
        DCarPlayBridge.uiSyncStep(0, null, 0, 0, null);
        return gen;
    }

    /**
     * Retires lane 3 (new generation, cipher and key wiped) only if {@code endGen} is still the current generation.
     * A stale end (a session that was already replaced) leaves the newer connection's cipher untouched.
     */
    static boolean retireSyncCipher(long endGen) {
        synchronized (SYNC_CIPHER_LOCK) {
            if (endGen == 0L || syncCipherGen != endGen) return false;
            long next = ++syncCipherGen;
            SYNC_CIPHER_GEN_CELL[0] = next;
            DCarPlayBridge.streamCipherInit(SYNC_LANE, null);
            return true;
        }
    }

    /** Current lane 3 generation (host tests). */
    static long syncCipherGeneration() {
        synchronized (SYNC_CIPHER_LOCK) {
            return syncCipherGen;
        }
    }

    private static synchronized int nextUiSyncSeq() {
        if (uiSyncSeq >= CpLayoutDiag.MAX) uiSyncSeq = 0;
        return ++uiSyncSeq;
    }

    private static boolean isUiSyncLogEnabled() {
        try {
            Class<?> props = Class.forName("android.os.SystemProperties");
            try {
                Object v = props.getMethod("getInt", String.class, Integer.TYPE)
                        .invoke(null, "persist.danpung.log", Integer.valueOf(0));
                return Integer.valueOf(1).equals(v);
            } catch (NoSuchMethodException fallback) {
                Object s = props.getMethod("get", String.class).invoke(null, "persist.danpung.log");
                return "1".equals(s);
            }
        } catch (Throwable unavailable) {
            return false;
        }
    }

    /**
     * Splits a uiSync step/poll output ({@code [8-byte header][u32 LE len][frame]...}) exactly: the declared count
     * must consume all {@code n} bytes. Nothing is returned (so nothing is sent) unless the whole output is valid.
     */
    static byte[][] replies(byte[] out, int n, int count) throws IOException {
        if (n < 8 || n > out.length || count < 0) throw new IOException("invalid uiSync output");
        byte[][] frames = new byte[count][];
        int pos = 8;
        for (int i = 0; i < count; i++) {
            if (n - pos < 4) throw new IOException("truncated uiSync reply header");
            int answerLen = (out[pos] & 255)
                    | ((out[pos + 1] & 255) << 8)
                    | ((out[pos + 2] & 255) << 16)
                    | ((out[pos + 3] & 255) << 24);
            pos = pos + 4;
            if (answerLen < 0 || answerLen > n - pos) {
                throw new IOException("invalid uiSync reply length");
            }
            frames[i] = Arrays.copyOfRange(out, pos, pos + answerLen);
            pos = pos + answerLen;
        }
        if (pos != n) throw new IOException("uiSync output length mismatch");
        return frames;
    }

    /**
     * One active-send poll for this connection. Returns false when the pump should stop: a newer connection owns the
     * lane, the socket is closed, or the engine does not support active sends (negative result).
     */
    static boolean pollUiSync(Socket sock, VsChannel.Writer writer, Object txLock, long myGen, byte[] out,
                              boolean kicked) throws IOException {
        synchronized (txLock) {
            int n;
            synchronized (SYNC_CIPHER_LOCK) {
                if (syncCipherGen != myGen || sock.isClosed()) return false;
                n = DCarPlayBridge.uiSyncPoll(out, kicked);
            }
            if (n < 0) return false;
            byte[][] answers = replies(out, n, out[6] & 255);
            for (int i = 0; i < answers.length; i++) {
                writer.send(VsChannel.pack(VsChannel.ASYNC, VsChannel.COMMAND, 0, answers[i]));
            }
            return true;
        }
    }

    /**
     * The pump's periodic deadline on the monotonic clock. Kicks are answered at once without touching it, so a burst of
     * kicks (e.g. every 45 ms) cannot starve the UI_SYNC_POLL_MS retry clock: the timer poll still runs on schedule.
     */
    static final class PollClock {
        static final int IDLE = 0;
        static final int KICKED = 1;
        static final int TIMER = 2;
        private long deadline;

        PollClock(long now) {
            deadline = now + UI_SYNC_POLL_MS;
        }

        /** Milliseconds until the next timer poll (0 when it is due). */
        long waitMs(long now) {
            long left = deadline - now;
            return left > 0L ? left : 0L;
        }

        /**
         * After a wake-up at {@code now}: TIMER when the periodic deadline has passed (it then advances by one period,
         * without catch-up bursts after a stall), KICKED for a kick before the deadline, IDLE for a spurious wake-up.
         */
        int onWake(long now, boolean kicked) {
            if (now - deadline >= 0L) {
                long next = deadline + UI_SYNC_POLL_MS;
                deadline = next - now > 0L ? next : now + UI_SYNC_POLL_MS;
                return TIMER;
            }
            return kicked ? KICKED : IDLE;
        }
    }

    /**
     * Center DDP sender for one 7135 connection: wakes on a policy/day-night kick or every UI_SYNC_POLL_MS (retry
     * clock, kept on SystemClock.elapsedRealtime) and sends the RequestLayout the native queue produced through this
     * connection's only writer. A short or failed write closes the connection; a stale generation or an unsupported
     * engine just ends the thread.
     */
    static Thread startUiSyncPump(final Socket sock, final VsChannel.Writer writer, final Object txLock,
                                  final long myGen) {
        Thread pump = new Thread("danpung-theme-uisync-tx") {
            @Override public void run() {
                byte[] out = new byte[UI_SYNC_POLL_BYTES];
                try {
                    long kick = DCarPlayBridge.uiSyncKickCount();
                    PollClock clock = new PollClock(SystemClock.elapsedRealtime());
                    boolean kicked = false;
                    while (pollUiSync(sock, writer, txLock, myGen, out, kicked)) {
                        int action = PollClock.IDLE;
                        while (action == PollClock.IDLE) {
                            long wait = clock.waitMs(SystemClock.elapsedRealtime());
                            long next = wait > 0L
                                    ? DCarPlayBridge.awaitUiSyncKick(kick, wait)
                                    : DCarPlayBridge.uiSyncKickCount();
                            boolean woke = next != kick;
                            kick = next;
                            action = clock.onWake(SystemClock.elapsedRealtime(), woke);
                        }
                        kicked = action == PollClock.KICKED;
                    }
                } catch (InterruptedException stopped) {
                    // The connection ended.
                } catch (IOException failed) {
                    VsChannel.close(sock);
                } catch (OutOfMemoryError exhausted) {
                    VsChannel.close(sock);
                } catch (RuntimeException unexpected) {
                    VsChannel.close(sock);
                }
            }
        };
        pump.setDaemon(true);
        try {
            pump.start();
        } catch (Throwable unavailable) {
            return null;
        }
        return pump;
    }

    static void serveSync(Socket sock, File dir, Count seen, Listener owner) throws IOException {
        long myGen = 0L;
        Thread pump = null;
        try {
            int[] initRc = new int[1];
            // Keep the destructive take and native REOPEN together for this socket.
            synchronized (SYNC_CIPHER_LOCK) {
                synchronized (owner != null ? owner : SYNC_CIPHER_LOCK) {
                    if (!canInstallSyncCipher(owner, sock)) return;
                    byte[] keys64 = syncKeys(dir);
                    seen.key = keys64 != null ? 1 : 0;
                    if (keys64 == null) return;
                    try {
                        myGen = installSyncCipherLocked(owner, keys64, initRc);
                    } finally {
                        Arrays.fill(keys64, (byte) 0);
                    }
                }
            }
            if (initRc[0] < 0) throw new IOException("theme cipher unavailable");
            if (myGen == 0L) return;
            // The uiSync lane is up: libDCarPlay.so re-sends the appearance for this session (ui_sync_event=1).
            CarPlayPolicy.lane3Opened();
            CpLayoutDiag.cpDispStage5(1, 0, 0, 0, -1);

            InputStream in = sock.getInputStream();
            VsChannel.Writer writer = new VsChannel.Writer(
                    sock, sock.getOutputStream(), SYNC_LANE, SYNC_CIPHER_LOCK, SYNC_CIPHER_GEN_CELL, myGen);
            // One lock per connection spans "native assigns psn" -> "socket write", so reader replies and active
            // center sends leave in sequence order. It is taken before SYNC_CIPHER_LOCK and never inside it.
            final Object txLock = new Object();
            // Keep inbound cluster replies. Neither shared day/night profile uses the active DDP sender.
            if (!CpAppearance.usesNightSignal()) pump = startUiSyncPump(sock, writer, txLock, myGen);
            byte[] frameBuf = new byte[2 + MAX_FRAME_PAYLOAD + 16];
            byte[] plainBuf = new byte[32 * 1024];
            int plainLen = 0;
            byte[] stepOut = new byte[16 * 1024];
            boolean readyEmitted = false;
            int maxPlain = VsChannel.MAX_PACKAGE + MAX_FRAME_PAYLOAD;

            while (readFully(in, frameBuf, 0, 2)) {
                int length = (frameBuf[0] & 255) | ((frameBuf[1] & 255) << 8);
                if (length > MAX_FRAME_PAYLOAD) throw new IOException("theme frame exceeds 0x4000");
                int frameLen = 2 + length + 16;
                if (!readFully(in, frameBuf, 2, length + 16)) throw new IOException("short encrypted frame");
                seen.bytes += frameLen;
                if (plainLen > VsChannel.MAX_PACKAGE || plainLen + length > maxPlain) {
                    throw new IOException("theme package limit");
                }
                if (plainLen + length > plainBuf.length) {
                    int nextCap = plainBuf.length;
                    while (nextCap < plainLen + length && nextCap < maxPlain) {
                        nextCap = nextCap <= maxPlain / 2 ? nextCap * 2 : maxPlain;
                    }
                    plainBuf = Arrays.copyOf(plainBuf, nextCap);
                }
                int opened;
                synchronized (SYNC_CIPHER_LOCK) {
                    if (syncCipherGen != myGen) return;
                    opened = DCarPlayBridge.streamOpen(SYNC_LANE, frameBuf, 0, frameLen, plainBuf, plainLen);
                }
                if (opened != length) throw new IOException("theme authentication failed");
                plainLen += opened;

                int at = 0;
                while (plainLen - at >= VsChannel.HEADER) {
                    int size = VsChannel.be32(plainBuf, at);
                    if (size < VsChannel.HEADER || size > VsChannel.MAX_PACKAGE) {
                        throw new IOException("invalid theme package size");
                    }
                    if (plainLen - at < size) break;
                    int kind = VsChannel.be32(plainBuf, at + 4);
                    long token = (long) VsChannel.be32(plainBuf, at + 20) << 32
                            | (VsChannel.be32(plainBuf, at + 24) & 0xffffffffL);
                    if (kind == VsChannel.SYNC) {
                        writer.send(VsChannel.pack(VsChannel.REPLY, 0, token, new byte[0]));
                    }
                    if (kind != VsChannel.REPLY && size > VsChannel.HEADER) {
                        byte[] body = Arrays.copyOfRange(plainBuf, at + VsChannel.HEADER, at + size);
                        synchronized (txLock) {
                            int n;
                            synchronized (SYNC_CIPHER_LOCK) {
                                if (syncCipherGen != myGen) return;
                                n = DCarPlayBridge.uiSyncStep(1, body, 0, body.length, stepOut);
                            }
                            if (n < 8) throw new IOException("theme uiSync step failed");
                            int pref = stepOut[0];
                            int ready = stepOut[1] & 255;
                            int resets = stepOut[2] & 255;
                            int sawCmd19 = stepOut[3] & 255;
                            int uiCode = stepOut[4];
                            int mapCode = stepOut[5];
                            int replyCount = stepOut[6] & 255;
                            if (pref != -2) CarPlayPolicy.phonePreference(pref);
                            seen.messages++;
                            seen.resets = resets;
                            if (ready != 0) seen.ready = 1;
                            if (sawCmd19 != 0) {
                                if (isUiSyncLogEnabled()) {
                                    try {
                                        Log.i("DanpungTheme", "cpuisync v=1 seq=" + nextUiSyncSeq()
                                                + " cmd=19 ui=" + uiCode + " map=" + mapCode
                                                + (pref < 0 ? "" : " pref=" + pref));
                                    } catch (Throwable ignored) {
                                    }
                                }
                                CpLayoutDiag.cpDispStage5(2, resets, seen.messages, replyCount, pref < 0 ? -1 : pref);
                            }
                            if (!readyEmitted && ready == 1) {
                                readyEmitted = true;
                                CpLayoutDiag.cpDispStage5(3, resets, seen.messages, replyCount, -1);
                            }
                            byte[][] answers = replies(stepOut, n, replyCount);
                            for (int i = 0; i < answers.length; i++) {
                                writer.send(VsChannel.pack(VsChannel.ASYNC, VsChannel.COMMAND, 0, answers[i]));
                            }
                        }
                    }
                    at += size;
                }
                if (at > 0) {
                    plainLen -= at;
                    if (plainLen > 0) {
                        System.arraycopy(plainBuf, at, plainBuf, 0, plainLen);
                    }
                }
            }
        } finally {
            if (pump != null) pump.interrupt();
            if (owner != null) owner.clearCurrent(sock);
            if (myGen != 0L) retireSyncCipher(myGen);
        }
    }

    private static boolean readFully(InputStream in, byte[] buffer, int offset, int length) throws IOException {
        int got = 0;
        while (got < length) {
            int count = in.read(buffer, offset + got, length - got);
            if (count < 0) {
                if (got == 0) return false;
                throw new IOException("short theme frame");
            }
            got = (int) ((long) got + count);
        }
        return true;
    }
}
