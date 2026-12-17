package kr.danpung;

import java.io.ByteArrayOutputStream;

public final class DanpungCcProto {
    public static final int SERVICE = 13;
    static final String MARK = "dpcc1:";
    public static final int SET_REQUEST = 0x8001, SET_RESPONSE = 0x8002, LISTEN_REQUEST = 0x8003, LISTEN_RESPONSE = 0x8004,
            CHANGE_EVENT = 0x8005, ACTION = 0x8006, GROUP_UPDATE = 0x8007;
    /** the shared status enum: 0 success, -26 a set request failed, -27 a listener was refused */
    public static final int OK = 0, SET_FAILED = -26, LISTENER_FAILED = -27;
    /** status of a change event */
    public static final int AVAILABLE = 1, UNAVAILABLE = 2;
    public static final int TEMPERATURE = 358614275, FAN_SPEED = 356517120, FAN_DIRECTION = 356517121, AC = 354419973,
            FAN_DIRECTION_AVAILABLE = 356582673,
            AUTO = 354419978, RECIRCULATION = 354419976, DUAL = 354419977, DEFROSTER = 320865540, SEAT_HEAT = 356517131,
            SEAT_VENT = 356517139, STEERING_WHEEL_HEAT = 289408269, POWER = 354419984,
            TEMPERATURE_DISPLAY_UNITS = 289408270, IGNITION_STATE = 289408009;
    public static final int UNIT_CELSIUS = 48, UNIT_FAHRENHEIT = 49;
    public static final int IGNITION_UNDEFINED = 0, IGNITION_ON = 4, IGNITION_START = 5;
    public static final int PAIR_FAN = 2, PAIR_AUTO = 5, PAIR_POWER = 14, PAIR_UNITS = 18, PAIR_IGNITION = 19;
    static final int PAIR_DIRECTION = 3, PAIR_DIRECTIONS = 20, LISTENER_SLOTS = PAIR_DIRECTIONS + 1;
    static final int PAIR_REAR_DEF = 9, PAIR_STEER_HEAT = 17;
    // Work queue levels are nonnegative; 4..6 represent cooling 1..3. At the wire boundary those are -1..-3.
    private static final int MAX_SEAT_LEVEL = 3;
    public static final int AREA_GLOBAL = 0, AREA_WINDOW = 2, AREA_SEAT = 3;
    public static final int TYPE_BOOL = 1, TYPE_INT = 2, TYPE_FLOAT = 4;
    public static final int ACCESS_NONE = 0, ACCESS_READ = 1, ACCESS_WRITE = 2, ACCESS_READ_WRITE = 3;
    public static final int WIRE_TYPE_INT = 1, WIRE_TYPE_BOOL = 2, WIRE_TYPE_FLOAT = 3;
    // Config type 7, CarPropertyValue oneof field 6. The list contains only writable AA directions.
    private static final int WIRE_TYPE_INT_ARRAY = 7, VALUE_INT_ARRAY = 6;
    private static final byte[] DIRECTIONS = {1, 2, 3}; // face, feet, face + feet
    static final int DIRECTION_COUNT = DIRECTIONS.length;
    public static final int SIDE_DRIVER = 2, SIDE_PASSENGER = 1;
    /** kinds of a decoded or encoded value: the field number of the one-of in CarPropertyValue (0 none) */
    public static final int VALUE_NONE = 0, VALUE_INT = 1, VALUE_FLOAT = 2, VALUE_BOOL = 3;
    public static final int P_ROW = 0, P_ID = 1, P_AREA = 2, P_BITS = 3, P_TYPE = 4, P_RANGE = 5, P_MIN = 6, P_MAX = 7, P_SIDE = 8;
    /**
     * One line per property and area: row of the design table (0..13), property, area type, area bits, value type,
     * 1 when a range is declared, lowest and highest value (tenths of a degree for the float), default side (layout 1).
     * Pairs 10..13 are smart/heat seats, 15..16 are fixed front ventilation seats, and 17 is heated steering wheel.
     * All actual seat controls share SEAT_TEMPERATURE descriptors; their signed per-area ranges are built below.
     */
    static final int[][] PAIRS = {
            {0, TEMPERATURE, AREA_SEAT, 1, TYPE_FLOAT, 1, 165, 275, SIDE_DRIVER},
            {1, TEMPERATURE, AREA_SEAT, 4, TYPE_FLOAT, 1, 165, 275, SIDE_PASSENGER},
            {2, FAN_SPEED, AREA_SEAT, 5, TYPE_INT, 1, 0, 8, SIDE_PASSENGER},
            {3, FAN_DIRECTION, AREA_SEAT, 5, TYPE_INT, 0, 0, 0, SIDE_PASSENGER},
            {4, AC, AREA_SEAT, 5, TYPE_BOOL, 0, 0, 0, SIDE_PASSENGER},
            {5, AUTO, AREA_SEAT, 5, TYPE_BOOL, 0, 0, 0, SIDE_DRIVER},
            {6, RECIRCULATION, AREA_SEAT, 5, TYPE_BOOL, 0, 0, 0, SIDE_PASSENGER},
            {7, DUAL, AREA_SEAT, 5, TYPE_BOOL, 0, 0, 0, SIDE_DRIVER},
            {8, DEFROSTER, AREA_WINDOW, 1, TYPE_BOOL, 0, 0, 0, SIDE_DRIVER},
            {9, DEFROSTER, AREA_WINDOW, 2, TYPE_BOOL, 0, 0, 0, SIDE_DRIVER},
            {10, SEAT_HEAT, AREA_SEAT, 1, TYPE_INT, 1, 0, 3, SIDE_DRIVER},
            {10, SEAT_HEAT, AREA_SEAT, 4, TYPE_INT, 1, 0, 3, SIDE_PASSENGER},
            {10, SEAT_HEAT, AREA_SEAT, 16, TYPE_INT, 1, 0, 2, SIDE_DRIVER},
            {10, SEAT_HEAT, AREA_SEAT, 64, TYPE_INT, 1, 0, 2, SIDE_PASSENGER},
            {11, POWER, AREA_SEAT, 5, TYPE_BOOL, 0, 0, 0, SIDE_DRIVER},
            {12, SEAT_HEAT, AREA_SEAT, 1, TYPE_INT, 1, 0, 3, SIDE_DRIVER},
            {12, SEAT_HEAT, AREA_SEAT, 4, TYPE_INT, 1, 0, 3, SIDE_PASSENGER},
            {13, STEERING_WHEEL_HEAT, AREA_GLOBAL, 0, TYPE_INT, 1, 0, 1, SIDE_DRIVER}};
    /** every pair enabled */
    public static final int ALL = 0x3ffff;
    /** NEEV.KOR LO 16.5 .. HI 27.5 C in 0.5 C steps and 61 .. 83 F in 1 F steps: 22 steps each */
    private static final int[] TEMPERATURE_CONFIG = {165, 275, 5, 610, 830, 10};
    /** Flat compiled layout spec header slots (no inner class to preserve GPM-only DEX symbol inventory). */
    public static final int SPEC_ID = 0, SPEC_DRIVER_MASK = 1, SPEC_SMART_SEAT_MASK = 2, SPEC_FLAGS = 3, SPEC_HEAD = 4;
    public static final int FLAG_FAN_COMPACT = 1;
    // Old AUTO/POWER-only layouts stay empty even after both hidden properties are restored.
    private static final int FLAG_MIGRATED_EMPTY = 2;
    public static final int MAX_SPEC_LENGTH = 200, MAX_LAYOUT_CONTROLS = 20;
    private static final int[][] LAYOUT = {null,
            {0, 10, 7, 8, 9, 12, 1, 11, 2, 4, 3, 6, 13},
            {0, 2, 4, 6, 1, 10, 11, 7, 8, 9, 3, 12, 13},
            {0, 10, 17, 8, 9, 7, 1, 11, 12, 13, 4, 2, 3, 6},
            {0, 7, 8, 9, 1, 2, 4, 3, 6},
            {0, 1, 2},
            {0, 10, 17, 2, 6, 8, 9, 1, 11, 4, 3, 7},
            {10, 17, 2, 6, 8, 9, 11, 3, 4, 7, 12, 13}};
    /** Per-preset bitmask of pairs placed on the driver (left in LHD, SIDE_DRIVER=2) rail. */
    private static final int[] DRIVER_MASK = {0,
            (1 << 0) | (1 << 10) | (1 << 7) | (1 << 8) | (1 << 9) | (1 << 12),
            (1 << 0) | (1 << 2) | (1 << 4) | (1 << 6),
            (1 << 0) | (1 << 10) | (1 << 17) | (1 << 8) | (1 << 9) | (1 << 7),
            (1 << 0) | (1 << 7) | (1 << 8) | (1 << 9),
            (1 << 0),
            (1 << 0) | (1 << 10) | (1 << 17) | (1 << 2) | (1 << 6) | (1 << 8) | (1 << 9),
            (1 << 10) | (1 << 17) | (1 << 2) | (1 << 6) | (1 << 8) | (1 << 9)};
    private static final int[] PRESET_SMART_SEAT = {0, 0xf, 0xf, 0xf, 0, 0, 0x3, 0x3};
    private static final int[] PRESET_FLAGS = {0, 0, 0, 0, 0, 0, FLAG_FAN_COMPACT, FLAG_FAN_COMPACT};
    private static final String[] TOKENS = {
            "TEMP_DRV", "TEMP_PASS", "FAN_SPEED", "FAN_DIR", "AC", null, "RECIRC", "DUAL",
            "FRONT_DEF", "REAR_DEF", "SMART_SEAT_DRV", "SMART_SEAT_PASS", "HEAT_DRV", "HEAT_PASS",
            "VENT_DRV", "VENT_PASS", "HEAT_RL", "HEAT_RR", "STEER_HEAT"};
    private static final int[] TOKEN_PAIR = {
            0, 1, 2, 3, 4, -1, 6, 7,
            8, 9, 10, 11, 10, 11,
            15, 16, 12, 13, 17};
    private static final char[] HEX = {'0', '1', '2', '3', '4', '5', '6', '7', '8', '9', 'a', 'b', 'c', 'd', 'e', 'f'};

    private DanpungCcProto() {
    }

    static boolean layoutKnown(int layout) {
        return layout >= 1 && layout <= 7;
    }

