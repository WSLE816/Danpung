// SPDX-License-Identifier: GPL-3.0-or-later
// From CarPlay Ultra-Lite 1.0.0 (cp-climate contributors, GPL-3.0-or-later) mod/src/ioniq6/cpclimate/VsChannel.java,
// modified 2026-11-11 for Danpung (package kr.danpung.cpc; climate only). Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI).
package kr.danpung.cpc;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import kr.danpung.dnative.DCarPlayBridge;

/**
 * One vehicle state data stream (lane 0, or 1 for high priority): the port the native SETUP
 * handler gave the phone, the keys it saved, and the messages the phone sends to
 * the VehicleState both lanes share (M3), and its answers sent back as async "cmnd" packages on
 * the lane they belong to (LIVI iap_tunnel.rs duplex). A "sync" package also gets an empty reply.
 *
 * Package: size (4, big-endian, header included), kind (4), 8 zero bytes, message type (4),
 * reply token (8), 4 zero bytes, then the body. Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI).
 */
final class VsChannel extends Thread {
    static final int PORT = 7130;
    static final int AIRPLAY_PORT = 7000;
    static final int HEADER = 32;
    static final int MAX_PACKAGE = 4 * 1024 * 1024;
    static final int MAX_FRAME_PAYLOAD = 0x4000;
    static final int FRAME_OVERHEAD = 18;
    static final int MAX_FRAME_BYTES = MAX_FRAME_PAYLOAD + FRAME_OVERHEAD;
    static final int MAX_PLAIN_BUF = MAX_PACKAGE + MAX_FRAME_PAYLOAD;
    static final int SYNC = 0x73796e63, ASYNC = 0x6173796e, REPLY = 0x72706c79;
    static final int COMMAND = 0x636d6e64;
    static final long SESSION_PAIRING_MS = 5000;
    static final String VS_FILE = "danpung-cpc.vs";
    static final String VS_PREV_FILE = "danpung-cpc.vs.prev";
    static final String VS_TMP_FILE = ".danpung-cpc.vs.tmp";
    private static final int DIAG_MAX = 99999999;

    /** Session generation bumped on session end / teardown to isolate VehicleState across CarPlay sessions. */
    static volatile int sessionGen;
    /** the real car (DCoreClimateClient), attached to each session's VehicleState; null in tests without one */
    static volatile VehicleState.Car car;
    static final int MAX_LOGGED = 200;

    /** Test/runtime override for expected active AirPlay peer IP. */
    static volatile InetAddress pinnedAirPlayPeer;
    static File procNetDir = new File("/proc/net");
    private static final Object PEER_LOCK = new Object();
    private static InetAddress sessionPeer;
    private static int sessionPeerGen;

    private static final Object VS_FILE_LOCK = new Object();
    private static final AtomicInteger CP_DISP_SEQ = new AtomicInteger();
    private static volatile Method cpDispStage4Method;
    private static volatile boolean cpDispStage4Probed;
    private static volatile Method androidLogIMethod;
    private static volatile boolean androidLogProbed;

    /** where the log goes: CpClimate's ModContext on the car, stdout in tests */
    interface Log {
        void log(String m);
    }

    final int lane;
    final File dir;
    final Log out;
    final VehicleState[] state;
    final VsChannel[] lanes;
    private final Runnable onListening;
    private final Object cipherLock = new Object();
    private long connGen;
    private boolean cipherActive;
    volatile Socket current;
    private Writer writer;
    volatile ServerSocket server;
    private volatile boolean stopped;

    boolean hasConnGen(long expected) {
        return connGen == expected;
    }

    void invalidateCipher() {
        synchronized (cipherLock) {
            connGen++;
            if (cipherActive) {
                cipherActive = false;
                DCarPlayBridge.streamCipherInit(lane, null);
            }
        }
    }

    /** the open connection's sending half; one at a time, as the native cipher slot counts its frames */
    static final class Writer {
        final OutputStream os;
        final int slot;
        final Socket sock;
        final VehicleState session;
        private final Object hostCipher;
        private final VsChannel ownerChannel;
        private final Object cipherGuard;
        private final long[] genCell;
        private final long expectedGen;
        private byte[] sealBuf = new byte[MAX_FRAME_BYTES];

        Writer(Socket sock, OutputStream os, int slot) {
            this(sock, os, slot, null, null, null, null, 0L);
        }

        Writer(Socket sock, OutputStream os, int slot, Object cipherGuard, long[] genCell, long expectedGen) {
            this(sock, os, slot, null, null, cipherGuard, genCell, expectedGen);
        }

        Writer(Socket sock, OutputStream os, int slot, VehicleState session) {
            this(sock, os, slot, session, null, null, null, 0L);
        }

        Writer(Socket sock, OutputStream os, int slot, VehicleState session,
               VsChannel ownerChannel, Object cipherGuard, long[] genCell, long expectedGen) {
            this.sock = sock;
            this.os = os;
            this.slot = slot;
            this.session = session;
            this.hostCipher = null;
            this.ownerChannel = ownerChannel;
            this.cipherGuard = cipherGuard;
            this.genCell = genCell;
            this.expectedGen = expectedGen;
        }

        Writer(Socket sock, OutputStream os, Object hostCipher, VehicleState session) {
            this.sock = sock;
            this.os = os;
            this.slot = -1;
            this.session = session;
            this.hostCipher = hostCipher;
            this.ownerChannel = null;
            this.cipherGuard = null;
            this.genCell = null;
            this.expectedGen = 0L;
        }

