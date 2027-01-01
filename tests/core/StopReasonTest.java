// SPDX-License-Identifier: GPL-3.0-or-later
package com.ev6.cpwl;

import static com.ev6.cpwl.OwnerRegressionSuite.*;
import android.bluetooth.BluetoothDevice;
import android.os.SystemProperties;
import android.util.Log;
import com.daudio.app.dipo.telechips.CarPlayReturn;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Every native CarPlay stop that Danpung asks for names its reason, and nothing else writes one. */
public final class StopReasonTest {
    private static final List<String> kept = new ArrayList<String>();

    private static void start() {
        reset(true);
        SystemProperties.set("persist.danpung.lane.log", "1");
        synchronized (Log.lines) { Log.lines.clear(); }
    }

    /** The cpstop rows as "op/ret/why" since the last call. */
    private static void rows(String reason, int stops, String... expected) {
        List<String> seen = new ArrayList<String>();
        synchronized (Log.lines) {
            for (String line : Log.lines) if (line.startsWith("cpstop ")) {
                kept.add(line);
                java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                        "cpstop v=2 seq=\\d+ op=(\\d) .* ret=(-?\\d+) ctl=.* stop=-?\\d+ why=(\\d+)").matcher(line);
                seen.add(m.matches() ? m.group(1) + "/" + m.group(2) + "/" + m.group(3) : line);
            }
            Log.lines.clear();
        }
        check(seen.equals(Arrays.asList(expected)), reason + " " + seen);
        check(cp.disconnects == stops, reason + " native stops " + cp.disconnects);
    }

    private static void session(String addr, String serial) {
        DanpungProjectionOwner.created(cp);
        DanpungProjectionOwner.handshake(addr);
        DanpungProjectionOwner.details(cp, serial, "02:00:00:00:00:01", "Phone", null);
        drain();
    }

    private static void ended() {
        DanpungProjectionOwner.finalized(cp, 1);
        dipo.active = false;
        DanpungProjectionOwner.status(cp, 0);
        drain();
    }

    private static void ask(String addr, String serial, int transfer) {
        DanpungProjectionOwner.actions.cancelConnectionPP(1, addr, serial, transfer);
    }

    private static void requested() {
        start();
        publishSession(A, IDA);
        ask(A, IDA, 1);
        drain();
        rows("asked by PhoneProjection", 1, "1/0/1");
        ended();
        rows("the end itself adds nothing", 1);

        // The same reason follows the whole retry sequence, also when the callback thread ends it.
        start();
        publishSession(A, IDA);
        cp.disconnectQueue.addAll(Arrays.asList(CarPlayReturn.NOT_FOUND, CarPlayReturn.NOT_FOUND, CarPlayReturn.OK));
        ask(A, IDA, 1);
        ask(A, IDA, 1);
        drain();
        advance(2000);
        ended();
        rows("retries", 3, "1/15/1", "8/-1/1", "3/15/1", "2/0/1", "3/0/1", "5/-1/1");

        start();
        publishSession(A, IDA);
        cp.disconnectQueue.add(CarPlayReturn.NOT_INITIALIZED);
        ask(A, IDA, 1);
        drain();
        advance(4000);
        rows("stock stop and deadline", 1, "1/17/1", "4/0/1", "6/-1/1");
        cp.disconnectQueue.add(CarPlayReturn.NOT_FOUND);
        ask(A, IDA, 1);
        drain();
        DanpungProjectionOwner.created(cp);
        rows("dropped by a new session", 2, "1/15/1", "7/-1/1");
    }

    private static void unpaired() {
        start();
        publishSession(A, IDA);
        cp.disconnectQueue.add(CarPlayReturn.NOT_FOUND);
        bond(A, BluetoothDevice.BOND_NONE, BluetoothDevice.BOND_BONDED);
        drain();
        ended();
        rows("pairing removed", 1, "1/15/2", "5/-1/2");
    }

    private static void refusedSessions() {
        // Cancelled after the approval, and the native session appears before the cancellation ran.
        start();
        Bridge.sBtcm.sppUp.add(A);
        DanpungProjectionOwner.actions.connectPP(1, A, IDA, 1);
        drain();
        ask(A, IDA, 1);
        DanpungProjectionOwner.created(cp);
        drain();
        rows("new session of a blocked phone", 1, "1/0/3");

        // Cancelled first; its native session starts late.
        start();
        Bridge.sBtcm.sppUp.add(A);
        DanpungProjectionOwner.actions.connectPP(1, A, IDA, 1);
        drain();
        ask(A, IDA, 1);
        drain();
        rows("cancelled target", 1, "1/0/1");
        session(A, IDA);
        rows("cancelled target started late", 2, "1/0/4");

        // Ended by the user; the phone comes back by itself 6.4 s later, as in a 1.0.2-r7 recording.
        start();
        publishSession(A, IDA);
        ask(A, IDA, 1);
        drain();
        ended();
        rows("first end", 1, "1/0/1");
        advance(6400);
        session(A, IDA);
        rows("blocked phone came back", 2, "1/0/5");
    }

    private static void androidAuto() {
        start();
        DanpungProjectionOwner.aaStatusOverride = 6;
        session(A, IDA);
        rows("AA active at the details", 1, "1/0/6");

        start();
        session(A, IDA);
        DanpungProjectionOwner.aaStatusOverride = 6;
        DanpungProjectionOwner.started(cp, 1);
        drain();
        rows("AA active at the start", 1, "1/0/7");

        start();
        session(A, IDA);
        DanpungProjectionOwner.aaStatusOverride = 6;
        cp.disconnectQueue.add(CarPlayReturn.NOT_INITIALIZED);
        DanpungProjectionOwner.started(cp, 1);
        drain();
        rows("AA active, stock stop", 1, "1/17/7", "4/0/7");
    }

    private static void wired() {
        start();
        Bridge.sUsb = true;
        DanpungProjectionOwner.created(cp);
        DanpungProjectionOwner.started(cp, 0);
        dipo.active = true;
        drain();
        ask(A, IDA, 0);
        drain();
        rows("wired session ended for a switch", 1, "1/0/8");
    }

    private static void notAsked() throws Exception {
        start();
        publishSession(A, IDA);
        ended();
        rows("the phone ended it", 0);
        publishSession(B, IDB);
        DanpungProjectionOwner.onThemeBootstrapFailed(false);
        drain();
        advance(5000);
        rows("the theme recovery is a Bluetooth detach, not a stop", 0);
    }

    private static void recordingOff() {
        start();
        SystemProperties.set("persist.danpung.lane.log", "0");
        publishSession(A, IDA);
        ask(A, IDA, 1);
        drain();
        rows("recording off", 1);
    }

    public static void main(String[] args) throws Exception {
        requested();
        unpaired();
        refusedSessions();
        androidAuto();
        wired();
        notAsked();
        recordingOff();
        FakeAutoOps logger = new FakeAutoOps() {
            public void log(String row) { System.out.println("AUTO " + row); }
        };
        for (int[] item : new int[][] {
            {0,1,3}, {1,0,0}, {4,3,0}, {4,4,1}, {4,5,1}, {4,0,1}, {4,0,2}, {4,0,0}, {5,0,0},
            {2,3,0}, {3,4,0}, {12,3,0}, {16,3,1}, {16,2,0}, {18,3,0}, {19,3,0},
            {20,0,0}, {20,1,0}, {20,3,115}
        }) DanpungProjectionOwner.AutoCarPlay.report(logger, 1, item[0], item[1], item[2]);
        for (String line : kept) System.out.println("ROW " + line);
    }
}
