package com.ev6.cpwl;

/** Host tests without a live projection. The integrated tests load the actual owner. */
public final class DanpungProjectionOwner {
    public static Object token = standalone();
    public static Runnable onValid;
    public static int calls;
    public static boolean failed;
    private static void available() {
        if (failed) throw new IllegalStateException("owner unavailable");
    }
    private static Object standalone() {
        try {
            java.lang.reflect.Method method = kr.danpung.DanpungCpTurn.class.getDeclaredMethod("standaloneToken");
            method.setAccessible(true);
            return method.invoke(null);
        } catch (Exception failure) { throw new AssertionError(failure); }
    }
    public static Object currentWirelessRouteStamp(boolean unframed) { return null; }
    public static Object currentManeuverScope() { return null; }
    public static boolean isRejectedRouteStamp(Object stamp) { return false; }
    public static boolean maneuverApproved(Object output, Object message) { available(); return true; }
    public static void clearManeuverMessageToken(Object output, Object message) {  }
    public static Object routeMessageToken(Object output, Object message) { available(); return token; }
    public static boolean isLaneOnlyDispatch() { return false; }
    public static boolean isRejectedRouteDispatch(Object output, Object message) { available(); return false; }
    public static Object routeDispatchMessage(Object output) { return null; }
    public static void clearRouteMessageToken(Object output, Object message) {  }
    public static boolean routeTokenValid(Object output, Object stamp) { available(); if (++calls == 2 && onValid != null) onValid.run(); return stamp==token; }
    public static boolean routeRefresh(Object output) { return false; }
    public static Object scheduleArrival(Object output, Object task) { return null; }
    public static Object wiredDestinationScope(Object output) { return null; }
    public static void routeWritten(Object output) {  }
    public static boolean scheduleClearRetry(Object output, long delayMs) { return false; }
}
