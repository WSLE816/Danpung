// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.cpc;

import java.io.File;
import java.nio.file.Files;
import static kr.danpung.cpc.CarPlayPolicyTest.*;

/** This integration test needs both the climate bridge and the theme worker.
 * The isolated climate-rail suite only includes the bridge. */
public final class CarPlayViewportTest {
    private static int checks;

    private static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
        checks++;
    }

    private static void prop(String name, String value) {
        android.os.SystemProperties.set(name, value);
    }

    private static void screenTransitions(File climate, File theme, File dir) throws Exception {
        CarPlayPolicy.resetForTest();
        Capture sink = new Capture();
        CarPlayPolicy.sink = sink;
        DanpungClimate.dir = dir;
        DanpungClimate.activeClimateFlag = climate;
        DanpungClimate.activeThemeFlag = theme;
        prop("ro.mobis.targetdir", "/system/onebin/neev_kr");
        prop(DanpungClimate.PROP_ON, "1");
        prop(DanpungClimate.PROP_THEME, "1");
        DanpungClimate.screenWidthPx = 1920;
        DanpungClimate.projectionWidthPx = 0;
        DanpungTheme.Worker w = new DanpungTheme.Worker(null, dir, theme, climate);
        try {
            CarPlayPolicy.refresh();
            check(sink.last()[5] == 0 && "pending".equals(DanpungClimate.viewport()), "LCD not selected yet");
            w.selectViewport(1920);
            CarPlayPolicy.refresh();
            check(sink.last()[5] == 2 && "wide".equals(DanpungClimate.viewport()), "wide S2");
            for (int width : new int[] {1280, 960, 0}) {
                DanpungClimate.readyMarked = true;
                DanpungClimate.capsPublished = 123;
                w.selectViewport(width);
                byte[] f = sink.last();
                check(f[5] == 0 && s32(f, 8) == -1 && u16(f, 12) == 1920 && (u16(f, 14) & 38) == (width > 0 ? 32 : 0),
                        "immediate S0 policy " + width);
                check(!DanpungClimate.readyMarked && !DanpungTheme.enabled(climate, theme)
                        && !DanpungClimate.controlsOn() && !DanpungClimate.themeOn(), "no live climate " + width);
                check((width > 0 ? "split" : "pending").equals(DanpungClimate.prop(DanpungClimate.PROP_VIEW)),
                        "viewport diagnostic " + width);
            }
            DanpungClimate.screenWidthPx = 1280;
            w.selectViewport(1920);
            check(sink.last()[5] == 0 && "compact".equals(DanpungClimate.viewport()), "compact with stale wide video");
            w.selectViewport(1280);
            DanpungClimate.screenWidthPx = 1920;
            w.selectViewport(1920);
            CarPlayPolicy.refresh();
            check(sink.last()[5] == 2 && (u16(sink.last(), 14) & 38) == 6 && climate.isFile() && theme.isFile(),
                    "next full connection preserves the pair");
        } finally {
            w.close();
            CarPlayPolicy.resetForTest();
        }
    }

    public static void main(String[] args) throws Exception {
        File root = Files.createTempDirectory("cp-view").toFile();
        File climate = new File(root, "cpclimate.on");
        File theme = new File(root, "cptheme.on");
        File dir = new File(root, "files");
        check(climate.createNewFile() && theme.createNewFile() && dir.mkdir(), "flags");
        DanpungClimate.carplayOverride = 1;
        try {
            screenTransitions(climate, theme, dir);
        } finally {
            DanpungClimate.carplayOverride = -1;
            DanpungClimate.resetStdGuardForTest();
        }
        System.out.println("Full, split, compact and reconnect checks=" + checks);
    }
}
