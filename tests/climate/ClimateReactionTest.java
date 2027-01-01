// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.cpc;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

/**
 * TD-070. 제품의 DCL1 작업자, 차량 상태와 채널을 가상 시각으로 돌린다. 소켓을 기다릴 때만 시간이 흐르므로 결과가
 * 호스트 속도에 좌우되지 않는다. DCore와 차량은 server.rs의 규칙을 줄여 옮긴 모형이며 시간은 실차 값이 아니다.
 * 인자 before는 고치기 전 코드와 DCore를 같은 상황에서 재기 위한 것이다. 판정하지 않고 표만 낸다.
 */
public final class ClimateReactionTest {
    private static final long AC = 515L, TEMP = 520L, FAN = 525L, HEAT = 1026L, VOLUME = 2317L;
    private static final int W_TEMP = 1, W_FAN = 2, W_AC = 9;
    private static final int[] LAGS = {40, 95, 140, 260}, SLOW_LAGS = {40, 95, 140, 200, 260, 400};
    private static boolean before;
    private static int checks;

    private static void check(boolean ok, String what) {
        if (!ok && !before) throw new AssertionError(what);
        checks++;
    }

    private static final class Clear extends VsChannel.Writer {
        Clear(Socket sock, OutputStream os, VehicleState session) { super(sock, os, 0, session); }
        @Override synchronized void send(byte[] p) throws java.io.IOException {
            os.write(p);
            session.noteTx();
        }
    }

    private static final class Told {
        final long at, iid;
        final Object value;
        Told(long at, long iid, Object value) {
            this.at = at;
            this.iid = iid;
            this.value = value;
        }
        @Override public String toString() { return "+" + at + "=" + value; }
    }

    /** 한 대의 차량, 그 DCore와 휴대폰 한 대. */
    private static final class Car extends DCoreClimateClient.Wire {
        static final int CHECK_MS = 5, HOLD_MS = 80, EVT_MS = 100, CONFIRM_MS = 2500;
        static final int[] GAPS = {60, 60, 80, 120, 200};
        final VehicleState[] state = new VehicleState[1];
        final VsChannel[] lanes = new VsChannel[2];
        final DCoreClimateClient client = new DCoreClimateClient(state, this);
        final List<Told> told = new ArrayList<Told>();
        final List<String> log = new ArrayList<String>();
        final TreeMap<Long, List<Runnable>> script = new TreeMap<Long, List<Runnable>>();
        /** 차량이 가진 값과 DCore가 마지막으로 읽은 값. */
        final int[] car = {0, 45, 3, 0, 0, 0, 0, 1, 47, 0, 0, 0, 0, 1, 0, 0, 0, 0xfe000 | (3 << 28), 0, 0, -1, -1,
                AaClimateMap.AMBIENT_UNKNOWN, 0x3f19, 0, 2}, core = car.clone();
        final List<long[]> writes = new ArrayList<long[]>();
        final List<Long> asked = new ArrayList<Long>();
        private final LinkedList<byte[]> out = new LinkedList<byte[]>();
        final int lag;
        boolean obeys = true, closed = true;
        int pings, refused;
        /** EVT를 받은 자리에서 휴대폰에 보낸 풍량. 같은 변화를 정기 조회가 먼저 알릴 때도 있다. */
        int byEvent;
        private byte from;
        private int[] pending, last;
        private int field = -1, goal, round, sequence;
        private long now = 1000000L, end, writeAt, readAt, startAt, stateAt = now + 1000, eventAt;
        /** 소켓을 기다리지 않고 다른 조회에 쓴 시간. */
        long spent;
        final long begun = now + 1000;

        Car(int lag) throws Exception {
            this.lag = lag;
            VehicleState.clock = new VehicleState.Clock() {
                public long nowMs() { return now + spent; }
            };
            DanpungClimate.testLog = new DanpungClimate.LogSink() {
                public void log(String line) { log.add(line); }
            };
            VehicleState session = new VehicleState(new VsChannel.Log() {
                public void log(String line) { }
            }, true, false, CpClimateCatalog.ALL, 127);
            session.car = client;
            session.sessionGen = VsChannel.sessionGen;
            session.followed.addAll(Arrays.asList(AC, TEMP, FAN, HEAT));
            Field writer = VsChannel.class.getDeclaredField("writer");
            writer.setAccessible(true);
            for (int i = 0; i < 2; i++) {
                lanes[i] = new VsChannel(i, null, session.out, state, lanes);
                lanes[i].current = new Socket();
                writer.set(lanes[i], new Clear(lanes[i].current, new OutputStream() {
                    public void write(int b) { throw new AssertionError(); }
                    public void write(byte[] frame) { shown(frame); }
                }, session));
            }
            state[0] = session;
            client.lanes = lanes;
        }

