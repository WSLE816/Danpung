// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.dnative;

import java.io.File;
import java.io.IOException;

/**
 * Iap2ServerApp 전용 libDCarPlay.so 브리지. Iap2Service.&lt;clinit&gt;의 loadLibrary("Iap2Acc") 바로 다음 명령어에서
 * libiap2session.so만 바인딩한다(libCarPlayCore.so는 참조·적재하지 않는다).
 * <p>
 * 2단 퓨즈는 이 앱의 /data/data/com.tcc.iap2server/files/d_carplay.{lock,loading,starts,sess_guard}를 쓴다.
 * d_carplay.loading은 System.load부터 nativeBindIap2Session() 반환까지 유지되고 finally에서 지워진다. 킬스위치는
 * D.off·D.off.safemode·DCarPlay.off·dcrash.carplay뿐이며 공조 스위치(DClimate.off·dcrash.climate)와 묶지 않는다.
 * 미바인딩이어도 libiap2session.so 트램펄린의 차선 TLV 경계 검사는 순정 경로에서 그대로 동작한다.
 */
public final class DIap2Bridge {
    private DIap2Bridge() {}

    private static native int nativeAbiVersion();
    private static native int nativeBindIap2Session();
    private static native void nativeUnbindIap2Session();

    static final String PKG = "com.tcc.iap2server";
    static final int BIND_OK = 0, BIND_DEFERRED = 1;
    // 같은 프로세스의 스레드끼리 FileChannel.lock() 중첩(OverlappingFileLockException)을 직렬화한다.
    private static final Object FILE_LOCK = new Object();
    private static Platform platform = new Platform();
    private static String boot;
    private static boolean accLoaded, loaded, bound, deferred, bindFailed, broken, fused, checked;
    private static long lastCheckMs;
    private static final NativeFiles.Health HEALTH = new NativeFiles.Health(DIap2Bridge.class, FILE_LOCK);

    // Android Context 없이 쓰는 경로와 호스트 시험의 주입 지점.
    static class Platform extends NativeFiles {
        Platform() {
            super("d_carplay.");
            files = new File("/data/data/" + PKG + "/files");
        }

        boolean libraryPresent() { return new File("/system/lib/libDCarPlay.so").isFile(); }
        int loadAbi() {
            System.load("/system/lib/libDCarPlay.so");
            return nativeAbiVersion();
        }
        int bind() { return nativeBindIap2Session(); }
        void unbind() { nativeUnbindIap2Session(); }
    }

    /** CarPlay 레일 킬스위치만 본다. 공조 스위치(DCore.off·DClimate.off·dcrash.climate)는 이 앱과 무관하다. */
    static boolean disabled() {
        return platform.switchedOff("DCarPlay.off") || platform.fused("dcrash.carplay", boot);
    }

    private static boolean identify() throws IOException {
        if (boot != null) return true;
        if (!platform.libraryPresent() || !PKG.equals(platform.processName())) return false;
        String id = platform.bootId();
        if (id == null) return false;
        boot = id;
        return true;
    }

    private static void bindLocked() throws IOException {
        int result=platform.load(FILE_LOCK,boot,loaded,false,true);
        if(result==NativeFiles.FUSED){fused=loaded;return;}
        if(result==NativeFiles.BAD_ABI){broken=true;return;}
        loaded=true;
        bound=result==BIND_OK;
        deferred=result==BIND_DEFERRED;
        bindFailed=result==NativeFiles.BAD_BIND;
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

    private static synchronized boolean enabled(boolean hotPath) {
        if (!accLoaded) return false;
        long now = platform.monoMs();
        if (hotPath && checked && NativeFiles.recent(now, lastCheckMs)) return bound;
        checked = true;
        lastCheckMs = now;
        try {
            if (!identify()) return false;
            if (broken || disabled()) {
                unbindLocked();
                return false;
            }
            if (fused && loaded) {
                unbindLocked();
                return false;
            }
            if (bound || bindFailed || platform.armed()) return bound;
            // 킬스위치·퓨즈 확인 뒤에만 files/를 만든다(다른 세 브리지와 같은 순서).
            if (!NativeFiles.ownFilesDir(platform.files)) return false;
            bindLocked();
        } catch (Throwable failure) {
            if (!loaded) bound = false;
        }
        return bound;
    }

    /** Iap2Service.&lt;clinit&gt;: loadLibrary("Iap2Acc") 직후. 어떤 실패도 &lt;clinit&gt; 밖으로 던지지 않는다. */
    public static void onIap2AccLoaded() {
        try {
            synchronized (DIap2Bridge.class) {
                accLoaded = true;
                checked = false;
                enabled(false);
            }
        } catch (Throwable ignored) {
            // 순정 Iap2Service 초기화는 계속된다.
        }
    }

    /** libiap2session.so 바인딩이 살아 있고 CarPlay 킬스위치·퓨즈가 없다. */
    public static boolean available() {
        try {
            return enabled(true);
        } catch (Throwable unavailable) {
            return false;
        }
    }

    /**
     * iAP2 세션 진입(DanpungThemeGate.supported()). 바인딩된 경우에만 세션 퓨즈를 올리고 5초 생존 시 지운다.
     * 두 번 연속 5초 안에 프로세스가 죽으면 다음 프로세스는 이번 부팅 동안 바인딩하지 않는다.
     */
    public static synchronized void sessionStart() {
        try {
            if (!enabled(true) || boot == null) return;
            platform.confirm(FILE_LOCK);
            if (platform.armed()) return;
            if (!platform.armSession(boot,FILE_LOCK)) {
                fused=true;
                unbindLocked();
                return;
            }
            HEALTH.watch(platform, "DIap2-health");
        } catch (Throwable ignored) {
            // 가드 파일 I/O 실패는 바인딩을 강등하지 않는다.
        }
    }
}
