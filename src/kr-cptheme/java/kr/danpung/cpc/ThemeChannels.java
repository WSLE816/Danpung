// SPDX-License-Identifier: GPL-3.0-or-later
// Adapted 2026-11-11 for Danpung from CPUL ClusterSink and UiSyncChannel.
// Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI).
package kr.danpung.cpc;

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

        Listener(File dir, int port, boolean uiSync) {
            super("danpung-theme-" + port);
            this.dir = dir;
            this.port = port;
            this.uiSync = uiSync;
            setDaemon(true);
        }

        void endSession() {
            Socket old;
            synchronized (this) {
                old = current;
                current = null;
            }
            if (uiSync) {
                synchronized (SYNC_CIPHER_LOCK) {
                    long next = ++syncCipherGen;
                    SYNC_CIPHER_GEN_CELL[0] = next;
                    DCarPlayBridge.streamCipherInit(SYNC_LANE, null);
                }
            }
            if (old != null) VsChannel.close(old);
        }

        void shutdown() {
            running = false;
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
                                synchronized (Listener.this) {
                                    if (current == sock) current = null;
                                }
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
                running = false;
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

    static void serveSync(Socket sock, File dir, Count seen, Listener owner) throws IOException {
        long myGen = 0L;
        try {
            byte[] keys64 = syncKeys(dir);
            seen.key = keys64 != null ? 1 : 0;
            if (keys64 == null) return;
            int initRc;
            try {
                synchronized (SYNC_CIPHER_LOCK) {
                    if (owner != null) {
                        synchronized (owner) {
                            if (owner.current != sock || sock.isClosed()) return;
                        }
                    } else if (sock.isClosed()) {
                        return;
                    }
                    myGen = ++syncCipherGen;
                    SYNC_CIPHER_GEN_CELL[0] = myGen;
                    initRc = DCarPlayBridge.streamCipherInit(SYNC_LANE, keys64);
                    if (initRc >= 0) {
                        DCarPlayBridge.uiSyncStep(0, null, 0, 0, null);
                    }
                }
            } finally {
                Arrays.fill(keys64, (byte) 0);
            }
            if (initRc < 0) throw new IOException("theme cipher unavailable");
            // The uiSync lane is up: libDCarPlay.so re-sends the appearance for this session (ui_sync_event=1).
            CarPlayPolicy.lane3Opened();
            CpLayoutDiag.cpDispStage5(1, 0, 0, 0, -1);

            InputStream in = sock.getInputStream();
            VsChannel.Writer writer = new VsChannel.Writer(
                    sock, sock.getOutputStream(), SYNC_LANE, SYNC_CIPHER_LOCK, SYNC_CIPHER_GEN_CELL, myGen);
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
                        int pos = 8;
                        for (int i = 0; i < replyCount; i++) {
                            if (n - pos < 4) throw new IOException("truncated uiSync reply header");
                            int answerLen = (stepOut[pos] & 255)
                                    | ((stepOut[pos + 1] & 255) << 8)
                                    | ((stepOut[pos + 2] & 255) << 16)
                                    | ((stepOut[pos + 3] & 255) << 24);
                            pos += 4;
                            if (answerLen < 0 || answerLen > n - pos) {
                                throw new IOException("invalid uiSync reply length");
                            }
                            byte[] answer = Arrays.copyOfRange(stepOut, pos, pos + answerLen);
                            pos += answerLen;
                            writer.send(VsChannel.pack(VsChannel.ASYNC, VsChannel.COMMAND, 0, answer));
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
            if (owner != null) {
                synchronized (owner) {
                    if (owner.current == sock) owner.current = null;
                }
            }
            if (myGen != 0L) {
                synchronized (SYNC_CIPHER_LOCK) {
                    if (syncCipherGen == myGen) {
                        syncCipherGen++;
                        SYNC_CIPHER_GEN_CELL[0] = syncCipherGen;
                        DCarPlayBridge.streamCipherInit(SYNC_LANE, null);
                    }
                }
            }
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
            got += count;
        }
        return true;
    }
}
