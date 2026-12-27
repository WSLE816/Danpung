package kr.danpung.dnative;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;

/** 네 앱이 같은 JNI ABI를 쓰되 적재 및 세션 실패 기록은 앱별로 격리한다. */
public final class DLanesBridge {
    private DLanesBridge() {}

    private static native int nativeAbiVersion();
    private static native boolean nativeEncodeLane(byte[] frame, int laneIndex, int laneCount,
                                                   int packedArrowsColors, int maneuverHint);
    private static native int nativeRecolourFrame(byte[] srcFrame, int maneuverFamily, int dimMode,
                                                  boolean highlight, byte[] outFrame);
    private static native int nativeAaStepHint(int maneuverType, int turnSide, int roundaboutAngle);
    private static native boolean nativeEncodeAaFrame(byte[] rows, int type, int options, byte[] output);
    private static native int nativeEncodeCpFrame(byte[] frame, int[] status, int[] a, int[] b, int[] c);
    private static native int nativeLaneData(int op, int value, byte[] src, byte[] dst);
    private static native boolean nativeCpAngles(int old, int status, int[] normal, int[] marks, int[] row);

    private static native int nativeCpExits(int[] set);
    private static native int nativeCpLane(byte[] blob, int[] scratch);
    private static native int nativeStockState(int op, byte[] frame, int meters, long now);
    private static native int nativeStockDirections(byte[] frame);
    private static native boolean nativeRenderJunction(byte[] frame, int choice);
    private static native int nativeCompareJunction(int stock, int phone, int stockAge, int phoneAge,
                                                     int kmh, int min, int max, int flags);
    private static native int nativeLaneEstimate(int op, byte[] frame, int[] sample, long now, long stockAt);
    private static native int nativeCpJunction(int[] request, int[] set);
    private static native int nativeTunnelMotion(int[] frame, int op, int value, long at, long now);
    private static native int nativeGuidance(int operation, int[] state, long now, long aux);
    private static native int nativeLaneInfo(byte[] layout, byte[] shown, int[] rows);

    // Private contract with d-lanes/lanes/junction.rs.
    public static final int PAIRED = 1, ALLOW_THROUGH = 4, ALLOW_TURN = 8, EARLY = 32;
    public static final int UNRELIABLE = -1, NO_MATCH = 0, THROUGH = 1, TURN = 2;

    private static final long WINDOW_MS = 600000L;
    private static final long HEALTHY_MS = 5000L;
    private static final long RECHECK_MS = 1000L;
    // 같은 프로세스 내 스레드 간 FileChannel.lock() 중첩(OverlappingFileLockException)을 직렬화한다.
    private static final Object FILE_LOCK = new Object();
    private static Platform platform = new Platform();
    private static String boot;
    private static String state = "new";
    private static boolean loaded;
    private static boolean broken;
    private static boolean resetEstimate = true;
    private static boolean checked;
    private static long lastCheckMs;
    private static boolean session;
    private static String ownGuard;
    private static long sessionSinceMono;
    private static Thread healthWorker;

    // Android Context 없이 사용하는 경로와 호스트 시험의 주입 지점.
    static class Platform extends NativeFiles {
        File data = new File("/data/data");

        Platform() { super("d_lanes."); }

        void report(String key, String value) throws Exception {
            Class.forName("android.os.SystemProperties").getMethod("set", String.class, String.class)
                    .invoke(null, key, value);
        }

        boolean libraryPresent() {
            return new File("/system/lib/libDLanes.so").isFile();
        }

        int loadAbi() {
            System.load("/system/lib/libDLanes.so");
            return nativeAbiVersion();
        }
    }

    static synchronized void resetForTest(Platform replacement) {
        platform = replacement;
        platform.files = null;
        boot = null;
        state = "new";
        loaded = false;
        broken = false;
        resetEstimate = true;
        checked = false;
        lastCheckMs = 0L;
        session = false;
        ownGuard = null;
        sessionSinceMono = 0L;
        DLanesBridge.class.notifyAll();
    }

    private static String role(String pkg) {
        if ("com.google.android.projection.sink".equals(pkg)) return "gpm";
        if ("com.daudio.app.dipo".equals(pkg)) return "dipo";
        if ("com.tcc.iap2server".equals(pkg)) return "iap2";
        return "com.mnsoft.navi".equals(pkg) ? "navi" : null;
    }

    private static String packageName() throws IOException {
        String pkg = platform.processName();
        int colon = pkg.indexOf(':');
        return colon >= 0 ? pkg.substring(0, colon) : pkg;
    }

    // Last observed state for this boot. Never use the diagnostic to admit a load.
    private static void changeState(String next) {
        if (state.equals(next)) return;
        state = next;
        try {
            String id = role(packageName());
            if (id != null) platform.report("sys.danpung.d.lanes." + id, next);
        } catch (Throwable ignored) { /* diagnostics must not affect the fuse */ }
    }

