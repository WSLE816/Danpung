// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.cpc;

import kr.danpung.dnative.NativeFiles;
import java.io.File;
import java.io.IOException;
import java.io.UnsupportedEncodingException;
import java.util.Arrays;

import kr.danpung.dnative.DCarPlayBridge;

/**
 * 무선 CarPlay S0/S1/S2 정책과 libDCarPlay.so에 넘기는 고정 DCP2 프레임.
 * <pre>
 *  0..4  int LE   0x44435032 ("DCP2")       4  byte  version 2
 *  5     byte     mode 0=S0 1=S1 2=S2        6  byte  appearance_setting (bits0..1 policy 0/1/2,
 *                                                         bits2..3 bench wire override 0 none 1..3 -> 0..2,
 *                                                         bits4..6 legacy 0..4, signal 5, center 6)
 *  7     byte     car_night -1/0/1           8..12  int LE caps_mask (-1: 공조 미준비)
 * 12..14 u16 LE   screen_width_px           14..16 u16 LE flags (bit0 ax1_kr, bit1 cp_climate, bit2 cp_theme,
 *                                                         bit3 cpstd_guarded, bit4 cptheme_guarded, bit5 split_screen,
 *                                                         bits6..8 scale, bits9..10 dock, bit11 fps30,
 *                                                         bits12..14 nav_db, bit15 sync_main_map)
 * 16..18 u16 LE   ax1_physical_mm_w         18..20 u16 LE ax1_physical_mm_h
 * 20     byte     ui_sync_event 0/1/2        21  byte  phone_ui_pref -1, 0/1/2/9/99
 * 22..24 u16 LE   files_dir_len N (<= 480)  24..24+N UTF-8 filesDir
 * </pre>
 * 유선 세션([session+0x3e4]==NULL)은 이 정책과 무관하게 네이티브가 S0로 처리한다.
 */
public final class CarPlayPolicy {
    static final int MAGIC = 0x44435032;
    static final int VERSION = 2;
    static final int HEADER = 24, MAX_DIR = 480, MAX_FRAME = HEADER + MAX_DIR;
    public static final int S0 = 0, S1 = 1, S2 = 2;
    static final String PROP_SCALE = "persist.danpung.cp.scale";
    static final String PROP_DOCK = "persist.danpung.cp.dock";
    static final String PROP_FPS = "persist.danpung.cp.fps";
    static final String PROP_NAV_DB = "persist.danpung.cp.nav.db";
    static final int FLAG_AX1 = 1, FLAG_CLIMATE = 2, FLAG_THEME = 4, FLAG_CPSTD_GUARDED = 8,
            FLAG_CPTHEME_GUARDED = 16, FLAG_SPLIT_SCREEN = 32, FLAGS_ALL = 63;
    static final int SCALE_SHIFT = 6, DOCK_SHIFT = 9, FPS_SHIFT = 11, NAV_DB_SHIFT = 12;
    static final int BENCH_WIRE_SHIFT = 2;
    /** DCP2 byte 6 bits 4..6: CpAppearance.MAP_DIAG_*. */
    static final int MAP_DIAG_SHIFT = 4, MAP_DIAG_MAX = CpAppearance.MAP_DIAG_CENTER;
    static final int FLAG_SYNC_MAIN_MAP = 0x8000;
    static final int EVENT_POLICY = 0, EVENT_LANE3_OPENED = 1, EVENT_PHONE_PREF = 2;
    static final int PREF_NONE = -1;

    /** 호스트 시험의 주입 지점: 네이티브 정책 수신자. */
    interface Sink {
        int displayFlags();
        int sync(byte[] frame);
    }

    static final Sink NATIVE = new Sink() {
        public int displayFlags() { return DCarPlayBridge.displayFlags(); }
        public int sync(byte[] frame) { return DCarPlayBridge.syncCarPlayPolicy(frame); }
    };

    /** 호스트 시험의 주입 지점: 차량 주야간(-1 모름, 0 주간, 1 야간). */
    interface Night {
        int read();
    }

    static final Night VEHICLE = new Night() {
        public int read() { return vehicleNight(); }
    };

    private static final Object LOCK = new Object();
    static volatile Sink sink = NATIVE;
    static volatile Night night = VEHICLE;
    private static byte[] lastFrame;
    private static volatile long policyRevision;
    private static long laneGeneration;
    // Installation and retirement are serialized by the lane's listener.
    // No sensor, Context or socket is retained by the policy publisher.
    static void syncOwner(long gen) {
        synchronized (LOCK) { laneGeneration = gen; }
    }
    private static int lastMode = S0;
    private static long lastNightMs = -1L;
    private static int carNight = -1;
    private static int pinnedKeyMask = -1;
    private static boolean keyMaskPinned;
    static volatile int syncs;

