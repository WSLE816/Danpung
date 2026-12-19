// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Random;

import static kr.danpung.DanpungCcProto.*;

/** Frozen r3 parser outputs, including both rails, removed legacy controls and token conflicts. */
public final class AaControlLayoutTest {
    private static final String[] TOKENS = {"TEMP_DRV", "TEMP_PASS", "FAN_SPEED", "FAN_DIR", "AC",
            "AUTO", "RECIRC", "DUAL", "FRONT_DEF", "REAR_DEF", "SMART_SEAT_DRV", "SMART_SEAT_PASS",
            "HEAT_DRV", "HEAT_PASS", "VENT_DRV", "VENT_PASS", "HEAT_RL", "HEAT_RR", "STEER_HEAT", "POWER"};
    private final MessageDigest digest;
    private int accepted, rejected;

    private AaControlLayoutTest() throws Exception {
        digest = MessageDigest.getInstance("SHA-256");
    }

    private void pack(int n) {
        for (int i = 0; i < 32; i += 8) digest.update((byte)(n >>> i));
    }

    private void row(String value) {
        int[] spec = parseLayout(value);
        if (spec == null) {
            rejected++;
            pack(-1);
            return;
        }
        accepted++;
        pack(spec.length);
        for (int n : spec) pack(n);
        pack(specFingerprint(spec));
        pack(leftCount(spec));
        pack(rightCount(spec));
        pack(isCompactFan(spec) ? 1 : 0);
        pack(isEmptyLayout(spec) ? 1 : 0);
        pack(needsSeed(spec) ? 1 : 0);
        pack(Arrays.hashCode(controls(spec)));
        pack(Arrays.hashCode(declared(spec)));
        for (int slot = 0; slot < 18; slot++) pack(side(spec, slot));
    }

    private void check() {
        for (int l = -1; l <= 9; l++) row(Integer.toString(l));
        for (String prefix : new String[]{"v2:compact:", "v2:stepper:", "v3:compact:", "v3:stepper:"}) {
            for (String a : TOKENS) {
                row(prefix + a + ":-");
                row(prefix + "-:" + a);
                for (String b : TOKENS) {
                    row(prefix + a + ":" + b);
                    row(prefix + "-:" + a + "," + b);
                }
            }
            for (String bad : new String[]{"", ":", ":-", "-:-", "AC::-", "-:AUTO,", ",TEMP_DRV:-",
                    "TEMP_PASS:-\n", "HEAT_DRV:-\r", "STEER_HEAT,,:AC", "power:POWER", "A\000C:-",
                    "한글:-", "AUTＯ:-", "AUTO:POWER", "POWER:AUTO", "-:AUTO,POWER", "-:POWER,AC"}) {
                row(prefix + bad);
            }
        }
        Random r = new Random(190013);
        for (int n = 0; n < 2048; n++) {
            StringBuilder left = new StringBuilder(), right = new StringBuilder();
            for (String token : TOKENS) {
                if (r.nextInt(3) == 0) continue;
                StringBuilder rail = r.nextBoolean() ? left : right;
                if (rail.length() > 0) rail.append(',');
                rail.append(token);
            }
            row((r.nextBoolean() ? "v2:stepper:" : "v2:compact:") + (left.length() == 0 ? "-" : left)
                    + ":" + (right.length() == 0 ? "-" : right));
        }
        StringBuilder result = new StringBuilder();
        for (byte b : digest.digest()) result.append(Integer.toHexString((b & 255) | 256).substring(1));
        String s = accepted + " " + rejected + " " + result;
        System.out.println("AA rails " + s);
        if (!s.equals("1926 3565 9601ff7f4873c355f084a7048a14babeccd2e2d1eee6f52ac06f836cea00b98c")) throw new AssertionError(s);
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 1) System.load(args[0]);
        new AaControlLayoutTest().check();
    }
}
