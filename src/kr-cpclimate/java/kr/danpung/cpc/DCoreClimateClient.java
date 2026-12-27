// SPDX-License-Identifier: GPL-3.0-or-later
// Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI).
package kr.danpung.cpc;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import kr.danpung.dnative.DCarPlayBridge;

/**
 * DiPO의 CP 전용 DCL1 연결. 단일 워커가 소켓을 소유하며 VS 스레드는 스냅샷만 읽는다.
 * dp-climate가 없으면 준비 표식 없이(순정 CarPlay) 재연결만 계속한다. 대체 Java 공조 엔진은 없다.
 */
final class DCoreClimateClient extends Thread implements VehicleState.Car {
    private static final int CHANNEL = 1;
    private static final int HELLO = 0x01, HELLO_OK = 0x02, REQ = 0x10, REP = 0x11;
    private static final int SUB = 0x20, EVT = 0x21, PING = 0x30, PONG = 0x31;
    private static final int INITIAL_MS = 350, REQUEST_MS = 600;
    private static final int WAKE_MS = 20;
    private static final int OBSERVE = 54, PLAN = 55, RESULT = 56, WAKE = 57;
    private static final int SNAPSHOT_TTL_MS = 1000;
    private static final long TELEMETRY_REFRESH_MS = 2000L;
    // TD-069: just under one 100 ms socket wait, so every idle pass reads the level once.
    private static final long VOLUME_READ_MS = 90L;
    // 공조 서버 쪽 소스 지문의 상위 64비트. tools/d_native/contract.py가 다시 쓴다. HELLO에 LE로 전송한다.
    private static final long BUILD_HASH = 0x4562743d4c2ba049L;
    static class Wire {
        int open() { return DCarPlayBridge.open(CHANNEL); }
        int send(int fd, byte[] frame, int timeoutMs) { return DCarPlayBridge.send(CHANNEL, fd, frame, timeoutMs); }
        int recv(int fd, byte[] destination, int timeoutMs) {
            return DCarPlayBridge.recv(CHANNEL, fd, destination, timeoutMs);
        }
        void close(int fd) { DCarPlayBridge.close(fd); }
    }

    private static final class Snapshot {
        final Object connection;
        final int caps;
        final int[] words;
        final long received;
        private volatile Map<Long,Object> decoded;

        // Reuse only the pure conversion. Every delivery still checks this
        // snapshot's age and processes pending writes and notifications.
        void reuse(Snapshot prior) {
            if (prior != null && connection == prior.connection && caps == prior.caps
                    && prior.decoded != null && Arrays.equals(words, prior.words)) decoded = prior.decoded;
        }

        Map<Long,Object> readings() {
            Map<Long,Object> ready = decoded;
            if (ready == null) {
                ready = Collections.unmodifiableMap(DCoreCpMap.readings(words, caps));
                decoded = ready;
            }
            return ready;
        }

        Snapshot(Object connection, int caps, int[] values) {
            this.connection = connection;
            this.received = mono();
            words = values;
            this.caps = AaClimateMap.step(words) == AaClimateMap.ANSWERED && caps >= 0
                    ? DCarPlayBridge.vehicle(47, caps, 0, 0, words, 0, 0) : -1;
        }
    }

    private static final class Batch {
        final VehicleState session;
        final int ticket;
        final Object connection;
        final long deadline;
        final List<DCoreCpMap.Goal> goals;
        Batch(VehicleState session, Object connection, List<DCoreCpMap.Goal> goals) {
            this.session = session;
            this.connection = connection;
            this.goals = goals;
            ticket = DanpungClimate.healthyTicket;
            deadline = mono() + VehicleState.HOLD_MS;
        }
    }

