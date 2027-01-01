// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.dnative;

import java.io.File;
import java.io.IOException;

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
    private static native int nativeProjectionWidth(int pixels, int activeMm, int fullMm, int splitMm);
    private static native int nativeDisplayFlags();
    private static native int nativePanelEvent(int op, int generation);
    private static native int nativeDemoArchive(int generation, byte[] bytes);
    private static native int nativeClimateLayout(byte[] row, int packed, int hints);
    private static native int[] nativeOpackDecode(byte[] packet, int[] metadata);
    private static native byte[] nativeOpackEncode(int[] nodes, byte[] pool);
    private static native byte[] nativeOpackView(int mode, int[] nodes, byte[] pool);
    public static int mapZoom(int direction) {
        return vehicle(139, direction, 0, 0, null, 0L, 0L);
    }

    private static native int nativeVehicle(int op, int a, int b, int c, int[] words, long x, long y);

    /** Only primitive climate readings and typed values, no Binder references. */
    public static int vehicle(int op, int a, int b, int c, int[] words, long x, long y) {
        try { return nativeVehicle(op, a, b, c, words, x, y); }
        catch (LinkageError unavailable) { return -1; }
    }
    private static native int nativeVehicleFrame(int op, byte[] packet, int at, int length, int[] fields, long token);
    public static int vehicleFrame(int op, byte[] packet, int at, int length, int[] fields, long token) {
        try { return nativeVehicleFrame(op,packet,at,length,fields,token); }
        catch (LinkageError unavailable) { return -1; }
    }

    public static String vehicleReport(int op, int[] fields) {
        byte[] buf = new byte[384];
        int n = vehicleFrame(op, buf, 0, buf.length, fields, 0);
        return n > 0 ? new String(buf, 0, n, java.nio.charset.Charset.forName("US-ASCII")) : null;
    }

    private static native int nativeClimateFrame(int op, int[] fields, byte[] packet, long arg);

    /** Decode a received DCL1 record (op=0) or serialize the given request. */
    public static int climateFrame(int op, int[] fields, byte[] packet, long arg) {
        try { return nativeClimateFrame(op, fields, packet, arg); }
        catch (LinkageError unavailable) { return -1; }
    }

    private static native int nativeSyncCarPlayPolicy(byte[] dcp2Frame);
    private static native int nativeTakeStreamKey(int lane, byte[] out64);
    private static native int nativeStreamCipherInit(int slot, byte[] keys64);
    private static native int nativeStreamSeal(int slot, byte[] plain, int plainOff, int plainLen, byte[] out, int outOff);
    private static native int nativeStreamOpen(int slot, byte[] sealed, int sealedOff, int sealedLen, byte[] out, int outOff);
    private static native int nativeUiSyncStep(int op, byte[] in, int inOff, int inLen, byte[] out);
    private static native int nativePrimaryTbt(int type, int side, int directionBits, int distanceBits,
                                               int a5, int a6, int unit, int bar, int error);

    /** Pure wire conversion. Never start a CarPlay session or call OEM services here. */
    public static int[] opackDecode(byte[] packet, int[] metadata) {
        try { return nativeOpackDecode(packet, metadata); }
        catch (LinkageError inactive) { throw new IllegalStateException("CarPlay codec unavailable", inactive); }
    }

    public static byte[] opackEncode(int[] nodes, byte[] pool) {
        try { return nativeOpackEncode(nodes, pool); }
        catch (LinkageError inactive) { throw new IllegalStateException("CarPlay codec unavailable", inactive); }
    }

    public static byte[] opackView(int mode, int[] nodes, byte[] pool) {
        try { return nativeOpackView(mode, nodes, pool); }
        catch (LinkageError inactive) { throw new IllegalStateException("CarPlay codec unavailable", inactive); }
    }

    // Called from JNI after DTR1, before the first request byte. Never bind, wait
    // for a session monitor or change a climate switch on the projection owner path.
    private static boolean canSubmitPrimaryTbt() {
        return loaded && bound && !broken && "on".equals(state) && !Thread.currentThread().isInterrupted();
    }

    /** Positive selects the existing local sender, zero confirms delivery, negative forbids replay. */
    public static int submitTbt(Object cluster, int type, int side, float direction, float distance,
                                int a5, int a6, int unit, int bar, int error) {
        if (cluster == null || !canSubmitPrimaryTbt()) return 1;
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

    /** 21자: 시스템 속성 이름 한도(31자) 안. */
    static final String PROP_CARPLAY = "sys.danpung.d.carplay";
    static final int BIND_OK = 0, BIND_DEFERRED = 1;
    public static final int KEY_BYTES = 64;
    static final int MAX_POLICY_FRAME = 512;
    // 같은 프로세스 내 스레드 간 FileChannel.lock() 중첩(OverlappingFileLockException)을 직렬화한다.
    private static final Object FILE_LOCK = new Object();
    private static Platform platform = new Platform();
    private static String boot;
    private static volatile String state = "new";
    private static volatile boolean loaded;
    private static volatile boolean broken;
    private static boolean checked;
    private static boolean climateOn;
    private static long lastCheckMs;
    private static boolean session;
    private static final NativeFiles.Health HEALTH = new NativeFiles.Health(DCarPlayBridge.class, FILE_LOCK);
    // CarPlay 레일
    private static boolean coreLoaded;
    private static volatile boolean bound;
    private static boolean deferred;
    private static boolean bindFailed;
    private static boolean carplayChecked;
    private static long lastCarplayCheckMs;

    // Android Context 없이 사용하는 경로와 호스트 시험의 주입 지점.
    static class Platform extends NativeFiles {
        File data = new File("/data/data");

        Platform() { super("d_carplay."); }

        boolean libraryPresent() {
            return new File("/system/lib/libDCarPlay.so").isFile();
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

        String publishedCarPlay() {
            try {
                return (String)Class.forName("android.os.SystemProperties")
                        .getMethod("get",String.class,String.class).invoke(null,PROP_CARPLAY,"");
            } catch(Throwable unreadable) {return "";}
        }

        void publishCarPlay(String value) {
            try {
                Class.forName("android.os.SystemProperties").getMethod("set", String.class, String.class)
                        .invoke(null, PROP_CARPLAY, value);
            } catch (Throwable unavailable) {
                // 속성 서비스가 없는 호스트
            }
        }
    }

    private static boolean appDirectory() throws IOException {
        if (platform.files != null && boot != null) return true;
        String pkg = platform.processName();
        if (!"com.daudio.app.dipo".equals(pkg)) return false;
        String id = platform.identify(platform.data, pkg);
        if (id == null) return false;
        boot = id;
        return true;
    }

    private static String currentBootId() {
        if (boot != null) return boot;
        try {
            return platform.bootId();
        } catch (Throwable unavailable) {
            return null;
        }
    }

    private static boolean crashFused(String name) {
        File fuse = new File(platform.control, name);
        if (!fuse.exists()) return false;
        if (!platform.isFile(fuse)) return fuse.exists();
        return NativeFiles.crashFused(fuse, currentBootId());
    }

    /** CarPlay 레일 킬스위치: libCarPlayCore 바인딩·S0/S1/S2·키·화면·오디오. 공조 스위치와 무관하다. */
    // DiPO checks these same receipts before loading a DSO and at rail
    // revocation. Never ask the library to authorize its own initial load.
    public static boolean fusedBeforeLoad(File fuse, File bootFile) throws IOException {
        if (!fuse.exists()) return false;
        if (!fuse.isFile()) return fuse.exists();
        return NativeFiles.crashFused(fuse, NativeFiles.readCrashRecord(bootFile));
    }

    static boolean carplayDisabled() {
        return platform.switchedOff("DCarPlay.off") || crashFused("dcrash.carplay");
    }

    /** 공조 레일 킬스위치(DCL1/DCB1 소켓): CarPlay 레일 조건에 DCore·DClimate 스위치를 더한다. */
    static boolean disabled() {
        return carplayDisabled() || platform.off("DCore.off") || platform.off("DClimate.off") || crashFused("dcrash.climate");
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
        int result=platform.load(FILE_LOCK,boot,loaded,false,bindCore);
        if(result==NativeFiles.FUSED){state="fused";return;}
        if(result==NativeFiles.BAD_ABI){
            broken=true;
            state="absent";
            return;
        }
        loaded=true;
        state="on";
        if(bindCore){
            bound=result==BIND_OK;
            deferred=result==BIND_DEFERRED;
            bindFailed=result==NativeFiles.BAD_BIND;
        }
    }

    private static synchronized boolean enabled(boolean hotPath) {
        if (broken) return climateOn = false;
        long nowMono = platform.monoMs();
        if (hotPath && checked && NativeFiles.recent(nowMono, lastCheckMs)) {
            return climateOn && loaded && "on".equals(state);
        }
        lastCheckMs = nowMono;
        checked = true;
        // 공조 스위치는 공조 레일만 끈다. CarPlay 레일의 state와 바인딩은 carplayEnabled()가 따로 판단한다.
        if (disabled()) return climateOn = false;
        if (loaded) {
            try {
                if (!platform.mayLoad(boot,true,true)) state = "fused";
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

    /** 공조 레일(DCL1/DCB1 소켓) 사용 가능 여부. ClimateAuthority·DCoreClimateClient가 사용한다. */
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
        // An attempted write is not a receipt. On the existing periodic
        // check repair lost publications without rebinding or a hot-path IPC.
        String desired=displayBound()?"1":"0";
        if(!desired.equals(platform.publishedCarPlay()))platform.publishCarPlay(desired);
    }

    private static synchronized boolean carplayEnabled(boolean hotPath) {
        long nowMono = platform.monoMs();
        if (hotPath && carplayChecked && NativeFiles.recent(nowMono, lastCarplayCheckMs)) {
            return displayBound();
        }
        carplayChecked = true;
        lastCarplayCheckMs = nowMono;
        try {
            if (broken || carplayDisabled()) {
                unbindLocked();
            } else if (loaded) {
                try {
                    if (!platform.mayLoad(boot,true,true)) state = "fused";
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
        return displayBound();
    }

    /** CarPlay 레일 사용 가능 여부: libCarPlayCore 바인딩이 살아 있고 CarPlay 킬스위치·퓨즈가 없다. */
    // Snapshot under the bridge lock. All transport calls remain outside it.
    private static synchronized Platform attached() {
        return carplayEnabled(true) ? platform : null;
    }

    public static boolean carplayAvailable() {
        return carplayEnabled(true);
    }

    /** Snapshot only. A display query must never load the module or take the session lock. */
    public static boolean displayBound() {
        return loaded && bound && !broken && "on".equals(state);
    }

    /** Called by the OEM width getter before choosing the dimensions and both video enums. */
    public static int projectionWidth(int pixels, int activeMm, int fullMm, int splitMm) {
        if (pixels != 1920 || !displayBound()) return pixels;
        try { return nativeProjectionWidth(pixels, activeMm, fullMm, splitMm); }
        catch (LinkageError unavailable) { return pixels; }
    }

    /** Display properties are read together on the Rust side. Session bits remain Java-owned. */
    public static int displayFlags() {
        if (!displayBound()) return 0;
        try { return nativeDisplayFlags(); }
        catch (LinkageError unavailable) { return 0; }
    }

    /** DCP2 정책 프레임(24 B 헤더 + filesDir, 512 B 이하)을 네이티브 SeqLock에 게시한다. 미바인딩이면 -1. */
    public static int syncCarPlayPolicy(byte[] dcp2Frame) {
        if (dcp2Frame == null || dcp2Frame.length < 24 || dcp2Frame.length > MAX_POLICY_FRAME) return -1;
        Platform p = attached();
        if (p == null) return -1;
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

    /** Pure layout choice. This must never load a module or acquire a session lock. */
    public static int climateLayout(byte[] row, int packed, int hints) {
        try { return nativeClimateLayout(row, packed, hints); }
        catch (LinkageError unavailable) { return -1; }
    }

    /** No Base64 copy in the DEX or resident Java cache. */
    public static boolean demoArchive(int generation, byte[] bytes) {
        if (generation == 0 || bytes == null) return false;
        try { return nativeDemoArchive(generation, bytes) == bytes.length; }
        catch (LinkageError unavailable) { return false; }
    }

    // Signal must still be able to release the reader if an active rail was
    // revoked. These calls never load native code or use the session monitor.
    public static final int DRAIN = 0, WAIT = 1, SIGNAL = 2, MATCH = 3, QUIET = 4, PENDING = 5;
    public static int panelEvent(int op, int generation) {
        if (!loaded || ((op == MATCH || op == QUIET) && !displayBound())) return -1;
        try { return nativePanelEvent(op, generation); }
        catch (LinkageError unavailable) { return -1; }
    }

    /** VS only. The optional demo grant and connection number are independent. */
    public static int takeVsSession(int lane, byte[] response) {
        if (lane != 0 && lane != 1) return -1;
        int size = response == null ? 0 : response.length;
        if (size != KEY_BYTES + 4 && size != KEY_BYTES + 8) return -1;
        return takeKey(4 + lane, response, size);
    }

    private static int takeKey(int selector, byte[] out64) {
        return takeKey(selector, out64, KEY_BYTES);
    }

    private static int takeKey(int selector, byte[] response, int length) {
        if (response == null || response.length != length) return -1;
        Platform p = attached();
        if (p == null) return -1;
        try {
            return p.take(selector, response);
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
        Platform p = attached();
        if (p == null) return -1;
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
        Platform p = attached();
        if (p == null) return -1;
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
        Platform p = attached();
        if (p == null) return -1;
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
        Platform p = attached();
        if (p == null) return -1;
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
     * {@code [u32 LE len][frame]} replies; 8 means nothing to send. -1 means unsupported here (unbound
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
        Platform p = attached();
        if (p == null) return -1;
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
        if (session || !loaded || broken || platform.files == null) return;
        try {
            if (!platform.armSession(boot,FILE_LOCK)) {
                state="fused";
                unbindLocked();
                publishLocked();
                return;
            }
            session=true;
            HEALTH.watch(platform, "DCarPlay-health");
        } catch (Throwable ignored) {
            // 적재된 상태에서 가드 파일 I/O 실패로 markBroken()를 호출하지 않는다.
        }
    }

    public static synchronized void sessionHealthy() {
        try { if (session) platform.confirm(FILE_LOCK); } catch (Throwable ignored) { }
    }

    public static synchronized void sessionEnd() {
        if (session) platform.endSession(FILE_LOCK);
        session=false;
        DCarPlayBridge.class.notifyAll();
    }
}
