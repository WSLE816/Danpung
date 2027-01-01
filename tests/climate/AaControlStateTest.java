// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Random;
import kr.danpung.dnative.DAaBridge;

import static kr.danpung.DanpungCcProto.*;
import static kr.danpung.AaCodecProbe.*;

/** The r3 deterministic inputs with r4 live permissions and provisional seat/wheel ranges. */
public final class AaControlStateTest {
    private final MessageDigest digest;
    private final byte[] block = new byte[4096];
    private int used, count;

    private AaControlStateTest() throws Exception {
        digest = MessageDigest.getInstance("SHA-256");
    }

    private void word(int value) {
        for (int i = 0; i < 32; i += 8) block[used++] = (byte)(value >>> i);
        if (used == block.length) {
            digest.update(block);
            used = 0;
        }
    }

    private void compare(String expected) {
        digest.update(block, 0, used);
        StringBuilder out = new StringBuilder();
        for (byte b : digest.digest()) out.append(Integer.toHexString((b & 255) | 256).substring(1));
        String s = count + " " + out;
        System.out.println("AA control state " + s);
        if (!s.equals(expected)) throw new AssertionError("state expected " + expected);
    }

    private static void maxStep(int[] live, int steps, int target, int before, int expected, int reason, int... command) {
        int[] plan = {99, 99, 99, 0, 0, before, expected, -1};
        int result = step(PAIR_MAX_AC, target, live, plan, 0, steps);
        if (command.length == 0) command = new int[8];
        if (result != reason || !Arrays.equals(command, plan))
            throw new AssertionError("MAX plan " + result + " " + Arrays.toString(plan) + " expected " + reason + " " + Arrays.toString(command));
    }

    private void run() {
        Random r = new Random(20261219);
        int[] s = new int[26], plan = new int[3], full = new int[5], levels = new int[18];
        int[] extremes = {-1, 0, 1, 2, 3, 4, 5, 6, 8, 9, 33, 55, 64, Integer.MAX_VALUE, Integer.MIN_VALUE,
                Float.floatToRawIntBits(16f), Float.floatToRawIntBits(16.249998f), Float.floatToRawIntBits(23.75f),
                Float.floatToRawIntBits(28.5f), Float.floatToRawIntBits(28.500002f), 0x7fc00000, 0x7f800000};
        for (int mode = -1; mode <= 4; mode++) {
            word(allowed(mode));
            word(allowed(mode, 255, null));
            word(allowed(mode, 3, new int[25]));
        }
        for (int row = 0; row < 1024; row++) {
            s[0] = row % 3;
            s[1] = 31 + r.nextInt(36);
            s[2] = r.nextInt(11) - 1;
            s[7] = row % 4;
            s[8] = (row & 8) != 0 ? -1 : 31 + r.nextInt(36);
            for (int i = 0; i < 4; i++) {
                s[3 + i] = r.nextInt(5) - 1;
                s[18 + i] = r.nextInt(5) - 1;
            }
            for (int i = 9; i <= 16; i++) s[i] = r.nextInt(3) - 1;
            s[13] = (row & 15) == 15 ? 10 : row % 6;
            s[17] = row % 7 == 0 ? -1 : r.nextInt() & 0x7fffffff;
            s[22] = r.nextInt(120) - 40;
            s[23] = (row & 7) == 7 ? -1 : r.nextInt(65536);
            s[24] = row % 4 - 1;
            s[25] = (row / 4) % 4 - 1;
            int low = r.nextInt(16), vent = low | ((low & r.nextInt(16)) << 4);
            int steps = r.nextInt(8192);
            int mask = allowed(s[7], vent, s, steps);
            int previous = row % 68 - 1;
            if (mask != DAaBridge.nativeControlSnapshot(s[7], s, vent, steps, previous, levels))
                throw new AssertionError("snapshot mask " + row);
            word(mask);
            word(allowed(2, vent, s));
            for (int pair = 0; pair < 18; pair++) {
                count++;
                int lv = level(pair, s, vent, steps);
                word(lv);
                int display = displayLevel(pair, s, previous, vent, steps);
                // Only the driver temperature, fan, A/C, recirculation and front
                // defrost use display substitutes. All other readings may be absent.
                boolean substitute = pair == 0 || pair == 2 || pair == 4 || pair == 6 || pair == 8;
                if (levels[pair] != (substitute ? display : lv)) throw new AssertionError("snapshot " + row + "/" + pair);
                word(display);
                word(kind(pair));
                word(raw(pair, lv));
                word(limit(pair, vent, steps));
                int n = extremes[(pair + row) % extremes.length];
                int target = target(pair, kind(pair), n, vent, steps);
                word(target);
                word(target(pair, row % 5, n, vent, steps));
                word(target(pair, kind(pair), r.nextInt(), vent, steps));
                for (int goal : new int[]{target, pair < 2 ? 34 + (row % 22) : row % 7, n}) {
                    Arrays.fill(plan, -99);
                    int rc = step(pair, goal, s, plan, vent, steps);
                    int why = step(pair, goal, s, full, vent, steps);
                    if (why != rc || full[3] != lv || full[4] != limit(pair, vent, steps))
                        throw new AssertionError("decision " + row + "/" + pair);
                    for (int k = 0; k < 3; k++) {
                        if (full[k] != (rc == 0 ? plan[k] : 0)) throw new AssertionError("command after refusal");
                    }
                    word(rc);
                    for (int part : plan) word(part);
                }
            }
        }
    }

