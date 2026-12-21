package kr.danpung;

import android.os.SystemClock;
import kr.danpung.usbexisting.WirelessPolicy;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicReferenceArray;

public final class DanpungCpRoute {
    static final long IDLE_MS = 60000L;
    private static final int STATE = 1, VISIBLE = 2, INDEX = 4, TOTAL = 8, SHOWN = 16, ALL = 31;
    static final int MAX_ITEMS = 256;
    private static final int MAX_COUNT = 99999999, MAX_REJECTED = 16;
    private static final int FAILED = Integer.MIN_VALUE;
    private static int routeMessages, state = -1, visible = -1, index = -1, total = -1, shown = -1, lastFailed;
    private static boolean maneuverFieldSeen;
    private static long routeAt;
    private static int maneuverMessages, lastItem1 = -2, lastLinked = -1, lastFirst = -2;
    private static long maneuverAt;
    /** Stage 12: a changed signature at most every SIG_GAP_MS per message kind, an unchanged one every SIG_IDLE_MS. */
    static final long SIG_GAP_MS = 30000L, SIG_IDLE_MS = 300000L;
    /** Stage 13: lines per session. */
    static final int MAX_UNKNOWN = 16;
    /** Highest id stock DiPO reads: 0x5201 20, 0x5202 12, 0x5204 (top level) 3. Index 0, 1, 2 = msg 1, 2, 4. */
    private static final int[] KNOWN = {20, 12, 3};
    private static final int[][] sigLast = new int[3][], sigPrev = new int[3][];
    private static final long[] sigAt = new long[3];
    private static final int[] sigReps = new int[3], sigChanges = new int[3];
    private static int unknownLines, unknownKept;
    private static final int[] unkMsg = new int[MAX_UNKNOWN], unkId = new int[MAX_UNKNOWN], unkValue = new int[MAX_UNKNOWN];

    private DanpungCpRoute() { }

    /** The session or route ended: what was sticky no longer holds. */
    public static synchronized void reset() {
        try {
            routeMessages = 0; maneuverMessages = 0;
            maneuverFieldSeen = false;
            state = -1; visible = -1; index = -1; total = -1; shown = -1; lastFailed = 0;
            routeAt = 0L; maneuverAt = 0L;
            lastItem1 = -2; lastLinked = -1; lastFirst = -2;
            for (int k = 0; k < 3; k++) { sigLast[k] = null; sigPrev[k] = null; sigAt[k] = 0L; sigReps[k] = 0; sigChanges[k] = 0; }
            unknownLines = 0; unknownKept = 0;
        } catch (Throwable ignored) { }
    }

    /** LaneGuidanceInformation (0x5204) item group, before DiPO's own lane parse (DanpungCpLaneSet.collect). */
    public static synchronized void laneGuidance(Object group) {
        try {
            if (DanpungLog.on() && group != null) signature(2, group);
        } catch (Throwable ignored) { }
    }

    /** RouteGuidanceUpdate (0x5201), the object DiPO is about to parse. */
    public static synchronized void route(Object message) {
        try {
            if (DanpungLog.on()) routeRecord(message);
        } catch (Throwable ignored) { }
    }

    /** RouteGuidanceManeuverUpdate (0x5202). */
    public static synchronized void maneuver(Object message) {
        try {
            if (DanpungLog.on()) maneuverRecord(message);
        } catch (Throwable ignored) { }
    }

    /** RejectedParameterByAppleDevice, in the iAP2 process. */
    public static void rejected(Object message) {
        try {
            if (DanpungLog.on()) rejectedRecord(message);
        } catch (Throwable ignored) { }
    }

    // The packet API has a fixed signature for each name. One getter has
    // an int index. Always invoke the getter on this event's OEM object.
    private static final AtomicReferenceArray<Method> GETTERS = new AtomicReferenceArray<Method>(32);
    private static final Object[] NO_ARGS = new Object[0];

    private static Method getter(Object target, String name) throws Exception {
        Class<?> type = target.getClass();
        int hash = name.hashCode();
        int slot = (hash ^ (hash >>> 3)) & (GETTERS.length() - 1);
        Method method = GETTERS.get(slot);
        if (method == null || method.getDeclaringClass() != type || !name.equals(method.getName())) {
            method = "getObjItem".equals(name) ? type.getMethod(name, Integer.TYPE) : type.getMethod(name);
            method.setAccessible(true);
            GETTERS.set(slot, method);
        }
        return method;
    }

