package kr.danpung;

/** Pure AA callback decoder checks. No old suite, Android, native or vehicle execution. */
public final class HostLegacyLanesTest {
    static int checks, failures;
    static void check(String id, boolean okay) {
        checks++;
        if (!okay) failures++;
        System.out.println((okay ? "PASS " : "FAIL ") + id);
    }
    static void invalid(String id, String input, int reason) {
        DanpungLegacyLanes.Result result = DanpungLegacyLanes.parse(input);
        check(id, !result.valid && !result.present && result.status == DanpungLegacyLanes.INVALID
                && result.reason == reason && result.laneCount == 0 && result.directionCount == 0
                && result.preferredLanes == 0 && result.recommendedDirections == 0
                && result.ambiguousLanes == 0 && result.frame() == null);
    }
    static void empty(String id, String input) {
        DanpungLegacyLanes.Result result = DanpungLegacyLanes.parse(input);
        byte[] frame = result.frame();
        boolean zero = frame != null && frame.length == 81 && (frame[0] & 255) == 0xf1;
        for (int i = 1; frame != null && i < frame.length; i++) zero &= frame[i] == 0;
        check(id, result.valid && !result.present && result.status == DanpungLegacyLanes.EMPTY
                && result.reason == 0 && result.laneCount == 0 && zero);
    }
    public static void main(String[] args) {
        empty("native-empty-string", "");
        empty("explicit-zero-count", "00");
        invalid("null-is-unavailable-not-clear", null, DanpungLegacyLanes.NULL_INPUT);
        invalid("odd-one-character", "0", DanpungLegacyLanes.LENGTH);
        invalid("odd-truncated", "010201070", DanpungLegacyLanes.LENGTH);
        invalid("even-truncated", "01020107", DanpungLegacyLanes.LENGTH);
        invalid("trailing-bytes", "010201000000", DanpungLegacyLanes.LENGTH);
        invalid("zero-with-tail", "0000", DanpungLegacyLanes.LENGTH);
        invalid("unknown-count-nine", "09", DanpungLegacyLanes.COUNT);
        invalid("uppercase-hex-count-ten", "0A", DanpungLegacyLanes.COUNT);
        invalid("lowercase-hex-count-ten", "0a", DanpungLegacyLanes.COUNT);
        invalid("bad-count-hex", "0g", DanpungLegacyLanes.HEX);
        invalid("bad-lane-status-hex", "010g010000", DanpungLegacyLanes.HEX);
        invalid("bad-arrow-hex", "0102010g00", DanpungLegacyLanes.HEX);
        invalid("unknown-lane-status-zero", "0100010000", DanpungLegacyLanes.LANE_STATUS);
        invalid("unknown-lane-status-three", "0103010000", DanpungLegacyLanes.LANE_STATUS);
        invalid("unknown-arrow-nine", "0102090000", DanpungLegacyLanes.ARROW);
        invalid("all-padding-no-direction", "0102000000", DanpungLegacyLanes.NO_DIRECTION);
        invalid("interior-padding", "0102010002", DanpungLegacyLanes.HOLE);
        invalid("leading-padding", "0102000100", DanpungLegacyLanes.HOLE);
        invalid("leading-whitespace", " 102010000", DanpungLegacyLanes.HEX);
        invalid("unicode-digit", "０102010000", DanpungLegacyLanes.HEX);
        StringBuilder oversized = new StringBuilder();
        for (int i = 0; i < 1000; i++) oversized.append('0');
        invalid("bounded-oversize", oversized.toString(), DanpungLegacyLanes.LENGTH);
        for (int arrow = 1; arrow <= 8; arrow++) {
            DanpungLegacyLanes.Result result = DanpungLegacyLanes.parse("01020" + arrow + "0000");
            byte[] frame = result.frame();
            check("single-preferred-arrow-remains-neutral-" + arrow, result.valid && result.present
                    && result.laneCount == 1 && result.directionCount == 1
                    && result.preferredLanes == 1 && result.recommendedDirections == 0
                    && result.ambiguousLanes == 1 && frame[3] == 1 && frame[19] == arrow
                    && frame[20] == 0 && frame[21] == 0 && frame[2] == 0);
        }
        DanpungLegacyLanes.Result lostRightUturn = DanpungLegacyLanes.parse("0102010000");
        check("actual-native-dropped-recommended-Uturn-cannot-recommend-straight",
                lostRightUturn.valid && lostRightUturn.frame()[3] == 1 && lostRightUturn.frame()[19] == 1
                && lostRightUturn.preferredLanes == 1 && lostRightUturn.ambiguousLanes == 1
                && lostRightUturn.recommendedDirections == 0);
        DanpungLegacyLanes.Result neutral = DanpungLegacyLanes.parse("0101010700");
        byte[] f = neutral.frame();
        check("neutral-two-directions-preserved", neutral.valid && neutral.directionCount == 2
                && neutral.preferredLanes == 0 && neutral.recommendedDirections == 0
                && neutral.ambiguousLanes == 0 && f[3] == 5 && f[19] == 9 && f[20] == 12);
        DanpungLegacyLanes.Result ambiguous = DanpungLegacyLanes.parse("0102010700");
        f = ambiguous.frame();
        check("preferred-two-directions-remain-neutral", ambiguous.valid && ambiguous.directionCount == 2
                && ambiguous.preferredLanes == 1 && ambiguous.recommendedDirections == 0
                && ambiguous.ambiguousLanes == 1 && f[3] == 5 && f[19] == 9 && f[20] == 12);
        DanpungLegacyLanes.Result three = DanpungLegacyLanes.parse("0102010705");
        f = three.frame();
        check("preferred-three-directions-remain-neutral", three.valid && three.directionCount == 3
                && three.ambiguousLanes == 1 && three.recommendedDirections == 0
                && f[3] == 0x15 && f[19] == 0x25 && f[20] == 0x27 && f[21] == 0x38);
        invalid("legacy rejects unsupported triplet", "0102010708", DanpungLegacyLanes.ENCODING);
        invalid("legacy rejects opposite neutral directions", "0102070300", DanpungLegacyLanes.ENCODING);
        DanpungLegacyLanes.Result mixed = DanpungLegacyLanes.parse("030201000001070800020508");
        // Correct exact-count layout is built below; a malformed prefix must not publish partial data.
        check("count-three-with-short-payload-rejected", !mixed.valid && mixed.frame() == null);
        StringBuilder maximum = new StringBuilder("08");
        for (int i = 0; i < 8; i++) maximum.append(i % 2 == 0 ? "02010000" : "01070500");
        DanpungLegacyLanes.Result eight = DanpungLegacyLanes.parse(maximum.toString());
        f = eight.frame();
        check("maximum-eight-lanes", eight.valid && eight.laneCount == 8 && eight.directionCount == 12
                && eight.preferredLanes == 4 && eight.recommendedDirections == 0 && eight.ambiguousLanes == 4
                && f.length == 81 && f[1] == 8 && f[10] == 5 && f[40] == 14 && f[41] == 10);
        boolean unused = true;
        for (int i = 11; i < 19; i++) unused &= f[i] == 0;
        for (int i = 43; i < f.length; i++) unused &= f[i] == 0;
        check("unused-frame-slots-zero", unused);
        f[1] = 0; f[19] = 8;
        check("frame-return-is-defensive-copy", eight.frame()[1] == 8 && eight.frame()[19] == 1);
        byte[] again = eight.frame();
        check("no-cross-result-state", DanpungLegacyLanes.parse("").frame()[1] == 0
                && eight.frame()[1] == 8 && again[1] == 8);
        String badLast = maximum.substring(0, maximum.length() - 2) + "09";
        invalid("invalid-last-lane-never-partial", badLast, DanpungLegacyLanes.ARROW);
        System.out.println("HostLegacyLanesTest checks=" + checks + " failures=" + failures);
        if (failures != 0) System.exit(1);
    }
}
