// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.cpc;

import kr.danpung.test.RuntimeFixture;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** S0/S1/S2 결정표, 4차종(캐스퍼 포함) 설정 조합, DCP2 바이트 배치, DiPlay 표시/음량/차량 속성 5종, 정책 중복 억제·이벤트, S1 가드. */
public final class CarPlayPolicyTest {
    /** Retired in 0.9.7-r4 (DCore clears it); kept only to prove stale values no longer gate telemetry. */
    static final String RETIRED_VEHICLE = "persist.danpung.cp.vehicle";
    private static int assertions;

    private static void check(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
        assertions++;
    }

    private static void prop(String key, String value) {
        android.os.SystemProperties.set(key, value);
    }

    static final class Capture implements CarPlayPolicy.Sink {
        // Fixture for the Java frame writer. Android property conversion and malformed
        // onebin inputs are tested directly in d-carplay::policy::panel_tests.
        private int code(String property, String... values) {
            String raw = DanpungClimate.prop(property);
            return raw == null ? 0 : Math.max(0, Arrays.asList(values).indexOf(raw.trim()));
        }
        public int displayFlags() {
            int ax = "/system/onebin/ax1_kr".equals(DanpungClimate.prop("ro.mobis.targetdir")) ? 1 : 0;
            return ax | (code(CarPlayPolicy.PROP_SCALE, "100","85","92","108","115") << 6)
                    | (code(CarPlayPolicy.PROP_DOCK, "auto","bottom","left") << 9)
                    | (code(CarPlayPolicy.PROP_FPS, "60","30") << 11)
                    | (code(CarPlayPolicy.PROP_NAV_DB, "0","3","6","9","12") << 12);
        }
        final List<byte[]> frames = new ArrayList<byte[]>();
        Runnable accepted;
        public int sync(byte[] frame) {
            frames.add(frame.clone());
            Runnable nested=accepted;
            accepted=null;
            if (nested!=null) nested.run();
            return 0;
        }
        byte[] last() { return frames.get(frames.size() - 1); }
    }

    static int u16(byte[] b, int at) { return (b[at] & 255) | (b[at + 1] & 255) << 8; }
    static int s32(byte[] b, int at) {
        return (b[at] & 255) | (b[at + 1] & 255) << 8 | (b[at + 2] & 255) << 16 | b[at + 3] << 24;
    }

    static void modeTable() {
        check(CarPlayPolicy.mode(false, true, true, false, false) == CarPlayPolicy.S0, "unbound (DCarPlay.off/fuse) is S0");
        check(CarPlayPolicy.mode(true, false, true, false, false) == CarPlayPolicy.S0, "cp_climate=off is S0");
        check(CarPlayPolicy.mode(true, false, false, false, false) == CarPlayPolicy.S0, "both off is S0");
        check(CarPlayPolicy.mode(true, true, false, false, false) == CarPlayPolicy.S1, "climate only is S1");
        check(CarPlayPolicy.mode(true, true, true, false, false) == CarPlayPolicy.S2, "climate and theme is S2");
        check(CarPlayPolicy.mode(true, true, true, false, true) == CarPlayPolicy.S1, "S2 guard falls back to S1");
        check(CarPlayPolicy.mode(true, true, true, true, false) == CarPlayPolicy.S0, "S1 guard falls back to S0");
        check(CarPlayPolicy.mode(true, true, false, true, true) == CarPlayPolicy.S0, "both guards are S0");
    }

    static void encodeBytes() throws Exception {
        String dir = "/data/data/com.daudio.app.dipo/files";
        byte[] f = CarPlayPolicy.encode(2, 1, 1, 0x00ABCDEF, 1920, CarPlayPolicy.FLAG_CLIMATE | CarPlayPolicy.FLAG_THEME,
                0, 0, 0, -1, dir);
        byte[] head = {
            0x32, 0x50, 0x43, 0x44, 2, 2, 1, 1,
            (byte) 0xEF, (byte) 0xCD, (byte) 0xAB, 0x00, (byte) 0x80, 0x07, 0x06, 0x00,
            0x00, 0x00, 0x00, 0x00, 0x00, (byte) 0xFF, 0x24, 0x00,
        };
        check(f != null && f.length == 24 + 36, "24 B header + 36 B filesDir");
        check(Arrays.equals(Arrays.copyOf(f, 24), head), "DCP2 header bytes " + Arrays.toString(Arrays.copyOf(f, 24)));
        check(new String(f, 24, 36, "UTF-8").equals(dir), "filesDir bytes");
        check(s32(f, 0) == 0x44435032 && CarPlayPolicy.MAGIC == 0x44435032, "magic is the LE int 0x44435032");

        byte[] g = CarPlayPolicy.encode(0, 0, -1, -1, 70000, 63, 155, 87, 2, 99, "");
        check(g.length == 24 && g[7] == -1 && s32(g, 8) == -1 && u16(g, 12) == 65535 && u16(g, 14) == 63
                && u16(g, 16) == 155 && u16(g, 18) == 87 && g[20] == 2 && g[21] == 99 && u16(g, 22) == 0,
                "unknown night, climate not ready, clamped width, all flags, mm, event 2, pref 99, empty dir");
        StringBuilder max = new StringBuilder();
        while (max.length() < 480) max.append('a');
        check(CarPlayPolicy.encode(1, 0, 0, 0, 0, 0, 0, 0, 0, -1, max.toString()).length == 504, "480 B filesDir fits 504 B");
        check(CarPlayPolicy.encode(1, 0, 0, 0, 0, 0, 0, 0, 0, -1, max + "a") == null, "481 B filesDir refused");
        check(CarPlayPolicy.encode(1, 0, 0, 0, 0, 0, 0, 0, 0, -1, "가").length == 27, "UTF-8 length counts bytes");

        // Valid extended flags: scale 0..4 (bits 6..8), dock 0..2 (bits 9..10), fps 0..1 (bit 11),
        // nav_db 0..4 (bits 12..14), FLAG_SYNC_MAIN_MAP (0x8000).
        for (int scale = 0; scale <= 4; scale++) {
            for (int dock = 0; dock <= 2; dock++) {
                for (int fps = 0; fps <= 1; fps++) {
                    for (int navDb = 0; navDb <= 4; navDb++) {
                        int fl = CarPlayPolicy.FLAGS_ALL
                                | (scale << CarPlayPolicy.SCALE_SHIFT)
                                | (dock << CarPlayPolicy.DOCK_SHIFT)
                                | (fps << CarPlayPolicy.FPS_SHIFT)
                                | (navDb << CarPlayPolicy.NAV_DB_SHIFT)
                                | CarPlayPolicy.FLAG_SYNC_MAIN_MAP;
                        byte[] ok = CarPlayPolicy.encode(0, 0, 0, -1, 1920, fl, 0, 0, 0, -1, "");
                        check(ok != null && u16(ok, 14) == fl, "valid flags accepted " + fl);
                    }
                }
            }
        }

        int[][] bad = {
            {3, 0, 0, 0, 0, 0, 0, 0, 0, -1}, {-1, 0, 0, 0, 0, 0, 0, 0, 0, -1}, {0, 3, 0, 0, 0, 0, 0, 0, 0, -1},
            {0, 0, 2, 0, 0, 0, 0, 0, 0, -1}, {0, 0, -2, 0, 0, 0, 0, 0, 0, -1}, {0, 0, 0, -2, 0, 0, 0, 0, 0, -1},
            {0, 0, 0, 0, 0, 5 << 6, 0, 0, 0, -1}, {0, 0, 0, 0, 0, 7 << 6, 0, 0, 0, -1},
            {0, 0, 0, 0, 0, 3 << 9, 0, 0, 0, -1},
            {0, 0, 0, 0, 0, 5 << 12, 0, 0, 0, -1}, {0, 0, 0, 0, 0, 7 << 12, 0, 0, 0, -1},
            {0, 0, 0, 0, 0, 0x10000, 0, 0, 0, -1}, {0, 0, 0, 0, 0, -1, 0, 0, 0, -1},
            {0, 0, 0, 0, 0, 0, 65536, 0, 0, -1}, {0, 0, 0, 0, 0, 0, 0, -1, 0, -1},
            {0, 0, 0, 0, 0, 0, 0, 0, 3, -1}, {0, 0, 0, 0, 0, 0, 0, 0, 0, 3}, {0, 0, 0, 0, 0, 0, 0, 0, 0, -2},
        };
        for (int[] v : bad)
            check(CarPlayPolicy.encode(v[0], v[1], v[2], v[3], v[4], v[5], v[6], v[7], v[8], v[9], "") == null,
                    "domain refused " + Arrays.toString(v));
        for (int pref : new int[] {-1, 0, 1, 2, 9, 99})
            check(CarPlayPolicy.encode(0, 0, 0, 0, 0, 0, 0, 0, 2, pref, "")[21] == (byte) pref, "pref " + pref);
        // P0: DCP2 byte-6 bench wire override (bits 2..3: 0 none, 1..3 -> wire 0..2).
        check(CpAppearance.benchOverrideCode(null) == 0 && CpAppearance.benchOverrideCode("") == 0
                && CpAppearance.benchOverrideCode("3") == 0 && CpAppearance.benchOverrideCode(" 0") == 0
                && CpAppearance.benchOverrideCode("0") == 1 && CpAppearance.benchOverrideCode("1") == 2
                && CpAppearance.benchOverrideCode("2") == 3, "benchOverrideCode mapping");
        for (int pol = 0; pol <= 2; pol++) {
            for (int bc = 0; bc <= 3; bc++) {
                byte[] b = CarPlayPolicy.encode(2, pol, bc, 0, -1, 1920, 0, 0, 0, 0, -1, "");
                check(b != null && (b[6] & 0xff) == (pol | (bc << CarPlayPolicy.BENCH_WIRE_SHIFT)),
                        "byte 6 policy+bench " + pol + "/" + bc);
            }
        }
        check(CarPlayPolicy.encode(2, 0, -1, 0, -1, 1920, 0, 0, 0, 0, -1, "") == null
                && CarPlayPolicy.encode(2, 0, 4, 0, -1, 1920, 0, 0, 0, 0, -1, "") == null,
                "out-of-range benchOverrideCode refused");
    }