    static Object call(Object target, String name) throws Exception {
        return getter(target, name).invoke(target, NO_ARGS);
    }

    static Object item(Object group, int position) throws Exception {
        return getter(group, "getObjItem").invoke(group, Integer.valueOf(position));
    }

    static int number(Object target, String name) throws Exception {
        return ((Integer) call(target, name)).intValue();
    }

    private static boolean integerType(int type) {
        return type == 0 || type == 1 || type == 2 || type == 4 || type == 5 || type == 6 || type == 8 || type == 9;
    }

    /** The first value of an integer item, or FAILED. Checks the type first: the wrong getter logs in the OEM class. */
    private static int value(Object item, int maximum) {
        try {
            if (item == null || !integerType(number(item, "getItemParamType"))) return FAILED;
            int[] values = (int[]) call(item, "getItemIntArray");
            if (values == null || values.length < 1 || values[0] < 0 || values[0] > maximum) return FAILED;
            return values[0];
        } catch (Throwable ignored) {
            return FAILED;
        }
    }

    /** Stock V039 e/c.smali integer parameter type contract per 0x5201 item ID. */
    static boolean validParamTypeForId(int id, int type) {
        if (id == 0) return type == 5;
        if (id == 7 || id == 10) return type == 2 || type == 6;
        if (id == 13 || id == 14) return type == 1 || type == 5;
        if (id == 15 || id == 20) return type == 9;
        if (id == 1 || id == 2 || id == 9 || id == 12) return type == 8;
        return integerType(type);
    }