    private final VehicleState[] state;
    private final Wire wire;
    private final ArrayBlockingQueue<Batch> writes = new ArrayBlockingQueue<Batch>(32);
    // TD-070. 워커가 알림만 기다리는 동안의 소켓. VS 스레드는 이때만 PING으로 워커를 깨운다.
    // writes를 잠그고 바꾸므로 두 스레드가 한 소켓에 동시에 쓰거나 닫힌 번호에 쓰지 않는다.
    private int idleFd = -1;
    private volatile boolean working;
    // Worker-local pending observation, goal retry state and current vehicle words.
    private final int[] commands = new int[10 + AaClimateMap.REPLY_WORDS];
    // 기록용. 공조 값을 휴대폰에 마지막으로 넘긴 시각. 음량 같은 다른 알림은 세지 않는다. 워커만 쓴다.
    private long climateToldAt = -1;
    private final byte[] incoming = new byte[8 + 2048];
    // The worker alone uses this decode slot. Only a copy enters a snapshot.
    private final int[] reply = new int[2 + AaClimateMap.REPLY_WORDS];
    private volatile Snapshot latest;
    private volatile boolean stopped;
    // The DiPO service can be destroyed and created again in the same process.
    // Keep one worker, but never keep the previous service's UDS or pending writes.
    private final Object lifecycle = new Object();
    private volatile Object attached = new Object();
    private volatile Object serving = attached;
    volatile VsChannel[] lanes;
    private int nextId;
    private int previousCaps = -1;
    private boolean receivedEvent;
    private int lastSequence;
    private WeakReference<VehicleState> lastTelemetrySession;
    private long lastTelemetryAtMs;
    private boolean volumeOpen;
    private long volumeReadAt;

    DCoreClimateClient(VehicleState[] state) { this(state, new Wire()); }
    DCoreClimateClient(VehicleState[] state, Wire wire) {
        super("DCpUds");
        this.state = state;
        this.wire = wire;
        setDaemon(true);
    }

    private Snapshot fresh() {
        Snapshot s = latest;
        if (s == null || s.caps < 0 || !current() || parked()) return null;
        long age = mono() - s.received;
        return age >= 0 && age <= SNAPSHOT_TTL_MS ? s : null;
    }
    // Read-only telemetry has its own age bound. It never extends the
    // shorter window for a command or exposes the mutable snapshot array.
    int ambientHalfC() {
        Snapshot s = latest;
        if (s == null || s.caps < 0 || !current() || parked()) return AaClimateMap.AMBIENT_UNKNOWN;
        long age = mono() - s.received;
        int value = s.words[AaClimateMap.AMBIENT_HALF_C];
        return DCarPlayBridge.vehicle(41, 1, value, 0, null, age, 0) == 1 ? value : AaClimateMap.AMBIENT_UNKNOWN;
    }

    boolean stateFresh() {
        Snapshot s = fresh();
        return s != null;
    }
    int capabilities() {
        Snapshot s = fresh();
        return s != null ? s.caps : -1;
    }
    // A live subscription tracks hardware capability independently of the 1 s state TTL.
    // This mask is for session admission only. Never infer write permission from it.
    int connectedCaps() {
        Snapshot s = latest;
        return s != null && current() && !parked() ? s.caps : -1;
    }
    /** Diagnostics only: 1 no connection to DCore, 2 connected without the car's abilities, 3 abilities known. */
    int linkState() {
        Snapshot s = latest;
        return s == null || !current() ? 1 : s.caps < 0 ? 2 : 3;
    }
    // Use only a choice bound to this DCL1 connection and the exact published capability row.
    // This is a layout hint, never permission to send a command.
    int presentationFlags(int caps) {
        Snapshot s = latest;
        return s != null && caps >= 0 && s.caps == caps && current() && !parked()
                ? s.words[AaClimateMap.OPERABLE] : 0;
    }
    private boolean current() {
        Object owner = attached;
        return owner != null && serving == owner;
    }
    private static boolean parked() {
        return "1".equals(DanpungClimate.prop("sys.danpung.accstop"));
    }
    void attachService() {
        synchronized (lifecycle) {
            if (attached == null) attached = new Object();
            lifecycle.notifyAll();
        }
    }
    void detachService() {
        synchronized (lifecycle) {
            attached = null;
            lanes = null;
            latest = null;
            writes.clear();
        }
    }
    private boolean awaitService() {
        synchronized (lifecycle) {
            while (!stopped && attached == null) {
                try { lifecycle.wait(); } catch (InterruptedException wake) { }
            }
            serving = attached;
            return !stopped;
        }
    }
    private boolean needsState() {
        synchronized (state) {
            return state[0] != null && state[0].car == this && !state[0].themeOnly;
        }
    }
    boolean canWrite(long iid, Object value) {
        if (iid != ClimateMap.DRIVER_TARGET && iid != ClimateMap.PASSENGER_TARGET
                && iid != ClimateMap.DRIVER_ON && iid != ClimateMap.DRIVER_ZONE_ON
                && iid != ClimateMap.PASSENGER_ON && iid != ClimateMap.PASSENGER_ZONE_ON
                && iid != ClimateMap.ZONES_SYNCED) return true;
        Snapshot s = fresh();
        return s != null && DCoreCpMap.canWrite(s.words, s.caps, iid, value);
    }

