package com.ev6.cpwl;

/** Declaration only for the separate lanes compile. DiPO supplies the real owner. */
public final class DanpungProjectionOwner {
    private DanpungProjectionOwner() {}
    public static Object currentWirelessRouteStamp(boolean unframed) { throw new AssertionError(); }
    public static Object currentManeuverScope() { throw new AssertionError(); }
    public static boolean isRejectedRouteStamp(Object stamp) { throw new AssertionError(); }
    public static boolean maneuverApproved(Object output, Object message) { throw new AssertionError(); }
    public static void clearManeuverMessageToken(Object output, Object message) { throw new AssertionError(); }
    public static Object routeMessageToken(Object output, Object message) { throw new AssertionError(); }
    public static boolean isLaneOnlyDispatch() { throw new AssertionError(); }
    public static boolean isRejectedRouteDispatch(Object output, Object message) { throw new AssertionError(); }
    public static Object routeDispatchMessage(Object output) { throw new AssertionError(); }
    public static void clearRouteMessageToken(Object output, Object message) { throw new AssertionError(); }
    public static boolean routeTokenValid(Object output, Object stamp) { throw new AssertionError(); }
    public static boolean routeRefresh(Object output) { throw new AssertionError(); }
    public static Object scheduleArrival(Object output, Object task) { throw new AssertionError(); }
    public static Object wiredDestinationScope(Object output) { throw new AssertionError(); }
    public static void routeWritten(Object output) { throw new AssertionError(); }
    public static boolean scheduleClearRetry(Object output, long delayMs) { throw new AssertionError(); }
}