        synchronized void send(byte[] p) throws IOException {
            if (hostCipher != null) {
                try {
                    java.lang.reflect.Method m = hostCipher.getClass().getDeclaredMethod("seal", byte[].class);
                    m.setAccessible(true);
                    os.write((byte[]) m.invoke(hostCipher, new Object[] { p }));
                } catch (Exception e) {
                    throw new IOException("hostCipher seal failed", e);
                }
                if (session != null) {
                    session.noteTx();
                }
                return;
            }
            int frames = p.length == 0 ? 1 : (p.length + MAX_FRAME_PAYLOAD - 1) / MAX_FRAME_PAYLOAD;
            int needed = p.length + frames * FRAME_OVERHEAD;
            if (sealBuf.length < needed) {
                sealBuf = new byte[needed];
            }
            int sealedBytes;
            if (cipherGuard != null) {
                synchronized (cipherGuard) {
                    boolean alive = ownerChannel != null ? ownerChannel.hasConnGen(expectedGen)
                            : (genCell == null || genCell[0] == expectedGen);
                    if (!alive) {
                        throw new IOException("stale stream generation");
                    }
                    sealedBytes = DCarPlayBridge.streamSeal(slot, p, 0, p.length, sealBuf, 0);
                }
            } else {
                sealedBytes = DCarPlayBridge.streamSeal(slot, p, 0, p.length, sealBuf, 0);
            }
            if (sealedBytes <= 0) {
                throw new IOException("streamSeal failed");
            }
            os.write(sealBuf, 0, sealedBytes);
            if (session != null) {
                session.noteTx();
            }
        }
    }

    /**
     * state[0] is the VehicleState both lanes share (a new one for each CarPlay session, set by
     * whoever starts the session); lanes[n] is the channel of lane n, for answers on the other lane.
     */
    VsChannel(int lane, File dir, Log out, VehicleState[] state, VsChannel[] lanes) {
        this(lane, dir, out, state, lanes, null);
    }

    VsChannel(int lane, File dir, Log out, VehicleState[] state, VsChannel[] lanes, Runnable onListening) {
        super("cp-climate-vs" + lane);
        this.lane = lane;
        this.dir = dir;
        this.out = out;
        this.state = state;
        this.lanes = lanes;
        this.onListening = onListening;
        setDaemon(true);
    }

    /** true while the phone is connected on this lane */
    synchronized boolean isOpen() {
        return writer != null;
    }

    synchronized boolean demoPeer(VehicleState session) {
        return session != null && session.demoGeneration != 0 && mediaPeer(session);
    }

    synchronized boolean mediaPeer(VehicleState session) {
        return session != null && session.sessionGen == sessionGen
                && !stopped && writer != null && writer.session == session
                && current != null && current == writer.sock && !current.isClosed();
    }

    /** sends one message to the phone on this lane; false if the lane has no connection */
    boolean send(VehicleState session, byte[] message) {
        Writer w;
        synchronized (this) {
            w = writer;
        }
        if (w == null || w.session != session || current != w.sock) return false;
        try {
            w.send(pack(ASYNC, COMMAND, 0, message));
            return true;
        } catch (Exception e) {
            out.log("VS" + lane + " send failed: " + e.getClass().getSimpleName());
            close(w.sock);
            return false;
        }
    }

    /** answers go on their own lane, or on the other one if that is all that's open (as LIVI does) */
    void deliver(VehicleState session, List<VehicleState.Out> answers) {
        for (VehicleState.Out a : answers) {
            VsChannel to = lanes[a.lane], other = lanes[1 - a.lane];
            int sentLane = -1;
            if (to != null && to.send(session, a.message)) sentLane = to.lane;
            else if (other != null && other.send(session, a.message)) sentLane = other.lane;
            if (a.mediaVolume) session.mediaDelivered(sentLane);
            if (a.viewClick >= 0 && session.demo != null) {
                // No fallback lane, failed response or later unrelated notification can launch an Activity.
                session.demo.viewSent(this, a, sentLane == lane && a.lane == lane);
            }
            if (sentLane < 0) {
                out.log("VS no stream left to answer on");
                if (a.seatPairs != 0) session.retrySeatReports(a.seatPairs);
            }
            if (!a.seatValues.isEmpty()) out.log("VS notify lane=" + sentLane + " ok=" + (sentLane >= 0 ? 1 : 0) + " " + a.seatValues);
            if (a.seatNumbers != null && session.seatSnapshot != null) session.seatSnapshot.delivery(sentLane, a.seatNumbers);
        }
    }

    /**
     * A session's two lanes share one VehicleState for the life of that CarPlay session generation
     * regardless of stream-pairing delay. Reconnecting an already-bound lane or ending the session
     * bumps the generation and creates a fresh VehicleState.
     */
    void startSession() {
        openSession(null);
    }

    VehicleState openSession() {
        return openSession(null);
    }

    VehicleState openSession(Socket sock) {
        return openSession(sock, CpClimateCatalog.DEFAULT | (127 << 22), 0);
    }

    VehicleState openSession(Socket sock, int packedLayout, int demoGeneration) {
        return openSession(sock, packedLayout, demoGeneration, 0);
    }

    VehicleState openSession(Socket sock, int packedLayout, int demoGeneration, int nativeSession) {
        int mask = packedLayout & CpClimateCatalog.ALL, steps = packedLayout >>> 22;
        long now = VehicleState.monoMs();
        int bit = 1 << lane;
        VehicleState target;
        boolean rotateSummary;
        synchronized (state) {
            if (sock != null && (current != sock || sock.isClosed())) return null;
            VehicleState cur = state[0];
            if (cur != null && cur.sessionGen == sessionGen && (cur.boundLanes & bit) == 0
                    && cur.demoGeneration == demoGeneration && cur.nativeSession == nativeSession) {
                if (cur.climateMask != mask || cur.climateSteps != steps) return null;
                cur.boundLanes |= bit;
                out.log("VS" + lane + " joins the session's vehicle state");
                target = cur;
                rotateSummary = false;
            } else {
                int nextGen = ++sessionGen;
                clearSessionPeer();
                VehicleState vs = new VehicleState(out, true, DanpungClimate.themeOn() && !DanpungClimate.controlsOn(), mask, steps, demoGeneration, nativeSession);
                vs.car = car;
                vs.sessionGen = nextGen;
                vs.boundLanes = bit;
                vs.startedAt = now;
                vs.seatSnapshot = SeatSnapshot.begin(dir, vs);
                if (vs.car instanceof DCoreClimateClient) ((DCoreClimateClient) vs.car).seed(vs);
                state[0] = vs;
                out.log("VS" + lane + " new session: fresh vehicle state");
                target = vs;
                rotateSummary = true;
            }
        }
        if (rotateSummary) DanpungClimate.panelChanged();
        writeVsSummary(dir, target, rotateSummary);
        return target;
    }