    void seed(VehicleState session) {
        Snapshot s = fresh();
        session.fromDcore(s == null ? Collections.<Long,Object>emptyMap() : s.readings());
    }

    @Override public void phoneWrote(VehicleState session, Map<Long,Object> written, Map<Long,Object> now) {
        Snapshot s = fresh();
        if (session == null || s == null || stopped) return;
        List<DCoreCpMap.Goal> goals = DCoreCpMap.goals(written, now, session.climateSteps, s.words);
        if (goals.isEmpty()) return;
        synchronized (writes) {
            // 아직 보내지 않은 같은 항목은 마지막 값만 남긴다. 보낸 명령은 건드리지 않는다.
            for (Iterator<Batch> waiting = writes.iterator(); waiting.hasNext();) {
                Batch older = waiting.next();
                for (Iterator<DCoreCpMap.Goal> g = older.goals.iterator(); g.hasNext();)
                    if (replaces(goals, g.next())) g.remove();
                if (older.goals.isEmpty()) waiting.remove();
            }
            writes.offer(new Batch(session, s.connection, goals));
            if (idleFd >= 0) {
                byte[] ping = packet(PING,0);
                if (ping != null) wire.send(idleFd, ping, WAKE_MS);
            }
            idleFd = -1;
        }
    }
    /** 구역 전원은 앞선 값에 따라 뜻이 달라지므로 합치지 않는다. */
    private static boolean replaces(List<DCoreCpMap.Goal> newer, DCoreCpMap.Goal older) {
        for (DCoreCpMap.Goal g : newer) if (g.op == older.op && g.zone == 0 && older.zone == 0) return true;
        return false;
    }
    private boolean superseded(DCoreCpMap.Goal g) {
        synchronized (writes) {
            for (Batch newer : writes) if (replaces(newer.goals, g)) return true;
            return false;
        }
    }
    /** 다음 명령을 꺼낸다. 없으면 이 소켓에서 기다리는 중임을 알린다. */
    private Batch take(int fd) {
        synchronized (writes) {
            Batch next = writes.poll();
            working = next != null;
            idleFd = next == null ? fd : -1;
            return next;
        }
    }
    /** 휴대폰이 누른 값이 아직 차량으로 다 가지 않았다. 잠그지 않으므로 VS 잠금 안에서 불러도 된다. */
    boolean commanding() { return working || !writes.isEmpty(); }

    void shutdown() { stopped = true; interrupt(); }
    private static long mono() { return VehicleState.monoMs(); }
    private static int remaining(long deadline) throws IOException {
        long left = deadline - mono();
        if (left <= 0) throw new IOException("DCL1 deadline");
        return (int)Math.min(REQUEST_MS, left);
    }

    private static byte[] packet(int op, int... values) {
        byte[] frame = new byte[op == REQ ? 19 : 12];
        return DCarPlayBridge.climateFrame(op,values,frame,0L) == frame.length
                ? frame : null;
    }
    private Snapshot snapshot(Object connection, int caps) {
        return new Snapshot(connection, caps, Arrays.copyOfRange(reply,2,reply.length));
    }
    private void send(int fd, byte[] f, long deadline) throws IOException {
        synchronized (writes) { idleFd = -1; }
        if (f == null || stopped || !current() || wire.send(fd, f, remaining(deadline)) != f.length)
            throw new IOException("DCL1 send");
    }
    private int receive(int fd, int timeout) throws IOException {
        int n = wire.recv(fd, incoming, timeout);
        if (n == 0) return 0;
        int kind = DCarPlayBridge.climateFrame(0,reply,incoming,n);
        if (kind <= 0) throw new IOException("DCL1 frame");
        return kind;
    }

    /** 레일이 닫혔으면(킬스위치·퓨즈) 멈추고 DanpungClimate가 준비 표식을 철회한다. */
    private boolean closed() {
        if (DanpungClimate.dcoreStillAuthorized()) return false;
        stopped = true;
        DanpungClimate.revoke();
        return true;
    }

