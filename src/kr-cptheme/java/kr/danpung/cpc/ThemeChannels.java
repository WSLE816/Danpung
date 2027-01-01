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
import kr.danpung.usbexisting.WirelessPolicy;

/** Two bounded, local-link listeners required by the phone's theme layout. */
final class ThemeChannels {
    /** lane 3 (7135): libDCarPlay.so's in-memory key and AEAD slot, wiped on disconnect. */
    static final int SYNC_LANE = 3;
    /** Active-send poll period when no policy/day-night kick arrives (the center DDP retry clock). */
    /** libDCarPlay.so UI_SYNC_OUT_MAX: one poll never produces more. */
    static final int UI_SYNC_POLL_BYTES = 8192;
    private static final Object SYNC_CIPHER_LOCK = new Object();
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
    void endSession() { cluster.endSession(); sync.endSession(); }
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
            if (!uiSync) return detachLocked(endGen);
            synchronized (SYNC_CIPHER_LOCK) { return detachLocked(endGen); }
        }

        private synchronized Socket detachLocked(long[] endGen) {
            Socket old=current;
            current=null;
            endGen[0]=currentCipherGen;
            currentCipherGen=0L;
            // A new accept can run as soon as this monitor is released.
            if (running) count=new Count();
            return old;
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
                    final Count seen = count;
                    if (!running || !DanpungTheme.enabled() || !VsChannel.localPeer(sock)) {
                        VsChannel.close(sock);
                        seen.refused++;
                        continue;
                    }
                    VsChannel.configureSocket(sock);
                    Socket old;
                    synchronized (this) {
                        if (!running || count!=seen) {
                            VsChannel.close(sock);
                            continue;
                        }
                        old=current;
                        current=sock;
                        currentCipherGen=0L;
                        seen.accepted++;
                    }
                    if (old!=null) VsChannel.close(old);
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

    private static byte[] syncKeys() {
        byte[] pair = new byte[DCarPlayBridge.KEY_BYTES];
        if (DCarPlayBridge.takeStreamKey(SYNC_LANE, pair) == pair.length) return pair;
        Arrays.fill(pair, (byte) 0);
        return null;
    }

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
        CarPlayPolicy.syncOwner(0);
        long gen = ++SYNC_CIPHER_GEN_CELL[0];
        rc[0] = DCarPlayBridge.streamCipherInit(SYNC_LANE, keys64);
        if (rc[0] < 0) {
            retireSyncCipher(gen);
            return 0L;
        }
        if (owner != null) owner.currentCipherGen = gen;
        CarPlayPolicy.syncOwner(gen);
        DCarPlayBridge.uiSyncStep(0, null, 0, 0, null);
        return gen;
    }

    /**
     * Retires lane 3 (new generation, cipher and key wiped) only if {@code endGen} is still the current generation.
     * A stale end (a session that was already replaced) leaves the newer connection's cipher untouched.
     */
    static boolean retireSyncCipher(long endGen) {
        synchronized (SYNC_CIPHER_LOCK) {
            if (endGen == 0L || SYNC_CIPHER_GEN_CELL[0] != endGen) return false;
            CarPlayPolicy.syncOwner(0);
            SYNC_CIPHER_GEN_CELL[0]++;
            DCarPlayBridge.streamCipherInit(SYNC_LANE, null);
            return true;
        }
    }

    /** Current lane 3 generation (host tests). */
    static long syncCipherGeneration() {
        synchronized (SYNC_CIPHER_LOCK) {
            return SYNC_CIPHER_GEN_CELL[0];
        }
    }

    private static synchronized int nextUiSyncSeq() {
        return uiSyncSeq=WirelessPolicy.nextSequence(uiSyncSeq,CpLayoutDiag.MAX);
    }

    /**
     * Splits a uiSync step/poll output ({@code [8-byte header][u32 LE len][frame]...}) exactly: the declared count
     * must consume all {@code n} bytes. Nothing is returned (so nothing is sent) unless the whole output is valid.
     */
    private static boolean replies(byte[] out,int n,VsChannel.Writer writer,Count seen,boolean emitted,long generation)
            throws IOException {
        if(n<8||n>out.length)throw new IOException("short uiSync step");
        int[] step=new int[7+2*(out[6]&255)];
        if(DCarPlayBridge.vehicleFrame(3,out,0,n,step,emitted?1:0)!=n)
            throw new IOException("invalid uiSync output");
        int flags=step[0],pref=step[1],count=step[5];
        if(seen!=null) {
            if((flags&1)!=0)CarPlayPolicy.phonePreference(pref,generation);
            seen.messages++;
            seen.resets=step[2];
            if((flags&2)!=0)seen.ready=1;
            if((flags&4)!=0) {
                if("1".equals(DanpungClimate.prop("persist.danpung.log")))try {
                    Log.i("DanpungTheme",WirelessPolicy.line(42,nextUiSyncSeq(),step[3],step[4],pref));
                } catch(Throwable ignored) { }
                CpLayoutDiag.cpDispStage5(2,step[2],seen.messages,count,step[6]);
            }
            if((flags&8)!=0)CpLayoutDiag.cpDispStage5(3,step[2],seen.messages,count,-1);
        }
        for(int i=7;i<step.length;i+=2)
            writer.send(VsChannel.pack(VsChannel.ASYNC,VsChannel.COMMAND,0,out,step[i],step[i+1]));
        return emitted||(flags&8)!=0;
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
                if (SYNC_CIPHER_GEN_CELL[0] != myGen || sock.isClosed()) return false;
                n = DCarPlayBridge.uiSyncPoll(out, kicked);
            }
            if (n < 0) return false;
            replies(out,n,writer,null,false,myGen);
            return true;
        }
    }

    /**
     * The pump's periodic deadline on the monotonic clock. Kicks are answered at once without touching it, so a burst of
     * kicks (e.g. every 45 ms) cannot starve the native poll retry clock: the timer poll still runs on schedule.
     */
    static final class PollClock {
        static final int IDLE = 0;
        static final int KICKED = 1;
        static final int TIMER = 2;
        private long deadline;

        PollClock(long now) {
            deadline=now;
            if (onWake(now,false)!=TIMER) throw new IllegalStateException("sync timer");
        }

        /** Milliseconds until the next timer poll (0 when it is due). */
        long waitMs(long now) {
            return DCarPlayBridge.vehicle(85,-1,0,0,null,now,deadline);
        }

        /**
         * After a wake-up at {@code now}: TIMER when the periodic deadline has passed (it then advances by one period,
         * without catch-up bursts after a stall), KICKED for a kick before the deadline, IDLE for a spurious wake-up.
         */
        int onWake(long now, boolean kicked) {
            int plan=DCarPlayBridge.vehicle(85,kicked?1:0,0,0,null,now,deadline);
            if (plan<0) throw new IllegalStateException("sync clock");
            if ((plan&255)==TIMER) deadline=now+(plan>>>8);
            return plan&255;
        }
    }

    /**
     * Center DDP sender for one 7135 connection: wakes on a policy/day-night kick or every native poll (retry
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
                    byte[] keys64 = syncKeys();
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
            CarPlayPolicy.lane3Opened(myGen);
            CpLayoutDiag.cpDispStage5(1, 0, 0, 0, -1);

            InputStream in = sock.getInputStream();
            VsChannel.Writer writer = new VsChannel.Writer(
                    sock, sock.getOutputStream(), SYNC_LANE, SYNC_CIPHER_LOCK, SYNC_CIPHER_GEN_CELL, myGen);
            // One lock per connection spans "native assigns psn" -> "socket write", so reader replies and active
            // center sends leave in sequence order. It is taken before SYNC_CIPHER_LOCK and never inside it.
            final Object txLock = new Object();
            // Keep inbound cluster replies. Neither shared day/night profile uses the active DDP sender.
            if (!CpAppearance.usesNightSignal()) pump = startUiSyncPump(sock, writer, txLock, myGen);
            byte[] frameBuf = new byte[VsChannel.MAX_FRAME_BYTES];
            VsChannel.Inbox box = new VsChannel.Inbox();
            byte[] stepOut = new byte[16 * 1024];
            boolean readyEmitted = false;

            int frameLen;
            while ((frameLen = VsChannel.readFrame(in, frameBuf)) >= 0) {
                seen.bytes += frameLen;
                if (!writer.receive(frameBuf, frameLen, box)) return;
                while (box.next()) {
                    box.acknowledge(writer);
                    if ((box.header[4] & 4) != 0) {
                        synchronized (txLock) {
                            int n;
                            synchronized (SYNC_CIPHER_LOCK) {
                                if (SYNC_CIPHER_GEN_CELL[0] != myGen) return;
                                n = box.uiSync(stepOut);
                            }
                            readyEmitted=replies(stepOut,n,writer,seen,readyEmitted,myGen);
                        }
                    }
                }
            }
        } finally {
            if (pump != null) pump.interrupt();
            if (owner != null) owner.clearCurrent(sock);
            if (myGen != 0L) retireSyncCipher(myGen);
        }
    }
}