    /** Ends the active CarPlay session so subsequent connections never inherit prior subscriptions. */
    static void endSession(VehicleState[] state, VsChannel[] lanes) {
        CarPlayPolicy.sessionEnded();
        clearSessionPeer();
        Socket[] toClose = lanes == null ? null : new Socket[lanes.length];
        VehicleState ending = null;
        int endedGen = 0;
        File endingDir = null;
        if (lanes != null) {
            for (int i = 0; i < lanes.length; i++) {
                if (lanes[i] != null && lanes[i].dir != null) {
                    endingDir = lanes[i].dir;
                    break;
                }
            }
        }
        if (state != null) {
            synchronized (state) {
                ending = state[0];
                endedGen = ++sessionGen;
                state[0] = null;
                if (lanes != null) {
                    for (int i = 0; i < lanes.length; i++) {
                        if (lanes[i] != null) {
                            toClose[i] = lanes[i].current;
                            lanes[i].current = null;
                        }
                    }
                }
            }
        } else {
            endedGen = ++sessionGen;
            if (lanes != null) {
                for (int i = 0; i < lanes.length; i++) {
                    if (lanes[i] != null) {
                        toClose[i] = lanes[i].current;
                        lanes[i].current = null;
                    }
                }
            }
        }
        DanpungClimate.panelChanged();
        if (ending != null && endingDir != null) {
            writeVsSummaryIfEndedGen(endingDir, ending, endedGen);
        }
        if (lanes != null) {
            for (int i = 0; i < lanes.length; i++) {
                if (lanes[i] != null) {
                    lanes[i].invalidateCipher();
                }
            }
        }
        if (toClose != null) {
            for (Socket s : toClose) if (s != null) close(s);
        }
    }

    /** Stops the listening ServerSocket and any active peer socket during service teardown. */
    void stopListener() {
        synchronized (this) {
            stopped = true;
            if (server != null) {
                try { server.close(); } catch (Exception ignored) { }
                server = null;
            }
        }
        Socket s;
        if (state != null) {
            synchronized (state) {
                s = current;
                current = null;
            }
        } else {
            s = current;
            current = null;
        }
        invalidateCipher();
        if (s != null) close(s);
    }

    @Override
    public void run() {
        ServerSocket s = null;
        try {
            synchronized (this) {
                if (stopped) return;
                s = new ServerSocket();
                s.setReuseAddress(true);
                s.bind(new InetSocketAddress(PORT + lane));
                server = s;
            }
            try {
                if (onListening != null) onListening.run();
                else DanpungClimate.onLaneListening(this);
            } catch (Throwable ignored) {
                // readiness notification must never abort listener thread
            }
            out.log("VS" + lane + " listening on port " + (PORT + lane));
            while (!stopped) {
                final Socket sock = s.accept();
                if (!acceptFrom(sock)) {
                    out.log("VS" + lane + " refused a connection from outside the active AirPlay peer");
                    close(sock);
                    continue;
                }
                if (!DanpungClimate.controlsOn() && !DanpungClimate.themeOn()) {
                    close(sock);
                    continue;
                }
                configureSocket(sock);
                Socket old;
                synchronized (state) {
                    if (stopped) { close(sock); break; }
                    old = current;
                    current = sock;
                }
                if (old != null) {
                    close(old);
                    DanpungClimate.panelChanged();
                }
                Thread conn = new Thread("cp-climate-vs" + lane + "-conn") {
                    @Override
                    public void run() {
                        serve(sock);
                    }
                };
                conn.setDaemon(true);
                conn.start();
            }
        } catch (Throwable t) {
            if (!stopped) out.log("VS" + lane + " listener stopped: " + t.getClass().getSimpleName());
        } finally {
            stopListener();
            if (s != null) try { s.close(); } catch (Exception ignored) { }
            if (onListening == null) DanpungClimate.onLaneListening(this);
        }
    }

