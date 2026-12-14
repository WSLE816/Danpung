// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.dnative;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;

/**
 * HKMC_DiPO 전용 libDCarPlay.so 브리지. 두 레일을 독립 스위치로 나눈다.
 * <ul>
 * <li>CarPlay 레일: CarPlayService.&lt;clinit&gt;의 loadLibrary("CarPlayAndroid") 직후 libCarPlayCore.so만 바인딩하고
 *     S0/S1/S2 정책(DCP2)과 인메모리 스트림 키를 다룬다. D.off·D.off.safemode·DCarPlay.off·dcrash.carplay와
 *     d_carplay.* 퓨즈만 따른다(DCore.off·DClimate.off·dcrash.climate와 무관).</li>
 * <li>공조 레일: DCL1/DCB1 Stage-1 소켓(open/send/recv/close). CarPlay 레일 조건에 DCore.off·DClimate.off·
 *     dcrash.climate를 더한다.</li>
 * </ul>
 * sys.danpung.d.carplay는 바인딩이 살아 있을 때만 1이며, 꺼짐·퓨즈·미적재·해제 전이에서 즉시 0이 된다.
 */
public final class DCarPlayBridge {
    private DCarPlayBridge() {}

    private static native int nativeAbiVersion();
    private static native int nativeOpen(int channel);
    private static native int nativeSend(int channel, int fd, byte[] frame, int timeoutMs);
    private static native int nativeRecv(int channel, int fd, byte[] destination, int timeoutMs);
    private static native void nativeClose(int fd);
    private static native int nativeBindCarPlayCore();
    private static native void nativeUnbindCarPlayCore();
    private static native int nativeSyncCarPlayPolicy(byte[] dcp2Frame);
    private static native int nativeTakeStreamKey(int lane, byte[] out64);
    private static native int nativeStreamCipherInit(int slot, byte[] keys64);
    private static native int nativeStreamSeal(int slot, byte[] plain, int plainOff, int plainLen, byte[] out, int outOff);
    private static native int nativeStreamOpen(int slot, byte[] sealed, int sealedOff, int sealedLen, byte[] out, int outOff);
    private static native int nativeUiSyncStep(int op, byte[] in, int inOff, int inLen, byte[] out);
    private static native int nativePrimaryTbt(int type, int side, int directionBits, int distanceBits,
                                               int a5, int a6, int unit, int bar, int error);

    // Called from JNI after DTR1, before the first request byte. Never bind, wait
    // for a session monitor or change a climate switch on the projection owner path.
    private static boolean canSubmitPrimaryTbt() {
        return loaded && bound && !broken && "on".equals(state) && !Thread.currentThread().isInterrupted();
    }