    static void signalOnly(File climate, File theme, File dir) {
        RuntimeFixture.resetPolicy();
        Capture sink = new Capture();
        CarPlayPolicy.syncOwner(1);
        CarPlayPolicy.sink = sink;
        CarPlayPolicy.night = new CarPlayPolicy.Night() { public int read() { return 1; } };
        DanpungClimate.activeClimateFlag = climate;
        DanpungClimate.activeThemeFlag = theme;
        DanpungClimate.dir = dir;
        prop("ro.build.product", "NEEV.KOR.0000.V040.001.261103");
        prop("ro.mobis.targetdir", "neev_kr");
        try {
            check(CpAppearance.mapDiagCode("") == 6 && CpAppearance.mapDiagCode("unknown") == 6,
                    "NEEV V040 chooses the center profile by default");
            check(CarPlayPolicy.encode(0, 0, 0, 7, -1, -1, 1920, 0, 0, 0, 0, -1, "") == null,
                    "profile 7 is reserved");
            long kicks = kr.danpung.dnative.DCarPlayBridge.uiSyncKickCount();
            String[] options = {"auto", "light", "dark"};
            for (int mode = 0; mode <= 2; mode++) {
                prop(DanpungClimate.PROP_ON, mode == 0 ? "0" : "1");
                prop(DanpungClimate.PROP_THEME, mode == 2 ? "1" : "0");
                for (int policy : new int[]{0, 1, 2, 0}) {
                    prop(CpAppearance.PROP, options[policy]);
                    CarPlayPolicy.refresh();
                    byte[] f = sink.last();
                    check(f[5] == mode && f[6] == (0x60 | policy) && f[7] == 1
                            && ((u16(f, 14) & CarPlayPolicy.FLAG_SYNC_MAIN_MAP) != 0) == (policy != 0),
                            "center frame " + mode + "/" + policy);
                    int[] owner = CpAppearance.resolve(1, options[policy], "");
                    check(CpAppearance.managesAuto() && owner[0] == policy && owner[1] == (policy == 1 ? 0 : 1)
                            && owner[2] == CpAppearance.SETTING_USER && owner[3] == -1, "center owner");
                    for (int phase = 0; phase <= 1; phase++) {
                        prop("sys.danpung.lighttest", Long.toString(android.os.SystemClock.elapsedRealtime()
                                - 10000L * phase));
                        CarPlayPolicy.refreshAppearance();
                        byte[] timed = sink.last();
                        check(timed[6] == (0x61 + phase) && timed[7] == phase
                                && (u16(timed, 14) & CarPlayPolicy.FLAG_SYNC_MAIN_MAP) != 0, "timed policy");
                        check(CpAppearance.recordPolicy(phase, 1, options[policy], "") == phase + 1
                                && CpAppearance.recordPolicy(phase, 2, options[policy], "") == -1
                                && CpAppearance.recordPolicy(phase, 0, options[policy], "") == -1
                                && CpAppearance.recordPolicy(1 - phase, 1, options[policy], "") == -1,
                                "writer rejects stale phase and setting");
                        for (int raw = -1; raw <= 1; raw++) {
                            int[] r = CpAppearance.resolve(raw, options[policy], "");
                            check(r[0] == phase + 1 && r[1] == phase && r[2] == 1 && r[3] == phase,
                                    "center phase overrides even forced day or night");
                        }
                    }
                    prop("sys.danpung.lighttest", "");
                    CarPlayPolicy.refresh();
                    check(Arrays.equals(f, sink.last()), "restore complete pre-test frame");
                }
            }
            check(kr.danpung.dnative.DCarPlayBridge.uiSyncKickCount() == kicks, "no center DDP");
            prop(CpAppearance.MAP_DIAG_PROP, "signal");
            for (int mode = 0; mode <= 2; mode++) {
                prop(DanpungClimate.PROP_ON, mode == 0 ? "0" : "1");
                prop(DanpungClimate.PROP_THEME, mode == 2 ? "1" : "0");
                for (int policy = 0; policy <= 2; policy++) {
                    prop(CpAppearance.PROP, options[policy]);
                    CarPlayPolicy.refresh();
                    byte[] f = sink.last();
                    check(f[5] == mode && f[6] == (0x50 | policy) && f[7] == 1
                            && (u16(f, 14) & CarPlayPolicy.FLAG_SYNC_MAIN_MAP) == 0,
                            "day/night only frame " + mode + "/" + policy);
                    check(CpAppearance.signalOnly() && CpAppearance.managesAuto()
                            && CpAppearance.currentSessionMode() == mode
                            && CpAppearance.resolve(1, options[policy], "")[1] == (policy == 1 ? 0 : 1),
                            "owner retains the day/night source " + mode + "/" + policy);
                    for (int phase = 0; phase <= 1; phase++) {
                        prop("sys.danpung.lighttest", Long.toString(android.os.SystemClock.elapsedRealtime()
                                - 10000L * phase));
                        CarPlayPolicy.refresh();
                        check(sink.last()[6] == 0x50 && sink.last()[7] == phase
                                && (u16(sink.last(), 14) & CarPlayPolicy.FLAG_SYNC_MAIN_MAP) == 0,
                                "test phase overrides even fixed day/night " + mode + "/" + policy + "/" + phase);
                        for (int raw = -1; raw <= 1; raw++) {
                            int[] r = CpAppearance.resolve(raw, options[policy], "");
                            check(r[0] == 0 && r[1] == phase && r[3] == phase, "test overrides raw " + raw);
                        }
                    }
                    prop("sys.danpung.lighttest", "");
                    CarPlayPolicy.refresh();
                    check(sink.last()[6] == (0x50 | policy) && sink.last()[7] == 1,
                            "stopping the test restores the saved policy and genuine car source");
                }
            }
            CarPlayPolicy.lane3Opened(1);
            CarPlayPolicy.phonePreference(2,1);
            check(sink.last()[6] == 0x52 && sink.last()[21] == 2
                    && kr.danpung.dnative.DCarPlayBridge.uiSyncKickCount() == kicks,
                    "cluster events do not kick an active sender in profile 5");
            String[] profiles = {"d", "r", "m0", "m2", "da"};
            for (int i = 0; i < profiles.length; i++) {
                prop(CpAppearance.MAP_DIAG_PROP, profiles[i]);
                CarPlayPolicy.refresh();
                check(sink.last()[6] == ((i << 4) | 2) && !CpAppearance.signalOnly()
                        && (u16(sink.last(), 14) & CarPlayPolicy.FLAG_SYNC_MAIN_MAP) != 0,
                        "explicit comparison profile " + i);
            }
            prop(CpAppearance.MAP_DIAG_PROP, "");
            prop(CpAppearance.OVERRIDE_PROP, "0");
            CarPlayPolicy.refresh();
            check(sink.last()[6] == 6 && !CpAppearance.signalOnly(), "explicit legacy bench wire override");
            prop(CpAppearance.OVERRIDE_PROP, "");
            prop("ro.mobis.targetdir", "ax1_kr");
            CarPlayPolicy.refresh();
            check(sink.last()[6] == 2 && !CpAppearance.signalOnly(), "conflicting vehicle retains old selector");
            prop("ro.mobis.targetdir", "neev_kr");
            CarPlayPolicy.refresh();
            DanpungClimate.carplayOverride = 0;
            CarPlayPolicy.refresh();
            check(!CpAppearance.signalOnly() && !CpAppearance.managesAuto(), "unbound reset");
        } finally {
            DanpungClimate.carplayOverride = 1;
            prop("ro.build.product", "");
            prop("ro.mobis.targetdir", "");
            prop("sys.danpung.lighttest", "");
            prop(CpAppearance.MAP_DIAG_PROP, "");
            prop(CpAppearance.OVERRIDE_PROP, "");
            prop(CpAppearance.PROP, "");
            RuntimeFixture.resetPolicy();
        }
    }

