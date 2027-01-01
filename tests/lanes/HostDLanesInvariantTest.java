package kr.danpung;

import kr.danpung.dnative.DLanesProbe;

import android.os.SystemProperties;
import android.util.Log;
import java.util.Arrays;
import kr.danpung.dnative.DLanesBridge;

/** 1~3방향 순열 × 각 방향의 세 색 × 9힌트 × 단일·좌측·내부·우측 위치. */
public final class HostDLanesInvariantTest {
    private static final byte[] FRAME = new byte[81];
    private static final byte[] COMPARE = new byte[81];
    private static final byte[] RECOLOURED = new byte[81];
    private static final int[][] POSITIONS = {{0,1}, {0,3}, {1,3}, {2,3}};
    private static final int[][] ATLAS = {
        {1,7,0,0x09,0x0c,0}, {1,8,0,0x09,0x0d,0}, {1,3,0,0x10,0x12,0},
        {1,2,0,0x10,0x13,0}, {7,5,0,0x0e,0x0a,0}, {8,5,0,0x0f,0x0a,0},
        {1,3,4,0x2a,0x2c,0x2d}, {1,7,5,0x25,0x27,0x38}, {1,3,7,0x2f,0x31,0x35}
    };
    private static int cases;

    private static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason + " (case " + cases + ")");
    }

    private static void clear(byte[] frame, int count) {
        Arrays.fill(frame, (byte) 0);
        frame[0] = (byte) 0xf1;
        frame[1] = (byte) count;
    }

    // 표의 원래 방향으로 역조회한다. 생산 코드의 family()/known() 결과를 오라클로 쓰지 않는다.
    private static int direction(int glyph) {
        if (glyph >= 1 && glyph <= 8) return glyph;
        for (int[] row : ATLAS)
            for (int i = 0; i < 3; i++) if (row[3 + i] == glyph) return row[i];
        throw new AssertionError("예상 밖 도형 " + glyph);
    }

    private static int family(int a) {
        if (a == 1) return 1;
        if (a >= 2 && a <= 4) return 2;
        return a == 5 ? 4 : 3;
    }

    private static boolean unmasked(int state) {
        return (state & 3) != 3 || (((state >>> 2) & 3) != 2 && ((state >>> 4) & 3) != 2);
    }

    private static int word(int a, int c) { return a | (c << 4); }

    private static int pack(int size, int w0, int w1, int w2) {
        return size | (w0 << 4) | (w1 << 12) | (w2 << 20);
    }

    private static int[] atlas(int mask) {
        for (int[] row : ATLAS) {
            int dirs = (1 << row[0]) | (1 << row[1]);
            if (row[2] != 0) dirs |= 1 << row[2];
            if (mask == dirs) return row;
        }
        return null;
    }

    private static void checkOutput(int lane, int count, int hint, int families, int cyanCount, int cyanFamily) {
        int state = FRAME[3 + lane] & 255, at = 19 + lane * 3;
        int used = 0, recommended = 0, recommendedFamilies = 0;
        for (int slot = 0; slot < 3; slot++) {
            int code = FRAME[at + slot] & 255, colour = (state >>> (2 * slot)) & 3;
            if (code == 0) {
                check(colour == 0, "빈 슬롯 색상");
                continue;
            }
            check(used++ == slot && colour != 0, "슬롯 색상 및 순서 ③");
            check(FRAME[at + 1] == 0 || code > 8, "복수 슬롯 단독 도형 ①");
            int bit = 1 << family(direction(code));
            check((families & bit) != 0, "입력 가족 보존 ⑥");
            if (colour == 2) {
                recommended++;
                recommendedFamilies |= bit;
            }
        }
        check(used != 0 && state != 0x07 && state != 0x0b && unmasked(state), "기둥 가림 ②");
        check(cyanCount != 1 || recommendedFamilies == cyanFamily, "유일 추천 보존 ⑤");
        check(DLanesProbe.cpFam(FRAME) == recommendedFamilies, "추천 가족 소비");
        Log.LINES.clear();
        DanpungCpInput.frameBytes(FRAME, 1);
        check(Log.LINES.size() == 1 && Log.LINES.get(0).endsWith(" stage=6 lanes=" + count
                + " directions=" + used + " recommended=" + recommended + " gate=1"), "실제 CP 입력 게이트 ④");

        int target = 1 + hint % 4, dim = hint % 3;
        int matches = DLanesProbe.recolourFrame(FRAME, target, dim, true, RECOLOURED);
        boolean hasTarget = false;
        for (int s = 0; s < used; s++) hasTarget |= family(direction(FRAME[at + s] & 255)) == target;
        check(matches == (hasTarget ? 1 : 0), "재도색 일치 차로 수 ⑨");
        int result = RECOLOURED[3 + lane] & 255;
        check(unmasked(result), "재도색 가림 ⑨");
        int expectedState = 0;
        for (int s = 0; s < used; s++) {
            int glyph = FRAME[at + s] & 255;
            int colour = (result >>> (2 * s)) & 3;
            check(RECOLOURED[at + s] == FRAME[at + s] && colour != 0, "재도색 슬롯 보존 ⑨");
            int expected = (state >>> (2 * s)) & 3;
            if (family(direction(glyph)) == target) expected = 2;
            else if (dim == 1 && !hasTarget || dim == 2 && !(hasTarget && s == 0)) expected = 3;
            expectedState |= expected << (2 * s);
        }
        if (!unmasked(expectedState)) expectedState = (expectedState & ~3) | 1;
        check(result == expectedState, "세 슬롯 개별 재도색 ⑨");
    }

    private static void exercise(int size, int w0, int w1, int w2) {
        int[] words = {w0,w1,w2};
        int mask = 0, families = 0, cyan = 0, cyanFamily = 0;
        for (int i = 0; i < size; i++) {
            int a = words[i] & 15, bit = 1 << family(a);
            mask |= 1 << a;
            families |= bit;
            if ((words[i] >>> 4) == 2) { cyan++; cyanFamily |= bit; }
        }
        int packed = pack(size,w0,w1,w2);
        Arrays.sort(words, 0, size);
        int canonical = pack(size, words[0], words[1], words[2]);
        int[] row = atlas(mask);
        boolean neutralAccepted = size == 1 || row != null;
        for (int[] pos : POSITIONS) for (int hint = 0; hint <= 8; hint++) {
            cases++;
            int lane = pos[0], count = pos[1];
            clear(FRAME, count);
            clear(COMPARE, count);
            boolean ok = DLanesProbe.encodeLane(FRAME, lane, count, packed, hint);
            boolean sorted = DLanesProbe.encodeLane(COMPARE, lane, count, canonical, hint);
            check(ok == sorted && Arrays.equals(FRAME, COMPARE), "입력 교환 법칙 ⑦");
            check(DanpungCpLaneSet.boundHint(1, 0, true, hint) == 0
                    && DanpungCpLaneSet.boundHint(1, 1, false, hint) == 0
                    && DanpungCpLaneSet.boundHint(1, 1, true, hint) == hint, "기동 바인딩 격리 ⑧");
            if (ok) checkOutput(lane, count, hint, families, cyan, cyanFamily);
            else {
                check(size >= 2 && cyan != 1 && (families & 12) == 12
                        && (count == 1 || (lane != 0 && lane != count - 1)), "비표시 허용 조건");
                clear(COMPARE, count);
                check(Arrays.equals(FRAME, COMPARE), "거부 시 부분 기록");
            }
            boolean neutral = DLanesProbe.encodeLane(COMPARE, lane, count, packed | (1 << 26), hint);
            check(neutral == neutralAccepted, "레거시 무추론 ⑩");
            if (neutral) {
                int used = row == null ? 1 : row[2] == 0 ? 2 : 3;
                check(COMPARE[3 + lane] == (used == 3 ? 0x15 : used == 2 ? 5 : 1), "레거시 중립색 ⑩");
                for (int i = 0; i < used; i++)
                    check(COMPARE[19 + 3 * lane + i] == (row != null ? row[3 + i] : w0 & 15),
                            "레거시 도형 ⑩");
            }
        }
    }

    private static void vectors() {
        int[] expected = {0,1,1,8,2,7,3,6,4,5,5,0,0,8,2,7,3,7,3,1,1,8,2,7,3,7,3,7,3,0,
                          0,3,3,3,7,7,0,1,1,1,1,6,4,0,3,0,3,1,1,1,1};
        for (int t = -1; t <= expected.length; t++)
            check(DLanesProbe.aaStepHint(t, 3, -1) == (t < 0 || t == expected.length ? 0 : expected[t]),
                    "AA 시맨틱 기동 표");
        clear(FRAME, 1);
        for (int side = 0; side <= 3; side++)
            check(DLanesProbe.aaStepHint(36, side, 90) == 0, "AA 기동 36 힌트 격리");
        check(!DLanesProbe.encodeLane(FRAME,0,1, pack(2,word(7,1),word(3,1),0),0), "단일차로 무힌트 동률");
        check(DLanesProbe.encodeLane(FRAME,0,1,pack(2,word(1,3),word(3,2),0),0)
                && FRAME[3] == 9 && FRAME[19] == 0x10 && FRAME[20] == 0x12, "회색 기둥 보정");
        check(DLanesProbe.encodeLane(FRAME,0,1,pack(2,word(1,3),word(3,1),0),0)
                && FRAME[3] == 1 && FRAME[19] == 3 && FRAME[20] == 0, "회색 기둥과 흰색 가지");
        check(DLanesProbe.encodeLane(FRAME,0,1,pack(3,word(1,1),word(3,1),word(4,2)),0)
                && FRAME[3] == 2 && FRAME[19] == 4 && FRAME[20] == 0, "삼중 도형의 균일색 조건");
        DanpungLegacyLanes.Result bad = DanpungLegacyLanes.parse("0102070300");
        check(!bad.valid && bad.reason == DanpungLegacyLanes.ENCODING, "레거시 반대 방향 거부");
        DanpungLegacyLanes.Result straightUturn = DanpungLegacyLanes.parse("0102010500");
        check(!straightUturn.valid && straightUturn.reason == DanpungLegacyLanes.ENCODING,
                "레거시 직진·유턴 비호환 조합 거부");
        DanpungLegacyLanes.Result dup = DanpungLegacyLanes.parse("0102010100");
        check(dup.valid && dup.recommendedDirections == 0 && dup.frame()[20] == 0, "레거시 중복 방향 중립");
        // 세 번째 슬롯만 기동과 일치할 때 두 번째 슬롯을 같이 강조하지 않는다.
        FRAME[3] = (byte) (0xc0 | 3 | (1 << 2) | (3 << 4));
        FRAME[19] = 0x2f; FRAME[20] = 0x31; FRAME[21] = 0x35;
        check(DLanesProbe.recolourFrame(FRAME, 3, 0, true, RECOLOURED) == 1
                && (RECOLOURED[3] & 255) == (0xc0 | 1 | (1 << 2) | (2 << 4)), "세 번째 슬롯 가림 승격");
        int valid = pack(1, word(1, 1), 0, 0);
        clear(COMPARE, 1);
        for (int badWord : new int[]{0, 1, valid | (1 << 3), valid | (1 << 12), valid | (1 << 28)})
            check(!DLanesProbe.encodeLane(COMPARE, 0, 1, badWord, 0), "예약 비트와 미사용 슬롯 거부");
        check(!DLanesProbe.encodeLane(COMPARE, 0, 1, valid, 9)
                && !DLanesProbe.encodeLane(COMPARE, 1, 1, valid, 0), "힌트·차로 범위");
        // 동적 프레임 하한 19 + laneCount * 3 (43..66 B CP 프레임 포함) 및 18 + laneCount * 3 거부 검증.
        for (int count = 1; count <= 16; count++) {
            int minLen = 19 + count * 3;
            byte[] tooShort = new byte[minLen - 1];
            tooShort[0] = (byte) 0xf1;
            tooShort[1] = (byte) count;
            byte[] snap = tooShort.clone();
            check(!DLanesProbe.encodeLane(tooShort, count - 1, count, valid, 0)
                    && Arrays.equals(tooShort, snap), "하한 미만 거부 count=" + count);
            byte[] exactLen = new byte[minLen];
            exactLen[0] = (byte) 0xf1;
            exactLen[1] = (byte) count;
            check(DLanesProbe.encodeLane(exactLen, count - 1, count, valid, 0)
                    && exactLen[3 + count - 1] == 1 && exactLen[minLen - 3] == 1
                    && exactLen[minLen - 2] == 0 && exactLen[minLen - 1] == 0,
                    "정확한 하한 허용 count=" + count);
        }
        for (int len : new int[]{43, 55, 66}) {
            int count = (len - 19) / 3;
            byte[] cpFrame = new byte[len];
            cpFrame[0] = (byte) 0xf1;
            cpFrame[1] = (byte) count;
            check(DLanesProbe.encodeLane(cpFrame, count - 1, count, pack(2, word(1, 1), word(7, 2), 0), 7)
                    && cpFrame[3 + count - 1] == (1 | (2 << 2))
                    && cpFrame[19 + (count - 1) * 3] == 0x09
                    && cpFrame[19 + (count - 1) * 3 + 1] == 0x0c, "43..66 B 프레임 인코딩 len=" + len);
        }
        // recolourFrame: < 67 거부, > 256 (257/258/512 B) 무제한 허용, 꼬리 바이트 보존 및 src == out 별칭.
        byte[] shortSrc = new byte[66], shortOut = new byte[66];
        shortSrc[0] = (byte) 0xf1; shortSrc[1] = 1; shortSrc[3] = 1; shortSrc[19] = 1;
        Arrays.fill(shortOut, (byte) 0x5a);
        byte[] shortOutBefore = shortOut.clone();
        check(DLanesProbe.recolourFrame(shortSrc, 1, 0, true, shortOut) == -1
                && Arrays.equals(shortOut, shortOutBefore), "66 B 재도색 거부");
        for (int len : new int[]{67, 256, 257, 258, 512}) {
            byte[] bigSrc = new byte[len];
            bigSrc[0] = (byte) 0xf1;
            bigSrc[1] = 2;
            bigSrc[3] = 1; bigSrc[19] = 1;
            bigSrc[4] = 1; bigSrc[22] = 3;
            for (int i = 67; i < len; i++) bigSrc[i] = (byte) ((i * 31 + 7) & 0xff);
            byte[] bigOut = new byte[len];
            check(DLanesProbe.recolourFrame(bigSrc, 1, 1, true, bigOut) == 1
                    && bigOut[3] == 2 && bigOut[4] == 3
                    && bigOut[19] == 1 && bigOut[22] == 3, "대형 프레임 재도색 len=" + len);
            for (int i = 67; i < len; i++)
                check(bigOut[i] == bigSrc[i], "꼬리 바이트 보존 len=" + len);
            // src == out 인플레이스 별칭
            byte[] aliased = bigSrc.clone();
            check(DLanesProbe.recolourFrame(aliased, 1, 1, true, aliased) == 1
                    && Arrays.equals(aliased, bigOut), "src == out 별칭 len=" + len);
            // 실패 시 출력 배열 무변경
            byte[] badSrc = bigSrc.clone();
            badSrc[1] = 0;
            byte[] untouched = new byte[len];
            Arrays.fill(untouched, (byte) 0x77);
            byte[] untouchedBefore = untouched.clone();
            check(DLanesProbe.recolourFrame(badSrc, 1, 1, true, untouched) == -1
                    && Arrays.equals(untouched, untouchedBefore), "무효 차로 수 시 출력 보존 len=" + len);
        }
    }

    public static void main(String[] args) {
        long start = System.nanoTime();
        SystemProperties.set(DanpungLog.KEY, "1");
        DanpungLog.reset();
        vectors();
        for (int a = 1; a <= 8; a++) for (int x = 1; x <= 3; x++) {
            exercise(1, word(a,x), 0, 0);
            for (int b = 1; b <= 8; b++) if (a != b) for (int y = 1; y <= 3; y++) {
                exercise(2, word(a,x), word(b,y), 0);
                for (int c = 1; c <= 8; c++) if (c != a && c != b) for (int z = 1; z <= 3; z++)
                    exercise(3, word(a,x), word(b,y), word(c,z));
            }
        }
        long ms = (System.nanoTime() - start) / 1000000L;
        check(cases == 345600, "전수 집합 크기");
        check(ms < 3000, "전수 시험 3초 예산 (" + ms + " ms)");
        System.out.println("차선 10개 불변식 " + cases + "건 통과 (" + ms + " ms)");
    }
}