    private CarPlayPolicy() { }

    /** 정책 결정: 바인딩·공조 설정·S1 가드가 S0 여부를, 테마 설정·S2 가드가 S1/S2를 정한다. */
    static int mode(boolean carplayBound, boolean climateOn, boolean themeOn, boolean cpstdGuarded,
                    boolean cpthemeGuarded) {
        int packed = session(carplayBound, climateOn, themeOn, cpstdGuarded, cpthemeGuarded,
                false, 0, 0, 0);
        return packed < 0 ? S0 : packed >>> 16;
    }

    private static int session(boolean bound, boolean climate, boolean theme, boolean stdGuard,
                               boolean themeGuard, boolean split, int display, int profile, int appearance) {
        int bits = (bound ? 1 : 0) | (climate ? FLAG_CLIMATE : 0) | (theme ? FLAG_THEME : 0)
                | (stdGuard ? FLAG_CPSTD_GUARDED : 0) | (themeGuard ? FLAG_CPTHEME_GUARDED : 0)
                | (split ? FLAG_SPLIT_SCREEN : 0);
        return DCarPlayBridge.vehicle(58, bits, display, profile, null, appearance, 0);
    }

    /**
     * 0.9.7-r4: cp_vehicle is retired (DCore clears persist.danpung.cp.vehicle). Live vehicle state is part of
     * every CarPlay climate/theme session (S1/S2), so only the session itself gates telemetry.
     */
    static boolean vehicleTelemetryOn() {
        return true;
    }

    /** null when a field is outside its documented domain or filesDir is longer than 480 UTF-8 bytes. */
    static byte[] encode(int mode, int appearanceSetting, int carNight, int capsMask, int screenWidthPx, int flags,
                         int ax1MmW, int ax1MmH, int uiSyncEvent, int phoneUiPref, String filesDir) {
        return encode(mode, appearanceSetting, 0, carNight, capsMask, screenWidthPx, flags,
                ax1MmW, ax1MmH, uiSyncEvent, phoneUiPref, filesDir);
    }

    /** null when a field is outside its documented domain or filesDir is longer than 480 UTF-8 bytes. */
    static byte[] encode(int mode, int appearanceSetting, int benchOverrideCode, int carNight, int capsMask,
                         int screenWidthPx, int flags, int ax1MmW, int ax1MmH, int uiSyncEvent, int phoneUiPref,
                         String filesDir) {
        return encode(mode, appearanceSetting, benchOverrideCode, 0, carNight, capsMask, screenWidthPx, flags,
                ax1MmW, ax1MmH, uiSyncEvent, phoneUiPref, filesDir);
    }

    /**
     * mapDiag selects the display policy (CpAppearance.MAP_DIAG_*). null when a
     * field is outside its documented domain or filesDir is longer than 480 UTF-8 bytes.
     */
    static byte[] encode(int mode, int appearanceSetting, int benchOverrideCode, int mapDiag, int carNight,
                         int capsMask, int screenWidthPx, int flags, int ax1MmW, int ax1MmH, int uiSyncEvent,
                         int phoneUiPref, String filesDir) {
        byte[] dir;
        try {
            dir = (filesDir == null ? "" : filesDir).getBytes("UTF-8");
        } catch (UnsupportedEncodingException impossible) {
            return null;
        }
        if (dir.length > MAX_DIR) return null;
        byte[] frame = new byte[HEADER + dir.length];
        int[] fields = {mode, appearanceSetting, benchOverrideCode, mapDiag, carNight, capsMask,
                screenWidthPx, flags, ax1MmW, ax1MmH, uiSyncEvent, phoneUiPref};
        if (DCarPlayBridge.climateFrame(MAGIC, fields, frame, 0) != HEADER) return null;
        System.arraycopy(dir, 0, frame, HEADER, dir.length);
        return frame;
    }

    /** 마지막으로 계산한 모드. 정책 전송 전에는 S0이다. */
    static int currentMode() {
        synchronized (LOCK) {
            return lastMode;
        }
    }

    /** CarPlayService 재생성: 다음 refresh가 같은 정책이라도 다시 보낸다. */
    static void forget() {
        synchronized (LOCK) {
            policyRevision++;
            if (lastFrame != null) Arrays.fill(lastFrame, (byte) 0);
            lastFrame = null;
            lastNightMs = -1L;
            carNight = -1;
        }
    }

    /** 설정·가드·바인딩·공조 준비 상태를 다시 읽고 정책이 바뀌었을 때만 보낸다. */
    static void refresh() {
        send(EVENT_POLICY, PREF_NONE, 0);
    }

