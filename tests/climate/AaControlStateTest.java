// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Random;
import kr.danpung.dnative.DAaBridge;

import static kr.danpung.DanpungCcProto.*;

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
            if (mask != DAaBridge.controlSnapshot(s[7], s, vent, steps, previous, levels))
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
        int[] shortPlan = {99, 99};
        int[] valid = new int[26];
        valid[7] = 1;
        if (step(PAIR_FAN, 3, valid, shortPlan) != NO_POLICY || shortPlan[0] != 99 || shortPlan[1] != 99)
            throw new AssertionError("short plan");
        if (DAaBridge.controlSnapshot(1, valid, 0, 0, -1, shortPlan) >= 0 || shortPlan[0] != 99 || shortPlan[1] != 99)
            throw new AssertionError("short snapshot");
        int[] layout = parseLayout("v2:compact:SMART_WHEEL:AC");
        int[] live = new int[26];
        live[2] = 3;
        live[7] = 1;
        live[17] = (1 << 14) | (1 << 25) | (1 << 26);
        if (!selectSmartWheel(layout, live)) throw new AssertionError("DCore MAX choice");
        int[] session = DAaBridge.controlSession(layout, live, 18);
        int max = 1 << PAIR_MAX_AC;
        for (int vent = 0; vent < 256; vent++) {
            int packed = DanpungCarControl.observedLayout(max | (1 << 17), vent, false);
            if (packed != ((1 << 26) | (1 << 17) | (vent << 18))
                    || DanpungCarControl.observedLayout(0, vent, true) != ((1 << 30) | (vent << 18)))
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
        if (DanpungCarControl.nextMaxState(3, 56) != 35
                || DanpungCarControl.nextMaxState(35,56) != 51
                || DanpungCarControl.nextMaxState(51,56) != 56)
            throw new AssertionError("one operation per sample");
        live[2] = 8;
        live[9] = live[12] = 1;
        if ((DAaBridge.controlSnapshot(1,live,0,session[1],-1,levels) & max) == 0
                || levels[PAIR_MAX_AC] != 1 || DanpungCarControl.maxState(live) != 56)
            throw new AssertionError("confirmed MAX A/C");
        for (int field : new int[]{11, 9, 12, 2}) {
            int saved = live[field]; live[field] = -1;
            if (DanpungCarControl.maxState(live) != -1
                    || (allowed(1,0,live,session[1]) & max) != 0) throw new AssertionError("missing state "+field);
            live[field] = saved;
        }
        live[11]=1;
        if (DanpungCarControl.maxState(live) != -1 || (allowed(1,0,live,session[1]) & max) != 0)
            throw new AssertionError("front defrost in use");
        AaControlStateTest t = new AaControlStateTest();
        t.run();
        t.compare("18432 f865651375eced7a3362b29bad5c315efacaf1d477aa18766f1364e1c764566d");
    }
}
