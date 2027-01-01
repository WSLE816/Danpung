// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.dnative;

import java.util.Arrays;
import java.util.Random;

/** Exercise the real library and a host-only reference codec on exactly the same samples. */
public final class HostJunctionTest {
    private static int geometries, samples;
    private static final int[][] SHAPES = {
        {1,0,0}, {2,0,0}, {3,0,0}, {4,0,0}, {5,0,0}, {6,0,0}, {7,0,0}, {8,0,0},
        {9,12,0}, {9,13,0}, {16,18,0}, {16,19,0}, {14,10,0}, {15,10,0},
        {42,44,45}, {37,39,56}, {47,49,53},
    };

    private static int stockDirections(byte[] f) {
        if (f == null || f.length < 67 || (f[0] & 255) != 0xf1) return 0;
        int count = f[1] & 255, pockets = f[2] & 255;
        int left = 32 - Integer.numberOfLeadingZeros(pockets >>> 4);
        int right = 32 - Integer.numberOfLeadingZeros(pockets & 15);
        if (count > 16 || left + right >= count) return 0;
        int mask = 0;
        for (int lane = 0; lane < count; lane++) {
            int at = 19 + lane * 3;
            int a = f[at] & 255, b = f[at + 1] & 255, c = f[at + 2] & 255;
            int reason = LaneReference.stockRowReason(f[3 + lane] & 255, a, b, c);
            if (reason == 1 || reason == 5) return 0;
            if (reason == 0) mask |= (1 << LaneReference.family(a)) | (1 << LaneReference.family(b)) | (1 << LaneReference.family(c));
        }
        return mask >>> 1;
    }

    private static boolean renderJunction(byte[] layout, int choice, byte[] out) {
        int target = choice == 5 ? 1 : choice;
        if (target < 1 || target > 4 || out == null || layout == null || out.length != layout.length
                || (stockDirections(layout) & (1 << (target - 1))) == 0) return false;
        System.arraycopy(layout, 0, out, 0, layout.length);
        for (int lane = 0; lane < (out[1] & 255); lane++) {
            int at = 19 + 3 * lane;
            int a = layout[at] & 255, b = layout[at + 1] & 255, c = layout[at + 2] & 255;
            if (LaneReference.stockRowReason(layout[3 + lane] & 255, a, b, c) != 0) continue;
            if (LaneReference.family(a) != target && (LaneReference.family(b) == target || LaneReference.family(c) == target)) {
                out[3 + lane] = 2;
                out[at] = (byte) (target == 2 ? 3 : target == 3 ? 7 : 5);
                out[at + 1] = out[at + 2] = 0;
            } else {
                int state = 0;
                for (int slot = 0; slot < 3; slot++) {
                    int code = layout[at + slot] & 255;
                    if (code != 0) {
                        int colour = LaneReference.family(code) != target ? 3 : choice == 1 ? 1 : 2;
                        state |= colour << (2 * slot);
                    }
                }
                out[3 + lane] = (byte)state;
            }
        }
        return true;
    }