        private void shown(byte[] frame) {
            Object outer = OpackCodec.decode(Arrays.copyOfRange(frame, VsChannel.HEADER, frame.length));
            Object inner = OpackCodec.decode((byte[]) VehicleState.get(outer, "pluginData"));
            if (!"updateNotify".equals(VehicleState.get(inner, "command"))) return;
            for (Map.Entry<Object, Object> e : VehicleState.map(VehicleState.get(inner, "values")).entrySet()) {
                told.add(new Told(now - begun, OpackCodec.asLong(e.getKey()), e.getValue()));
                if (from == 0x21 && Long.valueOf(FAN).equals(OpackCodec.asLong(e.getKey()))) byEvent++;
            }
        }

        Car at(long ms, Runnable event) {
            List<Runnable> same = script.get(begun + ms);
            if (same == null) script.put(begun + ms, same = new ArrayList<Runnable>());
            same.add(event);
            return this;
        }

        /** 휴대폰에서 누른다. 같은 요청에 여러 항목을 담을 수 있다. */
        Car tap(long ms, final Object... values) {
            return at(ms, new Runnable() {
                public void run() {
                    lanes[1].deliver(state[0], state[0].handle(1, VehicleState.wrap(VehicleState.dict("command",
                            "writeRequest", "transactionID", 7L, "values", VehicleState.dict(values)))));
                }
            });
        }

        /** 차량 버튼. 알림은 바로 오고 DCore의 값도 그때 바뀐다. */
        Car press(long ms, final int word, final int value, final boolean callback) {
            return at(ms, new Runnable() {
                public void run() {
                    car[word] = value;
                    if (callback) core[word] = value;
                }
            });
        }

        Car run(long ms) {
            end = begun + ms;
            client.run();
            check(closed, "the connection was closed");
            return this;
        }

        @Override int open() {
            closed = false;
            return 3;
        }

        @Override void close(int fd) { closed = true; }

        @Override int send(int fd, byte[] f, int timeoutMs) {
            check(!closed, "nothing is written to a closed connection");
            ByteBuffer b = ByteBuffer.wrap(f).order(ByteOrder.LITTLE_ENDIAN);
            if (f[5] == 0x01) {
                last = reading();
                message(0x02, last, 1, caps(), 0);
            } else if (f[5] == 0x30) {
                check(pending == null, "only a waiting worker is woken");
                pings++;
                message(0x31, new int[0], b.getInt(8));
            } else if (f[5] == 0x10) {
                int id = b.getInt(8), op = f[12] & 255;
                if (op == 0) {
                    reply(id, 0, 0);
                    return f.length;
                }
                asked.add(now - begun);
                if (field >= 0) reply(id, 4, 3);
                else {
                    pending = new int[] {id, op, b.getInt(13)};
                    startAt = now + CHECK_MS;
                }
            }
            return f.length;
        }

        private static int caps() { return CpClimateCatalog.ALL | (127 << 22); }

        private int[] reading() {
            int[] words = core.clone();
            if (before && field >= 0 && now < writeAt + HOLD_MS) words[field] = goal;
            return words;
        }

        private void reply(int id, int why, int status) {
            int[] words = reading();
            words[0] = status;
            if (status == 3) words[1] = why;
            message(0x11, words, id, why);
        }

        private void message(int op, int[] words, int... head) {
            int length = 4 * (head.length + words.length);
            ByteBuffer b = ByteBuffer.allocate(8 + length).order(ByteOrder.LITTLE_ENDIAN);
            b.put(new byte[] {'D', 'C', 'L', '1', 2, (byte) op}).putShort((short) length);
            for (int v : head) b.putInt(v);
            for (int v : words) b.putInt(v);
            out.add(b.array());
        }

