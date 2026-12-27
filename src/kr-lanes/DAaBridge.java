// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.dnative;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;

/** GPM에서 순정 수신기의 적재가 끝난 뒤 호출하는 ABI v2 브리지. */
public final class DAaBridge {
    private DAaBridge() {}

    private static native int nativeAbiVersion();
    private static native int nativeBindAutoReceiver();
    public static native long nativeSinkCounts();
    public static native int nativeRouteDelta(int last, int current, int elapsed, int speed,
            int base, int longFrom, int extra, int margin);
    public static native int nativeNearTurn(int original, int moved, int quiet, int speed, int gear, int limit);
    public static native int nativeRouteFilter(int[] frame);
    public static native int nativeRouteLane(int[] frame);
    public static native int[] nativeNavigation(int kind, byte[] body);
    private static native int nativeProjection(int op, int[] state, byte[] bytes, long now, long aux);

    public static int projection(int op, int[] state, byte[] bytes, long now, long aux) {
        try { return nativeProjection(op, state, bytes, now, aux); }
        catch (LinkageError missing) { return -1; }
    }

    private static native int nativeTurnCorrection(int icon, int direction, int circle);
    private static native int[] nativeNavShape(int kind, byte[] body);

    /** Count fields only. No loading, session changes or Android calls from a navigation callback. */
    public static int[] navShape(int kind, byte[] body) {
        try { return nativeNavShape(kind, body); }
        catch (LinkageError unavailable) { return null; }
    }

    // Receiver-side protobuf and typed DCC4 decisions. These methods have no access to Android services.
    private static native int nativeReadControl(int kind, byte[] packet, int from, int to, int[] words, int limit);
    private static native byte[] nativeControlDescription(int operation, int[] spec, int enabled, int vent, int steps);
    private static native byte[] nativeControlReply(int kind, byte[] packet, int[] spans, int[] status, int countOrCode);
    private static native byte[] nativeControlEvent(byte[] property, int from, int to, int kind, int raw, int status);
    private static native int nativeControlMatch(int[] spec, int id, int area, int bits, int mixed, boolean set);
    private static native byte[] nativeControlListen(byte[] packet, int[] spec, int[] out);
    private static native int nativeControlSnapshot(int mode, int[] input, int vent, int steps, int previous, int[] levels);
    private static native int nativeControlLevel(int pair, int[] input, int previous, int vent, int steps, boolean display);
    private static native int nativeControlPlan(int pair, int target, int[] input, int vent, int steps, int[] out);
    private static native int nativeControlTarget(int pair, int kind, int raw, int vent, int steps);
    private static native int nativeControlLimit(int pair, int vent, int steps);
    private static native boolean nativeControlCatalog(int[] out);
    private static native int[] nativeControlLayout(byte[] source, int sizeOrPreset);
    private static native int[] nativeControlSession(int[] layout, int[] seed, int seatC);
    private static native int[] nativeControlInfo(int[] spec);
    private static native boolean nativeControlSet(byte[] packet, int[] spec, int vent, int steps, int[] out);
    private static native int nativeControlChanges(int[] levels, int[] last, int mode, int heard,
            int pending, int force, int[] out);
    private static native int nativeControlRaw(int pair, int level);
    private static native int nativeControlWork(int stage, int pair, int target, int vent, int steps,
            long now, long sampled, int[] reply, int failure, int[] state);
    private static native int nativeControlRefresh(int kind, int mask, int shown, int enabled,
            long now, int[] state);

    public static int controlWork(int stage, int pair, int target, int vent, int steps,
            long now, long sampled, int[] reply, int failure, int[] state) {
        try { return nativeControlWork(stage, pair, target, vent, steps, now, sampled, reply, failure, state); }
        catch (LinkageError missing) { return 8; } // NO_POLICY
    }

    public static int controlRefresh(int kind, int mask, int shown, int enabled, long now, int[] state) {
        try { return nativeControlRefresh(kind, mask, shown, enabled, now, state); }
        catch (LinkageError missing) { return -1; }
    }

    public static int controlChanges(int[] levels, int[] last, int mode, int heard, int pending,
            int force, int[] out) {
        try { return nativeControlChanges(levels, last, mode, heard, pending, force, out); }
        catch (LinkageError missing) { return -1; }
    }

    public static int controlRaw(int pair, int level) {
        try { return nativeControlRaw(pair, level); }
        catch (LinkageError missing) { return 0; }
    }

