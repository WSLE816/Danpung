// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import android.app.Activity;
import android.os.SystemClock;
import android.view.View;
import android.os.SystemProperties;
import com.google.android.projection.protocol.GalReceiver;
import com.google.android.projection.protocol.VendorExtensionBase;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import kr.danpung.dnative.AaClimateBridgeFixture;

/** Drive the production channel worker synchronously with the host monotonic clock. */
public final class AaListenRefreshTest {
    private static final String SPEC = "v2:compact:HEAT_DRV,HEAT_PASS,STEER_HEAT,HEAT_RL,HEAT_RR:FAN_DIR,AC,DUAL";
    private static final int[] CONTROLS = {10, 11, 17, 12, 13, 3, 4, 7};
    private static final int[] ORDER = {4, 7, 17, 12, 13, 3, 10, 11};
    private static final long HOUR = 3600000L;
    private static final long[] BURST = {0, 1183, 2116, 4731, 6064};
    private static final Class<DanpungCarControl> CC = DanpungCarControl.class;
    private static final class Car implements AaClimateBridgeFixture.Daemon {
        final int[] state = {0,45,3,1,0,0,0,1,47,0,0,0,0,1,1,0,0,0xfe000,0,-1,-1,0,12,0x3f19,0,1};
        boolean down, smart;
        int reads, writes;
        public int[] reply(int op, int expected) {
            if (op != 0) {
                writes++;
                if (down) return null;
                if (op == 27 && (expected >>> 8) == state[13]) state[13] = expected & 255;
                else if (smart && op == 11 && expected == state[9]) state[9] ^= 1;
                else if (smart && op == 14 && expected == state[12]) state[12] ^= 1;
                else if (smart && op == 22 && (expected >>> 8) == state[2]) state[2] = expected & 255;
                else return null;
                int[] reply = state.clone();
                reply[0] = 1;
                return reply;
            }
            reads++;
            return down ? null : state.clone();
        }
    }

    private static void check(boolean yes, String reason) {
        if (!yes) throw new AssertionError(reason);
    }

    private static Field field(String name) throws Exception {
        Field f = CC.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    private static void invoke(DanpungCarControl c, String name, byte[] packet) throws Exception {
        Method m = packet == null ? CC.getDeclaredMethod(name) : CC.getDeclaredMethod(name, byte[].class);
        m.setAccessible(true);
        if (packet == null) m.invoke(c);
        else m.invoke(c, packet);
    }

    private static DanpungCarControl session(Car car, Activity activity) throws Exception {
        int[] spec = DanpungCcProto.parseLayout(car.smart ? SPEC.replace("STEER_HEAT", "SMART_WHEEL") : SPEC);
        int[] seed = car.state.clone();
        if (car.smart) seed[17] |= (1 << 25) | (1 << 26);
        check(DanpungCcProto.selectSmartWheel(spec, seed) == car.smart, "initial preference");
        int[] session = kr.danpung.dnative.DAaBridge.controlSession(spec, seed, 18);
        check(session != null && session.length == 4, "discovery session");
        String name = DanpungCcProto.name(spec, session[DanpungCarControl.SESSION_VENT],
                session[DanpungCarControl.SESSION_STEPS], session[DanpungCarControl.SESSION_ENABLED]);
        Constructor<?> make = CC.getDeclaredConstructors()[0];
        make.setAccessible(true);
        Constructor<GalReceiver> owner = GalReceiver.class.getDeclaredConstructor();
        owner.setAccessible(true);
        DanpungCarControl c = (DanpungCarControl) make.newInstance(owner.newInstance(), name, spec,
                kr.danpung.dnative.DAaBridge.controlInfo(spec), session, 18, seed, DanpungCcGuard.open(activity.getFilesDir()), activity);
        field("current").set(null, c);
        c.onChannelOpened();
        invoke(c, "car", null);
        c.sent.clear();
        return c;
    }

    static byte[] request(int... pairs) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write(128);
        b.write(3);
        for (int pair : pairs) {
            byte[] property = DanpungCcProto.property(pair, 0);
            b.write(10);
            b.write(property.length);
            b.write(property, 0, property.length);
        }
        return b.toByteArray();
    }