    /** DiPO's worker calls this before scheduling a changed night signal. The
     * usual policy path rechecks the current selection, guards and binding,
     * and deduplicates a frame already published by the theme worker. */
    public static void refreshAppearance() {
        if (CpAppearance.usesNightSignal() && !"1".equals(DanpungClimate.prop("sys.danpung.accstop"))) {
            refresh();
        }
    }

    /** ThemeChannels가 7135(lane 3) 연결을 수립했다: 네이티브가 외관을 다시 맞춘다. */
    static void lane3Opened(long generation) {
        send(EVENT_LANE3_OPENED, PREF_NONE, generation);
    }

    /** UiSync 0x13: 폰의 외관 선호(0/1/2, 9 기타 정수, 99 비정수). */
    static void phonePreference(int pref, long generation) {
        send(EVENT_PHONE_PREF, DCarPlayBridge.vehicle(60, pref, 0, 0, null, 0, 0), generation);
    }

    private static int publication(int phase, int event, long generation, long revision, byte[] frame) {
        int flags = (policyRevision == revision ? 1 : 0) | (frame != null && Arrays.equals(frame,lastFrame) ? 2 : 0);
        return DCarPlayBridge.vehicle(145,phase,event,flags,null,generation,laneGeneration);
    }

    // A bind can end during a platform read. Never invalidate a newer publisher.
    private static boolean available(long observed) {
        if (DanpungClimate.carplayRail()) return true;
        synchronized (LOCK) {
            if (policyRevision==observed) {
                forget();
                lastMode=S0;
                CpAppearance.sessionMode(S0);
            }
        }
        return false;
    }

    private static void send(int event, int pref, long generation) {
        try {
            for (;;) {
                // Keep file and bridge probes out of LOCK. A concurrent publisher (including a dedup hit)
                // invalidates an unfinished read. Re-sample it while preserving the original event.
                long observed = policyRevision;
                if (!available(observed)) return;
                File climateFlag = DanpungClimate.activeClimateFlag, themeFlag = DanpungClimate.activeThemeFlag;
                boolean climateOn = DanpungClimate.climateRequested(climateFlag);
                boolean themeOn = DanpungClimate.themeRequested(themeFlag);
                boolean stdGuarded = DanpungClimate.isStdGuarded();
                boolean themeGuarded = DanpungClimate.isThemeGuarded();
                int appearance = CpAppearance.policyOf(DanpungClimate.prop(CpAppearance.PROP));
                int benchCode = CpAppearance.benchOverrideCode(DanpungClimate.prop(CpAppearance.OVERRIDE_PROP));
                // The native receiver latches the profile at the session boundary, including S0.
                int mapDiag = CpAppearance.mapDiagCode(DanpungClimate.prop(CpAppearance.MAP_DIAG_PROP), benchCode);
                boolean signal = CpAppearance.usesNightSignal(mapDiag);
                int test = CpAppearance.testNight(signal);
                if (test >= 0) appearance = CpAppearance.phasePolicy(mapDiag, test);
                Sink out = sink;
                int packed = session(true, climateOn, themeOn, stdGuarded, themeGuarded,
                        "split".equals(DanpungClimate.viewport()), out.displayFlags(), mapDiag, appearance);
                if (packed < 0) return;
                int m = packed >>> 16;
                int fl = packed & 0xffff;
                int caps = m == S0 ? -1 : selectedCaps(climateFlag, DanpungClimate.readyCapsMask());
                File dir = DanpungClimate.dir;
                String path = dir == null ? "" : dir.getPath();
                long now = VehicleState.monoMs();
                boolean sample;
                int raw;
                synchronized (LOCK) {
                    if (observed != policyRevision) continue;
                    sample = DCarPlayBridge.vehicle(62, 0, 0, 0, null, now, lastNightMs) == 1;
                    raw = carNight;
                }
                // Do not hold LOCK across VideoSetup, cluster or theme service calls.
                if (sample) raw=DCarPlayBridge.vehicle(150,night.read(),0,0,null,0,0);
                int projected = test >= 0 ? test : CpAppearance.autoNight(raw, appearance, m, signal);
                if (!available(observed)) return;
                synchronized (LOCK) {
                    int admission=publication(0,event,generation,observed,null);
                    if (admission<=0) return;
                    if (admission==2) continue;
                    long sending=++policyRevision;
                    lastMode=m;
                    CpAppearance.sessionMode(m,mapDiag);
                    if (sample) {
                        lastNightMs = now;
                        carNight = raw;
                    }
                    int panel = DanpungClimate.screenWidthPx;
                    byte[] frame = encode(m, appearance, benchCode, mapDiag, projected, caps,
                            panel > 0 ? panel : DanpungClimate.projectionWidthPx, fl,
                            0, 0, event, pref, path);
                    if (frame == null || publication(1,event,generation,sending,frame)!=1) return;
                    // Every successful event also replaces the native DCP2 policy. Cache that policy with
                    // only the one-shot event fields normalized, leaving the transmitted bytes intact.
                    byte[] policy = frame;
                    if (event != EVENT_POLICY) {
                        policy = frame.clone();
                        policy[20] = EVENT_POLICY;
                        policy[21] = PREF_NONE;
                    }
                    // A nested refresh must not deduplicate against the policy
                    // that preceded the frame now entering the receiver.
                    if (lastFrame != null) Arrays.fill(lastFrame, (byte) 0);
                    lastFrame = null;
                    if (out.sync(frame) < 0) return;
                    syncs++;
                    if (publication(2,event,generation,sending,null)!=1) return;
                    lastFrame = policy;
                    break;
                }
            }
            // A new policy (forced light/dark, car night): wake the 7135 sender instead of waiting for the phone.
            kickUiSync();
        } catch (Throwable unavailable) {
            // 정책 동기화 실패는 CarPlay를 막지 않는다. 네이티브는 마지막 정책(없으면 S0)을 유지한다.
        }
    }

