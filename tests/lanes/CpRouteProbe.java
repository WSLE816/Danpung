// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import kr.danpung.usbexisting.WirelessPolicy;
import java.lang.reflect.Method;
import static kr.danpung.DanpungCpRoute.*;

/** Test access to the actual route reader and the same Rust distance/angle
 * decisions used in DiPO. The two private input paths also work unchanged
 * when the test runner loads the restored V039 or V040 DEX first. */
final class CpRouteProbe {
    private CpRouteProbe() {}

    // Use the exact production read table. A helper called exclusively
    // from host tests is not retained in the per-app DEX.
    static boolean validParamTypeForId(int id, int type) {
        try {
            int[] plan = (int[])method("readers").invoke(null);
            if (plan == null) return false;
            Object word = method("reader", int[].class, Integer.TYPE, Integer.TYPE).invoke(null, plan, 0, id);
            return (Boolean)method("accepts", Integer.TYPE, Integer.TYPE).invoke(null, word, type);
        } catch (ReflectiveOperationException e) { throw new AssertionError(e); }
    }

    private static Method method(String name, Class<?>... types) {
        try {
            Method m = DanpungCpRoute.class.getDeclaredMethod(name, types);
            m.setAccessible(true);
            return m;
        } catch (ReflectiveOperationException e) { throw new AssertionError(e); }
    }
    private static final Method PAIR = method("displayPair", Object.class, Object.class,
            Integer.TYPE, Integer.TYPE, Integer.TYPE);
    private static final Method SCAN = method("scan", Object.class, Integer.TYPE,
            Integer.TYPE, Boolean.TYPE, String[].class, int[][].class);

    static boolean hasFreshDisplayPair(Object message, Object expected, int unit) {
        try { return (Boolean)PAIR.invoke(null, message, expected, unit, -1, 0); }
        catch (ReflectiveOperationException e) { throw new AssertionError(e); }
    }

    static boolean isLaneOnlyUpdate(Object message, int component, boolean allow) {
        try { return (Integer)SCAN.invoke(null, message, 11, component, allow, null, null)==1; }
        catch (ReflectiveOperationException e) { throw new AssertionError(e); }
    }

    private static double number(int op, String raw, int unit) {
        long bits = WirelessPolicy.evaluate(op, unit, 0, 0, null, decimal(raw), 0);
        return bits < 0 ? -1.0 : Double.longBitsToDouble(bits);
    }

    static double parseNonNegativeDouble(String raw) { return number(2,raw,0); }
    static double displayMeters(String raw, int unit) { return number(3,raw,unit); }

    static boolean isCoarseUnitFormat(String raw, int unit) {
        return (displayFacts(-1, decimal(raw), unit) & COARSE) != 0;
    }

    static boolean isCoarseRoundedDisplay(int exact, String raw, int unit) {
        return (displayFacts(exact, decimal(raw), unit) & ROUNDED) != 0;
    }

    static boolean exceedsVerifiedUpperBound(int exact, String raw, int unit) {
        return (displayFacts(exact, decimal(raw), unit) & OVER) != 0;
    }

    static boolean isCoarseTripStep(int priorTrip, int trip) {
        return WirelessPolicy.decide(75, priorTrip, trip, 0, 0, 0, 0) == 1;
    }

    static boolean finePassage(int initialTrip, int initialMeters, int trip) {
        return WirelessPolicy.decide(76, initialTrip, initialMeters, trip, 0, 0, 0) == 1;
    }

    static int angleSign(int angle, boolean present) {
        int result = WirelessPolicy.decide(71, angle, present ? 1 : 0, 0, 0, 0, 0);
        return result < 0 ? DanpungCpStandard.ANGLE_INVALID : result - 1;
    }
}