    private static void listen(DanpungCarControl c, int... pairs) throws Exception {
        int before = c.sent.size();
        byte[] message = request(pairs);
        invoke(c, "message", message);
        int[] offsets = new int[pairs.length * 2];
        check(DanpungCcProto.listeners(message, offsets, pairs.length) == pairs.length, "valid subscription");
        byte[] expected = DanpungCcProto.listenersResponse(message, offsets, pairs.length, new int[pairs.length]);
        check(c.sent.size() > before && Arrays.equals(c.sent.get(before), expected), "one immediate ACK in request order");
    }

    private static int count(DanpungCarControl c, int id) {
        int n = 0;
        for (byte[] msg : c.sent) if ((msg[0] & 255) == 128 && (msg[1] & 255) == id) n++;
        return n;
    }

    private static void tick(DanpungCarControl c, long elapsed) throws Exception {
        SystemClock.testElapsed = HOUR + elapsed;
        if (field("carWake").getLong(c) <= SystemClock.testElapsed) invoke(c, "car", null);
    }

    private static void replay(Car car, Activity activity) throws Exception {
        SystemClock.testElapsed = 100L;
        DanpungCarControl c = session(car, activity);
        listen(c, CONTROLS);
        check(count(c, 5) == 8 && car.reads > 0, "first batch with live hardware");
        tick(c, -200);
        c.sent.clear();
        car.reads = 0;
        for (int i = 0; i < BURST.length; i++) {
            SystemClock.testElapsed = HOUR + BURST[i];
            listen(c, i % 2 == 0 ? CONTROLS : ORDER);
            tick(c, BURST[i]);
            check(!SystemProperties.get(DanpungAaSide.PROP_PAUSE).isEmpty() == (i >= 3), "full request threshold");
        }
        System.out.println("five batches ack=" + count(c, 4) + " data=" + count(c, 5)
                + " groups=" + count(c, 7) + " reads=" + car.reads);
        {
            check(count(c, 4) == 5 && count(c, 5) <= 16 && count(c, 7) == 0, "bounded duplicate snapshots");
            c.sent.clear();
            car.state[DanpungAaClimateClient.AC] = 1;
            tick(c, 7100);
            check(count(c, 5) == 1, "a real change is delivered on the next poll");
            tick(c, 8200);
            tick(c, 9300);
            check(count(c, 5) == 9, "one complete snapshot after quiet");
            tick(c, 10400);
            check(count(c, 5) == 9, "no repeating timer");
        }
        check(DanpungAaSide.takePause(SystemClock.testElapsed), "pause armed once");
        check(!DanpungAaSide.takePause(SystemClock.testElapsed), "no permanent block");
        car.down = false;
        SystemClock.testElapsed = HOUR + 30000;
        listen(c, CONTROLS);
        c.sent.clear();
        car.down = true;
        SystemClock.testElapsed += 10L;
        listen(c, DanpungCcProto.PAIR_UNITS);
        System.out.println("one missed read on incremental listen data=" + count(c, 5));
        check(count(c, 5) == 1, "units reply without withdrawing unrelated live values");
        c.sent.clear();
        tick(c, 32600);
        check(count(c, 5) == 8, "stale deadline withdraws every dynamic item exactly once");
        tick(c, 34000);
        check(count(c, 5) == 8, "no repeated withdrawals");
        car.down = false;
        tick(c, 35500);
        check(count(c, 5) == 16, "availability restored");
        check(car.writes == 0, "LISTEN never actuates the car");
    }

