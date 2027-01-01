// SPDX-License-Identifier: GPL-3.0-or-later
// From CarPlay Ultra-Lite 1.0.0 (cp-climate contributors, GPL-3.0-or-later) mod/src/ioniq6/cpclimate/VsChannel.java,
// modified 2026-11-11 for Danpung (package kr.danpung.cpc; climate only). Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI).
package kr.danpung.cpc;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Arrays;
import java.util.List;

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

    /** Session generation bumped on session end / teardown to isolate VehicleState across CarPlay sessions. */
    static volatile int sessionGen;
    /** the real car (DCoreClimateClient), attached to each session's VehicleState; null in tests without one */
    static volatile VehicleState.Car car;

    /** Test/runtime override for expected active AirPlay peer IP. */
    static volatile InetAddress pinnedAirPlayPeer;
    static File procNetDir = new File("/proc/net");
    private static final Object PEER_LOCK = new Object();
    private static InetAddress sessionPeer;
    private static int sessionPeerGen;

    private static final Object VS_FILE_LOCK = new Object();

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
    private final long[] connection = new long[1];
    private boolean cipherActive;
    volatile Socket current;
    private Writer writer;
    volatile ServerSocket server;
    private volatile boolean stopped;

    void invalidateCipher() {
        synchronized (cipherLock) {
            connection[0]++;
            if (cipherActive) DCarPlayBridge.streamCipherInit(lane, null);
            cipherActive = false;
        }
    }

    /** Both VehicleState and UI Sync use one generation-checked transport. */
    static class Writer {
        final OutputStream os;
        final int slot;
        final Socket sock;
        final VehicleState session;
        private final Object cipherGuard;
        private final long[] genCell;
        private final long expectedGen;
        private byte[] sealBuf = new byte[MAX_FRAME_BYTES];

        Writer(Socket sock, OutputStream os, int slot) {
            this(sock, os, slot, null, null, null, 0L);
        }

        Writer(Socket sock, OutputStream os, int slot, Object cipherGuard, long[] genCell, long expectedGen) {
            this(sock, os, slot, null, cipherGuard, genCell, expectedGen);
        }

        Writer(Socket sock, OutputStream os, int slot, VehicleState session) {
            this(sock, os, slot, session, null, null, 0L);
        }

        Writer(Socket sock, OutputStream os, int slot, VehicleState session,
               Object cipherGuard, long[] genCell, long expectedGen) {
            this.sock = sock;
            this.os = os;
            this.slot = slot;
            this.session = session;
            this.cipherGuard = cipherGuard == null ? this : cipherGuard;
            this.genCell = genCell;
            this.expectedGen = expectedGen;
        }

        boolean receive(byte[] frame, int length, Inbox box) throws IOException {
            int bytes = length - FRAME_OVERHEAD;
            box.reserve(bytes);
            synchronized (cipherGuard) {
                if (genCell == null || genCell[0] != expectedGen) return false;
                if (DCarPlayBridge.streamOpen(slot, frame, 0, length, box.bytes, box.used) != bytes)
                    throw new IOException("stream authentication failed");
            }
            box.used += bytes;
            return true;
        }

        synchronized void send(byte[] p) throws IOException {
            int needed = DCarPlayBridge.vehicle(119, p.length, 0, 0, null, 0, 0);
            if (needed <= 0) throw new IOException("invalid stream package");
            if (sealBuf.length < needed) {
                sealBuf = new byte[needed];
            }
            int sealedBytes;
            synchronized (cipherGuard) {
                if (genCell != null && genCell[0] != expectedGen)
                    throw new IOException("stale stream generation");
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
            if (a.mediaLevel >= 0) session.levelSending();
            if (to != null && to.send(session, a.message)) sentLane = to.lane;
            else if (other != null && other.send(session, a.message)) sentLane = other.lane;
            if (a.mediaLevel >= 0) session.levelSent(a.mediaLevel, sentLane >= 0);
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
        long now = VehicleState.monoMs();
        VehicleState target;
        boolean rotateSummary;
        synchronized (state) {
            if (sock != null && (current != sock || sock.isClosed())) return null;
            VehicleState cur = state[0];
            int[] layout = {
                    demoGeneration, nativeSession, cur == null ? 0 : 1, cur == null ? 0 : cur.sessionGen,
                    cur == null ? 0 : cur.boundLanes, cur == null ? 0 : cur.demoGeneration,
                    cur == null ? 0 : cur.nativeSession, cur == null ? 0 : cur.climateMask,
                    cur == null ? 0 : cur.climateSteps };
            int action = DCarPlayBridge.vehicle(120, lane, packedLayout, sessionGen, layout, 0, 0);
            if (action != 1 && action != 2) return null;
            if (action == 2) {
                cur.boundLanes = layout[1];
                out.log("VS" + lane + " joins the session's vehicle state");
                target = cur;
                rotateSummary = false;
            } else {
                sessionGen = layout[0];
                clearSessionPeer();
                VehicleState vs = new VehicleState(out, true, DanpungClimate.themeOn() && !DanpungClimate.controlsOn(), layout[2], layout[3], demoGeneration, nativeSession);
                vs.car = car;
                vs.sessionGen = layout[0];
                vs.boundLanes = layout[1];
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
        writeVsSummaryChecked(dir, target, rotateSummary, state, 0);
        return target;
    }

    /** Ends the active CarPlay session so subsequent connections never inherit prior subscriptions. */
    static void endSession(VehicleState[] state, VsChannel[] lanes) {
        CarPlayPolicy.sessionEnded();
        clearSessionPeer();
        Socket[] sockets = lanes == null ? null : new Socket[lanes.length];
        VehicleState ending;
        File directory = null;
        int generation;
        synchronized (state == null ? VsChannel.class : state) {
            ending = state == null ? null : state[0];
            generation = sessionGen = DCarPlayBridge.vehicle(142,sessionGen,0,0,null,0,0);
            if (state != null) state[0] = null;
            if (lanes != null) for (int i=0; i<lanes.length; i++) {
                VsChannel channel = lanes[i];
                if (channel == null) continue;
                if (directory == null) directory = channel.dir;
                sockets[i] = channel.current;
                channel.current = null;
            }
        }
        DanpungClimate.panelChanged();
        if (generation > 0 && ending != null && directory != null)
            writeVsSummaryChecked(directory,ending,false,null,generation);
        if (lanes != null) for (VsChannel ch : lanes) if (ch != null) ch.invalidateCipher();
        if (sockets != null) for (Socket s : sockets) if (s != null) close(s);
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
        Socket socket = detach(null);
        invalidateCipher();
        if (socket != null) close(socket);
    }

    private Socket detach(Socket expected) {
        synchronized (state != null ? state : this) {
            Socket found = current;
            if (expected == null || expected == found) current = null;
            return found;
        }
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
            detach(sock);
            close(sock);
            return;
        }
        // Danpung: no peer address in the log (a link-local IPv6 address can carry the phone's MAC)
        out.log("VS" + lane + " connection from the phone");
        int logged = 0;
        VehicleState sessionVs = null;
        long myGen = 0L;
        try {
            byte[] key64 = new byte[DCarPlayBridge.KEY_BYTES];
            int[] session = new int[3];
            int initRc;
            try {
                if (!readKeys(key64,session)) {
                    out.log("VS" + lane + " no keys from the SETUP: closed");
                    return;
                }
                synchronized (cipherLock) {
                    synchronized (state == null ? cipherLock : state) {
                        if ((state != null && current != sock) || sock.isClosed()) return;
                    }
                    myGen = ++connection[0];
                    initRc = DCarPlayBridge.streamCipherInit(lane, key64);
                    cipherActive = initRc >= 0;
                }
            } finally {
                Arrays.fill(key64, (byte) 0);
            }
            if (initRc < 0) {
                out.log("VS" + lane + " cipher init failed: closed");
                return;
            }
            InputStream in = sock.getInputStream();
            OutputStream os = sock.getOutputStream();
            sessionVs = openSession(sock, session[0], session[1], session[2]);
            if (sessionVs == null) return;
            Writer w = new Writer(sock, os, lane, sessionVs, cipherLock, connection, myGen);
            synchronized (this) {
                if (current != sock || sock.isClosed()) return;
                writer = w;
            }
            byte[] frameBuf = new byte[MAX_FRAME_BYTES];
            Inbox box = new Inbox();
            boolean peerPinned = false;
            int sealedLen;
            while ((sealedLen = readFrame(in, frameBuf)) >= 0) {
                if (!w.receive(frameBuf, sealedLen, box)) return;
                if (!peerPinned) {
                    pinSessionPeer(sessionVs.sessionGen, sock.getInetAddress());
                    peerPinned = true;
                }
                while (box.next()) {
                    int kind=box.header[0], type=box.header[1];
                    int report = sessionVs.noteRx(type, logged++);
                    box.acknowledge(w);
                    if ((report & 2) != 0) out.log("VS" + lane + " kind=" + kind + " type=" + type + " bytes=" + box.length());
                    VehicleState active;
                    synchronized (state) {
                        active = state[0];
                    }
                    if (active != sessionVs) return;
                    if ((box.header[4] & 2) != 0) {
                        deliver(sessionVs, sessionVs.handle(lane, box.bytes, box.start, box.length()));
                        if (sessionVs.demo != null) sessionVs.demo.dispatch(this);
                    }
                    if ((report & 1) != 0) {
                        writeLiveSessionSummary(sessionVs, myGen);
                    }
                }
            }
            out.log("VS" + lane + " connection closed by the phone after " + logged + " message(s)");
        } catch (Throwable t) {
            out.log("VS" + lane + " connection ended: " + t.getClass().getSimpleName());
        } finally {
            release(sock, sessionVs, myGen);
        }
    }

    private void release(Socket sock, VehicleState session, long generation) {
        boolean removed;
        synchronized (this) {
            removed = writer != null && writer.sock == sock;
            if (removed) writer = null;
        }
        try {
            if (session != null) {
                if (removed) session.mediaClosed(lane);
                writeLiveSessionSummary(session, generation);
            }
        } finally {
            if (generation != 0L) {
                synchronized (cipherLock) {
                    if (connection[0] == generation) {
                        connection[0]++;
                        cipherActive = false;
                        DCarPlayBridge.streamCipherInit(lane, null);
                    }
                }
            }
            detach(sock);
            close(sock);
        }
    }

    private void writeLiveSessionSummary(VehicleState sessionVs, long myGen) {
        if (dir == null || sessionVs == null || myGen == 0L) return;
        synchronized (cipherLock) {
            if (connection[0] != myGen) return;
            synchronized (state == null ? cipherLock : state) {
                if (sessionVs.sessionGen != sessionGen || (state != null && state[0] != sessionVs)) return;
            }
        }
        writeVsSummaryChecked(dir, sessionVs, false, state, 0);
    }

    // Both sockets share the same frame contract. EOF is clean only between records.
    static int readFrame(InputStream in, byte[] frame) throws IOException {
        if (frame.length < 2) throw new IOException("frame buffer");
        int at = 0, end = 2;
        while (at < end) {
            int count = in.read(frame, at, end - at);
            if (count < 0 && at == 0) return -1;
            if (count <= 0) throw new IOException("short stream frame");
            at += count;
            if (at == 2 && end == 2) {
                end = DCarPlayBridge.vehicle(118, frame[0] & 255, frame[1] & 255, frame.length, null, 0, 0);
                if (end < FRAME_OVERHEAD) throw new IOException("invalid frame length (limit 0x4000)");
            }
        }
        return end;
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

    private static void writeVsSummaryChecked(File directory, VehicleState vs, boolean rotatePrev,
                                              VehicleState[] liveStateRef, int expectedEndedGen) {
        if (directory == null || vs == null) return;
        int[] fields;
        synchronized (vs) {
            fields = new int[8];
            fields[0] = vs.sessionGen;
            fields[1] = vs.boundLanes;
            System.arraycopy(vs.traffic,0,fields,2,6);
            if (vs.demo!=null) {
                fields=Arrays.copyOf(fields,11);
                System.arraycopy(vs.demo.summary(),0,fields,8,3);
            }
        }
        byte[] line = new byte[120];
        int n=DCarPlayBridge.vehicleFrame(6,line,0,line.length,fields,0);
        if (n<=0) return;
        synchronized (VS_FILE_LOCK) {
            int mode = expectedEndedGen>0 ? 3 : rotatePrev ? 1 : 0;
            if (liveStateRef!=null) {
                synchronized (liveStateRef) { mode=liveStateRef[0]==vs ? 2 : -1; }
            }
            if (DCarPlayBridge.vehicle(101,mode,fields[0],sessionGen,null,expectedEndedGen,0)!=1) return;
            if (SeatSnapshot.publish(directory,VS_FILE,VS_TMP_FILE,vs.recordedGen!=fields[0],line,n)) vs.recordedGen=fields[0];
        }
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
        final int[] counts = new int[2];

        synchronized void update(int retry, boolean missing) {
            DCarPlayBridge.vehicle(146,retry,missing ? 1 : 0,0,counts,0,0);
        }
    }
    static volatile KeyReads keys = new KeyReads();

    // One 64-byte output, wiped by serve even on early return. Only layout
    // and public generation counters are passed to the native grant policy.
    boolean readKeys(byte[] key64,int[] session) {
        byte[] tagged=new byte[DCarPlayBridge.KEY_BYTES+8];
        try {
            int taken=DCarPlayBridge.takeVsSession(lane,tagged);
            session[1]=be32(tagged,DCarPlayBridge.KEY_BYTES);
            session[2]=be32(tagged,DCarPlayBridge.KEY_BYTES+4);
            int action=DCarPlayBridge.vehicle(137,0,taken,CpDemoPage.requested()?1:0,session,lane,0);
            if(action==1)System.arraycopy(tagged,0,key64,0,DCarPlayBridge.KEY_BYTES);
            if(action==2)action=DCarPlayBridge.vehicle(137,1,DCarPlayBridge.takeVsKey(lane,key64),0,session,lane,0);
            if(action==3) {
                int layout=DCarPlayBridge.takeStreamKey(lane,key64)==DCarPlayBridge.KEY_BYTES
                        ?CarPlayPolicy.keyMask():-1;
                action=DCarPlayBridge.vehicle(137,2,layout,0,session,lane,0);
            }
            keys.update(0,action!=1);
            return action==1;
        } finally {
            Arrays.fill(tagged,(byte)0);
        }
    }

    static void pinSessionPeer(int gen, InetAddress peer) {
        if (addressKind(peer) != 2) return;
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

    /** Rust returns a classification or an address match. No peer table is retained. */
    private static int bytes(InetAddress source, int[] dest, int offset) {
        if (source == null) return 0;
        byte[] raw = source.getAddress();
        if (raw.length != 4 && raw.length != 16) return 0;
        for (int i = 0; i < raw.length; i++) dest[offset + i] = raw[i] & 255;
        return raw.length;
    }

    private static int addressKind(InetAddress source) {
        int[] io = new int[16];
        return DCarPlayBridge.vehicle(30, bytes(source, io, 0), 0, 0, io, 0, 0);
    }

    static boolean acceptFrom(InetAddress addr) {
        int[] io = new int[16 + 256];
        int length = bytes(addr, io, 0);
        int kind = DCarPlayBridge.vehicle(30, length, 0, 0, io, 0, 0);
        if (kind != 2) return kind == 1;
        int facts = expected(length, io, pinnedAirPlayPeer);
        File proc = procNetDir;
        if (proc != null) {
            facts |= observations(new File(proc, "tcp"), 1, length, io);
            facts |= observations(new File(proc, "tcp6"), 4, length, io);
        }
        InetAddress owner;
        synchronized (PEER_LOCK) {
            owner = sessionPeerGen == sessionGen ? sessionPeer : null;
        }
        facts |= expected(length, io, owner);
        return DCarPlayBridge.vehicle(34, kind, facts, 0, null, 0, 0) == 1;
    }

    private static int expected(int length, int[] io, InetAddress address) {
        if (address == null) return 0;
        return DCarPlayBridge.vehicle(32, length, bytes(address, io, 16), 0, io, 0, 0);
    }

    static boolean sameIp(InetAddress a, InetAddress b) {
        int[] io = new int[32];
        return DCarPlayBridge.vehicle(31, bytes(a, io, 0), bytes(b, io, 16), 0, io, 0, 0) == 1;
    }

    static boolean localAddress(InetAddress a) { return addressKind(a) > 0; }

    private static int observations(File file, int words, int length, int[] io) {
        int facts = 0;
        try {
            if (!file.isFile() || !file.canRead()) return 0;
            BufferedReader reader = new BufferedReader(new InputStreamReader(new FileInputStream(file), "US-ASCII"));
            try {
                reader.readLine(); // Header
                for (int n = 0; n < 4096; n++) {
                    String line = reader.readLine();
                    if (line == null) break;
                    // Only the leading columns are needed, even with tcp6 addresses.
                    int count = Math.min(line.length(), io.length - 16);
                    for (int i = 0; i < count; i++) io[16 + i] = line.charAt(i);
                    facts |= DCarPlayBridge.vehicle(33, length, count, words, io, 0, 0);
                }
            } finally {
                reader.close();
            }
        } catch (Throwable ignored) { }
        return facts;
    }

    /** Owned by one socket reader. A packet is exposed only after its whole
     * header and body fit in the authenticated prefix of this connection. */
    static final class Inbox {
        byte[] bytes = new byte[32*1024];
        final int[] header = new int[5];
        int used;
        private int at, start;

        void reserve(int length) throws IOException {
            if (at > 0) {
                used -= at;
                if (used > 0) System.arraycopy(bytes,at,bytes,0,used);
                at = 0;
            }
            int capacity = DCarPlayBridge.vehicle(84,used,length,bytes.length,null,0,0);
            if (capacity < 0) throw new IOException("package limit");
            if (bytes.length != capacity) bytes = Arrays.copyOf(bytes,capacity);
        }

        boolean next() throws IOException {
            if (used-at < HEADER) return false;
            int size = DCarPlayBridge.vehicleFrame(1,bytes,at,used-at,header,0);
            if (size < 0) throw new IOException("invalid package size");
            if (size == 0) return false;
            start = at+HEADER;
            at += size;
            return true;
        }

        int length() { return at-start; }
        byte[] body() { return Arrays.copyOfRange(bytes,start,at); }

        void acknowledge(Writer out) throws IOException {
            if ((header[4] & 1) != 0)
                out.send(pack(REPLY,0,((long)header[2]<<32) | (header[3]&0xffffffffL),new byte[0]));
        }

        int uiSync(byte[] out) {
            return DCarPlayBridge.uiSyncStep(1,bytes,start,length(),out);
        }
    }

    static byte[] pack(int kind, int type, long token, byte[] body) {
        return pack(kind,type,token,body,0,body.length);
    }

    static byte[] pack(int kind,int type,long token,byte[] body,int from,int to) {
        if(from<0||to<from||to>body.length||to-from>MAX_PACKAGE-HEADER)
            throw new IllegalArgumentException("package limit");
        byte[] packet=new byte[HEADER+(to-from)];
        if (DCarPlayBridge.vehicleFrame(2,packet,0,packet.length,new int[]{kind,type},token)!=HEADER)
            throw new IllegalStateException("vehicle header");
        System.arraycopy(body,from,packet,HEADER,to-from);
        return packet;
    }

    static int be32(byte[] b, int at) {
        return java.nio.ByteBuffer.wrap(b).getInt(at);
    }

    static void close(Socket s) {
        try {
            s.close();
        } catch (Exception e) {
            // already closed
        }
    }
}
