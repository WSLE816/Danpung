// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.dnative;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;

/** GPM에서 순정 수신기의 적재가 끝난 뒤 호출하는 ABI v2 브리지. */
public final class DAaBridge {
    private DAaBridge() {}

    private static native int nativeAbiVersion();
    private static native int nativeBindAutoReceiver();
    private static native int nativeTurnCorrection(int icon, int direction, int circle);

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
    private static native int nativeControlFingerprint(int[] spec);
    private static native boolean nativeControlSet(byte[] packet, int[] spec, int vent, int steps, int[] out);

    public static int[] controlLayout(byte[] source, int sizeOrPreset) {
        try { return nativeControlLayout(source, sizeOrPreset); }
        catch (LinkageError missing) { return null; }
    }

    public static int controlFingerprint(int[] spec) {
        try { return nativeControlFingerprint(spec); }
        catch (LinkageError missing) { return 0; }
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

    static class Platform {
        File control = new File("/data/nemesis/danpung-control");
        File files = new File("/data/data/" + PKG + "/files");
        File proc = new File("/proc");

        boolean libraryPresent() { return new File("/system/lib/libDAA.so").isFile(); }
        boolean isFile(File path) { return path.isFile(); }
        boolean replace(File tmp, File dst) throws IOException { return tmp.renameTo(dst); }
        long monoMs() { return System.nanoTime() / 1000000L; }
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

    private static String token(File path, int delimiter) throws IOException {
        FileInputStream stream = new FileInputStream(path);
        try {
            byte[] buf = new byte[257];
            int used = 0;
            while (used < buf.length) {
                int n = stream.read(buf, used, buf.length - used);
                if (n == -1) return new String(buf, 0, used, "US-ASCII");
                for (int i = used; i < used + n; i++) {
                    if (buf[i] == delimiter) return new String(buf, 0, i, "US-ASCII");
                }
                used += n;
            }
            throw new IOException("long record");
        } finally {
            stream.close();
        }
    }

    private static File receipt(String name) { return new File(platform.files, "d_aa." + name); }
    private static String read(String name) throws IOException {
        File f = receipt(name);
        if (!platform.isFile(f)) return "";
        try {
            return token(f, '\n');
        } catch (FileNotFoundException gone) {
            if (!f.exists()) return "";
            throw gone;
        }
    }
    private static void write(String name, String value) throws IOException {
        File tmp = receipt(name + ".tmp");
        FileOutputStream out = new FileOutputStream(tmp);
        try {
            out.write((value + "\n").getBytes("US-ASCII"));
        } finally {
            out.close();
        }
        if (!platform.replace(tmp, receipt(name))) throw new IOException("rename " + name);
    }
    private static void clear(String name) throws IOException {
        File f = receipt(name);
        if (f.exists() && !f.delete() && f.exists()) throw new IOException("unlink " + name);
    }
    // 같은 패키지를 쓰는 Dalvik 프로세스 사이에서 표식·카운터를 한 트랜잭션으로 갱신한다.
    private static RandomAccessFile lock() throws IOException {
        RandomAccessFile f = new RandomAccessFile(receipt("lock"), "rw");
        try {
            f.getChannel().lock();
            return f;
        } catch (Throwable fail) {
            f.close();
            throw fail;
        }
    }
    private static long[] record(String name) throws IOException {
        String[] fields = read(name).split(" ");
        if (!boot.equals(fields[0])) return new long[] {0, 0};
        if (fields.length != 3) throw new IOException("invalid " + name);
        long a = Long.parseLong(fields[1]), b = Long.parseLong(fields[2]);
        if (a < 0 || b < 0) throw new IOException("negative " + name);
        return new long[] {a, b};
    }
    private static long uptime() {
        try {
            double s = Double.parseDouble(token(new File(platform.proc, "uptime"), ' '));
            if (s >= 0 && s < Long.MAX_VALUE / 1000L) return (long)(s * 1000);
        } catch (Exception ignored) {}
        return platform.monoMs();
    }
    private static boolean fusedSession(long[] guard, boolean entering) throws IOException {
        if (guard[0] < 2) return false;
        if (guard[1] == 0) return true;
        if (!entering) return false; // 두 번째 세션에 5초 생존을 확인할 기회를 준다.
        write("sess_guard", boot + " " + guard[0] + " 0");
        return true;
    }
    private static boolean off(String name) { return platform.isFile(new File(platform.control, name)); }

    private static String readCrashRecord(File fuse) throws IOException {
        byte[] bytes = new byte[128];
        FileInputStream in = new FileInputStream(fuse);
        try {
            int n = 0, count;
            while (n < bytes.length && (count = in.read(bytes, n, bytes.length - n)) > 0) n += count;
            if (n == bytes.length) throw new IOException("fuse record too long");
            return new String(bytes, 0, n, "US-ASCII").trim();
        } finally {
            in.close();
        }
    }

    private static boolean crashFused(String name) {
        File fuse = new File(platform.control, name);
        if (!fuse.exists()) return false;
        if (!platform.isFile(fuse)) return fuse.exists();
        String raw;
        try {
            raw = readCrashRecord(fuse);
        } catch (FileNotFoundException gone) {
            return fuse.exists();
        } catch (Throwable malformed) {
            return true;
        }
        if (raw.indexOf('\n') >= 0 || raw.indexOf('\r') >= 0) return true;
        String[] fields = raw.split("[ \\t]+");
        if (fields.length != 2) return true;
        if (boot == null || boot.length() == 0) return true;
        return boot.equals(fields[0]) && !"0".equals(fields[1]) && !"1".equals(fields[1]);
    }

    /** DCore와 AA의 공조 퓨즈만 따른다. 전역 공조 레일은 DCore가 게시한다. */
    private static boolean climateDisabled() {
        if ("off".equals(platform.climateRail())) return true;
        if (off("D.off") || off("D.off.safemode") || off("DCore.off")
                || off("DClimate.off")) return true;
        return crashFused("dcrash.climate") || crashFused("dcrash.aa");
    }

    // 반드시 프로세스 잠금 안에서 수행한다. DEFERRED면 같은 적재 카운트로 다음 바인딩을 기다린다.
    private static boolean bind() throws IOException {
        String marker = "v=1 boot=" + boot;
        if (marker.equals(read("loading")) || fusedSession(record("sess_guard"), !loaded)) return false;
        long[] starts = record("starts");
        if (starts[1] > 2) return false;
        if (bound) return true;
        if (!loaded) {
            long now = uptime();
            if (starts[1] == 0 || now < starts[0] || now - starts[0] >= WINDOW_MS) {
                starts[0] = now;
                starts[1] = 0;
            }
            write("starts", boot + " " + starts[0] + " " + (++starts[1]));
            if (starts[1] > 2) return false;
        }
        write("loading", marker);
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
            try { clear("loading"); } catch (IOException ignored) {}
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

    private static synchronized boolean enabled(boolean hotPath) {
        if (broken || !receiverLoaded) return false;
        long now = platform.monoMs();
        if (hotPath && checked && now >= lastCheck && now - lastCheck < RECHECK_MS) return active;
        checked = true;
        lastCheck = now;
        try {
            if (off("D.off") || off("D.off.safemode") || off("DAA.off")) return active = false;
            if (boot == null) {
                if (!platform.libraryPresent() || !PKG.equals(token(new File(platform.proc, "self/cmdline"), 0))
                        || !ownFilesDir(platform.files)) return active = false;
                String id = token(new File(platform.proc, "sys/kernel/random/boot_id"), '\n').trim();
                if (!id.matches("[A-Za-z0-9-]+")) return active = false;
                boot = id;
            }
            climateOff = climateDisabled();
            if (hotPath && bound && active) return true;
            RandomAccessFile guard = lock();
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
            RandomAccessFile guard = lock();
            try {
                long[] previous = record("sess_guard");
                if (fusedSession(previous, true)) { active = false; return; }
                String marker = boot + " " + (previous[0] + 1) + " " + Math.max(1L, uptime());
                write("sess_guard", marker);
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
        RandomAccessFile guard = lock();
        try {
            if (ownGuard.equals(read("sess_guard"))) clear("sess_guard");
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