    private void announce(Snapshot s) {
        if (!current()) return;
        if (parked()) {
            latest = null;
            previousCaps = -1;
            writes.clear();
            DanpungClimate.capabilitiesLost(this);
            return;
        }
        s.reuse(latest);
        latest = s;
        if (commands[0] != 0) worker(OBSERVE,0,0,0,s,0);
        if (s.caps >= 0) {
            previousCaps = DanpungClimate.publishCapabilities(this, s.caps, previousCaps) ? s.caps : -1;
        } else {
            previousCaps = -1;
            DanpungClimate.capabilitiesLost(this);
        }
        deliver();
    }
    void deliver() {
        VsChannel[] channels = lanes;
        if (channels == null || channels.length < 2 || channels[1] == null) return;
        VehicleState session;
        synchronized (state) { session = state[0]; }
        if (session == null || session.car != this) {
            resetTelemetryState();
            return;
        }
        Snapshot s = fresh();
        Map<Long,Object> read = s == null ? Collections.<Long,Object>emptyMap() : s.readings();
        List<VehicleState.Out> climate = session.fromDcore(read);
        channels[1].deliver(session, climate);
        if (!climate.isEmpty()) climateToldAt = mono();
        if (shouldRefreshTelemetry(session)) {
            List<VehicleState.Out> telemOut = CpVehicleTelemetry.refresh(session);
            if (!telemOut.isEmpty()) {
                channels[1].deliver(session, telemOut);
            }
            // The level moved, but the fast reads are off. Ask again in case a screen event was lost.
            for (VehicleState.Out sent : telemOut)
                if (sent.mediaLevel >= 0 && !gaugeShown(session)) DanpungClimate.panelChanged();
            if (channels[1].mediaPeer(session) || (channels[0] != null && channels[0].mediaPeer(session)))
                channels[1].deliver(session, session.levelAgain());
        }
    }
    // A new VS session needs its first sample immediately. Do not retain
    // a previous phone's vehicle or subscriptions just to track the interval.
    private boolean shouldRefreshTelemetry(VehicleState session) {
        if (session.themeOnly) return false;
        long now = VehicleState.monoMs();
        synchronized (writes) {
            if (lastTelemetrySession == null || lastTelemetrySession.get() != session) {
                lastTelemetrySession = new WeakReference<VehicleState>(session);
            } else {
                long elapsed = now - lastTelemetryAtMs;
                if (elapsed >= 0 && elapsed < TELEMETRY_REFRESH_MS) return false;
            }
            lastTelemetryAtMs = now;
            return true;
        }
    }

    private boolean gaugeShown(VehicleState session) {
        if (session == null || session.car != this || !CpMusicPanel.gaugeShown(session.nativeSession)
                || !session.mediaReady()) return false;
        synchronized (state) { return state[0] == session; }
    }

    /** TD-069: while the phone shows its music gauge, follow the level between the regular samples.
     * One short read per pass and only the newest level, so a quick turn leaves nothing queued.
     * This worker also sends the regular sample, which keeps both in order. */
    private void followVolume() {
        CpMusicPanel.again(VehicleState.monoMs());
        VsChannel[] channels = lanes;
        VehicleState session;
        synchronized (state) { session = state[0]; }
        if (channels == null || channels.length < 2 || channels[1] == null || !gaugeShown(session)) {
            volumeOpen = false;
            return;
        }
        long start = VehicleState.monoMs();
        long gap = volumeOpen ? start - volumeReadAt : -1;
        if (gap >= 0 && gap < VOLUME_READ_MS) return;
        int turn = session.volumeTurn, percent = CpVehicleTelemetry.musicPercent();
        volumeOpen = true;
        volumeReadAt = start;
        long read = VehicleState.monoMs();
        // The call may have outlasted the session or the screen.
        if (percent < 0 || percent == session.toldLevel || !current() || !gaugeShown(session)) return;
        List<VehicleState.Out> news = session.musicLevel(percent, turn);
        if (news.isEmpty()) return;
        channels[1].deliver(session, news);
        // Milliseconds only. The change happened at most gap before this read.
        DanpungClimate.log("cpvoltx v=1 gap=" + gap + " read=" + (read - start)
                + " tx=" + (VehicleState.monoMs() - read) + " lane=" + session.mediaLane);
    }

    /** TD-067: this phone is still connected and may control the car. */
    boolean serves(VehicleState session) {
        synchronized (state) { if (state[0] != session) return false; }
        return session.car == this && current() && !parked() && DanpungClimate.controlsOn();
    }

