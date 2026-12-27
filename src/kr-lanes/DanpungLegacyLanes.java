package kr.danpung;

/**
 * Strict reader for AA's existing native EV_LANES callback, not a stock-lane fallback.
 * The callback holds a lane-level preferred flag, not per-direction recommendations.
 * Native filtering can discard the recommended direction before this text is made;
 * even a single surviving arrow therefore remains neutral.
 * No main-turn hint, road text, distance, phone identifier or raw input is retained.
 */
public final class DanpungLegacyLanes {
    public static final int EMPTY = 0, VALID = 1, INVALID = 2;
    public static final int NONE = 0, NULL_INPUT = 1, LENGTH = 2, HEX = 3, COUNT = 4;
    public static final int LANE_STATUS = 5, ARROW = 6, HOLE = 7, NO_DIRECTION = 8, ENCODING = 9;
    public static final int MAX_LANES = 8, FRAME_BYTES = 81, MAX_TEXT = 2 + 8 * MAX_LANES;

    public static final class Result {
        public final boolean valid, present;
        public final int status, reason, laneCount, directionCount;
        public final int preferredLanes, recommendedDirections, ambiguousLanes;
        private final byte[] frame;

        private Result(int s, int r, int n, int d, int p, int recommended, int ambiguous, byte[] f) {
            status = s; reason = r; valid = s != INVALID; present = s == VALID;
            laneCount = n; directionCount = d; preferredLanes = p;
            recommendedDirections = recommended; ambiguousLanes = ambiguous;
            frame = f;
        }

        /** A caller cannot mutate a result retained for its current receiver/step. */
        public byte[] frame() { return frame == null ? null : frame.clone(); }
    }

    private DanpungLegacyLanes() { }

    public static Result parse(String text) {
        if (text == null) return invalid(NULL_INPUT);
        if (text.length() > MAX_TEXT) return invalid(LENGTH);
        byte[] frame = new byte[FRAME_BYTES];
        int facts = DanpungPhoneFrame.legacy(text, frame);
        if (facts < 0) return invalid(-facts);
        return new Result(facts == 0 ? EMPTY : VALID, NONE, frame[1], facts & 255, facts >>> 8, 0, facts >>> 8, frame);
    }

    private static Result invalid(int reason) {
        return new Result(INVALID, reason, 0, 0, 0, 0, 0, null);
    }

}