    static void models(File climate, File theme) {
        DanpungClimate.activeClimateFlag = climate;
        DanpungClimate.activeThemeFlag = theme;
        for (String model : new String[] {"neev_kr", "ax1_kr", "nx4_kr", "ceev_kr", "cvev_kr"}) {
            prop("ro.mobis.targetdir", "/system/onebin/" + model);
            prop("ro.mobis.onebindir", "/system/onebin/" + model + "/");
            for (int width : new int[] {800, 1280, 1920}) {
                DanpungClimate.screenWidthPx = width;
                DanpungClimate.projectionWidthPx = width;
                prop(DanpungClimate.PROP_ON, "0");
                prop(DanpungClimate.PROP_THEME, "1");
                check(DanpungClimate.mode() == CarPlayPolicy.S0 && !DanpungClimate.controlsOn() && !DanpungClimate.themeOn(),
                        model + "@" + width + " cp_climate=off: S0");
                prop(DanpungClimate.PROP_ON, "1");
                prop(DanpungClimate.PROP_THEME, "0");
                boolean wide = width == 1920;
                check(DanpungClimate.mode() == (wide ? CarPlayPolicy.S1 : CarPlayPolicy.S0)
                        && DanpungClimate.controlsOn() == wide && !DanpungClimate.themeOn(),
                        model + "@" + width + " S1 requires the full wide display");
                prop(DanpungClimate.PROP_THEME, "1");
                check(DanpungClimate.mode() == (wide ? CarPlayPolicy.S2 : CarPlayPolicy.S0)
                        && DanpungClimate.controlsOn() == wide && DanpungClimate.themeOn() == wide
                        && DanpungClimate.pairRequested(climate, theme) == wide, model + "@" + width + " S2 requires wide");
            }
        }
        prop("ro.mobis.targetdir", "/system/onebin/ax1_kr");
        prop("ro.mobis.onebindir", "/system/onebin/nx4_kr");
        prop("ro.mobis.onebindir", "");
        DanpungClimate.carplayOverride = 0;
        check(DanpungClimate.mode() == CarPlayPolicy.S0 && !DanpungClimate.controlsOn() && !DanpungClimate.themeOn()
                && !DanpungClimate.pairRequested(climate, theme), "unbound CarPlay rail: S0 for every switch");
        DanpungClimate.carplayOverride = 1;
        prop(DanpungClimate.PROP_THEME_GUARD, "1");
        check(DanpungClimate.mode() == CarPlayPolicy.S1 && DanpungClimate.controlsOn() && !DanpungClimate.themeOn(),
                "theme guard keeps CarPlay climate (S2 -> S1)");
        prop(DanpungClimate.PROP_THEME_GUARD, "");
    }

