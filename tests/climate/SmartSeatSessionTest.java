package kr.danpung;

import android.app.Activity;
import android.os.SystemProperties;
import android.view.View;
import com.google.android.projection.protocol.GalReceiver;
import com.google.android.projection.protocol.VendorExtensionBase;
import java.io.*;
import java.lang.reflect.Constructor;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import kr.danpung.dnative.AaClimateBridgeFixture;

/** Replays real SDP, LISTEN, SET and DCC4 words over the production DAaBridge (DCL1) rail with a host daemon. */
public final class SmartSeatSessionTest {
    private static final String LAYOUT = "v2:compact:SMART_SEAT_DRV,FAN_SPEED:-";
    private static final String HEAT_ID = "088b8a80aa01", VENT_ID = "08938a80aa01";
    // CarProperty with front-left area 1, and the exact result record returned for each listener.
    private static final String HEAT = HEAT_ID + "1203120101", VENT = VENT_ID + "1203120101";

    public static class Focus {
        public boolean isCalling() { return false; }
        public boolean cy() { return false; }
    }

    private static void require(boolean ok, String why) { if (!ok) throw new AssertionError(why); }

    static byte[] hex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) out[i] = (byte) Integer.parseInt(s.substring(2*i, 2*i+2), 16);
        return out;
    }

    private static boolean contains(byte[] record, String hex) {
        byte[] expected = hex(hex);
        outer: for (int i = 0; i <= record.length - expected.length; i++) {
            for (int j = 0; j < expected.length; j++) if (record[i+j] != expected[j]) continue outer;
            return true;
        }
        return false;
    }

    static void await(DanpungCarControl service, String hex) throws InterruptedException {
        byte[] expected = hex(hex);
        long deadline = System.nanoTime() + 4000000000L;
        do {
            synchronized (service.sent) {
                for (byte[] sent : service.sent) if (Arrays.equals(sent, expected)) return;
            }
            Thread.sleep(10);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("missing channel packet " + hex);
    }

    private static String integer(int value) {
        if (value >= 0) return "080" + value;
        String first = Integer.toHexString(256 + value);
        return "08" + first + "ffffffffffffffff01"; // sign-extended int32, 10-byte varint
    }

    private static String range(int area, int min, int max) {
        String lo = integer(min), hi = integer(max);
        return "0a0312010" + area + "12" + (hi.length() == 4 ? "02" : "0b") + hi
                + "1a" + (lo.length() == 4 ? "02" : "0b") + lo;
    }

    private static String config(int min, int max) {
        String range = range(1, min, max);
        return HEAT_ID + "10011803220312010128033a" + String.format("%02x", range.length()/2) + range;
    }

    private static int[] plan(int[] spec, int[] seed) {
        int[] result = AaCodecProbe.session(spec, seed, 18);
        require(result != null && result.length == 17, "valid native session reply");
        return result;
    }

    private static int preference(int[] spec, int caps, int vent) {
        int[] state = new int[DanpungAaClimateClient.REPLY_WORDS];
        state[DanpungAaClimateClient.SEAT_CAPS] = caps;
        state[DanpungAaClimateClient.AMBIENT_HALF_C] = DanpungAaClimateClient.AMBIENT_UNKNOWN;
        for (int i = 0; i < 4; i++) state[DanpungAaClimateClient.DRIVER_VENT + i] = (vent >> i) & 1;
        return plan(spec, state)[DanpungCarControl.SESSION_VENT];
    }

    private static void smartPresentation() {
        for (int choice = 0; choice < 8; choice++) {
            int[] spec = AaCodecProbe.parseLayout("v2:compact:SMART_SEAT_DRV,SMART_WHEEL:SMART_SEAT_PASS");
            int[] seed = new int[DanpungAaClimateClient.REPLY_WORDS];
            seed[DanpungAaClimateClient.SEAT_CAPS] = 0x3333;
            seed[DanpungAaClimateClient.STEER_MAX] = 2;
            seed[DanpungAaClimateClient.OPERABLE] = (1 << 26) | (choice << 23);
            seed[DanpungAaClimateClient.AMBIENT_HALF_C] = (choice & 1) == 0 ? 50 : 4;
            int[] coldSpec = spec.clone();
            boolean max = (choice & 4) != 0;
            int[] session = plan(spec, seed);
            require(((spec[DanpungCcProto.SPEC_FLAGS] & DanpungCcProto.FLAG_USE_MAX_AC) != 0) == max,
                    "DCore chooses wheel");
            if (max) {
                int[] again = plan(spec, null);
                require((spec[DanpungCcProto.SPEC_FLAGS] & DanpungCcProto.FLAG_USE_MAX_AC) == 0
                        && (again[DanpungCarControl.SESSION_SHOWN] & (1 << 21)) == 0
                        && (again[DanpungCarControl.SESSION_SHOWN] & (1 << 17)) != 0,
                        "new session without evidence clears private MAX choice");
                plan(spec, seed);
            }
            require(session[DanpungCarControl.SESSION_VENT] == (choice & 3) * 17, "DCore chooses front seats");
            require(((session[DanpungCarControl.SESSION_SHOWN] & (1 << 21)) != 0) == max
                    && ((session[DanpungCarControl.SESSION_SHOWN] & (1 << 17)) != 0) != max, "exclusive wheel axes");
            require(kr.danpung.dnative.DAaBridge.nativeControlInfo(coldSpec)[0]
                    == kr.danpung.dnative.DAaBridge.nativeControlInfo(spec)[0], "layout fingerprint survives resolution");
        }
    }

    public static void run(final int[] seed) throws Exception {
        smartPresentation();
        require(seed[DanpungAaClimateClient.AMBIENT_HALF_C] == 42 && seed[DanpungAaClimateClient.DRIVER_VENT] == 2,
                "21 C, driver ventilation level 2");
        int[] spec = AaCodecProbe.parseLayout(LAYOUT);
        int caps = seed[DanpungAaClimateClient.SEAT_CAPS];
        int[] configured = plan(spec, seed);
        int mask = configured[DanpungCarControl.SESSION_VENT];
        int steps = configured[DanpungCarControl.SESSION_STEPS];
        byte[] desc = AaCodecProbe.descriptor(spec, DanpungCcProto.ALL, mask, steps);
        require(mask == 17 && contains(desc, config(-2, 0)) && !contains(desc, VENT_ID), "one cooling-only front-left property");
        int[] mixed = seed.clone();
        mixed[DanpungAaClimateClient.SEAT_CAPS] |= 1 << DanpungAaClimateClient.CAPS_HEAT3_SHIFT;
        require(contains(AaCodecProbe.descriptor(spec, DanpungCcProto.ALL, mask, plan(spec, mixed)[DanpungCarControl.SESSION_STEPS]),
                config(-2, 0)), "cooling-only even when heat has three steps");
        int[] expanded = AaCodecProbe.parseLayout("v2:compact:VENT_DRV,HEAT_DRV,FAN_SPEED:-");
        require(preference(expanded, 1, 0) == 17,
                "fixed HEAT+VENT keeps cooling on a ventilation-only option");
        require(preference(expanded, 0x100, 0) == 0,
                "fixed HEAT+VENT does not add cooling on a heat-only option");
        int dual = preference(expanded, caps, 0);
        require(dual == 1 && contains(AaCodecProbe.descriptor(expanded, DanpungCcProto.ALL, dual,
                plan(spec, mixed)[DanpungCarControl.SESSION_STEPS]), config(-2, 3)), "fixed combined uses expanded independent bounds");
        require(contains(AaCodecProbe.group(spec, DanpungCcProto.ALL, mask), "0a0b" + HEAT + "200128013002"),
                "one driver slot, enabled, compact metadata");
        require(contains(DanpungCcProto.groupUpdate(spec, 0, mask), "0a0b" + HEAT + "200028013002"),
                "group update preserves property, compact flag and side when disabled");
        int[] fixed = AaCodecProbe.parseLayout("v2:compact:VENT_DRV,FAN_SPEED:-");
        require(contains(AaCodecProbe.descriptor(fixed, DanpungCcProto.ALL, 0, steps), config(-2, 0))
                && !contains(AaCodecProbe.group(fixed, DanpungCcProto.ALL, 0), VENT_ID), "fixed cooling uses the negative-only property");
        int[] bothSides = AaCodecProbe.parseLayout("v2:compact:SMART_SEAT_PASS:SMART_SEAT_DRV");
        int both = preference(bothSides, 0xffff, 3);
        String passenger = HEAT_ID + "1203120104";
        byte[] combined = AaCodecProbe.descriptor(bothSides, DanpungCcProto.ALL, both, steps);
        require(both == 51 && contains(combined, "0a0b" + passenger + "200128013002") && contains(combined, "0a0b" + HEAT + "200128013003"),
                "both seats retain their actual areas, configured side and compact flag");
        int[] fixedBoth = AaCodecProbe.parseLayout("v2:compact:VENT_PASS:VENT_DRV");
        // The seed only confirms driver ventilation. A missing passenger
        // axis gets the same provisional range as an unanswered probe.
        int[] coldPair = plan(fixedBoth, seed);
        require(contains(AaCodecProbe.descriptor(fixedBoth, DanpungCcProto.ALL, 0,
                coldPair[DanpungCarControl.SESSION_STEPS]), range(4, -2, 0))
                && (coldPair[DanpungCarControl.SESSION_ENABLED] & 1 << 16) == 0, "passenger vent unconfirmed");
        int[] bothSeed = seed.clone();
        bothSeed[DanpungAaClimateClient.SEAT_CAPS] |= 0x22;
        bothSeed[DanpungAaClimateClient.PASSENGER_VENT] = 0;
        int pairedSteps = plan(fixedBoth, bothSeed)[DanpungCarControl.SESSION_STEPS];
        byte[] bothVent = AaCodecProbe.descriptor(fixedBoth, DanpungCcProto.ALL, 0, pairedSteps);
        require(contains(bothVent, range(1, -2, 0)) && contains(bothVent, range(4, -3, 0))
                && contains(bothVent, "0a0b" + passenger + "20013002") && contains(bothVent, "0a0b" + HEAT + "20013003"),
                "fixed ventilation for driver and passenger uses each seat's cooling-only range and side");
        require(AaCodecProbe.target(16, 1, 1, 0, pairedSteps) == DanpungCcProto.T_OUT_OF_RANGE, "cooling-only rejects heating");
        int[] reply = bothSeed.clone(), plan = new int[3];
        for (int side = 0; side < 2; side++) {
            int pair = 15 + side, area = side == 0 ? 1 : 4;
            int[] decoded = {DanpungCcProto.SEAT_HEAT, DanpungCcProto.AREA_SEAT, area, 0};
            require(AaCodecProbe.pair(fixedBoth, decoded, 0) == pair
                    && AaCodecProbe.pairsMask(fixedBoth, decoded, 0) == 1 << pair, "fixed LISTEN/SET routing by seat area");
            reply[DanpungAaClimateClient.DRIVER_VENT + side] = 0;
            int wireGoal = side == 0 ? -2 : -3;
            int target = AaCodecProbe.target(pair, DanpungCcProto.VALUE_INT, wireGoal, 0, pairedSteps);
            require(AaCodecProbe.step(pair, target, reply, plan, 0, pairedSteps) == 0
                    && plan[0] == DanpungAaClimateClient.SET_DRIVER_VENT + side
                    && plan[1] == AaCodecProbe.packDirect(0, -wireGoal), "fixed cooling-only writes use positive OEM level");
        }
        require(preference(spec, 1 << DanpungAaClimateClient.CAPS_HEAT_SHIFT, 1) == 0
                && contains(AaCodecProbe.descriptor(spec, DanpungCcProto.ALL, 0, steps), config(0, 2)), "heat-only seat");
        int[] noWrite = seed.clone();
        noWrite[DanpungAaClimateClient.CAN_WRITE] = 0;
        require(plan(spec, noWrite)[DanpungCarControl.SESSION_ENABLED] == 0 && (configured[DanpungCarControl.SESSION_ENABLED] & 1<<10) != 0,
                "descriptor and first group honor actual DCC4 policy");
        int[] idle = seed.clone();
        idle[DanpungAaClimateClient.DRIVER_VENT] = idle[DanpungAaClimateClient.DRIVER_HEAT] = 0;
        require((plan(spec, idle)[DanpungCarControl.SESSION_VENT] & 1) == 1 && AaCodecProbe.level(10, idle, mask, steps) == 0,
                "warm idle reports its real level zero");
        idle[DanpungAaClimateClient.AMBIENT_HALF_C] = 10;
        idle[DanpungAaClimateClient.DRIVER_VENT] = 2;
        require((plan(spec, idle)[DanpungCarControl.SESSION_VENT] & 1) == 1
                && AaCodecProbe.raw(10, AaCodecProbe.level(10, idle, mask, steps)) == -2, "physical cooling overrides cold ambient");
        int[] full = AaCodecProbe.parseLayout("v2:compact:SMART_SEAT_DRV,STEER_HEAT,FAN_SPEED,RECIRC,FRONT_DEF,REAR_DEF:SMART_SEAT_PASS,FAN_DIR,AC,DUAL,HEAT_RL,HEAT_RR");
        require(AaCodecProbe.controls(full).length == 12 && AaCodecProbe.nameOk(AaCodecProbe.name(full, 3, 0)),
                "12 controls, two signed front seats fit SDP");
    }

    public static void exerciseWorker(final int[] seed, final int[][] physicalVent) throws Exception {
        installWindowsRename();
        final List<Integer> writes = Collections.synchronizedList(new ArrayList<Integer>());
        final int[] state = seed.clone();
        // GPM의 유일한 공조 경로: DanpungAaClimateClient → DAaBridge → libDAA(대역) → DCore(대역).
        AaClimateBridgeFixture.install(new AaClimateBridgeFixture.Daemon() {
            public int[] reply(int op, int expected) {
                synchronized (state) {
                    if (op != 0) {
                        writes.add(op);
                        boolean vent = op == 28 || op == 29;
                        require(vent || op == 23 || op == 24, "front seat actuator");
                        int seat = vent ? op - 28 : op - 23;
                        int field = (vent ? DanpungAaClimateClient.DRIVER_VENT : DanpungAaClimateClient.DRIVER_HEAT) + seat;
                        require((expected >>> 8) == state[field], "compare current mode-specific level");
                        state[field] = expected & 255;
                        state[(vent ? DanpungAaClimateClient.DRIVER_HEAT : DanpungAaClimateClient.DRIVER_VENT) + seat] = 0;
                    }
                    int[] words = state.clone();
                    words[0] = op == 0 ? 0 : 1;
                    return words;
                }
            }
        });
        File oldLayout = DanpungCarControl.layoutFile;
        File layout = File.createTempFile("cc-layout", ".txt");
        Files.write(layout.toPath(), "v2:compact:SMART_SEAT_DRV:SMART_SEAT_PASS".getBytes(StandardCharsets.US_ASCII));
        DanpungCarControl.layoutFile = layout;
        String active = SystemProperties.get(DanpungCarControl.KEY);
        String threshold = SystemProperties.get(DanpungCarControl.KEY_SEAT_C);
        Activity activity = new Activity();
        Constructor<GalReceiver> ctor = GalReceiver.class.getDeclaredConstructor();
        ctor.setAccessible(true);
        GalReceiver receiver = ctor.newInstance();
        try {
            SystemProperties.set(DanpungCarControl.KEY, "1");
            DanpungCarControl.resumed(activity, new Focus(), new View());
            int handle = 0;
            String[] properties = {HEAT, HEAT_ID + "1203120104"};
            for (int thresholdC : new int[]{8, 18}) {
                boolean cool = thresholdC == 8;
                SystemProperties.set(DanpungCarControl.KEY_SEAT_C, Integer.toString(thresholdC));
                synchronized (state) {
                    state[DanpungAaClimateClient.DRIVER_VENT] = cool ? 0 : 3;
                    state[DanpungAaClimateClient.PASSENGER_VENT] = cool ? 3 : 0;
                    state[DanpungAaClimateClient.DRIVER_HEAT] = cool ? 3 : 0;
                    state[DanpungAaClimateClient.PASSENGER_HEAT] = cool ? 0 : 3;
                }
                DanpungCarControl.start(receiver, ++handle, activity);
                DanpungCarControl mixed = (DanpungCarControl)VendorExtensionBase.registered;
                require(mixed.getServiceName().contains(range(1, cool ? 0 : -3, cool ? 3 : 0))
                        && mixed.getServiceName().contains(range(4, cool ? -3 : 0, cool ? 0 : 3)), "mixed active modes override ambient");
                DanpungCarControl.stop(receiver);
                synchronized (state) { System.arraycopy(seed,0,state,0,seed.length); }
                DanpungCarControl.start(receiver, ++handle, activity);
                DanpungCarControl session = (DanpungCarControl)VendorExtensionBase.registered;
                require(session != mixed && session.getServiceName().contains(range(1,cool ? -3 : 0,cool ? 0 : 3))
                        && session.getServiceName().contains(range(4,cool ? -3 : 0,cool ? 0 : 3)), "both idle modes reflect the threshold");
                session.onChannelOpened();
                for (int side = 0; side < 2; side++) {
                    String p = properties[side];
                    session.onMessage(hex("80030a0b" + p));
                    await(session, "80040a0f0a0b" + p + "1000");
                    await(session, event(p,0));
                    for (int n : new int[]{3,2,1,0}) {
                        synchronized (session.sent) { session.sent.clear(); }
                        int goal = cool ? -n : n;
                        int before = writes.size();
                        session.onMessage(hex("80010a0b" + p + value(goal)));
                        await(session,"80020a0b" + p + "1000");
                        await(session,event(p,goal));
                        require(writes.size() == before+1 && writes.get(before) == (cool ? 28 : 23)+side, "independent actuator/step");
                    }
                }
                long receiptDeadline = System.nanoTime() + 2000000000L;
                String row;
                do {
                    row = SystemProperties.get("sys.danpung.aaset", "");
                    if (row.contains(";8;8;0;0;0;0;")) break;
                    Thread.sleep(5);
                } while (System.nanoTime() < receiptDeadline);
                require(row.contains(";8;8;0;0;0;0;"), "eight requests and replies, no seat values in " + row);
                if (cool) {
                    for (int i = 0; i < physicalVent.length; i++) {
                        synchronized (session.sent) { session.sent.clear(); }
                        synchronized (state) { System.arraycopy(physicalVent[i],0,state,0,state.length); }
                        await(session,event(properties[1],-(i+1)));
                    }
                    synchronized (state) {
                        state[DanpungAaClimateClient.PASSENGER_VENT] = 0;
                        state[DanpungAaClimateClient.PASSENGER_HEAT] = 3;
                    }
                    await(session,event(properties[1],0));
                }
                DanpungCarControl.stop(receiver);
            }
            System.out.println("ok   12 C, thresholds 8/18, crossed seats, both 3-2-1-0 cycles and passenger physical ventilation");
        } finally {
            DanpungCarControl.stop(receiver);
            DanpungCarControl.paused(activity);
            SystemProperties.set(DanpungCarControl.KEY, active);
            SystemProperties.set(DanpungCarControl.KEY_SEAT_C, threshold);
            DanpungCarControl.layoutFile = oldLayout;
            Files.deleteIfExists(layout.toPath());
            AaClimateBridgeFixture.uninstall();
            VendorExtensionBase.registered = null;
        }
    }

    private static void awaitHeating(DanpungCarControl svc, byte[] expected) throws InterruptedException {
        long deadline = System.nanoTime() + 4000000000L;
        do {
            synchronized (svc.sent) {
                for (byte[] frame : svc.sent) if (Arrays.equals(frame, expected)) return;
            }
            Thread.sleep(10);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("missing heating update " + Arrays.toString(expected));
    }

    public static void heatingRecovery(int[] seed) throws Exception {
        installWindowsRename();
        int[] seat = seed.clone(), plan = new int[3];
        int[] coldSpec = AaCodecProbe.parseLayout("v2:compact:HEAT_DRV:VENT_PASS");
        int[] unanswered = plan(coldSpec, null);
        int provisional = unanswered[DanpungCarControl.SESSION_STEPS];
        byte[] desc = AaCodecProbe.descriptor(coldSpec, unanswered[DanpungCarControl.SESSION_ENABLED], 0, provisional);
        require(contains(desc, range(1, 0, 2)) && contains(desc, range(4, -2, 0)), "provisional seat bounds");
        require((unanswered[DanpungCarControl.SESSION_ENABLED] & ((1 << 10) | (1 << 16))) == 0,
                "no seat is enabled by a provisional range");
        for (int steps : new int[]{2, 3}) {
            seat[DanpungAaClimateClient.SEAT_CAPS] = steps == 2 ? 0x102 : 0x1122;
            seat[DanpungAaClimateClient.DRIVER_HEAT] = 0;
            seat[DanpungAaClimateClient.PASSENGER_VENT] = steps;
            int resolved = plan(coldSpec, seat)[DanpungCarControl.SESSION_STEPS];
            desc = AaCodecProbe.descriptor(coldSpec, DanpungCcProto.ALL, 0, resolved);
            require(contains(desc, range(1, 0, steps)) && contains(desc, range(4, -steps, 0)),
                    "a known seat retains its advertised steps");
            require(AaCodecProbe.step(10, 2, seat, plan, 0, provisional) == 0 && plan[0] == 23
                    && plan[1] == (steps == 2 ? 3 : 2), "late heat uses the actual step coding");
            require(AaCodecProbe.step(16, 0, seat, plan, 0, provisional) == 0 && plan[0] == 29
                    && plan[1] == (steps << 8), "late ventilation retains the actual off comparison");
        }
        heatingRecovery(seed, false);
        heatingRecovery(seed, true);
    }

    private static void heatingRecovery(int[] seed, boolean late) throws Exception {
        String text = "v2:stepper:STEER_HEAT:REAR_DEF";
        int[] spec = AaCodecProbe.parseLayout(text);
        final int[] cold = seed.clone();
        if (late) cold[DanpungAaClimateClient.STEER_MAX] = 0;
        cold[DanpungAaClimateClient.STEER_HEAT] = cold[DanpungAaClimateClient.REAR_DEFROST] = -1;
        cold[DanpungAaClimateClient.OPERABLE] &= ~(1 << DanpungAaClimateClient.REAR_DEFROST_TOGGLE);
        int both = (1 << 9) | (1 << 17);
        require((plan(spec, cold)[DanpungCarControl.SESSION_ENABLED] & both) == 0
                && (plan(spec, null)[DanpungCarControl.SESSION_ENABLED] & both) == 0, "unknown BCM values disabled at AA startup");
        int[] warm = cold.clone();
        warm[DanpungAaClimateClient.STEER_MAX] = 2;
        warm[DanpungAaClimateClient.STEER_HEAT] = 2;
        require((plan(spec, warm)[DanpungCarControl.SESSION_ENABLED] & both) == (1 << 17), "two-step wheel alone recovered");
        warm[DanpungAaClimateClient.REAR_DEFROST] = 0;
        require((plan(spec, warm)[DanpungCarControl.SESSION_ENABLED] & both) == (1 << 17), "readable rear without toggle permission");
        warm[DanpungAaClimateClient.OPERABLE] |= 1 << DanpungAaClimateClient.REAR_DEFROST_TOGGLE;
        require((plan(spec, warm)[DanpungCarControl.SESSION_ENABLED] & both) == both, "known OFF is available");
        final java.util.concurrent.atomic.AtomicReference<int[]> live =
                new java.util.concurrent.atomic.AtomicReference<int[]>(cold);
        final List<Integer> ops = Collections.synchronizedList(new ArrayList<Integer>());
        File oldLayout = DanpungCarControl.layoutFile;
        File layout = File.createTempFile("aa-heating-", ".txt");
        Files.write(layout.toPath(), text.getBytes(StandardCharsets.US_ASCII));
        String old = SystemProperties.get(DanpungCarControl.KEY);
        Constructor<GalReceiver> ctor = GalReceiver.class.getDeclaredConstructor();
        ctor.setAccessible(true);
        GalReceiver receiver = ctor.newInstance();
        Activity activity = new Activity();
        try {
            DanpungCarControl.layoutFile = layout;
            SystemProperties.set(DanpungCarControl.KEY, "1");
            DanpungCarControl.resumed(activity, new Focus(), new View());
            AaClimateBridgeFixture.install(new AaClimateBridgeFixture.Daemon() {
                public int[] reply(int op, int expected) { ops.add(op); return live.get().clone(); }
            });
            DanpungCarControl.start(receiver, 97, activity);
            DanpungCarControl svc = (DanpungCarControl)VendorExtensionBase.registered;
            require(svc != null, "AA heating endpoint");
            svc.onChannelOpened();
            byte[] wheel = AaCodecProbe.property(17), rear = AaCodecProbe.property(9);
            ByteArrayOutputStream listen = new ByteArrayOutputStream();
            listen.write(0x80); listen.write(0x03);
            for (byte[] p : new byte[][] {wheel, rear}) {
                listen.write(0x0a); listen.write(p.length); listen.write(p);
            }
            svc.onMessage(listen.toByteArray());
            for (byte[] p : new byte[][] {wheel, rear})
                awaitHeating(svc, DanpungCcProto.changeEvent(p, 0, p.length,
                        DanpungCcProto.VALUE_NONE, 0, DanpungCcProto.UNAVAILABLE));
            live.set(warm);
            awaitHeating(svc, DanpungCcProto.changeEvent(wheel, 0, wheel.length,
                    DanpungCcProto.VALUE_INT, late ? 1 : 2, DanpungCcProto.AVAILABLE));
            awaitHeating(svc, DanpungCcProto.changeEvent(rear, 0, rear.length,
                    DanpungCcProto.VALUE_BOOL, 0, DanpungCcProto.AVAILABLE));
            awaitHeating(svc, DanpungCcProto.groupUpdate(spec, both, 0));
            int[] plan = new int[3];
            require(AaCodecProbe.step(17, 0, warm, plan, 0, plan(spec, cold)[DanpungCarControl.SESSION_STEPS]) == 0
                    && plan[0] == 32 && plan[1] == 0x200, "wheel off always compares the real second step");
            int[] off = warm.clone();
            off[DanpungAaClimateClient.STEER_HEAT] = 0;
            live.set(off);
            awaitHeating(svc, DanpungCcProto.changeEvent(wheel, 0, wheel.length,
                    DanpungCcProto.VALUE_INT, 0, DanpungCcProto.AVAILABLE));
            synchronized (ops) {
                require(!ops.isEmpty() && Collections.frequency(ops, 0) == ops.size(), "heating replay is read-only");
            }
            System.out.println("ok   AA heating recovered via 0x8005 and 0x8007 in the same session");
        } finally {
            DanpungCarControl.stop(receiver);
            DanpungCarControl.paused(activity);
            SystemProperties.set(DanpungCarControl.KEY, old);
            DanpungCarControl.layoutFile = oldLayout;
            Files.deleteIfExists(layout.toPath());
            AaClimateBridgeFixture.uninstall();
            VendorExtensionBase.registered = null;
        }
    }

    /**
     * TEMP_PASS·DUAL만 있는 배치: needsSeed가 거짓이어도 시작 시 제한 판독을 시도하고, 판독 전 0x8007을 미리
     * 보내지 않으며, 싱글존(조수석·SYNC -1)으로 바뀌면 두 속성을 0x8005 UNAVAILABLE로 알린다.
     */
    public static void tempPassDual(final int[] dual, final int[] casper) throws Exception {
        require(casper[DanpungAaClimateClient.SYNC] == -1 && casper[DanpungAaClimateClient.PASSENGER_TEMP_HALF_C] == -1,
                "casper words lack passenger/SYNC");
        final int[] spec = AaCodecProbe.parseLayout("v2:stepper:TEMP_DRV,TEMP_PASS:DUAL");
        require(spec != null && !AaCodecProbe.needsSeed(spec) && AaCodecProbe.hasPair(spec, 1)
                && AaCodecProbe.hasPair(spec, 7), "TEMP_DRV,TEMP_PASS:DUAL has pairs 1 & 7 with needsSeed==false");
        int initNoSeed = plan(spec, null)[DanpungCarControl.SESSION_ENABLED];
        require((initNoSeed & (1 << DanpungCcProto.PAIR_POWER)) == 0 && (initNoSeed & (1 << 1)) == 0
                && (initNoSeed & (1 << 7)) == 0 && (initNoSeed & (1 << 12)) == 0 && (initNoSeed & (1 << 13)) == 0
                && (initNoSeed & (1 << 17)) == 0,
                "initialEnabled(null) masks off POWER(14), TEMP_PASS(1), DUAL(7), HEAT_RL(12), HEAT_RR(13), STEER_HEAT(17)");
        require((initNoSeed & (1 << 0)) != 0 && (initNoSeed & (1 << 2)) != 0 && (initNoSeed & (1 << 4)) != 0,
                "initialEnabled(null) keeps base controls enabled (TEMP_DRV, FAN, AC)");
        // No temperature equipment must be reflected in both the declared
        // group and the receiver's first cached enabled mask.
        int[] noPanel = dual.clone();
        noPanel[DanpungAaClimateClient.OPERABLE] = 3 << 20;
        noPanel[DanpungAaClimateClient.CAN_WRITE] = 1;
        int[] unavailable = plan(spec, noPanel);
        int expectedGroup = unavailable[DanpungCarControl.SESSION_ENABLED] & unavailable[DanpungCarControl.SESSION_SHOWN];
        require((expectedGroup & 3) == 0, "missing heater disables both temperatures");
        require(AaCodecProbe.session(spec, new int[25], 18) == null,
                "truncated input does not advertise new controls");
        require(AaCodecProbe.session(null, dual, 18) == null,
                "missing layout does not advertise new controls");
        final int[][] active = { dual };
        final boolean[] live = { false };
        final int[] reads = { 0 };
        File oldLayout = DanpungCarControl.layoutFile;
        String description = AaCodecProbe.name(spec, unavailable[DanpungCarControl.SESSION_VENT],
                unavailable[DanpungCarControl.SESSION_STEPS], unavailable[DanpungCarControl.SESSION_ENABLED]);
        Constructor<GalReceiver> maker = GalReceiver.class.getDeclaredConstructor();
        maker.setAccessible(true);
        Constructor<DanpungCarControl> receiverFactory = DanpungCarControl.class.getDeclaredConstructor(
                GalReceiver.class, byte[].class, int[].class, int[].class, int[].class,
                DanpungCcGuard.class, android.content.Context.class);
        receiverFactory.setAccessible(true);
        DanpungCarControl created = receiverFactory.newInstance(maker.newInstance(),
                description.getBytes(StandardCharsets.US_ASCII), spec, unavailable, noPanel, null, null);
        java.lang.reflect.Field told = DanpungCarControl.class.getDeclaredField("timing");
        told.setAccessible(true);
        require(((int[])told.get(created))[9] == expectedGroup, "remember the exact group sent in service discovery");

        File layout = File.createTempFile("aa-dual-layout", ".txt");
        Files.write(layout.toPath(), "v2:stepper:TEMP_DRV,TEMP_PASS:DUAL".getBytes(StandardCharsets.US_ASCII));
        String old = SystemProperties.get(DanpungCarControl.KEY);
        Constructor<GalReceiver> ctor = GalReceiver.class.getDeclaredConstructor();
        ctor.setAccessible(true);
        GalReceiver receiver = ctor.newInstance();
        Activity activity = new Activity();
        try {
            DanpungCarControl.layoutFile = layout;
            SystemProperties.set(DanpungCarControl.KEY, "1");
            DanpungCarControl.resumed(activity, new Focus(), new View());
            AaClimateBridgeFixture.install(new AaClimateBridgeFixture.Daemon() {
                public int[] reply(int op, int expected) {
                    reads[0]++;
                    return live[0] ? active[0].clone() : null; // 냉간 부팅: 데몬 준비 전 무응답
                }
            });
            // A receiver can be stopped while the initial DCL1 sample is in flight.
            // The returned sample no longer owns either extension handle.
            VendorExtensionBase.registered = null;
            final GalReceiver cancelled = ctor.newInstance();
            final AaClimateBridgeFixture.Daemon initial = AaClimateBridgeFixture.daemon;
            final boolean[] cancelledDuringRead = {false};
            AaClimateBridgeFixture.daemon = new AaClimateBridgeFixture.Daemon() {
                public int[] reply(int op, int expected) {
                    cancelledDuringRead[0] = true;
                    DanpungCarControl.stop(cancelled);
                    return active[0].clone();
                }
            };
            try {
                DanpungCarControl.start(cancelled, 98, activity);
                require(cancelledDuringRead[0] && VendorExtensionBase.registered == null,
                        "a late seed must not register a stopped AA receiver");
            } finally {
                DanpungCarControl.stop(cancelled);
                AaClimateBridgeFixture.daemon = initial;
                VendorExtensionBase.registered = null;
            }
            final GalReceiver stoppedInCreate = ctor.newInstance();
            VendorExtensionBase.registering = new Runnable() {
                public void run() { DanpungCarControl.stop(stoppedInCreate); }
            };
            try {
                DanpungCarControl.start(stoppedInCreate, 100, activity);
                java.lang.reflect.Field owner = DanpungCarControl.class.getDeclaredField("current");
                owner.setAccessible(true);
                require(VendorExtensionBase.registered != null && owner.get(null) == null,
                        "synchronous stop inside create invalidates the returning registration");
                require(!DanpungCcGuard.open(activity.getFilesDir()).blocked(),
                        "stopped initial reads must not consume the next session's fuse");
            } finally {
                VendorExtensionBase.registering = null;
                VendorExtensionBase.registered = null;
                DanpungCarControl.stop(stoppedInCreate);
            }
            DanpungCarControl.start(receiver, 99, activity);
            DanpungCarControl svc = (DanpungCarControl)VendorExtensionBase.registered;
            require(svc != null, "DanpungCarControl registered");
            require(reads[0] >= 1, "begin() attempted bounded seed read for TEMP_PASS/DUAL without needsSeed");
            live[0] = true;
            svc.onChannelOpened();
            long deadline = System.nanoTime() + 4000000000L;
            boolean group = false;
            while (System.nanoTime() < deadline && !group) {
                synchronized (svc.sent) {
                    for (byte[] p : svc.sent) if (p.length >= 2 && (p[0] & 0xff) == 0x80 && (p[1] & 0xff) == 0x07) group = true;
                }
                if (!group) Thread.sleep(10);
            }
            require(group, "unsubscribed foreground poll woke for disabled TEMP_PASS/DUAL and sent 0x8007");
            byte[] pass = DanpungCcProto.property(1, 0), dualProp = DanpungCcProto.property(7, 0);
            ByteArrayOutputStream listen = new ByteArrayOutputStream();
            listen.write(0x80); listen.write(0x03);
            listen.write(0x0a); listen.write(pass.length); listen.write(pass, 0, pass.length);
            listen.write(0x0a); listen.write(dualProp.length); listen.write(dualProp, 0, dualProp.length);
            synchronized (svc.sent) { svc.sent.clear(); }
            active[0] = casper;
            svc.onMessage(listen.toByteArray());
            byte[] unavailPass = DanpungCcProto.changeEvent(pass, 0, pass.length, DanpungCcProto.VALUE_NONE, 0,
                    DanpungCcProto.UNAVAILABLE);
            byte[] unavailDual = DanpungCcProto.changeEvent(dualProp, 0, dualProp.length, DanpungCcProto.VALUE_NONE, 0,
                    DanpungCcProto.UNAVAILABLE);
            boolean sawPass = false, sawDual = false;
            deadline = System.nanoTime() + 4000000000L;
            while (System.nanoTime() < deadline && !(sawPass && sawDual)) {
                synchronized (svc.sent) {
                    for (byte[] p : svc.sent) {
                        if (Arrays.equals(p, unavailPass)) sawPass = true;
                        if (Arrays.equals(p, unavailDual)) sawDual = true;
                    }
                }
                if (!(sawPass && sawDual)) Thread.sleep(10);
            }
            require(sawPass && sawDual, "tell() emits 0x8005 UNAVAILABLE for both TEMP_PASS(1) and DUAL(7) when level < 0");
            System.out.println("ok   TEMP_PASS/DUAL: bounded seed read, early 0x8007, single-zone UNAVAILABLE");
        } finally {
            DanpungCarControl.stop(receiver);
            DanpungCarControl.paused(activity);
            SystemProperties.set(DanpungCarControl.KEY, old);
            DanpungCarControl.layoutFile = oldLayout;
            Files.deleteIfExists(layout.toPath());
            AaClimateBridgeFixture.uninstall();
            VendorExtensionBase.registered = null;
        }
    }

    private static String value(int level) { return (level < 0 ? "120b" : "1202") + integer(level); }
    static void installWindowsRename() {
        if (File.separatorChar != '\\') return;
        DanpungCcGuard.hostReplace = new DanpungCcGuard.AtomicReplace() {
            public boolean move(File source, File destination) throws IOException {
                Files.move(source.toPath(), destination.toPath(),
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                return true;
            }
        };
    }
    private static String event(String property, int level) { return "80050a0b" + property + value(level) + "1801"; }
}
