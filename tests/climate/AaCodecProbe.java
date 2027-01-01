// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import kr.danpung.dnative.DAaBridge;
import static kr.danpung.DanpungCcProto.*;

/** Host adapters for inspecting the production Rust wire codec in isolation.
 * These helpers never belong to the vehicle's GPM service. Live frame paths
 * use DanpungCcProto directly, including overloads used from this fixture. */
public final class AaCodecProbe {
    private AaCodecProbe() {}

    // Host JNI entry points only. The Android DSO registers the live batch paths.
    private static native int nativeReadControl(int kind, byte[] packet, int from, int to, int[] words, int limit);
    private static native int nativeControlMatch(int[] spec, int id, int area, int bits, int mixed, boolean set);
    private static native int nativeControlLevel(int pair, int[] input, int previous, int vent, int steps, boolean display);
    private static native int nativeControlPlan(int pair, int target, int[] input, int vent, int steps, int[] out);
    private static native int nativeControlTarget(int pair, int kind, int raw, int vent, int steps);
    private static native int nativeControlLimit(int pair, int vent, int steps);
    private static native boolean nativeControlCatalog(int[] out);
    private static native int nativeControlRaw(int pair, int level);

    // Published atomically after the first successful native load. The catalog depends
    // only on the protocol version. Session-specific ranges always use the live masks.
    private static volatile int[] catalog;

    static int field(int pair, int column) {
        if (pair < 0 || pair >= LISTENER_SLOTS) return 0;
        int[] table = catalog;
        if (table == null) {
            table = new int[LISTENER_SLOTS * 3];
            if (!nativeControlCatalog(table)) return 0;
            catalog = table;
        }
        return table[pair * 3 + column];
    }

    public static int propertyId(int pair, int ventMask) { return field(pair, 0); }
    static int areaBits(int pair) { return field(pair, 1); }

    private static int match(int[] spec,int[] property,boolean set) {
        if(property==null || property.length<4)return 0;
        return nativeControlMatch(spec,property[0],property[1],property[2],property[3],set);
    }

    /** Same grammar as DCore. The manager independently checks its editable representation. */
    public static int[] parseLayout(String raw) {
        if (raw == null || raw.length() == 0 || raw.length() > MAX_SPEC_LENGTH) return null;
        byte[] bytes = raw.getBytes(java.nio.charset.Charset.forName("UTF-8"));
        return DAaBridge.nativeControlLayout(bytes, bytes.length);
    }

    public static boolean isValidLayoutSpec(String raw) {
        return parseLayout(raw) != null;
    }

    public static int[] resolveLayout(String raw) {
        int[] parsed = parseLayout(raw);
        return parsed != null ? parsed : presetSpec(1);
    }

    public static int smartSeatMask(int[] spec) { return query(spec, 1, 0); }
    public static boolean hasPair(int[] spec, int pair) { return query(spec, 4, pair) == 1; }
    public static boolean hasTemperature(int[] spec) { return query(spec, 5, 0) == 1; }
    private static int info(int[] spec, int slot) {
        int[] facts = DAaBridge.nativeControlInfo(spec);
        return facts == null ? 0 : facts[slot];
    }

    public static int leftCount(int[] spec) { return info(spec, INFO_LEFT); }
    public static int rightCount(int[] spec) { return info(spec, INFO_RIGHT); }
    public static int specFingerprint(int[] spec) { return info(spec, INFO_FP); }
    public static boolean needsSeed(int[] spec) { return spec == null || (info(spec, INFO_SEED) & 1) != 0; }

    static int side(int layout, int pair) {
        return side(presetSpec(layout), pair);
    }

    public static int side(int[] spec, int pair) {
        int mask = info(spec != null && spec.length > SPEC_HEAD ? spec : presetSpec(1), INFO_SIDE);
        return ((mask >> pair) & 1) != 0 ? SIDE_DRIVER : SIDE_PASSENGER;
    }

    static int[] controls(int layout) {
        return controls(presetSpec(layout));
    }

    public static int[] controls(int[] spec) {
        int[] facts = DAaBridge.nativeControlInfo(spec == null || spec.length < SPEC_HEAD ? presetSpec(1) : spec);
        return facts == null ? new int[0] : java.util.Arrays.copyOfRange(facts, INFO_HEAD, facts.length);
    }

    public static byte[] property(int pair) { return DanpungCcProto.property(pair, 0); }