    private static void delivery() {
        int[] levels = new int[LISTENER_SLOTS + 2], last = new int[LISTENER_SLOTS];
        int[] plan = new int[LISTENER_SLOTS * 5];
        Arrays.fill(last, -2);
        int fixed = (1 << PAIR_UNITS) | (1 << PAIR_IGNITION) | (1 << PAIR_DIRECTIONS);
        int pending = 1 << 10, heard = 3 | fixed | pending;
        levels[0] = 45;
        levels[1] = -1;
        levels[10] = 6;
        if (DAaBridge.nativeControlChanges(levels, last, 1, heard, pending, heard, plan) != (heard & ~pending)
                || !Arrays.equals(Arrays.copyOf(plan, 10), new int[]{
                    VALUE_FLOAT, Float.floatToIntBits(22.5f), AVAILABLE, 45, 45,
                    VALUE_NONE, 0, UNAVAILABLE, -1, 0})
                || !Arrays.equals(Arrays.copyOfRange(plan, 90, 105), new int[]{
                    VALUE_INT, 48, AVAILABLE, 48, 48, VALUE_INT, 4, AVAILABLE, 4, 4,
                    6, 0, AVAILABLE, 3, 3}))
            throw new AssertionError("live event values or pending SET");
        for (int i : new int[]{0, 1, 18, 19, 20}) last[i] = plan[5 * i + 3];
        if (DAaBridge.nativeControlChanges(levels, last, 0, heard, 0, 1, plan) != pending
                || plan[52] != UNAVAILABLE
                || DAaBridge.nativeControlChanges(levels, last, 2, heard, 0, fixed, plan) != (heard & ~2)
                || plan[2] != UNAVAILABLE
                || DAaBridge.nativeControlChanges(levels, last, 1, heard, 0, 2, plan) != (pending | 2)
                || !Arrays.equals(Arrays.copyOfRange(plan, 50, 55), new int[]{VALUE_INT, -3, AVAILABLE, 6, -3}))
            throw new AssertionError("transient failure, expiration or forced resend");
        Arrays.fill(plan, 73);
        int[] sentinel = plan.clone();
        if (DAaBridge.nativeControlChanges(null, last, 1, heard, 0, 0, plan) != -1
                || DAaBridge.nativeControlChanges(levels, new int[21], 1, heard, 0, 0, plan) != -1
                || DAaBridge.nativeControlChanges(levels, last, 3, heard, 0, 0, plan) != -1
                || DAaBridge.nativeControlChanges(levels, last, 1, heard, -1, 0, plan) != -1
                || DAaBridge.nativeControlChanges(levels, last, 1, heard, 0, 0, new int[109]) != -1
                || !Arrays.equals(plan, sentinel))
            throw new AssertionError("invalid batch must not publish");
    }

