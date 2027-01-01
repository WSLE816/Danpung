// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.dnative;

import java.io.File;
import java.io.IOException;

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
    public static native int[] nativeNavigationImage(int kind, byte[] body);
    /** Decode directly into the body owned by this receiver's current BEGIN. */
    public static native int nativeRouteChunk(int[] state, byte[] body, String text, long now);
    private static native int nativeProjection(int op, int[] state, byte[] bytes, long now, long aux);

    public static int projection(int op, int[] state, byte[] bytes, long now, long aux) {
        try { return nativeProjection(op, state, bytes, now, aux); }
        catch (LinkageError missing) { return -1; }
    }

    private static final int[] EMPTY = new int[0];
    public static int event(int op,long x,long y) { return projection(op, EMPTY, null, x, y); }
    public static int next(int previous) { return event(150, previous, 0); }

    // The native encoder never calls Java. Only the completed string may
    // escape this thread, and a rejected row cannot reuse an earlier prefix.
    private static final ThreadLocal<byte[]> RECORD = new ThreadLocal<byte[]>();
    private static final java.nio.charset.Charset ASCII = java.nio.charset.Charset.forName("US-ASCII");

    public static String record(int op, int... state) {
        byte[] bytes = RECORD.get();
        if (bytes == null) RECORD.set(bytes = new byte[512]);
        try {
            int count = projection(op, state, bytes, 0, 0);
            return count > 0 && count <= bytes.length ? new String(bytes, 0, count, ASCII) : null;
        } finally {
            java.util.Arrays.fill(bytes, (byte)0);
        }
    }

    private static native int nativeTurnCorrection(int icon, int direction, int circle);
    private static native int[] nativeNavShape(int kind, byte[] body);

    /** Count fields only. No loading, session changes or Android calls from a navigation callback. */
    public static int[] navShape(int kind, byte[] body) {
        try { return nativeNavShape(kind, body); }
        catch (LinkageError unavailable) { return null; }
    }

    // Receiver-side protobuf and typed DCC4 decisions. These methods have no access to Android services.
    public static native byte[] nativeControlDescription(int operation, int[] spec, int enabled, int vent, int steps);
    public static native byte[] nativeControlReply(int kind, byte[] packet, int[] spans, int[] status, int countOrCode);
    public static native byte[] nativeControlEvent(byte[] property, int from, int to, int kind, int raw, int status);
    public static native byte[] nativeControlListen(byte[] packet, int[] spec, int[] out);
    public static native int nativeControlSnapshot(int mode, int[] input, int vent, int steps, int previous, int[] levels);
    public static native int[] nativeControlLayout(byte[] source, int sizeOrPreset);
    public static native byte[] nativeControlSession(int[] layout, int[] seed, int seatC, int[] declaration);
    public static native int[] nativeControlInfo(int[] spec);
    public static native boolean nativeControlSet(byte[] packet, int[] spec, int vent, int steps, int[] out);
    public static native int nativeControlChanges(int[] levels, int[] last, int mode, int heard,
            int pending, int force, int[] out);
    public static native int nativeControlWork(int stage, int pair, int target, int vent, int steps,
            long now, long sampled, int[] reply, int failure, int[] state);
    public static native int nativeControlRefresh(int kind, int mask, int shown, int enabled,
            long now, int[] state);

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
        if (cluster == null || !canSubmitPrimaryTbt()) return 1;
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
    private static final String PKG = "com.google.android.projection.sink";
    private static Platform platform = new Platform();
    private static String boot;
    private static boolean receiverLoaded, checked, climateOff;
    private static volatile boolean loaded, bound, broken, active;
    private static long lastCheck;
    private static Object session;
    private static final NativeFiles.Health HEALTH = new NativeFiles.Health(DAaBridge.class, DAaBridge.class);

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

    /** DCore와 AA의 공조 퓨즈만 따른다. 전역 공조 레일은 DCore가 게시한다. */
    private static boolean climateDisabled() {
        if ("off".equals(platform.climateRail())) return true;
        if (platform.off("D.off") || platform.off("D.off.safemode") || platform.off("DCore.off")
                || platform.off("DClimate.off")) return true;
        return platform.fused("dcrash.climate", boot) || platform.fused("dcrash.aa", boot);
    }

    // GPM uses 1 for success, 0 for a deferred bind.
    private static boolean bind() throws IOException {
        int result=platform.load(DAaBridge.class,boot,loaded,loaded,!bound);
        if(result==NativeFiles.FUSED)return false;
        if(result==NativeFiles.BAD_ABI){broken=true;return false;}
        loaded=true;
        bound=result==1||result==NativeFiles.READY;
        broken=result==NativeFiles.BAD_BIND;
        return bound;
    }

    private static synchronized boolean enabled(boolean hotPath) {
        if (broken || !receiverLoaded) return false;
        long now = platform.monoMs();
        if (hotPath && checked && NativeFiles.recent(now, lastCheck)) return active;
        checked = true;
        lastCheck = now;
        try {
            if (platform.switchedOff("DAA.off")) return active = false;
            if (boot == null) {
                if (!platform.libraryPresent() || !PKG.equals(platform.processName())
                        || !NativeFiles.ownFilesDir(platform.files)) return active = false;
                String id = platform.bootId();
                if (id == null) return active = false;
                boot = id;
            }
            climateOff = climateDisabled();
            if (hotPath && bound && active) return true;
            active=bind();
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
            int deadline = projection(214, EMPTY, null, timeoutMs, 0);
            if (deadline <= 0) return null;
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
            if (!platform.armSession(boot,DAaBridge.class)) { active=false; return; }
            session=receiver;
            HEALTH.watch(platform, "DAA-health");
        } catch (Throwable ignored) {}
    }

    public static synchronized void sessionEnd(Object receiver) {
        if (session==null || session!=receiver) return;
        platform.endSession(DAaBridge.class);
        session=null;
        DAaBridge.class.notifyAll();
    }
}