    private static void safety(Car car, Activity activity) throws Exception {
        SystemClock.testElapsed = HOUR + 40000;
        DanpungCarControl c = session(car, activity);
        listen(c, CONTROLS);
        c.sent.clear();
        for (int n = 0; n < 6; n++) {
            SystemClock.testElapsed += 150;
            listen(c, DanpungCcProto.PAIR_UNITS);
            listen(c, 3, 4, 7);
        }
        check(count(c, 4) == 12 && SystemProperties.get(DanpungAaSide.PROP_PAUSE).isEmpty(),
                "no pause from singleton and partial subscriptions");
        SystemClock.testElapsed += 20000;
        for (int i = 0; i < 4; i++) {
            c.sent.clear();
            invoke(c, "closed", null);
            c.onChannelOpened();
            SystemClock.testElapsed += 3500;
            listen(c, CONTROLS);
            check(count(c, 5) == 8, "full refresh after every reopen");
        }
        check(SystemProperties.get(DanpungAaSide.PROP_PAUSE).isEmpty(), "four requests spanning over 10 s");
        SystemClock.testElapsed += 200;
        listen(c, ORDER);
        check(DanpungAaSide.takePause(SystemClock.testElapsed), "rolling 10 s crosses channel reopen");
        check(!DanpungAaSide.takePause(SystemClock.testElapsed), "already consumed");
        car.state[DanpungAaClimateClient.CAN_WRITE] = 0;
        c.sent.clear();
        listen(c, 7);
        listen(c, 4);
        check(count(c, 7) == 0, "two requests do not prove two independent disabled samples");
        SystemClock.testElapsed += 1000;
        invoke(c, "car", null);
        check(count(c, 7) == 1, "confirmed disabled group");
        car.state[DanpungAaClimateClient.CAN_WRITE] = 1;
        car.down = true;
        listen(c, 4);
        int reads = car.reads;
        invoke(c, "message", SmartSeatSessionTest.hex("80010a0c08858a80a90112041202010412021800"));
        invoke(c, "car", null);
        check(car.reads > reads && count(c, 2) == 1 && car.writes == 0, "failed read cannot authorize a SET");
        car.down = false;
        field("current").set(null, null);
    }

    private static void directions(Car car, Activity activity) throws Exception {
        SystemClock.testElapsed += 20000;
        car.state[10] = 1;
        car.state[13] = 3;
        car.state[17] = 1 << 27;
        DanpungCarControl c = session(car, activity);
        String live = "0a0c08818a80aa01120412020104";
        String choices = "0a0c08918a84aa01120412020104";
        String array = "120732050a030102031801";
        car.down = true;
        invoke(c, "message", SmartSeatSessionTest.hex("8003" + choices));
        check(c.sent.size() == 2 && Arrays.equals(c.sent.get(0), SmartSeatSessionTest.hex("80040a10" + choices + "1000"))
                && Arrays.equals(c.sent.get(1), SmartSeatSessionTest.hex("8005" + choices + array)),
                "read-only available directions 1/2/3 are returned as a nested int32 array even during a missed read");
        c.sent.clear();
        byte[] writeList = SmartSeatSessionTest.hex("8001" + choices + "12020801");
        int[] parsed = new int[DanpungCcProto.S_WORDS];
        invoke(c, "message", writeList);
        check(car.writes == 0 && count(c, 2) == 1 && DanpungCcProto.setRequest(writeList, parsed)
                && Arrays.equals(c.sent.get(0), DanpungCcProto.setResponse(writeList, parsed, -26)),
                "cannot write to the direction list");
        c.sent.clear();
        car.down = false;
        listen(c, 3);
        check(count(c, 5) == 1 && Arrays.equals(c.sent.get(1), SmartSeatSessionTest.hex("8005" + live + "120208021801")),
                "AUTO with physical floor mode, initial state");
        c.sent.clear();
        for (int mode : new int[]{1, 2, 3, 4, 10, 0, 3}) {
            car.state[13] = mode;
            SystemClock.testElapsed += 1100;
            invoke(c, "car", null);
            int aa = mode == 1 ? 1 : mode == 2 ? 3 : mode == 3 ? 2 : mode == 4 ? 6 : 4;
            String event = mode == 0 ? "1802" : "1202080" + aa + "1801";
            check(count(c, 5) == 1 && Arrays.equals(c.sent.get(0), SmartSeatSessionTest.hex("8005" + live + event))
                    && car.writes == 0, "panel mode " + mode + " reports its own value, no echo write");
            c.sent.clear();
        }
        invoke(c, "message", SmartSeatSessionTest.hex("80030a0608918a84aa01"));
        check(count(c, 5) == 1 && Arrays.equals(c.sent.get(1), SmartSeatSessionTest.hex("8005" + choices + array)),
                "property-wide subscription sends the same seat-scoped list");
        c.sent.clear();
        invoke(c, "message", SmartSeatSessionTest.hex("8001" + live + "12020803"));
        invoke(c, "car", null);
        SystemClock.testElapsed += 100;
        invoke(c, "car", null);
        check(car.writes == 1 && car.state[13] == 2 && count(c, 5) == 1 && count(c, 2) == 1
                && Arrays.equals(c.sent.get(0), SmartSeatSessionTest.hex("8005" + live + "120208031801"))
                && Arrays.equals(c.sent.get(1), SmartSeatSessionTest.hex("8002" + live + "1000")),
                "AA face+floor SET uses a single direct operation under AUTO and confirms the new state");
        field("current").set(null, null);
    }