    static void refreshAndEvents(File climate, File theme, File dir) throws Exception {
        Capture sink = new Capture();
        final int[] night = {1};
        final long[] clock = {100000L};
        VehicleState.Clock savedClock = VehicleState.clock;
        VehicleState.clock = new VehicleState.Clock() { public long nowMs() { return clock[0]; } };
        try {
            refreshAndEvents(climate, theme, dir, sink, night, clock);
        } finally {
            VehicleState.clock = savedClock;
            prop(CpAppearance.PROP, "");
            prop(CpAppearance.OVERRIDE_PROP, "");
        }
    }

    static void refreshAndEvents(File climate, File theme, File dir, Capture sink, int[] night, long[] clock) throws Exception {
        RuntimeFixture.resetPolicy();
        CarPlayPolicy.syncOwner(1);
        CarPlayPolicy.sink = sink;
        CarPlayPolicy.night = new CarPlayPolicy.Night() { public int read() { return night[0]; } };
        DanpungClimate.activeClimateFlag = climate;
        DanpungClimate.activeThemeFlag = theme;
        DanpungClimate.dir = dir;
        DanpungClimate.screenWidthPx = 1920;
        DanpungClimate.projectionWidthPx = 1920;
        DanpungClimate.readyMarked = false;
        DanpungClimate.capsPublished = -1;
        prop("ro.mobis.targetdir", "/system/onebin/neev_kr");
        prop(DanpungClimate.PROP_ON, "1");
        prop(DanpungClimate.PROP_THEME, "1");
        prop(CpAppearance.PROP, "");

        CarPlayPolicy.refresh();
        check(sink.frames.size() == 1, "first policy frame");
        byte[] f = sink.last();
        check(f[5] == 2 && f[6] == 0 && f[7] == 1 && s32(f, 8) == -1 && u16(f, 12) == 1920
                && u16(f, 14) == (6 | CarPlayPolicy.FLAG_SYNC_MAIN_MAP) && f[20] == 0 && f[21] == -1,
                "S2, auto (follows the car: FLAG_SYNC_MAIN_MAP), night, climate not ready, 1920, climate|theme, event 0");
        check(CpAppearance.settingForPolicy(CpAppearance.POLICY_AUTO, "") == CpAppearance.SETTING_USER,
                "auto in a sent S2 session resolves SETTING_USER (1)");
        check(new String(f, 24, u16(f, 22)).equals(dir.getPath()), "filesDir carried");
        CarPlayPolicy.refresh();
        check(sink.frames.size() == 1, "an unchanged policy is not sent again");

        DanpungClimate.readyMarked = true;
        DanpungClimate.capsPublished = (7 << 22) | CpClimateCatalog.ALL;
        CarPlayPolicy.refresh();
        check(sink.frames.size() == 2 && s32(sink.last(), 8) == ((7 << 22) | CpClimateCatalog.DEFAULT),
                "ready equipment filtered by the manager default; step bits retained");
        prop(CpAppearance.PROP, "dark");
        CarPlayPolicy.refresh();
        check(sink.frames.size() == 3 && sink.last()[6] == 2
                && u16(sink.last(), 14) == (6 | CarPlayPolicy.FLAG_SYNC_MAIN_MAP),
                "cp_appearance=dark sets FLAG_SYNC_MAIN_MAP (0x8000)");

        // P0: toggling sys.danpung.cpappear.set emits distinct DCP2 byte 6 so native WireSource drops stale bench 0.
        prop(CpAppearance.PROP, "auto");
        prop(CpAppearance.OVERRIDE_PROP, "0");
        CarPlayPolicy.refresh();
        check(sink.last()[6] == (CpAppearance.POLICY_AUTO | (1 << CarPlayPolicy.BENCH_WIRE_SHIFT)),
                "bench override 0 encoded in DCP2 byte 6");
        prop(CpAppearance.OVERRIDE_PROP, "");
        CarPlayPolicy.refresh();
        check(sink.last()[6] == CpAppearance.POLICY_AUTO,
                "clearing bench override emits DCP2 byte 6 with bench=0");
        prop(CpAppearance.PROP, "dark");
        CarPlayPolicy.refresh();
        int afterDark = sink.frames.size();

        CarPlayPolicy.lane3Opened(1);
        check(sink.frames.size() == afterDark + 1 && sink.last()[20] == 1 && sink.last()[21] == -1, "lane 3 opened always sent");
        CarPlayPolicy.phonePreference(1,1);
        check(sink.frames.size() == afterDark + 2 && sink.last()[20] == 2 && sink.last()[21] == 1, "0x13 preference 1");
        CarPlayPolicy.phonePreference(7,1);
        check(sink.last()[21] == 99, "an out-of-domain preference is malformed (99)");
        CarPlayPolicy.refresh();
        check(sink.frames.size() == afterDark + 3, "events do not reset the policy dedup");
        for (int event : new int[] {CarPlayPolicy.EVENT_LANE3_OPENED, CarPlayPolicy.EVENT_PHONE_PREF}) {
            eventPolicyOrder(climate, sink, event);
            int start=sink.frames.size();
            CarPlayPolicy.syncOwner(2);
            sendEvent(event);
            check(sink.frames.size()==start, "no delivery from replaced UI connection " + event);
            CarPlayPolicy.syncOwner(0);
            sendEvent(event);
            check(sink.frames.size()==start, "no delivery from retired UI connection " + event);
            CarPlayPolicy.syncOwner(1);
            sendEvent(event);
            check(sink.frames.size()==start+1, "current connection retains its event " + event);
        }

        prop(DanpungClimate.PROP_THEME_GUARD, "1");
        CarPlayPolicy.refresh();
        check(sink.last()[5] == 1 && (u16(sink.last(), 14) & CarPlayPolicy.FLAG_CPTHEME_GUARDED) != 0, "S2 guard -> S1");
        prop(DanpungClimate.PROP_THEME_GUARD, "");
        prop(DanpungClimate.PROP_STD_GUARD, "1");
        CarPlayPolicy.refresh();
        check(sink.last()[5] == 0 && s32(sink.last(), 8) == -1
                && (u16(sink.last(), 14) & CarPlayPolicy.FLAG_CPSTD_GUARDED) != 0, "S1 guard -> S0, no caps");
        prop(DanpungClimate.PROP_STD_GUARD, "");

        int before = sink.frames.size();
        DanpungClimate.carplayOverride = 0;
        CarPlayPolicy.refresh();
        CarPlayPolicy.lane3Opened(1);
        CarPlayPolicy.phonePreference(2,1);
        check(sink.frames.size() == before && CarPlayPolicy.currentMode() == CarPlayPolicy.S0, "unbound: no JNI, S0");
        DanpungClimate.carplayOverride = 1;
        CarPlayPolicy.refresh();
        check(sink.frames.size() == before + 1 && sink.last()[5] == 2, "rebinding re-sends the policy");

        night[0] = 0;
        clock[0] += 999L;
        CarPlayPolicy.refresh();
        check(sink.frames.size() == before + 1, "night is read at most once a second");
        clock[0] += 1L;
        CarPlayPolicy.refresh();
        check(sink.frames.size() == before + 2 && sink.last()[7] == 0, "day after the next read");

        CarPlayPolicy.sessionEnded();
        int first = CpClimateCatalog.DEFAULT & (CpClimateCatalog.BASE | (1 << 4));
        DanpungClimate.capsPublished = CpClimateCatalog.BASE | (1 << 4);
        check(CarPlayPolicy.keyMask() == first, "the first lane pins the selected, available groups");
        DanpungClimate.capsPublished = CpClimateCatalog.BASE | (1 << 6);
        check(CarPlayPolicy.keyMask() == first, "the second lane of the session reuses it");
        CarPlayPolicy.sessionEnded();
        DanpungClimate.readyMarked = false;
        check(CarPlayPolicy.keyMask() == (CpClimateCatalog.DEFAULT | (127 << 22)), "no ready caps: the r1 default");
        CarPlayPolicy.sessionEnded();
        prop(CpAppearance.PROP,"light");
        sink.accepted=new Runnable() {
            public void run() {
                prop(CpAppearance.PROP,"dark");
                CarPlayPolicy.refresh();
            }
        };
        CarPlayPolicy.forget();
        CarPlayPolicy.refresh();
        int afterNested=sink.frames.size();
        check(sink.last()[6]==CpAppearance.POLICY_DARK, "nested dark reached sink");
        prop(CpAppearance.PROP,"light");
        CarPlayPolicy.refresh();
        check(sink.frames.size()==afterNested+1 && sink.last()[6]==CpAppearance.POLICY_LIGHT,
                "stale outer write cannot hide next light after nested dark");

        prop(CpAppearance.PROP,"auto");
        CarPlayPolicy.forget();
        final java.util.List<String> stale=new java.util.ArrayList<String>();
        int count=sink.frames.size();
        CarPlayPolicy.night = new CarPlayPolicy.Night() {
            public int read() { DanpungClimate.carplayOverride=0; return 0; }
        };
        CarPlayPolicy.refresh();
        if(sink.frames.size()!=count || CarPlayPolicy.currentMode()!=CarPlayPolicy.S0)stale.add("published during disconnect");
        CarPlayPolicy.refresh();
        CarPlayPolicy.night = new CarPlayPolicy.Night() { public int read() { return 1; } };
        DanpungClimate.carplayOverride=1;
        CarPlayPolicy.refresh();
        if(sink.last()[7]!=1)stale.add("preceding session night crossed rebind");
        CarPlayPolicy.sessionEnded();
        CarPlayPolicy.night = new CarPlayPolicy.Night() { public int read() { return 0; } };
        CarPlayPolicy.refresh();
        if(sink.last()[7]!=0)stale.add("next connection reused previous illumination");
        check(stale.isEmpty(),"ownership at night read "+stale);
        RuntimeFixture.resetPolicy();
    }