    private static int compareJunction(int stock, int phone, int stockAge, int phoneAge, int kmh,
                               int min, int max, int flags) {
        if (stock <= 0 || phone < 1 || phone > 10000000 || stockAge < 0 || stockAge > 600000
                || phoneAge < 0 || phoneAge > 600000 || min < -250 || min > 0 || max > 250 || max < 0
                || (flags & ~0x1ff2d) != 0 || (flags >>> 8) == 511) return DLanesProbe.UNRELIABLE;
        int stockSpeed = Math.max(kmh, flags >>> 8);
        boolean passed = kmh > 0 && ((long) phoneAge * kmh >= phone * 3600L
                || (long) stockAge * stockSpeed >= stock * 3600L);
        if (passed || (flags & DLanesProbe.PAIRED) == 0 || kmh != 0 && stockAge > 2500) return DLanesProbe.UNRELIABLE;
        long skew = phoneAge - stockAge;
        boolean blind = kmh < 0 && (phoneAge > 2500 || Math.abs(skew) > 250);
        long delta = ((long) phone - stock) * 3600L - skew * Math.max(kmh, 0);
        int coarse = (phone >= 1000 ? 100 : 0) + (stock >= 1000 ? 100 : 0);
        boolean delayed = blind || kmh > 0 && phoneAge > 2500;
        long margin = (50 + coarse) * 3600L + (delayed ? phoneAge * 144L : 0L);
        if (delta > margin && (flags & DLanesProbe.ALLOW_THROUGH) != 0) return DLanesProbe.THROUGH;
        if (blind || kmh != 0 && phoneAge > 10000) return DLanesProbe.UNRELIABLE;
        boolean early = (flags & DLanesProbe.EARLY) != 0;
        // A narrower limit of the user stays exact. The widest one gets half a second of travel.
        long low = early && min <= -120 ? -120 * 3600L - 500L * Math.max(kmh, 0) : min * 3600L;
        if (coarse != 0 || delta < low || delta > max * 3600L) return DLanesProbe.NO_MATCH;
        if (!delayed && (flags & DLanesProbe.ALLOW_TURN) != 0 && delta <= 50 * 3600L
                && (early || delta >= -50 * 3600L)) return DLanesProbe.TURN;
        return DLanesProbe.NO_MATCH;
    }

    private static void checkFrame(byte[] layout, boolean render) {
        byte[] original = layout.clone();
        int mask = stockDirections(layout);
        if (DLanesBridge.stockDirections(layout) != mask) throw new AssertionError("mask " + geometries);
        if (render) for (int choice = 1; choice <= 5; choice++) {
            byte[] expected = new byte[layout.length];
            if (!renderJunction(layout, choice, expected)) expected = null;
            byte[] out = DLanesProbe.renderJunction(layout, choice);
            if (!Arrays.equals(expected, out) || out == layout)
                throw new AssertionError("frame " + geometries + "/" + choice);
        }
        if (!Arrays.equals(layout, original)) throw new AssertionError("modified input");
        geometries++;
    }

    private static void stockBranch() {
        byte[] layout = new byte[81];
        layout[0] = (byte)0xf1;
        layout[1] = 3;
        layout[4] = 1;
        layout[22] = 1;
        layout[25] = 16;
        layout[26] = 17;
        layout[71] = 1; // bus symbol
        for (int state = 0; state < 256; state++) {
            layout[5] = (byte) state;
            int expected = state == 5 ? 3 : state >= 64 ? 1 : 0;
            if (DLanesBridge.stockDirections(layout) != expected) throw new AssertionError("branch state " + state);
            checkFrame(layout, true);
        }
        layout[5] = 5;
        if (LaneReference.knownGroup(16, 17, 0)) throw new AssertionError("not a phone glyph");
        byte[] through = DLanesProbe.renderJunction(layout, 1);
        if (through == null || through[5] != 13 || through[71] != 1 || through[25] != 16 || through[26] != 17)
            throw new AssertionError("white stem, dim side, preserve bus");
    }

    private static void shapes(Random rng) {
        if (DLanesBridge.stockDirections(null) != 0 || DLanesProbe.renderJunction(null, 1) != null)
            throw new AssertionError("null");
        for (int count = 1; count <= 16; count++) for (int first = 0; first < SHAPES.length; first++) {
            byte[] frame = new byte[(first & 1) != 0 ? 67 : 161];
            rng.nextBytes(frame);
            frame[0] = (byte)0xf1;
            frame[1] = (byte)count;
            for (int i = 0; i < count; i++) {
                int[] row = SHAPES[(first + i) % SHAPES.length];
                for (int j = 0; j < 3; j++) frame[19 + 3 * i + j] = (byte)row[j];
                frame[3 + i] = (byte)(row[2] != 0 ? 21 : row[1] != 0 ? 5 : 1);
            }
            for (int pocket = 0; pocket < 256; pocket++) {
                frame[2] = (byte)pocket;
                checkFrame(frame, (pocket & 15) == 0);
            }
            frame[2] = 0;
            // Opaque slots are protected separately. A known pre-coloured row owns the whole strip.
            for (int index : new int[]{0, 1, 3, 19, 20, 21}) {
                byte saved = frame[index];
                for (int value = 0; value < 256; value++) {
                    frame[index] = (byte)value;
                    checkFrame(frame, value == 2 || value == 255);
                }
                frame[index] = saved;
            }
        }
        for (int size = 0; size < 67; size++) checkFrame(new byte[size], true);
    }