    /** Discovery only. Pass a private layout. The session freezes its smart control selection in slot 3. */
    public static int[] controlSession(int[] layout, int[] seed, int seatC) {
        try { return nativeControlSession(layout, seed, seatC); }
        catch (LinkageError missing) { return null; }
    }

    public static int[] controlLayout(byte[] source, int sizeOrPreset) {
        try { return nativeControlLayout(source, sizeOrPreset); }
        catch (LinkageError missing) { return null; }
    }

    public static int[] controlInfo(int[] spec) {
        try { return spec == null ? null : nativeControlInfo(spec); }
        catch (LinkageError missing) { return null; }
    }

    public static boolean controlSet(byte[] packet, int[] spec, int vent, int steps, int[] out) {
        try { return nativeControlSet(packet, spec, vent, steps, out); }
        catch (LinkageError missing) { return false; }
    }

    public static int controlSnapshot(int mode, int[] input, int vent, int steps, int previous, int[] levels) {
        try { return nativeControlSnapshot(mode, input, vent, steps, previous, levels); }
        catch (LinkageError missing) { return -1; }
    }

    public static int controlLevel(int pair, int[] input, int previous, int vent, int steps, boolean display) {
        try { return nativeControlLevel(pair, input, previous, vent, steps, display); }
        catch (LinkageError missing) { return -1; }
    }

    public static int controlPlan(int pair, int target, int[] input, int vent, int steps, int[] out) {
        try { return nativeControlPlan(pair, target, input, vent, steps, out); }
        catch (LinkageError missing) { return 8; } // NO_POLICY
    }

    public static int controlTarget(int pair, int kind, int raw, int vent, int steps) {
        try { return nativeControlTarget(pair, kind, raw, vent, steps); }
        catch (LinkageError missing) { return -2; } // T_OUT_OF_RANGE
    }

    public static int controlLimit(int pair, int vent, int steps) {
        try { return nativeControlLimit(pair, vent, steps); }
        catch (LinkageError missing) { return 0; }
    }

    public static boolean controlCatalog(int[] out) {
        try { return nativeControlCatalog(out); }
        catch (LinkageError missing) { return false; }
    }

    public static int controlMatch(int[] spec, int[] property, boolean set) {
        if (property == null || property.length < 4) return 0;
        try {
            return nativeControlMatch(spec, property[0], property[1], property[2], property[3], set);
        } catch (LinkageError missing) { return 0; }
    }

    public static byte[] controlListen(byte[] packet, int[] spec, int[] out) {
        try { return nativeControlListen(packet, spec, out); }
        catch (LinkageError missing) { return null; }
    }

    public static byte[] controlDescription(int operation, int[] spec, int enabled, int vent, int steps) {
        try { return nativeControlDescription(operation, spec, enabled, vent, steps); }
        catch (LinkageError missing) { return null; }
    }

    public static byte[] controlReply(int kind, byte[] packet, int[] spans, int[] status, int countOrCode) {
        try { return nativeControlReply(kind, packet, spans, status, countOrCode); }
        catch (LinkageError missing) { return null; }
    }

    public static byte[] controlEvent(byte[] property, int from, int to, int kind, int raw, int status) {
        try { return nativeControlEvent(property, from, to, kind, raw, status); }
        catch (LinkageError missing) { return null; }
    }

    /** Pure channel-13 decoding. Failure never submits a request or changes its output buffer. */
    public static int readControl(int kind, byte[] packet, int from, int to, int[] words, int limit) {
        try {
            return nativeReadControl(kind, packet, from, to, words, limit);
        } catch (LinkageError missing) {
            return -1;
        }
    }

    /** Zero keeps the unmodified OEM turn and direction, including when DAA is disabled. */
    public static int turnCorrection(int icon, int direction, int circle) {
        if (!loaded || !bound || !active || broken) return 0;
        try {
            return nativeTurnCorrection(icon, direction, circle);
        } catch (LinkageError unavailable) {
            return 0;
        }
    }
    private static native boolean nativeClimateExchange(int op, int expected, int timeoutMs, int[] reply);
    private static native int nativePrimaryTbt(int type, int side, int directionBits, int distanceBits,
                                               int a5, int a6, int unit, int bar, int error);

    // Called from JNI after DTR1, before the first request byte. Never bind, wait
    // for a session monitor or change a climate switch on the projection owner path.
    private static boolean canSubmitPrimaryTbt() {
        return loaded && bound && active && !broken && !Thread.currentThread().isInterrupted();
    }