    static boolean hasGroup(int layout) {
        return layoutKnown(layout);
    }

    static boolean hasIgnition(int layout) {
        return true;
    }

    static int boolValueType(int layout) {
        return WIRE_TYPE_BOOL;
    }

    static int wireValueType(int layout, int type) {
        return type == TYPE_FLOAT ? WIRE_TYPE_FLOAT : type == TYPE_INT ? WIRE_TYPE_INT : boolValueType(layout);
    }

    public static int[] presetSpec(int layout) {
        int l = layoutKnown(layout) ? layout : 1;
        int[] base = LAYOUT[l];
        int[] spec = new int[SPEC_HEAD + base.length];
        spec[SPEC_ID] = l;
        spec[SPEC_DRIVER_MASK] = DRIVER_MASK[l];
        spec[SPEC_SMART_SEAT_MASK] = PRESET_SMART_SEAT[l];
        spec[SPEC_FLAGS] = PRESET_FLAGS[l];
        System.arraycopy(base, 0, spec, SPEC_HEAD, base.length);
        return spec;
    }

    private static int tokenIndex(String raw, int from, int to) {
        int len = to - from;
        if (len <= 0) return -1;
        for (int i = 0; i < TOKENS.length; i++) {
            String tok = TOKENS[i];
            if (tok != null && tok.length() == len && raw.regionMatches(from, tok, 0, len)) return i;
        }
        return -1;
    }

    /**
     * Parses presets, custom v2 rails and the migrated v3 empty layout. Drop legacy AUTO and POWER slots, retaining only visible controls.
     * Returns null on any syntax, token, duplicate, or SMART_SEAT vs HEAT/VENT conflict error.
     */
    public static int[] parseLayout(String raw) {
        if (raw == null) return null;
        int len = raw.length();
        if (len < 1 || len > MAX_SPEC_LENGTH) return null;
        if (len == 1) {
            char c = raw.charAt(0);
            return c >= '1' && c <= '7' ? presetSpec(c - '0') : null;
        }
        for (int i = 0; i < len; i++) {
            char c = raw.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '_' || c == ',' || c == '-' || c == ':';
            if (!ok) return null;
        }
        boolean emptyForm = raw.startsWith("v3:");
        if (!emptyForm && !raw.startsWith("v2:")) return null;
        int c1 = raw.indexOf(':', 3);
        if (c1 < 0) return null;
        int c2 = raw.indexOf(':', c1 + 1);
        if (c2 < 0 || raw.indexOf(':', c2 + 1) >= 0) return null;
        int flags;
        if (c1 - 3 == 7 && raw.regionMatches(3, "stepper", 0, 7)) flags = 0;
        else if (c1 - 3 == 7 && raw.regionMatches(3, "compact", 0, 7)) flags = FLAG_FAN_COMPACT;
        else return null;
        int[] pairs = new int[MAX_LAYOUT_CONTROLS];
        int count = 0, seenMask = 0, driverMask = 0, smartMask = 0, fixedVentMask = 0;
        boolean legacyAuto = false, legacyPower = false;
        int[] segStart = {c1 + 1, c2 + 1};
        int[] segEnd = {c2, len};
        for (int sideIdx = 0; sideIdx < 2; sideIdx++) {
            int s = segStart[sideIdx], e = segEnd[sideIdx];
            if (s >= e) return null;
            if (e - s == 1 && raw.charAt(s) == '-') continue;
            int at = s;
            while (at <= e) {
                int comma = raw.indexOf(',', at);
                int end = comma < 0 || comma > e ? e : comma;
                if (end - at == 4 && raw.regionMatches(at, "AUTO", 0, 4)) {
                    if (emptyForm || legacyAuto) return null;
                    legacyAuto = true;
                } else if (end - at == 5 && raw.regionMatches(at, "POWER", 0, 5)) {
                    if (legacyPower) return null;
                    legacyPower = true;
                } else {
                    int ti = tokenIndex(raw, at, end);
                    if (ti < 0 || count >= MAX_LAYOUT_CONTROLS) return null;
                    int pair = TOKEN_PAIR[ti];
                    if ((seenMask & (1 << pair)) != 0) return null;
                    if (ti == 10) smartMask |= 1 << 0;
                    else if (ti == 11) smartMask |= 1 << 1;
                    else if (ti == 14) fixedVentMask |= 1 << 0;
                    else if (ti == 15) fixedVentMask |= 1 << 1;
                    if ((smartMask & fixedVentMask) != 0) return null;
                    seenMask |= 1 << pair;
                    if (sideIdx == 0) driverMask |= 1 << pair;
                    pairs[count++] = pair;
                }
                if (end == e) break;
                at = end + 1;
                if (at >= e) return null;
            }
        }
        if (emptyForm ? count != 0 : count == 0 && !legacyAuto && !legacyPower) return null;
        if (count == 0) flags |= FLAG_MIGRATED_EMPTY;
        int[] spec = new int[SPEC_HEAD + count];
        spec[SPEC_ID] = 0;
        spec[SPEC_DRIVER_MASK] = driverMask;
        spec[SPEC_SMART_SEAT_MASK] = smartMask;
        spec[SPEC_FLAGS] = flags;
        System.arraycopy(pairs, 0, spec, SPEC_HEAD, count);
        return spec;
    }

    public static boolean isValidLayoutSpec(String raw) {
        return parseLayout(raw) != null;
    }

    public static int[] resolveLayout(String raw) {
        int[] parsed = parseLayout(raw);
        return parsed != null ? parsed : presetSpec(1);
    }

    public static int layoutId(int[] spec) {
        return spec != null && spec.length >= SPEC_HEAD ? spec[SPEC_ID] : 1;
    }

    public static int smartSeatMask(int[] spec) {
        return spec != null && spec.length >= SPEC_HEAD ? spec[SPEC_SMART_SEAT_MASK] : 0xf;
    }

    public static boolean isCompactFan(int[] spec) {
        return spec != null && spec.length >= SPEC_HEAD && (spec[SPEC_FLAGS] & FLAG_FAN_COMPACT) != 0;
    }

    /** Low bits allow cooling; high bits restrict a smart widget to cooling for this session. */
    static int sessionSeatMask(int[] spec, int caps, int preferredVent) {
        if (caps <= 0) return 0;
        int heaters = caps >> DanpungAaClimateClient.CAPS_HEAT_SHIFT;
        int selected = smartSeatMask(spec) & caps & (preferredVent | ~heaters) & 15;
        int cooling = selected;
        for (int i = 0; i < 2; i++) if (fixedPair(spec, i)) cooling |= (1 << i) & caps & heaters;
        return cooling | (selected << 4);
    }

    private static boolean fixedPair(int[] spec, int index) {
        return hasPair(spec, 10 + index) && hasPair(spec, 15 + index);
    }

    public static boolean hasPair(int[] spec, int pair) {
        if (spec == null) return false;
        for (int i = SPEC_HEAD; i < spec.length; i++) if (spec[i] == pair) return true;
        return false;
    }

    public static boolean hasTemperature(int[] spec) {
        return hasPair(spec, 0) || hasPair(spec, 1);
    }

    public static boolean isEmptyLayout(int[] spec) {
        return spec != null && spec.length >= SPEC_HEAD && (spec[SPEC_FLAGS] & FLAG_MIGRATED_EMPTY) != 0;
    }

    public static int leftCount(int[] spec) {
        if (spec == null || spec.length <= SPEC_HEAD) return 0;
        int mask = spec[SPEC_DRIVER_MASK], n = 0;
        for (int i = SPEC_HEAD; i < spec.length; i++) if (((mask >> spec[i]) & 1) != 0) n++;
        return n;
    }

    public static int rightCount(int[] spec) {
        if (spec == null || spec.length <= SPEC_HEAD) return 0;
        return (spec.length - SPEC_HEAD) - leftCount(spec);
    }

    private static int pairTokenIndex(int pair, int smartMask) {
        if (pair >= 0 && pair <= 9 && pair != 5) return pair;
        if (pair == 10) return (smartMask & 1) != 0 ? 10 : 12;
        if (pair == 11) return (smartMask & 2) != 0 ? 11 : 13;
        if (pair == 12) return 16;
        if (pair == 13) return 17;
        if (pair == 15) return 14;
        if (pair == 16) return 15;
        if (pair == 17) return 18;
        return -1;
    }

    /** Deterministic 6-digit (0..999999) layout fingerprint matching ClimateLayoutSpec.specFingerprint(). */
    public static int specFingerprint(int[] spec) {
        if (spec == null || spec.length < SPEC_HEAD) return 0;
        int mask = spec[SPEC_DRIVER_MASK];
        int smart = spec[SPEC_SMART_SEAT_MASK];
        int h = isCompactFan(spec) ? 17 : 13;
        for (int i = SPEC_HEAD; i < spec.length; i++) {
            int p = spec[i];
            if (((mask >> p) & 1) != 0) {
                int ti = pairTokenIndex(p, smart);
                if (ti >= 0) h = (h * 31 + ti + 1) % 1000000;
            }
        }
        h = (h * 31 + 29) % 1000000;
        for (int i = SPEC_HEAD; i < spec.length; i++) {
            int p = spec[i];
            if (((mask >> p) & 1) == 0) {
                int ti = pairTokenIndex(p, smart);
                if (ti >= 0) h = (h * 31 + ti + 1) % 1000000;
            }
        }
        return h;
    }

    /** Seat and BCM heating controls need a bounded read before describing the initial layout. */
    public static boolean needsSeed(int[] spec) {
        if (spec == null) return true;
        for (int i = SPEC_HEAD; i < spec.length; i++) {
            int p = spec[i];
            if ((p >= PAIR_REAR_DEF && p <= 13) || (p >= 15 && p <= PAIR_STEER_HEAT)) return true;
        }
        return false;
    }

    static int side(int layout, int pair) {
        return side(presetSpec(layout), pair);
    }

    public static int side(int[] spec, int pair) {
        int mask = spec != null && spec.length > SPEC_HEAD ? spec[SPEC_DRIVER_MASK] : DRIVER_MASK[1];
        if ((pair == 10 || pair == 11) && fixedPair(spec, pair - 10)) {
            for (int i = SPEC_HEAD; i < spec.length; i++) {
                if (spec[i] == pair || spec[i] == pair + 5) {
                    return ((mask >> spec[i]) & 1) != 0 ? SIDE_DRIVER : SIDE_PASSENGER;
                }
            }
        }
        return ((mask >> pair) & 1) != 0 ? SIDE_DRIVER : SIDE_PASSENGER;
    }