    private static byte[] maxAc(int value) {
        byte[] data = request(DanpungCcProto.PAIR_MAX_AC);
        byte[] message = Arrays.copyOf(data,data.length + 4);
        message[1] = 1;
        message[data.length] = 18;
        message[data.length + 1] = 2;
        message[data.length + 2] = 24;
        message[data.length + 3] = (byte)value;
        return message;
    }

    private static void pump(DanpungCarControl c,int n) throws Exception {
        for (int i=0;i<n;i++) {
            SystemClock.testElapsed += 150;
            invoke(c,"car",null);
        }
    }

    private static void smart(Car car, Activity activity) throws Exception {
        car.smart = true;
        car.state[2] = 3;
        car.state[9] = car.state[12] = 0;
        car.state[17] |= 1 << 14;
        int start = car.writes;
        DanpungCarControl c = session(car,activity);
        listen(c,DanpungCcProto.PAIR_MAX_AC);
        c.sent.clear();
        invoke(c,"message",maxAc(1));
        pump(c,5);
        check(car.writes==start+3 && DanpungCarControl.maxState(car.state)==56 && count(c,2)==1,
                "smart MAX A/C on confirms each of three writes");
        invoke(c,"message",maxAc(0));
        pump(c,5);
        check(car.writes==start+6 && DanpungCarControl.maxState(car.state)==3 && count(c,2)==2,
                "smart MAX A/C off restores prior values");
        invoke(c,"message",maxAc(1));
        pump(c,1);
        car.state[2]=4;
        pump(c,5);
        check(car.writes==start+7 && car.state[2]==4 && car.state[12]==0,
                "a physical fan operation stops the remaining steps");
        car.state[DanpungAaClimateClient.FRONT_DEFROST]=1;
        invoke(c,"message",maxAc(1));
        pump(c,5);
        check(car.writes==start+7,"no smart operations while front defrost active");
        field("current").set(null,null);
    }