        @Override int recv(int fd, byte[] into, int timeoutMs) {
            long until = now + timeoutMs;
            while (out.isEmpty() && now < until) {
                now++;
                dcore();
                if (script.containsKey(now)) for (Runnable event : script.remove(now)) event.run();
                if (now >= end) {
                    lanes[0] = lanes[1] = null;
                    client.shutdown();
                    return 0;
                }
            }
            if (out.isEmpty()) return 0;
            byte[] f = out.removeFirst();
            from = f[5];
            System.arraycopy(f, 0, into, 0, f.length);
            return f.length;
        }

        private void dcore() {
            if (pending != null && now >= startAt) {
                int id = pending[0], op = pending[1], expected = pending[2], word = AaClimateMap.field(op);
                pending = null;
                core[word] = car[word];
                boolean direct = op >= AaClimateMap.SET_DRIVER_TEMP;
                final int want = direct ? expected & 255 : 1 - expected, to = word;
                if (core[word] != (direct ? expected >> 8 : expected)) {
                    refused++;
                    reply(id, 0, 2);
                } else {
                    writes.add(new long[] {now - begun, word, want});
                    if (obeys) at(now - begun + lag, new Runnable() {
                        public void run() { car[to] = want; }
                    });
                    field = word;
                    goal = want;
                    round = 0;
                    writeAt = now;
                    readAt = now + GAPS[0];
                    reply(id, 0, 1);
                }
            }
            if (field >= 0) {
                if (round < GAPS.length && now >= readAt) {
                    core[field] = car[field];
                    if (++round < GAPS.length) readAt = now + GAPS[round];
                }
                if (core[field] == goal && now >= writeAt + HOLD_MS || now >= writeAt + CONFIRM_MS) field = -1;
            }
            if (field < 0 && now >= stateAt) {
                System.arraycopy(car, 0, core, 0, car.length);
                stateAt = now + 1000;
            }
            if (last != null && now >= eventAt && !Arrays.equals(reading(), last)) {
                last = reading();
                eventAt = now + EVT_MS;
                message(0x21, last, ++sequence, caps(), 0);
            }
        }

        List<Told> shown(long iid) {
            List<Told> only = new ArrayList<Told>();
            for (Told t : told) if (t.iid == iid && t.at >= 0) only.add(t);
            return only;
        }

        /** 손을 뗀 뒤 휴대폰에 잠깐이라도 다른 값이 보였는가. */
        boolean wrongAfter(long ms, long iid, Object value) {
            for (Told t : shown(iid)) if (t.at > ms && !value.equals(t.value)) return true;
            return false;
        }
    }

    private static String row(String name, List<Long> ms) {
        Collections.sort(ms);
        return name + " median " + ms.get(ms.size() / 2) + " ms, worst " + ms.get(ms.size() - 1) + " ms";
    }

    static void aTapLeavesAtOnce() throws Exception {
        List<Long> request = new ArrayList<Long>(), written = new ArrayList<Long>();
        for (int phase = 0; phase < 500; phase += 7) {
            Car car = new Car(95).tap(phase, AC, true).run(3200);
            check(car.writes.size() == 1 && car.car[W_AC] == 1, "one tap, one car write");
            check(!car.wrongAfter(phase, AC, true), "no other value after the tap: " + car.shown(AC));
            request.add(car.asked.get(0) - phase);
            written.add(car.writes.get(0)[0] - phase);
        }
        System.out.println("SIM " + row("tap to request", request) + "; " + row("tap to car write", written));
        check(request.get(request.size() - 1) <= 2, "a tap does not wait for the poll");
    }

    static void theLastOfTwoQuickTapsWins() throws Exception {
        int runs = 0, lost = 0, flashes = 0;
        for (int lag : LAGS) for (int gap = 20; gap <= 400; gap += 15, runs++) {
            Car car = new Car(lag).tap(0, AC, true).tap(gap, AC, false).run(3600);
            boolean kept = car.car[W_AC] == 0, wrong = car.wrongAfter(gap, AC, false);
            if (!kept) lost++;
            if (wrong) flashes++;
            check(kept, "off after on, lag " + lag + " gap " + gap);
            check(!wrong, "on never comes back, lag " + lag + " gap " + gap + ": " + car.shown(AC));
            check(car.writes.size() <= 2, "never more writes than taps");
        }
        System.out.println("SIM A/C on, off: " + runs + " runs, last tap lost " + lost + ", old value shown " + flashes);
    }