    private static int evaluate(int stock, int phone, int stockAge, int phoneAge,
                                int kmh, int min, int max, int flags) {
        int[] sample = {stock,phone,stockAge,phoneAge,kmh,min,max,flags};
        return DLanesBridge.guidance(216,sample,0,0);
    }

    private static void compare(int stock, int phone, int stockAge, int phoneAge,
                                int kmh, int min, int max, int flags) {
        int expected = compareJunction(stock, phone, stockAge, phoneAge, kmh, min, max, flags);
        int result = evaluate(stock, phone, stockAge, phoneAge, kmh, min, max, flags);
        if (result != expected)
            throw new AssertionError(Arrays.toString(new int[]{stock, phone, stockAge, phoneAge,
                    kmh, min, max, flags, result, expected}));
        samples++;
    }

    public static void main(String[] args) throws Exception {
        HostLaneLibrary library = new HostLaneLibrary(args[0]);
        library.enable(true);
        int[] sample = {30,39,10,3500,0,-120,80,13};
        int[] saved = sample.clone();
        if (DLanesBridge.guidance(216,sample,0,0)!=2 || !Arrays.equals(saved,sample)
                || DLanesBridge.guidance(216,new int[7],0,0)!=-1
                || DLanesBridge.guidance(216,new int[9],0,0)!=-1
                || DLanesBridge.guidance(216,sample,1,0)!=-1)
            throw new AssertionError("read-only junction assessment");
        Random rng = new Random(1020001L);
        shapes(rng);
        stockBranch();
        for (int flags = 0; flags < 64; flags++)
            for (int age : new int[]{0,249,250,251,2499,2500,2501,9999,10000,10001,600000})
                for (int kmh : new int[]{-1,0,1,36,144,255})
                    for (int d : new int[]{-160,-140,-139,-138,-121,-120,-71,-70,-51,-50,-49,0,9,49,50,51,70,71,100,999,1000}) {
                        compare(180, 180 + d, 0, age, kmh, -120, 80, flags);
                        compare(180, 180 + d, age, 0, kmh, -15, 25, flags);
                    }
        for (int i = 0; i < 100000; i++) {
            int stock = 1 + rng.nextInt(2500);
            compare(stock, stock - 150 + rng.nextInt(500), rng.nextInt(3000), rng.nextInt(11000),
                    rng.nextInt(205) - 1, -rng.nextInt(251), rng.nextInt(251),
                    rng.nextInt(64) | (rng.nextInt(512) << 8));
        }
        for (int odd : new int[]{Integer.MIN_VALUE, -1, 0, 1, 10000001, Integer.MAX_VALUE}) {
            compare(odd, 40, 1, 0, 0, -250, 250, 63);
            compare(30, odd, 1, 0, 0, -250, 250, 63);
            compare(30, 40, odd, 0, 0, -250, 250, 63);
            compare(30, 40, 1, odd, 0, -250, 250, 63);
            compare(30, 40, 1, 1, odd, -250, 250, 63);
            compare(30, 40, 1, 0, 0, odd, 250, 63);
            compare(30, 40, 1, 0, 0, -250, odd, 63);
            compare(30, 40, 1, 0, 0, -250, 250, odd);
        }
        library.expect(true);
        library.enable(false);
        if (evaluate(30, 39, 0, 60000, 0, -120, 80, 13) != DLanesProbe.UNRELIABLE)
            throw new AssertionError("no estimate without DLanes");
        byte[] frame = new byte[81];
        frame[0] = (byte) 0xf1; frame[1] = frame[3] = frame[19] = 1;
        if (DLanesBridge.stockDirections(frame) != 0 || DLanesProbe.renderJunction(frame, 5) != null)
            throw new AssertionError("no recolour without DLanes");
        library.expect(false);
        System.out.println("JNI vs Java geometry=" + geometries + " distance=" + samples);
    }
}