    private static void workContract() {
        long now = (1L << 33) - 25;
        int[] sample = {0,45,3,1,0,0,0,1,47,0,0,0,0,1,1,0,0,0xfe000,0,-1,-1,0,12,0x3f19,0,1};
        int[] state = new int[22];
        int future=DAaBridge.nativeControlWork(0, PAIR_FAN, 4, 0, 0, now, now + 1, sample, 0, state);
        if (future != -1 || !Arrays.equals(state,new int[22]))
            throw new AssertionError("future cached SET must request a read without a write, got " + future);
        if (DAaBridge.nativeControlWork(0, PAIR_FAN, 4, 0, 0, now, now - 1001, sample, 0, state) != -1
                || DAaBridge.nativeControlWork(0, PAIR_FAN, 4, 0, 0, now, now - 1000, sample, 0, state) != -2
                || state[0] != 22 || state[1] != 0x304)
            throw new AssertionError("cached SET age or expected word");
        if (DAaBridge.nativeControlWork(2, PAIR_FAN, 4, 0, 0, now, now, null, 13, state) != -3
                || state[9] != 1 || state[11] != -13 || state[12] != 62
                || DAaBridge.nativeControlWork(1, PAIR_FAN, 4, 0, 0, now + 29, now, sample, 0, state) != -3
                || state[12] != 33
                || DAaBridge.nativeControlWork(1, PAIR_FAN, 4, 0, 0, now + 3000, now, null, 13, state) != 12)
            throw new AssertionError("uncertain send must wait for a fresh reading");
        int[] shortState = new int[21], shortTimer = new int[20];
        if (DAaBridge.nativeControlWork(0, PAIR_FAN, 4, 0, 0, now, now, sample, 0, shortState) != NO_POLICY
                || DAaBridge.nativeControlRefresh(2, 7, 7, 7, now, shortTimer) != -1
                || !Arrays.equals(shortState, new int[21]) || !Arrays.equals(shortTimer, new int[20]))
            throw new AssertionError("invalid state must not authorize a write or change a timer");
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 1) {
            System.load(args[0]);
            // Invalid operations are rejected before opening a socket. Exercise the real
            // JNI int[] transfer here, in addition to the app's mock daemon tests.
            java.lang.reflect.Method exchange = Class.forName("kr.danpung.dnative.DAaBridge")
                    .getDeclaredMethod("nativeClimateExchange", int.class, int.class, int.class, int[].class);
            exchange.setAccessible(true);
            for (int n : new int[]{0, 25, 26, 27, 104}) {
                int[] dst = new int[n];
                Arrays.fill(dst, 0x12345678);
                boolean accepted = ((Boolean)exchange.invoke(null, -1, 0, 1, dst)).booleanValue();
                if (accepted != (n == 26)) throw new AssertionError("DCC4 size " + n);
                for (int i = 0; i < n; i++) {
                    int expected = n != 26 ? 0x12345678 : i < 2 ? 3 : 0;
                    if (dst[i] != expected) throw new AssertionError("DCC4 word " + i);
                }
            }
        }
        delivery();
        workContract();
        int[] shortPlan = {99, 99};
        int[] valid = new int[26];
        valid[7] = 1;
        if (step(PAIR_FAN, 3, valid, shortPlan) != NO_POLICY || shortPlan[0] != 99 || shortPlan[1] != 99)
            throw new AssertionError("short plan");
        if (DAaBridge.nativeControlSnapshot(1, valid, 0, 0, -1, shortPlan) >= 0 || shortPlan[0] != 99 || shortPlan[1] != 99)
            throw new AssertionError("short snapshot");
        int[] layout = parseLayout("v2:compact:SMART_WHEEL:AC");
        int[] live = new int[26];
        live[2] = 3;
        live[7] = 1;
        live[17] = (1 << 14) | (1 << 25) | (1 << 26);
        int[] initial = layout.clone(), incomplete = new int[16];
        java.util.Arrays.fill(incomplete, 71);
        if (DAaBridge.nativeControlSession(layout,live,18,incomplete) != null
                || DAaBridge.nativeControlSession(layout,live,18,null) != null
                || DAaBridge.nativeControlSession(layout,live,18,new int[18]) != null
                || !Arrays.equals(layout, initial) || incomplete[0] != 71)
            throw new AssertionError("session output width");
        int[] session = AaCodecProbe.session(layout, live, 18);
        if ((layout[SPEC_FLAGS] & FLAG_USE_MAX_AC) == 0) throw new AssertionError("DCore MAX choice");
        int max = 1 << PAIR_MAX_AC;
        for (int vent = 0; vent < 256; vent++) {
            int packed = AaCodecProbe.observedLayout(max | (1 << 17), vent, false);
            if (packed != ((1 << 26) | (1 << 17) | (vent << 18))
                    || AaCodecProbe.observedLayout(0, vent, true) != ((1 << 30) | (vent << 18)))
                throw new AssertionError("MAX A/C and ventilation diagnostics overlap");
        }
        int[] levels = new int[LISTENER_SLOTS];
        if (propertyId(PAIR_MAX_AC, 0) != 354419974 || kind(PAIR_MAX_AC) != VALUE_BOOL
                || session == null || (session[3] & max) == 0 || (session[2] & max) == 0
                || (session[3] & (1 << PAIR_STEER_HEAT)) != 0
                || target(PAIR_MAX_AC, VALUE_BOOL, 1, 0, session[1]) != 1
                || target(PAIR_MAX_AC, VALUE_BOOL, 2, 0, session[1]) >= 0
                || target(PAIR_MAX_AC, VALUE_BOOL, 1, 0, 0) >= 0)
            throw new AssertionError("selected smart MAX A/C session");
        int steps = session[1];
        int[] legacy = {99, 99, 99}, inspection = {99, 99, 99, 99, 99};
        if (step(PAIR_MAX_AC, 1, live, legacy, 0, steps) != NO_POLICY || !Arrays.equals(legacy, new int[]{99, 99, 99})
                || step(PAIR_MAX_AC, 1, live, inspection, 0, steps) != NO_POLICY || !Arrays.equals(inspection, new int[5])
                || step(PAIR_FAN, 8, live, new int[8], 0, steps) != NO_POLICY)
            throw new AssertionError("only the extended MAX plan can request a composite step");
        maxStep(live, steps, 1, -1, -1, 0, 11, 0, 1, 0, 3, 3, 35, 4);
        maxStep(live, steps, 0, -1, -1, 0);
        maxStep(live, 0, 1, -1, -1, NO_POLICY);
        maxStep(live, steps, 2, -1, -1, NO_POLICY);
        for (int field : new int[]{0, 7, 17, 2}) {
            int saved = live[field];
            live[field] = field == 0 ? 3 : 0;
            maxStep(live, steps, 1, -1, -1, NO_POLICY);
            live[field] = saved;
        }
        live[9] = 1;
        maxStep(live, steps, 1, 3, 35, 0, 14, 0, 1, 0, 3, 3, 51, 6);
        live[2] = 4;
        maxStep(live, steps, 1, 3, 35, DanpungCarControl.R_OTHER);
        live[2] = 3;
        live[12] = 1;
        maxStep(live, steps, 1, 3, 51, 0, 22, 0x308, 8, 3, 3, 3, 56, PAIR_FAN);
        live[2] = 8;
        if ((DAaBridge.nativeControlSnapshot(1,live,0,session[1],-1,levels) & max) == 0
                || levels[PAIR_MAX_AC] != 1)
            throw new AssertionError("confirmed MAX A/C");
        maxStep(live, steps, 1, 3, 56, 0);
        maxStep(live, steps, 0, -1, -1, DanpungCarControl.R_OTHER);
        for (int bad : new int[]{0, 9, 56, 67}) maxStep(live, steps, 0, bad, -1, NO_POLICY);
        maxStep(live, steps, 0, 3, -1, 0, 11, 1, 0, 1, 3, 3, 24, 4);
        for (int field : new int[]{11, 9, 12, 2}) {
            int saved = live[field]; live[field] = -1;
            maxStep(live, steps, 0, 3, -1, NO_POLICY);
            if ((allowed(1,0,live,steps) & max) != 0) throw new AssertionError("missing state "+field);
            live[field] = saved;
        }
        live[11]=1;
        maxStep(live, steps, 0, 3, -1, NO_POLICY);
        if ((allowed(1,0,live,steps) & max) != 0)
            throw new AssertionError("front defrost in use");
        AaControlStateTest t = new AaControlStateTest();
        t.run();
        t.compare("18432 f865651375eced7a3362b29bad5c315efacaf1d477aa18766f1364e1c764566d");
    }
}