    private static boolean appDirectory() throws IOException {
        String pkg = packageName();
        if (role(pkg) == null) return false;
        File dir = new File(new File(platform.data, pkg), "files");
        if (!NativeFiles.ownFilesDir(dir)) return false;
        String id = platform.bootId();
        if (id == null) return false;
        platform.files = dir;
        boot = id;
        return true;
    }

    private static boolean disabled() {
        return platform.off("D.off")
                || platform.off("D.off.safemode")
                || platform.off("DLanes.off");
    }

    private static boolean diskFused() throws IOException {
        String marker = "v=1 boot=" + boot;
        if (marker.equals(platform.readMarker("loading"))) return true;
        long[] guard = platform.counter("sess_guard", boot);
        if (guard[0] >= 2 && guard[1] == 0) return true;
        return platform.counter("starts", boot)[1] > 2;
    }

    // 패키지 락 안에서만 호출한다. 시각 0은 이번 부팅의 세션 퓨즈로 예약한다.
    private static boolean latchUnclean(long[] guard) throws IOException {
        if (guard[0] < 2) return false;
        if (guard[1] != 0) platform.writeMarker("sess_guard", boot + " " + guard[0] + " 0");
        changeState("fused");
        return true;
    }

    private static void initialize() throws IOException {
        if (!platform.libraryPresent() || !appDirectory()) {
            changeState("absent");
            return;
        }
        synchronized (FILE_LOCK) {
            RandomAccessFile guard = platform.guardLock();
            try {
                String marker = "v=1 boot=" + boot;
                long now = platform.now();
                long[] starts = platform.counter("starts", boot);
                if (marker.equals(platform.readMarker("loading")) || latchUnclean(platform.counter("sess_guard", boot))
                        || starts[1] > 2) {
                    changeState("fused");
                    return;
                }
                if (starts[1] == 0 || now < starts[0] || now - starts[0] >= WINDOW_MS) {
                    starts[0] = now;
                    starts[1] = 0;
                }
                long count = starts[1] + 1;
                platform.writeMarker("starts", boot + " " + starts[0] + " " + count);
                if (count > 2) {
                    changeState("fused");
                    return;
                }
                platform.writeMarker("loading", marker);
            changeState("loading");
                int abi;
                try {
                    abi = platform.loadAbi();
                } catch (Throwable failure) {
                    try { platform.clearMarker("loading"); } catch (IOException ignored) {}
                    broken = true;
                    changeState("absent");
                    return;
                }
                if (abi != 2) {
                    try { platform.clearMarker("loading"); } catch (IOException ignored) {}
                    broken = true;
                    changeState("absent");
                    return;
                }
                try { platform.clearMarker("loading"); } catch (IOException ignored) {}
                loaded = true;
                changeState("on");
            } finally {
                guard.close();
            }
        }
    }

    private static synchronized boolean enabled(boolean hotPath) {
        if (broken) return false;
        long nowMono = platform.monoMs();
        if (hotPath && checked && nowMono >= lastCheckMs && nowMono - lastCheckMs < RECHECK_MS) {
            return loaded && "on".equals(state);
        }
        lastCheckMs = nowMono;
        checked = true;
        if (hotPath && loaded && "on".equals(state)) {
            if (disabled()) {
                changeState("off");
                return false;
            }
            return true;
        }
        if (disabled()) {
            changeState("off");
            return false;
        }
        if (loaded) {
            try {
                changeState(diskFused() ? "fused" : "on");
            } catch (Throwable ignored) {
                // 일시적 파일 경합/I/O 오류는 이미 적재된 브리지를 absent로 강등하지 않는다.
            }
            return "on".equals(state);
        }
        try {
            initialize();
        } catch (Throwable failure) {
            changeState("absent");
        }
        return "on".equals(state);
    }

    static synchronized boolean hotEnabledForTest() {
        return enabled(true);
    }

    static synchronized String state() {
        enabled(false);
        return state;
    }

    private static synchronized void nativeFailed() {
        broken = true;
        changeState("absent");
    }

    public static boolean encodeLane(byte[] frame, int laneIndex, int laneCount,
                                     int packedArrowsColors, int maneuverHint) {
        if (enabled(true)) {
            try {
                return nativeEncodeLane(frame, laneIndex, laneCount, packedArrowsColors, maneuverHint);
            } catch (Throwable failure) { nativeFailed(); }
        }
        return false;
    }

    public static int recolourFrame(byte[] src, int family, int dim, boolean highlight, byte[] out) {
        if (enabled(true)) {
            try {
                return nativeRecolourFrame(src, family, dim, highlight, out);
            } catch (Throwable failure) { nativeFailed(); }
        }
        return -1;
    }

