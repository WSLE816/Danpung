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
    private static final int OPEN=256, ISSUE=257, POLL=258, RESUME=259;
    private static final int TX=256, RX=257, EVENT=258, REPLY=259;
    private static final int INITIAL=0, REQUEST=1, PING_WAIT=2, IDLE_WAIT=3, PARK_WAIT=4, HOLD=5;
    private final int[] budget = new int[6];
    private static final int OBSERVE = 54, PLAN = 55, RESULT = 56, WAKE = 57;
    // 공조 서버 쪽 소스 지문의 상위 64비트. tools/d_native/contract.py가 다시 쓴다. HELLO에 LE로 전송한다.
    private static final long BUILD_HASH = 0x4d2bb3b452011e03L;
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
            if (prior!=null && prior.decoded!=null && DCarPlayBridge.vehicle(96,
                    (connection==prior.connection?1:0)|(Arrays.equals(words,prior.words)?2:0),
                    caps,prior.caps,null,0,0)==1) decoded=prior.decoded;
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
        final int[] goals;
        Batch(VehicleState session, Object connection, int[] goals,int ticket,long deadline) {
            this.session = session;
            this.connection = connection;
            this.goals = goals;
            this.ticket=ticket;
            this.deadline=deadline;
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
    private volatile Snapshot latest;
    private volatile boolean stopped;
    // The DiPO service can be destroyed and created again in the same process.
    // Keep one worker, but never keep the previous service's UDS or pending writes.
    private final Object lifecycle = new Object();
    private volatile Object attached = new Object();
    private volatile Object serving = attached;
    volatile VsChannel[] lanes;
    // One private record per worker, including its retry delay and request sequence.
    private static final int REOPEN=0, AUTH=1, POWER=2, IDLE=4, ACK=7, REARM=8;
    private static final int FIRST_DRAIN=2, READY=4, READ_STATE=5;
    private final int[] pump = new int[24 + AaClimateMap.REPLY_WORDS];
    private int advance(int step, int a, int b) {
        return DCarPlayBridge.vehicle(130,step,a,b,pump,mono(),0);
    }
    private int previousCaps = -1;
    private WeakReference<VehicleState> lastTelemetrySession;
    private final int[] sampling = new int[10];

    DCoreClimateClient(VehicleState[] state) { this(state, new Wire()); }
    DCoreClimateClient(VehicleState[] state, Wire wire) {
        super("DCpUds");
        this.state = state;
        this.wire = wire;
        if (DCarPlayBridge.vehicle(144,0,0,0,budget,0,0)!=1)
            throw new IllegalStateException("DCL1 client policy");
        setDaemon(true);
    }

    private int snapshotStatus(Snapshot s,int layout) {
        boolean asleep=parked();
        int flags=(s!=null && s==latest?1:0)|(current()?2:0)|(asleep?4:0);
        int status=DCarPlayBridge.vehicle(86,flags,s==null?-1:s.caps,layout,null,mono(),s==null?0:s.received);
        return status<0?0:status;
    }
    private Snapshot fresh() {
        Snapshot s=latest;
        return (snapshotStatus(s,-1)&8)!=0?s:null;
    }
    // Ambient telemetry has its own age window and cannot authorize a write.
    int ambientHalfC() {
        Snapshot s=latest;
        if ((snapshotStatus(s,-1)&4)==0) return AaClimateMap.AMBIENT_UNKNOWN;
        int value=s.words[AaClimateMap.AMBIENT_HALF_C];
        return DCarPlayBridge.vehicle(41,1,value,0,null,mono()-s.received,0)==1?value:AaClimateMap.AMBIENT_UNKNOWN;
    }
    boolean stateFresh() { return fresh()!=null; }
    int capabilities() {
        Snapshot s=fresh();
        return s==null?-1:s.caps;
    }
    int connectedCaps() {
        Snapshot s=latest;
        return (snapshotStatus(s,-1)&4)!=0?s.caps:-1;
    }
    int linkState() { return snapshotStatus(latest,-1)&3; }
    int presentationFlags(int caps) {
        Snapshot s=latest;
        return (snapshotStatus(s,caps)&16)!=0?s.words[AaClimateMap.OPERABLE]:0;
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
        int mode=DCarPlayBridge.vehicle(87,0,0,0,null,iid,0);
        if (mode!=2) return mode>=0;
        Snapshot s=fresh();
        return s!=null && DCoreCpMap.canWrite(s.words,s.caps,iid,value);
    }

    void seed(VehicleState session) {
        Snapshot s = fresh();
        session.fromDcore(s == null ? Collections.<Long,Object>emptyMap() : s.readings());
    }

    @Override public void phoneWrote(VehicleState session, Map<Long,Object> written, Map<Long,Object> now) {
        int ticket=DanpungClimate.healthyTicket;
        long deadline=mono()+budget[HOLD];
        Snapshot s = fresh();
        if (session == null || s == null || stopped) return;
        int[] goals = DCoreCpMap.goals(written, now, session.climateSteps, s.words);
        if (goals == null) return;
        Batch batch=new Batch(session,s.connection,goals,ticket,deadline);
        int controls=controlFacts();
        synchronized (writes) {
            // A VS session, service or epoch may have changed during map conversion.
            // Never let a retired tap prune live commands or wake a different socket.
            Snapshot active=latest;
            if (active==null || !bound(active.connection,batch,controls)) return;
            // 아직 보내지 않은 같은 항목은 마지막 값만 남긴다. 보낸 명령은 건드리지 않는다.
            for (Iterator<Batch> waiting = writes.iterator(); waiting.hasNext();) {
                Batch older = waiting.next();
                if (!sameQueue(batch,older) ||
                        DCarPlayBridge.vehicle(133,goals[1],0,0,older.goals,0,0) <= 0) waiting.remove();
            }
            if (!writes.offer(batch)) return;
            if (idleFd >= 0) {
                byte[] ping=new byte[12];
                if (DCarPlayBridge.climateFrame(0x30,new int[]{0},ping,0)==ping.length)
                    wire.send(idleFd,ping,budget[PING_WAIT]);
            }
            idleFd = -1;
        }
    }
    /** 구역 전원은 앞선 값에 따라 뜻이 달라지므로 합치지 않는다. */
    private static boolean sameQueue(Batch a,Batch b) {
        return a.session==b.session && a.ticket==b.ticket && a.connection==b.connection;
    }
    private boolean superseded(Batch batch,int at) {
        synchronized (writes) {
            for (Batch newer : writes)
                if (sameQueue(newer,batch) && DCarPlayBridge.vehicle(134,batch.goals[at],
                        batch.goals[at+2],newer.goals[1],null,0,0) != 0) return true;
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

    private boolean closed() {
        if (DanpungClimate.dcoreStillAuthorized()) return false;
        stopped = true;
        DanpungClimate.revoke();
        return true;
    }

    private void discardSnapshot() {
        latest = null;
        previousCaps = -1;
        writes.clear();
        DanpungClimate.capabilitiesLost(this);
    }

    private void announce(Snapshot s) {
        if (!current()) return;
        if (parked()) { discardSnapshot(); return; }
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
        synchronized (writes) {
            boolean same = lastTelemetrySession != null && lastTelemetrySession.get() == session;
            int flags = (same ? 1 : 0) | (session.themeOnly ? 2 : 0);
            if (DCarPlayBridge.vehicle(148,1,flags,session.sessionGen,sampling,mono(),0) != 1) return false;
            if (!same) lastTelemetrySession = new WeakReference<VehicleState>(session);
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
        boolean shown = channels != null && channels.length > 1 && channels[1] != null && gaugeShown(session);
        int generation = session == null ? -1 : session.sessionGen;
        if (DCarPlayBridge.vehicle(148,2,shown ? 1 : 0,generation,sampling,mono(),0) != 1 || !shown) return;
        int turn = session.volumeTurn, percent = CpVehicleTelemetry.musicPercent();
        long read = mono();
        if (!current() || !gaugeShown(session)) return;
        List<VehicleState.Out> news = session.musicLevel(percent, turn);
        if (news.isEmpty()) return;
        channels[1].deliver(session, news);
        if (DCarPlayBridge.vehicle(148,3,session.mediaLane,generation,sampling,read,mono()) == 1)
            DanpungClimate.log(DCarPlayBridge.vehicleReport(11, sampling));
    }

    boolean serves(VehicleState session) {
        synchronized (state) { if (state[0] != session) return false; }
        return audioActive(session);
    }

    // VehicleState already holds its own monitor. Do not acquire the state
    // array there. The local PCM control checks its native generation as well.
    boolean audioActive(VehicleState session) {
        return session.car == this && current() && !parked() && DanpungClimate.controlsOn();
    }

    void tell(VehicleState session, List<VehicleState.Out> news) {
        VsChannel[] channels = lanes;
        if (channels != null && channels.length > 1 && channels[1] != null) channels[1].deliver(session, news);
    }

    private void resetTelemetryState() {
        synchronized (writes) {
            lastTelemetrySession = null;
            DCarPlayBridge.vehicle(148,0,0,0,sampling,0,0);
        }
    }

    // Rust owns DCL1 sequencing, deadlines and which snapshots can be published.
    // Only this thread can use the two reusable buffers. Never alias a snapshot.
    private int transfer(int fd,Object connection,int mode,long args,long deadline) throws IOException {
        pump[14]=(int)args; pump[15]=(int)(args>>>32);
        pump[16]=(int)deadline; pump[17]=(int)(deadline>>>32);
        int step=mode;
        while (!stopped && current()) {
            int action=DCarPlayBridge.climateFrame(step,pump,incoming,mono());
            if (action<0) break;
            if (action<256) return action;
            step=RESUME;
            if (action==TX) {
                synchronized (writes) { idleFd=-1; }
                byte[] frame=Arrays.copyOf(incoming,pump[14]);
                long until=(pump[16]&0xffffffffL)|((long)pump[17]<<32);
                int wait=DCarPlayBridge.vehicle(90,0,0,0,null,until,mono());
                if (wait<=0 || stopped || !current() || wire.send(fd,frame,wait)!=frame.length) break;
            } else if (action==RX) {
                pump[14]=wire.recv(fd,incoming,pump[15]);
                if (pump[14]<0) break;
            } else if (action==EVENT || action==REPLY) {
                Snapshot prior=latest;
                int caps=action==EVENT?pump[23]:prior==null?-1:prior.caps;
                long at=mono();
                climateToldAt=-1;
                announce(new Snapshot(connection,caps,Arrays.copyOfRange(pump,24,pump.length)));
                if (action==EVENT && mode!=OPEN && climateToldAt>=0)
                    DanpungClimate.log("ccbind v=1 role=2 evt="+pump[22]+" tx="+(climateToldAt-at));
            } else break;
        }
        throw new IOException("DCL1 exchange");
    }

    private boolean await(int fd,Object connection,int timeout) throws IOException {
        return transfer(fd,connection,POLL,timeout,0)>0;
    }

    private int request(int fd,Object connection,int op,int expected,long deadline) throws IOException {
        return transfer(fd,connection,ISSUE,(op&0xffffffffL)|((long)expected<<32),deadline);
    }

    private int worker(int op, int a, int b, int c, Snapshot s, long arg) {
        if (s != null) System.arraycopy(s.words,0,commands,10,s.words.length);
        return DCarPlayBridge.vehicle(op,a,b,c,commands,mono(),arg);
    }

    private static int controlFacts() {
        return (DanpungClimate.controlsOn()?16:0)|(parked()?0:32);
    }
    private boolean live(Object connection,Batch batch) {
        return bound(connection,batch,controlFacts());
    }
    // Only compare in-process identities under the queue monitor. No property
    // lookup, file access, Binder or socket I/O inside the state monitor.
    private boolean bound(Object connection,Batch batch,int controls) {
        boolean owner;
        synchronized (state) { owner=state[0]==batch.session; }
        int flags=(owner?1:0)|(current()?2:0)|(batch.connection==connection?4:0)|(stopped?0:8)|controls;
        return DCarPlayBridge.vehicle(89,flags,batch.ticket,DanpungClimate.healthyTicket,null,mono(),batch.deadline)==1;
    }

    private void execute(int fd, Object connection, Batch batch) throws IOException {
        commands[6] = -1;
        int index = 0;
        int[] goals = batch.goals;
        while (index < goals[0] && live(connection,batch)) {
            int at = 2 + 4 * index, op = goals[at], value = goals[at+1];
            if (superseded(batch,at)) { index++; continue; }
            Snapshot s = fresh();
            if (s != null) {
                System.arraycopy(goals,at+2,commands,8,2);
                int action = worker(PLAN,op,value,s.caps,s,index);
                if (action < 0) return;
                if (action == 0) { index++; continue; }
                if (action > 1) { await(fd,connection,action); continue; }
                // A new foreground task, service, phone session or goal can displace this one.
                if (!live(connection,batch)) return;
                if (superseded(batch,at)) { index++; continue; }
                int why = request(fd,connection,op,commands[7],Math.min(batch.deadline,mono() + budget[REQUEST]));
                if (why != AaClimateMap.WHY_BUSY)
                    DanpungClimate.log("ccbind v=1 role=2 op=" + op + " goal=" + value + " why=" + why
                            + " wait=" + (mono() - batch.deadline + budget[HOLD]));
                s = latest;
                int next = worker(RESULT,why,op,value,s,s == null ? 0 : 1);
                if (next < 0) return;
                if (next == 0) { index++; continue; }
                if (next > 1 && await(fd,connection,next)) worker(WAKE,0,0,0,null,0);
            }
            if (!live(connection,batch) || request(fd,connection,0,-1,Math.min(batch.deadline,mono()+budget[REQUEST]))
                    != AaClimateMap.ANSWERED) return;
        }
    }

    private void serve(int fd, long startupDeadline) throws IOException {
        Arrays.fill(commands,0);
        Object connection = new Object(); // the same fd can belong to another server after reconnect
        transfer(fd,connection,OPEN,BUILD_HASH,startupDeadline);
        Snapshot first = latest;
        if (advance(REOPEN, first == null ? -1 : first.caps, 0) != 1) return;
        while (!stopped && current()) {
            int auth = advance(AUTH,0,0);
            if (auth < 0 || (auth == 1 && closed())) return;
            int service = advance(POWER,parked() ? 1 : 0,0);
            if (service <= 0) return;
            if (service != READY) {
                if (service == FIRST_DRAIN) discardSnapshot();
                await(fd, connection, budget[PARK_WAIT]);
                continue;
            }
            Batch batch = take(fd);
            if (batch != null) {
                if (closed()) return;
                execute(fd, connection, batch);
                continue;
            }
            int idle = advance(IDLE,needsState() ? 1 : 0,0);
            if (idle < 0) return;
            if (idle == READ_STATE && DanpungClimate.controlsOn()) {
                request(fd, connection, 0, -1, mono() + budget[REQUEST]);
                if (advance(ACK,0,0) != 1) return;
                continue;
            }
            followVolume();
            await(fd, connection, budget[IDLE_WAIT]);
        }
    }

    @Override public void run() {
        while (awaitService()) {
            boolean wasConnected;
            if (closed()) return;
            long deadline = mono() + budget[INITIAL];
            int fd = -1;
            try {
                fd = wire.open();
                if (fd >= 0) serve(fd, deadline);
            } catch (IOException unavailable) {
                // 전송 도중 끊긴 쓰기는 재시도하지 않는다.
            } finally {
                wasConnected = latest != null;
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
            boolean reconnect = current();
            int retry = advance(REARM,wasConnected ? 1 : 0,reconnect ? 1 : 0);
            if (retry <= 0) return;
            if (!reconnect) continue;
            try { Thread.sleep(retry); } catch (InterruptedException wake) { if (stopped) return; }
        }
    }
}