    static void fourFanTaps() throws Exception {
        int runs = 0, wrongEnd = 0, flashes = 0;
        List<Long> done = new ArrayList<Long>();
        for (int lag : LAGS) for (int gap = 60; gap <= 240; gap += 15, runs++) {
            Car car = new Car(lag);
            for (int i = 0; i < 4; i++) car.tap(gap * i, FAN, 4L + i);
            car.run(5000);
            boolean wrong = car.wrongAfter(gap * 3, FAN, 7L);
            if (car.car[W_FAN] != 7) wrongEnd++;
            else done.add(car.writes.get(car.writes.size() - 1)[0] - gap * 3);
            if (wrong) flashes++;
            check(car.car[W_FAN] == 7, "fan end value, lag " + lag + " gap " + gap);
            check(!wrong, "fan never jumps back, lag " + lag + " gap " + gap + ": " + car.shown(FAN));
        }
        System.out.println("SIM fan 3 to 7: " + runs + " runs, wrong end " + wrongEnd + ", old value shown " + flashes
                + "; " + row("last tap to last car write", done));
    }

    /** 앞 명령이 아직 보이지 않는 동안 다른 항목이나 같은 버튼이 BUSY로 밀려도 마지막으로 누른 값이 남는다. */
    static void theLastTapWinsWhileAnEarlierCommandIsUnseen() throws Exception {
        for (int lag : SLOW_LAGS) {
            Car mixed = new Car(lag).tap(0, AC, true).tap(60, FAN, 5L).tap(120, AC, false).tap(180, FAN, 6L).run(4000);
            endsAs("A/C on, fan 5, A/C off, fan 6, lag " + lag, mixed, 120, AC, false);
            endsAs("A/C on, fan 5, A/C off, fan 6, lag " + lag, mixed, 180, FAN, 6L);
            Car one = new Car(lag).tap(0, AC, true).tap(128, AC, false).tap(165, AC, true).tap(266, AC, false).run(4000);
            endsAs("A/C on, off, on, off, lag " + lag, one, 266, AC, false);
        }
        // 씨앗을 고정한 여섯 번 이내의 누르기. 실패하면 이름의 번호로 같은 경우를 다시 만든다.
        int runs = 0, wrongEnd = 0;
        for (int lag : SLOW_LAGS) for (int seed = 0; seed < 150; seed++, runs++) {
            Random random = new Random(1000L * lag + seed);
            Car car = new Car(lag);
            boolean on = false;
            long at = 0, acAt = -1, fanAt = -1, tempAt = -1, fan = 3;
            double temp = 22.5;
            for (int left = 2 + random.nextInt(5); left > 0; left--, at += 20 + random.nextInt(280)) {
                int item = random.nextInt(4);
                if (item < 2) car.tap(acAt = at, AC, on = !on);
                else if (item == 2) car.tap(fanAt = at, FAN, fan = 1 + (fan + random.nextInt(7)) % 8);
                else car.tap(tempAt = at, TEMP, temp = 18.0 + random.nextInt(16) / 2.0);
            }
            car.run(at + 5000);
            String name = "random taps, lag " + lag + " seed " + seed;
            boolean kept = (car.car[W_AC] == 1) == on && car.car[W_FAN] == fan && car.car[W_TEMP] == (int)(temp * 2);
            if (!kept) wrongEnd++;
            if (acAt >= 0) endsAs(name, car, acAt, AC, on);
            if (fanAt >= 0) endsAs(name, car, fanAt, FAN, fan);
            if (tempAt >= 0) endsAs(name, car, tempAt, TEMP, temp);
            check(kept, name + ": untouched items stay");
        }
        System.out.println("SIM random taps on three items: " + runs + " runs, wrong end " + wrongEnd);
    }

    private static void endsAs(String name, Car car, long from, long iid, Object value) {
        int word = iid == AC ? W_AC : iid == FAN ? W_FAN : W_TEMP, now = car.car[word];
        Object end = iid == AC ? (Object)(now == 1) : iid == FAN ? (Object)Long.valueOf(now) : (Object)(now / 2.0);
        if (!end.equals(value) && before) System.out.println("SIM " + name + ": item " + iid + " ends as " + end);
        check(end.equals(value), name + ": item " + iid + " ends as " + end + ", tapped " + value);
        check(!car.wrongAfter(from, iid, value), name + ": item " + iid + " shows " + car.shown(iid));
    }