    void serve(Socket sock) {
        if (!DanpungClimate.controlsOn() && !DanpungClimate.themeOn()) {
            if (state != null) {
                synchronized (state) {
                    if (current == sock) current = null;
                }
            } else if (current == sock) {
                current = null;
            }
            close(sock);
            return;
        }
        // Danpung: no peer address in the log (a link-local IPv6 address can carry the phone's MAC)
        out.log("VS" + lane + " connection from the phone");
        int logged = 0;
        VehicleState sessionVs = null;
        long myGen = 0L;
        try {
            byte[] keys = readKeys();
            if (keys == null) {
                out.log("VS" + lane + " no keys from the SETUP: closed");
                return;
            }
            byte[] key64 = new byte[DCarPlayBridge.KEY_BYTES];
            int mask;
            int demoGeneration = keys.length >= 80 ? be32(keys, 76) : 0;
            int nativeSession = keys.length == 84 ? be32(keys, 80) : 0;
            int initRc;
            try {
                System.arraycopy(keys, 8, key64, 0, DCarPlayBridge.KEY_BYTES);
                mask = (keys[72] & 255) | ((keys[73] & 255) << 8) | ((keys[74] & 255) << 16) | ((keys[75] & 255) << 24);
                if (hostKeyFiles) {
                    DCarPlayBridge.tryInstallHostStreamEngine();
                }
                synchronized (cipherLock) {
                    if (state != null) {
                        synchronized (state) {
                            if (current != sock || sock.isClosed()) return;
                        }
                    } else if (sock.isClosed()) {
                        return;
                    }
                    myGen = ++connGen;
                    initRc = DCarPlayBridge.streamCipherInit(lane, key64);
                    cipherActive = initRc >= 0;
                }
            } finally {
                Arrays.fill(keys, (byte) 0);
                Arrays.fill(key64, (byte) 0);
            }
            if (initRc < 0) {
                out.log("VS" + lane + " cipher init failed: closed");
                return;
            }
            if (!validLayout(mask)) return;
            InputStream in = sock.getInputStream();
            OutputStream os = sock.getOutputStream();
            sessionVs = openSession(sock, mask, demoGeneration, nativeSession);
            if (sessionVs == null) return;
            Writer w = new Writer(sock, os, lane, sessionVs, this, cipherLock, null, myGen);
            synchronized (this) {
                if (current != sock || sock.isClosed()) return;
                writer = w;
            }
            byte[] frameBuf = new byte[MAX_FRAME_BYTES];
            byte[] plainBuf = new byte[32 * 1024];
            int plainHave = 0;
            boolean peerPinned = false;
            while (readFrameHeader(in, frameBuf)) {
                int len = (frameBuf[0] & 0xff) | ((frameBuf[1] & 0xff) << 8);
                if (len > MAX_FRAME_PAYLOAD) {
                    out.log("VS" + lane + " frame length " + len + " exceeds 16384: closed");
                    return;
                }
                int sealedLen = 2 + len + 16;
                if (!readFullyExact(in, frameBuf, 2, len + 16)) {
                    out.log("VS" + lane + " truncated encrypted frame: closed");
                    return;
                }
                if (plainHave > MAX_PACKAGE || plainHave + len > MAX_PLAIN_BUF) {
                    out.log("VS" + lane + " package buffer limit exceeded: closed");
                    return;
                }
                if (plainHave + len > plainBuf.length) {
                    int nextCap = plainBuf.length;
                    while (nextCap < plainHave + len && nextCap < MAX_PLAIN_BUF) {
                        nextCap = nextCap <= MAX_PLAIN_BUF / 2 ? nextCap * 2 : MAX_PLAIN_BUF;
                    }
                    plainBuf = Arrays.copyOf(plainBuf, nextCap);
                }
                int opened;
                synchronized (cipherLock) {
                    if (connGen != myGen) return;
                    opened = DCarPlayBridge.streamOpen(lane, frameBuf, 0, sealedLen, plainBuf, plainHave);
                }
                if (opened != len) {
                    out.log("VS" + lane + " a frame didn't authenticate: closed");
                    return;
                }
                if (!peerPinned) {
                    pinSessionPeer(sessionVs.sessionGen, sock.getInetAddress());
                    peerPinned = true;
                }
                plainHave += opened;
                int at = 0;
                while (plainHave - at >= HEADER) {
                    int size = be32(plainBuf, at);
                    if (size < HEADER || size > MAX_PACKAGE) {
                        out.log("VS" + lane + " implausible package size " + size + ": closed");
                        return;
                    }
                    if (plainHave - at < size) break;
                    int kind = be32(plainBuf, at + 4), type = be32(plainBuf, at + 16);
                    long token = (long) be32(plainBuf, at + 20) << 32 | (be32(plainBuf, at + 24) & 0xffffffffL);
                    byte[] body = Arrays.copyOfRange(plainBuf, at + HEADER, at + size);
                    sessionVs.noteRx();
                    if (kind == SYNC) w.send(pack(REPLY, 0, token, new byte[0]));
                    if (logged++ < MAX_LOGGED) out.log("VS" + lane + " kind=" + kind + " type=" + type + " bytes=" + body.length);
                    VehicleState active;
                    synchronized (state) {
                        active = state[0];
                    }
                    if (active != sessionVs) return;
                    if (kind != REPLY) {
                        deliver(sessionVs, sessionVs.handle(lane, body));
                        if (sessionVs.demo != null) sessionVs.demo.dispatch(this);
                    }
                    if (shouldCheckpointSummary(sessionVs, type)) {
                        writeLiveSessionSummary(sessionVs, myGen);
                    }
                    at += size;
                }
                if (at > 0) {
                    int rem = plainHave - at;
                    if (rem > 0) {
                        System.arraycopy(plainBuf, at, plainBuf, 0, rem);
                    }
                    plainHave = rem;
                }
            }
            out.log("VS" + lane + " connection closed by the phone after " + logged + " message(s)");
        } catch (Throwable t) {
            out.log("VS" + lane + " connection ended: " + t.getClass().getSimpleName());
        } finally {
            boolean removed;
            synchronized (this) {
                removed = writer != null && writer.sock == sock;
                if (removed) writer = null;
            }
            if (sessionVs != null) {
                if (removed) sessionVs.mediaClosed(lane);
                writeLiveSessionSummary(sessionVs, myGen);
            }
            if (myGen != 0L) {
                synchronized (cipherLock) {
                    if (connGen == myGen) {
                        connGen++;
                        cipherActive = false;
                        DCarPlayBridge.streamCipherInit(lane, null);
                    }
                }
            }
            if (state != null) {
                synchronized (state) {
                    if (current == sock) current = null;
                }
            } else if (current == sock) {
                current = null;
            }
            close(sock);
        }
    }

    private void writeLiveSessionSummary(VehicleState sessionVs, long myGen) {
        if (dir == null || sessionVs == null || myGen == 0L) return;
        synchronized (cipherLock) {
            if (connGen != myGen) return;
            if (state != null) {
                synchronized (state) {
                    if (state[0] != sessionVs || sessionVs.sessionGen != sessionGen) return;
                }
            } else if (sessionVs.sessionGen != sessionGen) {
                return;
            }
        }
        writeVsSummaryChecked(dir, sessionVs, false, state, 0);
    }

    private static boolean readFrameHeader(InputStream in, byte[] buf) throws IOException {
        int first = in.read(buf, 0, 2);
        if (first < 0) return false;
        if (first == 2) return true;
        int second = in.read(buf, 1, 1);
        if (second < 0) throw new IOException("truncated frame header");
        return true;
    }

    private static boolean readFullyExact(InputStream in, byte[] buf, int off, int len) throws IOException {
        int got = 0;
        while (got < len) {
            int n = in.read(buf, off + got, len - got);
            if (n < 0) return false;
            got += n;
        }
        return true;
    }