    void tell(VehicleState session, List<VehicleState.Out> news) {
        VsChannel[] channels = lanes;
        if (channels != null && channels.length > 1 && channels[1] != null) channels[1].deliver(session, news);
    }

    private void resetTelemetryState() {
        synchronized (writes) { lastTelemetrySession = null; }
    }

    private void withCapabilities(Object connection) {
        announce(snapshot(connection,reply[1]));
    }
    private boolean unsolicited(int fd, Object connection, int kind, long deadline) throws IOException {
        if (kind == EVT) {
            int seq = reply[0];
            if (!receivedEvent || seq - lastSequence > 0) {
                receivedEvent = true;
                lastSequence = seq;
                long at = mono();
                climateToldAt = -1;
                withCapabilities(connection);
                if (climateToldAt >= 0)
                    DanpungClimate.log("ccbind v=1 role=2 evt=" + seq + " tx=" + (climateToldAt - at));
            }
            return true;
        }
        if (kind == PING) {
            send(fd, packet(PONG,reply[0]), deadline);
            return true;
        }
        return kind == PONG;
    }
    /** 알림 하나를 기다린다. 오면 바로 돌아온다. */
    private boolean await(int fd, Object connection, int timeout) throws IOException {
        int kind = receive(fd, timeout);
        if (kind > 0 && !unsolicited(fd, connection, kind, mono() + REQUEST_MS)) throw new IOException("DCL1 event");
        return kind > 0;
    }
    private int request(int fd, Object connection, int op, int expected, long deadline) throws IOException {
        int id = ++nextId;
        send(fd, packet(REQ,id,op,expected,remaining(deadline)), deadline);
        while (!stopped) {
            int kind = receive(fd, remaining(deadline));
            if (kind == 0) throw new IOException("DCL1 reply timeout");
            if (unsolicited(fd, connection, kind, deadline)) continue;
            if (kind != REP || reply[0] != id)
                throw new IOException("DCL1 reply");
            int why = reply[1];
            Snapshot prev = latest;
            // REP에는 caps_mask가 없다. 미준비 HelloOk 뒤라면 첫 유효 Evt가 장비를 알려 줄 때까지 기다린다.
            Snapshot s = snapshot(connection, prev == null ? -1 : prev.caps);
            if (op == 0 || (why == AaClimateMap.ANSWERED && AaClimateMap.step(s.words) == AaClimateMap.ANSWERED))
                announce(s);
            if (why != AaClimateMap.ANSWERED) return why;
            return op == 0 || s.words[0] == 1 ? AaClimateMap.ANSWERED : AaClimateMap.WHY_REQUEST;
        }
        return AaClimateMap.WHY_EXPIRED;
    }

    private int worker(int op, int a, int b, int c, Snapshot s, long arg) {
        if (s != null) System.arraycopy(s.words,0,commands,10,s.words.length);
        return DCarPlayBridge.vehicle(op,a,b,c,commands,mono(),arg);
    }

    private boolean live(Object connection, Batch batch) {
        if (stopped || !current() || parked() || batch.connection != connection || mono() >= batch.deadline
                || batch.ticket != DanpungClimate.healthyTicket || !DanpungClimate.controlsOn()) return false;
        synchronized (state) { return state[0] == batch.session; }
    }

    private void execute(int fd, Object connection, Batch batch) throws IOException {
        commands[6] = -1;
        int index = 0;
        while (index < batch.goals.size() && live(connection,batch)) {
            DCoreCpMap.Goal g = batch.goals.get(index);
            if (superseded(g)) { index++; continue; }
            Snapshot s = fresh();
            if (s != null) {
                commands[8] = (int)g.zone;
                commands[9] = g.mayStart ? 1 : 0;
                int action = worker(PLAN,g.op,g.value,s.caps,s,index);
                if (action < 0) return;
                if (action == 0) { index++; continue; }
                if (action > 1) { await(fd,connection,action); continue; }
                // A new foreground task, service, phone session or goal can displace this one.
                if (!live(connection,batch)) return;
                if (superseded(g)) { index++; continue; }
                int why = request(fd,connection,g.op,commands[7],Math.min(batch.deadline,mono() + REQUEST_MS));
                if (why != AaClimateMap.WHY_BUSY)
                    DanpungClimate.log("ccbind v=1 role=2 op=" + g.op + " goal=" + g.value + " why=" + why
                            + " wait=" + (mono() - batch.deadline + VehicleState.HOLD_MS));
                s = latest;
                int next = worker(RESULT,why,g.op,g.value,s,s == null ? 0 : 1);
                if (next < 0) return;
                if (next == 0) { index++; continue; }
                if (next > 1 && await(fd,connection,next)) worker(WAKE,0,0,0,null,0);
            }
            if (!live(connection,batch) || request(fd,connection,0,-1,Math.min(batch.deadline,mono()+REQUEST_MS))
                    != AaClimateMap.ANSWERED) return;
        }
    }

