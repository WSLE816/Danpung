// SPDX-License-Identifier: GPL-3.0-or-later
// Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI).
package kr.danpung.cpc;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.Arrays;
import java.util.Collections;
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
    private static final int SNAPSHOT_TTL_MS = 1000;
    private static final long TELEMETRY_REFRESH_MS = 2000L;
    private static final int WORD_BYTES = 4 * AaClimateMap.REPLY_WORDS;
    // SHA-256(ASCII 버전 || danpung_contract.toml 원문)의 상위 64비트를 HELLO에 LE로 전송한다.
    private static final long BUILD_HASH = 0xaedb5d02056b525cL;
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

        Snapshot(Object connection, int caps, byte[] frame, int start) {
            this.connection = connection;
            this.received = mono();
            words = new int[AaClimateMap.REPLY_WORDS];
            for (int i = 0; i < words.length; i++) words[i] = get32(frame, start + 4 * i);
            this.caps = AaClimateMap.step(words) == AaClimateMap.ANSWERED && caps >= 0
                    ? (caps & ~CpClimateCatalog.TEMPERATURE_MASK)
                      | (CpClimateCatalog.range(CpClimateCatalog.profile(words)) << 29) : -1;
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
    private final ArrayBlockingQueue<Batch> writes = new ArrayBlockingQueue<Batch>(8);
    private final byte[] incoming = new byte[8 + 2048];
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
        if (age < 0 || age > CpVehicleTelemetry.DCORE_MAX_AGE_MS) return AaClimateMap.AMBIENT_UNKNOWN;
        int value = s.words[AaClimateMap.AMBIENT_HALF_C];
        return value >= -100 && value <= 140 ? value : AaClimateMap.AMBIENT_UNKNOWN;
    }

    boolean stateFresh() {
        Snapshot s = fresh();
        return s != null && AaClimateMap.step(s.words) == AaClimateMap.ANSWERED;
    }
    int capabilities() {
        Snapshot s = fresh();
        return s != null && AaClimateMap.step(s.words) == AaClimateMap.ANSWERED ? s.caps : -1;
    }
    // A live subscription tracks hardware capability independently of the 1 s state TTL.
    // This mask is for session admission only. Never infer write permission from it.
    int connectedCaps() {
        Snapshot s = latest;
        return s != null && current() && !parked() ? s.caps : -1;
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
        return s != null && AaClimateMap.step(s.words) == AaClimateMap.ANSWERED
                && DCoreCpMap.canWrite(s.words, s.caps, iid, value);
    }

    void seed(VehicleState session) {
        Snapshot s = fresh();
        session.fromDcore(s == null ? Collections.<Long,Object>emptyMap() : s.readings());
    }

    @Override public void phoneWrote(VehicleState session, Map<Long,Object> written, Map<Long,Object> now) {
        Snapshot s = fresh();
        if (session == null || s == null || stopped || AaClimateMap.step(s.words) != AaClimateMap.ANSWERED) return;
        List<DCoreCpMap.Goal> goals = DCoreCpMap.goals(written, now, session.climateSteps, s.words);
        if (!goals.isEmpty()) writes.offer(new Batch(session, s.connection, goals));
    }

    void shutdown() { stopped = true; interrupt(); }
    private static long mono() { return System.nanoTime() / 1000000L; }
    private static int remaining(long deadline) throws IOException {
        long left = deadline - mono();
        if (left <= 0) throw new IOException("DCL1 deadline");
        return (int)Math.min(REQUEST_MS, left);
    }

    private static byte[] frame(int op, int length) {
        byte[] f = new byte[8 + length];
        f[0] = 'D'; f[1] = 'C'; f[2] = 'L'; f[3] = '1';
        f[4] = 2; f[5] = (byte)op;
        f[6] = (byte)length; f[7] = (byte)(length >>> 8);
        return f;
    }
    private static int get32(byte[] f, int p) {
        return (f[p] & 255) | ((f[p + 1] & 255) << 8) | ((f[p + 2] & 255) << 16) | (f[p + 3] << 24);
    }
    private static void put32(byte[] f, int p, int n) {
        for (int i = 0; i < 4; i++) f[p + i] = (byte)(n >>> (8 * i));
    }
    private static byte[] wordFrame(int op, int value) {
        byte[] f = frame(op, 4);
        put32(f, 8, value);
        return f;
    }
    private void send(int fd, byte[] f, long deadline) throws IOException {
        if (stopped || !current() || wire.send(fd, f, remaining(deadline)) != f.length)
            throw new IOException("DCL1 send");
    }
    private int receive(int fd, int timeout) throws IOException {
        int n = wire.recv(fd, incoming, timeout);
        if (n == 0) return 0;
        if (n < 8 || n > incoming.length || incoming[0] != 'D' || incoming[1] != 'C'
                || incoming[2] != 'L' || incoming[3] != '1' || incoming[4] != 2
                || n != 8 + (incoming[6] & 255) + ((incoming[7] & 255) << 8))
            throw new IOException("DCL1 frame");
        return n;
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
        channels[1].deliver(session, session.fromDcore(read));
        if (shouldRefreshTelemetry(session)) {
            List<VehicleState.Out> telemOut = CpVehicleTelemetry.refresh(session);
            if (!telemOut.isEmpty()) {
                channels[1].deliver(session, telemOut);
            }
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

    private void resetTelemetryState() {
        synchronized (writes) { lastTelemetrySession = null; }
    }

    private void withCapabilities(Object connection) {
        // S0의 u64 중 hooks.c가 소비하는 22비트 장비 마스크와 7비트 단계만 게시한다.
        int caps = get32(incoming, 12) & (CpClimateCatalog.ALL | (CpClimateCatalog.STEPS_MASK << 22));
        announce(new Snapshot(connection, caps, incoming, 20));
    }
    private boolean unsolicited(int fd, Object connection, int n, long deadline) throws IOException {
        if (n == 8 + 12 + WORD_BYTES && incoming[5] == EVT) {
            int seq = get32(incoming, 8);
            if (!receivedEvent || seq - lastSequence > 0) {
                receivedEvent = true;
                lastSequence = seq;
                withCapabilities(connection);
            }
            return true;
        }
        if (n == 12 && incoming[5] == PING) {
            send(fd, wordFrame(PONG, get32(incoming, 8)), deadline);
            return true;
        }
        return false;
    }
    private int request(int fd, Object connection, int op, int expected, long deadline) throws IOException {
        int id = ++nextId;
        byte[] f = frame(REQ, 11);
        put32(f, 8, id);
        f[12] = (byte)op;
        put32(f, 13, expected);
        int budget = remaining(deadline);
        f[17] = (byte)budget;
        f[18] = (byte)(budget >>> 8);
        send(fd, f, deadline);
        while (!stopped) {
            int n = receive(fd, remaining(deadline));
            if (n == 0) throw new IOException("DCL1 reply timeout");
            if (unsolicited(fd, connection, n, deadline)) continue;
            if (n != 8 + 8 + WORD_BYTES || incoming[5] != REP || get32(incoming, 8) != id)
                throw new IOException("DCL1 reply");
            int why = get32(incoming, 12);
            Snapshot prev = latest;
            // REP에는 caps_mask가 없다. 미준비 HelloOk 뒤라면 첫 유효 Evt가 장비를 알려 줄 때까지 기다린다.
            Snapshot s = new Snapshot(connection, prev == null ? -1 : prev.caps, incoming, 16);
            if (op == 0 || (why == AaClimateMap.ANSWERED && AaClimateMap.step(s.words) == AaClimateMap.ANSWERED))
                announce(s);
            if (why != AaClimateMap.ANSWERED) return why;
            return op == 0 || s.words[0] == 1 ? AaClimateMap.ANSWERED : AaClimateMap.WHY_REQUEST;
        }
        return AaClimateMap.WHY_EXPIRED;
    }

    private void execute(int fd, Object connection, Batch batch) throws IOException {
        int index = 0;
        while (index < batch.goals.size()) {
            if (stopped || !current() || parked() || batch.connection != connection || mono() >= batch.deadline
                    || batch.ticket != DanpungClimate.healthyTicket || !DanpungClimate.controlsOn()) return;
            synchronized (state) { if (state[0] != batch.session) return; }
            DCoreCpMap.Goal g = batch.goals.get(index);
            Snapshot s = fresh();
            if (s == null) {
                if (request(fd, connection, 0, -1, Math.min(batch.deadline, mono() + REQUEST_MS))
                        != AaClimateMap.ANSWERED) return;
                continue;
            }
            if (AaClimateMap.step(s.words) != AaClimateMap.ANSWERED) return;
            if (!g.allowed(s.words, s.caps)) {
                index++;
                continue;
            }
            int current = s.words[AaClimateMap.FIELD[g.op]];
            if (current == g.value) {
                index++;
                continue;
            }
            int expected = g.expected(current);
            if (expected < 0) return;
            int why = request(fd, connection, g.op, expected, Math.min(batch.deadline, mono() + REQUEST_MS));
            if (why == AaClimateMap.ANSWERED) {
                index++;
            } else if (why == AaClimateMap.WHY_BUSY) {
                // 앞선 요청의 확인 창. BUSY는 OEM 호출 전의 명시적 거부다. 다음 시도는 새 관측값을 쓴다.
                try { Thread.sleep(80); } catch (InterruptedException stop) { return; }
                if (stopped || mono() >= batch.deadline || request(fd, connection, 0, -1,
                        Math.min(batch.deadline, mono() + REQUEST_MS)) != AaClimateMap.ANSWERED) return;
            } else {
                return;
            }
        }
    }

    private void serve(int fd, long startupDeadline) throws IOException {
        byte[] hello = frame(HELLO, 13);
        hello[8] = 2; // CallerRole::Cp
        put32(hello, 9, 2);
        // Keep BUILD_HASH as a 64-bit const-wide so javac never emits a 32-bit 0x7fXXXXXX Android resource literal.
        long buildHash = hello[8] != 0 ? BUILD_HASH : 0L;
        put32(hello, 13, (int)buildHash);
        put32(hello, 17, (int)(buildHash >>> 32));
        send(fd, hello, startupDeadline);
        int n = receive(fd, remaining(startupDeadline));
        if (n != 8 + 12 + WORD_BYTES || incoming[5] != HELLO_OK) throw new IOException("DCL1 handshake");
        Object connection = new Object(); // 같은 epoch/FD 번호를 재사용하는 데몬도 새 연결이다.
        receivedEvent = false;
        send(fd, wordFrame(SUB, -1), startupDeadline);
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
                n = receive(fd, 500);
                if (n > 0 && !unsolicited(fd, connection, n, mono() + REQUEST_MS))
                    throw new IOException("DCL1 parked event");
                continue;
            }
            if (sleeping) return;
            Batch batch = writes.poll();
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
            n = receive(fd, 100);
            if (n > 0 && !unsolicited(fd, connection, n, mono() + REQUEST_MS))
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
                writes.clear();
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
