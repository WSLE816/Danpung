// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.dnative;

import java.util.Arrays;
import java.util.Random;

/** Exercise the real library and the module-off codec on exactly the same samples. */
public final class HostJunctionTest {
    private static int geometries, samples;
    private static final int[][] SHAPES = {
        {1,0,0}, {2,0,0}, {3,0,0}, {4,0,0}, {5,0,0}, {6,0,0}, {7,0,0}, {8,0,0},
        {9,12,0}, {9,13,0}, {16,18,0}, {16,19,0}, {14,10,0}, {15,10,0},
        {42,44,45}, {37,39,56}, {47,49,53},
    };

    private static void checkFrame(byte[] layout, boolean render) {
        byte[] original = layout.clone();
        int mask = DLanesCodec.stockDirections(layout);
        if (DLanesBridge.stockDirections(layout) != mask) throw new AssertionError("mask " + geometries);
        if (render) for (int choice = 1; choice <= 5; choice++) {
            byte[] expected = new byte[layout.length];
            if (!DLanesCodec.renderJunction(layout, choice, expected)) expected = null;
            byte[] out = DLanesBridge.renderJunction(layout, choice);
            if (!Arrays.equals(expected, out) || out == layout)
                throw new AssertionError("frame " + geometries + "/" + choice);
        }
        if (!Arrays.equals(layout, original)) throw new AssertionError("modified input");
        geometries++;
    }

    private static void shapes(Random rng) {
        if (DLanesBridge.stockDirections(null) != 0 || DLanesBridge.renderJunction(null, 1) != null)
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

    private static void compare(int stock, int phone, int stockAge, int phoneAge,
                                int kmh, int min, int max, int flags) {
        int fallback = DLanesCodec.compareJunction(stock, phone, stockAge, phoneAge, kmh, min, max, flags);
        int result = DLanesBridge.compareJunction(stock, phone, stockAge, phoneAge, kmh, min, max, flags);
        if (result != fallback)
            throw new AssertionError(Arrays.toString(new int[]{stock, phone, stockAge, phoneAge,
                    kmh, min, max, flags, result, fallback}));
        samples++;
    }

    public static void main(String[] args) throws Exception {
        HostLaneLibrary library = new HostLaneLibrary(args[0]);
        library.enable(true);
        Random rng = new Random(1020001L);
        shapes(rng);
        for (int flags = 0; flags < 32; flags++)
            for (int age : new int[]{0,249,250,251,2499,2500,2501,9999,10000,10001,600000})
                for (int kmh : new int[]{-1,0,1,36,144,255})
                    for (int d : new int[]{-71,-70,-51,-50,-49,0,9,49,50,51,70,71,100,999,1000}) {
                        compare(120, 120 + d, 0, age, kmh, -120, 80, flags);
                        compare(120, 120 + d, age, 0, kmh, -15, 25, flags);
                    }
        for (int i = 0; i < 100000; i++) {
            int stock = 1 + rng.nextInt(2500);
            compare(stock, stock - 150 + rng.nextInt(500), rng.nextInt(3000), rng.nextInt(11000),
                    rng.nextInt(205) - 1, -rng.nextInt(251), rng.nextInt(251),
                    rng.nextInt(32) | (rng.nextInt(512) << 8));
        }
        for (int odd : new int[]{Integer.MIN_VALUE, -1, 0, 1, 10000001, Integer.MAX_VALUE}) {
            compare(odd, 40, 1, 0, 0, -250, 250, 31);
            compare(30, odd, 1, 0, 0, -250, 250, 31);
            compare(30, 40, odd, 0, 0, -250, 250, 31);
            compare(30, 40, 1, odd, 0, -250, 250, 31);
            compare(30, 40, 1, 1, odd, -250, 250, 31);
            compare(30, 40, 1, 0, 0, odd, 250, 31);
            compare(30, 40, 1, 0, 0, -250, odd, 31);
            compare(30, 40, 1, 0, 0, -250, 250, odd);
        }
        library.expect(true);
        library.enable(false);
        if (DLanesBridge.compareJunction(30, 39, 0, 60000, 0, -120, 80, 13) != DLanesBridge.TURN)
            throw new AssertionError("module-off stationary turn");
        library.expect(false);
        System.out.println("JNI vs Java geometry=" + geometries + " distance=" + samples);
    }
}