    /** Positive selects the existing local sender, zero confirms delivery, negative forbids replay. */
    public static int submitTbt(Object cluster, int type, int side, float direction, float distance,
                                int a5, int a6, int unit, int bar, int error) {
        if (cluster == null || !(loaded && bound && active && !broken) || Thread.currentThread().isInterrupted()) return 1;
        try {
            return platform.primary(type, side, Float.floatToRawIntBits(direction),
                    Float.floatToRawIntBits(distance), a5, a6, unit, bar, error);
        } catch (UnsatisfiedLinkError unavailable) {
            return 1;
        } catch (Throwable uncertain) {
            return -1;
        }
    }

    public static int clearTbt(Object cluster) {
        return submitTbt(cluster, 0, 0, 0f, 0f, -1, 0, 0, 0, -1);
    }

    static final int WHY_UNAVAILABLE = 12;
    private static final int WORDS = 26;
    private static final long RECHECK_MS = 1000L, HEALTHY_MS = 5000L, WINDOW_MS = 600000L;
    private static final String PKG = "com.google.android.projection.sink";
    private static Platform platform = new Platform();
    private static String boot;
    private static boolean receiverLoaded, checked, climateOff;
    private static volatile boolean loaded, bound, broken, active;
    private static long lastCheck, sessionStartMs;
    private static Object session;
    private static String ownGuard;
    private static Thread watcher;

    static class Platform extends NativeFiles {
        Platform() {
            super("d_aa.");
            files = new File("/data/data/" + PKG + "/files");
        }

        boolean libraryPresent() { return new File("/system/lib/libDAA.so").isFile(); }
        int loadAbi() {
            System.load("/system/lib/libDAA.so");
            return nativeAbiVersion();
        }
        int bind() { return nativeBindAutoReceiver(); }
        boolean exchange(int op, int expected, int timeoutMs, int[] reply) {
            return nativeClimateExchange(op, expected, timeoutMs, reply);
        }
        int primary(int type, int side, int direction, int distance, int a5, int a6, int unit, int bar, int error) {
            return nativePrimaryTbt(type, side, direction, distance, a5, a6, unit, bar, error);
        }
        String climateRail() {
            try { return android.os.SystemProperties.get("sys.danpung.d.climate", ""); }
            catch (Throwable ignored) { return ""; }
        }
    }

    static synchronized void resetForTest(Platform p) {
        platform = p;
        boot = null;
        receiverLoaded = loaded = bound = broken = checked = active = climateOff = false;
        session = null;
        ownGuard = null;
        DAaBridge.class.notifyAll();
    }

    private static boolean fusedSession(long[] guard, boolean entering) throws IOException {
        if (guard[0] < 2) return false;
        if (guard[1] == 0) return true;
        if (!entering) return false; // 두 번째 세션에 5초 생존을 확인할 기회를 준다.
        platform.writeMarker("sess_guard", boot + " " + guard[0] + " 0");
        return true;
    }
    /** DCore와 AA의 공조 퓨즈만 따른다. 전역 공조 레일은 DCore가 게시한다. */
    private static boolean climateDisabled() {
        if ("off".equals(platform.climateRail())) return true;
        if (platform.off("D.off") || platform.off("D.off.safemode") || platform.off("DCore.off")
                || platform.off("DClimate.off")) return true;
        return platform.fused("dcrash.climate", boot) || platform.fused("dcrash.aa", boot);
    }

    // 반드시 프로세스 잠금 안에서 수행한다. DEFERRED면 같은 적재 카운트로 다음 바인딩을 기다린다.
    private static boolean bind() throws IOException {
        String marker = "v=1 boot=" + boot;
        if (marker.equals(platform.readMarker("loading")) || fusedSession(platform.counter("sess_guard", boot), !loaded)) return false;
        long[] starts = platform.counter("starts", boot);
        if (starts[1] > 2) return false;
        if (bound) return true;
        if (!loaded) {
            long now = platform.now();
            if (starts[1] == 0 || now < starts[0] || now - starts[0] >= WINDOW_MS) {
                starts[0] = now;
                starts[1] = 0;
            }
            platform.writeMarker("starts", boot + " " + starts[0] + " " + (++starts[1]));
            if (starts[1] > 2) return false;
        }
        platform.writeMarker("loading", marker);
        try {
            if (!loaded) {
                if (platform.loadAbi() != 2) { broken = true; return false; }
                loaded = true;
            }
            int result = platform.bind();
            bound = result == 1;
            broken = !bound && result != 0;
            return bound;
        } catch (Throwable failure) {
            broken = true;
            return false;
        } finally {
            try { platform.clearMarker("loading"); } catch (IOException ignored) {}
        }
    }