    private static boolean shouldCheckpointSummary(VehicleState vs, int type) {
        int rx;
        synchronized (vs) {
            rx = vs.rxMsgs;
        }
        return rx <= 64 || (rx & 31) == 0 || type == COMMAND;
    }

    /**
     * Atomically writes danpung-cpc.vs (.danpung-cpc.vs.tmp -> danpung-cpc.vs):
     * "1 <sessionGen> <boundLanes> <rxMsgs> <txMsgs> <regCount> <readCount> <writeCount> <ctrlCount>\n".
     * Version 2 adds per-lane event and hint masks and missing image prerequisites for S2 demo sessions.
     * Rotates existing danpung-cpc.vs -> danpung-cpc.vs.prev only when opening a new VehicleState session generation.
     */
    static void writeVsSummary(File directory, VehicleState vs, boolean rotatePrev) {
        writeVsSummaryChecked(directory, vs, rotatePrev, null, -1);
    }

    private static void writeVsSummaryIfEndedGen(File directory, VehicleState vs, int expectedSessionGen) {
        writeVsSummaryChecked(directory, vs, false, null, expectedSessionGen);
    }

    private static void writeVsSummaryChecked(File directory, VehicleState vs, boolean rotatePrev,
                                              VehicleState[] liveStateRef, int expectedEndedGen) {
        if (directory == null || vs == null) return;
        int gen, bound, rx, tx, reg, rd, wr, ctrl;
        String demo;
        synchronized (vs) {
            gen = clampDiag(vs.sessionGen);
            bound = vs.boundLanes & 3;
            rx = clampDiag(vs.rxMsgs);
            tx = clampDiag(vs.txMsgs);
            reg = clampDiag(vs.regCount);
            rd = clampDiag(vs.readCount);
            wr = clampDiag(vs.writeCount);
            ctrl = clampDiag(vs.ctrlCount);
            demo = vs.demo == null ? "" : vs.demo.summary();
        }
        String line = (demo.length() == 0 ? "1 " : "2 ") + gen + " " + bound + " " + rx + " " + tx + " "
                + reg + " " + rd + " " + wr + " " + ctrl + demo + "\n";
        if (line.length() > 120) return;
        synchronized (VS_FILE_LOCK) {
            if (expectedEndedGen > 0) {
                if (sessionGen != expectedEndedGen) return;
            } else if (liveStateRef != null) {
                synchronized (liveStateRef) {
                    if (liveStateRef[0] != vs || vs.sessionGen != sessionGen) return;
                }
            } else if (!rotatePrev && vs.sessionGen < sessionGen) {
                return;
            }
            try {
                if (!directory.isDirectory() || !regularOrAbsent(directory, true)) return;
                File parent = directory.getCanonicalFile();
                File target = new File(parent, VS_FILE);
                File prev = new File(parent, VS_PREV_FILE);
                File tmp = new File(parent, VS_TMP_FILE);
                if (!regularOrAbsent(target, false) || !regularOrAbsent(tmp, false)) return;
                if (rotatePrev && target.isFile()) {
                    if (regularOrAbsent(prev, false)) {
                        if (!target.renameTo(prev) && File.separatorChar == '\\') {
                            prev.delete();
                            target.renameTo(prev);
                        }
                    }
                }
                if (tmp.exists() && !tmp.delete()) return;
                byte[] ascii = line.getBytes("US-ASCII");
                FileOutputStream out = new FileOutputStream(tmp);
                try {
                    tmp.setReadable(false, false);
                    tmp.setWritable(false, false);
                    tmp.setExecutable(false, false);
                    tmp.setReadable(true, true);
                    tmp.setWritable(true, true);
                    out.write(ascii);
                } finally {
                    out.close();
                }
                if (!tmp.renameTo(target)) {
                    if (File.separatorChar == '\\' && target.isFile() && target.delete()) {
                        tmp.renameTo(target);
                    }
                    if (tmp.exists()) tmp.delete();
                }
            } catch (Throwable ignored) {
                // diagnostic summary never disrupts VehicleState handling
            }
        }
    }

    private static int clampDiag(int v) {
        return v < 0 ? 0 : v > DIAG_MAX ? DIAG_MAX : v;
    }