    private static void negotiation(Car car, Activity activity) throws Exception {
        SystemClock.testElapsed += 1000;
        SmartSeatSessionTest.installWindowsRename();
        String dpi = "persist.danpung.aa.dpi";
        SystemProperties.set(dpi, "180");
        Constructor<GalReceiver> make = GalReceiver.class.getDeclaredConstructor();
        make.setAccessible(true);
        GalReceiver a = make.newInstance(), b = make.newInstance();
        check(DanpungAaSide.requestPause(SystemClock.testElapsed), "queue pause");
        int reads = car.reads;
        VendorExtensionBase.registered = null;
        DanpungAaSide.begin();
        DanpungCarControl.start(a, 1L, activity);
        check(DanpungAaSide.height(1920, 720, 240, 167, 60, 3) == 720
                && DanpungAaSide.density(1920, 720, 240, 167, 60, 3) == 180, "skip only Hero");
        check(VendorExtensionBase.registered == null && car.reads == reads
                && "paused".equals(SystemProperties.get(DanpungCarControl.PROP_DIAG)), "no stale service or DCL read");
        DanpungCarControl.stop(b);
        check("paused".equals(SystemProperties.get(DanpungCarControl.PROP_DIAG)), "unrelated stop");
        DanpungCarControl.stop(a);
        check(SystemProperties.get(DanpungCarControl.PROP_DIAG).isEmpty(), "end of paused connection");
        DanpungAaSide.begin();
        DanpungCarControl.start(b, 2L, activity);
        try {
            check(VendorExtensionBase.registered != null && DanpungAaSide.height(1920, 720, 240, 167, 60, 3) == 722,
                    "restore service and Hero on following connection");
            check("1".equals(SystemProperties.get(DanpungCarControl.KEY)) && "180".equals(SystemProperties.get(dpi)),
                    "saved settings unchanged");
        } finally {
            DanpungCarControl.stop(b);
            SystemProperties.set(dpi, "");
            VendorExtensionBase.registered = null;
        }
    }

    public static void main(String[] args) throws Exception {
        int[] probe = new Car().state;
        check(DanpungCarControl.temperatureProfile(null) == 5, "unanswered panel");
        for (int tag = 0; tag <= 5; tag++) {
            probe[DanpungAaClimateClient.OPERABLE] = tag << 20;
            check(DanpungCarControl.temperatureProfile(probe) == tag, "range tag");
        }
        check(DanpungCarControl.directionReason(null, 0) == 6, "no sample");
        check(DanpungCarControl.directionReason(probe, 0) == 5, "vent not writable");
        check(DanpungCarControl.directionReason(probe, 1 << DanpungCcProto.PAIR_DIRECTION) == 0, "vent enabled");
        probe[DanpungAaClimateClient.AUTO] = -1;
        check(DanpungCarControl.directionReason(probe, 0) == 4, "AUTO unknown");
        probe[DanpungAaClimateClient.VENT_MODE] = 10;
        check(DanpungCarControl.directionReason(probe, 0) == 2, "defrost");
        probe[DanpungAaClimateClient.VENT_MODE] = -1;
        check(DanpungCarControl.directionReason(probe, 0) == 3, "vent unknown");
        probe[DanpungAaClimateClient.CAN_WRITE] = 0;
        check(DanpungCarControl.directionReason(probe, 0) == 1, "mode denied");
        if (args.length == 1) System.load(args[0]);
        Activity activity = new Activity();
        Car car = new Car();
        String active = SystemProperties.get(DanpungCarControl.KEY);
        // The codec is loaded, but there is no bound projection receiver yet.
        // An earlier process-local native load must not activate another session.
        SystemProperties.set(DanpungCarControl.KEY, "1");
        Constructor<GalReceiver> make = GalReceiver.class.getDeclaredConstructor();
        make.setAccessible(true);
        GalReceiver unbound = make.newInstance();
        VendorExtensionBase.registered = null;
        try {
            DanpungCarControl.start(unbound, 1L, activity);
            check(VendorExtensionBase.registered == null && car.reads == 0 && car.writes == 0,
                    "no endpoint on inactive DAA");
        } finally {
            DanpungCarControl.stop(unbound);
        }
        AaClimateBridgeFixture.install(car);
        try {
            SystemProperties.set(DanpungCarControl.KEY, "1");
            DanpungCarControl.resumed(activity, new SmartSeatSessionTest.Focus(), new View());
            replay(car, activity);
            safety(car, activity);
            negotiation(car, activity);
            directions(car, activity);
            smart(car, activity);
            System.out.println("AA refresh, bounded retries, read failure, one-connection pause and directions passed");
        } finally {
            SystemProperties.set(DanpungCarControl.KEY, active);
            SystemClock.testElapsed = -1L;
            DanpungCarControl.paused(activity);
            AaClimateBridgeFixture.uninstall();
        }
    }
}