    private static void sendEvent(int event) {
        if (event == CarPlayPolicy.EVENT_LANE3_OPENED) CarPlayPolicy.lane3Opened(1);
        else CarPlayPolicy.phonePreference(2,1);
    }

    /** A 7135 event carries the entire policy. Neither an A-B-A change nor a delayed read may restore stale B. */
    private static void eventPolicyOrder(File climate, Capture sink, final int event) throws Exception {
        prop(CpAppearance.PROP, "light");
        CarPlayPolicy.refresh();
        prop(CpAppearance.PROP, "dark");
        sendEvent(event);
        check(sink.last()[20] == event && sink.last()[6] == CpAppearance.POLICY_DARK, "event carries dark " + event);
        int before = sink.frames.size();
        prop(CpAppearance.PROP, "light");
        CarPlayPolicy.refresh();
        CarPlayPolicy.refresh();
        check(sink.frames.size() == before + 1 && sink.last()[6] == CpAppearance.POLICY_LIGHT,
                "light restored exactly once after dark event " + event);

        // Pause only the event thread's layout lookup after it sampled light. The regular writer must stay free.
        final CountDownLatch sampled = new CountDownLatch(1), resume = new CountDownLatch(1);
        final Thread delayed = new Thread(new Runnable() {
            public void run() { sendEvent(event); }
        });
        delayed.setDaemon(true);
        DanpungClimate.activeClimateFlag = new File(climate.getPath()) {
            @Override public File getParentFile() {
                if (Thread.currentThread() == delayed && sampled.getCount() != 0) {
                    sampled.countDown();
                    try {
                        if (!resume.await(5, TimeUnit.SECONDS)) throw new AssertionError("policy lock held over file I/O");
                    } catch (InterruptedException e) { throw new AssertionError(e); }
                }
                return super.getParentFile();
            }
        };
        try {
            delayed.start();
            check(sampled.await(5, TimeUnit.SECONDS), "event sampled light " + event);
            prop(CpAppearance.PROP, "dark");
            CarPlayPolicy.refresh();
            check(sink.last()[6] == CpAppearance.POLICY_DARK && sink.last()[20] == 0, "newer dark policy " + event);
        } finally {
            resume.countDown();
            delayed.join(5000);
            DanpungClimate.activeClimateFlag = climate;
        }
        check(!delayed.isAlive() && sink.last()[20] == event && sink.last()[6] == CpAppearance.POLICY_DARK,
                "late event retains current dark policy " + event);
        before = sink.frames.size();
        CarPlayPolicy.refresh();
        check(sink.frames.size() == before, "unchanged policy after racing event " + event);
        DanpungClimate.activeClimateFlag=new File(climate.getPath()) {
            @Override public File getParentFile() {
                CarPlayPolicy.syncOwner(2);
                return super.getParentFile();
            }
        };
        try {
            sendEvent(event);
            check(sink.frames.size()==before,"subscriber replaced during layout lookup " + event);
        } finally {
            DanpungClimate.activeClimateFlag=climate;
            CarPlayPolicy.syncOwner(1);
        }
    }

