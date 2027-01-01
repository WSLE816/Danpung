// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.cpc;

import kr.danpung.test.RuntimeFixture;

import com.daudio.app.dipo.service.DipoService;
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
        RuntimeFixture.resetPolicy();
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
            RuntimeFixture.resetPolicy();
        }
    }

    private static Capture boot(File climate, File theme, File dir, int panel, DipoService stock) {
        RuntimeFixture.resetPolicy();
        Capture sink = new Capture();
        CarPlayPolicy.sink = sink;
        DipoService.live = stock;
        DipoService.unreadable = false;
        DipoService.reads = 0;
        DanpungClimate.dir = dir;
        DanpungClimate.activeClimateFlag = climate;
        DanpungClimate.activeThemeFlag = theme;
        prop("ro.mobis.targetdir", "/system/onebin/neev_kr");
        prop(DanpungClimate.PROP_ON, "1");
        prop(DanpungClimate.PROP_THEME, "1");
        prop(DanpungClimate.PROP_THEME_GUARD, "");
        DanpungClimate.screenWidthPx = panel;
        DanpungClimate.projectionWidthPx = 0;
        // What CarPlayService.onCreate does after it has read the panel width.
        DanpungClimate.expectedWidthPx = DanpungClimate.expectedWidth();
        CarPlayPolicy.refresh();
        return sink;
    }

    private static DipoService stock(boolean split, boolean full) {
        DipoService value = new DipoService();
        value.split = split;
        value.full = full;
        return value;
    }

    private static void write(File file) throws Exception {
        Files.write(file.toPath(), new byte[] { 1 });
    }

    private static boolean offered(File dir) {
        return new File(dir, DanpungTheme.READY).isFile() || new File(dir, DanpungTheme.REPLY).isFile();
    }

    /** Service start before the phone, with stock's own setting as the only evidence of the coming screen. */
    private static void stockSettingAtStart(File climate, File theme, File dir) throws Exception {
        Capture sink = boot(climate, theme, dir, 1920, stock(false, true));
        check(sink.last()[5] == 2 && "wide".equals(DanpungClimate.viewport()) && DanpungTheme.enabled(climate, theme)
                && DanpungClimate.widthWhy == 0, "full screen in stock's setting prepares before the receiver exists");
        // createDipo takes the LCD size again whenever it does not match the setting, so the setting decides.
        sink = boot(climate, theme, dir, 1920, stock(false, false));
        check(sink.last()[5] == 2 && "wide".equals(DanpungClimate.viewport()) && DanpungTheme.enabled(climate, theme)
                && DanpungClimate.widthWhy == 7, "full setting while the LCD size is still split");
        Object[][] doubtful = {
            { "split at boot", stock(true, false), 1920, 6 }, { "split chosen after the LCD size", stock(true, true), 1920, 5 },
            { "no stock service", null, 1920, 4 }, { "compact panel", stock(false, true), 1280, 3 },
            { "panel not read yet", stock(false, true), 0, 2 },
        };
        for (Object[] row : doubtful) {
            sink = boot(climate, theme, dir, (Integer) row[2], (DipoService) row[1]);
            check(sink.last()[5] == 0 && !"wide".equals(DanpungClimate.viewport())
                    && !DanpungTheme.enabled(climate, theme), row[0] + " must stay S0");
            check(DanpungClimate.widthWhy == (Integer) row[3], row[0] + " reason " + DanpungClimate.widthWhy);
        }
        check(DipoService.reads == 0, "another or an unread panel does not ask stock");
        boot(climate, theme, dir, 1920, stock(false, true));
        DipoService.unreadable = true;
        check(DanpungClimate.expectedWidth() == 0 && DanpungClimate.widthWhy == 4, "an unreadable setting is not a full screen");
        DanpungClimate.projectionWidthPx = 1920;
        check(DanpungClimate.expectedWidth() == 0 && DanpungClimate.widthWhy == 1, "the real width needs no guess");
    }

    /** The created receiver always has the last word over the early guess. */
    private static void createdReceiverWins(File climate, File theme, File dir) throws Exception {
        for (int width : new int[] { 1280, 960, 0, -1280 }) {
            // The last row guesses full from the setting alone, while the LCD size was still split.
            Capture sink = boot(climate, theme, dir, 1920, stock(false, width >= 0));
            width = Math.abs(width);
            DanpungTheme.Worker w = new DanpungTheme.Worker(null, dir, theme, climate);
            try {
                // The reply was already offered to the phone when the receiver turned out to be split.
                write(new File(dir, DanpungTheme.READY));
                write(new File(dir, DanpungTheme.REPLY));
                DanpungClimate.readyMarked = true;
                w.selectViewport(width);
                check(sink.last()[5] == 0 && !"wide".equals(DanpungClimate.viewport()), "wrong guess ends as S0 " + width);
                check(!offered(dir) && !DanpungClimate.readyMarked && !DanpungTheme.enabled(climate, theme)
                        && !DanpungClimate.controlsOn() && !DanpungClimate.themeOn(), "wrong guess leaves no theme " + width);
                check(CpLayoutDiag.currentGuardStrikes() == 0 && !DanpungTheme.healthGuarded(), "no failure is counted");
                int seen = DipoService.reads;
                check(width == 0 || DanpungClimate.expectedWidth() == 0 && DipoService.reads == seen,
                        "a known width is not guessed again");
            } finally {
                w.close();
            }
        }
        Capture sink = boot(climate, theme, dir, 1920, stock(false, true));
        DanpungTheme.Worker w = new DanpungTheme.Worker(null, dir, theme, climate);
        try {
            write(new File(dir, DanpungTheme.READY));
            w.selectViewport(1920);
            CarPlayPolicy.refresh();
            check(sink.last()[5] == 2 && DanpungClimate.expectedWidthPx == 0 && offered(dir), "right guess keeps its work");
        } finally {
            w.close();
            DanpungTheme.clear(dir, DanpungTheme.READY, DanpungTheme.REPLY);
        }
    }

    private static void attachWait(File climate, File theme, File dir) throws Exception {
        File identity = new File(dir, DanpungTheme.IDENTITY);
        write(identity);
        CpLayoutDiag.testNow = 37772L;
        DipoService stock = stock(false, true);
        try {
            Capture sink = boot(climate, theme, dir, 1920, stock);
            check(!DanpungTheme.attachMayWait(), "no worker, no wait");
            DanpungTheme.Worker w = worker(climate, theme, dir);
            check(DanpungTheme.attachMayWait(), "preparing since the service start");
            check(w.preparing() && identity.delete() && !w.preparing(), "an unknown receiver identity cannot get ready");
            write(identity);
            prop(DanpungClimate.PROP_THEME, "0");
            check(!DanpungTheme.attachMayWait(), "wide with the theme off does not wait");
            prop(DanpungClimate.PROP_THEME, "1");
            prop(DanpungClimate.PROP_ON, "0");
            check(!DanpungTheme.attachMayWait(), "wide with the climate off does not wait");
            prop(DanpungClimate.PROP_ON, "1");
            prop(DanpungClimate.PROP_THEME_GUARD, "1");
            check(!DanpungTheme.attachMayWait(), "an active guard does not wait");
            prop(DanpungClimate.PROP_THEME_GUARD, "");
            int[][] states = { { 0, DanpungTheme.WHY_FLAG, 1 }, { 1, DanpungTheme.WHY_LANES, 1 },
                { 1, DanpungTheme.WHY_LANES_MARKER, 1 }, { 1, DanpungTheme.WHY_LISTENERS, 1 },
                { 1, DanpungTheme.WHY_CLIMATE_GUARD, 0 }, { 1, DanpungTheme.WHY_MARKER, 0 }, { 1, DanpungTheme.WHY_THREW, 0 },
                { 2, StartSession.WHY_IDENTITY_ABSENT, 0 }, { 2, StartSession.WHY_IDENTITY_INVALID, 0 },
                { 2, StartSession.WHY_WIFI, 1 }, { 2, StartSession.WHY_AP, 1 }, { 2, StartSession.WHY_KEY, 1 },
                { 2, StartSession.WHY_ADDRESS, 1 }, { 2, StartSession.WHY_FRAME, 0 }, { 2, DanpungTheme.WHY_PUBLISH, 0 },
                { 3, 0, 0 }, { 4, 0, 0 }, { 5, DanpungTheme.WHY_HEALTH_GUARD, 0 } };
            // The service start is long ago in the second round: only the phone's arrival counts, and the owner counts it.
            for (long now : new long[] { 37772L, 97772L }) {
                CpLayoutDiag.testNow = now;
                for (int[] row : states) {
                    w.lastState = row[0];
                    w.lastWhy = row[1];
                    check(DanpungTheme.attachMayWait() == (row[2] == 1), "state " + row[0] + " why " + row[1]);
                }
            }
            w.lastState = 1;
            w.lastWhy = DanpungTheme.WHY_LISTENERS;
            for (int end : new int[] { 0, 1, 3, 4 }) {
                DanpungTheme.attachHeld(1000L, true, end);
                check(DanpungTheme.attachMayWait(), "end " + end + " does not forbid the next wait");
            }
            DanpungTheme.attachHeld(1000L, true, 2);
            check(!DanpungTheme.attachMayWait(), "a wait to the limit is not repeated for the same reason");
            w.state(1, DanpungTheme.WHY_LISTENERS);
            check(!DanpungTheme.attachMayWait(), "the same state is no change");
            w.state(2, StartSession.WHY_ADDRESS);
            check(DanpungTheme.attachMayWait(), "another state may wait again");
            DanpungTheme.attachHeld(1000L, true, 2);
            w.selectExpected(0);
            check(DanpungTheme.attachMayWait() && "wide".equals(DanpungClimate.viewport()), "a new width may wait again");

            // The Bluetooth thread never waits for a worker that is writing its files.
            final DanpungTheme.Worker busy = w;
            final java.util.concurrent.CountDownLatch taken = new java.util.concurrent.CountDownLatch(1);
            final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
            CpLayoutDiag.testNow = 97772L + 2 * DanpungTheme.FAST_WINDOW_MS;
            Thread writer = new Thread() {
                @Override public void run() {
                    synchronized (busy) {
                        taken.countDown();
                        try { done.await(5, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException e) { }
                    }
                }
            };
            writer.start();
            taken.await();
            long before = System.nanoTime();
            check(DanpungTheme.attachMayWait() && System.nanoTime() - before < 1000000000L, "waited for a busy worker");
            done.countDown();
            writer.join();

            // No answer from stock's service, or no panel width yet, can still turn into a full screen.
            boot(climate, theme, dir, 1920, null);
            worker(climate, theme, dir);
            check(DanpungTheme.attachMayWait() && "pending".equals(DanpungClimate.viewport()), "stock's service is not there yet");
            DipoService.live = stock;
            check(DanpungTheme.attachMayWait() && "wide".equals(DanpungClimate.viewport()), "it answers at the next look");
            boot(climate, theme, dir, 0, stock);
            worker(climate, theme, dir);
            check(DanpungTheme.attachMayWait() && "pending".equals(DanpungClimate.viewport()), "panel width not read yet");
            prop(DanpungClimate.PROP_ON, "0");
            check(!DanpungTheme.attachMayWait(), "an unread panel with the climate off does not wait");
            prop(DanpungClimate.PROP_ON, "1");
            boot(climate, theme, dir, 1920, stock(true, true));
            worker(climate, theme, dir);
            check(!DanpungTheme.attachMayWait(), "a chosen split does not wait for the LCD size");

            // Split chosen after the reply was offered, before the phone attaches and before stock creates a receiver.
            CpLayoutDiag.testNow = 37772L;
            sink = boot(climate, theme, dir, 1920, stock);
            w = worker(climate, theme, dir);
            write(new File(dir, DanpungTheme.READY));
            write(new File(dir, DanpungTheme.REPLY));
            stock.split = true;
            check(!DanpungTheme.attachMayWait() && !offered(dir) && sink.last()[5] == 0
                    && "pending".equals(DanpungClimate.viewport()), "split chosen before the attach withdraws the offer");
            stock.split = false;
            check(DanpungTheme.attachMayWait() && "wide".equals(DanpungClimate.viewport()), "back to full prepares again");
            DanpungTheme.projectionSelected(1280);
            check(!DanpungTheme.attachMayWait() && "split".equals(DanpungClimate.viewport()), "split receiver, no wait");

            boot(climate, theme, dir, 1920, stock(true, false));
            worker(climate, theme, dir);
            check(!DanpungTheme.attachMayWait() && "pending".equals(DanpungClimate.viewport()), "split boot does not wait");
            boot(climate, theme, dir, 1280, stock(false, true));
            worker(climate, theme, dir);
            check(!DanpungTheme.attachMayWait() && "compact".equals(DanpungClimate.viewport()), "compact panel does not wait");
            sleepingWorkerIsWoken(climate, theme, dir);
        } finally {
            CpLayoutDiag.testNow = -1L;
            DanpungTheme.reset();
            DanpungTheme.clear(dir, DanpungTheme.IDENTITY);
            RuntimeFixture.resetPolicy();
        }
    }

    /** Long after the service start the worker looks once a second. An arriving phone makes it look at once and often. */
    private static void sleepingWorkerIsWoken(File climate, File theme, File dir) throws Exception {
        boot(climate, theme, dir, 1920, stock(false, true));
        DanpungTheme.Worker w = worker(climate, theme, dir);
        long old = w.armed;
        w.setDaemon(true);
        w.start();
        CpLayoutDiag.testNow = old + DanpungTheme.FAST_WINDOW_MS;
        for (int i = 0; i < 100 && w.armed == old; i++) {
            check(DanpungTheme.attachMayWait(), "still preparing, state " + w.lastState + "/" + w.lastWhy);
            Thread.sleep(20L);
        }
        check(w.armed == CpLayoutDiag.testNow && w.lastState == 1, "the sleeping worker was not woken");
    }

    /** The worker of a started service without its thread: the test drives every step. */
    private static DanpungTheme.Worker worker(File climate, File theme, File dir) throws Exception {
        DanpungTheme.reset();
        final DanpungTheme.Worker w = new DanpungTheme.Worker(null, dir, theme, climate);
        java.lang.reflect.Field live = DanpungTheme.class.getDeclaredField("worker");
        live.setAccessible(true);
        live.set(null, w);
        return w;
    }

    public static void main(String[] args) throws Exception {
        // Screen policy frames are now encoded by the same native producer
        // used by CarPlayPolicyTest. Keep the capture on the output side.
        System.load(args[0]);
        File root = Files.createTempDirectory("cp-view").toFile();
        File climate = new File(root, "cpclimate.on");
        File theme = new File(root, "cptheme.on");
        File dir = new File(root, "files");
        check(climate.createNewFile() && theme.createNewFile() && dir.mkdir(), "flags");
        DanpungClimate.carplayOverride = 1;
        try {
            screenTransitions(climate, theme, dir);
            stockSettingAtStart(climate, theme, dir);
            createdReceiverWins(climate, theme, dir);
            attachWait(climate, theme, dir);
            File starts = new File(root, "starts");
            check(starts.mkdir(), "folder of the connection record");
            checks += CpStartsRecordTest.run(starts);
        } finally {
            DipoService.live = null;
            DanpungClimate.expectedWidthPx = 0;
            DanpungClimate.carplayOverride = -1;
            RuntimeFixture.resetClimate();
        }
        System.out.println("Full, split, compact and reconnect checks=" + checks);
    }
}
