// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import kr.danpung.dnative.DLanesProbe;

import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Random;
import kr.danpung.dnative.DLanesBridge;
import kr.danpung.dnative.HostLaneLibrary;

/** The expected bytes are a replay of the pre-port r0 selector (12d08d0b). */
public final class HostCpJunctionTest {
    private static final String EXPECTED = "390400 95caa8c7dc2b8f3ac6b582160888aaee1be5a70bc6b0c667e2b66425d2bcd73b";
    // The fixed pre-port Java reference is test-only.
    private static final class Original {
        /** Danpung's own guard (C): no new picture below this distance, where the phone may link the next lanes already. */
        static final int MIN_START_M = 30;
        /** hudjv ev: DiPO 1..6 (src=cp). */
        static final int EV_SEND = 1, EV_CLEAR = 2, EV_SESSION = 3, EV_KEEP = 4, EV_FAIL = 5, EV_NONE = 6;
        /** hudjv why for a clear (ev 2): */
        static final int W_MOVED = 1, W_STATE = 2, W_BLANK = 3, W_RESET = 4, W_SESSION = 5, W_CHANGED = 6, W_NOMANEUVER = 7;
        /** hudjv why for no picture (ev 6, also the why of select()): */
        static final int W_TYPE = 10, W_DISTANCE = 11, W_NOLANES = 12, W_LINK = 13, W_SHAPE = 14, W_RECOMMEND = 15,
                W_TEMPLATE = 16, W_BOTH = 17;
        static final int SIDE_NONE = 0, SIDE_LEFT = 1, SIDE_RIGHT = 2;
        static final int MODE_NONE = 0, MODE_EXIT = 1, MODE_PAST = 2;
        /** select() result slots. */
        static final int R_A = 0, R_B = 1, R_SIDE = 2, R_MODE = 3, R_EXIT = 4, R_WHY = 5;

        // 차로 및 회전 형상별 계기판 표시 쌍.
        /** 우측 진출로 하나, 전체 세 차로 이상에 대응하는 표시 쌍. */
        static final int[] RIGHT_ONE = {10193, 10194};
        /** 현재와 다음 회전이 모두 우측 진출인 경우의 표시 쌍. */
        static final int[] RIGHT_ONE_NEXT = {10168, 10170};
        /** 우측 진출로 하나가 있는 두 차로 도로의 표시 쌍. */
        static final int[] RIGHT_ONE_TWO = {10046, 10047};
        /** 우측 진출로 둘과 전체 네 차로 이상에 대응하는 표시 쌍. */
        static final int[] RIGHT_TWO = {10320, 10322};
        /** 좌측 진출로 하나와 전체 세 차로 이상에 대응하는 표시 쌍. */
        static final int[] LEFT_ONE = {10016, 10018};
        /** 우측 진출로 옆을 직진하는 경우의 차로 수별 표시 쌍. */
        static final int[] PAST_RIGHT_ONE = {10193, 10195}, PAST_RIGHT_ONE_TWO = {10046, 10048}, PAST_RIGHT_TWO = {10320, 10323};
        /** 좌측 진출로 옆을 직진하는 경우의 차로 수별 표시 쌍. */
        static final int[] PAST_LEFT_ONE = {10016, 10017}, PAST_LEFT_ONE_TWO = {10001, 10002};

        private static boolean junctionType(int type) {
            return type == 8 || type == 13 || type == 14 || type == 22 || type == 23 || type == 51
                    || type == 52 || type == 53;
        }

        // Pre-port oracle. One nibble per lane, low two bits S/R/L, bit 2 recommended.
        // Only a single family of straight or slight/normal turns can describe an exit.
        private static int fallbackLane(int[] set, int at) {
            int status = set[at];
            if ((status & (DanpungLane.CP_INFO | DanpungLane.CP_INVALID)) != DanpungLane.CP_INFO) return 0;
            int cls = 0, highlights = 0;
            for (int i = 1; i <= 3; i++) {
                int angle = set[at + i], c = angle & 255;
                highlights |= angle;
                if (c == 0) continue;
                int k = c == 1 ? 1 : c == 2 || c == 3 ? 2 : c == 7 || c == 8 ? 3 : 0;
                if (k == 0 || cls != 0 && cls != k) return 0;
                cls = k;
            }
            return cls | (((status >>> 8) & 255) == 3 && (highlights & DanpungLane.ARROW_HIGHLIGHT) != 0 ? 4 : 0);
        }

