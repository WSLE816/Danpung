package kr.danpung.dnative;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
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
    private static native boolean nativeEncodeCpFrame(byte[] frame, long metadata, int hint);

    private static final long WINDOW_MS = 600000L;
    private static final long HEALTHY_MS = 5000L;
    private static final long RECHECK_MS = 1000L;
    // 같은 프로세스 내 스레드 간 FileChannel.lock() 중첩(OverlappingFileLockException)을 직렬화한다.
    private static final Object FILE_LOCK = new Object();
    private static Platform platform = new Platform();
    private static File files;
    private static String boot;
    private static String state = "new";
    private static boolean loaded;
    private static boolean broken;
    private static boolean checked;
    private static long lastCheckMs;
    private static boolean session;
    private static String ownGuard;
    private static long sessionSinceMono;
    private static Thread healthWorker;

    // Android Context 없이 사용하는 경로와 호스트 시험의 주입 지점.
    static class Platform {
        File control = new File("/data/nemesis/danpung-control");
        File data = new File("/data/data");
        File proc = new File("/proc");

        boolean libraryPresent() {
            return new File("/system/lib/libDLanes.so").isFile();
        }

        boolean isFile(File path) {
            return path.isFile();
        }

        int loadAbi() {
            System.load("/system/lib/libDLanes.so");
            return nativeAbiVersion();
        }

        boolean replace(File temporary, File target) throws IOException {
            return temporary.renameTo(target);
        }

        long monoMs() {
            return System.nanoTime() / 1000000L;
        }

        long now() {
            try {
                double seconds = Double.parseDouble(readToken(new File(proc, "uptime"), ' '));
                if (seconds >= 0 && seconds < Long.MAX_VALUE / 1000L) return (long)(seconds * 1000);
            } catch (Exception ignored) {}
            return monoMs();
        }
    }

    static synchronized void resetForTest(Platform replacement) {
        platform = replacement;
        files = null;
        boot = null;
        state = "new";
        loaded = false;
        broken = false;
        checked = false;
        lastCheckMs = 0L;
        session = false;
        ownGuard = null;
        sessionSinceMono = 0L;
        DLanesBridge.class.notifyAll();
    }

    // cmdline은 첫 NUL 이전만 읽는다. 손상된 영수증이 무한히 커져도 읽기량은 제한된다.
    private static String readToken(File path, int delimiter) throws IOException {
        FileInputStream in = new FileInputStream(path);
        try {
            byte[] bytes = new byte[257];
            int used = 0;
            while (used < bytes.length) {
                int n = in.read(bytes, used, bytes.length - used);
                if (n < 0) return new String(bytes, 0, used, "US-ASCII");
                for (int i = used; i < used + n; i++)
                    if (bytes[i] == delimiter) return new String(bytes, 0, i, "US-ASCII");
                used += n;
            }
            throw new IOException("record too long");
        } finally {
            in.close();
        }
    }

    private static String read(String name) throws IOException {
        return read(platform, files, name);
    }

    private static String read(Platform p, File dir, String name) throws IOException {
        File f = new File(dir, name);
        if (!p.isFile(f)) return "";
        try {
            return readToken(f, '\n');
        } catch (FileNotFoundException e) {
            if (!f.exists()) return "";
            throw e;
        }
    }

    private static void write(String name, String record) throws IOException {
        File tmp = new File(files, name + ".tmp");
        FileOutputStream stream = new FileOutputStream(tmp);
        try {
            stream.write((record + "\n").getBytes("US-ASCII"));
        } finally {
            stream.close();
        }
        if (!platform.replace(tmp, new File(files, name))) throw new IOException("rename " + name);
    }

    private static void clear(String name) throws IOException {
        clear(files, name);
    }

    private static void clear(File dir, String name) throws IOException {
        File f = new File(dir, name);
        if (!f.exists()) return;
        if (!f.delete() && f.exists()) throw new IOException("unlink " + name);
    }

    // 같은 패키지의 :subproc와 갱신이 겹쳐도 카운터와 loading의 관찰 순서를 보존한다.
    private static RandomAccessFile lock(File dir) throws IOException {
        RandomAccessFile f = new RandomAccessFile(new File(dir, "d_lanes.lock"), "rw");
        try {
            f.getChannel().lock();
            return f;
        } catch (Throwable t) {
            f.close();
            throw t;
        }
    }

    /**
     * KitKat(API 19)은 설치 때 /data/data/&lt;pkg&gt;만 만들고 files/는 첫 getFilesDir()까지 없다. 패키지 확인 뒤에만
     * 부른다. 실제 디렉터리인 부모 아래에 files/ 한 단계만(mkdirs() 아님) 이 앱 UID의 0700으로 만든다.
     * 링크인 files/·부모, 일반 파일, 부모 부재는 만들지도 통과시키지도 않는다(fail-closed).
     */
    private static boolean ownFilesDir(File dir) {
        try {
            File parent = dir.getAbsoluteFile().getParentFile();
            if (parent == null || !parent.isDirectory() || !realEntry(parent)) return false;
            if (!dir.exists() && dir.mkdir()) {
                // 다른 프로세스가 먼저 만든 디렉터리는 건드리지 않는다. 권한 실패여도 아래 검증으로 판정한다.
                dir.setReadable(false, false);
                dir.setWritable(false, false);
                dir.setExecutable(false, false);
                dir.setReadable(true, true);
                dir.setWritable(true, true);
                dir.setExecutable(true, true);
            }
            return dir.isDirectory() && dir.canWrite() && realEntry(dir);
        } catch (Throwable refused) {
            return false;
        }
    }

    /** 마지막 경로 성분이 심볼릭 링크가 아니다. 상위 경로 정규화와 무관하며 java.nio.file 없이 동작한다. */
    private static boolean realEntry(File path) throws IOException {
        File absolute = path.getAbsoluteFile();
        File up = absolute.getParentFile();
        return up != null && absolute.getCanonicalFile().equals(new File(up.getCanonicalFile(), absolute.getName()));
    }

    private static boolean appDirectory() throws IOException {
        String pkg = readToken(new File(platform.proc, "self/cmdline"), 0);
        int colon = pkg.indexOf(':');
        if (colon >= 0) pkg = pkg.substring(0, colon);
        if (!"com.google.android.projection.sink".equals(pkg) && !"com.daudio.app.dipo".equals(pkg)
                && !"com.tcc.iap2server".equals(pkg) && !"com.mnsoft.navi".equals(pkg)) return false;
        File dir = new File(new File(platform.data, pkg), "files");
        if (!ownFilesDir(dir)) return false;
        String id = readToken(new File(platform.proc, "sys/kernel/random/boot_id"), '\n').trim();
        if (!id.matches("[A-Za-z0-9-]+")) return false;
        files = dir;
        boot = id;
        return true;
    }

    private static long[] record(String name) throws IOException {
        String[] fields = read(name).split(" ");
        if (!boot.equals(fields[0])) return new long[] {0, 0};
        if (fields.length != 3) throw new IOException("bad record " + name);
        long a = Long.parseLong(fields[1]);
        long b = Long.parseLong(fields[2]);
        if (a < 0 || b < 0) throw new IOException("negative record " + name);
        return new long[] {a, b};
    }

    private static boolean disabled() {
        return platform.isFile(new File(platform.control, "D.off"))
                || platform.isFile(new File(platform.control, "D.off.safemode"))
                || platform.isFile(new File(platform.control, "DLanes.off"));
    }

    private static boolean diskFused() throws IOException {
        String marker = "v=1 boot=" + boot;
        if (marker.equals(read("d_lanes.loading"))) return true;
        long[] guard = record("d_lanes.sess_guard");
        if (guard[0] >= 2 && guard[1] == 0) return true;
        return record("d_lanes.starts")[1] > 2;
    }

    // 패키지 락 안에서만 호출한다. 시각 0은 이번 부팅의 세션 퓨즈로 예약한다.
    private static boolean latchUnclean(long[] guard) throws IOException {
        if (guard[0] < 2) return false;
        if (guard[1] != 0) write("d_lanes.sess_guard", boot + " " + guard[0] + " 0");
        state = "fused";
        return true;
    }

    private static void initialize() throws IOException {
        if (!platform.libraryPresent() || !appDirectory()) {
            state = "absent";
            return;
        }
        synchronized (FILE_LOCK) {
            RandomAccessFile guard = lock(files);
            try {
                String marker = "v=1 boot=" + boot;
                long now = platform.now();
                long[] starts = record("d_lanes.starts");
                if (marker.equals(read("d_lanes.loading")) || latchUnclean(record("d_lanes.sess_guard"))
                        || starts[1] > 2) {
                    state = "fused";
                    return;
                }
                if (starts[1] == 0 || now < starts[0] || now - starts[0] >= WINDOW_MS) {
                    starts[0] = now;
                    starts[1] = 0;
                }
                long count = starts[1] + 1;
                write("d_lanes.starts", boot + " " + starts[0] + " " + count);
                if (count > 2) {
                    state = "fused";
                    return;
                }
                write("d_lanes.loading", marker);
                int abi;
                try {
                    abi = platform.loadAbi();
                } catch (Throwable failure) {
                    try { clear("d_lanes.loading"); } catch (IOException ignored) {}
                    broken = true;
                    state = "absent";
                    return;
                }
                if (abi != 2) {
                    try { clear("d_lanes.loading"); } catch (IOException ignored) {}
                    broken = true;
                    state = "absent";
                    return;
                }
                try { clear("d_lanes.loading"); } catch (IOException ignored) {}
                loaded = true;
                state = "on";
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
                state = "off";
                return false;
            }
            return true;
        }
        if (disabled()) {
            state = "off";
            return false;
        }
        if (loaded) {
            try {
                state = diskFused() ? "fused" : "on";
            } catch (Throwable ignored) {
                // 일시적 파일 경합/I/O 오류는 이미 적재된 브리지를 absent로 강등하지 않는다.
            }
            return "on".equals(state);
        }
        try {
            initialize();
        } catch (Throwable failure) {
            state = "absent";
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
        state = "absent";
    }

    public static boolean encodeLane(byte[] frame, int laneIndex, int laneCount,
                                     int packedArrowsColors, int maneuverHint) {
        if (enabled(true)) {
            try {
                return nativeEncodeLane(frame, laneIndex, laneCount, packedArrowsColors, maneuverHint);
            } catch (Throwable failure) { nativeFailed(); }
        }
        return DLanesCodec.encodeLane(frame, laneIndex, laneCount, packedArrowsColors, maneuverHint);
    }

    public static int recolourFrame(byte[] src, int family, int dim, boolean highlight, byte[] out) {
        if (enabled(true)) {
            try {
                return nativeRecolourFrame(src, family, dim, highlight, out);
            } catch (Throwable failure) { nativeFailed(); }
        }
        return DLanesCodec.recolourFrame(src, family, dim, highlight, out);
    }

    public static int aaStepHint(int type, int side, int angle) {
        if (enabled(true)) {
            try {
                return nativeAaStepHint(type, side, angle);
            } catch (Throwable failure) { nativeFailed(); }
        }
        return DLanesCodec.aaStepHint(type, side, angle);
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
        return DLanesCodec.encodeAaFrame(rows, type, dim, highlight, result) ? result : null;
    }

    public static byte[] cpFrame(byte[] source, long metadata, int hint) {
        byte[] result = source.clone();
        if (enabled(true)) {
            try {
                return nativeEncodeCpFrame(result, metadata, hint) ? result : null;
            } catch (Throwable failure) {
                nativeFailed();
                System.arraycopy(source, 0, result, 0, source.length);
            }
        }
        return DLanesCodec.encodeCpFrame(result, metadata, hint) ? result : null;
    }

    public static synchronized void sessionStart() {
        if (session || !enabled(false)) return;
        try {
            synchronized (FILE_LOCK) {
                RandomAccessFile guard = lock(files);
                try {
                    long[] receipt = record("d_lanes.sess_guard");
                    if (latchUnclean(receipt)) return;
                    long wall = Math.max(1L, platform.now());
                    String nextGuard = boot + " " + (receipt[0] + 1) + " " + wall;
                    write("d_lanes.sess_guard", nextGuard);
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
                            dir = files;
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
                    if (dir == files && target.equals(ownGuard)) ownGuard = null;
                }
            } catch (InterruptedException ignored) {
                // 다음 순회에서 현재 세션과 시각을 다시 읽는다.
            } catch (Throwable ignored) {
                // 가드 정리 I/O 실패는 loaded 상태를 강등하지 않으며 잠시 대기 후 재시도한다.
                try {
                    synchronized (DLanesBridge.class) {
                        if (session && dir == files && target != null && target.equals(ownGuard)) {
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
        if (dir == null || target == null) return;
        synchronized (FILE_LOCK) {
            RandomAccessFile guard = lock(dir);
            try {
                if (target.equals(read(p, dir, "d_lanes.sess_guard"))) clear(dir, "d_lanes.sess_guard");
            } finally {
                guard.close();
            }
        }
    }

    private static void clearOwnGuard() throws IOException {
        if (ownGuard == null || files == null) return;
        clearGuardFile(platform, files, ownGuard);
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
