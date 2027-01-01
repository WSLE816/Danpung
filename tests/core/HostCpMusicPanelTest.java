// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.cpc;

import static com.hkmc.media.MicomAudioManager.*;
import static kr.danpung.cpc.CpMusicPanel.*;
import static kr.danpung.cpc.DanpungClimate.*;
import com.ev6.cpwl.DanpungProjectionOwner;
import kr.danpung.dnative.DCarPlayBridge;
import com.hkmc.media.StreamTypeParameter;

public final class HostCpMusicPanelTest {
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }
    private static void await(boolean hidden) throws Exception {
        long until = System.nanoTime() + 3500000000L;
        while ((music.hidden != hidden || mark.isEmpty() == hidden) && System.nanoTime() < until)
            Thread.sleep(10);
        check(music.hidden == hidden && mark.isEmpty() != hidden && wrong == 0);
    }
    private static void settled() throws Exception {
        long until = System.nanoTime() + 3000000000L;
        while (!DCarPlayBridge.idle() && System.nanoTime() < until) Thread.sleep(1);
        check(DCarPlayBridge.idle());
    }

    private static void stopped() throws Exception {
        java.lang.reflect.Field field = CpMusicPanel.class.getDeclaredField("worker");
        field.setAccessible(true);
        long until = System.nanoTime() + 3000000000L;
        while (field.get(null) != null && System.nanoTime() < until) Thread.sleep(1);
        check(field.get(null) == null);
    }

    private static int count(String line) {
        return lines.toString().split(line, -1).length - 1;
    }

    /** The popup stays visible. Only a marker left by the earlier version is still ours to undo. */
    private static void shown() throws Exception {
        CpLayoutDiag.wide = DanpungProjectionOwner.music = media = true;
        request(healthyTicket = 1);
        settled();
        check(writes == 0 && reads == 0 && created == 0 && !music.hidden && mark.isEmpty());
        check(DanpungProjectionOwner.reads == 1 && count("cpvolshow v=1 hide=0 stream=14") == 1);
        // Screen, call and session changes are still followed. Layout reports need this worker as well.
        DanpungProjectionOwner.music = false;
        changed();
        settled();
        check(count("cpvol v=1 ev=7 ") == 1);
        DanpungProjectionOwner.music = true;
        DCarPlayBridge.signal(3);
        settled();
        check(count("cpvolshow ") == 2 && CpLayoutDiag.rechecks == 1);
        for (int i = 0; i < 500; i++) changed();
        settled();
        request(0);
        stopped();
        check(writes == 0 && reads == 0 && created == 0 && mark.isEmpty());

        // An update without a reboot can leave the popup hidden. A failed restore is retried on the
        // next event and does not stop the worker from following the session.
        mark = "v1-14";
        music.hidden = true;
        music.micomLevel = 12;
        reject = true;
        request(healthyTicket = 2);
        settled();
        check(music.hidden && !mark.isEmpty() && count("cpvolshow ") == 3);
        reject = false;
        changed();
        await(false);
        settled();
        check(music.micomLevel == 12 && count("ev=2 ") == 1);
        int restored = writes;
        for (int ticket = 3; ticket < 6; ticket++) request(healthyTicket = ticket);
        changed();
        settled();
        request(0);
        stopped();
        check(writes == restored && !music.hidden && wrong == 0);

        // The marker is also undone without a session, as on service attach.
        mark = "v1-14";
        music.hidden = true;
        request(0);
        await(false);
        stopped();
        check(writes == restored + 1 && wrong == 0 && count("ev=1 ") == 0 && count("ev=3 ") == 0);
        // Popups that somebody else hid are not ours to change.
        music.hidden = true;
        request(healthyTicket = 6);
        settled();
        request(0);
        stopped();
        check(writes == restored + 1 && music.hidden && mark.isEmpty());

        // An OEM knob change between inspecting the stream and rechecking
        // the legacy claim must survive clearing the old popup bit.
        mark = "v1-14";
        final int[] seen = {0};
        onClaimRead = new Runnable(){public void run() {
            if (++seen[0] == 2) { music.micomLevel=38; music.knob=true; }
        }};
        check(new Port().apply(false,null)==RESTORED);
        onClaimRead=null;
        if (music.micomLevel!=38 || !music.knob || music.hidden || !mark.isEmpty())
            throw new AssertionError("restore overwrote OEM volume "+music.micomLevel);
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 1 && args[0].equals("shown")) {
            shown();
            return;
        }
        check(supported("NEEV.KOR.0000.V040.001.261103"));
        check(supported("CEEV.KOR.S5W_M.V039.001.260902"));
        check(!supported("") && !supported("NEEV.KOR.0000.V041.001.261103"));
        check(!supported("NEEV.KOR.ABCD.V040.001.261103"));
        check(!supported("NEEV.KOR.0000.USA.0000.V039.001.260902"));
        check(!supported(".KOR.S5W_M.V039.001.260902"));
        check(!supported("NEEV.KOR.0000.V040.001.261103\n"));
        Port port = new Port();
        CpMusicPanel yes = new CpMusicPanel() {
            public boolean current() { return true; }
            public boolean ready() { music.micomLevel = 45; return true; }
        };
        CpMusicPanel no = new CpMusicPanel() { public boolean ready() { return false; } };
        check(port.apply(true, no) == FAILED && writes == 0);
        music.hidden = true;
        check(port.apply(true, yes) == EXISTING && port.apply(false, null) == IDLE);
        check(music.hidden && writes == 0 && mark.isEmpty());
        for (int i = 0; i < 5; i++) {
            music = new StreamTypeParameter();
            switch (i) {
                case 0: music.channel++; break;
                case 1: music.type++; break;
                case 2: music.group++; break;
                case 3: music.volume++; break;
                case 4: music.name = "DiPOCALL"; break;
            }
            try { port.apply(true, yes); throw new AssertionError(); }
            catch (IllegalStateException expected) { check(writes == 0 && mark.isEmpty()); }
        }
        music = new StreamTypeParameter();
        deny = true;
        check(port.apply(true, yes) == FAILED && writes == 0);
        deny = false;
        reject = true;
        check(port.apply(true, yes) == FAILED && !music.hidden);
        check(port.apply(false, null) == RESTORED && mark.isEmpty());
        reject = false;
        onMark = new Runnable(){public void run() { music.micomLevel=43; }};
        check(port.apply(true, yes) == HIDDEN && music.hidden);
        onMark=null;
        if (music.micomLevel!=43) throw new AssertionError("hide overwrote OEM volume "+music.micomLevel);
        music.micomLevel = 12;
        music.knob = true;
        failNextRead = true;
        try { port.apply(false, null); throw new AssertionError(); }
        catch (IllegalStateException expected) { check(port.marked()); }
        // A replacement process has only the boot-scoped marker.
        request(0);
        await(false);
        check(music.micomLevel == 12 && music.knob);
        int baseline = writes;
        request(healthyTicket = 1);
        CpLayoutDiag.wide = true;
        DanpungProjectionOwner.music = true;
        settled();
        check(!music.hidden && baseline == writes);
        CpLayoutDiag.wide = false;
        media = true;
        changed();
        settled();
        check(!music.hidden && baseline == writes);
        DanpungProjectionOwner.music = false;
        CpLayoutDiag.wide = true;
        DCarPlayBridge.signal(3);
        settled();
        check(!music.hidden && baseline == writes && CpLayoutDiag.rechecks == 1);

        // The native grant cannot be borrowed from another connection.
        DanpungProjectionOwner.music = true;
        DCarPlayBridge.generation = 12;
        changed();
        settled();
        check(!music.hidden && baseline == writes);
        source = 12;
        changed();
        await(true);
        settled();
        int checks = DanpungProjectionOwner.reads, steps = DCarPlayBridge.passes, calls = reads;
        Thread.sleep(1600);
        check(writes == baseline + 1 && checks == DanpungProjectionOwner.reads);
        check(calls == reads && steps == DCarPlayBridge.passes);
        DCarPlayBridge.signal(2);
        settled();
        check(CpLayoutDiag.rechecks == 2 && checks == DanpungProjectionOwner.reads && calls == reads);

        DanpungProjectionOwner.music = false;
        changed();
        await(false);
        DanpungProjectionOwner.music = true;
        changed();
        await(true);
        media = false;
        changed();
        await(false);
        media = true;
        changed();
        await(true);
        DCarPlayBridge.generation = 0;
        DCarPlayBridge.signal(3);
        await(false);
        settled();
        check(writes == baseline + 6 && wrong == 0);

        // A camera/focus change arrives during the second get. Never write
        // that stale snapshot, even transiently. Burst updates are coalesced.
        final int blocked = reads + 2;
        onRead = new Runnable() {
            public void run() {
                if (reads != blocked) return;
                DanpungProjectionOwner.music = false;
                for (int i = 0; i < 500; i++) changed();
            }
        };
        DCarPlayBridge.generation = 12;
        DCarPlayBridge.signal(3);
        settled();
        onRead = null;
        check(!DanpungProjectionOwner.music && writes == baseline + 6 && mark.isEmpty());
        DanpungProjectionOwner.music = true;
        changed();
        await(true);
        settled();
        for (int i = 0; i < 500; i++) changed();
        settled();
        check(writes == baseline + 7);
        failNextRead = true;
        request(0);
        await(false);
        check(writes == baseline + 8 && wrong == 0);

        // The reader must not miss a reconnect racing its own teardown.
        request(healthyTicket = 2);
        await(true);
        request(0);
        request(healthyTicket = 3);
        settled();
        await(true);
        request(0);
        await(false);
        stopped();
        check(wrong == 0);

        // A delayed bridge does not start a timer. The first delivery from
        // that same live connection is enough to recover the reader.
        baseline = writes;
        int oldManagers = created;
        DCarPlayBridge.online = false;
        request(healthyTicket = 4);
        stopped();
        check(writes == baseline && !music.hidden);
        changed();
        stopped();
        check((created - oldManagers) == 0);
        DCarPlayBridge.online = true;
        changed();
        await(true);
        settled();
        request(0);
        await(false);
        stopped();
        check(writes == baseline + 2 && (created - oldManagers) == 2);

        // The last change may arrive while the offline worker is returning,
        // before its finally block clears the worker field.
        baseline = writes;
        int reports = CpLayoutDiag.rechecks;
        DCarPlayBridge.online = false;
        DCarPlayBridge.afterOffline = new Runnable() {
            public void run() {
                DCarPlayBridge.afterOffline = null;
                DCarPlayBridge.online = true;
                DCarPlayBridge.signal(2);
                changed();
            }
        };
        request(healthyTicket = 41);
        await(true);
        settled();
        check(CpLayoutDiag.rechecks == reports + 1);
        request(0);
        await(false);
        stopped();
        check(writes == baseline + 2);

        // A disconnect can arrive between claiming the property and writing
        // the OEM parameter. It must give up the claim without touching audio.
        baseline = writes;
        onMark = new Runnable() {
            public void run() { request(0); }
        };
        request(healthyTicket = 5);
        stopped();
        onMark = null;
        check(writes == baseline && !music.hidden && mark.isEmpty());
        // A third-party hide remains entirely owned by its original writer.
        music.hidden = true;
        request(healthyTicket = 6);
        settled();
        request(0);
        stopped();
        check(writes == baseline && music.hidden && mark.isEmpty() && wrong == 0);
    }
}