    private void serve(int fd, long startupDeadline) throws IOException {
        byte[] hello = new byte[21];
        if (DCarPlayBridge.climateFrame(HELLO,new int[0],hello,BUILD_HASH) != hello.length)
            throw new IOException("DCL1 client build");
        send(fd, hello, startupDeadline);
        int kind = receive(fd, remaining(startupDeadline));
        if (kind != HELLO_OK) throw new IOException("DCL1 handshake");
        Arrays.fill(commands,0);
        Object connection = new Object(); // 같은 epoch/FD 번호를 재사용하는 데몬도 새 연결이다.
        receivedEvent = false;
        send(fd, packet(SUB, -1), startupDeadline);
        withCapabilities(connection);
        // A single bootstrap READ can recover an unready Hello. Subsequent hardware
        // changes arrive via SUB. Periodic READ is reserved for a live VS session.
        Snapshot first = latest;
        boolean bootstrap = first == null || first.caps < 0;
        long pollAt = mono() + SNAPSHOT_TTL_MS - REQUEST_MS;
        long authCheckAt = mono() + 1000L;
        boolean sleeping = false, active = false;
        while (!stopped && current()) {
            long now = mono();
            if (now >= authCheckAt) {
                if (closed()) return;
                authCheckAt = now + 1000L;
            }
            if (parked()) {
                if (!sleeping) {
                    sleeping = true;
                    latest = null;
                    previousCaps = -1;
                    writes.clear();
                    DanpungClimate.capabilitiesLost(this);
                }
                // The broker also withdraws its Binder. Keep draining immutable
                // capability notifications; a new handshake is forced on wake.
                kind = receive(fd, 500);
                if (kind > 0 && !unsolicited(fd, connection, kind, mono() + REQUEST_MS))
                    throw new IOException("DCL1 parked event");
                continue;
            }
            if (sleeping) return;
            Batch batch = take(fd);
            if (batch != null) {
                if (closed()) return;
                execute(fd, connection, batch);
                continue;
            }
            boolean live = needsState();
            if (live && !active) pollAt = now;
            active = live;
            if (now >= pollAt && (live || bootstrap) && DanpungClimate.controlsOn()) {
                bootstrap = false;
                request(fd, connection, 0, -1, now + REQUEST_MS);
                pollAt = mono() + SNAPSHOT_TTL_MS - REQUEST_MS;
                continue;
            }
            followVolume();
            kind = receive(fd, 100);
            if (kind > 0 && !unsolicited(fd, connection, kind, mono() + REQUEST_MS))
                throw new IOException("DCL1 event");
        }
    }

    @Override public void run() {
        int retry = 100;
        while (awaitService()) {
            if (closed()) return;
            long deadline = mono() + INITIAL_MS;
            int fd = -1;
            try {
                fd = wire.open();
                if (fd >= 0) serve(fd, deadline);
            } catch (IOException unavailable) {
                // 전송 도중 끊긴 쓰기는 재시도하지 않는다.
            } finally {
                boolean wasConnected = latest != null;
                if (wasConnected) retry = 100;
                latest = null;
                previousCaps = -1;
                synchronized (writes) {
                    idleFd = -1;
                    working = false;
                    writes.clear();
                }
                if (fd >= 0) wire.close(fd);
                if (wasConnected) {
                    DanpungClimate.capabilitiesLost(this);
                    deliver();
                }
                resetTelemetryState();
            }
            if (stopped || closed()) return;
            if (!current()) continue;
            // 데몬 재기동·라이브 업데이트 중에는 준비 표식 없이 기다린다. 강등할 다른 경로는 없다.
            try { Thread.sleep(retry); } catch (InterruptedException wake) { if (stopped) return; }
            retry = Math.min(2000, retry * 2);
        }
    }
}