        private static int fallbackShape(int rows, int n, boolean right, boolean exit) {
            int e = 0;
            for (; e < n; e++) {
                int index = right ? n - 1 - e : e;
                if (((rows >>> (4 * index)) & 3) != (right ? 2 : 3)) break;
            }
            if (e < 1 || e > 2 || n <= e) return -W_SHAPE;
            boolean matched = false;
            for (int i = 0; i < n; i++) {
                int lane = rows >>> (4 * i);
                boolean edge = right ? i >= n - e : i < e;
                if (!edge && (lane & 3) != 1) return -W_SHAPE;
                if ((lane & 4) != 0) {
                    if (edge != exit) return -W_RECOMMEND;
                    matched = true;
                }
            }
            return matched ? e : -W_RECOMMEND;
        }

        // Four signed bytes, left exit, past left, right exit, past right.
        // Zero is reserved for incomplete geometry and cannot be a real score.
        static int exitScores(int[] set) {
            if (set == null || set.length < 2) return 0;
            int n = set[0];
            if (n < 1 || n > DanpungLane.MAX_LANES || set.length < 2 + 4 * n) return 0;
            int rows = 0;
            for (int i = 0; i < n; i++) rows |= fallbackLane(set, 2 + 4 * i) << (4 * i);
            return (fallbackShape(rows, n, false, true) & 255)
                    | ((fallbackShape(rows, n, false, false) & 255) << 8)
                    | ((fallbackShape(rows, n, true, true) & 255) << 16)
                    | (fallbackShape(rows, n, true, false) << 24);
        }

        /** 단순 진출 형상에 맞는 표시 쌍을 반환한다. 대응하는 형상이 없으면 null을 반환한다. */
        static int[] template(int mode, int side, int e, int n, boolean nextRightExit) {
            if (mode == MODE_EXIT && side == SIDE_RIGHT) {
                if (e == 1) return n == 2 ? RIGHT_ONE_TWO : nextRightExit ? RIGHT_ONE_NEXT : RIGHT_ONE;
                return n >= 4 ? RIGHT_TWO : null;
            }
            if (mode == MODE_EXIT && side == SIDE_LEFT) return e == 1 && n >= 3 ? LEFT_ONE : null;
            if (mode == MODE_PAST && side == SIDE_RIGHT) {
                if (e == 1) return n == 2 ? PAST_RIGHT_ONE_TWO : PAST_RIGHT_ONE;
                return n >= 4 ? PAST_RIGHT_TWO : null;
            }
            if (mode == MODE_PAST && side == SIDE_LEFT) return e == 1 ? (n == 2 ? PAST_LEFT_ONE_TWO : PAST_LEFT_ONE) : null;
            return null;
        }

        private static int[] result(int[] picture, int side, int mode, int e, int why) {
            return picture == null ? new int[] {-1, -1, side, mode, Math.max(e, 0), why}
                    : new int[] {picture[0], picture[1], side, mode, e, 0};
        }

        private static int[] attempt(int scores, int n, int side, int mode, boolean nextRightExit) {
            int shift = (side == SIDE_RIGHT ? 16 : 0) + (mode == MODE_PAST ? 8 : 0);
            int e = (byte)(scores >>> shift);
            if (e < 0) return result(null, side, mode, 0, -e);
            int[] picture = template(mode, side, e, n, nextRightExit);
            return result(picture, side, mode, e, picture == null ? W_TEMPLATE : 0);
        }

        /** 다음 회전도 우측 진출 형상으로 분류되는지 확인한다. 일반 OffRamp(8)는 정규화된 우측 각도(+1)가 확인될 때만 인정한다. */
        static boolean rightExit(int type, int nextAngleSign) {
            if (type == 23 || type == 53) return nextAngleSign != -1 && nextAngleSign != DanpungCpStandard.ANGLE_INVALID;
            return type == 8 && nextAngleSign == 1;
        }

        static boolean rightExit(int type) {
            return rightExit(type, 0);
        }

        /**
         * {A, B, side, mode, exit lanes, why}; A = -1 when there is no picture (why > 0). set = {n, index, 4n words of
         * DanpungLane.cpLane rows} (DanpungCpLaneSet.shownSet) or null. nextType -1 when unknown.
         */
        static int[] select(int type, int nextType, int[] set) {
            return select(type, 0, nextType, 0, set);
        }

        static int[] select(int type, int nextType, int nextAngleSign, int[] set) {
            return select(type, 0, nextType, nextAngleSign, set);
        }

        static int[] select(int type, int curAngleSign, int nextType, int nextAngleSign, int[] set) {
            int scores = junctionType(type) && curAngleSign != DanpungCpStandard.ANGLE_INVALID ? exitScores(set) : 0;
            return select(type, curAngleSign, nextType, nextAngleSign, set, scores);
        }

