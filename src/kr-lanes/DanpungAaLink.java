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
 * DanpungTurn.in and DanpungTurn.dist are called only from HKMC_GPM hooks and from the bridge itself. Each fallback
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
        if (error instanceof InvocationTargetException) {
            Throwable cause = ((InvocationTargetException) error).getCause();
            if (cause instanceof Error && "java.lang.ThreadDeath".equals(cause.getClass().getName())) {
                throw (Error) cause;
            }
        }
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

    /** Never fed: no output to expire, and AA.richHeld (set true only by the bridge) stays false. */
    static void beat(long now) {
        Port p = port();
        if (p != null) {
            try {
                p.beat(now);
            } catch (Throwable broken) {
                latchBroken(p, broken);
            }
        }
    }

    static boolean mainKept() {
        Port p = port();
        if (p == null) return false;
        try {
            return p.mainKept();
        } catch (Throwable broken) {
            latchBroken(p, broken);
            return false;
        }
    }

    static void dropMain() {
        Port p = port();
        if (p != null) {
            try {
                p.dropMain();
            } catch (Throwable broken) {
                latchBroken(p, broken);
            }
        }
    }

    static Object liveMainCluster() {
        Port p = port();
        if (p == null) return null;
        try {
            return p.liveMainCluster();
        } catch (Throwable broken) {
            latchBroken(p, broken);
            return null;
        }
    }

    static Object pendingMainCluster() {
        Port p = port();
        if (p == null) return null;
        try {
            return p.pendingMainCluster();
        } catch (Throwable broken) {
            latchBroken(p, broken);
            return null;
        }
    }

    static Object liveLaneCluster() {
        Port p = port();
        if (p == null) return null;
        try {
            return p.liveLaneCluster();
        } catch (Throwable broken) {
            latchBroken(p, broken);
            return null;
        }
    }

    /** Never fed: the bridge's endAll still ends the native lane session and the AA resend window. */
    static void endAll() {
        Port p = port();
        if (p != null) {
            try {
                p.endAll();
                return;
            } catch (Throwable broken) {
                latchBroken(p, broken);
            }
        }
        kr.danpung.dnative.DLanesBridge.sessionEnd();
        synchronized (DanpungLane.class) {
            try { DanpungResend.session(DanpungGuide.AA); } catch (Throwable ignored) { }
        }
    }

    static int turn(int op, int[] state, long now, long aux) {
        Port p = port();
        return p == null ? -1 : p.turn(op, state, now, aux);
    }

    static void turnPassed(Object receiver, int side, int event) {
        Port p = port();
        if (p != null) {
            try {
                p.turnPassed(receiver, side, event);
            } catch (Throwable broken) {
                latchBroken(p, broken);
            }
        }
    }

    static int turnType(Object receiver, int event, int side) {
        Port p = port();
        if (p == null) return 0;
        try {
            return p.turnType(receiver, event, side);
        } catch (Throwable broken) {
            latchBroken(p, broken);
            return 0;
        }
    }

    static boolean currentMain(Object receiver, int event, int side) {
        Port p = port();
        if (p == null) return false;
        try {
            return p.currentMain(receiver, event, side);
        } catch (Throwable broken) {
            latchBroken(p, broken);
            return false;
        }
    }

    static boolean currentDistance(Object receiver) {
        Port p = port();
        if (p == null) return false;
        try {
            return p.currentDistance(receiver);
        } catch (Throwable broken) {
            latchBroken(p, broken);
            return false;
        }
    }

    /** Never fed: the bridge still publishes the accepted raw distance. */
    static void distancePassed(Object receiver, int meters) {
        Port p = port();
        if (p != null) {
            try {
                p.distancePassed(receiver, meters);
                return;
            } catch (Throwable broken) {
                latchBroken(p, broken);
            }
        }
        synchronized (DanpungLane.class) {
            DanpungTurn.emittedMeters = meters;
        }
    }
}
