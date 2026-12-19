// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.cpc;

import java.io.File;
import java.io.DataInputStream;
import java.io.FileInputStream;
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
    static final long NIGHT_READ_MS = 1000L;
    private static final int[] DAY_NIGHT = {1, 0};

    /** 호스트 시험의 주입 지점: 네이티브 정책 수신자. */
    interface Sink {
        int sync(byte[] frame);
    }

    static final Sink NATIVE = new Sink() {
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
        if (!carplayBound || !climateOn || cpstdGuarded) return S0;
        return themeOn && !cpthemeGuarded ? S2 : S1;
    }

    static int flags(boolean ax1, boolean climateOn, boolean themeOn, boolean cpstdGuarded, boolean cpthemeGuarded,
                     boolean splitScreen) {
        int f = 0;
        if (ax1) f |= FLAG_AX1;
        if (climateOn) f |= FLAG_CLIMATE;
        if (themeOn) f |= FLAG_THEME;
        if (cpstdGuarded) f |= FLAG_CPSTD_GUARDED;
        if (cpthemeGuarded) f |= FLAG_CPTHEME_GUARDED;
        if (splitScreen) f |= FLAG_SPLIT_SCREEN;
        return f;
    }

    static int scaleCode(String raw) {
        if (raw == null) return 0;
        String v = raw.trim();
        if ("85".equals(v)) return 1;
        if ("92".equals(v)) return 2;
        if ("108".equals(v)) return 3;
        if ("115".equals(v)) return 4;
        return 0;
    }

    static int dockCode(String raw) {
        if (raw == null) return 0;
        String v = raw.trim();
        if ("bottom".equals(v)) return 1;
        if ("left".equals(v)) return 2;
        return 0;
    }

    static int fpsCode(String raw) {
        if (raw == null) return 0;
        return "30".equals(raw.trim()) ? 1 : 0;
    }

    static int navDbCode(String raw) {
        if (raw == null) return 0;
        String v = raw.trim();
        if ("3".equals(v)) return 1;
        if ("6".equals(v)) return 2;
        if ("9".equals(v)) return 3;
        if ("12".equals(v)) return 4;
        return 0;
    }

    /**
     * 0.9.7-r4: cp_vehicle is retired (DCore clears persist.danpung.cp.vehicle). Live vehicle state is part of
     * every CarPlay climate/theme session (S1/S2), so only the session itself gates telemetry.
     */
    static boolean vehicleTelemetryOn() {
        return true;
    }

    static boolean validFlags(int flags) {
        return (flags & ~0xffff) == 0
                && ((flags >>> 6) & 7) <= 4
                && ((flags >>> 9) & 3) <= 2
                && ((flags >>> 12) & 7) <= 4;
    }

    private static boolean validPref(int pref) {
        return pref == PREF_NONE || pref == 0 || pref == 1 || pref == 2 || pref == UiSyncPrefs.OTHER
                || pref == UiSyncPrefs.MALFORMED;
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
        if (mode < S0 || mode > S2 || appearanceSetting < 0 || appearanceSetting > 2
                || benchOverrideCode < 0 || benchOverrideCode > 3 || mapDiag < 0 || mapDiag > MAP_DIAG_MAX
                || carNight < -1 || carNight > 1
                || capsMask < -1 || !validFlags(flags) || uiSyncEvent < EVENT_POLICY
                || uiSyncEvent > EVENT_PHONE_PREF || !validPref(phoneUiPref)
                || ax1MmW < 0 || ax1MmW > 65535 || ax1MmH < 0 || ax1MmH > 65535) return null;
        byte[] dir;
        try {
            dir = (filesDir == null ? "" : filesDir).getBytes("UTF-8");
        } catch (UnsupportedEncodingException impossible) {
            return null;
        }
        if (dir.length > MAX_DIR) return null;
        int width = screenWidthPx < 0 ? 0 : screenWidthPx > 65535 ? 65535 : screenWidthPx;
        byte[] f = new byte[HEADER + dir.length];
        le32(f, 0, MAGIC);
        f[4] = (byte) VERSION;
        f[5] = (byte) mode;
        f[6] = (byte) (appearanceSetting | (benchOverrideCode << BENCH_WIRE_SHIFT) | (mapDiag << MAP_DIAG_SHIFT));
        f[7] = (byte) carNight;
        le32(f, 8, capsMask);
        le16(f, 12, width);
        le16(f, 14, flags);
        le16(f, 16, ax1MmW);
        le16(f, 18, ax1MmH);
        f[20] = (byte) uiSyncEvent;
        f[21] = (byte) phoneUiPref;
        le16(f, 22, dir.length);
        System.arraycopy(dir, 0, f, HEADER, dir.length);
        return f;
    }

    static void le16(byte[] b, int at, int v) {
        b[at] = (byte) v;
        b[at + 1] = (byte) (v >>> 8);
    }

    static void le32(byte[] b, int at, int v) {
        b[at] = (byte) v;
        b[at + 1] = (byte) (v >>> 8);
        b[at + 2] = (byte) (v >>> 16);
        b[at + 3] = (byte) (v >>> 24);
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
        }
    }

    /** 설정·가드·바인딩·공조 준비 상태를 다시 읽고 정책이 바뀌었을 때만 보낸다. */
    static void refresh() {
        send(EVENT_POLICY, PREF_NONE);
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
    static void lane3Opened() {
        send(EVENT_LANE3_OPENED, PREF_NONE);
    }

    /** UiSync 0x13: 폰의 외관 선호(0/1/2, 9 기타 정수, 99 비정수). */
    static void phonePreference(int pref) {
        send(EVENT_PHONE_PREF, validPref(pref) ? pref : UiSyncPrefs.MALFORMED);
    }

    private static void send(int event, int pref) {
        try {
            for (;;) {
                // Keep file and bridge probes out of LOCK. A concurrent publisher (including a dedup hit)
                // invalidates an unfinished read. Re-sample it while preserving the original event.
                long observed = policyRevision;
                boolean bound = DanpungClimate.carplayRail();
                File climateFlag = DanpungClimate.activeClimateFlag, themeFlag = DanpungClimate.activeThemeFlag;
                boolean climateOn = DanpungClimate.climateRequested(climateFlag);
                boolean themeOn = DanpungClimate.themeRequested(themeFlag);
                boolean stdGuarded = DanpungClimate.isStdGuarded();
                boolean themeGuarded = DanpungClimate.isThemeGuarded();
                int m = mode(bound, climateOn, themeOn, stdGuarded, themeGuarded);
                int appearance = CpAppearance.policyOf(DanpungClimate.prop(CpAppearance.PROP));
                int benchCode = CpAppearance.benchOverrideCode(DanpungClimate.prop(CpAppearance.OVERRIDE_PROP));
                // The native receiver latches the profile at the session boundary, including S0.
                int mapDiag = CpAppearance.mapDiagCode(DanpungClimate.prop(CpAppearance.MAP_DIAG_PROP), benchCode);
                boolean signal = CpAppearance.usesNightSignal(mapDiag);
                int test = CpAppearance.testNight(signal && bound);
                if (test >= 0) appearance = CpAppearance.phasePolicy(mapDiag, test);
                int caps = m == S0 ? -1 : selectedCaps(climateFlag, DanpungClimate.readyCapsMask());
                int fl = flags(DanpungClimate.isAx1(), climateOn, themeOn, stdGuarded, themeGuarded, false)
                        | (scaleCode(DanpungClimate.prop("persist.danpung.cp.scale")) << SCALE_SHIFT)
                        | (dockCode(DanpungClimate.prop("persist.danpung.cp.dock")) << DOCK_SHIFT)
                        | (fpsCode(DanpungClimate.prop("persist.danpung.cp.fps")) << FPS_SHIFT)
                        | (navDbCode(DanpungClimate.prop("persist.danpung.cp.nav.db")) << NAV_DB_SHIFT);
                // In profile 6 only an explicit manual selection or test phase controls center appearance.
                if (mapDiag == CpAppearance.MAP_DIAG_CENTER ? appearance != CpAppearance.POLICY_AUTO
                        : !signal && syncsMainMap(appearance, m)) fl |= FLAG_SYNC_MAIN_MAP;
                File dir = DanpungClimate.dir;
                String path = dir == null ? "" : dir.getPath();
                Sink out = sink;
                long now = VehicleState.monoMs();
                boolean sample;
                int raw;
                synchronized (LOCK) {
                    if (observed != policyRevision) continue;
                    sample = bound && (lastNightMs < 0L || now < lastNightMs || now - lastNightMs >= NIGHT_READ_MS);
                    raw = carNight;
                }
                // Do not hold LOCK across VideoSetup, cluster or theme service calls.
                if (sample) {
                    int n = night.read();
                    raw = n == 0 || n == 1 ? n : -1;
                }
                int projected = test >= 0 ? test : bound ? CpAppearance.autoNight(raw, appearance, m, signal) : raw;
                synchronized (LOCK) {
                    if (observed != policyRevision) continue;
                    policyRevision++;
                    lastMode = m;
                    CpAppearance.sessionMode(bound ? m : S0, bound ? mapDiag : CpAppearance.MAP_DIAG_D);
                    if (!bound) {
                        // ctx == NULL: the native side is stock S0 already. A later binding gets the policy anew.
                        if (lastFrame != null) Arrays.fill(lastFrame, (byte) 0);
                        lastFrame = null;
                        return;
                    }
                    if (sample) {
                        lastNightMs = now;
                        carNight = raw;
                    }
                    byte[] frame = encode(m, appearance, benchCode, mapDiag, projected, caps, DanpungClimate.screenWidthPx, fl,
                            0, 0, event, event == EVENT_PHONE_PREF ? pref : PREF_NONE, path);
                    if (frame == null) return;
                    if (event == EVENT_POLICY && lastFrame != null && Arrays.equals(frame, lastFrame)) return;
                    // Every successful event also replaces the native DCP2 policy. Cache that policy with
                    // only the one-shot event fields normalized, leaving the transmitted bytes intact.
                    byte[] policy = frame;
                    if (event != EVENT_POLICY) {
                        policy = frame.clone();
                        policy[20] = EVENT_POLICY;
                        policy[21] = PREF_NONE;
                    }
                    if (out.sync(frame) < 0) return;
                    syncs++;
                    if (lastFrame != null) Arrays.fill(lastFrame, (byte) 0);
                    lastFrame = policy;
                    break;
                }
            }
            // A new policy (forced light/dark, car night): wake the 7135 sender instead of waiting for the phone.
            if (!CpAppearance.usesNightSignal()) DCarPlayBridge.uiSyncKick();
        } catch (Throwable unavailable) {
            // 정책 동기화 실패는 CarPlay를 막지 않는다. 네이티브는 마지막 정책(없으면 S0)을 유지한다.
        }
    }

    /** 관리 앱이 원자 교체한 v1:십진수 LF 레코드. 유효한 0은 모두 숨김이다. */
    private static int layoutSelection(File climateFlag) {
        if (climateFlag == null || climateFlag.getParentFile() == null) return CpClimateCatalog.DEFAULT;
        File file = new File(climateFlag.getParentFile(), "cpcc.layout");
        try {
            long size = file.length();
            if (size < 5 || size > 11 || !file.isFile()
                    || !file.getCanonicalFile().equals(file.getAbsoluteFile())) return CpClimateCatalog.DEFAULT;
            byte[] row = new byte[(int) size];
            DataInputStream in = new DataInputStream(new FileInputStream(file));
            try {
                in.readFully(row);
                if (in.read() != -1) return CpClimateCatalog.DEFAULT;
            } finally {
                in.close();
            }
            if (row[0] != 'v' || row[1] != '1' || row[2] != ':' || row[row.length - 1] != '\n'
                    || (row[3] == '0' && row.length != 5)) return CpClimateCatalog.DEFAULT;
            int mask = 0;
            for (int i = 3; i < row.length - 1; i++) {
                if (row[i] < '0' || row[i] > '9') return CpClimateCatalog.DEFAULT;
                mask = 10 * mask + row[i] - '0';
            }
            return mask <= CpClimateCatalog.ALL ? mask : CpClimateCatalog.DEFAULT;
        } catch (IOException unavailable) {
            return CpClimateCatalog.DEFAULT;
        } catch (SecurityException unavailable) {
            return CpClimateCatalog.DEFAULT;
        }
    }

    static int selectedCaps(File climateFlag, int packed) {
        if (packed < 0) return -1;
        int available = CpClimateCatalog.BASE | (packed & CpClimateCatalog.EQUIPMENT);
        int steps = packed & (CpClimateCatalog.STEPS_MASK << 22);
        int selected = layoutSelection(climateFlag) & available;
        int range = (selected & CpClimateCatalog.TEMPERATURE_GROUPS) == 0
                ? 0 : packed & CpClimateCatalog.TEMPERATURE_MASK;
        return steps | selected | range;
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
        }
    }

    /** VideoSetup Binder에서 직접 읽는다(서비스가 없으면 -1). DanpungTheme 작업자와 같은 판정. */
    static int vehicleNight() {
        try {
            String name = (String) Class.forName("com.hkmc.Service").getField("VIDEOSETUP_SERVICE").get(null);
            Object binder = Class.forName("android.os.ServiceManager").getMethod("getService", String.class)
                    .invoke(null, name);
            if (binder == null) return -1;
            Class<?> api = Class.forName("com.hkmc.setup.IVideoSetupService");
            Object service = Class.forName("com.hkmc.setup.IVideoSetupService$Stub")
                    .getMethod("asInterface", Class.forName("android.os.IBinder")).invoke(null, binder);
            int dim = ((Integer) api.getMethod("getDim").invoke(service)).intValue();
            if (dim == 1 || dim == 2) return dim - 1;
            if (dim != 0 && dim != 3) return -1;
            // VideoSetup reports true for its day state. This is not the headlight switch.
            return DAY_NIGHT[Boolean.TRUE.equals(api.getMethod("getIlluminateStatus").invoke(service)) ? 1 : 0];
        } catch (Exception unavailable) {
            return -1;
        } catch (LinkageError unavailable) {
            return -1;
        }
    }

    /** FLAG_SYNC_MAIN_MAP: pinned light/dark in any mode, and auto/light/dark in S1/S2 (with SETTING_USER=1). */
    static boolean syncsMainMap(int appearance, int mode) {
        if (appearance == CpAppearance.POLICY_LIGHT || appearance == CpAppearance.POLICY_DARK) return true;
        if (appearance == CpAppearance.POLICY_AUTO && CpAppearance.managesAuto(mode)) return true;
        return false;
    }

    static void resetForTest() {
        CpAppearance.sessionMode(S0);
        synchronized (LOCK) {
            policyRevision++;
            lastFrame = null;
            lastMode = S0;
            lastNightMs = -1L;
            carNight = -1;
            pinnedKeyMask = -1;
            keyMaskPinned = false;
            syncs = 0;
        }
        sink = NATIVE;
        night = VEHICLE;
    }

    /** UiSync(kr-cptheme)와 같은 phone_ui_pref 값. 이 패키지의 공조 쪽에서 테마 클래스를 참조하지 않는다. */
    static final class UiSyncPrefs {
        static final int OTHER = 9, MALFORMED = 99;
        private UiSyncPrefs() { }
    }
}
