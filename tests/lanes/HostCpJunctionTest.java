// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Random;
import kr.danpung.dnative.DLanesBridge;
import kr.danpung.dnative.HostLaneLibrary;

/** The expected bytes are a replay of the pre-port r0 selector (12d08d0b). */
public final class HostCpJunctionTest {
    private static final String EXPECTED = "390400 95caa8c7dc2b8f3ac6b582160888aaee1be5a70bc6b0c667e2b66425d2bcd73b";
    private final MessageDigest hash = MessageDigest.getInstance("SHA-256");
    private final byte[] sample = new byte[24];
    private int count;
    private static final int INFO = 0x10000, REC = 0x10300;
    private static final int[] TYPES = {8, 13, 14, 22, 23, 51, 52, 53, 0, 20, 255};
    private HostCpJunctionTest() throws Exception {}

    private void accept(int type, int sign, int next, int after, int[] set) {
        int[] result = DanpungJunction.select(type, sign, next, after, set);
        if (result.length != 6) throw new AssertionError("result width");
        int p = 0;
        for (int value : result) for (int shift = 0; shift < 32; shift += 8)
            sample[p++] = (byte)(value >>> shift);
        hash.update(sample);
        count++;
    }

    private String replay() {
        for (int n = 1; n <= 8; n++) {
            int[] set = new int[2 + 4 * n];
            set[0] = n;
            set[1] = 44;
            for (int side : new int[]{-1, 1}) for (int exits = 0; exits <= Math.min(3, n); exits++)
                for (int mask = 0; mask < (1 << n); mask++) {
                    for (int i = 0; i < n; i++) {
                        int distance = side == -1 ? i : n - 1 - i;
                        int code = distance >= exits ? 1 : side == -1 ? 7 : 3;
                        boolean cyan = (mask & (1 << i)) != 0;
                        set[2 + i * 4] = cyan ? REC : INFO;
                        set[3 + i * 4] = code | (cyan ? 0x100 : 0);
                    }
                    int[] before = set.clone();
                    for (int type : TYPES) for (int sign = -1; sign <= 2; sign++) {
                        accept(type, sign, 23, 0, set);
                        accept(type, sign, 8, -1, set);
                    }
                    if (!Arrays.equals(before, set)) throw new AssertionError("set changed");
                }
        }
        Random rng = new Random(55838);
        int[] status = {0, INFO, REC, 0x30300, 0x10100};
        for (int i = 0; i < 32768; i++) {
            int[] set = new int[2 + rng.nextInt(33)];
            set[0] = rng.nextInt(10) - 1;
            for (int at = 2; at < set.length; at++) {
                set[at] = (at - 2) % 4 == 0 ? status[rng.nextInt(status.length)]
                        : rng.nextInt(10) | (rng.nextBoolean() ? 0x100 : 0);
            }
            accept(TYPES[rng.nextInt(TYPES.length)], rng.nextInt(4) - 1, rng.nextInt(60), rng.nextInt(4) - 1, set);
        }
        StringBuilder result = new StringBuilder();
        for (byte b : hash.digest()) result.append(String.format(java.util.Locale.ROOT, "%02x", b & 255));
        return count + " " + result;
    }

    public static void main(String[] args) throws Exception {
        HostLaneLibrary library = new HostLaneLibrary(args[0]);
        library.enable(false);
        String reference = new HostCpJunctionTest().replay();
        if (!EXPECTED.equals(reference)) throw new AssertionError("Java " + reference);
        library.expect(false);
        library.enable(true);
        int[] valid = {2, 7, INFO, 1, 0, 0, REC, 0x103, 0, 0};
        if (DLanesBridge.cpExitScores(valid) != 0xf101f2f2) throw new AssertionError("signed JNI scores");
        String result = new HostCpJunctionTest().replay();
        library.expect(true);
        if (!reference.equals(result)) throw new AssertionError("JNI " + result);
        for (int wrong : new int[]{-1, 0, 9, 0x40000001, Integer.MAX_VALUE}) {
            int[] set = {wrong, 7, INFO, 1, 0, 0};
            if (DanpungJunction.select(23, -1, set)[5] != DanpungJunction.W_NOLANES)
                throw new AssertionError("oversized set " + wrong);
        }
        System.out.println(result);
    }
}
