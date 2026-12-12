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
        int length = text.length();
        if (length == 0) return empty(); // Existing native parser's explicit empty callback.
        if (length < 2 || length > MAX_TEXT || (length & 1) != 0) return invalid(LENGTH);
        int lanes = value(text, 0);
        if (lanes < 0) return invalid(HEX);
        if (lanes > MAX_LANES) return invalid(COUNT);
        if (length != 2 + lanes * 8) return invalid(LENGTH);
        if (lanes == 0) return empty();
        byte[] frame = new byte[FRAME_BYTES];
        frame[0] = (byte) 0xf1; frame[1] = (byte) lanes;
        int directions = 0, preferred = 0, recommended = 0, ambiguous = 0;
        for (int lane = 0; lane < lanes; lane++) {
            int at = 2 + lane * 8;
            int status = value(text, at);
            if (status < 0) return invalid(HEX);
            if (status != 1 && status != 2) return invalid(LANE_STATUS);
            int[] arrows = new int[3], colors = new int[3];
            int size = 0;
            boolean padding = false;
            for (int slot = 0; slot < 3; slot++) {
                int arrow = value(text, at + 2 + slot * 2);
                if (arrow < 0) return invalid(HEX);
                if (arrow > 8) return invalid(ARROW);
                if (arrow == 0) { padding = true; continue; }
                if (padding) return invalid(HOLE);
                boolean duplicate = false;
                for (int i = 0; i < size; i++) if (arrows[i] == arrow) duplicate = true;
                if (duplicate) continue;
                arrows[size] = arrow;
                colors[size] = 1; // Neutral until direction-level recommendation is certain.
                size++;
            }
            if (size == 0) return invalid(NO_DIRECTION);
            directions += size;
            if (status == 2) {
                preferred++;
                ambiguous++; // Includes one arrow: a recommended discarded direction may be missing.
            }
            if (!DanpungPhoneFrame.lane(frame, lane, lanes, arrows, colors, size, 0, true)) return invalid(ENCODING);
        }
        return new Result(VALID, NONE, lanes, directions, preferred, recommended, ambiguous, frame);
    }

    private static Result empty() {
        byte[] frame = new byte[FRAME_BYTES];
        frame[0] = (byte) 0xf1;
        return new Result(EMPTY, NONE, 0, 0, 0, 0, 0, frame);
    }

    private static Result invalid(int reason) {
        return new Result(INVALID, reason, 0, 0, 0, 0, 0, null);
    }

    private static int value(String text, int at) {
        int high = nibble(text.charAt(at)), low = nibble(text.charAt(at + 1));
        return high < 0 || low < 0 ? -1 : high * 16 + low;
    }

    private static int nibble(char c) {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'f') return c - 'a' + 10;
        if (c >= 'A' && c <= 'F') return c - 'A' + 10;
        return -1;
    }
}