    static void diplayProperties(File climate, File theme, File dir) {
        Capture sink = new Capture();
        try {
            // 5. 0.9.7-r4: cp_vehicle is retired. Telemetry follows the S1/S2 session for every stale property value.
            for (String stale : new String[] { null, "", "1", "on", "0", " 0 ", "off", "OFF" }) {
                prop(RETIRED_VEHICLE, stale);
                check(CarPlayPolicy.vehicleTelemetryOn(), "retired cp.vehicle=" + stale + " keeps telemetry on");
            }
            prop(RETIRED_VEHICLE, "");

            // 6. Wireless cp_climate=off (S0) policy frame emission when non-default scale/dock/fps/nav_db are set!
            RuntimeFixture.resetPolicy();
            CarPlayPolicy.syncOwner(1);
        CarPlayPolicy.sink = sink;
            CarPlayPolicy.night = new CarPlayPolicy.Night() { public int read() { return 0; } };
            DanpungClimate.activeClimateFlag = climate;
            DanpungClimate.activeThemeFlag = theme;
            DanpungClimate.dir = dir;
            DanpungClimate.screenWidthPx = 1920;
            DanpungClimate.carplayOverride = 1;
            prop("ro.mobis.targetdir", "/system/onebin/neev_kr");
            prop("ro.mobis.onebindir", "");
            prop(DanpungClimate.PROP_ON, "0");
            prop(DanpungClimate.PROP_THEME, "0");
            prop(CpAppearance.PROP, "");
            prop(CarPlayPolicy.PROP_SCALE, "100");
            prop(CarPlayPolicy.PROP_DOCK, "auto");
            prop(CarPlayPolicy.PROP_FPS, "60");
            prop(CarPlayPolicy.PROP_NAV_DB, "0");

            CarPlayPolicy.refresh();
            check(sink.frames.size() == 1 && sink.last()[5] == CarPlayPolicy.S0
                    && s32(sink.last(), 8) == -1 && u16(sink.last(), 14) == 0,
                    "S0 default DiPlay flags frame");

            int[][] scaleChecks = { {1, 85}, {2, 92}, {0, 100}, {3, 108}, {4, 115} };
            for (int[] sc : scaleChecks) {
                prop(CarPlayPolicy.PROP_SCALE, Integer.toString(sc[1]));
                CarPlayPolicy.refresh();
                check(sink.last()[5] == CarPlayPolicy.S0
                        && ((u16(sink.last(), 14) >>> CarPlayPolicy.SCALE_SHIFT) & 7) == sc[0],
                        "S0 cp.scale=" + sc[1] + " emits code " + sc[0]);
            }

            prop(CarPlayPolicy.PROP_DOCK, "bottom");
            CarPlayPolicy.refresh();
            check(sink.last()[5] == CarPlayPolicy.S0
                    && ((u16(sink.last(), 14) >>> CarPlayPolicy.DOCK_SHIFT) & 3) == 1,
                    "S0 cp.dock=bottom emits code 1");
            prop(CarPlayPolicy.PROP_DOCK, "left");
            CarPlayPolicy.refresh();
            check(sink.last()[5] == CarPlayPolicy.S0
                    && ((u16(sink.last(), 14) >>> CarPlayPolicy.DOCK_SHIFT) & 3) == 2,
                    "S0 cp.dock=left emits code 2");

            prop(CarPlayPolicy.PROP_FPS, "30");
            CarPlayPolicy.refresh();
            check(sink.last()[5] == CarPlayPolicy.S0
                    && ((u16(sink.last(), 14) >>> CarPlayPolicy.FPS_SHIFT) & 1) == 1,
                    "S0 cp.fps=30 emits code 1");

            int[][] navDbChecks = { {1, 3}, {2, 6}, {3, 9}, {4, 12} };
            for (int[] nd : navDbChecks) {
                prop(CarPlayPolicy.PROP_NAV_DB, Integer.toString(nd[1]));
                CarPlayPolicy.refresh();
                check(sink.last()[5] == CarPlayPolicy.S0
                        && ((u16(sink.last(), 14) >>> CarPlayPolicy.NAV_DB_SHIFT) & 7) == nd[0],
                        "S0 cp.nav.db=" + nd[1] + " emits code " + nd[0]);
            }

            prop(CpAppearance.PROP, "light");
            CarPlayPolicy.refresh();
            int expectedCombined = (4 << CarPlayPolicy.SCALE_SHIFT)
                    | (2 << CarPlayPolicy.DOCK_SHIFT)
                    | (1 << CarPlayPolicy.FPS_SHIFT)
                    | (4 << CarPlayPolicy.NAV_DB_SHIFT)
                    | CarPlayPolicy.FLAG_SYNC_MAIN_MAP;
            check(sink.last()[5] == CarPlayPolicy.S0 && sink.last()[6] == CpAppearance.POLICY_LIGHT
                    && u16(sink.last(), 14) == expectedCombined,
                    "S0 combined DiPlay flags + FLAG_SYNC_MAIN_MAP");
        } finally {
            prop(CarPlayPolicy.PROP_SCALE, "");
            prop(CarPlayPolicy.PROP_DOCK, "");
            prop(CarPlayPolicy.PROP_FPS, "");
            prop(CarPlayPolicy.PROP_NAV_DB, "");
            prop(RETIRED_VEHICLE, "");
            prop(CpAppearance.PROP, "");
            RuntimeFixture.resetPolicy();
        }
    }

    static void layoutRows(File climate, File theme, File files) throws Exception {
        File layout = new File(climate.getParentFile(), "cpcc.layout");
        int stepBits = 37 << 22;
        int available = CpClimateCatalog.ALL & ~(1 << 4);
        int fallback = CpClimateCatalog.DEFAULT & available;
        String[] rows = {"", "v1:0\n", "v1:4194303\n", "v1:4194304\n", "v1:00\n",
                         "v1:8\r\n", "v1:8\nv1:9\n", "v1:18\n"};
        int[] expected = {fallback, 0, available, fallback, fallback, fallback, fallback, 2};
        Capture capture = new Capture();
        DanpungClimate.activeClimateFlag = climate;
        DanpungClimate.activeThemeFlag = theme;
        DanpungClimate.dir = files;
        DanpungClimate.readyMarked = true;
        DanpungClimate.capsPublished = stepBits | available;
        prop(DanpungClimate.PROP_ON, "1");
        prop(DanpungClimate.PROP_THEME, "1");
        try {
            for (int i = 0; i < rows.length; i++) {
                Files.write(layout.toPath(), rows[i].getBytes("US-ASCII"));
                RuntimeFixture.resetPolicy();
                CarPlayPolicy.sink = capture;
                CarPlayPolicy.refresh();
                int wanted = stepBits | expected[i];
                check(s32(capture.last(), 8) == wanted, "DCP2 selection row " + i);
                check(CarPlayPolicy.keyMask() == wanted, "VS selection row " + i);
                check(CarPlayPolicy.selectedCaps(climate, -1) == -1, "unready selection row " + i);
            }
            File dir = layout.getParentFile();
            File season = new File(dir,"d_climate.season"), summer = new File(dir,"cpcc.summer");
            try {
                Files.write(layout.toPath(),"v1:1\n".getBytes("US-ASCII"));
                Files.write(summer.toPath(),"v1:131072\n".getBytes("US-ASCII"));
                Files.write(season.toPath(),new byte[]{'S',10});
                prop("persist.danpung.cc.season","1");
                prop("persist.danpung.cc.smart","1");
                check(CarPlayPolicy.selectedCaps(climate,available)==1, "retired seasonal overrides ignored");
                int smart = 7 << 22;
                int wheel = 1 << 17, both = 3 << 15;
                int saved = smart | 8;
                Files.write(layout.toPath(), ("v2:" + saved + "\n").getBytes("US-ASCII"));
                int packed = stepBits | available | (2 << 29);
                int wanted = stepBits | (2 << 29) | 8 | both | wheel;
                check(CarPlayPolicy.selectedCaps(climate, packed) == wanted, "v2 defaults keep temperature and step bits");
                for (int invalid : new int[]{0, 1, 1<<25, smart|2, smart|wheel, smart|(1<<15),
                        smart|(1<<16),smart|(1<<20),smart|(1<<21)}) {
                    Files.write(layout.toPath(), ("v2:" + invalid + "\n").getBytes("US-ASCII"));
                    check(CarPlayPolicy.selectedCaps(climate, available) == fallback, "reject bad smart row " + invalid);
                }
                int fixed = both | wheel | 2 | (3 << 20);
                Files.write(layout.toPath(), ("v1:" + fixed + "\n").getBytes("US-ASCII"));
                check(CarPlayPolicy.selectedCaps(climate,available) == fixed, "fixed controls coexist and stay fixed");
            } finally {
                prop("persist.danpung.cc.season","");
                prop("persist.danpung.cc.smart","");
                Files.deleteIfExists(season.toPath());
                Files.deleteIfExists(summer.toPath());
            }
        } finally {
            Files.deleteIfExists(layout.toPath());
            RuntimeFixture.resetPolicy();
        }
    }