    /** True if any item in getItemGroup() carries targetId (even if malformed). Never throws. */
    static boolean hasItem(Object message, int targetId) {
        if (message == null) return false;
        try {
            Object group = call(message, "getItemGroup");
            if (group == null) return false;
            int count = number(group, "getItemCnt");
            if (count <= 0 || count > MAX_ITEMS) return false;
            for (int i = 0; i < count; i++) {
                Object entry = item(group, i);
                if (entry != null && number(entry, "getItemId") == targetId) return true;
            }
            return false;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Integer array for targetId in an iAP2 message, or null when missing/invalid. Never throws. */
    static int[] itemInts(Object message, int targetId) {
        if (message == null) return null;
        try {
            Object group = call(message, "getItemGroup");
            if (group == null) return null;
            int count = number(group, "getItemCnt");
            if (count <= 0 || count > MAX_ITEMS) return null;
            for (int i = 0; i < count; i++) {
                Object entry = item(group, i);
                if (entry == null) continue;
                if (number(entry, "getItemId") != targetId) continue;
                int paramType = number(entry, "getItemParamType");
                boolean typeOk = targetId == 1
                        ? (paramType == 1 || paramType == 5 || paramType == 8)
                        : validParamTypeForId(targetId, paramType);
                if (!typeOk) return null;
                int[] arr = (int[]) call(entry, "getItemIntArray");
                return (arr != null && arr.length > 0 && arr.length <= MAX_ITEMS) ? arr : null;
            }
            return null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    // Decode just this entry. A bad scalar must not suppress a valid
    // sibling field. -1 is reserved for an absent item.
    static int scalar(Object entry, int id, int maximum) {
        try {
            if (!validParamTypeForId(id, number(entry, "getItemParamType"))) return -2;
            int[] values = (int[]) call(entry, "getItemIntArray");
            if (values == null || values.length != 1 || values[0] < 0 || values[0] > maximum) return -2;
            return values[0];
        } catch (Throwable malformed) {
            return -2;
        }
    }

    /**
     * Scan all items in getItemGroup() for targetId. Returns -1 when absent,
     * -2 on duplicate (>=2 occurrences), wrong paramType for targetId, or out-of-range/multi-element array,
     * otherwise the unique single integer in [0, maximum]. Never throws.
     */
    static int uniqueItemInt(Object message, int targetId, int maximum) {
        if (message == null || maximum < 0) return -1;
        boolean found = false;
        int result = -1;
        try {
            Object group = call(message, "getItemGroup");
            if (group == null) return -1;
            int count = number(group, "getItemCnt");
            if (count <= 0 || count > MAX_ITEMS) return -1;
            for (int i = 0; i < count; i++) {
                Object entry = item(group, i);
                if (entry == null) continue;
                if (number(entry, "getItemId") != targetId) continue;
                if (found) return -2;
                found = true;
                result = scalar(entry, targetId, maximum);
                if (result < 0) return result;
            }
            return found ? result : -1;
        } catch (Throwable ignored) {
            return found ? -2 : -1;
        }
    }

    // Plain decimal, 16 trimmed characters at most. Keep the decimal
    // places even when trailing digits are zero. No copies or float parser.
    private static final int PLACES = 54;
    private static final long DIGITS = (1L << PLACES) - 1;
    static final int CONSISTENT = 1, COARSE = 2, ROUNDED = 4, OVER = 8, INVALID = 16;

    static long decimal(String raw) {
        if (raw == null) return -1;
        int begin = 0, end = raw.length();
        while (begin < end && raw.charAt(begin) <= ' ') begin++;
        while (begin < end && raw.charAt(end - 1) <= ' ') end--;
        if (end <= begin || end - begin > 16) return -1;
        long digits = 0;
        int dot = -1;
        for (int i = begin; i < end; i++) {
            char ch = raw.charAt(i);
            if (ch >= '0' && ch <= '9') digits = digits * 10 + (ch - '0');
            else if (ch == '.' && dot < 0) dot = i;
            else return -1;
        }
        if (dot < 0) return digits;
        if (end - begin == 1) return -1;
        return digits | ((long) (end - dot - 1) << PLACES);
    }

    // Raw unrounded values are needed for the per-route minimum. For a
    // fractional input both operands have <= 15 digits and are exact.
    static double displayValue(long packed) {
        if (packed < 0) return -1.0;
        double divisor = 1.0;
        for (int n = (int) (packed >>> PLACES); n > 0; n--) divisor *= 10.0;
        return (packed & DIGITS) / divisor;
    }

    static double parseNonNegativeDouble(String raw) {
        return displayValue(decimal(raw));
    }

    /** Stock V039 e/u.a display unit conversion factor to metres, or -1.0 when unit is out of 0..4. */
    static double unitScale(int unit) {
        switch (unit) {
            case 0: return 1000.0;
            case 1: return 1609.344;
            case 2: return 1.0;
            case 3: return 0.9144;
            case 4: return 0.3048;
            default: return -1.0;
        }
    }

    static String displayText(Object entry) {
        try {
            if (number(entry, "getItemParamType") != 10) return null;
            String[] values = (String[]) call(entry, "getItemStringArray");
            return values != null && values.length > 0 ? values[0] : null;
        } catch (Throwable malformed) {
            return null;
        }
    }

    /** Read unique valid 0x5201 item 11 display distance as digits, or -1 on missing/duplicate/invalid. */
    static long freshDisplayDecimal(Object message, Object expectedStr) {
        if (message == null) return -1;
        try {
            Object group = call(message, "getItemGroup");
            if (group == null) return -1;
            int count = number(group, "getItemCnt");
            if (count <= 0 || count > MAX_ITEMS) return -1;
            long matched = -1;
            for (int i = 0; i < count; i++) {
                Object entry = item(group, i);
                if (entry == null) continue;
                if (number(entry, "getItemId") != 11) continue;
                String raw = matched >= 0 ? null : displayText(entry);
                if (raw == null) return -1;
                if (expectedStr != null && (!(expectedStr instanceof String) || !expectedStr.equals(raw))) {
                    return -1;
                }
                matched = decimal(raw);
                if (matched < 0) return -1;
            }
            return matched;
        } catch (Throwable ignored) {
            return -1;
        }
    }

    static boolean hasFreshDisplayDistance(Object message, Object expectedStr) {
        return freshDisplayDecimal(message, expectedStr) >= 0;
    }

    static boolean hasFreshDisplayPair(Object message, Object expectedStr, int expectedUnit) {
        int unit = uniqueItemInt(message, 12, 4);
        return unit >= 0 && (expectedUnit < 0 || unit == expectedUnit)
                && displayMeters(freshDisplayDecimal(message, expectedStr), unit) >= 0.0;
    }

    static double displayMeters(String raw, int unit) {
        return displayMeters(decimal(raw), unit);
    }

    static double displayMeters(long packed, int unit) {
        double scale = unitScale(unit);
        if (packed < 0 || scale <= 0.0) return -1.0;
        double meters = displayValue(packed) * scale;
        return meters <= MAX_COUNT ? meters : -1.0;
    }

    // A malformed pair or unavailable policy must not authorize an
    // override. Return veto bits only, never bits from a negative status.
    static int displayFacts(int exact, long packed, int unit) {
        if (packed < 0) return OVER | INVALID;
        int facts = WirelessPolicy.decide(94, exact, unit, (int) (packed >>> PLACES), 0, packed & DIGITS, 0);
        return facts >= 0 && facts <= 15 ? facts : OVER | INVALID;
    }

    static boolean isCoarseUnitFormat(String raw, int unit) {
        return (displayFacts(-1, decimal(raw), unit) & COARSE) != 0;
    }

    static boolean isCoarseRoundedDisplay(int exact, String raw, int unit) {
        return (displayFacts(exact, decimal(raw), unit) & ROUNDED) != 0;
    }

    static boolean exceedsVerifiedUpperBound(int exact, String raw, int unit) {
        return (displayFacts(exact, decimal(raw), unit) & OVER) != 0;
    }

    static boolean isConsistentValueAndUnit(int exact, String raw, int unit) {
        return (displayFacts(exact, decimal(raw), unit) & CONSISTENT) != 0;
    }

    /** Require fresh, unique items 11 and 12 and consistency with item 10. */
    static boolean hasConsistentDisplay(Object message, int exact, Object expectedStr, int expectedUnit) {
        if (message == null || exact < 0) return false;
        int unit = uniqueItemInt(message, 12, 4);
        return unit >= 0 && (expectedUnit < 0 || unit == expectedUnit)
                && (displayFacts(exact, freshDisplayDecimal(message, expectedStr), unit) & CONSISTENT) != 0;
    }

    /** 0x5201 explicit item 1 == 2 (RouteGuidanceState.Arrived, param type 8, single element). */
    static boolean hasExplicitArrivedState(Object message) {
        return uniqueItemInt(message, 1, 2) == 2;
    }

    private static int[] boundedValues(Object entry, int max) throws Exception {
        int[] values = (int[]) call(entry, "getItemIntArray");
        if (values == null || values.length > MAX_ITEMS) return null;
        for (int value : values) if (value < 0 || value > max) return null;
        return values;
    }

    // -1 for a malformed address, 0 for a different component, 1 for a match.
    private static int addressMatch(Object entry, int type, int component) throws Exception {
        if (type != 5) return -1;
        int[] ids = boundedValues(entry, 65535);
        if (ids == null || ids.length == 0) return -1;
        for (int id : ids) if (component < 0 || component == id) return 1;
        return 0;
    }

    public static boolean isLaneOnlyUpdate(Object message, int component, boolean allowUnaddressed) {
        if (message == null) return false;
        try {
            Object group = call(message, "getItemGroup");
            if (group == null) return false;
            int count = number(group, "getItemCnt");
            if (count <= 0 || count > MAX_ITEMS) return false;
            boolean address = false;
            int seenLaneMask = 0;
            for (int i = 0; i < count; i++) {
                Object entry = item(group, i);
                if (entry == null) return false;
                int id = number(entry, "getItemId"), type = number(entry, "getItemParamType");
                switch (id) {
                    case 0:
                        if (address || type != 5) return false;
                        int[] ids = boundedValues(entry, 65535);
                        if (ids == null || ids.length == 0) return false;
                        for (int k = 0; k < ids.length; k++) {
                            if (component >= 0 && ids[k] != component) return false;
                            for (int j = 0; j < k; j++) if (ids[j] == ids[k]) return false;
                        }
                        address = true;
                        break;
                    case 16: case 17: case 18:
                        int bit = 1 << (id - 16);
                        if ((seenLaneMask & bit) != 0 || !integerType(type)) return false;
                        int[] values = boundedValues(entry, id == 18 ? 1 : 65535);
                        if (values == null || values.length != 1) return false;
                        seenLaneMask |= bit;
                        break;
                    default:
                        return false;
                }
            }
            return seenLaneMask != 0 && (address || allowUnaddressed);
        } catch (Exception invalid) { return false; }
    }

    /** 0x5201 only. V039 u.g reads component IDs (type 5) and c.ac dispatches
     * state (type 8). Lane-only updates, ACKs and unknown/invalid fields are
     * never proof of a living subscription. The parser runs with logging off. */
    public static int routeSignal(Object message, int component) {
        return routeSignal(message, component, false);
    }

    public static int routeSignal(Object message, int component, boolean allowUnaddressed) {
        try {
            Object group = call(message, "getItemGroup");
            int count = number(group, "getItemCnt");
            if (count <= 0 || count > MAX_ITEMS) return -1;
            boolean matched = false, address = false, update = false;
            int active = -1;
            for (int i = 0; i < count; i++) {
                Object e = item(group, i);
                int id = number(e, "getItemId"), type = number(e, "getItemParamType");
                if (id == 0) {
                    if (address) return -1;
                    int match = addressMatch(e, type, component);
                    if (match < 0) return -1;
                    address = true;
                    matched = match == 1;
                } else if (id == 1) {
                    if (active >= 0 || type != 8) return -1;
                    int[] states = (int[]) call(e, "getItemIntArray");
                    if (states == null || states.length != 1 || states[0] < 0 || states[0] > 3) return -1;
                    active = states[0];
                } else if (id == 13 || id == 14) {
                    if (type != 1 && type != 5) return -1;
                    int[] values = boundedValues(e, 65535);
                    if (values == null) return -1;
                    update |= values.length > 0;
                } else if ((id == 7 || id == 10) && (type == 2 || type == 6)
                        || (id == 2 || id == 9 || id == 12) && type == 8) {
                    int limit = (id == 7 || id == 10) ? MAX_COUNT : 255;
                    update |= value(e, limit) != FAILED;
                } else if ((id == 3 || id == 4 || id == 8 || id == 11 || id == 19) && type == 10) {
                    String[] values = (String[]) call(e, "getItemStringArray");
                    update |= values != null && values.length > 0 && values[0] != null;
                } else if ((id == 5 || id == 6) && (type == 3 || type == 7)) {
                    long[] values = (long[]) call(e, "getItemLongArray");
                    if (values == null || values.length > MAX_ITEMS) return -1;
                    update |= values.length > 0;
                } else if ((id == 15 || id == 20) && type == 9) {
                    int[] values = boundedValues(e, 1);
                    if (values == null) return -1;
                    update |= values.length > 0;
                }
            }
            if (!address && allowUnaddressed && (active >= 0 || update)) matched = true;
            if (!matched) return -1;
            return active == 0 ? 0 : active > 0 ? 2 : update ? 1 : -1;
        } catch (Throwable invalid) { return -1; }
    }

    private static int bounded(int value, int maximum) {
        return value < 0 ? 0 : value > maximum ? maximum : value;
    }

    private static void routeRecord(Object message) {
        int fresh = 0, failed = 0, items = 0;
        boolean maneuverField = false;
        int newState = state, newVisible = visible, newIndex = index, newTotal = total, newShown = shown;
        routeMessages = routeMessages >= MAX_COUNT ? MAX_COUNT : routeMessages + 1;
        try {
            Object group = message == null ? null : call(message, "getItemGroup");
            if (group == null) {
                failed = ALL;
            } else {
                signature(0, group);
                items = number(group, "getItemCnt");
                int count = bounded(items, MAX_ITEMS);
                for (int i = 0; i < count; i++) {
                    Object entry = item(group, i);
                    int id = entry == null ? -1 : number(entry, "getItemId");
                    int bit, maximum;
                    switch (id) {
                        case 1: bit = STATE; maximum = 255; break;
                        case 2:
                            // Observe presence only, never the receiver's cached/default value.
                            maneuverField = true;
                            continue;
                        case 15: bit = VISIBLE; maximum = 1; break;
                        case 16: bit = INDEX; maximum = 65535; break;
                        case 17: bit = TOTAL; maximum = 65535; break;
                        case 18: bit = SHOWN; maximum = 1; break;
                        default: continue;
                    }
                    fresh |= bit;
                    int read = value(entry, maximum);
                    if (read == FAILED) { failed |= bit; continue; }
                    switch (bit) {
                        case STATE: newState = read; break;
                        case VISIBLE: newVisible = read; break;
                        case INDEX: newIndex = read; break;
                        case TOTAL: newTotal = read; break;
                        default: newShown = read; break;
                    }
                }
            }
        } catch (Throwable ignored) {
            failed = ALL;
        }
        long now = SystemClock.elapsedRealtime();
        boolean first = routeMessages == 1;
        boolean changed = newState != state || newVisible != visible || newIndex != index || newTotal != total || newShown != shown;
        state = newState; visible = newVisible; index = newIndex; total = newTotal; shown = newShown;
        // Stage 12 is sampled. Record the first active update containing item 2
        // without waiting for its 30-second interval or changing the request.
        if ((fresh & STATE) != 0 && failed == 0) {
            if (state == 0) maneuverFieldSeen = false;
            if (state == 1 && maneuverField && !maneuverFieldSeen) {
                maneuverFieldSeen = true;
                DanpungCpInput.emit(18, " active=1 item2=1");
            }
        }
        if (!first && !changed && failed == lastFailed && now - routeAt < IDLE_MS) return;
        lastFailed = failed;
        routeAt = now;
        DanpungCpInput.emit(7, " msgs=" + routeMessages + " items=" + bounded(items, 65535) + " fresh=" + fresh + " failed=" + failed
                + " state=" + state + " visible=" + visible + " index=" + index + " total=" + total + " shown=" + shown);
    }

    private static void maneuverRecord(Object message) {
        int item1 = -1, linked = 0, first = -1, failed = 0;
        maneuverMessages = maneuverMessages >= MAX_COUNT ? MAX_COUNT : maneuverMessages + 1;
        try {
            Object group = message == null ? null : call(message, "getItemGroup");
            if (group == null) {
                failed = 3;
            } else {
                signature(1, group);
                int count = bounded(number(group, "getItemCnt"), MAX_ITEMS);
                for (int i = 0; i < count; i++) {
                    Object entry = item(group, i);
                    int id = entry == null ? -1 : number(entry, "getItemId");
                    if (id == 1) {
                        int read = value(entry, 65535);
                        if (read == FAILED) failed |= 1; else item1 = read;
                    } else if (id == 12) {
                        linked++;
                        int read = value(entry, 65535);
                        if (read == FAILED) failed |= 2; else if (first < 0) first = read;
                    }
                }
            }
        } catch (Throwable ignored) {
            failed = 3;
        }
        long now = SystemClock.elapsedRealtime();
        boolean opening = maneuverMessages == 1;
        boolean changed = linked > 0 && (item1 != lastItem1 || linked != lastLinked || first != lastFirst);
        if (!opening && !changed && now - maneuverAt < IDLE_MS) return;
        lastItem1 = item1; lastLinked = linked; lastFirst = first;
        maneuverAt = now;
        DanpungCpInput.emit(8, " msgs=" + maneuverMessages + " item1=" + item1 + " linked=" + linked
                + " failed=" + failed + " first=" + first);
    }

    /**
     * Stage 12 for one message (kind 0 = 0x5201, 1 = 0x5202, 2 = 0x5204) and stage 13 for its unknown ids. The 0x5204
     * component (0) and text (3) items are counted by id only: their type is not even asked for (tint..toth leave them
     * out). Never throws.
     */
    private static void signature(int kind, Object group) {
        try {
            int n = bounded(number(group, "getItemCnt"), MAX_ITEMS);
            int ids = 0, tint = 0, tstr = 0, tbyt = 0, toth = 0, hi = 0, hid = -1;
            for (int i = 0; i < n; i++) {
                Object entry = item(group, i);
                if (entry == null) continue;
                int id = number(entry, "getItemId");
                if (id < 0 || id > 30) {
                    if (hi++ == 0) hid = id < 0 ? -1 : Math.min(id, 65535);
                } else {
                    ids |= 1 << id;
                }
                if (kind == 2 && (id == 0 || id == 3)) continue;
                int type = number(entry, "getItemParamType");
                if (id >= 0 && id <= 30) {
                    int bit = 1 << id;
                    if (integerType(type)) tint |= bit; else if (type == 10) tstr |= bit; else if (type == 11) tbyt |= bit; else toth |= bit;
                }
                if (id < 0 || id > KNOWN[kind]) unknown(kind, id, type, entry);
            }
            int[] sig = {n, ids, tint, tstr, tbyt, toth, hi, hid};
            long now = SystemClock.elapsedRealtime();
            // chg counts changes from one message to the next; the line is due against the last written signature.
            if (sigPrev[kind] != null && !java.util.Arrays.equals(sig, sigPrev[kind]) && sigChanges[kind] < 65535) sigChanges[kind]++;
            sigPrev[kind] = sig;
            if (sigReps[kind] < MAX_COUNT) sigReps[kind]++;
            long age = now - sigAt[kind];
            boolean differs = sigLast[kind] == null || !java.util.Arrays.equals(sig, sigLast[kind]);
            boolean due = sigLast[kind] == null || age < 0 || (differs ? age >= SIG_GAP_MS : age >= SIG_IDLE_MS);
            if (!due) return;
            sigLast[kind] = sig;
            sigAt[kind] = now;
            DanpungCpInput.emit(12, " msg=" + (kind == 2 ? 4 : kind + 1) + " n=" + n + " ids=" + ids + " tint=" + tint
                    + " tstr=" + tstr + " tbyt=" + tbyt + " toth=" + toth + " hi=" + hi + " hid=" + hid
                    + " rep=" + sigReps[kind] + " chg=" + sigChanges[kind]);
            sigReps[kind] = 0; sigChanges[kind] = 0;
        } catch (Throwable ignored) { }
    }

    /** Stage 13: once per (message, id) and again when its first integer value changes, MAX_UNKNOWN lines per session. */
    private static void unknown(int kind, int id, int type, Object entry) {
        if (unknownLines >= MAX_UNKNOWN) return;
        int count = -1, length = -1, value = -1, ok = 0;
        try { count = bounded(number(entry, "getItemObjCount"), 65535); } catch (Throwable ignored) { }
        try {
            if (integerType(type)) {
                int[] values = (int[]) call(entry, "getItemIntArray");
                if (values != null && values.length > 0) { value = values[0] < -99999999 ? -99999999 : values[0] > 99999999 ? 99999999 : values[0]; ok = 1; }
            } else if (type == 11) {
                byte[] bytes = (byte[]) call(entry, "getItemByteArray"); // the length only, never a byte of it
                length = bytes == null ? -1 : bounded(bytes.length, 65535);
            }
        } catch (Throwable ignored) { }
        int msg = kind == 2 ? 4 : kind + 1, slot = -1;
        for (int k = 0; k < unknownKept; k++) if (unkMsg[k] == msg && unkId[k] == id) slot = k;
        if (slot >= 0 && unkValue[slot] == value) return;
        if (slot < 0) {
            if (unknownKept == MAX_UNKNOWN) return;
            slot = unknownKept++;
            unkMsg[slot] = msg; unkId[slot] = id;
        }
        unkValue[slot] = value;
        unknownLines++;
        DanpungCpInput.emit(13, " msg=" + msg + " id=" + (id < 0 ? -1 : Math.min(id, 65535)) + " type=" + (type < -1 ? -1 : Math.min(type, 255))
                + " cnt=" + count + " len=" + length + " v0=" + value + " vok=" + ok);
    }

    private static void rejectedRecord(Object message) throws Exception {
        Object group = message == null ? null : call(message, "getItemGroup");
        int count = group == null ? 0 : bounded(number(group, "getItemCnt"), MAX_ITEMS);
        int[] kinds = new int[MAX_REJECTED], ids = new int[MAX_REJECTED];
        int all = 0;
        for (int i = 0; i < count; i++) {
            Object entry = item(group, i);
            int id = entry == null ? -1 : number(entry, "getItemId");
            int kind = id == 0 || id == 1 ? id : -1;
            int[] values = null;
            try {
                if (entry != null && integerType(number(entry, "getItemParamType"))) values = (int[]) call(entry, "getItemIntArray");
            } catch (Throwable ignored) { }
            int size = values == null || values.length == 0 ? 1 : values.length;
            for (int j = 0; j < size; j++, all++) {
                if (all >= MAX_REJECTED) continue;
                int read = values == null || values.length == 0 ? -1 : values[j];
                kinds[all] = kind;
                ids[all] = read < 0 || read > 65535 ? -1 : read;
            }
        }
        if (all == 0) {
            DanpungCpInput.emit(9, " idx=0 of=0 kind=-1 id=-1");
            return;
        }
        for (int i = 0; i < all && i < MAX_REJECTED; i++)
            DanpungCpInput.emit(9, " idx=" + i + " of=" + bounded(all, 65535) + " kind=" + kinds[i] + " id=" + ids[i]);
    }
}
