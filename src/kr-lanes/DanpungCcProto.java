// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import kr.danpung.dnative.DAaBridge;

/** Only the channel 13 Android ABI is installed. Rust serializes each message.
 * Host-only codec probes are in tests/climate/AaCodecProbe.java. */
public final class DanpungCcProto {
    public static final int SERVICE = 13;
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
    static final int PAIR_DIRECTION = 3, PAIR_DIRECTIONS = 20, PAIR_MAX_AC = 21, LISTENER_SLOTS = PAIR_MAX_AC + 1;
    static final int FLAG_SMART_WHEEL = 4; // SMART_WHEEL in a user layout
    static final int FLAG_USE_MAX_AC = 8; // only on the session's private copy
    static final int PAIR_REAR_DEF = 9, PAIR_STEER_HEAT = 17;
    public static final int AREA_GLOBAL = 0, AREA_WINDOW = 2, AREA_SEAT = 3;
    public static final int TYPE_BOOL = 1, TYPE_INT = 2, TYPE_FLOAT = 4;
    public static final int ACCESS_NONE = 0, ACCESS_READ = 1, ACCESS_WRITE = 2, ACCESS_READ_WRITE = 3;
    public static final int WIRE_TYPE_INT = 1, WIRE_TYPE_BOOL = 2, WIRE_TYPE_FLOAT = 3;
    public static final int SIDE_DRIVER = 2, SIDE_PASSENGER = 3;
    /** kinds of a decoded or encoded value: the field number of the one-of in CarPropertyValue (0 none) */
    public static final int VALUE_NONE = 0, VALUE_INT = 1, VALUE_FLOAT = 2, VALUE_BOOL = 3;

    /** every pair enabled */
    public static final int ALL = 0x3ffff;
    /** Flat compiled layout spec header slots (no inner class to preserve GPM-only DEX symbol inventory). */
    public static final int SPEC_ID = 0, SPEC_DRIVER_MASK = 1, SPEC_SMART_SEAT_MASK = 2, SPEC_FLAGS = 3, SPEC_HEAD = 4;
    public static final int FLAG_FAN_COMPACT = 1;
    public static final int MAX_SPEC_LENGTH = 200, MAX_LAYOUT_CONTROLS = 20;
    private DanpungCcProto() {
    }

    private static final int[] ABSENT = new int[0];
    static int query(int[] spec, int key, int value) {
        return DAaBridge.projection(167, spec == null ? ABSENT : spec, null, key, value);
    }

    static boolean layoutKnown(int layout) { return query(null, 6, layout) == 1; }

    public static int[] presetSpec(int layout) {
        return DAaBridge.nativeControlLayout(null, layoutKnown(layout) ? layout : 1);
    }

    public static int layoutId(int[] spec) { return query(spec, 0, 0); }
    public static boolean isCompactFan(int[] spec) { return query(spec, 2, 0) == 1; }
    public static boolean isEmptyLayout(int[] spec) { return query(spec, 3, 0) == 1; }

    // Layout facts come from the same native Layout used to generate the declaration.
    static final int INFO_FP = 0, INFO_LEFT = 1, INFO_RIGHT = 2, INFO_DECLARED = 3,
            INFO_SIDE = 4, INFO_CONFIGS = 5, INFO_SEED = 6, INFO_HEAD = 7;

    /** Bitmask layout for seatStepMask: bits 0..3 = 2-step vent; bits 4..7 = explicit heat-step known; bits 8..11 = 2-step heat; bit 12 = 2-step steering heat. */
    public static final int STEP_VENT2_SHIFT = 0, STEP_HEAT_KNOWN_SHIFT = 4, STEP_HEAT2_SHIFT = 8, STEP_STEER2_SHIFT = 12;

    // Discovery, response and change-event construction live in libDAA.so.
    public static byte[] property(int pair, int ventMask) {
        return DAaBridge.nativeControlDescription(0, null, pair, ventMask, 0);
    }

    /**
     * 0x8005: {1: property (bytes from..to of source, as the phone asked for it), 2: value, 3: status}. An unavailable
     * property (status 2) carries no value: give VALUE_NONE.
     */
    public static byte[] changeEvent(byte[] source, int from, int to, int kind, int raw, int status) {
        return source == null ? null : DAaBridge.nativeControlEvent(source, from, to, kind, raw, status);
    }

    /** 0x8002: {1: property as asked, 2: status, 3: the request id as it came, when there was one}. No error code. */
    public static byte[] setResponse(byte[] request, int[] parsed, int status) {
        return DAaBridge.nativeControlReply(SET_RESPONSE, request, parsed, null, status);
    }

    /** 0x8007: {1: the PRIMARY group of the layout}. */
    public static byte[] groupUpdate(int[] spec, int enabled, int ventMask) {
        return DAaBridge.nativeControlDescription(GROUP_UPDATE, spec, enabled, ventMask, 0);
    }

    // Header [count, accepted], followed by [property, area, bits, mask, echoFrom, echoTo].
    static final int LISTEN_HEADER = 2, LISTEN_WORDS = 6, MAX_LISTENERS = 64;
    // Extended LISTEN buffer ends with the accepted mask and ordered [slot, from, to] rows.
    static final int LISTEN_PLAN = LISTEN_HEADER + MAX_LISTENERS * LISTEN_WORDS;
    static final int LISTEN_BUFFER = LISTEN_PLAN + 1 + 3 * LISTENER_SLOTS;
    // Worker-only layout. Current and replay rows both use
    // [count, accepted, bytes, (property, area, bits, status)...].
    static final int LISTEN_TRACE = LISTEN_BUFFER + 3 + 4 * MAX_LISTENERS;

    static byte[] subscribe(byte[] packet, int[] spec, int[] out) {
        if (out == null || out.length < LISTEN_HEADER) return null;
        out[0] = -1;
        return DAaBridge.nativeControlListen(packet, spec, out);
    }

    public static final int S_PROPERTY = 0, S_PROPERTY_END = 1, S_KIND = 2, S_VALUE = 3, S_ID = 4, S_ID_END = 5, S_WORDS = 6;
    static final int S_PROPERTY_ID = 6, S_BITS = 7, S_PAIR = 8, S_TARGET = 9, COMMAND_WORDS = 10;
    // The worker appends its queue snapshot. d-aa replaces it with the admission decision.
    static final int S_HEAD = 10, S_COUNT = 11, S_ACTIVE = 12, S_SLOTS = 13, QUEUED_WORDS = 17;
    static final int S_SHOWN = 10, S_REASON = 11, S_DEST = 12, S_REPLACE = 13;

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

    /** A complete DCC4 reply with one of the three answered states. */
    public static boolean usable(int[] reply) {
        return reply != null && DAaBridge.projection(193, reply, null, 0, 0) == 1;
    }

}
