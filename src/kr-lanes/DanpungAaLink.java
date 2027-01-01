package kr.danpung;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

/**
 * The shared lane classes' only way into the Android Auto parser (DanpungNavBridge and DanpungNav, fed by HKMC_GPM
 * hooks alone). The bridge is named by string, so the chain's DEX closure (toolchain/chain/dex_closure.py) can leave
 * the parser out of HKMC_Navi_ExSL and HKMC_DiPO, which share DanpungGuide, DanpungLane, DanpungResend,
 * DanpungTrapBar and DanpungTurn with HKMC_GPM.
 *
 * Where the bridge exists (HKMC_GPM, host tests) every call goes to it unchanged; loading it here initializes it
 * exactly as the former direct call did. Where it was left out, nothing could ever have fed it: its receivers,
 * DanpungTurn.onGpmTurn and DanpungTurn.dist are called only from HKMC_GPM hooks and from the bridge itself. Each fallback
 * below is therefore the bridge's own answer for its never-fed state.
 */
final class DanpungAaLink {
    /** The bridge's methods the shared classes use, implemented by DanpungNavBridge.link(). */
    interface Port {
        int turn(int op, int[] state, long now, long aux);
        void beat(long now);
        boolean mainKept();
        void dropMain();
        Object liveMainCluster();
        Object pendingMainCluster();
        Object liveLaneCluster();
        void endAll();
        void turnPassed(Object receiver, int side, int event);
        int turnType(Object receiver, int event, int side);
        boolean currentMain(Object receiver, int event, int side);
        boolean currentDistance(Object receiver);
        void distancePassed(Object receiver, int meters);
    }

    static final String BRIDGE = "kr.danpung.DanpungNavBridge";
    private static volatile Port port;
    private static volatile boolean resolved;

    private DanpungAaLink() { }

    /** The bridge, or null when this process's DEX does not contain it (or latched broken). Resolved once. */
    static Port port() {
        return resolved ? port : resolve();
    }

    private static void rethrowIfThreadDeath(Throwable error) {
        if (error instanceof InvocationTargetException) error = error.getCause();
        if (error instanceof Error && "java.lang.ThreadDeath".equals(error.getClass().getName())) {
            throw (Error) error;
        }
    }

    private static Port resolve() {
        String diagnostic = null;
        Port result;
        synchronized (DanpungAaLink.class) {
            if (resolved) return port;
            try {
                ClassLoader loader = DanpungAaLink.class.getClassLoader();
                Class<?> bridge = loader == null ? Class.forName(BRIDGE) : Class.forName(BRIDGE, true, loader);
                Method link = bridge.getDeclaredMethod("link");
                link.setAccessible(true);
                port = (Port) link.invoke(null);
                if (port == null) diagnostic = "null";
            } catch (ClassNotFoundException absent) {
                port = null;
                diagnostic = "absent";
            } catch (Throwable broken) {
                rethrowIfThreadDeath(broken);
                port = null;
                diagnostic = "broken";
            }
            resolved = true;
            result = port;
        }
        if (diagnostic != null) logDiagnostic(diagnostic);
        return result;
    }

    private static void latchBroken(Port failing, Throwable error) {
        rethrowIfThreadDeath(error);
        boolean latched = false;
        synchronized (DanpungAaLink.class) {
            if (port == failing && failing != null) {
                port = null;
                resolved = true;
                latched = true;
            }
        }
        if (latched) logDiagnostic("broken");
    }

    private static void logDiagnostic(String diagnostic) {
        try {
            if (diagnostic != null && DanpungLog.metrics()) {
                // Only GPM requires the bridge. KitKat exposes its bound package through ActivityThread.
                if (!"absent".equals(diagnostic) || DanpungLane.packageFor("aa").equals(
                        Class.forName("android.app.ActivityThread").getMethod("currentPackageName").invoke(null))) {
                    DanpungLog.metric(DanpungLane.TAG, "aalink v=1 reason=" + diagnostic);
                }
            }
        } catch (Throwable ignored) { /* Diagnostics must never interrupt an OEM hook. */ }
    }

    /** Never fed: no output to expire, and the GPM hold bit stays false. */
    private static final int BEAT = 1, KEPT = 2, DROP = 3, LIVE = 4, PENDING = 5, LANE = 6, END = 7,
            PASSED = 8, TYPE = 9, MAIN = 10, DISTANCE = 11, METRES = 12;

    /** All shared entry points use the same once-only broken-port latch. */
    private static Object call(int method, Object receiver, int a, int b, long now) {
        Port p = port();
        if (p == null) return null;
        try {
            switch (method) {
            case BEAT: p.beat(now); break;
            case KEPT: return p.mainKept();
            case DROP: p.dropMain(); break;
            case LIVE: return p.liveMainCluster();
            case PENDING: return p.pendingMainCluster();
            case LANE: return p.liveLaneCluster();
            case END: p.endAll(); break;
            case PASSED: p.turnPassed(receiver, a, b); break;
            case TYPE: return p.turnType(receiver, a, b);
            case MAIN: return p.currentMain(receiver, a, b);
            case DISTANCE: return p.currentDistance(receiver);
            case METRES: p.distancePassed(receiver, a); break;
            default: return null;
            }
            return Boolean.TRUE;
        } catch (Throwable broken) {
            latchBroken(p, broken);
            return null;
        }
    }

    static void beat(long now) { call(BEAT, null, 0, 0, now); }
    static boolean mainKept() { return Boolean.TRUE.equals(call(KEPT, null, 0, 0, 0)); }
    static void dropMain() { call(DROP, null, 0, 0, 0); }
    static Object liveMainCluster() { return call(LIVE, null, 0, 0, 0); }
    static Object pendingMainCluster() { return call(PENDING, null, 0, 0, 0); }
    static Object liveLaneCluster() { return call(LANE, null, 0, 0, 0); }

    static void endAll() {
        if (call(END, null, 0, 0, 0) != null) return;
        kr.danpung.dnative.DLanesBridge.sessionEnd();
        synchronized (DanpungLane.class) {
            try { DanpungResend.session(DanpungGuide.AA); } catch (Throwable ignored) { }
        }
    }

    // Keep the high-frequency turn state path primitive.
    static int turn(int op, int[] state, long now, long aux) {
        Port p = port();
        if (p != null) {
            try { return p.turn(op, state, now, aux); }
            catch (Throwable broken) { latchBroken(p, broken); }
        }
        return -1;
    }

    static void turnPassed(Object receiver, int side, int event) { call(PASSED, receiver, side, event, 0); }

    static int turnType(Object receiver, int event, int side) {
        Integer result = (Integer) call(TYPE, receiver, event, side, 0);
        return result == null ? 0 : result.intValue();
    }

    static boolean currentMain(Object receiver, int event, int side) {
        return Boolean.TRUE.equals(call(MAIN, receiver, event, side, 0));
    }

    static boolean currentDistance(Object receiver) {
        return Boolean.TRUE.equals(call(DISTANCE, receiver, 0, 0, 0));
    }

    static void distancePassed(Object receiver, int meters) {
        if (call(METRES, receiver, meters, 0, 0) == null) {
            synchronized (DanpungLane.class) { DanpungTurn.emittedMeters = meters; }
        }
    }
}