    public static int tunnelMotion(int[] frame, int op, int value, long at, long now) {
        if (enabled(true)) {
            try { return nativeTunnelMotion(frame, op, value, at, now); }
            catch (Throwable failure) { nativeFailed(); }
        }
        return -2;
    }

    /** Only the private request receives a decision. The displayed lane set remains immutable. */
    public static boolean cpJunction(int[] request, int[] set) {
        if (request != null && request != set && enabled(true)) {
            try { return nativeCpJunction(request, set) == 1; }
            catch (Throwable failure) { nativeFailed(); }
        }
        return false;
    }

    /** Zero indicates unavailable or incomplete geometry. */
    public static int cpExitScores(int[] set) {
        if (set != null && enabled(true)) {
            try { return nativeCpExits(set); }
            catch (Throwable failure) { nativeFailed(); }
        }
        return 0;
    }

    /** Select one engine for the whole message. Nothing is retained across calls. */
    public static int[] cpLaneBuffer() {
        return enabled(true) ? new int[18] : null;
    }

    /** A JNI failure after a frame has started invalidates this frame. */
    public static int cpLaneRecord(byte[] blob, int[] scratch) {
        if (blob != null && scratch != null && enabled(true)) {
            try { return nativeCpLane(blob, scratch); }
            catch (Throwable failure) { nativeFailed(); }
        }
        return -1;
    }

    /** Native frame and delivery operations. Unavailable state never grants a projected write. */
    public static int stockState(int op, byte[] frame, int meters, long now) {
        if (enabled(true)) {
            try { return nativeStockState(op, frame, meters, now); }
            catch (Throwable failure) { nativeFailed(); }
        }
        return -1;
    }

    /** One event under Navi's lane lock. Never carry a recommendation over a missing event. */
    public static synchronized int laneEstimate(int op, byte[] frame, int[] sample, long now, long stockAt) {
        if (enabled(true)) {
            try {
                int result = nativeLaneEstimate(op | (resetEstimate ? 256 : 0), frame, sample, now, stockAt);
                resetEstimate = result < 0;
                return result;
            } catch (Throwable failure) { nativeFailed(); }
        }
        resetEstimate = true;
        return -1;
    }

    /** Header plus bounded UTF-16 code units, no charset substitution. */
    public static int[] property(String value, int prefix) {
        if (value == null || value.length() > 91 || prefix < 0 || prefix > 128 - value.length()) return null;
        int[] data = new int[prefix + value.length()];
        for (int i = 0; i < value.length(); i++) data[prefix + i] = value.charAt(i);
        return data;
    }

    public static int guidance(int op, int[] words, long now, long aux) {
        if (enabled(true)) {
            try { return nativeGuidance(op, words, now, aux); }
            catch (Throwable failure) { nativeFailed(); }
        }
        return -1;
    }

    public static int laneInfo(byte[] layout, byte[] shown, int[] rows) {
        if (layout != null && shown != null && enabled(true)) {
            try { return nativeLaneInfo(layout, shown, rows); }
            catch (Throwable failure) { nativeFailed(); }
        }
        return -1;
    }

    public static int stockDirections(byte[] frame) {
        if (frame == null || frame.length < 67) return 0;
        if (enabled(true)) {
            try { return nativeStockDirections(frame); }
            catch (Throwable failure) { nativeFailed(); }
        }
        return 0;
    }

    public static int compareJunction(int stock, int phone, int stockAge, int phoneAge, int kmh,
                                      int min, int max, int flags) {
        if (enabled(true)) {
            try { return nativeCompareJunction(stock, phone, stockAge, phoneAge, kmh, min, max, flags); }
            catch (Throwable failure) { nativeFailed(); }
        }
        return UNRELIABLE;
    }

    /** Only a private clone is writable. Keep all bytes after the OEM arrow table. */
    public static byte[] renderJunction(byte[] layout, int choice) {
        if (layout == null || layout.length < 67 || choice < 1 || choice > 5) return null;
        if (enabled(true)) {
            byte[] out = layout.clone();
            try { return nativeRenderJunction(out, choice) ? out : null; }
            catch (Throwable failure) { nativeFailed(); }
        }
        return null;
    }

    public static int aaStepHint(int type, int side, int angle) {
        if (enabled(true)) {
            try {
                return nativeAaStepHint(type, side, angle);
            } catch (Throwable failure) { nativeFailed(); }
        }
        return 0;
    }

    /** 한 화면 안에서 엔진을 바꾸지 않는다. 실패한 화면의 일부를 호출자에게 내보내지 않는다. */
    public static byte[] aaFrame(byte[] rows, int type, boolean dim, boolean highlight) {
        byte[] result = new byte[81];
        if (enabled(true)) {
            try {
                int options = (dim ? 1 : 0) | (highlight ? 2 : 0);
                return nativeEncodeAaFrame(rows, type, options, result) ? result : null;
            } catch (Throwable failure) { nativeFailed(); }
        }
        return null;
    }

