// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.test;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Array;
import java.util.Arrays;
import java.util.Map;

/**
 * Host-only process isolation for replays that share one JVM. A test may have
 * only one of the four bridges on its class path. Bind just the fields being
 * reset in that process, never initialize the other apps or patch their DEX.
 * A changed or missing field must fail the test.
 */
public final class RuntimeFixture {
    private final Class<?> owner;
    private final Object receiver;

    private RuntimeFixture(Class<?> owner, Object receiver) {
        this.owner = owner;
        this.receiver = receiver;
    }

    private static RuntimeFixture of(Object target) {
        return new RuntimeFixture(target.getClass(), target);
    }

    private static RuntimeFixture app(String name) {
        try {
            return new RuntimeFixture(Class.forName("kr.danpung." + name), null);
        } catch (ClassNotFoundException missing) { throw new AssertionError(missing); }
    }

    private Field field(String key) {
        for (Class<?> c = owner; c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(key);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException parent) { }
        }
        throw new AssertionError(owner + " missing " + key);
    }

    private Object get(String key) {
        try { return field(key).get(receiver); }
        catch (IllegalAccessException failed) { throw new AssertionError(failed); }
    }

    private void set(Object value, String... keys) {
        try { for (String key : keys) field(key).set(receiver, value); }
        catch (IllegalAccessException failed) { throw new AssertionError(failed); }
    }

    private Object call(String name, Object... args) {
        for (Class<?> c = owner; c != null; c = c.getSuperclass()) {
            Method found = null;
            for (Method m : c.getDeclaredMethods()) {
                if (!name.equals(m.getName()) || m.getParameterTypes().length != args.length) continue;
                if (found != null) throw new AssertionError(c + " ambiguous " + name);
                found = m;
            }
            if (found == null) continue;
            try {
                found.setAccessible(true);
                return found.invoke(receiver, args);
            } catch (IllegalAccessException failed) { throw new AssertionError(failed); }
            catch (InvocationTargetException failed) { throw new AssertionError(failed.getCause()); }
        }
        throw new AssertionError(owner + " missing " + name);
    }

    public static void bridge(Class<?> target, Object replacement) {
        RuntimeFixture f = new RuntimeFixture(target, null);
        synchronized (target) {
            of(f.get("platform")).call("abandon");
            f.set(replacement, "platform");
            f.set(null, "boot");
            f.set(false, "loaded", "broken", "checked");
            switch (target.getSimpleName()) {
                case "DAaBridge":
                    f.set(false, "receiverLoaded", "bound", "active", "climateOff");
                    f.set(null, "session");
                    break;
                case "DIap2Bridge":
                    f.set(false, "accLoaded", "bound", "deferred", "bindFailed", "fused");
                    f.set(0L, "lastCheckMs");
                    break;
                case "DCarPlayBridge":
                case "DLanesBridge":
                    // A simulated device can itself declare "files". The product
                    // loads through Platform and clears only NativeFiles.files.
                    new RuntimeFixture(f.field("platform").getType(), replacement).set(null, "files");
                    f.set("new", "state");
                    f.set(0L, "lastCheckMs");
                    f.set(false, "session");
                    if ("DLanesBridge".equals(target.getSimpleName())) {
                        f.set(true, "resetEstimate");
                    } else {
                        f.set(false, "climateOn", "coreLoaded", "bound", "deferred", "bindFailed", "carplayChecked");
                        f.set(0L, "lastCarplayCheckMs");
                    }
                    break;
                default: throw new AssertionError(target.getName());
            }
            target.notifyAll();
        }
    }

    public static boolean lanesHot() {
        return (Boolean) app("dnative.DLanesBridge").call("enabled", true);
    }

    public static void confirmIap2() {
        RuntimeFixture f = app("dnative.DIap2Bridge");
        synchronized (f.owner) { of(f.get("platform")).call("confirm", f.get("FILE_LOCK")); }
    }

    public static void resetClimate() {
        RuntimeFixture f = app("cpc.DanpungClimate");
        synchronized (f.owner) {
            f.set(false, "stdGuarded");
            Arrays.fill((int[]) f.get("standard"), 0);
            f.set(null, "stdStartSwitch");
        }
    }

    public static void resetPolicy() {
        RuntimeFixture f = app("cpc.CarPlayPolicy");
        app("cpc.CpAppearance").call("sessionMode", 0);
        synchronized (f.get("LOCK")) {
            f.set((Long) f.get("policyRevision") + 1, "policyRevision");
            f.set(null, "lastFrame");
            f.set(0, "lastMode", "syncs", "laneGeneration");
            f.set(-1, "lastNightMs", "carNight", "pinnedKeyMask");
            f.set(false, "keyMaskPinned");
        }
        f.set(f.get("NATIVE"), "sink");
        f.set(f.get("VEHICLE"), "night");
    }

    public static void resetTelemetry() {
        RuntimeFixture f = app("cpc.CpVehicleTelemetry");
        f.set(null, "testSource");
        f.set(0, "musicSteps");
        synchronized (f.get("HSCAN_LOCK")) {
            f.set(null, "cachedHscanClass", "cachedEv");
            f.set(false, "hscanClassProbed");
            f.set(0L, "lastHscanMonoMs");
        }
    }

    public static void pinPeer(java.net.InetAddress peer) {
        app("cpc.VsChannel").set(peer, "pinnedAirPlayPeer");
    }

    public static void flushAa() { of(app("DanpungAaSide").get("snapshots")).call("drain"); }
    public static void flushMedia() { of(app("DanpungMediaPopup").get("writer")).call("drain"); }

    public static void restartAa() {
        RuntimeFixture f = app("DanpungAaSide");
        synchronized (f.owner) {
            f.call("bindBuffer", (Object)null);
            flushAa();
            synchronized (f.get("SNAP_IO")) {
                f.set(null, "ioRoot", "ioLast");
                Arrays.fill((int[]) f.get("DISK"), 0);
            }
            f.call("cancelIdleCallback", f.call("surfaceView"));
            f.set(null, "compactSurface", "splitSurface");
            f.set(false, "splitSelected", "compactActive");
            Arrays.fill((String[]) f.get("lines"), null);
            Arrays.fill((int[]) f.get("journal"), 0);
            f.call("resetSessionDiagLocked");
        }
    }

    public static void clearRing(Object popup) {
        synchronized (popup) {
            RuntimeFixture f = of(popup);
            Arrays.fill((String[]) f.get("ring"), null);
            int[] journal = (int[]) f.get("journal");
            Arrays.fill(journal, 0, 3, 0);
            journal[3] = -1;
        }
    }

    public static void resetResend() {
        RuntimeFixture f = app("DanpungResend");
        for (String field : new String[]{"F2", "F2_CLUSTER", "LANE", "LANE_CLUSTER"})
            Arrays.fill((Object[]) f.get(field), null);
        for (int[][] role : (int[][][]) f.get("timer"))
            for (int[] timer : role) Arrays.fill(timer, 0);
        for (int[] row : (int[][]) f.get("TOTAL")) Arrays.fill(row, 0);
        f.set(false, "armed");
        f.set(0, "sequence");
        f.set(null, "aaPolicy", "proposed");
    }

    public static int recorded(int role, int kind) {
        RuntimeFixture f = app("DanpungResend");
        byte[] data = ((byte[][]) f.get(kind == 1 ? "F2" : "LANE"))[role];
        return data == null ? 0 : data.length;
    }

    public static void resetGuide() {
        RuntimeFixture f = app("DanpungGuide");
        of(f.get("AA")).call("reset");
        of(f.get("CP")).call("reset");
        f.set(false, "heartOn");
        resetResend();
        f.set(0, "remainBroken");
        f.set(null, "remainBrokenCluster");
    }

    public static void resetMain() {
        RuntimeFixture f = app("DanpungMainOwner");
        synchronized (f.owner) {
            f.set(0, "serial");
            f.set(false, "nextInterval");
            f.set(null, "cpArrival");
            for (String name : new String[]{"OWN", "BEFORE", "RETIRED", "UNPUBLISHED"}) {
                Object array = f.get(name);
                Object blank = array instanceof boolean[] ? Boolean.FALSE : null;
                for (int i = 1; i <= 2; i++) Array.set(array,i,blank);
            }
        }
    }

    public static void resetOffer() {
        RuntimeFixture f = app("DanpungLaneOffer");
        f.set(null, "navi", "receiver");
        for (String field : new String[]{"publication", "received", "events"})
            Arrays.fill((int[]) f.get(field), 0);
    }

    public static void resetTurn() {
        RuntimeFixture f = app("DanpungTurn");
        f.set(false, "broken");
        f.set(0, "exitSide");
        f.call("reset", "test");
        int[] state = (int[]) f.get("state");
        synchronized (state) { Arrays.fill(state, 0); }
        Arrays.fill((int[]) f.get("reportAt"), 0);
        f.set(null, "turnM", "distM");
    }

    public static void resetNavi() {
        RuntimeFixture f = app("DanpungLane");
        synchronized (f.owner) {
            app("DanpungStockLanes").call("reset");
            f.call("session", 0, false);
            f.set(null, "projM", "laneBrokenCluster");
            f.set(0, "laneBroken");
        }
    }

    public static void resetLegacy() {
        RuntimeFixture f = app("DanpungNavBridge");
        synchronized (app("DanpungLane").owner) {
            ((Map<?,?>) f.get("RETIRED_LEGACY")).clear();
            ((Map<?,?>) f.get("CLOSED")).clear();
            for (Object output : ((Map<?,?>) f.get("OUTPUTS")).values())
                if (output != null) of(output).call("advance", f.get("RESTORE"));
            f.set(null, "speaker");
            f.set(false, "over", "states");
            f.set("", "rival");
        }
    }

    public static void resetCpLanes() {
        RuntimeFixture f = app("DanpungCpLaneSet");
        synchronized (f.owner) {
            Arrays.fill((int[]) f.get("sets"), 0);
            f.set(app("DanpungCpTurn").call("laneScope"), "scope");
            f.set(null, "currentHint", "blankOwner", "shownOwner", "lastOwner",
                    "pendingStatus", "directStatus", "pendingCluster", "directRevision");
            f.set(new Object(), "revision");
            f.set(false, "enabledValid");
        }
    }

    public static void replaceAutoRuntime(Object replacement) {
        RuntimeFixture f = app("DanpungAutoProjection");
        Object previous, enter, play, early;
        synchronized (f.owner) {
            previous = f.get("runtime");
            enter = f.get("enterTask"); play = f.get("playTask"); early = f.get("earlierTask");
            f.set(replacement,"runtime");
            f.set((Long) f.get("aaSessionGen") + 1, "aaSessionGen");
            f.set(null,"active","disconnected","enterTask","playTask","earlierTask");
            f.set(0L,"wirelessPeer");
            Arrays.fill((int[]) f.get("history"),0);
            ((java.util.List<?>) f.get("retired")).clear();
        }
        f.call("cancelAll",previous,enter,play,early);
    }

    public static void resetWindow() {
        app("DanpungStandard").set(false,"windowValid");
    }

    public static void resetHold() {
        int[] frame = (int[])app("DanpungStandard").get("display");
        synchronized (frame) { Arrays.fill(frame,0); }
    }

    public static boolean samplerRunning() {
        return (Boolean)app("DanpungStandard").get("samplerRunning");
    }

    public static void resetSpeed() {
        RuntimeFixture standard = app("DanpungStandard");
        synchronized (standard.owner) {
            int[] samples = (int[])standard.get("samples");
            synchronized (samples) { Arrays.fill(samples,0); }
            Arrays.fill((int[])standard.get("cadence"),0);
            standard.set(false,"samplerRunning");
        }
    }

    public static int laneMeters(Object state) {
        int code = (Integer)app("DanpungGuide").call("step",state,111,null,0L,0,0,0,0,0);
        return code < 0 ? -1 : ((int[])of(state).get("wire"))[35];
    }

    public static void resetCpDistances() {
        RuntimeFixture f = app("DanpungCpStandard");
        synchronized (f.owner) {
            ((Map<?,?>) f.get("DISTANCE")).clear();
            ((Map<?,?>) f.get("ANGLE")).clear();
            f.call("clearAllProgress");
            ((Map<?,?>) f.get("ROUTE_BEGIN_SEEN")).clear();
            resetHold();
        }
    }

    public static void resetCpTurn() {
        RuntimeFixture f = app("DanpungCpTurn");
        synchronized (f.owner) {
            of(f.get("TUNNEL")).call("cancel");
            f.call("clearRouteMessageToken", null, null);
            f.set(null, "owner", "current", "stepLast", "decisionLast");
            f.set(false, "guidanceDisabled");
            f.set(new Object(), "guidanceScope");
            f.call("clearTables");
            app("DanpungCpStandard").call("clearAllProgress");
            resetHold();
        }
    }
}