    public static byte[] unitsProperty() { return property(PAIR_UNITS); }
    public static byte[] ignitionProperty() { return property(PAIR_IGNITION); }

    public static byte[] value(int kind, int raw) {
        if (kind < VALUE_INT || kind > VALUE_BOOL) throw new IllegalArgumentException("value kind");
        return DAaBridge.nativeControlEvent(null, 0, 0, kind, raw, 0);
    }

    /** Discovery and LISTEN include companions without a standalone PRIMARY control. */
    public static int[] declared(int[] spec) {
        int mask = info(spec, INFO_DECLARED);
        int[] out = new int[Integer.bitCount(mask)];
        int n = 0;
        for (int pair = 0; pair < LISTENER_SLOTS; pair++) {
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
        return info(spec, INFO_CONFIGS);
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
        return DAaBridge.nativeControlDescription(1, spec, enabled, ventMask, 0);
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
        return DAaBridge.nativeControlDescription(2, spec, enabled, ventMask, vent2StepMask);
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
        return DAaBridge.nativeControlDescription(SERVICE, spec, initialEnabled, ventMask, vent2StepMask);
    }

    private static final java.nio.charset.Charset ASCII = java.nio.charset.Charset.forName("US-ASCII");

    // Independent reference for the service mark and hex envelope. The live
    // constructor consumes one Rust result, never this inspected byte array.
    public static String name(int[] spec, int vent, int steps, int enabled) {
        byte[] body = entry(spec, vent, steps, enabled);
        if (body == null) return null;
        StringBuilder result = new StringBuilder("dpcc1:");
        for (byte b : body) result.append(Integer.toHexString(256 | (b & 255)).substring(1));
        return result.toString();
    }

    public static boolean nameOk(String name) {
        if (name == null || !name.startsWith("dpcc1:") || name.length() > 60006) return false;
        byte[] hex = name.substring(6).getBytes(ASCII);
        return nativeReadControl(14, hex, 0, hex.length, null, 0) == 1;
    }

    static int observedLayout(int shown, int vent, boolean noSeed) {
        return DAaBridge.projection(87, new int[]{shown, vent, noSeed ? 1 : 0}, null, 0, 0);
    }

    static int[] session(int[] spec, int[] seed, int seat) {
        int[] row = new int[DanpungCarControl.SESSION_WORDS];
        byte[] body = DAaBridge.nativeControlSession(spec, seed, seat, row);
        if (body == null) return null;
        String expected = name(spec, row[0], row[1], row[2]);
        if (!nameOk(expected) || !expected.equals(new String(body, ASCII)))
            throw new AssertionError("AA session entry");
        int[] info = DAaBridge.nativeControlInfo(spec);
        int[] expectedRow = {row[0], row[1], row[2], row[3], row[2] & row[3],
                observedLayout(row[3], row[0], seed == null), (body.length-6)/2, info[INFO_CONFIGS],
                layoutId(spec), info[INFO_FP], info[INFO_LEFT], info[INFO_RIGHT], isCompactFan(spec) ? 1 : 0,
                row[0] >>> 4, seed == null ? -1 : seed[DanpungAaClimateClient.SEAT_CAPS],
                seed == null ? DanpungAaClimateClient.AMBIENT_UNKNOWN : seed[DanpungAaClimateClient.AMBIENT_HALF_C],
                Math.min(35, Math.max(0, seat))};
        if (!java.util.Arrays.equals(row, expectedRow)) throw new AssertionError("AA session evidence");
        return row;
    }

    public static String name(int layout) {
        return name(presetSpec(layout), 0, 0);
    }

    public static String name(int layout, int ventMask, int vent2StepMask) {
        return name(presetSpec(layout), ventMask, vent2StepMask);
    }

    public static String name(int[] spec, int ventMask, int vent2StepMask) {
        return name(spec, ventMask, vent2StepMask, ALL);
    }

    /**
     * 0x8004 for a decoded 0x8003: one result per asked property, {1: the property exactly as the phone wrote it,
     * 2: status}. spans holds from and to of each property inside request.
     */
    public static byte[] listenersResponse(byte[] request, int[] spans, int count, int[] status) {
        return DAaBridge.nativeControlReply(LISTEN_RESPONSE, request, spans, status, count);
    }

    /** CarPropertyInt32Array.values uses the packed array oneof member. */
    static byte[] directionsEvent(byte[] requested) {
        return changeEvent(requested, 0, requested.length, 6, 0, AVAILABLE);
    }

    public static byte[] groupUpdate(int layout, int enabled) {
        return groupUpdate(layout, enabled, 0);
    }

    public static byte[] groupUpdate(int layout, int enabled, int ventMask) {
        return layoutKnown(layout) ? DanpungCcProto.groupUpdate(presetSpec(layout), enabled, ventMask) : null;
    }

    /** [property ID, area type, area bits, mixed-area bits, area type, inner start, inner end]. */
    public static boolean property(byte[] b, int from, int to, int[] out) {
        return nativeReadControl(0, b, from, to, out, 0) == 1;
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
        int mask = match(spec, decoded, true);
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
        return match(spec, decoded, false);
    }

    /**
     * 0x8003, the whole message with its two type bytes: from and to of every asked property go to spans. The count,
     * -1 when the body is not decodable, -2 when it asks for more than max.
     */
    public static int listeners(byte[] message, int[] spans, int max) {
        return message == null ? -1 : nativeReadControl(LISTEN_REQUEST, message, 0, message.length, spans, max);
    }

    /**
     * 0x8001, the whole message: out[S_PROPERTY..] the span of the property, out[S_KIND] which member of the value is
     * set (the field number 1..8, 0 none), out[S_VALUE] its number for an int (1), the IEEE bits for a float (2), 0 or 1
     * for a bool (3, -1 if noncanonical) and 0 for every other kind, out[S_ID..] the span of the request id or -1. The id is never read.
     * False when not decodable or when there is no property.
     */
    public static boolean setRequest(byte[] message, int[] out) {
        return message != null && nativeReadControl(SET_REQUEST, message, 0, message.length, out, 0) == 1;
    }

    /** 0x8006, the whole message: the action number, 0 when none is given, -1 when not decodable. */
    public static int action(byte[] message) {
        return message == null ? -1 : nativeReadControl(ACTION, message, 0, message.length, null, 0);
    }

    public static int packDirect(int current, int goal) {
        return (current & 0xff) << 8 | (goal & 0xff);
    }

    public static int level(int pair, int[] s) { return level(pair, s, 0, 0); }

    public static int level(int pair, int[] s, int ventMask, int steps) {
        return nativeControlLevel(pair, s, -1, ventMask, steps, false);
    }

    public static int displayLevel(int pair, int[] s, int previous) {
        return displayLevel(pair, s, previous, 0, 0);
    }

    public static int displayLevel(int pair, int[] s, int previous, int ventMask, int steps) {
        return nativeControlLevel(pair, s, previous, ventMask, steps, true);
    }

    public static int kind(int pair) {
        return field(pair, 2);
    }

    /** Signed seat cooling or raw IEEE temperature in a CarPropertyValue. */
    public static int raw(int pair, int level) {
        return nativeControlRaw(pair, level);
    }

    public static int target(int pair, int kind, int raw) {
        return target(pair, kind, raw, 0, 0);
    }

    public static int target(int pair, int kind, int raw, int ventMask, int steps) {
        return nativeControlTarget(pair, kind, raw, ventMask, steps);
    }

    public static int allowed(int mode) { return allowed(mode, 0); }

    /** Drive policy before applying hardware and reading constraints. */
    public static int allowed(int mode, int ventMask) {
        return Math.max(0, query(null, 7, mode));
    }

    public static int allowed(int mode, int ventMask, int[] s) {
        return allowed(mode, ventMask, s, 1 << STEP_STEER2_SHIFT);
    }

    static int allowed(int mode, int ventMask, int[] s, int stepMask) {
        if (s != null && s.length != DanpungAaClimateClient.REPLY_WORDS) s = null;
        return Math.max(0, DAaBridge.nativeControlSnapshot(mode, s, ventMask, stepMask, -1, null));
    }

    public static int step(int pair, int target, int[] s, int[] out) {
        return step(pair, target, s, out, 0, 0);
    }

    /** Three words receive a valid command only. Five also receive the measured level and retry
     * limit on refusal, with an empty command. MAX A/C uses eight words, including the original
     * and expected composite settings and the actuator to poll. Always check the reason code. */
    public static int step(int pair, int target, int[] s, int[] out, int ventMask, int steps) {
        return nativeControlPlan(pair, target, s, ventMask, steps, out);
    }

    public static int limit(int pair) { return limit(pair, 0, 0); }

    public static int limit(int pair, int ventMask, int steps) {
        return nativeControlLimit(pair, ventMask, steps);
    }
}