    private static boolean regularOrAbsent(File path, boolean allowDir) {
        try {
            File abs = path.getAbsoluteFile();
            File up = abs.getParentFile();
            if (up == null) return false;
            File canon = abs.getCanonicalFile();
            if (!canon.equals(new File(up.getCanonicalFile(), abs.getName()))) return false;
            if (!abs.exists()) return true;
            return allowDir ? abs.isDirectory() : abs.isFile();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Emits cpdisp v=1 stage=4 structured pure-integer diagnostic log line. */
    static void logCpDispStage4(int lane, int op, int iids, int ok, int miss, int bytes) {
        try {
            Method m = cpDispStage4Method;
            if (m == null && !cpDispStage4Probed) {
                cpDispStage4Probed = true;
                try {
                    Method found = Class.forName("kr.danpung.cpc.CpLayoutDiag").getDeclaredMethod(
                            "cpDispStage4", Integer.TYPE, Integer.TYPE, Integer.TYPE,
                            Integer.TYPE, Integer.TYPE, Integer.TYPE);
                    found.setAccessible(true);
                    cpDispStage4Method = found;
                    m = found;
                } catch (Throwable unavailable) {
                }
            }
            if (m != null) {
                m.invoke(null, Integer.valueOf(lane), Integer.valueOf(op), Integer.valueOf(iids),
                        Integer.valueOf(ok), Integer.valueOf(miss), Integer.valueOf(bytes));
                return;
            }
            int nextSeq;
            for (;;) {
                int cur = CP_DISP_SEQ.get();
                nextSeq = cur <= 0 || cur >= DIAG_MAX ? 1 : cur + 1;
                if (CP_DISP_SEQ.compareAndSet(cur, nextSeq)) break;
            }
            String text = "cpdisp v=1 seq=" + nextSeq
                    + " stage=4 lane=" + clampSigned(lane)
                    + " op=" + clampDiag(op)
                    + " iids=" + clampDiag(iids)
                    + " ok=" + clampDiag(ok)
                    + " miss=" + clampDiag(miss)
                    + " bytes=" + clampDiag(bytes);
            Method logI = androidLogIMethod;
            if (logI == null && !androidLogProbed) {
                androidLogProbed = true;
                try {
                    logI = Class.forName("android.util.Log").getMethod("i", String.class, String.class);
                    androidLogIMethod = logI;
                } catch (Throwable unavailable) {
                }
            }
            if (logI != null) {
                logI.invoke(null, "DanpungTheme", text);
            }
        } catch (Throwable ignored) {
        }
    }

    private static int clampSigned(int v) {
        return v < -DIAG_MAX ? -DIAG_MAX : v > DIAG_MAX ? DIAG_MAX : v;
    }

    /** Configures TCP_NODELAY, SO_KEEPALIVE, and KitKat/Linux TCP keepalive liveness probes via reflection. */
    static void configureSocket(Socket sock) {
        if (sock == null) return;
        try { sock.setTcpNoDelay(true); } catch (Throwable ignored) { }
        try { sock.setKeepAlive(true); } catch (Throwable ignored) { }
        try {
            FileDescriptor fd = null;
            try {
                Method getImpl = Socket.class.getDeclaredMethod("getImpl$");
                getImpl.setAccessible(true);
                Object impl = getImpl.invoke(sock);
                if (impl != null) {
                    Method getFd = impl.getClass().getMethod("getFD$");
                    getFd.setAccessible(true);
                    fd = (FileDescriptor) getFd.invoke(impl);
                }
            } catch (Throwable fallback) {
                Method getFd = Socket.class.getDeclaredMethod("getFileDescriptor$");
                getFd.setAccessible(true);
                fd = (FileDescriptor) getFd.invoke(sock);
            }
            if (fd == null || !fd.valid()) return;
            Object os = Class.forName("libcore.io.Libcore").getField("os").get(null);
            if (os == null) return;
            Method setsockoptInt = os.getClass().getMethod(
                    "setsockoptInt", FileDescriptor.class, Integer.TYPE, Integer.TYPE, Integer.TYPE);
            int ipprotoTcp = osConst("IPPROTO_TCP", 6);
            int tcpKeepIdle = osConst("TCP_KEEPIDLE", 4);
            int tcpKeepIntvl = osConst("TCP_KEEPINTVL", 5);
            int tcpKeepCnt = osConst("TCP_KEEPCNT", 6);
            setsockoptInt.invoke(os, fd, Integer.valueOf(ipprotoTcp), Integer.valueOf(tcpKeepIdle), Integer.valueOf(15));
            setsockoptInt.invoke(os, fd, Integer.valueOf(ipprotoTcp), Integer.valueOf(tcpKeepIntvl), Integer.valueOf(5));
            setsockoptInt.invoke(os, fd, Integer.valueOf(ipprotoTcp), Integer.valueOf(tcpKeepCnt), Integer.valueOf(3));
        } catch (Throwable ignored) {
        }
    }

    private static int osConst(String name, int fallback) {
        try {
            return Class.forName("libcore.io.OsConstants").getField(name).getInt(null);
        } catch (Throwable unavailable) {
            return fallback;
        }
    }

    static final class KeyReads {
        int retries, unavailable;

        synchronized void update(int retry, boolean missing) {
            retries = Math.min(9999, retries + retry);
            if (missing && unavailable < 9999) unavailable++;
        }
    }
    static volatile KeyReads keys = new KeyReads();
    /** Host JVM tests only: r1 key files when libDCarPlay.so has no in-memory key. Never set on the head unit. */
    static volatile boolean hostKeyFiles;

    private static boolean validLayout(int mask) {
        return mask >= 0 && ((mask & CpClimateCatalog.TEMPERATURE_MASK) == 0
                || (mask & CpClimateCatalog.TEMPERATURE_GROUPS) != 0);
    }

    /**
     * The lane's 76-byte record in the r1 file layout: seed (unused), the key to read the phone with, the key to write
     * with and the layout mask. libDCarPlay.so hands over the 64 key bytes once and wipes its slot; the copy here is
     * wiped right after use. Native-only trailer (bytes 76..79) binds the optional demo to an admitted
     * S2 session with a published catalogue. Bytes 80..83 identify that exact native
     * connection even with the demo off. Legacy files never grant either feature.
     */
    byte[] readKeys() {
        byte[] taken = new byte[DCarPlayBridge.KEY_BYTES];
        try {
            int result;
            int demoGeneration = 0, nativeSession = 0;
            byte[] tagged = new byte[DCarPlayBridge.KEY_BYTES + 8];
            try {
                result = DCarPlayBridge.takeVsSession(lane, tagged);
                if (result > 0 || result == Integer.MIN_VALUE) {
                    System.arraycopy(tagged, 0, taken, 0, DCarPlayBridge.KEY_BYTES);
                    if (CpDemoPage.requested()) demoGeneration = be32(tagged, DCarPlayBridge.KEY_BYTES);
                    nativeSession = be32(tagged, DCarPlayBridge.KEY_BYTES + 4);
                    if (nativeSession != 0 && demoGeneration != nativeSession) demoGeneration = 0;
                }
            } finally {
                Arrays.fill(tagged, (byte) 0);
            }
            // Older DSOs reject the extended buffer before consuming the VS slot.
            if (result == -1) result = DCarPlayBridge.takeVsKey(lane, taken);
            int mask = -1;
            // Native metadata is the unsigned 31-bit layout plus one.
            // 0 means empty, -1 requests legacy handling. Only 0x80000000
            // is a valid negative jint (every layout bit set).
            if (result > 0 || result == Integer.MIN_VALUE) {
                // Java subtraction wraps at MIN_VALUE, inverting the
                // native increment without a DEX resource-like literal.
                mask = result - 1;
            } else if (result == -1 && DCarPlayBridge.takeStreamKey(lane, taken) == DCarPlayBridge.KEY_BYTES) {
                // 이전 64바이트 전용 DSO는 레이아웃 선택자를 거부하고 키를 소비하지 않는다.
                mask = CarPlayPolicy.keyMask();
            }
            if (validLayout(mask)) {
                byte[] record = new byte[nativeSession != 0 ? 84 : demoGeneration != 0 ? 80 : 76];
                if (nativeSession != 0) put32(record, 80, nativeSession);
                if (demoGeneration != 0) put32(record, 76, demoGeneration);
                System.arraycopy(taken, 0, record, 8, DCarPlayBridge.KEY_BYTES);
                record[72] = (byte) mask;
                record[73] = (byte) (mask >>> 8);
                record[74] = (byte) (mask >>> 16);
                record[75] = (byte) (mask >>> 24);
                keys.update(0, false);
                return record;
            }
        } finally {
            Arrays.fill(taken, (byte) 0);
        }
        if (!hostKeyFiles) {
            keys.update(0, true);
            return null;
        }
        byte[] fromFile = readKeyFile();
        if (fromFile != null) {
            DCarPlayBridge.tryInstallHostStreamEngine();
        }
        return fromFile;
    }

    private byte[] readKeyFile() {
        File f = new File(dir, "cpc-vs-" + lane + ".key");
        KeyReads observed = keys;
        try {
            if (f.exists() && (!f.isFile() || !f.getCanonicalFile().equals(f.getAbsoluteFile()))) {
                observed.update(0, true);
                return null;
            }
        } catch (Exception e) {
            observed.update(0, true);
            return null;
        }
        int retry = 0;
        while (true) {
            byte[] result = keyFile(f);
            if (result != null || retry == 3 || Thread.currentThread().isInterrupted()) {
                observed.update(retry, result == null);
                return result;
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                observed.update(retry, true);
                return null;
            }
            retry++;
        }
    }

    private static byte[] keyFile(File f) {
        byte[] b = new byte[76];
        try {
            if (!f.isFile() || !f.getCanonicalFile().equals(f.getAbsoluteFile())) return null;
            InputStream in = new FileInputStream(f);
            try {
                int got = 0;
                while (got < b.length) {
                    int n = in.read(b, got, b.length - got);
                    if (n <= 0) {
                        Arrays.fill(b, (byte) 0);
                        return null;
                    }
                    got += n;
                }
                if (in.read() == -1) return b;
                Arrays.fill(b, (byte) 0);
                return null;
            } finally {
                in.close();
            }
        } catch (Exception e) {
            Arrays.fill(b, (byte) 0);
            return null;
        }
    }

    static void setExpectedPeerForTest(InetAddress peer) {
        pinnedAirPlayPeer = peer;
    }

    static void pinSessionPeer(int gen, InetAddress peer) {
        if (peer == null) return;
        byte[] norm = normalizeIpBytes(peer.getAddress());
        if (norm == null || isUnspecifiedOrLoopback(norm) || !isPrivateOrLinkLocalNormalized(norm)) return;
        synchronized (PEER_LOCK) {
            if (gen == sessionGen) {
                sessionPeer = peer;
                sessionPeerGen = gen;
            }
        }
    }

    static void clearSessionPeer() {
        synchronized (PEER_LOCK) {
            sessionPeer = null;
            sessionPeerGen = 0;
        }
    }

    /** Shared peer gate for VsChannel and ThemeChannels: loopback (host tests) or local link matching active AirPlay peer. */
    static boolean localPeer(Socket sock) {
        return acceptFrom(sock);
    }

    static boolean acceptFrom(Socket sock) {
        return sock != null && acceptFrom(sock.getInetAddress());
    }

    static boolean acceptFrom(InetAddress addr) {
        if (addr == null) return false;
        byte[] actual = normalizeIpBytes(addr.getAddress());
        if (actual == null) return false;
        if (isLoopbackNormalized(actual)) return true;
        if (!isPrivateOrLinkLocalNormalized(actual)) return false;

        List<byte[]> expected = new ArrayList<byte[]>(4);
        InetAddress pinned = pinnedAirPlayPeer;
        if (pinned != null) {
            addNormalizedIp(expected, pinned.getAddress());
        }
        readProcAirPlayPeers(procNetDir, expected);
        synchronized (PEER_LOCK) {
            if (sessionPeer != null && sessionPeerGen == sessionGen) {
                addNormalizedIp(expected, sessionPeer.getAddress());
            }
        }
        if (expected.isEmpty()) return true;
        for (int i = 0; i < expected.size(); i++) {
            if (Arrays.equals(actual, expected.get(i))) return true;
        }
        return false;
    }

    static boolean sameIp(InetAddress a, InetAddress b) {
        if (a == null || b == null) return false;
        byte[] na = normalizeIpBytes(a.getAddress());
        byte[] nb = normalizeIpBytes(b.getAddress());
        return na != null && nb != null && Arrays.equals(na, nb);
    }

    static boolean localAddress(InetAddress a) {
        if (a == null) return false;
        byte[] norm = normalizeIpBytes(a.getAddress());
        return isLoopbackNormalized(norm) || isPrivateOrLinkLocalNormalized(norm);
    }

    private static byte[] normalizeIpBytes(byte[] raw) {
        if (raw == null) return null;
        if (raw.length == 4) return raw;
        if (raw.length == 16) {
            boolean v4Mapped = true;
            for (int i = 0; i < 10; i++) {
                if (raw[i] != 0) {
                    v4Mapped = false;
                    break;
                }
            }
            if (v4Mapped && (raw[10] & 0xff) == 0xff && (raw[11] & 0xff) == 0xff) {
                return new byte[] { raw[12], raw[13], raw[14], raw[15] };
            }
            return raw;
        }
        return null;
    }

    private static boolean isLoopbackNormalized(byte[] b) {
        if (b == null) return false;
        if (b.length == 4) {
            return (b[0] & 0xff) == 127;
        }
        if (b.length == 16) {
            for (int i = 0; i < 15; i++) {
                if (b[i] != 0) return false;
            }
            return b[15] == 1;
        }
        return false;
    }

    private static boolean isPrivateOrLinkLocalNormalized(byte[] b) {
        if (b == null) return false;
        if (b.length == 4) {
            int b0 = b[0] & 0xff;
            int b1 = b[1] & 0xff;
            return b0 == 10
                    || (b0 == 172 && (b1 & 0xf0) == 16)
                    || (b0 == 192 && b1 == 168)
                    || (b0 == 169 && b1 == 254);
        }
        if (b.length == 16) {
            int b0 = b[0] & 0xff;
            int b1 = b[1] & 0xff;
            return (b0 == 0xfe && (b1 & 0xc0) == 0x80)
                    || (b0 & 0xfe) == 0xfc
                    || (b0 == 0xfe && (b1 & 0xc0) == 0xc0);
        }
        return false;
    }

    private static boolean isUnspecifiedOrLoopback(byte[] ip) {
        if (ip == null) return true;
        if (isLoopbackNormalized(ip)) return true;
        if (ip.length == 4) {
            return ip[0] == 0 && ip[1] == 0 && ip[2] == 0 && ip[3] == 0;
        }
        if (ip.length == 16) {
            for (int i = 0; i < 16; i++) {
                if (ip[i] != 0) return false;
            }
            return true;
        }
        return false;
    }

    private static void addNormalizedIp(List<byte[]> list, byte[] raw) {
        byte[] norm = normalizeIpBytes(raw);
        if (norm == null || isUnspecifiedOrLoopback(norm)) return;
        for (int i = 0; i < list.size(); i++) {
            if (Arrays.equals(list.get(i), norm)) return;
        }
        list.add(norm);
    }

    static void readProcAirPlayPeers(File procNet, List<byte[]> out) {
        if (procNet == null || out == null) return;
        parseProcTcpFile(new File(procNet, "tcp"), 1, out);
        parseProcTcpFile(new File(procNet, "tcp6"), 4, out);
    }

    private static void parseProcTcpFile(File file, int words, List<byte[]> out) {
        try {
            if (!file.isFile() || !file.canRead()) return;
            boolean le = ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN;
            int addrHexLen = words * 8;
            BufferedReader reader = new BufferedReader(new InputStreamReader(new FileInputStream(file), "US-ASCII"));
            try {
                String line = reader.readLine(); // skip header
                int lines = 0;
                while ((line = reader.readLine()) != null && ++lines <= 4096) {
                    String trimmed = line.trim();
                    if (trimmed.length() == 0) continue;
                    String[] cols = splitWhitespace(trimmed, 5);
                    if (cols == null || !"01".equalsIgnoreCase(cols[3])) continue;
                    int localColon = cols[1].indexOf(':');
                    int remColon = cols[2].indexOf(':');
                    if (localColon != addrHexLen || remColon != addrHexLen) continue;
                    int localPort = parseHex16(cols[1], localColon + 1);
                    if (localPort != AIRPLAY_PORT) continue;
                    byte[] remBytes = decodeProcHexIp(cols[2], 0, words, le);
                    if (remBytes != null) {
                        addNormalizedIp(out, remBytes);
                    }
                }
            } finally {
                reader.close();
            }
        } catch (Throwable ignored) {
        }
    }

    private static String[] splitWhitespace(String s, int needed) {
        String[] res = new String[needed];
        int idx = 0, i = 0, n = s.length();
        while (i < n && idx < needed) {
            while (i < n && s.charAt(i) <= ' ') i++;
            if (i >= n) break;
            int start = i;
            while (i < n && s.charAt(i) > ' ') i++;
            res[idx++] = s.substring(start, i);
        }
        return idx == needed ? res : null;
    }

    private static int parseHex16(String s, int off) {
        if (s.length() - off != 4) return -1;
        int v = 0;
        for (int i = 0; i < 4; i++) {
            int d = hexDigit(s.charAt(off + i));
            if (d < 0) return -1;
            v = (v << 4) | d;
        }
        return v;
    }

    private static byte[] decodeProcHexIp(String s, int off, int words, boolean littleEndian) {
        if (s.length() - off < words * 8) return null;
        byte[] out = new byte[words * 4];
        for (int w = 0; w < words; w++) {
            int base = off + w * 8;
            for (int b = 0; b < 4; b++) {
                int charPos = littleEndian ? base + (3 - b) * 2 : base + b * 2;
                int hi = hexDigit(s.charAt(charPos));
                int lo = hexDigit(s.charAt(charPos + 1));
                if (hi < 0 || lo < 0) return null;
                out[w * 4 + b] = (byte) ((hi << 4) | lo);
            }
        }
        return out;
    }

    private static int hexDigit(char c) {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'A' && c <= 'F') return c - 'A' + 10;
        if (c >= 'a' && c <= 'f') return c - 'a' + 10;
        return -1;
    }

    static byte[] pack(int kind, int type, long token, byte[] body) {
        byte[] p = new byte[HEADER + body.length];
        put32(p, 0, p.length);
        put32(p, 4, kind);
        put32(p, 16, type);
        put32(p, 20, (int) (token >>> 32));
        put32(p, 24, (int) token);
        System.arraycopy(body, 0, p, HEADER, body.length);
        return p;
    }

    static int be32(byte[] b, int at) {
        return (b[at] & 0xff) << 24 | (b[at + 1] & 0xff) << 16 | (b[at + 2] & 0xff) << 8 | (b[at + 3] & 0xff);
    }

    static void put32(byte[] b, int at, int v) {
        b[at] = (byte) (v >>> 24); b[at + 1] = (byte) (v >>> 16); b[at + 2] = (byte) (v >>> 8); b[at + 3] = (byte) v;
    }

    static void close(Socket s) {
        try {
            s.close();
        } catch (Exception e) {
            // already closed
        }
    }
}