    /** The pairs a layout shows, in screen order. */
    static int[] controls(int layout) {
        return LAYOUT[layoutKnown(layout) ? layout : 1].clone();
    }

    public static int[] controls(int[] spec) {
        if (spec == null || spec.length < SPEC_HEAD) return LAYOUT[1].clone();
        if (isEmptyLayout(spec)) return new int[0];
        // A saved fixed HEAT+VENT combination has one property/area identity. Keep its first
        // position and use the phone's expanded two-button presentation for that combined entry.
        boolean driverBoth = fixedPair(spec, 0), passBoth = fixedPair(spec, 1);
        int[] out = new int[spec.length - SPEC_HEAD - (driverBoth ? 1 : 0) - (passBoth ? 1 : 0)];
        int seen = 0, n = 0;
        for (int i = SPEC_HEAD; i < spec.length; i++) {
            int pair = spec[i];
            if ((pair == 15 && driverBoth) || (pair == 16 && passBoth)) pair -= 5;
            if ((seen & (1 << pair)) == 0) out[n++] = pair;
            seen |= 1 << pair;
        }
        return out;
    }

    /** Bitmask layout for seatStepMask: bits 0..3 = 2-step vent; bits 4..7 = explicit heat-step known; bits 8..11 = 2-step heat; bit 12 = 2-step steering heat. */
    public static final int STEP_VENT2_SHIFT = 0, STEP_HEAT_KNOWN_SHIFT = 4, STEP_HEAT2_SHIFT = 8, STEP_STEER2_SHIFT = 12;

    static boolean seatPair(int pair) {
        return (pair >= 10 && pair <= 13) || pair == 15 || pair == 16;
    }

    private static boolean fixedCooling(int pair) {
        return pair == 15 || pair == 16;
    }

    private static boolean coolingOnly(int pair, int ventMask) {
        return fixedCooling(pair) || (pair >= 10 && pair <= 13 && (ventMask & (16 << (pair - 10))) != 0);
    }

    private static boolean hasCooling(int pair, int ventMask) {
        return fixedCooling(pair) || (pair >= 10 && pair <= 13 && (ventMask & (1 << (pair - 10))) != 0);
    }

    private static boolean actuator(int pair) {
        return pair >= 0 && pair < PAIRS.length && PAIRS[pair] != null;
    }

    public static int propertyId(int pair, int ventMask) {
        if (pair == PAIR_UNITS) return TEMPERATURE_DISPLAY_UNITS;
        if (pair == PAIR_IGNITION) return IGNITION_STATE;
        if (pair == PAIR_DIRECTIONS) return FAN_DIRECTION_AVAILABLE;
        return actuator(pair) ? PAIRS[pair][P_ID] : 0;
    }

    static int areaBits(int pair) {
        if (pair == PAIR_DIRECTIONS) pair = PAIR_DIRECTION;
        return actuator(pair) ? PAIRS[pair][P_BITS] : 0;
    }

    private static int maxCooling(int pair, int steps) {
        return (steps & (1 << (STEP_VENT2_SHIFT + seat(pair)))) != 0 ? 2 : 3;
    }

    static int maxValue(int pair, int ventMask, int steps) {
        if (!actuator(pair)) return -1;
        if (pair == 17) return (steps & (1 << STEP_STEER2_SHIFT)) != 0 ? 2 : 1;
        if (coolingOnly(pair, ventMask)) return 0;
        if (pair >= 10 && pair <= 13 && (steps & (1 << (STEP_HEAT_KNOWN_SHIFT + seat(pair)))) != 0)
            return (steps & (1 << (STEP_HEAT2_SHIFT + seat(pair)))) != 0 ? 2 : 3;
        return PAIRS[pair][P_MAX];
    }

    // ---- writing ----------------------------------------------------------------------------------------------------

    private static void varint(ByteArrayOutputStream out, long value) {
        while ((value & ~127L) != 0) {
            out.write((int) (value & 127) | 128);
            value >>>= 7;
        }
        out.write((int) value);
    }

    /** A varint field. An int32 or enum below zero is sign-extended to ten bytes, as protobuf does. */
    private static void number(ByteArrayOutputStream out, int field, int value) {
        varint(out, field << 3);
        varint(out, (long) value);
    }

    private static void bytes(ByteArrayOutputStream out, int field, byte[] body, int from, int to) {
        varint(out, (field << 3) | 2);
        varint(out, to - from);
        out.write(body, from, to - from);
    }

    private static void bytes(ByteArrayOutputStream out, int field, byte[] body) {
        bytes(out, field, body, 0, body.length);
    }