    private static synchronized boolean enabled(boolean hotPath) {
        if (broken || !receiverLoaded) return false;
        long now = platform.monoMs();
        if (hotPath && checked && now >= lastCheck && now - lastCheck < RECHECK_MS) return active;
        checked = true;
        lastCheck = now;
        try {
            if (platform.off("D.off") || platform.off("D.off.safemode") || platform.off("DAA.off")) return active = false;
            if (boot == null) {
                if (!platform.libraryPresent() || !PKG.equals(platform.processName())
                        || !NativeFiles.ownFilesDir(platform.files)) return active = false;
                String id = platform.bootId();
                if (id == null) return active = false;
                boot = id;
            }
            climateOff = climateDisabled();
            if (hotPath && bound && active) return true;
            RandomAccessFile guard = platform.guardLock();
            try { active = bind(); } finally { guard.close(); }
        } catch (Throwable unavailable) {
            if (!loaded) active = false;
        }
        return active;
    }

    public static synchronized void onAutoReceiverLoaded() {
        receiverLoaded = true;
        enabled(false);
    }

    /**
     * libDAA.so ↔ DCore DCL1 단일 경로. null은 레일이 없어 아무것도 보내지 않았다는 뜻이다(fail-closed).
     * 이미 시도한 쓰기는 데몬이 죽어도 재전송하지 않는다.
     */
    public static int[] tryClimateExchange(int op, int expected, int timeoutMs) {
        Platform p;
        synchronized (DAaBridge.class) {
            p = platform;
            if ("off".equals(p.climateRail()) || !enabled(true) || climateOff) return null;
        }
        int[] words = new int[WORDS];
        try {
            int deadline = timeoutMs <= 0 ? 600 : Math.min(timeoutMs, 600);
            if (p.exchange(op, expected, deadline, words)) return words;
        } catch (Throwable failure) {
            synchronized (DAaBridge.class) { broken = true; }
        }
        java.util.Arrays.fill(words, 0);
        words[0] = 3;
        words[1] = WHY_UNAVAILABLE;
        return words;
    }

    public static synchronized boolean controlsReady(Object receiver) {
        return receiver != null && session == receiver && loaded && bound && active && !broken;
    }

    public static synchronized void sessionStart(Object receiver) {
        if (receiver == null || session == receiver || !enabled(false)) return;
        try {
            RandomAccessFile guard = platform.guardLock();
            try {
                long[] previous = platform.counter("sess_guard", boot);
                if (fusedSession(previous, true)) { active = false; return; }
                String marker = boot + " " + (previous[0] + 1) + " " + Math.max(1L, platform.now());
                platform.writeMarker("sess_guard", marker);
                session = receiver;
                ownGuard = marker;
                sessionStartMs = platform.monoMs();
            } finally { guard.close(); }
            if (watcher == null) {
                Thread t = new Thread(new Runnable() {
                    public void run() { watch(); }
                }, "DAA-health");
                t.setDaemon(true);
                t.start();
                watcher = t;
            }
            DAaBridge.class.notifyAll();
        } catch (Throwable ignored) {}
    }
    private static void clearOwnGuard() throws IOException {
        if (ownGuard == null) return;
        RandomAccessFile guard = platform.guardLock();
        try {
            if (ownGuard.equals(platform.readMarker("sess_guard"))) platform.clearMarker("sess_guard");
            ownGuard = null;
        } finally { guard.close(); }
    }
    private static synchronized void watch() {
        for (;;) {
            try {
                if (ownGuard == null) {
                    DAaBridge.class.wait();
                } else {
                    long elapsed = Math.max(0L, platform.monoMs() - sessionStartMs);
                    if (elapsed >= HEALTHY_MS) clearOwnGuard();
                    else DAaBridge.class.wait(HEALTHY_MS - elapsed);
                }
            } catch (Throwable failure) {
                try { DAaBridge.class.wait(RECHECK_MS); } catch (InterruptedException ignored) {}
            }
        }
    }
    public static synchronized void sessionEnd(Object receiver) {
        if (session == null || session != receiver) return;
        try { clearOwnGuard(); } catch (Throwable ignored) {}
        session = null;
        ownGuard = null;
        DAaBridge.class.notifyAll();
    }
}