    static void aTemperatureSlide() throws Exception {
        for (int gap : new int[] {30, 100}) for (int lag : LAGS) {
            Car car = new Car(lag);
            for (int i = 0; i < 19; i++) car.tap(gap * i, TEMP, 17.0 + i / 2.0);
            car.run(9000);
            long[] end = car.writes.get(car.writes.size() - 1);
            boolean wrong = car.wrongAfter(gap * 18, TEMP, 26.0);
            System.out.println("SIM 19 temperature steps, " + gap + " ms apart, car lag " + lag + " ms: "
                    + car.writes.size() + " writes, end " + car.car[W_TEMP] / 2.0
                    + ", last write " + (end[0] - gap * 18) + " ms after the last step, old value shown " + wrong);
            check(car.car[W_TEMP] == 52, "temperature ends where the finger stopped");
            check(!wrong, "temperature never jumps back: " + car.shown(TEMP));
            for (int i = 1; i < car.writes.size(); i++)
                check(car.writes.get(i)[0] - car.writes.get(i - 1)[0] >= Car.HOLD_MS, "the write gap stays");
        }
    }

    static void aSeatIsShownWhenTheCarReportsIt() throws Exception {
        for (int lag : LAGS) {
            Car car = new Car(lag).tap(0, HEAT, 3L).run(3200);
            List<Told> seen = car.shown(HEAT);
            System.out.println("SIM seat heat 0 to 3, car lag " + lag + " ms: car write +" + car.writes.get(0)[0]
                    + ", phone " + seen);
            check(seen.size() == 1 && seen.get(0).value.equals(3L), "seat level once, from the car: " + seen);
            check(seen.get(0).at >= car.writes.get(0)[0] + lag, "not before the car reports it: " + seen);
        }
    }

    static void aCarButton() throws Exception {
        List<Long> ms = new ArrayList<Long>();
        for (int phase = 0; phase < 500; phase += 7) {
            Car car = new Car(95).press(phase, W_FAN, 5, true).run(1500);
            check(car.shown(FAN).size() == 1 && car.pings == 0, "one message for one change");
            ms.add(car.shown(FAN).get(0).at - phase);
        }
        System.out.println("SIM " + row("callback at DCore to phone", ms));
        Car car = new Car(95).tap(0, FAN, 4L).press(700, W_FAN, 6, true).run(1500);
        check(car.shown(FAN).size() == 2 && car.shown(FAN).get(1).value.equals(6L),
                "a knob after a finished command is shown at once: " + car.shown(FAN));
    }

    /** 차량 버튼으로 바뀐 값을 DCore가 아직 모를 때 누르면 기대값이 달라 쓰기 전에 거절된다. */
    static void anOldExpectedValueIsAskedOnceMore() throws Exception {
        Car car = new Car(40).press(300, W_FAN, 5, false).tap(310, FAN, 7L).run(2500);
        System.out.println("SIM tap with an outdated value: refused " + car.refused + ", car writes "
                + car.writes.size() + ", fan " + car.car[W_FAN]);
        check(car.refused == 1 && car.writes.size() == 1 && car.car[W_FAN] == 7, "one retry, one write");
    }

    static void aCarThatDoesNotObey() throws Exception {
        Car car = new Car(40);
        car.obeys = false;
        car.tap(0, AC, true).run(6000);
        List<Told> seen = car.shown(AC);
        System.out.println("SIM car ignores A/C: car writes " + car.writes.size() + ", phone " + seen);
        check(car.writes.size() == 1, "an ignored command is never repeated");
        check(seen.size() == 2 && seen.get(1).value.equals(false) && seen.get(1).at >= VehicleState.HOLD_MS,
                "the phone gets the car's value after the hold: " + seen);
    }

    static void separateItemsKeepTheirOrder() throws Exception {
        Car car = new Car(95).tap(0, TEMP, 20.0).tap(3, FAN, 5L).tap(6, TEMP, 24.0).tap(9, AC, true).run(3000);
        String order = "";
        for (long[] w : car.writes) order += w[1] + ":" + w[2] + " ";
        System.out.println("SIM four taps on three items: " + order + "last write +"
                + car.writes.get(car.writes.size() - 1)[0]);
        check(order.equals("1:40 2:5 1:48 9:1 "), "items in order, a sent command stays: " + order);
    }