        /** No file access, native loading or other locks inside STATE. */
        private static int[] select(int type, int curAngleSign, int nextType, int nextAngleSign, int[] set, int scores) {
            if (!junctionType(type)) return result(null, SIDE_NONE, MODE_NONE, 0, W_TYPE);
            if (curAngleSign == DanpungCpStandard.ANGLE_INVALID) return result(null, SIDE_NONE, MODE_NONE, 0, W_SHAPE);
            if (scores == 0) return result(null, SIDE_NONE, MODE_NONE, 0, W_NOLANES);
            int n = set[0];
            boolean next = rightExit(nextType, nextAngleSign);
            switch (type) {
                case 22: case 52: // HighwayOffRampLeft, ChangeHighwayLeft (iAP2 maneuver types)
                    if (curAngleSign == 1) return result(null, SIDE_NONE, MODE_NONE, 0, W_SHAPE);
                    return attempt(scores, n, SIDE_LEFT, MODE_EXIT, next);
                case 23: case 53: // HighwayOffRampRight, ChangeHighwayRight
                    if (curAngleSign == -1) return result(null, SIDE_NONE, MODE_NONE, 0, W_SHAPE);
                    return attempt(scores, n, SIDE_RIGHT, MODE_EXIT, next);
                case 13: { // KeepLeft: a left exit, or straight on past a right exit
                    int[] r = attempt(scores, n, SIDE_LEFT, MODE_EXIT, next);
                    return r[R_A] >= 0 ? r : attempt(scores, n, SIDE_RIGHT, MODE_PAST, next);
                }
                case 14: { // KeepRight: a right exit, or straight on past a left exit
                    int[] r = attempt(scores, n, SIDE_RIGHT, MODE_EXIT, next);
                    return r[R_A] >= 0 ? r : attempt(scores, n, SIDE_LEFT, MODE_PAST, next);
                }
                default: { // 8 OffRamp, 51 ChangeHighway: respect explicit exit angle sign first; else infer from lanes
                    if (curAngleSign == 1) return attempt(scores, n, SIDE_RIGHT, MODE_EXIT, next);
                    if (curAngleSign == -1) return attempt(scores, n, SIDE_LEFT, MODE_EXIT, next);
                    int[] left = attempt(scores, n, SIDE_LEFT, MODE_EXIT, next);
                    int[] right = attempt(scores, n, SIDE_RIGHT, MODE_EXIT, next);
                    if (left[R_A] >= 0 && right[R_A] >= 0) return result(null, SIDE_NONE, MODE_EXIT, 0, W_BOTH);
                    return left[R_A] >= 0 ? left : right[R_A] >= 0 ? right : right[R_WHY] <= left[R_WHY] ? right : left;
                }
            }
        }

    }
    private static boolean compareOriginal;
    private final MessageDigest hash = MessageDigest.getInstance("SHA-256");
    private final byte[] sample = new byte[24];
    private int count;
    private static final int INFO = 0x10000, REC = 0x10300;
    private static final int[] TYPES = {8, 13, 14, 22, 23, 51, 52, 53, 0, 20, 255};
    private HostCpJunctionTest() throws Exception {}

    private void accept(int type, int sign, int next, int after, int[] set) {
        int[] result = compareOriginal ? Original.select(type, sign, next, after, set)
                : JunctionProbe.select(type, sign, next, after, set);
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
        int[] valid = {2, 7, INFO, 1, 0, 0, REC, 0x103, 0, 0};
        if (JunctionProbe.select(23, -1, valid)[0] != -1)
            throw new AssertionError("no synthetic exit while disabled");
        compareOriginal = true;
        String reference = new HostCpJunctionTest().replay();
        if (!EXPECTED.equals(reference)) throw new AssertionError("Java " + reference);
        library.expect(false);
        compareOriginal = false;
        library.enable(true);
        if (DLanesBridge.cpJunction(new int[22], valid) || DLanesBridge.cpJunction(new int[24], valid)
                || DLanesBridge.cpJunction(null, valid) || DLanesBridge.cpJunction(valid, valid))
            throw new AssertionError("bad request shape");
        int[] invalid = new int[23];
        invalid[0] = -1;
        if (DLanesBridge.cpJunction(invalid, valid) || invalid[0] != -1)
            throw new AssertionError("invalid operation mutated the request");
        if (DLanesProbe.cpExitScores(valid) != 0xf101f2f2) throw new AssertionError("signed JNI scores");
        String result = new HostCpJunctionTest().replay();
        library.expect(true);
        if (!reference.equals(result)) throw new AssertionError("JNI " + result);
        for (int wrong : new int[]{-1, 0, 9, 0x40000001, Integer.MAX_VALUE}) {
            int[] set = {wrong, 7, INFO, 1, 0, 0};
            if (JunctionProbe.select(23, -1, set)[5] != JunctionProbe.W_NOLANES)
                throw new AssertionError("oversized set " + wrong);
        }
        System.out.println(result);
    }
}
