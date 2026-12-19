package kr.danpung;

import kr.danpung.dnative.DAaBridge;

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
    static final int DIRECTION_COUNT = 3;
    public static final int SIDE_DRIVER = 2, SIDE_PASSENGER = 1;
    /** kinds of a decoded or encoded value: the field number of the one-of in CarPropertyValue (0 none) */
    public static final int VALUE_NONE = 0, VALUE_INT = 1, VALUE_FLOAT = 2, VALUE_BOOL = 3;
    // Published atomically after the first successful native load. The catalog depends
    // only on the protocol version. Session-specific ranges always use the live masks.
    private static volatile int[] catalog;

    private static int field(int pair, int column) {
        if (pair < 0 || pair >= LISTENER_SLOTS) return 0;
        int[] table = catalog;
        if (table == null) {
            table = new int[LISTENER_SLOTS * 3];
            if (!DAaBridge.controlCatalog(table)) return 0;
            catalog = table;
        }
        return table[pair * 3 + column];
    }

    /** every pair enabled */
    public static final int ALL = 0x3ffff;
    /** Flat compiled layout spec header slots (no inner class to preserve GPM-only DEX symbol inventory). */
    public static final int SPEC_ID = 0, SPEC_DRIVER_MASK = 1, SPEC_SMART_SEAT_MASK = 2, SPEC_FLAGS = 3, SPEC_HEAD = 4;
    public static final int FLAG_FAN_COMPACT = 1;
    // Old AUTO/POWER-only layouts stay empty even after both hidden properties are restored.
    private static final int FLAG_MIGRATED_EMPTY = 2;
    public static final int MAX_SPEC_LENGTH = 200, MAX_LAYOUT_CONTROLS = 20;
    private static final char[] HEX = {'0', '1', '2', '3', '4', '5', '6', '7', '8', '9', 'a', 'b', 'c', 'd', 'e', 'f'};

    private DanpungCcProto() {
    }

    static boolean layoutKnown(int layout) {
        return layout >= 1 && layout <= 7;
    }

    public static int[] presetSpec(int layout) {
        return DAaBridge.controlLayout(null, layoutKnown(layout) ? layout : 1);
    }

    /** Same grammar as DCore. The manager independently checks its editable representation. */
    public static int[] parseLayout(String raw) {
        if (raw == null || raw.length() == 0 || raw.length() > MAX_SPEC_LENGTH) return null;
        byte[] bytes = raw.getBytes(java.nio.charset.Charset.forName("UTF-8"));
        return DAaBridge.controlLayout(bytes, bytes.length);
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
        // Fixed heat + ventilation share a property. A ventilation-only option
        // must not lose the only usable control when the entries are merged.
        int combined = 0;
        for (int i = 0; i < 2; i++) if (fixedPair(spec, i)) combined |= (1 << i) & caps;
        selected |= combined & ~heaters;
        int cooling = selected | combined;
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

    public static int specFingerprint(int[] spec) {
        return spec == null ? 0 : DAaBridge.controlFingerprint(spec);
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
        int[] source = spec != null && spec.length > SPEC_HEAD ? spec : presetSpec(1);
        int mask = source == null ? 0 : source[SPEC_DRIVER_MASK];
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
        return controls(presetSpec(layout));
    }

    public static int[] controls(int[] spec) {
        if (spec == null || spec.length < SPEC_HEAD) spec = presetSpec(1);
        if (spec == null) return new int[0];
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

    public static int propertyId(int pair, int ventMask) { return field(pair, 0); }
    static int areaBits(int pair) { return field(pair, 1); }

    // Discovery, response and change-event construction live in libDAA.so.
    public static byte[] property(int pair) { return property(pair, 0); }

    public static byte[] property(int pair, int ventMask) {
        return DAaBridge.controlDescription(0, null, pair, ventMask, 0);
    }

    public static byte[] unitsProperty() { return property(PAIR_UNITS); }
    public static byte[] ignitionProperty() { return property(PAIR_IGNITION); }

    public static byte[] value(int kind, int raw) {
        if (kind < VALUE_INT || kind > VALUE_BOOL) throw new IllegalArgumentException("value kind");
        return DAaBridge.controlEvent(null, 0, 0, kind, raw, 0);
    }

    /** Discovery and LISTEN include companions without a standalone PRIMARY control. */
    public static int[] declared(int[] spec) {
        int[] shown = controls(spec);
        if (shown.length == 0) return new int[0];
        int mask = 1 << PAIR_POWER;
        if (isCompactFan(spec) && hasPair(spec, PAIR_FAN)) mask |= 1 << PAIR_AUTO;
        for (int i = 0; i < shown.length; i++) mask |= 1 << shown[i];
        int[] out = new int[Integer.bitCount(mask)];
        int n = 0;
        for (int pair = 0; pair < PAIR_UNITS; pair++) {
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
        return n + 2 + (hasPair(spec, PAIR_DIRECTION) ? 1 : 0);
    }

    /**
     * CarControlGroup PRIMARY of a layout (1..7 or compiled spec): {1: 1, 2: the controls}. Returns null for an unknown preset id.
     * enabled has bit n set when pair n may be pressed.
     */
    public static byte[] group(int layout, int enabled) {
        return group(layout, enabled, 0);
    }

    public static byte[] group(int layout, int enabled, int ventMask) {
        if (!layoutKnown(layout)) return null;
        return group(presetSpec(layout), enabled, ventMask);
    }

    public static byte[] group(int[] spec, int enabled, int ventMask) {
        return DAaBridge.controlDescription(1, spec, enabled, ventMask, 0);
    }

    /** The content of the car control service: {1: property configurations, 2: PRIMARY control group}. */
    public static byte[] descriptor(int layout, int enabled) {
        return descriptor(presetSpec(layout), enabled, 0, 0);
    }

    public static byte[] descriptor(int layout, int enabled, int ventMask, int vent2StepMask) {
        return descriptor(presetSpec(layout), enabled, ventMask, vent2StepMask);
    }

    public static byte[] descriptor(int[] spec, int enabled, int ventMask, int vent2StepMask) {
        if (spec == null || spec.length < SPEC_HEAD) spec = presetSpec(1);
        return DAaBridge.controlDescription(2, spec, enabled, ventMask, vent2StepMask);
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
        if (spec == null || spec.length < SPEC_HEAD) spec = presetSpec(1);
        return DAaBridge.controlDescription(SERVICE, spec, initialEnabled, ventMask, vent2StepMask);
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
        if (name == null || !name.startsWith(MARK)) return false;
        int start = MARK.length(), digits = name.length() - start;
        if (digits < 8 || (digits & 1) != 0 || digits > 60000 || !name.startsWith("0a", start)) return false;
        // Independent envelope check at the TX boundary. 30,000 bytes need at most three length bytes.
        int length = 0, shift = 0, octet = 0, payload = -1;
        for (int i = start + 2; i < name.length(); i++) {
            char c = name.charAt(i);
            int nibble = c >= '0' && c <= '9' ? c - '0' : c >= 'a' && c <= 'f' ? c - 'a' + 10 : -1;
            if (nibble < 0) return false;
            if (payload >= 0) continue;
            if (((i - start) & 1) == 0) { octet = nibble << 4; continue; }
            octet |= nibble;
            length |= (octet & 127) << shift;
            if (octet < 128) payload = i + 1;
            else if ((shift += 7) > 14) return false;
        }
        return payload >= 0 && length * 2 == name.length() - payload && name.startsWith("080d", payload);
    }

    /**
     * 0x8004 for a decoded 0x8003: one result per asked property, {1: the property exactly as the phone wrote it,
     * 2: status}. spans holds from and to of each property inside request.
     */
    public static byte[] listenersResponse(byte[] request, int[] spans, int count, int[] status) {
        return DAaBridge.controlReply(LISTEN_RESPONSE, request, spans, status, count);
    }

    /**
     * 0x8005: {1: property (bytes from..to of source, as the phone asked for it), 2: value, 3: status}. An unavailable
     * property (status 2) carries no value: give VALUE_NONE.
     */
    public static byte[] changeEvent(byte[] source, int from, int to, int kind, int raw, int status) {
        return source == null ? null : DAaBridge.controlEvent(source, from, to, kind, raw, status);
    }

    /** CarPropertyInt32Array.values uses the packed array oneof member. */
    static byte[] directionsEvent(byte[] requested) {
        return changeEvent(requested, 0, requested.length, 6, 0, AVAILABLE);
    }

    /** 0x8002: {1: property as asked, 2: status, 3: the request id as it came, when there was one}. No error code. */
    public static byte[] setResponse(byte[] request, int[] parsed, int status) {
        return DAaBridge.controlReply(SET_RESPONSE, request, parsed, null, status);
    }

    /** 0x8007: {1: the PRIMARY group of the layout}. */
    public static byte[] groupUpdate(int layout, int enabled) {
        return groupUpdate(layout, enabled, 0);
    }

    public static byte[] groupUpdate(int layout, int enabled, int ventMask) {
        return layoutKnown(layout) ? groupUpdate(presetSpec(layout), enabled, ventMask) : null;
    }

    public static byte[] groupUpdate(int[] spec, int enabled, int ventMask) {
        return DAaBridge.controlDescription(GROUP_UPDATE, spec, enabled, ventMask, 0);
    }

    /** [property ID, area type, area bits, mixed-area bits, area type, inner start, inner end]. */
    public static boolean property(byte[] b, int from, int to, int[] out) {
        return DAaBridge.readControl(0, b, from, to, out, 0) == 1;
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
        int mask = DAaBridge.controlMatch(spec, decoded, true);
        return Integer.bitCount(mask) == 1 ? Integer.numberOfTrailingZeros(mask) : -1;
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
        return DAaBridge.controlMatch(spec, decoded, false);
    }

    // Header [count, accepted], followed by [property, area, bits, mask, echoFrom, echoTo].
    static final int LISTEN_HEADER = 2, LISTEN_WORDS = 6, MAX_LISTENERS = 64;

    static byte[] subscribe(byte[] packet, int[] spec, int[] out) {
        if (out == null || out.length < LISTEN_HEADER) return null;
        out[0] = -1;
        return DAaBridge.controlListen(packet, spec, out);
    }

    /**
     * 0x8003, the whole message with its two type bytes: from and to of every asked property go to spans. The count,
     * -1 when the body is not decodable, -2 when it asks for more than max.
     */
    public static int listeners(byte[] message, int[] spans, int max) {
        return message == null ? -1 : DAaBridge.readControl(LISTEN_REQUEST, message, 0, message.length, spans, max);
    }

    public static final int S_PROPERTY = 0, S_PROPERTY_END = 1, S_KIND = 2, S_VALUE = 3, S_ID = 4, S_ID_END = 5, S_WORDS = 6;
    static final int S_PROPERTY_ID = 6, S_BITS = 7, S_PAIR = 8, S_TARGET = 9, COMMAND_WORDS = 10;

    /**
     * 0x8001, the whole message: out[S_PROPERTY..] the span of the property, out[S_KIND] which member of the value is
     * set (the field number 1..8, 0 none), out[S_VALUE] its number for an int (1), the IEEE bits for a float (2), 0 or 1
     * for a bool (3, -1 if noncanonical) and 0 for every other kind, out[S_ID..] the span of the request id or -1. The id is never read.
     * False when not decodable or when there is no property.
     */
    public static boolean setRequest(byte[] message, int[] out) {
        return message != null && DAaBridge.readControl(SET_REQUEST, message, 0, message.length, out, 0) == 1;
    }

    /** 0x8006, the whole message: the action number, 0 when none is given, -1 when not decodable. */
    public static int action(byte[] message) {
        return message == null ? -1 : DAaBridge.readControl(ACTION, message, 0, message.length, null, 0);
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

    /** A complete DCC4 reply with one of the three answered states. */
    public static boolean usable(int[] reply) {
        return reply != null && reply.length == DanpungAaClimateClient.REPLY_WORDS && reply[DanpungAaClimateClient.STATUS] >= 0
                && reply[DanpungAaClimateClient.STATUS] <= 2;
    }

    public static int level(int pair, int[] s) { return level(pair, s, 0, 0); }

    public static int level(int pair, int[] s, int ventMask, int steps) {
        if (pair == PAIR_UNITS) return UNIT_CELSIUS;
        if (pair == PAIR_IGNITION) return IGNITION_ON;
        return DAaBridge.controlLevel(pair, s, -1, ventMask, steps, false);
    }

    public static int displayLevel(int pair, int[] s, int previous) {
        return displayLevel(pair, s, previous, 0, 0);
    }

    public static int displayLevel(int pair, int[] s, int previous, int ventMask, int steps) {
        if (pair == PAIR_UNITS || pair == PAIR_IGNITION) return level(pair, s);
        return DAaBridge.controlLevel(pair, s, previous, ventMask, steps, true);
    }

    public static int kind(int pair) {
        return pair == PAIR_DIRECTIONS ? VALUE_NONE : field(pair, 2);
    }

    /** Signed seat cooling or raw IEEE temperature in a CarPropertyValue. */
    public static int raw(int pair, int level) {
        if (pair < 0 || pair > PAIR_IGNITION) return 0;
        if (seatPair(pair) && level > MAX_SEAT_LEVEL) return MAX_SEAT_LEVEL - level;
        return pair <= 1 ? Float.floatToIntBits(level / 2f) : level;
    }

    public static int target(int pair, int kind, int raw) {
        return target(pair, kind, raw, 0, 0);
    }

    public static int target(int pair, int kind, int raw, int ventMask, int steps) {
        return DAaBridge.controlTarget(pair, kind, raw, ventMask, steps);
    }

    public static int allowed(int mode) { return allowed(mode, 0); }

    /** Drive policy before applying hardware and reading constraints. */
    public static int allowed(int mode, int ventMask) {
        return mode == 1 || mode == 2 ? ALL : 0;
    }

    public static int allowed(int mode, int ventMask, int[] s) {
        return allowed(mode, ventMask, s, 1 << STEP_STEER2_SHIFT);
    }

    static int allowed(int mode, int ventMask, int[] s, int stepMask) {
        if (s != null && s.length != DanpungAaClimateClient.REPLY_WORDS) s = null;
        return Math.max(0, DAaBridge.controlSnapshot(mode, s, ventMask, stepMask, -1, null));
    }

    public static int step(int pair, int target, int[] s, int[] out) {
        return step(pair, target, s, out, 0, 0);
    }

    /** Three words receive a valid command only. Five also receive the measured level and retry
     * limit on refusal, with an empty command. The worker must always check the reason code. */
    public static int step(int pair, int target, int[] s, int[] out, int ventMask, int steps) {
        return DAaBridge.controlPlan(pair, target, s, ventMask, steps, out);
    }

    public static int limit(int pair) { return limit(pair, 0, 0); }

    public static int limit(int pair, int ventMask, int steps) {
        return DAaBridge.controlLimit(pair, ventMask, steps);
    }
}