    static void theRecordNamesEveryCommand() throws Exception {
        Car car = new Car(95).tap(0, AC, true).tap(2, FAN, 6L).tap(900, HEAT, 2L)
                .press(1600, W_TEMP, 50, true).run(2200);
        List<String> rows = new ArrayList<String>();
        for (String line : car.log) if (line.startsWith("ccbind v=1 ")) rows.add(line);
        String all = rows.toString();
        for (String start : new String[] {"op=11 goal=1 why=0 wait=", "op=22 goal=6 why=0 wait=", "op=23 goal=2 why=0 "})
            check(all.contains("ccbind v=1 role=2 " + start), "every kind of command: " + start + " in " + all);
        check(all.contains("role=2 evt=" + car.sequence + " tx="), "the car change that reached the phone: " + all);
        for (String line : rows) System.out.println("ROW " + line);
    }

    /** 2초 조회의 음량은 EVT와 같은 자리에서 나가도 공조 변화로 적지 않는다. 그 조회 시간도 tx에 넣지 않는다. */
    static void theRecordLeavesOutOtherNotices() throws Exception {
        for (int phase = 0; phase < 400; phase += 25) for (boolean climate : new boolean[] {false, true}) {
            final Car car = new Car(95);
            car.state[0].followed.add(VOLUME);
            CpVehicleTelemetry.testSource = new CpVehicleTelemetry.Source() {
                int level = 10;
                public CpVehicleTelemetry.Readings read() {
                    car.spent += 30;
                    return new CpVehicleTelemetry.Readings(AaClimateMap.AMBIENT_UNKNOWN, -1, -1, -1, level++, null);
                }
            };
            for (int i = 0; i < 40; i++)
                car.press(phase + 110 * i, climate ? W_FAN : AaClimateMap.AMBIENT_HALF_C, 4 + i % 2, true);
            car.run(5000);
            CpVehicleTelemetry.testSource = null;
            check(car.sequence >= 30 && car.shown(VOLUME).size() >= 2, "notices and volumes at the same time");
            int rows = 0;
            for (String line : car.log) if (line.startsWith("ccbind v=1 role=2 evt=")) {
                check(climate, "a volume notice is not a climate change: " + line);
                check(line.endsWith(" tx=0"), "only the climate notice is timed: " + line);
                rows++;
            }
            check(rows == (climate ? car.byEvent : 0) && (!climate || rows >= 35), "one line per climate notice: " + rows
                    + " of " + car.byEvent);
        }
    }

    public static void main(String[] args) throws Exception {
        System.load(System.getProperty("test.dcarplay"));
        before = args.length > 0 && "before".equals(args[0]);
        File flag = File.createTempFile("danpung-reaction-", ".on");
        FileOutputStream boot = new FileOutputStream(flag);
        boot.write("0".getBytes("US-ASCII"));
        boot.close();
        try {
            DanpungClimate.climateOverride = DanpungClimate.carplayOverride = 1;
            DanpungClimate.activeBootId = DanpungClimate.activeClimateFlag = flag;
            DanpungClimate.activeControl = new File(flag.getPath() + ".absent");
            DanpungClimate.rail = ClimateAuthority.DCORE;
            DanpungClimate.projectionWidthPx = 1920;
            android.os.SystemProperties.set(DanpungClimate.PROP_ON, "1");
            aTapLeavesAtOnce();
            theLastOfTwoQuickTapsWins();
            fourFanTaps();
            theLastTapWinsWhileAnEarlierCommandIsUnseen();
            aTemperatureSlide();
            aSeatIsShownWhenTheCarReportsIt();
            aCarButton();
            anOldExpectedValueIsAskedOnceMore();
            aCarThatDoesNotObey();
            separateItemsKeepTheirOrder();
            theRecordNamesEveryCommand();
            theRecordLeavesOutOtherNotices();
        } finally {
            CpVehicleTelemetry.testSource = null;
            flag.delete();
        }
        System.out.println("ClimateReactionTest " + checks + " checks");
    }
}
