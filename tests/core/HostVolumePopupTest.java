// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.cpc;

import kr.danpung.test.RuntimeFixture;

import com.ev6.cpwl.DanpungProjectionOwner;
import com.hkmc.media.MicomAudioManager;
import java.io.File;
import java.lang.reflect.Field;
import kr.danpung.dnative.PanelMailbox;

/** TD-069. A popup over CarPlay closes. The real verdict worker, DCL1 worker, session and channel on the simulated
 * clock of VolumeFollowTest. Only the native mailbox and the car's screen are doubles. */
public final class HostVolumePopupTest {
    private static final int PHONE = 77, OPEN = 0, OTHER = 2, CALL = 4, CAMERA = 5;
    private static int assertions;

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
        assertions++;
    }

    static Field field(Class<?> type, String name) throws Exception {
        Field f = type.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    /** Lets the verdict worker finish before simulated time goes on. */
    static final Runnable SETTLE = new Runnable() {
        public void run() {
            long until = System.nanoTime() + 10000000000L;
            while (!PanelMailbox.idle() && System.nanoTime() < until) Thread.yield();
            check(PanelMailbox.idle(), "the verdict worker rests");
        }
    };

    static final class Drive {
        final VolumeFollowTest.Car car = new VolumeFollowTest.Car();
        final int[] asked = new int[4];

        Drive(long end) throws Exception {
            for (long t = 7; t < end; t += 20) car.at(t, SETTLE);
            DanpungProjectionOwner.gate = OPEN;
            field(DanpungClimate.class, "state").set(null, car.state);
            field(DanpungClimate.class, "lanes").set(null, car.lanes);
            CpMusicPanel.request(++DanpungClimate.healthyTicket);
            SETTLE.run();
            check(CpMusicPanel.gaugeShown(PHONE), "CarPlay is in front");
            car.told.clear();
            car.log.clear();
        }
        /** The car's screen changes. The app hears of it only where the car reports it. */
        Drive screen(long ms, final int gate, final boolean reported) {
            car.at(ms, new Runnable() {
                public void run() {
                    DanpungProjectionOwner.gate = gate;
                    if (reported) DanpungClimate.panelChanged();
                }
            });
            return this;
        }
        /** Opens a popup, closes it at `resume` and removes it `gone` ms later. */
        Drive popup(long open, long resume, long gone) {
            screen(open, OTHER, true).screen(resume, OTHER, true);
            return screen(resume + gone, OPEN, false);
        }
        Drive count(long ms, final int slot) {
            car.at(ms, new Runnable() {
                public void run() { asked[slot] = DanpungProjectionOwner.asked; }
            });
            return this;
        }
        Drive run(long ms) throws Exception {
            car.run(ms);
            CpMusicPanel.request(0);
            Field worker = field(CpMusicPanel.class, "worker");
            long until = System.nanoTime() + 10000000000L;
            while (worker.get(null) != null && System.nanoTime() < until) Thread.yield();
            check(worker.get(null) == null, "the verdict worker ends with the session");
            return this;
        }
    }

    /** Relative timing in ms. Popup at 4240, CarPlay back at 5700, popup destroyed at 5900. */
    static void theLoggedPopup() throws Exception {
        for (int turn = 6300; turn < 8300; turn += 130) {
            Drive d = new Drive(9000).popup(4240, 5700, 200);
            d.car.turn(turn, 11);
            d.run(9000);
            check(d.car.told.size() == 1, "one step, one message");
            long late = d.car.told.get(0).at - d.car.begun - turn;
            check(late <= 200, "a step at " + turn + " reaches the phone " + late + " ms later");
        }
    }

    /** Removal times seen in the car logs: median 120, nine of ten 350, longest 2360 ms. Android gives up after 10 s. */
    static void aSlowlyClosingPopup() throws Exception {
        for (int gone : new int[] { 10, 80, 120, 230, 350, 610, 1920, 2360, 10000 }) {
            Drive d = new Drive(30000).popup(3000, 5000, gone);
            final long turn = 5000 + 2 * gone + 500;
            d.car.turn(turn, 11);
            d.run(turn + 2500);
            long late = d.car.told.get(0).at - d.car.begun - turn;
            check(d.car.told.size() == 1 && late <= 200, "popup gone after " + gone + ": " + late + " ms");
        }
    }

    static void nothingIsPolledOnAnotherScreen() throws Exception {
        Drive d = new Drive(60000).screen(3000, OTHER, true).count(2999, 0).count(17000, 1).count(59000, 2);
        MicomAudioManager.reads = 0;
        d.run(60000);
        check(d.asked[1] - d.asked[0] == 8, "one question and seven repeats: " + (d.asked[1] - d.asked[0]));
        check(d.asked[2] == d.asked[1], "then silence");
    }

    static void otherReasonsAreNotRepeated() throws Exception {
        for (int why : new int[] { 1, 3, CALL, CAMERA, 6, 7, 8, 9 }) {
            Drive d = new Drive(20000).screen(3000, why, true).count(2999, 0).count(19000, 1);
            d.run(20000);
            check(d.asked[1] - d.asked[0] == 1, "reason " + why);
        }
        // A camera or a call while the popup closes. Their own end is reported, the popup's is not.
        for (int why : new int[] { CAMERA, CALL }) {
            Drive d = new Drive(12000).popup(3000, 5000, 9000).screen(5100, why, true).screen(7000, OTHER, true)
                    .screen(7150, OPEN, false);
            d.car.turn(7700, 11);
            d.run(12000);
            check(d.car.told.size() == 1 && d.car.told.get(0).at <= d.car.begun + 7900, "after reason " + why);
        }
    }

    static void manyPopups() throws Exception {
        Drive d = new Drive(30000);
        for (int i = 0; i < 20; i++) d.popup(3000 + 700 * i, 3400 + 700 * i, 150);
        d.car.turn(17100, 11);
        d.count(2999, 0).count(29000, 1).run(30000);
        check(d.car.told.size() == 1 && d.car.told.get(0).at <= d.car.begun + 17300, "live after the last one");
        check(d.asked[1] - d.asked[0] <= 20 * 5, "bounded questions: " + (d.asked[1] - d.asked[0]));
        // Closed under a second popup: the first one's removal opens nothing.
        d = new Drive(9000).popup(3000, 4000, 9000).screen(4100, OTHER, true).screen(6000, OTHER, true).screen(6120, OPEN, false);
        d.car.turn(5000, 11).turn(6600, 12);
        d.run(9000);
        check(d.car.lines("cpvoltx ") == 1 && d.car.last() == VolumeFollowTest.percent(12, 45), "second popup");
    }

    static void theSessionEndsMeanwhile() throws Exception {
        final Drive d = new Drive(20000).popup(3000, 5000, 9000).count(5300, 0).count(19000, 1);
        d.car.at(5301, new Runnable() {
            public void run() {
                synchronized (d.car.state) { d.car.state[0] = null; }
                CpMusicPanel.request(0);
            }
        });
        // The verdict worker ends here, so the rest runs without it.
        for (long t = 5307; t < 20000; t += 20) d.car.script.remove(d.car.begun + t);
        d.run(20000);
        check(d.asked[1] == d.asked[0] && d.car.told.isEmpty() && !CpMusicPanel.gaugeShown(PHONE), "no question after the end");
        check(!field(CpMusicPanel.class, "behind").getBoolean(null), "nothing is left to repeat");
    }

    public static void main(String[] args) throws Exception {
        File on = File.createTempFile("popup", ".on");
        RuntimeFixture.resetTelemetry();
        DanpungClimate.rail = ClimateAuthority.DCORE;
        DanpungClimate.activeControl = DanpungClimate.activeBootId = new File("no-such-control");
        DanpungClimate.activeClimateFlag = DanpungClimate.activeThemeFlag = on;
        DanpungClimate.climateOverride = DanpungClimate.carplayOverride = 1;
        DanpungClimate.projectionWidthPx = 1920;
        android.os.SystemProperties.set(DanpungClimate.PROP_ON, "1");
        android.os.SystemProperties.set(DanpungClimate.PROP_THEME, "1");
        // Enter the real wireless lifecycle without starting Android services
        // on the synthetic clock. A duplicate start must not be needed.
        java.lang.reflect.Method transition = DanpungClimate.class.getDeclaredMethod(
                "lifecycle", int.class, int.class, int.class, long.class);
        transition.setAccessible(true);
        check((Integer)transition.invoke(null, 6, 1, 7, 0L) == 1, "native wireless session start");
        check((Integer)transition.invoke(null, 10, 0, 0, 0L) == 1, "native session active");
        DanpungClimate.up = DanpungClimate.readyMarked = true;
        CpLayoutDiag.sessionStarted(1, null);
        check(CpLayoutDiag.wirelessSession(), "wireless session granted by native lifecycle");
        PanelMailbox.generation = PHONE;
        try {
            theLoggedPopup();
            aSlowlyClosingPopup();
            nothingIsPolledOnAnotherScreen();
            otherReasonsAreNotRepeated();
            manyPopups();
            theSessionEndsMeanwhile();
        } finally {
            on.delete();
        }
        System.out.println("HostVolumePopupTest " + assertions + " checks");
    }
}