    /** Positive selects the existing local sender, zero confirms delivery, negative forbids replay. */
    public static int submitTbt(Object cluster, int type, int side, float direction, float distance,
                                int a5, int a6, int unit, int bar, int error) {
        if (cluster == null || !(loaded && bound && !broken && "on".equals(state)) || Thread.currentThread().isInterrupted()) return 1;
        try {
            return nativePrimaryTbt(type, side, Float.floatToRawIntBits(direction),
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

    public interface StreamEngine {
        int cipherInit(int slot, byte[] keys64);
        int cipherSeal(int slot, byte[] plain, int plainOff, int plainLen, byte[] out, int outOff);
        int cipherOpen(int slot, byte[] sealed, int sealedOff, int sealedLen, byte[] out, int outOff);
        int uiSyncStep(int op, byte[] in, int inOff, int inLen, byte[] out);
    }

    private static volatile StreamEngine hostStreamEngine;

    public static void setHostStreamEngine(StreamEngine engine) {
        hostStreamEngine = engine;
    }

    public static void tryInstallHostStreamEngine() {
        if (hostStreamEngine != null) return;
        try {
            Class.forName("kr.danpung.cpc.CpStreamBridgeFixture").getMethod("install").invoke(null);
        } catch (Throwable ignored) {
            // 호스트 스트림 시험 대역이 없는 환경
        }
    }

    /** 21자: 시스템 속성 이름 한도(31자) 안. */
    static final String PROP_CARPLAY = "sys.danpung.d.carplay";
    static final int BIND_OK = 0, BIND_DEFERRED = 1;
    public static final int KEY_BYTES = 64;
    static final int MAX_POLICY_FRAME = 512;
    private static final long WINDOW_MS = 600000L;
    private static final long HEALTHY_MS = 5000L;
    private static final long RECHECK_MS = 1000L;
    // 같은 프로세스 내 스레드 간 FileChannel.lock() 중첩(OverlappingFileLockException)을 직렬화한다.
    private static final Object FILE_LOCK = new Object();
    private static Platform platform = new Platform();
    private static File files;
    private static String boot;
    private static volatile String state = "new";
    private static volatile boolean loaded;
    private static volatile boolean broken;
    private static boolean checked;
    private static boolean climateOn;
    private static long lastCheckMs;
    private static boolean session;
    private static String ownGuard;
    private static long sessionSinceMono;
    private static Thread healthWorker;
    // CarPlay 레일
    private static boolean coreLoaded;
    private static volatile boolean bound;
    private static boolean deferred;
    private static boolean bindFailed;
    private static boolean carplayChecked;
    private static long lastCarplayCheckMs;
    private static int published = -1;

    // Android Context 없이 사용하는 경로와 호스트 시험의 주입 지점.
    static class Platform {
        File control = new File("/data/nemesis/danpung-control");
        File data = new File("/data/data");
        File proc = new File("/proc");

        boolean libraryPresent() {
            return new File("/system/lib/libDCarPlay.so").isFile();
        }

        boolean isFile(File path) {
            return path.isFile();
        }

        int loadAbi() {
            System.load("/system/lib/libDCarPlay.so");
            return nativeAbiVersion();
        }

        int bind() {
            return nativeBindCarPlayCore();
        }

        void unbind() {
            nativeUnbindCarPlayCore();
        }

        int sync(byte[] frame) {
            return nativeSyncCarPlayPolicy(frame);
        }

        int take(int lane, byte[] out64) {
            return nativeTakeStreamKey(lane, out64);
        }

        int cipherInit(int slot, byte[] keys64) {
            return nativeStreamCipherInit(slot, keys64);
        }

        int cipherSeal(int slot, byte[] plain, int plainOff, int plainLen, byte[] out, int outOff) {
            return nativeStreamSeal(slot, plain, plainOff, plainLen, out, outOff);
        }

        int cipherOpen(int slot, byte[] sealed, int sealedOff, int sealedLen, byte[] out, int outOff) {
            return nativeStreamOpen(slot, sealed, sealedOff, sealedLen, out, outOff);
        }

        int uiSync(int op, byte[] in, int inOff, int inLen, byte[] out) {
            return nativeUiSyncStep(op, in, inOff, inLen, out);
        }

        void publishCarPlay(String value) {
            try {
                Class.forName("android.os.SystemProperties").getMethod("set", String.class, String.class)
                        .invoke(null, PROP_CARPLAY, value);
            } catch (Throwable unavailable) {
                // 속성 서비스가 없는 호스트
            }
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
        climateOn = false;
        lastCheckMs = 0L;
        session = false;
        ownGuard = null;
        sessionSinceMono = 0L;
        coreLoaded = false;
        bound = false;
        deferred = false;
        bindFailed = false;
        carplayChecked = false;
        lastCarplayCheckMs = 0L;
        published = -1;
        DCarPlayBridge.class.notifyAll();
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
                int end = used + n;
                for (int i = used; i < end; i++)
                    if (bytes[i] == delimiter) return new String(bytes, 0, i, "US-ASCII");
                used = end;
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
        RandomAccessFile f = new RandomAccessFile(new File(dir, "d_carplay.lock"), "rw");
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
        if (files != null && boot != null) return true;
        String pkg = readToken(new File(platform.proc, "self/cmdline"), 0);
        if (!"com.daudio.app.dipo".equals(pkg)) return false;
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

    private static String readCrashRecord(File fuse) throws IOException {
        byte[] bytes = new byte[128];
        FileInputStream in = new FileInputStream(fuse);
        try {
            int n = 0, count;
            while (n < bytes.length && (count = in.read(bytes, n, bytes.length - n)) > 0) n = n + count;
            if (n == bytes.length) throw new IOException("fuse record too long");
            return new String(bytes, 0, n, "US-ASCII").trim();
        } finally {
            in.close();
        }
    }

    private static String currentBootId() {
        if (boot != null) return boot;
        try {
            String id = readToken(new File(platform.proc, "sys/kernel/random/boot_id"), '\n').trim();
            return id.matches("[A-Za-z0-9-]+") ? id : null;
        } catch (Throwable unavailable) {
            return null;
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
        String id = currentBootId();
        if (id == null || id.length() == 0) return true;
        if (!id.equals(fields[0])) return false;
        return !("0".equals(fields[1]) || "1".equals(fields[1]));
    }

    private static boolean off(String name) {
        return platform.isFile(new File(platform.control, name));
    }

    /** CarPlay 레일 킬스위치: libCarPlayCore 바인딩·S0/S1/S2·키·화면·오디오. 공조 스위치와 무관하다. */
    static boolean carplayDisabled() {
        return off("D.off") || off("D.off.safemode") || off("DCarPlay.off") || crashFused("dcrash.carplay");
    }

    /** 공조 레일 킬스위치(DCL1/DCB1 소켓): CarPlay 레일 조건에 DCore·DClimate 스위치를 더한다. */
    static boolean disabled() {
        return carplayDisabled() || off("DCore.off") || off("DClimate.off") || crashFused("dcrash.climate");
    }

    private static boolean diskFused() throws IOException {
        String marker = "v=1 boot=" + boot;
        if (marker.equals(read("d_carplay.loading"))) return true;
        long[] guard = record("d_carplay.sess_guard");
        if (guard[0] >= 2 && guard[1] == 0) return true;
        return record("d_carplay.starts")[1] > 2;
    }

    // 패키지 락 안에서만 호출한다. 시각 0은 이번 부팅의 세션 퓨즈로 예약한다.
    private static boolean latchUnclean(long[] guard) throws IOException {
        if (guard[0] < 2) return false;
        if (guard[1] != 0) write("d_carplay.sess_guard", boot + " " + guard[0] + " 0");
        state = "fused";
        return true;
    }

    /**
     * DSO 적재(프로세스당 1회)와 선택적 libCarPlayCore.so 바인딩. d_carplay.loading 표식은 System.load부터
     * nativeBindCarPlayCore() 반환까지 유지되고 finally에서 지워진다. 적재 크래시는 다음 프로세스를 퓨즈한다.
     */
    private static void loadLocked(boolean bindCore) throws IOException {
        if (!platform.libraryPresent() || !appDirectory()) {
            if (!loaded) state = "absent";
            return;
        }
        synchronized (FILE_LOCK) {
            RandomAccessFile guard = lock(files);
            try {
                String marker = "v=1 boot=" + boot;
                long[] starts = record("d_carplay.starts");
                if (marker.equals(read("d_carplay.loading")) || latchUnclean(record("d_carplay.sess_guard"))
                        || starts[1] > 2) {
                    state = "fused";
                    return;
                }
                if (!loaded) {
                    long now = platform.now();
                    if (starts[1] == 0 || now < starts[0] || now - starts[0] >= WINDOW_MS) {
                        starts[0] = now;
                        starts[1] = 0;
                    }
                    long count = starts[1] + 1;
                    write("d_carplay.starts", boot + " " + starts[0] + " " + count);
                    if (count > 2) {
                        state = "fused";
                        return;
                    }
                } else if (!bindCore) {
                    state = "on";
                    return;
                }
                write("d_carplay.loading", marker);
                try {
                    if (!loaded) {
                        int abi;
                        try {
                            abi = platform.loadAbi();
                        } catch (Throwable failure) {
                            broken = true;
                            state = "absent";
                            return;
                        }
                        if (abi != 2) {
                            broken = true;
                            state = "absent";
                            return;
                        }
                        loaded = true;
                    }
                    state = "on";
                    if (bindCore) {
                        int result;
                        try {
                            result = platform.bind();
                        } catch (Throwable failure) {
                            result = -1;
                        }
                        bound = result == BIND_OK;
                        deferred = result == BIND_DEFERRED;
                        if (!bound && !deferred) bindFailed = true;
                    }
                } finally {
                    try { clear("d_carplay.loading"); } catch (IOException ignored) {}
                }
            } finally {
                guard.close();
            }
        }
    }

    private static synchronized boolean enabled(boolean hotPath) {
        if (broken) return climateOn = false;
        long nowMono = platform.monoMs();
        if (hotPath && checked && nowMono >= lastCheckMs && nowMono - lastCheckMs < RECHECK_MS) {
            return climateOn && loaded && "on".equals(state);
        }
        lastCheckMs = nowMono;
        checked = true;
        // 공조 스위치는 공조 레일만 끈다. CarPlay 레일의 state와 바인딩은 carplayEnabled()가 따로 판단한다.
        if (disabled()) return climateOn = false;
        if (loaded) {
            try {
                if (diskFused()) state = "fused";
            } catch (Throwable ignored) {
                // 일시적 파일 경합/I/O 오류는 이미 적재된 브리지를 absent로 강등하지 않는다.
            }
            return climateOn = "on".equals(state);
        }
        try {
            loadLocked(false);
        } catch (Throwable failure) {
            if (!loaded) state = "absent";
        }
        return climateOn = loaded && "on".equals(state);
    }

    /** 공조 레일(DCL1/DCB1 소켓) 사용 가능 여부. ClimateAuthority·DipoBinderPort·DCoreClimateClient가 사용한다. */
    public static boolean climateAvailable() {
        return enabled(true);
    }

    /**
     * CarPlayService.&lt;clinit&gt;의 loadLibrary("CarPlayAndroid") 바로 다음 명령어. libCarPlayCore.so는 그 DT_NEEDED로
     * 이미 매핑되어 있으므로 첫 세션 전에 바인딩된다. 어떤 실패도 &lt;clinit&gt; 밖으로 던지지 않는다.
     */
    public static void onCarPlayAndroidLoaded() {
        try {
            synchronized (DCarPlayBridge.class) {
                coreLoaded = true;
                tryBindLocked();
                carplayChecked = true;
                lastCarplayCheckMs = platform.monoMs();
                publishLocked();
            }
        } catch (Throwable ignored) {
            try {
                synchronized (DCarPlayBridge.class) {
                    bound = false;
                    publishLocked();
                }
            } catch (Throwable alsoIgnored) {
                // 순정 CarPlayService 초기화는 계속된다.
            }
        }
    }

    // 세션 진행 중에는 새로 바인딩하지 않는다(DEFERRED 재시도·킬스위치 해제 후 재바인딩 모두).
    private static void tryBindLocked() {
        if (bound || broken || bindFailed || !coreLoaded || session) return;
        if (carplayDisabled()) {
            if (!loaded) state = "off";
            return;
        }
        try {
            loadLocked(true);
        } catch (Throwable failure) {
            if (!loaded) state = "absent";
        }
    }

    private static void unbindLocked() {
        if (!bound) return;
        bound = false;
        try {
            platform.unbind();
        } catch (Throwable unavailable) {
            broken = true;
        }
    }

    private static void publishLocked() {
        int value = bound && loaded && !broken && "on".equals(state) ? 1 : 0;
        if (value == published) return;
        published = value;
        platform.publishCarPlay(value == 1 ? "1" : "0");
    }

    private static synchronized boolean carplayEnabled(boolean hotPath) {
        long nowMono = platform.monoMs();
        if (hotPath && carplayChecked && nowMono >= lastCarplayCheckMs && nowMono - lastCarplayCheckMs < RECHECK_MS) {
            return bound && published == 1;
        }
        carplayChecked = true;
        lastCarplayCheckMs = nowMono;
        try {
            if (broken || carplayDisabled()) {
                unbindLocked();
            } else if (loaded) {
                try {
                    if (diskFused()) state = "fused";
                } catch (Throwable ignored) {
                    // 일시적 파일 경합은 바인딩을 강등하지 않는다.
                }
                if ("fused".equals(state)) unbindLocked();
                else tryBindLocked();
            } else {
                tryBindLocked();
            }
        } catch (Throwable failure) {
            unbindLocked();
        }
        publishLocked();
        return bound && published == 1;
    }

    /** CarPlay 레일 사용 가능 여부: libCarPlayCore 바인딩이 살아 있고 CarPlay 킬스위치·퓨즈가 없다. */
    public static boolean carplayAvailable() {
        return carplayEnabled(true);
    }

    /** DCP2 정책 프레임(24 B 헤더 + filesDir, 512 B 이하)을 네이티브 SeqLock에 게시한다. 미바인딩이면 -1. */
    public static int syncCarPlayPolicy(byte[] dcp2Frame) {
        if (dcp2Frame == null || dcp2Frame.length < 24 || dcp2Frame.length > MAX_POLICY_FRAME) return -1;
        Platform p;
        synchronized (DCarPlayBridge.class) {
            if (!carplayEnabled(true)) return -1;
            p = platform;
        }
        try { return p.sync(dcp2Frame); }
        catch (LinkageError unavailable) { markBroken(); return -1; }
    }

    /**
     * lane 0(7130)·1(7131)·3(7135)의 인메모리 스트림 키 64 B를 가져간다. 성공 시 64를 반환하며 네이티브 슬롯은
     * 즉시 소거된다. 호출자는 사용 직후 out64를 0으로 지워야 한다.
     */
    public static int takeStreamKey(int lane, byte[] out64) {
        if (lane != 0 && lane != 1 && lane != 3) return -1;
        return takeKey(lane, out64) == KEY_BYTES ? KEY_BYTES : -1;
    }

    /** VS 전용. 같은 슬롯에서 키를 복사하고 세션의 레이아웃+1을 반환한다. 빈 슬롯은 0이다. */
    public static int takeVsKey(int lane, byte[] out64) {
        if (lane != 0 && lane != 1) return -1;
        return takeKey(4 + lane, out64);
    }

    private static int takeKey(int selector, byte[] out64) {
        if (out64 == null || out64.length != KEY_BYTES) return -1;
        Platform p;
        synchronized (DCarPlayBridge.class) {
            if (!carplayEnabled(true)) return -1;
            p = platform;
        }
        try {
            return p.take(selector, out64);
        } catch (LinkageError unavailable) {
            markBroken();
            return -1;
        }
    }

    private static boolean validSlot(int slot) {
        return slot == 0 || slot == 1 || slot == 3;
    }

    public static int streamCipherInit(int slot, byte[] keys64) {
        if (!validSlot(slot) || (keys64 != null && keys64.length != KEY_BYTES)) return -1;
        StreamEngine engine = hostStreamEngine;
        if (engine != null) return engine.cipherInit(slot, keys64);
        Platform p;
        synchronized (DCarPlayBridge.class) {
            if (!carplayEnabled(true)) return -1;
            p = platform;
        }
        try {
            return p.cipherInit(slot, keys64);
        } catch (LinkageError unavailable) {
            markBroken();
            return -1;
        }
    }

    public static int streamSeal(int slot, byte[] plain, int plainOff, int plainLen, byte[] out, int outOff) {
        if (!validSlot(slot) || plain == null || out == null
                || plainOff < 0 || plainLen < 0 || plainOff > plain.length - plainLen
                || outOff < 0 || outOff > out.length) {
            return -1;
        }
        StreamEngine engine = hostStreamEngine;
        if (engine != null) return engine.cipherSeal(slot, plain, plainOff, plainLen, out, outOff);
        Platform p;
        synchronized (DCarPlayBridge.class) {
            if (!carplayEnabled(true)) return -1;
            p = platform;
        }
        try {
            return p.cipherSeal(slot, plain, plainOff, plainLen, out, outOff);
        } catch (LinkageError unavailable) {
            markBroken();
            return -1;
        }
    }

    public static int streamOpen(int slot, byte[] sealed, int sealedOff, int sealedLen, byte[] out, int outOff) {
        if (!validSlot(slot) || sealed == null || out == null
                || sealedOff < 0 || sealedLen < 18 || sealedOff > sealed.length - sealedLen
                || outOff < 0 || outOff > out.length) {
            return -1;
        }
        StreamEngine engine = hostStreamEngine;
        if (engine != null) return engine.cipherOpen(slot, sealed, sealedOff, sealedLen, out, outOff);
        Platform p;
        synchronized (DCarPlayBridge.class) {
            if (!carplayEnabled(true)) return -1;
            p = platform;
        }
        try {
            return p.cipherOpen(slot, sealed, sealedOff, sealedLen, out, outOff);
        } catch (LinkageError unavailable) {
            markBroken();
            return -1;
        }
    }

    public static int uiSyncStep(int op, byte[] in, int inOff, int inLen, byte[] out) {
        if (op != 0) {
            if (op != 1 || in == null || out == null
                    || inOff < 0 || inLen < 0 || inOff > in.length - inLen
                    || out.length < 8) {
                return -1;
            }
        }
        StreamEngine engine = hostStreamEngine;
        if (engine != null) return engine.uiSyncStep(op, in, inOff, inLen, out);
        Platform p;
        synchronized (DCarPlayBridge.class) {
            if (!carplayEnabled(true)) return -1;
            p = platform;
        }
        try {
            return p.uiSync(op, in, inOff, inLen, out);
        } catch (LinkageError unavailable) {
            markBroken();
            return -1;
        }
    }

    /** nativeUiSyncStep op 3: the 7135 active-send poll (no input). uiSyncStep keeps rejecting every op but 0 and 1. */
    static final int UI_SYNC_POLL = 3;
    private static final Object UI_SYNC_KICK = new Object();
    private static long uiSyncKicks;

    /**
     * 7135 active-send queue: libDCarPlay.so turns the center DDP target that the session appearance resolver
     * published (the same effective light/dark as /info and the center map ticket) into a center RequestLayout,
     * without waiting for the phone's next packet. Output matches uiSyncStep: an 8-byte header and
     * {@code [u32 LE len][frame]} replies; 8 means nothing to send. -1 means unsupported here (host engines, unbound
     * rail or a bad buffer); the caller then stops polling for that connection.
     */
    public static int uiSyncPoll(byte[] out) {
        return uiSyncPoll(out, false);
    }

    /**
     * {@code kicked}: this poll was woken by a policy/day-night kick, not by the retry clock. It may send a new value
     * at once but does not advance the native RequestLayout retry wait.
     */
    public static int uiSyncPoll(byte[] out, boolean kicked) {
        if (out == null || out.length < 8) return -1;
        int flag = kicked ? 1 : 0;
        StreamEngine engine = hostStreamEngine;
        if (engine != null) return engine.uiSyncStep(UI_SYNC_POLL, null, flag, 0, out);
        Platform p;
        synchronized (DCarPlayBridge.class) {
            if (!carplayEnabled(true)) return -1;
            p = platform;
        }
        try {
            return p.uiSync(UI_SYNC_POLL, null, flag, 0, out);
        } catch (LinkageError unavailable) {
            markBroken();
            return -1;
        }
    }

    /** Wakes the 7135 sender after a policy or day/night change. Never blocks on the sender. */
    public static void uiSyncKick() {
        synchronized (UI_SYNC_KICK) {
            uiSyncKicks++;
            UI_SYNC_KICK.notifyAll();
        }
    }

    /** Current kick counter (to pass to awaitUiSyncKick). */
    public static long uiSyncKickCount() {
        synchronized (UI_SYNC_KICK) {
            return uiSyncKicks;
        }
    }

    /** Waits at most timeoutMs for a kick newer than {@code seen}; returns the counter it observed. */
    public static long awaitUiSyncKick(long seen, long timeoutMs) throws InterruptedException {
        synchronized (UI_SYNC_KICK) {
            if (uiSyncKicks == seen && timeoutMs > 0L) UI_SYNC_KICK.wait(timeoutMs);
            return uiSyncKicks;
        }
    }

    public static int open(int channel) {
        if (!climateAvailable()) return -1;
        try { return nativeOpen(channel); }
        catch (LinkageError unavailable) { markBroken(); return -1; }
    }

    public static int send(int channel, int fd, byte[] frame, int timeoutMs) {
        try { return nativeSend(channel, fd, frame, timeoutMs); }
        catch (LinkageError unavailable) { markBroken(); return -1; }
    }

    public static int recv(int channel, int fd, byte[] dest, int timeoutMs) {
        try { return nativeRecv(channel, fd, dest, timeoutMs); }
        catch (LinkageError unavailable) { markBroken(); return -1; }
    }

    public static void close(int fd) {
        if (fd >= 0) {
            try { nativeClose(fd); }
            catch (LinkageError unavailable) { markBroken(); }
        }
    }

    private static synchronized void markBroken() {
        broken = true;
        state = "absent";
        bound = false;
        publishLocked();
    }

    /** 무선·유선 CarPlay 세션 시작. DSO가 이미 적재된 경우에만 2단 세션 퓨즈를 올린다(새로 적재하지 않는다). */
    public static synchronized void sessionStart() {
        if (session || !loaded || broken || files == null) return;
        try {
            boolean latched = false;
            synchronized (FILE_LOCK) {
                RandomAccessFile guard = lock(files);
                try {
                    long[] receipt = record("d_carplay.sess_guard");
                    if (latchUnclean(receipt)) {
                        latched = true;
                    } else {
                        long wall = Math.max(1L, platform.now());
                        String nextGuard = boot + " " + (receipt[0] + 1) + " " + wall;
                        write("d_carplay.sess_guard", nextGuard);
                        sessionSinceMono = platform.monoMs();
                        ownGuard = nextGuard;
                        session = true;
                    }
                } finally {
                    guard.close();
                }
            }
            if (latched) {
                unbindLocked();
                publishLocked();
                return;
            }
            if (healthWorker == null) {
                Thread worker = new Thread(new Runnable() {
                    public void run() { watchSessions(); }
                }, "DCarPlay-health");
                worker.setDaemon(true);
                worker.start();
                healthWorker = worker;
            }
            DCarPlayBridge.class.notifyAll();
        } catch (Throwable ignored) {
            // 적재된 상태에서 가드 파일 I/O 실패로 markBroken()를 호출하지 않는다.
        }
    }

    // 세션이 바뀌면 같은 작업자를 깨운다. 단조 시계가 5초에 미달하면 남은 시간만 다시 기다린다.
    private static void watchSessions() {
        for (;;) {
            Platform p = null;
            File dir = null;
            String target = null;
            try {
                synchronized (DCarPlayBridge.class) {
                    if (session && ownGuard != null) {
                        long elapsed = platform.monoMs() - sessionSinceMono;
                        long left = HEALTHY_MS - (elapsed < 0L ? 0L : elapsed);
                        if (left <= 0L) {
                            p = platform;
                            dir = files;
                            target = ownGuard;
                        } else {
                            DCarPlayBridge.class.wait(Math.min(left, HEALTHY_MS));
                            continue;
                        }
                    } else {
                        DCarPlayBridge.class.wait();
                        continue;
                    }
                }
                clearGuardFile(p, dir, target);
                synchronized (DCarPlayBridge.class) {
                    if (dir == files && target.equals(ownGuard)) ownGuard = null;
                }
            } catch (InterruptedException ignored) {
                // 다음 순회에서 현재 세션과 시각을 다시 읽는다.
            } catch (Throwable ignored) {
                // 가드 정리 I/O 실패는 loaded 상태를 강등하지 않으며 잠시 대기 후 재시도한다.
                try {
                    synchronized (DCarPlayBridge.class) {
                        if (session && dir == files && target != null && target.equals(ownGuard)) {
                            DCarPlayBridge.class.wait(RECHECK_MS);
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
                if (target.equals(read(p, dir, "d_carplay.sess_guard"))) clear(dir, "d_carplay.sess_guard");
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
            // 적재된 상태에서 가드 정리 I/O 실패로 markBroken()를 호출하지 않는다.
        }
    }

    public static synchronized void sessionEnd() {
        try {
            if (session) clearOwnGuard();
        } catch (Throwable ignored) {
            // 적재된 상태에서 가드 정리 I/O 실패로 markBroken()를 호출하지 않는다.
        }
        ownGuard = null;
        session = false;
        DCarPlayBridge.class.notifyAll();
    }
}
