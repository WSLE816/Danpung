// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.cpc;

import static kr.danpung.cpc.CpMusicPanel.*;
import static kr.danpung.cpc.DanpungClimate.*;
import com.ev6.cpwl.DanpungProjectionOwner;
import com.hkmc.media.MicomAudioManager;
import kr.danpung.dnative.DCarPlayBridge;

/** TD-069. When the panel worker lets the volume reader follow the car's level. */
public final class HostVolumeGateTest {
    private static final int PHONE = 11;

    private static void expect(boolean open, String why) throws Exception {
        long until = System.nanoTime() + 10000000000L;
        while (!DCarPlayBridge.idle() && System.nanoTime() < until) Thread.sleep(1);
        if (!DCarPlayBridge.idle() || gaugeShown(PHONE) != open) throw new AssertionError(why);
        if (gaugeShown(0) || gaugeShown(PHONE + 1)) throw new AssertionError("another session: " + why);
    }

    private static int count(String line) { return lines.toString().split(line + " ", -1).length - 1; }

    public static void main(String[] args) throws Exception {
        if (args.length == 1) {
            CpLayoutDiag.wide = DanpungProjectionOwner.music = media = true;
            request(healthyTicket = 1);
            expect(false, "unregistered build");
            if (lines.indexOf("cpvolgate") >= 0) throw new AssertionError("no verdict on an unregistered build");
            return;
        }
        if (gaugeShown(PHONE)) throw new AssertionError("no session");
        request(healthyTicket = 1);
        expect(false, "nothing confirmed yet");
        media = true;
        changed();
        expect(false, "wired, S0 or S1");
        CpLayoutDiag.wide = true;
        changed();
        expect(false, "behind another screen or on a call");
        DanpungProjectionOwner.music = true;
        changed();
        expect(true, "phone gauge on the screen");
        // The car's own music, a pause or another source: the popup verdict closes, the gauge stays on the screen.
        DanpungProjectionOwner.gate = 0;
        DanpungProjectionOwner.music = false;
        changed();
        expect(true, "the iPhone does not play");
        if (count("cpvol v=1 ev=7 stream=14") != 2) throw new AssertionError("the popup verdict is unchanged");
        for (int why = 1; why <= 9; why++) {
            DanpungProjectionOwner.gate = why;
            for (int i = 0; i < 3; i++) {
                changed();
                expect(false, "closed for reason " + why);
            }
            DanpungProjectionOwner.gate = 0;
            changed();
            expect(true, "open again after reason " + why);
            if (count("cpvolgate v=1 why=1" + why) != (why == 2 ? 2 : 1)) throw new AssertionError("one line per change");
        }
        DanpungProjectionOwner.gate = 2;
        DanpungProjectionOwner.music = true;
        changed();
        expect(true, "back again");
        if (count("cpvolgate v=1 why=5") != 1 || count("cpvolgate v=1 why=6") != 1 || count("cpvolgate v=1 why=0") != 10)
            throw new AssertionError(lines.toString());
        media = false;
        changed();
        expect(false, "subscription lost");
        media = true;
        changed();
        expect(true, "subscribed again");
        DCarPlayBridge.generation = 0;
        changed();
        expect(false, "S2 withdrawn");
        DCarPlayBridge.generation = PHONE;
        changed();
        expect(true, "S2 confirmed");

        // The disconnect callback closes it before the worker wakes up.
        // During the screen query the native session can disappear without
        // changing the Java ticket. Never republish the old gauge.
        DanpungProjectionOwner.hook = new Runnable() {
            public void run() {
                DanpungProjectionOwner.hook = null;
                DCarPlayBridge.generation = 0;
            }
        };
        changed();
        expect(false, "S2 withdrawn during the screen read");
        DCarPlayBridge.generation = PHONE;
        changed();
        expect(true, "the new observation can restore the gauge");
        request(healthyTicket = 2);
        request(0);
        if (gaugeShown(PHONE)) throw new AssertionError("disconnect");
        // A disconnect while the screen is being checked must not be overwritten by the late verdict.
        DanpungProjectionOwner.hook = new Runnable() {
            public void run() {
                DanpungProjectionOwner.hook = null;
                request(0);
            }
        };
        request(healthyTicket = 3);
        java.lang.reflect.Field worker = CpMusicPanel.class.getDeclaredField("worker");
        worker.setAccessible(true);
        long until = System.nanoTime() + 10000000000L;
        while (worker.get(null) != null && System.nanoTime() < until) {
            if (DanpungProjectionOwner.hook == null && gaugeShown(PHONE)) throw new AssertionError("late verdict");
        }
        if (worker.get(null) != null || gaugeShown(PHONE)) throw new AssertionError("worker still running");
        if (MicomAudioManager.wrong != 0) throw new AssertionError("wrong stream");
    }
}