    /** Ownership of the UI sender is shared by policy publication and OEM night changes. */
    public static void kickUiSync() {
        try {
            if (!CpAppearance.usesNightSignal()) DCarPlayBridge.uiSyncKick();
        } catch (Throwable unavailable) { /* The OEM night notification has already completed. */ }
    }

    // Cache only the immutable path. A replacement can have the same size
    // and timestamp, so open the current regular file on every policy read.
    private static final File LAYOUT = new File(new File(DanpungClimate.FLAG).getParent(), "cpcc.layout");

    private static byte[] readLayout(File climateFlag) {
        if (climateFlag == null) return null;
        File file = LAYOUT;
        if (!DanpungClimate.FLAG.equals(climateFlag.getPath())) {
            File parent = climateFlag.getParentFile();
            if (parent == null) return null;
            file = new File(parent, "cpcc.layout");
        }
        try {
            long size = file.length();
            if (size < 5 || size > 12 || !file.isFile()
                    || !file.getCanonicalPath().equals(file.getAbsolutePath())) return null;
            byte[] row=NativeFiles.recordBytes(file,(int)size);
            return row.length==size ? row : null;
        } catch (IOException unavailable) {
            return null;
        } catch (SecurityException unavailable) {
            return null;
        }
    }

    static int selectedCaps(File climateFlag, int packed) {
        if (packed < 0) return -1;
        DCoreClimateClient source = DanpungClimate.dcore;
        byte[] row = readLayout(climateFlag);
        int hints = source == null || row == null || row[1] != '2' ? 0 : source.presentationFlags(packed);
        return DCarPlayBridge.climateLayout(row, packed, hints);
    }

    /**
     * 인메모리 키에는 레이아웃 마스크가 없다. 한 세션의 두 VS 차로가 같은 값을 쓰도록 첫 차로가 마지막으로 보낸
     * caps_mask를 고정하고 세션 종료 때 푼다(r1 키 파일 72..75와 같은 의미).
     */
    static int keyMask() {
        synchronized (LOCK) {
            if (!keyMaskPinned) {
                int caps = selectedCaps(DanpungClimate.activeClimateFlag, DanpungClimate.readyCapsMask());
                pinnedKeyMask = caps >= 0 ? caps : CpClimateCatalog.DEFAULT | (127 << 22);
                keyMaskPinned = true;
            }
            return pinnedKeyMask;
        }
    }

    static void sessionEnded() {
        synchronized (LOCK) {
            keyMaskPinned = false;
            pinnedKeyMask = -1;
            forget();
        }
    }

    /** VideoSetup Binder에서 직접 읽는다(서비스가 없으면 -1). DanpungTheme 작업자와 같은 판정. */
    static int vehicleNight() {
        return kr.danpung.usbexisting.WirelessPolicy.videoSetup(null)[0];
    }

    /** FLAG_SYNC_MAIN_MAP: pinned light/dark in any mode, and auto/light/dark in S1/S2 (with SETTING_USER=1). */
    static boolean syncsMainMap(int appearance, int mode) {
        return DCarPlayBridge.vehicle(59, appearance, mode, 0, null, 0, 0) == 1;
    }

    /** UiSync(kr-cptheme)와 같은 phone_ui_pref 값. 이 패키지의 공조 쪽에서 테마 클래스를 참조하지 않는다. */
    static final class UiSyncPrefs {
        static final int OTHER = 9, MALFORMED = 99;
        private UiSyncPrefs() { }
    }
}
