// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import android.os.SystemProperties;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Random;

import static kr.danpung.DanpungCcProto.*;
import static kr.danpung.AaCodecProbe.*;

/** Parser outputs with explicit passenger affinity, including both rails, removed legacy controls and token conflicts. */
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
        if (!s.equals("1926 3565 dd297337ca43966590ee70dbe9367e12b5853a555c08c7acf11a0a47069db7bb")) throw new AssertionError(s);
    }

    private static void profileRows() throws Exception {
        File saved = DanpungCarControl.layoutFile;
        Path dir = Files.createTempDirectory("aa-profile");
        String[] keys = {DanpungAaSide.KEY_CLIMATE,DanpungAaSide.KEY_SPLIT_CC,
                "persist.danpung.cc.season","persist.danpung.cc.smart"};
        String[] names = {"cc.layout","cc.split","cc.winter","cc.split.winter","cc.split.summer","d_climate.season"};
        String[] values = {"1\n","2\n","3\n","4\n","v2:compact:STEER_HEAT:AC\n","W\n"};
        try {
            for (int i=0; i<names.length; ++i) Files.write(dir.resolve(names[i]),values[i].getBytes("US-ASCII"));
            DanpungCarControl.layoutFile = dir.resolve(names[0]).toFile();
            for (String key : keys) SystemProperties.set(key,"1");
            DanpungAaSide.begin();
            if (DanpungCarControl.layout()!=1) throw new AssertionError("retired full seasonal file must be inert");
            DanpungAaSide.selectSplitLayout(true);
            if (DanpungCarControl.layout()!=2) throw new AssertionError("retired split seasonal file must be inert");
            Files.write(dir.resolve(names[5]),new byte[]{'S',10});
            if (DanpungCarControl.layout()!=2) throw new AssertionError("weather must not replace a split layout");
            Files.write(dir.resolve(names[1]), "v2:compact:SMART_WHEEL:AC\n".getBytes("US-ASCII"));
            int[] smart = DanpungCarControl.layoutSpec();
            if ((smart[SPEC_FLAGS] & FLAG_SMART_WHEEL)==0 || !hasPair(smart, PAIR_STEER_HEAT))
                throw new AssertionError("explicit smart slot");
            int[] first = new int[26];
            first[17] = 1 << 25;
            if (selectSmartWheel(smart, first) || selectSmartWheel(smart, null))
                throw new AssertionError("untagged snapshots never select MAX");
            first[17] |= 1 << 26;
            if (!selectSmartWheel(smart, first) || side(smart, PAIR_MAX_AC) != SIDE_DRIVER)
                throw new AssertionError("MAX inherits smart slot side");
            int[] fixed = parseLayout("v2:stepper:STEER_HEAT:MAX_AC");
            if (fixed == null || selectSmartWheel(fixed, first)
                    || side(fixed, PAIR_STEER_HEAT) != SIDE_DRIVER || side(fixed, PAIR_MAX_AC) != SIDE_PASSENGER)
                throw new AssertionError("fixed choices stay on separate rails");
            for (String bad : new String[]{"STEER_HEAT:SMART_WHEEL", "SMART_WHEEL:MAX_AC", "SMART_WHEEL:SMART_WHEEL"})
                if (parseLayout("v2:compact:" + bad) != null) throw new AssertionError("conflicting selection " + bad);
            Files.delete(dir.resolve(names[1]));
            if (DanpungCarControl.layout()!=1) throw new AssertionError("inherit full");
        } finally {
            for (String key : keys) SystemProperties.set(key,"");
            DanpungCarControl.layoutFile = saved;
            for (String file : names) Files.deleteIfExists(dir.resolve(file));
            Files.delete(dir);
        }
    }

    private static boolean selectSmartWheel(int[] spec, int[] seed) {
        int[] session = AaCodecProbe.session(spec, seed, 18);
        if (session == null) throw new AssertionError("discovery");
        return (spec[SPEC_FLAGS] & FLAG_USE_MAX_AC) != 0;
    }

    private static void endpoint() {
        for (int id = 1; id <= 7; id++) {
            if (AaCodecProbe.session(presetSpec(id), null, 18) == null)
                throw new AssertionError("live session endpoint " + id);
            byte[] entry = entry(id);
            StringBuilder expected = new StringBuilder("dpcc1:");
            for (byte b : entry) expected.append(Integer.toHexString(256 | (b & 255)).substring(1));
            String actual = name(id);
            if (!expected.toString().equals(actual) || !nameOk(actual)) throw new AssertionError("endpoint " + id);
        }
        for (String bad : new String[]{null, "", "dpcc1:0a02080D", "dpcc1:0a02080e",
                "dpcc1:0a02080d0", "dpcc1:0a03080d", "dpcc1:0a02080d00", "dpcc1:0a82808000080d",
                "dpcc1:0a03080d0x", "dpcc1:0a03080d0\u00e3", "dpcc2:0a02080d"}) {
            if (nameOk(bad)) throw new AssertionError("invalid endpoint");
        }
        char[] tail = new char[2 * (30000 - 4 - 2)];
        Arrays.fill(tail, '0');
        String longest = "dpcc1:0aacea01080d" + new String(tail);
        if (!nameOk("dpcc1:0a02080d") || !nameOk(longest) || nameOk(longest + "00")
                || nameOk(longest.substring(0, longest.length() - 1) + "x"))
            throw new AssertionError("endpoint envelope bounds");
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 1) System.load(args[0]);
        endpoint();
        new AaControlLayoutTest().check();
        profileRows();
    }
}