    static int laneData(int op, int value, byte[] src, byte[] dst) {
        if (enabled(true)) {
            try { return nativeLaneData(op, value, src, dst); }
            catch (Throwable failure) { nativeFailed(); }
        }
        return -9;
    }

    public static int[] cpAngles(int[] source, int status, int[] normal, int[] marks) {
        if (source != null && source.length >= 4 && enabled(true)) {
            int[] result = new int[4];
            try { if (nativeCpAngles(source[0], status, normal, marks, result)) return result; }
            catch (Throwable failure) { nativeFailed(); }
        }
        return source;
    }

    public static int cpFrame(byte[] copy, int[] status, int[] a, int[] b, int[] c) {
        if (enabled(true)) {
            try { return nativeEncodeCpFrame(copy, status, a, b, c); }
            catch (Throwable failure) { nativeFailed(); }
        }
        return -1;
    }

    public static synchronized void sessionStart() {
        if (session || !enabled(false)) return;
        try {
            synchronized (FILE_LOCK) {
                RandomAccessFile guard = platform.guardLock();
                try {
                    long[] receipt = platform.counter("sess_guard", boot);
                    if (latchUnclean(receipt)) return;
                    long wall = Math.max(1L, platform.now());
                    String nextGuard = boot + " " + (receipt[0] + 1) + " " + wall;
                    platform.writeMarker("sess_guard", nextGuard);
                    sessionSinceMono = platform.monoMs();
                    ownGuard = nextGuard;
                    session = true;
                } finally {
                    guard.close();
                }
            }
            if (healthWorker == null) {
                Thread worker = new Thread(new Runnable() {
                    public void run() { watchSessions(); }
                }, "DLanes-health");
                worker.setDaemon(true);
                worker.start();
                healthWorker = worker;
            }
            DLanesBridge.class.notifyAll();
        } catch (Throwable ignored) {
            // 적재된 상태에서 가드 파일 I/O 실패로 nativeFailed()를 호출하지 않는다.
        }
    }

    // 세션이 바뀌면 같은 작업자를 깨운다. 단조 시계가 5초에 미달하면 남은 시간만 다시 기다린다.
    private static void watchSessions() {
        for (;;) {
            Platform p = null;
            File dir = null;
            String target = null;
            try {
                synchronized (DLanesBridge.class) {
                    if (session && ownGuard != null) {
                        long elapsed = platform.monoMs() - sessionSinceMono;
                        long left = HEALTHY_MS - (elapsed < 0L ? 0L : elapsed);
                        if (left <= 0L) {
                            p = platform;
                            dir = platform.files;
                            target = ownGuard;
                        } else {
                            DLanesBridge.class.wait(Math.min(left, HEALTHY_MS));
                            continue;
                        }
                    } else {
                        DLanesBridge.class.wait();
                        continue;
                    }
                }
                clearGuardFile(p, dir, target);
                synchronized (DLanesBridge.class) {
                    if (dir == platform.files && target.equals(ownGuard)) ownGuard = null;
                }
            } catch (InterruptedException ignored) {
                // 다음 순회에서 현재 세션과 시각을 다시 읽는다.
            } catch (Throwable ignored) {
                // 가드 정리 I/O 실패는 loaded 상태를 강등하지 않으며 잠시 대기 후 재시도한다.
                try {
                    synchronized (DLanesBridge.class) {
                        if (session && dir == platform.files && target != null && target.equals(ownGuard)) {
                            DLanesBridge.class.wait(RECHECK_MS);
                        }
                    }
                } catch (InterruptedException retryIgnored) {
                    // 다음 순회에서 상태를 다시 확인한다.
                }
            }
        }
    }

    private static void clearGuardFile(Platform p, File dir, String target) throws IOException {
        synchronized (FILE_LOCK) {
            p.clearMatchingGuard(dir, target);
        }
    }

    private static void clearOwnGuard() throws IOException {
        if (ownGuard == null || platform.files == null) return;
        clearGuardFile(platform, platform.files, ownGuard);
        ownGuard = null;
    }

    public static synchronized void sessionHealthy() {
        try {
            if (session && ownGuard != null && platform.monoMs() - sessionSinceMono >= HEALTHY_MS)
                clearOwnGuard();
        } catch (Throwable ignored) {
            // 적재된 상태에서 가드 정리 I/O 실패로 nativeFailed()를 호출하지 않는다.
        }
    }

    public static synchronized void sessionEnd() {
        try {
            if (session) clearOwnGuard();
        } catch (Throwable ignored) {
            // 적재된 상태에서 가드 정리 I/O 실패로 nativeFailed()를 호출하지 않는다.
        }
        ownGuard = null;
        session = false;
        DLanesBridge.class.notifyAll();
    }
}