    /**
     * CarAreaId: {1: 0} for AREA_GLOBAL, {2: packed seat_ids} for AREA_SEAT, {3: packed window_ids} for AREA_WINDOW.
     * Field 1 is omitted for non-global areas so the receiver does not treat the area as global (0, 0).
     */
    private static byte[] area(int type, int bits) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (type == AREA_GLOBAL) {
            number(out, 1, 0);
            return out.toByteArray();
        }
        ByteArrayOutputStream ids = new ByteArrayOutputStream();
        for (int bit = 1; bit > 0 && bit <= bits; bit <<= 1) if ((bits & bit) != 0) varint(ids, bit);
        bytes(out, type == AREA_SEAT ? 2 : 3, ids.toByteArray());
        return out.toByteArray();
    }

    /** CarProperty of one declared pair: {1: property, 2: area}. */
    public static byte[] property(int pair) {
        return property(pair, 0);
    }

    /** CarProperty of one declared pair with session ventMask (bits 0..3 swap SEAT_HEAT 10..13 -> SEAT_VENT). */
    public static byte[] property(int pair, int ventMask) {
        if (pair == PAIR_UNITS) return unitsProperty();
        if (pair == PAIR_IGNITION) return ignitionProperty();
        if (pair != PAIR_DIRECTIONS && !actuator(pair)) return null;
        int[] p = PAIRS[pair == PAIR_DIRECTIONS ? PAIR_DIRECTION : pair];
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        number(out, 1, propertyId(pair, ventMask));
        bytes(out, 2, area(p[P_AREA], p[P_BITS]));
        return out.toByteArray();
    }

    /** CarProperty of HVAC_TEMPERATURE_DISPLAY_UNITS: {1: 289408270, 2: {1: 0}}. */
    public static byte[] unitsProperty() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        number(out, 1, TEMPERATURE_DISPLAY_UNITS);
        bytes(out, 2, area(AREA_GLOBAL, 0));
        return out.toByteArray();
    }

    /** CarProperty of IGNITION_STATE: {1: 289408009, 2: {1: 0}}. */
    public static byte[] ignitionProperty() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        number(out, 1, IGNITION_STATE);
        bytes(out, 2, area(AREA_GLOBAL, 0));
        return out.toByteArray();
    }

    /**
     * CarPropertyValue with one member set: kind VALUE_INT (field 1), VALUE_FLOAT (field 2, raw is the IEEE bits) or
     * VALUE_BOOL (field 3). A member of a one-of is written even when it is zero.
     */
    public static byte[] value(int kind, int raw) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (kind == VALUE_INT) number(out, 1, raw);
        else if (kind == VALUE_FLOAT) {
            out.write(0x15);
            for (int i = 0; i < 4; i++) out.write(raw >>> (8 * i));
        } else if (kind == VALUE_BOOL) number(out, 3, raw != 0 ? 1 : 0);
        else throw new IllegalArgumentException("value kind");
        return out.toByteArray();
    }

    private static byte[] bound(int type, int value) {
        return type == TYPE_FLOAT ? value(VALUE_FLOAT, Float.floatToIntBits(value / 10f)) : value(VALUE_INT, value);
    }

    private static byte[] config(int[] spec, int property, int[] shown, int ventMask, int vent2StepMask) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(), areas = new ByteArrayOutputStream(), ranges = new ByteArrayOutputStream();
        int type = 0, areaType = AREA_GLOBAL;
        for (int i = 0; i < shown.length; i++) {
            int pair = shown[i];
            int[] p = PAIRS[pair];
            if (propertyId(pair, ventMask) != property) continue;
            type = p[P_TYPE];
            areaType = p[P_AREA];
            byte[] where = area(p[P_AREA], p[P_BITS]);
            bytes(areas, 4, where);
            ByteArrayOutputStream range = new ByteArrayOutputStream();
            bytes(range, 1, where);
            if (p[P_RANGE] != 0) {
                bytes(range, 2, bound(type, maxValue(pair, ventMask, vent2StepMask)));
                bytes(range, 3, bound(type, hasCooling(pair, ventMask) ? -maxCooling(pair, vent2StepMask) : p[P_MIN]));
            }
            bytes(ranges, 7, range.toByteArray());
        }
        number(out, 1, property);
        number(out, 2, wireValueType(layoutId(spec), type));
        // A non-fan layout can listen to HVAC power but must not gain a new way to toggle it.
        number(out, 3, property == POWER && !hasPair(spec, PAIR_FAN) ? ACCESS_READ : ACCESS_READ_WRITE);
        byte[] areaBytes = areas.toByteArray();
        out.write(areaBytes, 0, areaBytes.length);
        number(out, 5, areaType);
        if (property == TEMPERATURE) {
            ByteArrayOutputStream array = new ByteArrayOutputStream();
            for (int i = 0; i < TEMPERATURE_CONFIG.length; i++) varint(array, TEMPERATURE_CONFIG[i]);
            bytes(out, 6, array.toByteArray());
        }
        byte[] tail = ranges.toByteArray();
        out.write(tail, 0, tail.length);
        return out.toByteArray();
    }

    /** AA resolves the direction and its available values by matching their seat areas. */
    private static byte[] directionsConfig() {
        ByteArrayOutputStream out = new ByteArrayOutputStream(), range = new ByteArrayOutputStream();
        int[] p = PAIRS[PAIR_DIRECTION];
        byte[] where = area(p[P_AREA], p[P_BITS]);
        number(out, 1, FAN_DIRECTION_AVAILABLE);
        number(out, 2, WIRE_TYPE_INT_ARRAY);
        number(out, 3, ACCESS_READ);
        bytes(out, 4, where);
        number(out, 5, p[P_AREA]);
        bytes(range, 1, where);
        bytes(out, 7, range.toByteArray());
        return out.toByteArray();
    }

    private static byte[] unitsConfig() {
        ByteArrayOutputStream out = new ByteArrayOutputStream(), range = new ByteArrayOutputStream(), array = new ByteArrayOutputStream();
        byte[] where = area(AREA_GLOBAL, 0);
        number(out, 1, TEMPERATURE_DISPLAY_UNITS);
        number(out, 2, WIRE_TYPE_INT);
        number(out, 3, ACCESS_READ);
        bytes(out, 4, where);
        number(out, 5, AREA_GLOBAL);
        varint(array, UNIT_CELSIUS);
        bytes(out, 6, array.toByteArray());
        bytes(range, 1, where);
        bytes(range, 2, value(VALUE_INT, UNIT_FAHRENHEIT));
        bytes(range, 3, value(VALUE_INT, UNIT_CELSIUS));
        bytes(out, 7, range.toByteArray());
        return out.toByteArray();
    }

    private static byte[] ignitionConfig() {
        ByteArrayOutputStream out = new ByteArrayOutputStream(), range = new ByteArrayOutputStream();
        byte[] where = area(AREA_GLOBAL, 0);
        number(out, 1, IGNITION_STATE);
        number(out, 2, WIRE_TYPE_INT);
        number(out, 3, ACCESS_READ);
        bytes(out, 4, where);
        number(out, 5, AREA_GLOBAL);
        bytes(range, 1, where);
        bytes(range, 2, value(VALUE_INT, IGNITION_START));
        bytes(range, 3, value(VALUE_INT, IGNITION_UNDEFINED));
        bytes(out, 7, range.toByteArray());
        return out.toByteArray();
    }

    /** Discovery and LISTEN include companion properties that have no standalone PRIMARY control. */
    private static int[] declared(int layout) {
        return declared(presetSpec(layout));
    }

    public static int[] declared(int[] spec) {
        int[] shown = controls(spec);
        if (shown.length == 0) return new int[0];
        int mask = 1 << PAIR_POWER;
        if (isCompactFan(spec) && hasPair(spec, PAIR_FAN)) mask |= 1 << PAIR_AUTO;
        for (int i = 0; i < shown.length; i++) mask |= 1 << shown[i];
        int[] out = new int[Integer.bitCount(mask)];
        int n = 0;
        for (int pair = 0; pair < PAIRS.length; pair++) {
            if ((mask & (1 << pair)) != 0) out[n++] = pair;
        }
        return out;
    }

    /** Number of CarPropertyConfig entries, including the read-only companions. */
    public static int configs(int layout) {
        return configs(presetSpec(layout), 0);
    }

    public static int configs(int layout, int ventMask) {
        return configs(presetSpec(layout), ventMask);
    }

    public static int configs(int[] spec, int ventMask) {
        if (isEmptyLayout(spec)) return 0;
        int[] table = declared(spec);
        int n = 0;
        for (int i = 0; i < table.length; i++) {
            int prop = propertyId(table[i], ventMask);
            boolean first = true;
            for (int j = 0; j < i; j++) if (propertyId(table[j], ventMask) == prop) first = false;
            if (first) n++;
        }
        return n + 1 + (hasIgnition(layoutId(spec)) ? 1 : 0) + (hasPair(spec, PAIR_DIRECTION) ? 1 : 0);
    }

    /** CarControl of one pair: {1: {1: property, [3: associated property]}, 4: enabled, 6: side}. */
    private static byte[] control(int[] spec, int pair, boolean enabled, int ventMask) {
        ByteArrayOutputStream inner = new ByteArrayOutputStream(), out = new ByteArrayOutputStream();
        bytes(inner, 1, property(pair, ventMask));
        if (PAIRS[pair][P_ID] == TEMPERATURE) bytes(inner, 3, unitsProperty());
        else if (pair == PAIR_FAN && isCompactFan(spec)) bytes(inner, 3, property(PAIR_AUTO, 0));
        else if (pair == PAIR_DIRECTION) bytes(inner, 3, property(PAIR_DIRECTIONS));
        bytes(out, 1, inner.toByteArray());
        number(out, 4, enabled ? 1 : 0);
        if (pair >= 10 && pair <= 13 && (smartSeatMask(spec) & (1 << (pair - 10))) != 0)
            number(out, 5, 1); // One smart slot; the declared range selects its mode even at level zero.
        number(out, 6, side(spec, pair));
        return out.toByteArray();
    }

    /**
     * CarControlGroup PRIMARY of a layout (1..7 or compiled spec): {1: 1, 2: the controls}. Returns null for an unknown preset id.
     * enabled has bit n set when pair n may be pressed.
     */
    public static byte[] group(int layout, int enabled) {
        return group(layout, enabled, 0);
    }

    public static byte[] group(int layout, int enabled, int ventMask) {
        if (!hasGroup(layout)) return null;
        return group(presetSpec(layout), enabled, ventMask);
    }

    public static byte[] group(int[] spec, int enabled, int ventMask) {
        if (spec == null || spec.length < SPEC_HEAD || isEmptyLayout(spec)) return null;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        number(out, 1, 1);
        int[] shown = controls(spec);
        for (int i = 0; i < shown.length; i++)
            bytes(out, 2, control(spec, shown[i], (enabled >> shown[i] & 1) != 0, ventMask));
        return out.toByteArray();
    }

    /** The content of the car control service: {1: property configurations, 2: PRIMARY control group}. */
    public static byte[] descriptor(int layout, int enabled) {
        return descriptor(presetSpec(layout), enabled, 0, 0);
    }

    public static byte[] descriptor(int layout, int enabled, int ventMask, int vent2StepMask) {
        return descriptor(presetSpec(layout), enabled, ventMask, vent2StepMask);
    }

    public static byte[] descriptor(int[] spec, int enabled, int ventMask, int vent2StepMask) {
        if (isEmptyLayout(spec)) return null;
        if (spec == null || spec.length < SPEC_HEAD) spec = presetSpec(1);
        int id = layoutId(spec);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int[] table = declared(spec);
        for (int i = 0; i < table.length; i++) {
            int property = propertyId(table[i], ventMask);
            boolean first = true;
            for (int j = 0; j < i; j++) if (propertyId(table[j], ventMask) == property) first = false;
            if (first) bytes(out, 1, config(spec, property, table, ventMask, vent2StepMask));
        }
        if (hasPair(spec, PAIR_DIRECTION)) bytes(out, 1, directionsConfig());
        bytes(out, 1, unitsConfig());
        if (hasIgnition(id)) bytes(out, 1, ignitionConfig());
        ByteArrayOutputStream top = new ByteArrayOutputStream();
        bytes(top, 3, group(spec, enabled, ventMask));
        number(top, 4, 1);
        bytes(out, 2, top.toByteArray());
        return out.toByteArray();
    }

    /** The whole service entry as it must stand in the service discovery response: 0a L {08 0d, 7a L descriptor}. */
    public static byte[] entry(int layout) {
        return entry(presetSpec(layout), 0, 0);
    }

    public static byte[] entry(int layout, int ventMask, int vent2StepMask) {
        return entry(presetSpec(layout), ventMask, vent2StepMask);
    }

    public static byte[] entry(int[] spec, int ventMask, int vent2StepMask) {
        return entry(spec, ventMask, vent2StepMask, ALL);
    }

    public static byte[] entry(int[] spec, int ventMask, int vent2StepMask, int initialEnabled) {
        byte[] descriptor = descriptor(spec, initialEnabled, ventMask, vent2StepMask);
        if (descriptor == null) return null;
        ByteArrayOutputStream inner = new ByteArrayOutputStream(), out = new ByteArrayOutputStream();
        number(inner, 1, SERVICE);
        bytes(inner, 15, descriptor);
        bytes(out, 1, inner.toByteArray());
        return out.toByteArray();
    }

    /** The endpoint name the TX tap looks for: the mark and the entry as lower-case hex. ASCII only. */
    public static String name(int layout) {
        return name(presetSpec(layout), 0, 0);
    }

    public static String name(int layout, int ventMask, int vent2StepMask) {
        return name(presetSpec(layout), ventMask, vent2StepMask);
    }

    public static String name(int[] spec, int ventMask, int vent2StepMask) {
        return name(spec, ventMask, vent2StepMask, ALL);
    }

    public static String name(int[] spec, int ventMask, int vent2StepMask, int initialEnabled) {
        byte[] entry = entry(spec, ventMask, vent2StepMask, initialEnabled);
        if (entry == null) return null;
        StringBuilder out = new StringBuilder(MARK.length() + 2 * entry.length);
        out.append(MARK);
        for (int i = 0; i < entry.length; i++) out.append(HEX[entry[i] >> 4 & 15]).append(HEX[entry[i] & 15]);
        return out.toString();
    }

    /**
     * The conditions the TX tap puts on the name, checked before an endpoint is registered: the mark, a non-empty even
     * run of lower-case hex, and decoded bytes that are exactly one entry, 0a with a length that ends at the end, which
     * starts with 08 and this service id. A name that fails here would only make the tap drop the entry.
     */
    public static boolean nameOk(String name) {
        try {
            if (name == null || !name.startsWith(MARK)) return false;
            int digits = name.length() - MARK.length();
            if (digits < 8 || (digits & 1) != 0 || digits > 60000) return false;
            byte[] entry = new byte[digits / 2];
            for (int i = 0; i < digits; i++) {
                char c = name.charAt(MARK.length() + i);
                int v = c >= '0' && c <= '9' ? c - '0' : c >= 'a' && c <= 'f' ? c - 'a' + 10 : -1;
                if (v < 0) return false;
                entry[i / 2] = (byte) (entry[i / 2] << 4 | v);
            }
            if (entry[0] != 0x0a) return false;
            int[] at = {1};
            long length = varint(entry, at, entry.length);
            return length == entry.length - at[0] && length >= 2 && entry[at[0]] == 0x08 && entry[at[0] + 1] == SERVICE;
        } catch (RuntimeException malformed) {
            return false;
        }
    }

    private static byte[] typed(int type, ByteArrayOutputStream body) {
        byte[] b = body.toByteArray(), out = new byte[b.length + 2];
        out[0] = (byte) (type >> 8);
        out[1] = (byte) type;
        System.arraycopy(b, 0, out, 2, b.length);
        return out;
    }

    /**
     * 0x8004 for a decoded 0x8003: one result per asked property, {1: the property exactly as the phone wrote it,
     * 2: status}. spans holds from and to of each property inside request.
     */
    public static byte[] listenersResponse(byte[] request, int[] spans, int count, int[] status) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int i = 0; i < count; i++) {
            ByteArrayOutputStream result = new ByteArrayOutputStream();
            bytes(result, 1, request, spans[2 * i], spans[2 * i + 1]);
            number(result, 2, status[i]);
            bytes(out, 1, result.toByteArray());
        }
        return typed(LISTEN_RESPONSE, out);
    }

    /**
     * 0x8005: {1: property (bytes from..to of source, as the phone asked for it), 2: value, 3: status}. An unavailable
     * property (status 2) carries no value: give VALUE_NONE.
     */
    public static byte[] changeEvent(byte[] source, int from, int to, int kind, int raw, int status) {
        return event(source, from, to, kind == VALUE_NONE ? null : value(kind, raw), status);
    }

    private static byte[] event(byte[] source, int from, int to, byte[] encodedValue, int status) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        bytes(out, 1, source, from, to);
        if (encodedValue != null) bytes(out, 2, encodedValue);
        number(out, 3, status);
        return typed(CHANGE_EVENT, out);
    }

    /** CarPropertyInt32Array.values is a packed list inside the value's array member. */
    static byte[] directionsEvent(byte[] requested) {
        ByteArrayOutputStream array = new ByteArrayOutputStream(), encoded = new ByteArrayOutputStream();
        bytes(array, 1, DIRECTIONS);
        bytes(encoded, VALUE_INT_ARRAY, array.toByteArray());
        return event(requested, 0, requested.length, encoded.toByteArray(), AVAILABLE);
    }

    /** 0x8002: {1: property as asked, 2: status, 3: the request id as it came, when there was one}. No error code. */
    public static byte[] setResponse(byte[] request, int[] parsed, int status) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        bytes(out, 1, request, parsed[S_PROPERTY], parsed[S_PROPERTY_END]);
        number(out, 2, status);
        if (parsed[S_ID] >= 0) bytes(out, 3, request, parsed[S_ID], parsed[S_ID_END]);
        return typed(SET_RESPONSE, out);
    }

    /** 0x8007: {1: the PRIMARY group of the layout}. */
    public static byte[] groupUpdate(int layout, int enabled) {
        return groupUpdate(layout, enabled, 0);
    }

    public static byte[] groupUpdate(int layout, int enabled, int ventMask) {
        byte[] group = group(layout, enabled, ventMask);
        if (group == null) return null;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        bytes(out, 1, group);
        return typed(GROUP_UPDATE, out);
    }

    public static byte[] groupUpdate(int[] spec, int enabled, int ventMask) {
        byte[] group = group(spec, enabled, ventMask);
        if (group == null) return null;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        bytes(out, 1, group);
        return typed(GROUP_UPDATE, out);
    }

    // ---- reading ----------------------------------------------------------------------------------------------------
    // The phone's bytes are read with every length checked. Unknown fields are skipped, any field order is taken, a
    // repeated enum may be packed or not. Anything else throws IllegalArgumentException inside and is "not decodable".

    private static long varint(byte[] b, int[] at, int end) {
        long value = 0;
        for (int shift = 0; shift < 70; shift += 7) {
            if (at[0] >= end) throw new IllegalArgumentException();
            int c = b[at[0]++];
            value |= (long) (c & 127) << shift;
            if (c >= 0) return value;
        }
        throw new IllegalArgumentException();
    }

    /**
     * The next field of a message that ends at end. f[0] field number, f[1] wire type, and for wire 0 f[2] the value,
     * for wire 2 f[2] and f[3] the start and end of the content, for wire 1 and 5 f[2] the start. False at the end.
     */
    private static boolean next(byte[] b, int[] at, int end, long[] f) {
        if (at[0] >= end) return false;
        long key = varint(b, at, end);
        if (key <= 0 || key > 0xffffffffL) throw new IllegalArgumentException();
        f[0] = key >>> 3;
        f[1] = key & 7;
        if (f[1] == 0) f[2] = varint(b, at, end);
        else if (f[1] == 2) {
            long size = varint(b, at, end);
            if (size < 0 || size > end - at[0]) throw new IllegalArgumentException();
            f[2] = at[0];
            at[0] += (int) size;
            f[3] = at[0];
        } else if (f[1] == 1 || f[1] == 5) {
            int size = f[1] == 1 ? 8 : 4;
            if (size > end - at[0]) throw new IllegalArgumentException();
            f[2] = at[0];
            at[0] += size;
        } else throw new IllegalArgumentException();
        return f[0] != 0 || fail();
    }

    private static boolean fail() {
        throw new IllegalArgumentException();
    }

    private static int slotAreaType(int slot) {
        return slot == 2 ? AREA_SEAT : slot == 3 ? AREA_WINDOW : slot == 4 ? 4 : slot == 5 ? 6 : slot == 6 ? 5 : AREA_GLOBAL;
    }

    private static int normalizeEmptyArea(int id, int rawType) {
        if (rawType == 0x03000000) return AREA_WINDOW;
        if (rawType == 0x05000000) return AREA_SEAT;
        if (rawType == 0x01000000) return AREA_GLOBAL;
        int vhal = id & 0x0f000000;
        if (rawType == 1 && vhal == 0x03000000) return AREA_WINDOW;
        if (rawType == 2 && vhal == 0x05000000) return AREA_SEAT;
        // VHAL area-type ordinals (window 3, seat 5) and a 1-based GLOBAL on a seat property
        if (rawType == 3 && vhal == 0x03000000) return AREA_WINDOW;
        if (rawType == 5 && vhal == 0x05000000) return AREA_SEAT;
        if (rawType == 1 && vhal == 0x05000000) return AREA_GLOBAL;
        return rawType;
    }

    private static boolean decodeDirectProperty(byte[] b, int from, int to, int[] out) {
        int id = 0, rawGlobal = 0;
        boolean hasGlobal = false;
        int[] ids = new int[7];
        int[] at = {from}, inner = {0};
        long[] f = new long[4], g = new long[4];
        while (next(b, at, to, f)) {
            if (f[0] == 1 && f[1] == 0) id = (int) f[2];
            else if (f[0] == 2 && f[1] == 2) {
                hasGlobal = false;
                rawGlobal = 0;
                for (int i = 0; i < ids.length; i++) ids[i] = 0;
                inner[0] = (int) f[2];
                int end = (int) f[3];
                while (next(b, inner, end, g)) {
                    if (g[0] == 1 && g[1] == 0) {
                        hasGlobal = true;
                        rawGlobal = (int) g[2];
                    } else if (g[0] >= 2 && g[0] <= 6 && g[1] == 0) ids[(int) g[0]] |= (int) g[2];
                    else if (g[0] >= 2 && g[0] <= 6 && g[1] == 2) {
                        int[] packed = {(int) g[2]};
                        while (packed[0] < (int) g[3]) ids[(int) g[0]] |= (int) varint(b, packed, (int) g[3]);
                    } else if (g[0] <= 6) return false;
                }
            } else if (f[0] <= 2) return false;
        }
        int nonZeroSlots = 0, onlySlot = 0;
        for (int s = 2; s <= 6; s++) {
            if (ids[s] != 0) {
                nonZeroSlots++;
                onlySlot = s;
            }
        }
        out[0] = id;
        // the span of the CarProperty itself (the inner one of a wrapper), for every echo of the phone's bytes
        if (out.length >= 7) {
            out[5] = from;
            out[6] = to;
        }
        if (hasGlobal && nonZeroSlots == 0) {
            out[1] = normalizeEmptyArea(id, rawGlobal);
            out[2] = 0;
            out[3] = 0;
        } else if (!hasGlobal && nonZeroSlots == 1) {
            out[1] = slotAreaType(onlySlot);
            out[2] = ids[onlySlot];
            out[3] = 0;
        } else if (!hasGlobal && nonZeroSlots == 0) {
            out[1] = AREA_GLOBAL;
            out[2] = 0;
            out[3] = 0;
        } else if (hasGlobal && nonZeroSlots == 1 && rawGlobal == slotAreaType(onlySlot)) {
            out[1] = slotAreaType(onlySlot);
            out[2] = ids[onlySlot];
            out[3] = 0;
        } else {
            int own = rawGlobal == AREA_SEAT ? 2 : rawGlobal == AREA_WINDOW ? 3
                    : rawGlobal == 4 ? 4 : rawGlobal == 6 ? 5 : rawGlobal == 5 ? 6 : 0;
            int other = 0;
            for (int i = 2; i < ids.length; i++) if (i != own) other |= ids[i];
            if (hasGlobal && own == 0 && other == 0) other = ids[onlySlot];
            out[1] = hasGlobal ? rawGlobal : (onlySlot != 0 ? slotAreaType(onlySlot) : AREA_GLOBAL);
            out[2] = own == 0 ? 0 : ids[own];
            out[3] = other != 0 ? other : 1;
        }
        if (out.length >= 5) out[4] = out[1];
        return true;
    }

    /**
     * One CarProperty at from..to (or a {1: CarProperty, ...} wrapper submessage): out[0] the property id, out[1] the
     * canonical area type (0 global, 2 window, 3 seat), out[2] the ORed area ids, out[3] any mixed-kind ids (0 when
     * well-formed), and when out.length >= 5, out[4] the decoded area type.
     */
    public static boolean property(byte[] b, int from, int to, int[] out) {
        try {
            if (decodeDirectProperty(b, from, to, out)) return true;
            int[] at = {from};
            long[] f = new long[4];
            int wrapFrom = -1, wrapTo = -1;
            while (next(b, at, to, f)) {
                if (f[0] == 1) {
                    if (f[1] != 2) return false;
                    wrapFrom = (int) f[2];
                    wrapTo = (int) f[3];
                }
            }
            return wrapFrom >= 0 && decodeDirectProperty(b, wrapFrom, wrapTo, out) && out[0] != 0;
        } catch (RuntimeException malformed) {
            return false;
        }
    }

    private static boolean areaCompatible(int decodedArea, int pairArea) {
        return decodedArea == AREA_GLOBAL || decodedArea == pairArea;
    }

    /**
     * The declared writable control pair a decoded property means in a layout: exact match first, then unambiguous
     * single-control fallback when bits == 0 (property-scoped) or bits is a non-empty subset of the sole control's bits.
     */
    public static int pair(int layout, int[] decoded) {
        return pair(presetSpec(layout), decoded, 0);
    }

    public static int pair(int layout, int[] decoded, int ventMask) {
        return pair(presetSpec(layout), decoded, ventMask);
    }

    public static int pair(int[] spec, int[] decoded, int ventMask) {
        int found = declaredPair(spec, decoded, ventMask);
        return found == PAIR_POWER && !hasPair(spec, PAIR_FAN) ? -1 : found;
    }

    private static int declaredPair(int[] spec, int[] decoded, int ventMask) {
        if (decoded[3] != 0 || decoded[0] == 0) return -1;
        int[] shown = declared(spec);
        for (int i = 0; i < shown.length; i++) {
            int pIdx = shown[i];
            int[] p = PAIRS[pIdx];
            if (propertyId(pIdx, ventMask) == decoded[0] && p[P_AREA] == decoded[1] && p[P_BITS] == decoded[2]) return pIdx;
        }
        int sole = -1, matches = 0;
        for (int i = 0; i < shown.length; i++) {
            if (propertyId(shown[i], ventMask) == decoded[0]) {
                sole = shown[i];
                matches++;
            }
        }
        if (matches == 1) {
            int[] p = PAIRS[sole];
            if (areaCompatible(decoded[1], p[P_AREA])
                    && (decoded[2] == 0 || (decoded[2] > 0 && (decoded[2] & ~p[P_BITS]) == 0))) return sole;
        }
        return -1;
    }

    /**
     * Bitmask of pairs in layout matched by decoded for 0x8003 subscriptions: 1<<PAIR_UNITS for the global read-only
     * temperature unit property, 1<<PAIR_IGNITION for IGNITION_STATE, 1<<pair when unambiguous, or
     * every declared zone of that property when bits == 0.
     */
    public static int pairsMask(int layout, int[] decoded) {
        return pairsMask(presetSpec(layout), decoded, 0);
    }

    public static int pairsMask(int layout, int[] decoded, int ventMask) {
        return pairsMask(presetSpec(layout), decoded, ventMask);
    }

    public static int pairsMask(int[] spec, int[] decoded, int ventMask) {
        if (isEmptyLayout(spec)) return 0;
        if (decoded[3] == 0 && decoded[0] == TEMPERATURE_DISPLAY_UNITS
                && decoded[1] == AREA_GLOBAL && decoded[2] == 0) return 1 << PAIR_UNITS;
        if (hasIgnition(layoutId(spec)) && decoded[3] == 0 && decoded[0] == IGNITION_STATE
                && decoded[1] == AREA_GLOBAL && decoded[2] == 0) return 1 << PAIR_IGNITION;
        if (decoded[0] == FAN_DIRECTION_AVAILABLE && decoded[3] == 0 && hasPair(spec, PAIR_DIRECTION)
                && (decoded[2] == 0 && areaCompatible(decoded[1], AREA_SEAT)
                    || decoded[1] == AREA_SEAT && decoded[2] == areaBits(PAIR_DIRECTION))) return 1 << PAIR_DIRECTIONS;
        int single = declaredPair(spec, decoded, ventMask);
        if (single >= 0) return 1 << single;
        if (decoded[3] != 0 || decoded[0] == 0 || decoded[2] != 0) return 0;
        int[] shown = declared(spec);
        int mask = 0;
        for (int i = 0; i < shown.length; i++) {
            int pIdx = shown[i];
            int[] p = PAIRS[pIdx];
            if (propertyId(pIdx, ventMask) == decoded[0] && areaCompatible(decoded[1], p[P_AREA])) mask |= 1 << pIdx;
        }
        return mask;
    }

    /**
     * 0x8003, the whole message with its two type bytes: from and to of every asked property go to spans. The count,
     * -1 when the body is not decodable, -2 when it asks for more than max.
     */
    public static int listeners(byte[] message, int[] spans, int max) {
        try {
            int[] at = {2};
            long[] f = new long[4];
            int n = 0;
            while (next(message, at, message.length, f)) {
                if (f[0] != 1) continue;
                if (f[1] != 2) return -1;
                if (n == max) return -2;
                spans[2 * n] = (int) f[2];
                spans[2 * n + 1] = (int) f[3];
                n++;
            }
            return n;
        } catch (RuntimeException malformed) {
            return -1;
        }
    }

    public static final int S_PROPERTY = 0, S_PROPERTY_END = 1, S_KIND = 2, S_VALUE = 3, S_ID = 4, S_ID_END = 5, S_WORDS = 6;

    /**
     * 0x8001, the whole message: out[S_PROPERTY..] the span of the property, out[S_KIND] which member of the value is
     * set (the field number 1..8, 0 none), out[S_VALUE] its number for an int (1), the IEEE bits for a float (2), 0 or 1
     * for a bool (3, -1 if noncanonical) and 0 for every other kind, out[S_ID..] the span of the request id or -1. The id is never read.
     * False when not decodable or when there is no property.
     */
    public static boolean setRequest(byte[] message, int[] out) {
        try {
            int[] at = {2}, inner = {0};
            long[] f = new long[4], g = new long[4];
            out[S_PROPERTY] = out[S_ID] = out[S_ID_END] = -1;
            out[S_KIND] = out[S_VALUE] = 0;
            while (next(message, at, message.length, f)) {
                if (f[0] >= 1 && f[0] <= 3 && f[1] != 2) return false;
                if (f[0] == 1) {
                    out[S_PROPERTY] = (int) f[2];
                    out[S_PROPERTY_END] = (int) f[3];
                } else if (f[0] == 3) {
                    out[S_ID] = (int) f[2];
                    out[S_ID_END] = (int) f[3];
                } else if (f[0] == 2) {
                    out[S_KIND] = out[S_VALUE] = 0;
                    inner[0] = (int) f[2];
                    int end = (int) f[3];
                    while (next(message, inner, end, g)) {
                        if (g[0] < 1 || g[0] > 8) continue;
                        out[S_KIND] = (int) g[0];
                        out[S_VALUE] = 0;
                        if (g[0] == 1 && g[1] == 0) out[S_VALUE] = (int) g[2];
                        else if (g[0] == 3 && g[1] == 0) out[S_VALUE] = g[2] == 0 ? 0 : g[2] == 1 ? 1 : -1;
                        else if (g[0] == 2 && g[1] == 5) {
                            int p = (int) g[2];
                            out[S_VALUE] = message[p] & 255 | (message[p + 1] & 255) << 8 | (message[p + 2] & 255) << 16 | message[p + 3] << 24;
                        } else if (g[0] <= 3) return false;
                    }
                }
            }
            return out[S_PROPERTY] >= 0;
        } catch (RuntimeException malformed) {
            return false;
        }
    }

    /** 0x8006, the whole message: the action number, 0 when none is given, -1 when not decodable. */
    public static int action(byte[] message) {
        try {
            int[] at = {2}, inner = {0};
            long[] f = new long[4], g = new long[4];
            int id = 0;
            while (next(message, at, message.length, f)) {
                if (f[0] != 1) continue;
                if (f[1] != 2) return -1;
                inner[0] = (int) f[2];
                while (next(message, inner, (int) f[3], g)) if (g[0] == 1 && g[1] == 0) id = (int) g[2];
            }
            return id;
        } catch (RuntimeException malformed) {
            return -1;
        }
    }

    // A "level" is a pair's value in the phone's own terms as one int: a temperature in half degrees Celsius (34..64),
    // the fan step 0..8, the fan direction as AOSP numbers it (1 face, 2 feet, 3 face and feet), a bool as 0 or 1, a seat
    // heat level 0..3 or an encoded cooling magnitude 4..6. -1: the car does not give that value now.
    // The words and operations are DiPO's (AaClimateMap, CarClimate.answer); kr-cpclimate's host tests run both sides.

    /** DiPO holds a second AA write back for 80 ms (CarClimate.AA_HOLD_MS); two AA operations are kept 100 ms apart */
    public static final int WRITE_GAP_MS = 100;
    /** at most this many fixed operations for one set request */
    public static final int MAX_OPERATIONS = 3;
    /** bit 30 of s[OPERABLE]: Korean NEEV.KOR isNewTempRange() == true (LO=16.5 C [33], HI=27.5 C [55]) */
    public static final int NEW_TEMP_BIT = 1 << 30;
    /** why a step cannot be taken now: the value is not readable, or the write mode or the car's state does not permit the operation */
    public static final int NO_VALUE = 7, NO_POLICY = 8;
    public static final int T_WRONG_KIND = -1, T_OUT_OF_RANGE = -2;
    public static final int STEP_OP = 0, STEP_EXPECTED = 1, STEP_NEXT = 2;

    public static int packDirect(int current, int goal) {
        return (current & 0xff) << 8 | (goal & 0xff);
    }

    /** A reply that can be read: all eighteen words and one of the three answered states. */
    public static boolean usable(int[] reply) {
        return reply != null && reply.length == DanpungAaClimateClient.REPLY_WORDS && reply[DanpungAaClimateClient.STATUS] >= 0
                && reply[DanpungAaClimateClient.STATUS] <= 2;
    }

    private static int seat(int pair) {
        int bits = PAIRS[pair][P_BITS];
        return bits == 1 ? 0 : bits == 4 ? 1 : bits == 16 ? 2 : 3;
    }

    private static int minHalf(int[] s) {
        return (s[DanpungAaClimateClient.OPERABLE] & NEW_TEMP_BIT) != 0 ? 33 : 34;
    }

    private static int maxHalf(int[] s) {
        return (s[DanpungAaClimateClient.OPERABLE] & NEW_TEMP_BIT) != 0 ? 55 : 64;
    }

    private static int halfDegrees(int word, int[] s) {
        return word >= minHalf(s) && word <= maxHalf(s) ? word : -1;
    }

    private static int flag(int word) {
        return word == 0 || word == 1 ? word : -1;
    }

    /**
     * The level of a declared pair in a usable reply, -1 when the car does not give it. A temperature outside the
     * declared range is not given. The passenger's temperature is the driver's while SYNC is on (the car holds no
     * second value then) and not given in driver-only. Vent modes 1, 2, 3 are face, face and feet, feet. Modes 4 and
     * 10 include defrost and are read-only. A rear seat has two levels, which the car numbers 1 and 3.
     */
    public static int level(int pair, int[] s) {
        return level(pair, s, 0, 0);
    }

    public static int level(int pair, int[] s, int ventMask, int vent2StepMask) {
        if (pair == PAIR_UNITS) return UNIT_CELSIUS;
        if (pair == PAIR_IGNITION) return IGNITION_ON;
        if (!actuator(pair)) return -1;
        switch (PAIRS[pair][P_ROW]) {
            case 0: return halfDegrees(s[DanpungAaClimateClient.TEMP_HALF_C], s);
            case 1:
                if (s[DanpungAaClimateClient.PASSENGER_TEMP_HALF_C] >= 0) return halfDegrees(s[DanpungAaClimateClient.PASSENGER_TEMP_HALF_C], s);
                return s[DanpungAaClimateClient.SYNC] == 1 && s[DanpungAaClimateClient.DRIVER_ONLY] == 0
                        ? halfDegrees(s[DanpungAaClimateClient.TEMP_HALF_C], s) : -1;
            case 2: return s[DanpungAaClimateClient.FAN] >= 0 && s[DanpungAaClimateClient.FAN] <= 8 ? s[DanpungAaClimateClient.FAN] : -1;
            case 3: {
                int mode = s[DanpungAaClimateClient.VENT_MODE];
                return mode == 1 ? 1 : mode == 2 ? 3 : mode == 3 ? 2 : mode == 4 ? 6 : mode == 10 ? 4 : -1;
            }
            case 4: return flag(s[DanpungAaClimateClient.AC]);
            case 5: return flag(s[DanpungAaClimateClient.AUTO]);
            case 6: return flag(s[DanpungAaClimateClient.RECIRCULATION]);
            case 7: return flag(s[DanpungAaClimateClient.SYNC]);
            case 8: return flag(s[DanpungAaClimateClient.FRONT_DEFROST]);
            case 9: return flag(s[DanpungAaClimateClient.REAR_DEFROST]);
            case 11: return s[DanpungAaClimateClient.FAN] >= 0 && s[DanpungAaClimateClient.FAN] <= 8
                    ? (s[DanpungAaClimateClient.FAN] > 0 ? 1 : 0) : -1;
            case 12: {
                int word = s[DanpungAaClimateClient.DRIVER_VENT + seat(pair)];
                return word >= 0 && word <= maxCooling(pair, vent2StepMask) ? coolingLevel(word) : -1;
            }
            case 13: {
                int steerMax = s[DanpungAaClimateClient.STEER_MAX];
                if (steerMax < 1 || steerMax > 2) return -1;
                int cap = maxValue(pair, ventMask, vent2StepMask);
                int eff = steerMax < cap ? steerMax : cap;
                int word = s[DanpungAaClimateClient.STEER_HEAT];
                return word >= 0 && word <= eff ? word : -1;
            }
            default: {
                int max = maxValue(pair, ventMask, vent2StepMask);
                int word = s[DanpungAaClimateClient.DRIVER_HEAT + seat(pair)];
                if (hasCooling(pair, ventMask)) {
                    int cool = s[DanpungAaClimateClient.DRIVER_VENT + seat(pair)];
                    if (cool > maxCooling(pair, vent2StepMask) || (cool > 0 && word > 0)) return -1;
                    if (coolingOnly(pair, ventMask)) return cool >= 0 ? coolingLevel(cool) : -1;
                    if (cool > 0) return coolingLevel(cool);
                    if (cool < 0 && word <= 0) return -1;
                }
                if (max == 3) return word >= 0 && word <= 3 ? word : -1;
                return word == 0 || word == 1 ? word : word == 3 ? 2 : -1;
            }
        }
    }

    public static int displayLevel(int pair, int[] s, int previous) {
        return displayLevel(pair, s, previous, 0, 0);
    }

    public static int displayLevel(int pair, int[] s, int previous, int ventMask, int vent2StepMask) {
        if (pair == PAIR_UNITS) return UNIT_CELSIUS;
        if (pair == PAIR_IGNITION) return IGNITION_ON;
        if (!actuator(pair)) return -1;
        int lv = level(pair, s, ventMask, vent2StepMask);
        if (lv >= 0) return lv;
        switch (PAIRS[pair][P_ROW]) {
            case 0:
                return previous >= minHalf(s) && previous <= maxHalf(s) ? previous : 44;
            case 1: {
                int d = halfDegrees(s[DanpungAaClimateClient.TEMP_HALF_C], s);
                if (d >= 0) return d;
                return previous >= minHalf(s) && previous <= maxHalf(s) ? previous : 44;
            }
            case 3:
                return -1; // No measured direction. Do not invent a face setting or repeat stale arrows.
            default:
                return 0;
        }
    }

    /** Which member of CarPropertyValue a pair's value is. */
    public static int kind(int pair) {
        if (pair == PAIR_UNITS || pair == PAIR_IGNITION) return VALUE_INT;
        if (!actuator(pair)) return VALUE_NONE;
        int type = PAIRS[pair][P_TYPE];
        return type == TYPE_FLOAT ? VALUE_FLOAT : type == TYPE_BOOL ? VALUE_BOOL : VALUE_INT;
    }

    /** A level as value() takes it: the IEEE bits of the degrees for a temperature, the number itself otherwise. */
    private static int coolingLevel(int magnitude) {
        return magnitude == 0 ? 0 : MAX_SEAT_LEVEL + magnitude;
    }

    public static int raw(int pair, int level) {
        if (seatPair(pair) && level > MAX_SEAT_LEVEL) return MAX_SEAT_LEVEL - level;
        if (pair == PAIR_UNITS || pair == PAIR_IGNITION) return level;
        if (!actuator(pair)) return 0;
        return PAIRS[pair][P_TYPE] == TYPE_FLOAT ? Float.floatToIntBits(level / 2f) : level;
    }

    /**
     * The level a set request asks for; kind and raw as setRequest() gives them. T_WRONG_KIND when the value is not of
     * the declared type, T_OUT_OF_RANGE when it is outside the declared range, not on a half degree, or not one of the
     * three fan directions the car can be stepped to.
     */
    public static int target(int pair, int kind, int raw) {
        return target(pair, kind, raw, 0, 0);
    }

    public static int target(int pair, int kind, int raw, int ventMask, int vent2StepMask) {
        if (!actuator(pair)) return T_OUT_OF_RANGE;
        int[] p = PAIRS[pair];
        if (kind != kind(pair)) return T_WRONG_KIND;
        if ((pair == PAIR_AUTO || pair == PAIR_POWER) && raw != 0 && raw != 1) return T_OUT_OF_RANGE;
        if (p[P_TYPE] == TYPE_BOOL) return raw != 0 ? 1 : 0;
        if (p[P_TYPE] == TYPE_FLOAT) {
            float deg = Float.intBitsToFloat(raw);
            // A Fahrenheit phone sends its converted endpoints (61 F = 16.11 C, 83 F = 28.33 C): 16.0 .. 28.5 is taken
            // and clamped to the declared LO and HI.
            if (deg != deg || Float.isInfinite(deg) || deg < p[P_MIN] / 10f - 0.5f || deg > p[P_MAX] / 10f + 1.0f)
                return T_OUT_OF_RANGE;
            int half = Math.round(deg * 2f);
            return half < p[P_MIN] / 5 ? p[P_MIN] / 5 : half > p[P_MAX] / 5 ? p[P_MAX] / 5 : half;
        }
        if (hasCooling(pair, ventMask) && raw < 0)
            return raw >= -maxCooling(pair, vent2StepMask) ? coolingLevel(-raw) : T_OUT_OF_RANGE;
        if (p[P_ROW] == 3) return raw >= 1 && raw <= 3 ? raw : T_OUT_OF_RANGE;
        int max = maxValue(pair, ventMask, vent2StepMask);
        return raw >= p[P_MIN] && raw <= max ? raw : T_OUT_OF_RANGE;
    }

    /** The drive policy: write modes 1 (parked) and 2 (moving in KR, MOVING_OPS = 0x1fffffffeL) permit ops 1..32, anything else none. */
    private static boolean policy(int op, int mode) {
        if (op <= 0 || op >= 64) return false;
        return mode == 1 || (mode == 2 && ((DanpungAaClimateClient.MOVING_OPS >>> op) & 1L) != 0);
    }

    /** May DiPO send this operation for this reply: the drive policy, and for the added toggle/vent ops (13..19, 27) their bit. */
    private static boolean permitted(int op, int[] s) {
        if (!policy(op, s[DanpungAaClimateClient.CAN_WRITE])) return false;
        if (op == DanpungAaClimateClient.POWER_TOGGLE && s[DanpungAaClimateClient.OPERABLE] < 0) return false;
        if (op == DanpungAaClimateClient.SET_VENT_MODE) {
            int bits = s[DanpungAaClimateClient.OPERABLE];
            // Older snapshots expose only the manual cycle bit. AUTO needs explicit direct permission.
            return bits >= 0 && ((bits & (1 << op)) != 0 || (s[DanpungAaClimateClient.AUTO] == 0
                    && (bits & (1 << DanpungAaClimateClient.VENT_NEXT)) != 0));
        }
        return op < DanpungAaClimateClient.FRONT_DEFROST_TOGGLE || op > DanpungAaClimateClient.POWER_TOGGLE
                || (s[DanpungAaClimateClient.OPERABLE] >> op & 1) != 0;
    }

    /** The operation a pair is moved with (direct target ops for temperatures, fan, vent mode, seat heat/vent, steering heat). */
    private static int operation(int pair, int ventMask) {
        switch (PAIRS[pair][P_ROW]) {
            case 0: return DanpungAaClimateClient.SET_DRIVER_TEMP;
            case 1: return DanpungAaClimateClient.SET_PASS_TEMP;
            case 2: return DanpungAaClimateClient.SET_FAN;
            case 3: return DanpungAaClimateClient.SET_VENT_MODE;
            case 4: return DanpungAaClimateClient.AC_TOGGLE;
            case 5: return DanpungAaClimateClient.AUTO_TOGGLE;
            case 6: return DanpungAaClimateClient.RECIRCULATION_TOGGLE;
            case 7: return DanpungAaClimateClient.SYNC_TOGGLE;
            case 8: return DanpungAaClimateClient.FRONT_DEFROST_TOGGLE;
            case 9: return DanpungAaClimateClient.REAR_DEFROST_TOGGLE;
            case 11: return DanpungAaClimateClient.POWER_TOGGLE;
            case 12: return DanpungAaClimateClient.SET_DRIVER_VENT + seat(pair);
            case 13: return DanpungAaClimateClient.SET_STEER_HEAT;
            default: return (coolingOnly(pair, ventMask) ? DanpungAaClimateClient.SET_DRIVER_VENT
                    : DanpungAaClimateClient.SET_DRIVER_HEAT) + seat(pair);
        }
    }

    /**
     * The enabled flags of the controls for a write mode: bit n set when the drive policy permits pair n's operation.
     * Only the write mode counts here.
     */
    public static int allowed(int mode) {
        return allowed(mode, 0);
    }

    public static int allowed(int mode, int ventMask) {
        int mask = 0;
        for (int pair = 0; pair < PAIRS.length; pair++)
            if (actuator(pair) && policy(operation(pair, ventMask), mode)) mask |= 1 << pair;
        return mask;
    }

    /** Drive policy plus live hardware capability gating (unequipped steer, single-zone pass/SYNC, rear seats). */
    public static int allowed(int mode, int ventMask, int[] s) {
        // Before SDP, the live STEER_MAX bounds the range. The session later
        // also enforces the range it actually announced to the phone.
        return allowed(mode, ventMask, s, 1 << STEP_STEER2_SHIFT);
    }

    static int allowed(int mode, int ventMask, int[] s, int stepMask) {
        int mask = allowed(mode, ventMask);
        if (s == null || s.length != DanpungAaClimateClient.REPLY_WORDS
                || level(PAIR_AUTO, s) < 0) mask &= ~(1 << PAIR_AUTO);
        if (s == null || s.length != DanpungAaClimateClient.REPLY_WORDS
                || level(PAIR_POWER, s) < 0 || s[DanpungAaClimateClient.OPERABLE] < 0
                || !permitted(DanpungAaClimateClient.POWER_TOGGLE, s)) mask &= ~(1 << PAIR_POWER);
        if (s == null || s.length != DanpungAaClimateClient.REPLY_WORDS) {
            mask &= ~((1 << PAIR_STEER_HEAT) | (1 << PAIR_REAR_DEF));
        } else {
            if (level(PAIR_STEER_HEAT, s, ventMask, stepMask) < 0) mask &= ~(1 << PAIR_STEER_HEAT);
            if (level(PAIR_REAR_DEF, s) < 0 || s[DanpungAaClimateClient.OPERABLE] < 0
                    || !permitted(DanpungAaClimateClient.REAR_DEFROST_TOGGLE, s)) mask &= ~(1 << PAIR_REAR_DEF);
            if (s[DanpungAaClimateClient.PASSENGER_TEMP_HALF_C] < 0
                    && s[DanpungAaClimateClient.DRIVER_ONLY] != 1) {
                mask &= ~(1 << 1);
            }
            if (s[DanpungAaClimateClient.SYNC] < 0) mask &= ~(1 << 7);
            int caps = s[DanpungAaClimateClient.SEAT_CAPS];
            if (caps >= 0) {
                for (int idx = 0; idx < 2; idx++) {
                    if ((caps & (1 << idx)) == 0) mask &= ~(1 << (15 + idx));
                    if (!coolingOnly(10 + idx, ventMask) && (caps & (1 << (DanpungAaClimateClient.CAPS_HEAT_SHIFT + idx))) == 0
                            && s[DanpungAaClimateClient.DRIVER_HEAT + idx] < 0) mask &= ~(1 << (10 + idx));
                }
            }
            if (s[DanpungAaClimateClient.REAR_LEFT_HEAT] < 0
                    && (caps & (1 << (DanpungAaClimateClient.CAPS_HEAT_SHIFT + 2))) == 0) {
                mask &= ~(1 << 12);
            }
            if (s[DanpungAaClimateClient.REAR_RIGHT_HEAT] < 0
                    && (caps & (1 << (DanpungAaClimateClient.CAPS_HEAT_SHIFT + 3))) == 0) {
                mask &= ~(1 << 13);
            }
        }
        return mask;
    }

    /**
     * One step of a pair from the level this reply shows towards target (the caller has seen that they differ):
     * out[STEP_OP] the fixed operation, out[STEP_EXPECTED] the reply word (or packDirect(current, carGoal)) DiPO compares
     * before it sends, out[STEP_NEXT] the level the next read must show. 0, or NO_VALUE, or NO_POLICY. Temperatures, fan,
     * vent direction, seat heat/vent and steering wheel heat all jump directly to target in one operation; bools are toggled.
     */
    public static int step(int pair, int target, int[] s, int[] out) {
        return step(pair, target, s, out, 0, 0);
    }

    public static int step(int pair, int target, int[] s, int[] out, int ventMask, int vent2StepMask) {
        if (!actuator(pair)) return NO_POLICY;
        int level = level(pair, s, ventMask, vent2StepMask);
        if (level < 0) return NO_VALUE;
        if (target < 0 || ((pair == PAIR_AUTO || pair == PAIR_POWER) && target > 1)) return NO_POLICY;
        int op, word, next, carGoal = target;
        switch (PAIRS[pair][P_ROW]) {
            case 0:
                if (target < minHalf(s) || target > maxHalf(s)) return NO_POLICY;
                op = DanpungAaClimateClient.SET_DRIVER_TEMP;
                word = DanpungAaClimateClient.TEMP_HALF_C;
                next = target;
                break;
            case 1:
                if (target < minHalf(s) || target > maxHalf(s)) return NO_POLICY;
                op = DanpungAaClimateClient.SET_PASS_TEMP;
                word = DanpungAaClimateClient.PASSENGER_TEMP_HALF_C;
                next = target;
                break;
            case 2:
                if (target < 0 || target > 8) return NO_POLICY;
                op = DanpungAaClimateClient.SET_FAN;
                word = DanpungAaClimateClient.FAN;
                next = target;
                break;
            case 3:
                if (target < 1 || target > 3 || s[DanpungAaClimateClient.VENT_MODE] < 1 || s[DanpungAaClimateClient.VENT_MODE] > 3)
                    return NO_POLICY;
                op = DanpungAaClimateClient.SET_VENT_MODE;
                word = DanpungAaClimateClient.VENT_MODE;
                carGoal = target == 1 ? 1 : target == 3 ? 2 : 3;
                next = target;
                break;
            case 4: op = DanpungAaClimateClient.AC_TOGGLE; word = DanpungAaClimateClient.AC; next = 1 - level; break;
            case 5: op = DanpungAaClimateClient.AUTO_TOGGLE; word = DanpungAaClimateClient.AUTO; next = 1 - level; break;
            case 6: op = DanpungAaClimateClient.RECIRCULATION_TOGGLE; word = DanpungAaClimateClient.RECIRCULATION; next = 1 - level; break;
            case 7: op = DanpungAaClimateClient.SYNC_TOGGLE; word = DanpungAaClimateClient.SYNC; next = 1 - level; break;
            case 8: op = DanpungAaClimateClient.FRONT_DEFROST_TOGGLE; word = DanpungAaClimateClient.FRONT_DEFROST; next = 1 - level; break;
            case 9: op = DanpungAaClimateClient.REAR_DEFROST_TOGGLE; word = DanpungAaClimateClient.REAR_DEFROST; next = 1 - level; break;
            case 11: op = DanpungAaClimateClient.POWER_TOGGLE; word = DanpungAaClimateClient.FAN; next = 1 - level; break;
            case 13: {
                int steerMax = s[DanpungAaClimateClient.STEER_MAX];
                int cap = maxValue(pair, ventMask, vent2StepMask);
                int eff = steerMax < cap ? steerMax : cap;
                if (eff < 1 || target < 0 || target > eff) return NO_POLICY;
                op = DanpungAaClimateClient.SET_STEER_HEAT;
                word = DanpungAaClimateClient.STEER_HEAT;
                carGoal = target;
                next = target;
                break;
            }
            default: {
                int max = maxValue(pair, ventMask, vent2StepMask);
                int wire = raw(pair, target);
                if (wire < 0 || (wire == 0 && (coolingOnly(pair, ventMask) || level > MAX_SEAT_LEVEL))) {
                    if (!hasCooling(pair, ventMask) || wire < -maxCooling(pair, vent2StepMask)) return NO_POLICY;
                    op = DanpungAaClimateClient.SET_DRIVER_VENT + seat(pair);
                    word = DanpungAaClimateClient.DRIVER_VENT + seat(pair);
                    carGoal = -wire;
                    next = target;
                    break;
                }
                if (target < 0 || target > max) return NO_POLICY;
                op = DanpungAaClimateClient.SET_DRIVER_HEAT + seat(pair);
                word = DanpungAaClimateClient.DRIVER_HEAT + seat(pair);
                carGoal = max == 2 && target == 2 ? 3 : target;
                next = target;
                break;
            }
        }
        // The passenger's temperature shown under SYNC is the driver's: there is no word of its own to step from.
        if (s[word] < 0) return NO_VALUE;
        if (!permitted(op, s)) return NO_POLICY;
        out[STEP_OP] = op;
        out[STEP_EXPECTED] = op >= DanpungAaClimateClient.SET_DRIVER_TEMP ? packDirect(s[word], carGoal) : s[word];
        out[STEP_NEXT] = next;
        return 0;
    }

    /**
     * How many operations one request for a pair may use: three, and two for a 2-step seat or steering wheel heater.
     */
    public static int limit(int pair) {
        return limit(pair, 0, 0);
    }

    public static int limit(int pair, int ventMask, int vent2StepMask) {
        if (!actuator(pair)) return 0;
        int row = PAIRS[pair][P_ROW];
        if (row == 13) return 2;
        return (row == 10 || row == 12) && maxValue(pair, ventMask, vent2StepMask) == 2 ? 2 : MAX_OPERATIONS;
    }

}
