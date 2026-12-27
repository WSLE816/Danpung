// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import java.util.Arrays;
import kr.danpung.dnative.DAaBridge;

/** Real JNI, the usual COMMIT hook and an independent set of shape expectations. */
public final class HostNavShapeTest {
    private static final int STATE = DanpungNav.STATE_KIND, POSITION = DanpungNav.POSITION_KIND;
    private static int checks;
    private static long last;

    private static void expect(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
        checks++;
    }

    private static DanpungNav.Diagnostics deliver(int kind, byte[] data) {
        DanpungNav.endAll();
        Object receiver = new Object();
        int accepted = NavigationMessageTest.deliver(receiver, kind, data);
        DanpungNav.Diagnostics d = DanpungNav.diagnostics(receiver);
        expect(d != null && d.kind == kind && d.parseStatus == accepted
                && d.length == data.length && d.sequence > last, "message identity");
        last = d.sequence;
        return d;
    }

    private static void compare(int kind, byte[] data) {
        int[] w = DAaBridge.navShape(kind, data);
        DanpungNav.Diagnostics d = deliver(kind, data);
        expect(w != null && w.length >= 12, "JNI result");
        int[] observed = {d.scanStatus, d.failureLevel, d.wireFields, d.stepFields, d.unknownFields,
                d.destinationFields, d.unknownOverflow ? 1 : 0, d.directions, d.shapes, d.recommendations,
                d.stepCount, d.tagCount};
        expect(Arrays.equals(Arrays.copyOf(w, 12), observed), "native / Java counters");
        int index = 12;
        for (int i = 0; i < d.stepCount; i++) expect(w[index++] == d.laneFields(i), "step");
        for (int i = 0; i < d.tagCount; i++) {
            expect(w[index++] == d.tagLevel(i) && w[index++] == d.tagNumber(i)
                    && w[index++] == d.tagWire(i) && w[index++] == d.tagRepeats(i), "unknown");
        }
        expect(w.length == index, "no trailing data");
    }

    private static void positions() {
        // All combinations of up to three short top-level fields, including
        // duplicate semantic fields and lengths off by one in either direction.
        for (int size : new int[]{0, 1, 2, 3, 39, 40, 41, 61, 62, 63, 124, 125, 126, 127, 128}) {
            for (int pattern = 0; pattern < 27; pattern++) {
                NavigationMessageTest.Wire wire = new NavigationMessageTest.Wire();
                int n = pattern;
                for (int i = 0; i < 3; ++i) {
                    wire.message(1 + n % 3, new byte[size]); n /= 3;
                    byte[] bytes = wire.bytes();
                    compare(POSITION, bytes);
                    compare(POSITION, Arrays.copyOf(bytes, bytes.length - 1));
                    compare(POSITION, Arrays.copyOf(bytes, bytes.length + 1));
                }
            }
        }
        // Valid opaque envelope, malformed semantic distance.
        DanpungNav.Diagnostics d = deliver(POSITION, new byte[]{10, 1, 0});
        expect(d.scanStatus == DanpungNav.DIAG_COMPLETE && d.parseStatus == DanpungNav.REJECTED,
                "envelope success cannot authorize a position");
    }

    private static void withoutShapeCounter(byte[] bytes, int expected) {
        DanpungNav.endAll();
        Object receiver = new Object();
        int crc = NavigationMessageTest.crc(bytes);
        StringBuilder hex = new StringBuilder();
        for (byte b : bytes) hex.append(Character.forDigit((b >>> 4) & 15, 16)).append(Character.forDigit(b & 15, 16));
        expect(DanpungNav.accept(receiver, "", STATE, DanpungNav.BEGIN, bytes.length, crc, 100) == DanpungNav.CONTROL,
                "transport loaded");
        expect(DanpungNav.accept(receiver, hex.toString(), STATE, DanpungNav.CHUNK, 0, crc, 101) == DanpungNav.CONTROL,
                "chunk accepted without shape counter");
        expect(DanpungNav.accept(receiver, "", STATE, DanpungNav.COMMIT, bytes.length, crc, 102) == expected,
                "semantic result is independent of the optional counter");
        DanpungNav.Diagnostics d = DanpungNav.diagnostics(receiver);
        expect(d != null && d.kind == STATE && d.length == bytes.length && d.sequence > last
                && d.parseStatus == expected && d.scanStatus == DanpungNav.DIAG_UNAVAILABLE,
                "complete transport retains message identity without a shape counter");
        last = d.sequence;
    }

    public static void main(String[] args) {
        byte[] state = NavigationMessageTest.state(NavigationMessageTest.step(8, "fixture"));
        // The mandatory transport now handles BEGIN itself. No message has been committed yet.
        Object receiver = new Object();
        expect(DanpungNav.accept(receiver, "", STATE, DanpungNav.BEGIN, state.length,
                NavigationMessageTest.crc(state), 100) == DanpungNav.REJECTED, "missing transport rejects BEGIN");
        expect(NavigationMessageTest.deliver(receiver, STATE, state) == DanpungNav.REJECTED
                && DanpungNav.diagnostics(receiver) == null && DanpungNav.snapshot(receiver, 101) == null,
                "no fabricated diagnostic or guidance without the native receiver");
        expect(DAaBridge.navShape(STATE, state) == null, "no counters before load");
        System.load(args[0]);
        withoutShapeCounter(state, DanpungNav.STATE);
        withoutShapeCounter(new byte[]{10, 4, 0}, DanpungNav.REJECTED);
        expect(DAaBridge.nativeNavigation(123, state) == null
                && DAaBridge.nativeNavigation(STATE, null) == null
                && DAaBridge.nativeNavigation(STATE, new byte[16385]) == null,
                "semantic bounds");
        expect(DAaBridge.navShape(123, state) == null, "bad kind");
        expect(DAaBridge.navShape(STATE, null) == null, "null");
        expect(DAaBridge.navShape(STATE, new byte[16385]) == null, "too large");
        compare(STATE, state);
        compare(STATE, new byte[0]);
        compare(STATE, new byte[]{10, 8, 26, 6, 10, 4, 8, 5, 16, 1, 18, 2, 8, 26});
        compare(STATE, new byte[]{40, 5, 40, 8, 42, 0, 10, 2, 40, 7});
        positions();
        for (int length : new int[]{0, 1, 1023, 1024, 1025, 16383, 16384}) {
            byte[] body = new byte[length];
            for (int i = 0; i < length; i += 2) body[i] = 32;
            compare(STATE, body);
            compare(POSITION, body);
        }
        NavigationMessageTest.Wire wire = new NavigationMessageTest.Wire();
        for (int j = 0; j < 33; j++) wire.integer(99 + j, j);
        wire.integer(99, 8);
        DanpungNav.Diagnostics many = deliver(STATE, wire.bytes());
        expect(many.unknownOverflow && many.tagCount == 32 && many.tagRepeats(0) == 2
                && many.unknownFields == 34, "distinct tag bound");
        wire = new NavigationMessageTest.Wire();
        for (int j = 0; j < 65; j++) wire.message(1, new byte[0]);
        many = deliver(STATE, wire.bytes());
        expect(many.stepCount == 64 && many.stepFields == 65 && many.scanStatus == DanpungNav.DIAG_LIMIT,
                "count the tag that hit the step limit");
        System.out.println(checks + " AA shape checks passed");
    }
}