    static void standardGuard(File climate, File theme, File files) {
        DanpungClimate.dir = files;
        DanpungClimate.activeClimateFlag = climate;
        DanpungClimate.activeThemeFlag = theme;
        prop(DanpungClimate.PROP_ON, "1");
        prop(DanpungClimate.PROP_THEME, "0");
        prop(DanpungClimate.PROP_STD_GUARD, "");
        RuntimeFixture.resetClimate();
        check(DanpungClimate.mode() == CarPlayPolicy.S1, "S1 for the guard test");

        DanpungClimate.stdSessionStarted(0, 0L, "");
        check(!DanpungClimate.stdSessionEnded(0, 2000L, ""), "wired sessions are not counted");
        DanpungClimate.stdSessionStarted(1, 0L, "v1;1;5");
        check(!DanpungClimate.stdSessionEnded(1, 2000L, "v1;2;9"), "a phone switch is not a failure");
        DanpungClimate.stdSessionStarted(1, 0L, "");
        check(!DanpungClimate.stdSessionEnded(1, 30000L, ""), "a 30 s session is neither failure nor healthy");
        DanpungClimate.stdSessionStarted(1, 0L, "");
        check(!DanpungClimate.stdSessionEnded(1, 3000L, ""), "first early end: one strike");
        DanpungClimate.stdSessionStarted(1, 0L, "");
        check(!DanpungClimate.stdSessionEnded(1, 61000L, ""), "a healthy session clears the strike");
        DanpungClimate.stdSessionStarted(1, 0L, "");
        check(!DanpungClimate.stdSessionEnded(1, 3000L, ""), "one strike again after the healthy session");
        DanpungClimate.stdSessionStarted(1, 0L, "");
        check(DanpungClimate.stdSessionEnded(1, 9000L, ""), "second early end in a row trips the S1 guard");
        check(DanpungClimate.isStdGuarded() && "1".equals(android.os.SystemProperties.get(DanpungClimate.PROP_STD_GUARD)),
                "sys.danpung.cpstd.guard=1");
        check(DanpungClimate.mode() == CarPlayPolicy.S0 && !DanpungClimate.controlsOn(), "S1 guard: S0 for this boot");
        DanpungClimate.stdSessionStarted(1, 0L, "");
        check(!DanpungClimate.stdSessionEnded(1, 1000L, ""), "a tripped guard is not tripped again");

        File marker = new File(files, DanpungClimate.STD_GUARD);
        check(marker.isFile(), "DiPO files owns cpstd.guard");
        prop(DanpungClimate.PROP_STD_GUARD, "");
        check(DanpungClimate.isStdGuarded(), "guard survives an empty property");
        check(marker.delete() && !DanpungClimate.isStdGuarded(), "settings cleanup releases the live process");
        prop(DanpungClimate.PROP_THEME, "1");
        check(DanpungClimate.mode() == CarPlayPolicy.S2, "S2 for the next check");
        for (int i = 0; i < 3; i++) {
            DanpungClimate.stdSessionStarted(1, 0L, "");
            check(!DanpungClimate.stdSessionEnded(1, 1000L, ""), "S2 sessions are the theme guard's, not S1's");
        }
        check(!DanpungClimate.isStdGuarded(), "S1 guard untouched by S2 sessions");
    }

    static void propertyNames() {
        String[] names = {
            "sys.danpung.d.carplay", DanpungClimate.PROP_STD_GUARD, DanpungClimate.PROP_THEME_GUARD,
            DanpungClimate.PROP_GUARD, DanpungClimate.PROP_PPSWITCH, CpAppearance.DIAG_PROP, "sys.danpung.d.climate",
            CarPlayPolicy.PROP_SCALE, CarPlayPolicy.PROP_DOCK, CarPlayPolicy.PROP_FPS,
            CarPlayPolicy.PROP_NAV_DB, RETIRED_VEHICLE,
        };
        for (String name : names) check(name.length() <= 31, name + " fits the 31-character property name limit");
        check(DanpungClimate.PROP_STD_GUARD.equals("sys.danpung.cpstd.guard") && DanpungClimate.PROP_STD_GUARD.length() == 23,
                "cpstd guard name");
        check(DanpungClimate.PROP_THEME_GUARD.equals("sys.danpung.cptheme.guard")
                && DanpungClimate.PROP_THEME_GUARD.length() == 25, "cptheme guard name");
    }

    /** 0.9.7-r6: all policies/modes default to SETTING_USER (1); S1/S2 auto still syncs main map with car night. */
    static void autoFollowsCar() {
        int auto = CpAppearance.POLICY_AUTO;
        for (int mode = CarPlayPolicy.S0; mode <= CarPlayPolicy.S2; mode++) {
            boolean managed = mode != CarPlayPolicy.S0;
            check(CpAppearance.settingForPolicy(auto, "", mode) == CpAppearance.SETTING_USER
                    && CpAppearance.settingForPolicy(auto, null, mode) == CpAppearance.SETTING_USER
                    && CpAppearance.settingForPolicy(CpAppearance.POLICY_LIGHT, "", mode) == CpAppearance.SETTING_USER
                    && CpAppearance.settingForPolicy(CpAppearance.POLICY_DARK, "", mode) == CpAppearance.SETTING_USER
                    && CpAppearance.settingForPolicy(auto, "0", mode) == CpAppearance.SETTING_AUTO
                    && CpAppearance.settingForPolicy(auto, "1", mode) == CpAppearance.SETTING_USER
                    && CpAppearance.settingForPolicy(auto, "2", mode) == CpAppearance.SETTING_ALWAYS,
                    "unified USER default + bench overrides in mode " + mode);
            check(CarPlayPolicy.syncsMainMap(auto, mode) == managed
                    && CarPlayPolicy.syncsMainMap(CpAppearance.POLICY_LIGHT, mode)
                    && CarPlayPolicy.syncsMainMap(CpAppearance.POLICY_DARK, mode), "main map sync in mode " + mode);
            // Day 0 -> light, night 1 -> dark; light/dark pins ignore the car.
            check(CpAppearance.effectiveNight(0, auto) == 0 && CpAppearance.effectiveNight(1, auto) == 1
                    && CpAppearance.effectiveNight(1, CpAppearance.POLICY_LIGHT) == 0
                    && CpAppearance.effectiveNight(0, CpAppearance.POLICY_DARK) == 1, "car night mapping");
        }
        CpAppearance.sessionMode(CarPlayPolicy.S1);
        check(CpAppearance.managesAuto() && CpAppearance.currentSessionMode() == CarPlayPolicy.S1, "S1 managesAuto");
        int[] r = CpAppearance.resolve(0, "auto", "");
        check(r[0] == auto && r[1] == 0 && r[2] == CpAppearance.SETTING_USER, "S1 auto day resolves light/USER");
        r = CpAppearance.resolve(1, "", "");
        check(r[1] == 1 && r[2] == CpAppearance.SETTING_USER, "S1 auto night resolves dark/USER");
        CpAppearance.sessionMode(CarPlayPolicy.S0);
        check(!CpAppearance.managesAuto(), "S0 does not manage auto");
        r = CpAppearance.resolve(1, "auto", "");
        check(r[1] == 1 && r[2] == CpAppearance.SETTING_USER, "S0 auto keeps the stock USER setting");
        CpAppearance.sessionMode(7);
        check(CpAppearance.settingForPolicy(auto, "") == CpAppearance.SETTING_USER, "unknown mode is S0");
        CpAppearance.sessionMode(CarPlayPolicy.S0);
    }

    static void powerInterruptedGuard(File climate, File theme, File files) throws Exception {
        DanpungClimate.dir = files;
        DanpungClimate.activeClimateFlag = climate;
        DanpungClimate.activeThemeFlag = theme;
        prop(DanpungClimate.PROP_ON, "1");
        prop(DanpungClimate.PROP_THEME, "0");
        prop(DanpungClimate.PROP_STD_GUARD, "");
        RuntimeFixture.resetClimate();
        check(DanpungClimate.mode() == CarPlayPolicy.S1, "S1 with a private power fixture");
        String root = System.getenv("DANPUNG_HUB_HOST_MOCK");
        check(root != null && new File(root).isDirectory(), "private power directory");
        File stopped = new File(root, "sys.danpung.accstop");
        File generation = new File(root, "sys.danpung.accgen");
        Files.write(stopped.toPath(), new byte[]{'0'});
        DanpungClimate.stdSessionStarted(1, 0L, "");
        Files.write(stopped.toPath(), new byte[]{'1'});
        check(!DanpungClimate.stdSessionEnded(1, 1500L, ""), "power off counted as failure");
        Files.write(generation.toPath(), new byte[]{'1'});
        Files.write(stopped.toPath(), new byte[]{'0'});
        DanpungClimate.stdSessionStarted(1, 2000L, "");
        Files.write(generation.toPath(), new byte[]{'2'});
        check(!DanpungClimate.stdSessionEnded(1, 4500L, ""), "two power transitions tripped the S1 guard");
        DanpungClimate.stdSessionStarted(1, 5000L, "");
        check(!DanpungClimate.stdSessionEnded(1, 5800L, ""), "first actual S1 failure must remain a single strike");
        DanpungClimate.stdSessionStarted(1, 6000L, "");
        Files.write(generation.toPath(), new byte[]{'3'});
        check(!DanpungClimate.stdSessionEnded(1, 70000L, ""), "parked time is not proof of a healthy connection");
        DanpungClimate.stdSessionStarted(1, 71000L, "");
        check(DanpungClimate.stdSessionEnded(1, 72000L, ""), "second real S1 failure still trips protection");
    }

    static int select(int mask, int caps, int hints) throws Exception {
        String version = mask > CpClimateCatalog.ALL ? "v2:" : "v1:";
        byte[] row = (version + mask + "\n").getBytes("US-ASCII");
        return kr.danpung.dnative.DCarPlayBridge.climateLayout(row, caps, hints);
    }

    public static void main(String[] args) throws Exception {
        System.load(args[args.length - 1]);
        int wheel = 1 << 17, cool = 2, all = CpClimateCatalog.ALL, smart = 7 << 22;
        for (int value = 0; value < 8; value++) {
            int expected = (1 << ((value & 1) == 0 ? 15 : 20))
                    | (1 << ((value & 2) == 0 ? 16 : 21)) | ((value & 4) == 0 ? wheel : cool);
            int flags = (1 << 26) | (value << 23);
            check(select(smart, all, flags) == expected, "DCore choice " + value);
            check(select(0, all, flags) == 0, "empty stays empty");
            check(select(wheel | cool, all, flags) == (wheel | cool), "two fixed controls");
            check(select(smart, 0, flags) == cool, "no optional equipment: only base cooling");
            check(select(smart, -1, flags) == -1, "missing capability row");
            check(select(smart, cool | (1 << 15) | (1 << 21), flags)
                    == (cool | (1 << 15) | (1 << 21)), "only supported equipment");
        }
        for (int absent : new int[]{0,-1,7 << 23}) {
            check(select(smart, all, absent) == (wheel | (3 << 15)), "no valid signal");
        }
        File root = Files.createTempDirectory("cp-policy").toFile();
        File climate = new File(root, "cpclimate.on"), theme = new File(root, "cptheme.on"), dir = new File(root, "files");
        check(climate.createNewFile() && theme.createNewFile() && dir.mkdir(), "flags");
        DanpungClimate.carplayOverride = 1;
        DanpungClimate.projectionWidthPx = 1920;
        DanpungClimate.screenWidthPx = 1920;
        try {
            if (args.length == 2 && "--power-only".equals(args[0])) {
                powerInterruptedGuard(climate, theme, dir);
                System.out.println("S1 power transitions passed");
                return;
            }
            if (args.length == 2 && "--layout-only".equals(args[0])) {
                layoutRows(climate, theme, dir);
                System.out.println("DCP2/VS layout rows: " + assertions + " checks");
                return;
            }
            modeTable();
            encodeBytes();
            check(CpAppearance.settingForPolicy(CpAppearance.POLICY_LIGHT, "") == CpAppearance.SETTING_USER
                    && CpAppearance.settingForPolicy(CpAppearance.POLICY_DARK, "") == CpAppearance.SETTING_USER
                    && CpAppearance.settingForPolicy(CpAppearance.POLICY_AUTO, "") == CpAppearance.SETTING_USER,
                    "phone setting defaults unified to SETTING_USER (1)");
            autoFollowsCar();
            signalOnly(climate, theme, dir);
            models(climate, theme);
            refreshAndEvents(climate, theme, dir);
            diplayProperties(climate, theme, dir);
            layoutRows(climate, theme, dir);
            standardGuard(climate, theme, dir);
            propertyNames();
        } finally {
            DanpungClimate.carplayOverride = -1;
            RuntimeFixture.resetClimate();
        }
        System.out.println("S0/S1/S2 for neev/ax1/nx4/ceev/cvev, DCP2 bytes, DiPlay properties, policy dedup and uiSync events, S1 guard: "
                + assertions + " checks");
    }
}
