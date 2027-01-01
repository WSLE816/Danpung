// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import android.os.Handler;
import android.os.SystemClock;
import android.os.SystemProperties;
import java.util.ArrayList;
import static kr.danpung.HostRouteFilterTest.*;

/** Virtual elapsed time. Drive the actual sampler, post-success owner and
 * packet parser. Never update the virtual car from a synthetic display. */
public final class HostTunnelMotionTest {
    private static final String KEY = "persist.danpung.tunnel";
    private static int checks;
    private static void require(boolean value, String label) {
        checks++;
        if (!value) throw new AssertionError(label + " at +" + (SystemClock.T - START));
    }

    private static void resetEdge() throws Exception {
        java.lang.reflect.Field f = DanpungTunnel.class.getDeclaredField("projection");
        f.setAccessible(true);
        f.set(null, null);
    }

    private static Manager begin(String policy, int d, int speed, boolean enabled) throws Exception {
        return begin(policy, d, speed, enabled, 3000);
    }

    private static Manager begin(String policy, int d, int speed, boolean enabled, int total) throws Exception {
        resetEdge();
        Manager m = manager(policy);
        useSyntheticSpeed();
        DanpungStandard.sample(speed, START);
        SystemProperties.P.put(KEY, enabled ? 1 : 0);
        m.turn(8, 2, 4);
        m.input(NavigationMessageTest.position(d, total), true, 0, 0, d);
        m.assertRight(d);
        return m;
    }

    private static Manager live(String policy, int d, int speed) throws Exception {
        Manager m = begin(policy, d, speed, true);
        edge(1, 1);
        require(queued() == 1, "fresh receipt arms on OEM entry");
        return m;
    }

    private static int queued() {
        int count = 0;
        for (Runnable r : Handler.Q) if (r instanceof DanpungTunnelDrive) count++;
        return count;
    }

    private static void tick(long t, int speed) { tick(t, speed, -1); }

    static void tick(long t, int speed, int gear) {
        SystemClock.T = START + t;
        if (speed != -2) DanpungStandard.sample(speed, SystemClock.T, gear);
        for (Runnable r : new ArrayList<Runnable>(Handler.Q)) {
            if (r instanceof DanpungTunnelDrive) {
                Handler.Q.remove(r);
                r.run();
            }
        }
        if (t % 5000L == 0) DanpungNavBridge.beat(SystemClock.T);
        require(queued() <= 1, "single tick");
    }

    private static void until(int end, int speed) {
        while (SystemClock.T < START + end) tick(SystemClock.T - START + 250, speed);
    }

    private static boolean active(Manager m) {
        return DanpungNav.snapshot(m, SystemClock.T) != null;
    }

    private static int last(Manager m) {
        ArrayList<float[]> calls = m.mClusterService.tbt;
        if (calls.isEmpty()) return m.visible;
        float[] a = calls.get(calls.size() - 1);
        return Math.round(a[3] * (a[6] == 1 ? 1000 : 1));
    }

    private static int hud(Manager m) {
        ArrayList<int[]> calls = m.mClusterService.hudDistances;
        if (calls.isEmpty()) return m.hud;
        int[] a = calls.get(calls.size() - 1);
        return a[0] == 1 ? 1000 * a[2] + 100 * a[1] : a[2];
    }

    private static void velocity() throws Exception {
        for (String policy : new String[]{"", P1, P2}) {
            Manager m = live(policy, 650, 72);
            String receipt = DanpungMainOwner.activeToken(1);
            long lastPhone = DanpungGuide.time(DanpungGuide.AA.wire,8);
            until(10000, 72);
            require(last(m) == 450 && hud(m) == 450, "200 m travelled, got " + last(m));
            until(20000, 36);
            require(last(m) == 349 && hud(m) == 349, "deceleration and carry");
            until(25000, 0);
            int stop = last(m);
            int writes = m.mClusterService.tbt.size();
            require(stop == 348, "stationary " + stop);
            until(30000, 0);
            require(last(m) == stop && writes == m.mClusterService.tbt.size(), "no parked repaint");
            until(45000, 54);
            require(last(m) == 125 && hud(m) == 125, "resume without duplicate travel " + last(m));
            require(active(m) && m.sent == 1 && DanpungTurn.emittedMeters == 650
                    && DanpungGuide.time(DanpungGuide.AA.wire,8) == lastPhone && receipt.equals(DanpungMainOwner.activeToken(1)),
                    "display only");
            require(queued() == 1, "active after ordinary gap");
            until(55000, 54);
            require(!active(m) && last(m) == 0 && hud(m) == 0 && queued() == 0, "passage blanks both");
            until(60000, 54);
            require(!active(m), "no resurrection");
        }
    }

    private static void congestion() throws Exception {
        Manager m = live("", 220, 0);
        until(190000, 0);
        require(active(m) && last(m) == 220 && m.mClusterService.tbt.isEmpty(), "over two minutes parked");
        for (int i = 1; i <= 6; ++i) {
            int t = 190000 + (i - 1) * 15000;
            until(t + 5000, 9);
            until(t + 15000, 0);
            require(last(m) == 220 - (25 * i / 2), "stop-go " + i + " got " + last(m));
        }
        until(340000, 9);
        require(!active(m) && last(m) == 0, "passed at crawl");
        m = live(P2, 500, 0);
        for (int i = 1; i <= 8; ++i) {
            until(i * 1000, 0);
            m.pos(500 - i * 15);
            require(m.visible == 500 && m.hud == 500 && m.meters == 500 - i * 15, "simulated phone stopped");
        }
        until(12000, 36);
        require(last(m) == 462, "move from stop " + last(m));
        m = live(P2, 4000, 60);
        SystemProperties.P.put(KEY + ".max", 1); // retired r6 settings
        SystemProperties.P.put(KEY + ".exit", 0);
        until(125000, 60);
        require(active(m) && queued() == 1, "inside after 125 seconds, no time budget");
        until(242000, 60);
        require(!active(m) && last(m) == 0, "actual distance ends a long turn");
        for (String policy : new String[]{"", P1, P2}) {
            m = live(policy, 990, 0);
            until(925000, 0);
            require(active(m) && queued() == 1 && last(m) == 990, "parked inside over 15 min");
            until(928000, 36);
            // 28.75 m integrated, with at most 5 m since the last 500 ms display tick.
            require(last(m) >= 962 && last(m) <= 967 && hud(m) == last(m),
                    "restart after long stop, got " + last(m));
            m.pos(962);
            require(m.sent == 2 && m.meters == 962, "fresh position after long tunnel needs no new STATE");
            m.turn(7, 1, 4); m.pos(85);
            require(m.visible == 85 && m.side == 1, "live branch after 15 min");
            DanpungNavBridge.navStatus(2);
            require(queued() == 0, "explicit end still releases even in tunnel");
        }
    }

    private static void exits() throws Exception {
        Manager m = live(P2, 2000, 60);
        until(35000, 60);
        edge(2, 0);
        int outsideWrites = m.mClusterService.tbt.size();
        until(36500, 60);
        require(outsideWrites == m.mClusterService.tbt.size(), "exit edge stops synthetic writes");
        until(45000, 60);
        require(!active(m) && queued() == 0, "outside regular gap");
        for (int sign : new int[]{-1, 1}) {
            m = live("", 900, 36);
            until(10000, 36);
            edge(2, 0);
            until(11000, 36);
            m.pos(790 + sign * 60);
            require(m.visible == 790 && m.hud == 790, "first discrepant fix");
            until(12000, 36);
            m.pos(780 + sign * 60);
            require(m.visible == 780, "second fix starts bounded rejoin");
            until(17000, 36);
            m.pos(730 + sign * 60);
            require(Math.abs(m.visible - (730 + sign * 30)) <= 2, "rejoin by phone observations " + m.visible);
            until(18000, 36);
            m.pos(720 + sign * 60);
            require(m.visible == 720 + sign * 60 && m.hud == m.visible && queued() == 0, "returned to phone");
        }
        m = live("", 900, 36);
        until(10000, 36);
        edge(2, 0);
        until(11000, 36);
        m.pos(210);
        until(12000, 36);
        m.pos(780);
        require(m.visible == 780 && queued() == 0, "one exit outlier then instant agreement");
        m = live("", 900, 36);
        until(10000, 36);
        edge(2, 0);
        until(11000, 36);
        m.pos(720);
        until(12000, 36);
        m.pos(710);
        until(12500, 36);
        edge(3, 1);
        until(22500, 36);
        require(last(m) >= 675 && last(m) <= 680 && hud(m) == last(m) && queued() == 1, "two tunnels, interrupted return " + last(m));
        edge(4, 0);
        until(25000, 36);
        edge(5, 1);
        until(30000, 36);
        require(last(m) >= 600 && last(m) <= 605 && hud(m) == last(m) && queued() == 1, "short road without fixes " + last(m));
        m = live("", 4000, 36);
        SystemProperties.P.put(KEY + ".max", 35);
        until(30000, 36);
        edge(2, 0);
        until(32000, 36);
        edge(3, 1);
        until(40000, 36);
        require(active(m) && queued() == 1, "second entry ignores legacy timer");
    }

    private static void livePhone() throws Exception {
        Manager m = live(P2, 1000, 54);
        for (int i = 1; i <= 35; ++i) {
            until(1000 * i, 54);
            m.pos(1000 - 15 * i);
            m.assertRight(1000 - 15 * i);
            require(m.visible == m.meters && m.hud == m.meters, "GPS phone wins");
        }
        until(45000, 54);
        require(last(m) == 325, "silence following live phone");
        m.turn(7, 1, 4);
        m.pos(85);
        require(m.side == 1 && m.meters == 85 && m.visible == 85, "branch replaces estimate");
        until(47000, 54);
        require(last(m) == 55, "new branch distance");
        DanpungNavBridge.navStatus(2);
        until(50000, 54);
        require(!active(m) && queued() == 0, "explicit cancellation wins");
        m = live("", 100, 60);
        until(10500, 60);
        require(last(m) == 0, "stale short arrow retired");
        m.pos(12);
        require(m.sent == 2 && m.visible == 12, "position without a second state after apparent passage");
        m = live("", 900, 36);
        for (int i = 1; i < 11; ++i) {
            until(i * 1000, 36);
            m.pos(900 - 20 * i);
        }
        require(m.visible >= 790 && m.visible <= 800 && m.meters == 700, "continuous disagreement");
    }

    // The wheels pass the turn at +1800. A next distance held by the route filter would let the tunnel estimate clear
    // the passed turn first.
    private static void turnInTunnel() throws Exception {
        for (String policy : new String[]{P1, P2}) for (int next : new int[]{1, 7}) {
            Manager m = begin(policy, 6, 12, true);
            until(1750, 12);
            time(1810, 12);
            m.pos(141);
            require(m.side == 2 && m.meters == 6, "next distance waits outside a tunnel");
            m = live(policy, 6, 12);
            until(1750, 12);
            time(1810, 12); // before the next 250 ms tunnel tick
            m.pos(141);
            require(m.side == 2 && m.meters == 141 && m.visible == 141, "no wait during the tunnel estimate");
            until(2810, 16);
            require(m.mClusterService.ahead.isEmpty() && m.visible == 141 && m.hud == 141 && queued() == 1,
                    "HUD arrow stays and the estimate goes on from the next distance");
            if (next == 1) m.turn(7, 1, 4);
            m.pos(136);
            require(m.side == (next == 1 ? 1 : 2) && m.meters == 136 && m.visible == 136, "next guidance in the tunnel");
            until(4000, 16);
            m.pos(131);
            require(m.meters == 131, "guidance goes on");
        }
    }

    /** The next estimate can start from the waiting distance only if the speed stayed known during the wait. */
    private static void silentAfterWait() throws Exception {
        for (String policy : new String[]{P1, P2}) for (int kmh : new int[]{6, 12, 20})
            for (int phase = 0; phase < 2000; phase += 250) for (int after = 10; after < 1000; after += 110) {
                int jump = 6 * 3600 / kmh + 10, deadline = jump + 2000;
                Manager m = begin(policy, 6, kmh, false);
                SystemProperties.P.put(KEY, 1);
                m.pos(5); m.pos(6);
                sampled(250, jump, phase, kmh);
                SystemClock.T = START + jump;
                m.pos(141);
                require(m.meters == 6, "next distance waits");
                SystemClock.T = START + jump + after;
                edge(1, 1);
                // The sampler is woken by the first request.
                if (queued() > 0) DanpungStandard.sample(kmh, SystemClock.T);
                String where = "speed " + kmh + " phase " + phase + " entry +" + after;
                sampled(((jump + after) / 250 + 1) * 250, deadline, phase, kmh);
                SystemClock.T = START + deadline;
                route();
                require(m.meters == 141 && queued() == 1, "estimate from the next distance, " + where);
                until(deadline / 250 * 250 + 6000, 36);
                require(last(m) > 60 && last(m) < 115 && hud(m) == last(m), "counts down, " + where + " " + last(m));
                for (float[] row : m.mClusterService.tbt) require(row[0] != 0, "main stays, " + where);
            }
        // Without the option nothing asks for the speed.
        Manager m = begin(P2, 6, 12, false);
        until(1750, 12);
        time(1810, 12);
        m.pos(141);
        edge(1, 1);
        require(m.meters == 6 && queued() == 0, "option off");
    }

    /** The phone repeats the turn, without a distance, while the next distance waits and the estimate runs. */
    private static void stateDuringWait() throws Exception {
        for (String policy : new String[]{P1, P2}) for (int at = 1300; at < 3000; at += 150) {
            Manager m = begin(policy, 6, 20, false);
            SystemProperties.P.put(KEY, 1);
            m.pos(5); m.pos(6);
            until(1000, 20);
            time(1100, 20);
            m.pos(141);
            require(m.meters == 6, "next distance waits");
            time(1120, 20);
            edge(1, 1);
            sampled(1250, at, 0, 20);
            SystemClock.T = START + at;
            m.turn(8, 2, 4);
            sampled((at / 250 + 1) * 250, 3000, 0, 20);
            SystemClock.T = START + 3100;
            route();
            require(m.meters == 141 && m.visible == 141, "the waiting distance is not lost, state at " + at + " " + m.meters);
            sampled(3250, 8000, 0, 36);
            require(last(m) > 80 && last(m) < 115, "counts down, state at " + at + " " + last(m));
            for (float[] row : m.mClusterService.tbt) require(row[0] != 0, "main stays, state at " + at);
        }
    }

    /** Speed as in the car: every two seconds, and every 250 ms only while an estimate runs. */
    private static void sampled(int from, int to, int phase, int speed) {
        for (int t = from; t <= to; t += 250) tick(t, queued() > 0 || (t - phase) % 2000 == 0 ? speed : -2);
    }

    private static void intact(Manager m, String where) {
        require(arrows(m).contains(5) && !arrows(m).contains(2), "HUD arrow stays, " + where + " " + arrows(m));
        for (float[] row : m.mClusterService.tbt) require(row[0] != 0, "main stays, " + where);
    }

    // The other order: the next distance already waits when the car enters the tunnel. The estimate starts from the turn
    // that the wheels have passed. It must not blank what the waiting distance replaces within two seconds anyway.
    private static void entryDuringWait() throws Exception {
        int counting = 0;
        for (String policy : new String[]{P1, P2}) for (int phase = 0; phase < 2000; phase += 250)
            for (int entry = 1820; entry < 2800; entry += 120) for (int next = 0; next < 3; next++) {
                Manager m = begin(policy, 6, 12, false);
                SystemProperties.P.put(KEY, 1);
                m.lists = true;
                m.pos(5); m.pos(6);
                sampled(250, 1750, phase, 12);
                SystemClock.T = START + 1810;
                m.pos(141);
                require(m.side == 2 && m.meters == 6, "next distance waits");
                SystemClock.T = START + entry;
                edge(1, 1);
                String where = "speed phase " + phase + " entry " + entry + " next " + next;
                int from = (entry / 250 + 1) * 250;
                // Silent phone, the same turn again, or the direction of the next turn.
                sampled(from, next == 0 ? 3750 : 2750, phase, 12);
                intact(m, where);
                if (next == 0) due(3811, 12);
                if (next == 2) m.turn(7, 1, 4);
                if (next != 0) { SystemClock.T = START + 2810; m.pos(136); }
                require(m.meters == (next == 0 ? 141 : 136) && m.visible > 120 && m.side == (next == 2 ? 1 : 2),
                        "next guidance " + where + " " + m.meters + "/" + m.visible);
                // Without a fresh speed no new estimate starts, and the distance waits for the phone.
                boolean counts = queued() == 1;
                until(9000, 36);
                require(counts ? last(m) < 110 && last(m) > 60 && hud(m) == last(m) : last(m) == m.meters,
                        "goes on from the next distance " + where + " " + last(m));
                intact(m, where);
                if (counts) counting++;
            }
        require(counting > 100, "estimates from the next distance " + counting);
        // One far value before the wheels reach the turn may be an error: it cannot hold back the clear.
        Manager m = live(P2, 6, 12);
        until(1500, 12);
        m.pos(141);
        until(2250, 12);
        require(m.meters == 6 && last(m) == 0 && hud(m) == 0, "passed turn cleared " + last(m));
    }

    /** An estimate ended because the wheels covered the distance. */
    private static boolean covered() {
        for (String line : android.util.Log.LINES) if (line.contains("tunnelmotion v=1 role=1 mode=6 ")) return true;
        return false;
    }

    // The waiting distance never comes to the display: the phone contradicts it, or says the old one again, and is silent
    // then. The estimate has already counted the passed turn down, so that must not stay until the car has driven on.
    private static void waitWithoutResult() throws Exception {
        int cleared = 0;
        for (String policy : new String[]{P1, P2}) for (int phase = 0; phase < 2000; phase += 250)
            for (int entry = 1120; entry < 2100; entry += 120) for (int next : new int[]{400, 6}) {
                Manager m = begin(policy, 6, 20, false);
                SystemProperties.P.put(KEY, 1);
                m.lists = true;
                m.pos(5); m.pos(6);
                sampled(250, 1000, phase, 20);
                SystemClock.T = START + 1110;
                m.pos(141);
                require(m.meters == 6, "next distance waits");
                SystemClock.T = START + entry;
                record(true);
                edge(1, 1);
                String where = "speed phase " + phase + " entry " + entry + " next " + next;
                sampled((entry / 250 + 1) * 250, 2000, phase, 20);
                boolean before = covered();
                if (before) require(m.mClusterService.tbt.isEmpty() && !arrows(m).contains(2), "nothing cleared, " + where);
                SystemClock.T = START + 2110;
                m.pos(next);
                require(m.meters == 6, "still the passed turn " + where);
                if (!before) continue;
                sampled(2250, 3000, phase, 20);
                due(3111, 20);
                sampled(3250, 3500, phase, 20);
                require(m.meters == 6 && last(m) == 0 && hud(m) == 0 && arrows(m).get(arrows(m).size() - 1) == 2,
                        "the passed turn goes " + where + " " + last(m) + " " + arrows(m));
                require(hudLines(2).size() == 1 && queued() == 0, "once " + hudLines(2));
                m.pos(100);
                require(m.visible == 100 && arrows(m).get(arrows(m).size() - 1) == 5, "the phone goes on " + where);
                cleared++;
            }
        require(cleared > 40, "cleared " + cleared);
    }

    private static void oneMissingReply() throws Exception {
        for (int reply : new int[]{-1, -2}) for (boolean round : new boolean[]{false, true}) {
            Manager m = live(P2, 525, 36);
            if (round) SystemProperties.set("persist.danpung.dist.round", "1");
            until(3000, 36); // let the actual formatter observe the chosen rounding mode
            require(DanpungStandard.rounding() == round, "active rounding mode");
            int mains = m.mClusterService.tbt.size(), huds = m.mClusterService.hudDistances.size();
            kr.danpung.dnative.HostPrimaryBridgeTest.Ack probe =
                    new kr.danpung.dnative.HostPrimaryBridgeTest.Ack(67, reply);
            try {
                until(3750, 36);
                require(probe.consumed, "missing ACK exercised " + probe.sent);
                require(m.mClusterService.tbt.size() == mains && m.mClusterService.hudDistances.size() == huds,
                        "no local fallback or unconfirmed HUD");
                if (reply == -2) {
                    require(queued() == 0, "generation change stops the tunnel writer");
                    continue;
                }
                require(queued() == 1, "one uncertain display must not stop the tunnel sampler");
                until(8000, 36);
                require(probe.sent.size() > 1 && probe.sent.get(1) < probe.sent.get(0),
                        "only resume on a distinct distance " + probe.sent);
                require(last(m) == (round ? 400 : 445) && hud(m) == 445, "resume from measured travel");
            } finally { probe.reset(); }
        }
    }

    private static void guards() throws Exception {
        Manager interrupted = live(P2, 160, 36);
        until(2000, 36);
        tick(2250, -1);
        require(queued() == 1 && last(interrupted) == 140, "one invalid speed keeps the sampling window");
        until(3000, 36);
        require(queued() == 1 && last(interrupted) == 135, "never integrate across an invalid speed");
        for (int failure : new int[]{-1, -2, 511}) {
            Manager m = live(P2, 3000, 60);
            until(35000, 60);
            int before = last(m);
            until(40000, failure);
            require(!active(m) && queued() == 0, "invalid speed cannot extend");
            for (float[] row : m.mClusterService.tbt)
                require(row[0] == 0 || row[3] >= before / 1000f, "no extrapolated motion");
        }
        Manager m = live(P2, 3000, 60);
        tick(35000, 60);
        require(!active(m), "missing heartbeat cannot infer travel");
        m = live(P2, 1500, 60);
        until(5000, -1);
        until(30000, 60);
        require(active(m), "ordinary gap while speed unavailable");
        until(35000, 60);
        require(!active(m), "no extension without motion history");
        m = live(P2, 3100, 60);
        until(35000, 60);
        SystemProperties.P.put("sys.danpung.accstop", 1);
        until(40000, 60);
        require(!active(m) && queued() == 0, "ignition boundary");
        m = live("", 900, 36);
        until(2000, 36);
        int count = m.mClusterService.tbt.size();
        DanpungMainOwner.sent(2);
        until(10000, 36);
        require(count == m.mClusterService.tbt.size() && queued() == 0, "no stale peer writer");
        m = live(P2, 900, 36);
        until(2000, 36);
        DanpungNavBridge.unconfirmed(m);
        require(queued() == 0, "unconfirmed receipt");
        for (boolean off : new boolean[]{false, true}) {
            m = begin("", 900, 36, !off);
            edge(1, off ? 1 : 0);
            until(20000, 36);
            require(!active(m) && queued() == 0, "disabled or first outside notification");
        }
        m = begin(P2, 900, 36, true);
        until(5000, 36);
        edge(1, 1);
        require(queued() == 0, "old pre-entry fix");
        until(6000, 36);
        m.pos(840);
        require(queued() == 1, "fresh in-tunnel position");
        SystemProperties.P.put(KEY, 0);
        until(7000, 36);
        require(queued() == 0, "disable immediately");
    }

    /** AA only. Feed real speed/gear samples even while the phone has sent only a name. */
    static void splitApproach() throws Exception {
        for (String policy : new String[]{P1, P2}) for (String which : new String[]{
                "control", "unpaired", "redraw", "repeat", "short", "position", "gear", "gap", "other",
                "late", "late-cp"}) {
            resetEdge();
            HostGpmModel m = HostGpmModel.start(policy);
            SystemProperties.P.put(KEY, 0);
            SystemClock.T = HostGpmModel.START + 1000;
            DanpungStandard.sample(16, SystemClock.T, 0);
            m.state(NavigationMessageTest.state(HostSameTurnTest.step(8, "turn", true)), "turn", 2, 4);
            int d = which.equals("short") ? 6 : 24;
            SystemClock.T += 10;
            DanpungStandard.sample(16, SystemClock.T, 0);
            m.position(HostSameTurnTest.position(d, 5, 37), d);
            int start = m.mClusterService.tbt.size();
            long deadline = 2000 + DanpungRoutePolicy.current().pairMs;
            require(queued() == 1, "final turn armed");
            for (int t = 1250; t <= 8000; t += 250) {
                SystemClock.T = HostGpmModel.START + t;
                if (!which.equals("gap") || t < 2250 || t >= 3750)
                    DanpungStandard.sample(16, SystemClock.T, which.equals("gear") && t == 2250 ? 2 : 0);
                if (!which.equals("control") && (t == 2000 || which.equals("repeat") && t % 2000 == 0))
                    m.state(NavigationMessageTest.state(HostSameTurnTest.step(2, "road", true)), "road", 3, 2);
                if (which.equals("position") && t == 2500) m.position(HostSameTurnTest.position(18, 4, 30), 18);
                if (which.equals("other") && t == 2500) DanpungMainOwner.sent(2);
                if (which.equals("late-cp") && t == 7750) DanpungMainOwner.sent(2);
                if (which.equals("redraw") && t == 5000) m.draw();
                for (Runnable task : new ArrayList<Runnable>(Handler.Q)) {
                    if (task instanceof DanpungAaRoute || task instanceof DanpungTunnelDrive
                            || task instanceof DanpungApproach || task instanceof DanpungResend) {
                        Handler.Q.remove(task);
                        task.run();
                    }
                }
                require(queued() <= 1, "one approach timer");
                if (!which.equals("control") && !which.equals("position") && t < deadline)
                    require(m.mClusterService.tbt.size() == start, "no output during pair wait " + which);
                if (t == 5500 && (which.equals("unpaired") || which.equals("redraw") || which.equals("repeat")))
                    require(m.main().endsWith("/7"), "count motion exactly once " + which + " " + m.main());
            }
            if (which.equals("gear") || which.equals("gap") || which.equals("other"))
                require(m.mClusterService.tbt.size() == start, "cancel during wait " + which);
            else if (which.equals("position"))
                require(m.main().equals("13/0/18"), "paired position wins " + m.main());
            else
                require(m.main().equals("0/0/0") && m.mClusterService.hudDistances.get(
                        m.mClusterService.hudDistances.size() - 1)[2] == 0, "passage " + which + " " + m.main());
            require(queued() == 0, "approach finished " + which);
            // The car passed the old turn before a position arrived for the
            // buffered road. It can complete that road, but not displace CP.
            if (which.equals("late") || which.equals("late-cp")) {
                boolean cp = which.equals("late-cp");
                int sent = m.mClusterService.tbt.size(), names = m.names.size();
                for (int meters : new int[]{18, 14, 10}) {
                    if (meters != 18) m.go(SystemClock.T - HostGpmModel.START + 1000, 16);
                    m.position(HostSameTurnTest.position(meters, meters == 18 ? 4 : 2, meters + 12), meters);
                    require(m.main().equals(cp ? "0/0/0" : "13/0/" + meters),
                            "late position after passage " + which + " " + m.main());
                    require(DanpungMainOwner.ownsActive(cp ? 2 : 1), "late position ownership " + which);
                    if (cp) require(m.mClusterService.tbt.size() == sent && m.names.size() == names,
                            "the earlier road cannot draw over CP");
                }
            }
            if (which.equals("control") || which.equals("redraw")) {
                int sent = m.mClusterService.tbt.size(), names = m.names.size();
                m.draw();
                m.turn();
                require(m.mClusterService.tbt.size() == sent && m.names.size() == names,
                        "queued draw cannot revive passed turn " + which);
                SystemClock.T += 500;
                DanpungStandard.sample(16, SystemClock.T, 0);
                if (which.equals("control")) {
                    m.position(HostSameTurnTest.position(20, 5, 35), 20);
                    require(m.main().endsWith("/20"), "a real new position can reclaim the turn");
                } else {
                    m.state(NavigationMessageTest.state(HostSameTurnTest.step(7, "next", true)), "next", 1, 4);
                    m.position(HostSameTurnTest.position(250, 25, 5000), 250);
                    require(m.main().equals("13/270/250"), "a new turn can follow passage " + m.main());
                }
            }
        }
    }

    static void withoutNative(String policy) throws Exception {
        Manager m = begin(policy, 24, 16, true, 37);
        for (int t = 250; t <= 7000; t += 250) tick(t, 16, 0);
        check(queued() == 0 && last(m) == 24 && hud(m) == 24 && m.mClusterService.tbt.isEmpty(),
                "no estimated turn or passage without DAA");
        m.pos(18);
        check(last(m) == 18 && hud(m) == 18, "real distance still reaches both displays without DAA");
    }

    private static void nearTurn() throws Exception {
        for (String policy : new String[]{P1, P2}) {
            for (int total : new int[]{23, 101, 3000}) {
                Manager mid = begin(policy, 24, 16, true, total);
                require(queued() == 0 && last(mid) == 24, "contradictory or distant total");
            }
            Manager m = begin(policy, 24, 16, false, 37);
            for (int t = 250; t <= 1750; t += 250) tick(t, 16, 0);
            require(last(m) == 24 && hud(m) == 24, "short normal phone interval");
            tick(2000, 16, 0);
            require(last(m) == 17 && hud(m) == 17, "first measured displacement");
            for (int t = 2250; t <= 6000; t += 250) tick(t, 0, 0);
            require(last(m) == 16 && hud(m) == 16, "queue does not advance");
            m.pos(19);
            require(last(m) == 16 && m.visible == 19 && m.hud == 19, "real position takes priority");

            m = begin(policy, 24, 16, true, 37);
            for (int t = 250; t <= 7000; t += 250) tick(t, 16, 0);
            require(last(m) == 0 && hud(m) == 0 && queued() == 0, "passed ordinary turn clears both");
            m = begin(policy, 24, 16, true, 37);
            record(true);
            for (int t = 250; t <= 7000; t += 250) tick(t, 16, 0);
            require(hudLines(2).size() == 1 && hudLines(2).get(0).startsWith("tunnelhud v=1 role=1 ev=2 near=1 d=0 raw=24 "),
                    "near turn " + hudLines(2));
            require(hudLines(1).get(0).startsWith("tunnelhud v=1 role=1 ev=1 near=1 d=17 raw=24 "), "near distance");
            m.pos(20);
            require(hudLines(3).size() == 1 && hudLines(3).get(0).startsWith("tunnelhud v=1 role=1 ev=3 near=1 d=20 raw=20 "),
                    "near turn shown again " + hudLines(3));
            for (float[] row : m.mClusterService.tbt)
                require(row[0] != 3, "ordinary turn never becomes arrival");

            for (int gear : new int[]{-1, 1, 2}) {
                m = begin(policy, 24, 16, true, 37);
                for (int t = 250; t <= 5000; t += 250) tick(t, 16, gear);
                require(m.mClusterService.tbt.isEmpty() && queued() == 0, "unknown, P and R stop estimates");
            }
            m = begin(policy, 24, 16, true, 37);
            tick(250, 16, 0); tick(500, 16, 0);
            edge(1, 1);
            until(3000, 16);
            require(last(m) < 24 && queued() == 1, "OEM tunnel takes over once");
        }
        Manager m = begin("", 24, 16, true, 37);
        require(queued() == 0 && last(m) == 24, "disabled filter leaves near turn intact");
    }

    /** The default setting: the log switch is off, only the bounded numeric lines are kept. */
    private static void record(boolean on) {
        SystemProperties.P.put("sys.danpung.recent", on ? 1 : 0);
        DanpungLog.reset();
        android.util.Log.LINES.clear();
    }

    private static ArrayList<String> hudLines(int event) {
        ArrayList<String> found = new ArrayList<String>();
        for (String line : android.util.Log.LINES)
            if (line.startsWith("I/DanpungTheme: tunnelhud v=1 role=1 ev=" + event + " ")) found.add(line.substring(16));
        return found;
    }

    private static void only(String expected) {
        require(hudLines(2).equals(java.util.Collections.singletonList(expected)), "clear line " + hudLines(2));
    }

    /** The phone still reports 75 m one second before the wheels reach 0. */
    private static Manager contradictedPassage() throws Exception {
        Manager m = live(P2, 100, 60);
        m.lists = true;
        record(true);
        for (int i = 1; i <= 5; i++) { until(i * 1000, 60); m.pos(100 - i * 5); }
        until(7000, 60);
        return m;
    }

    /** One second after the clear the phone goes on with 60 m to the same turn. Also run by test_roundtrip_tunnel.py. */
    static Manager shownAgain() throws Exception {
        Manager m = contradictedPassage();
        m.pos(60);
        return m;
    }

    private static ArrayList<Integer> arrows(Manager m) {
        ArrayList<Integer> sizes = new ArrayList<Integer>();
        for (byte[] list : m.mClusterService.ahead) sizes.add(list.length);
        return sizes;
    }

    /** GPM sends the HUD arrow only when it changed, and it does not know that the estimate blanked it. */
    private static void arrowReturns() throws Exception {
        for (int next = 0; next < 3; next++) {
            Manager m = contradictedPassage();
            require(arrows(m).equals(java.util.Arrays.asList(5, 2)), "arrow, then blank " + arrows(m));
            // The same turn again, a later step with the same arrow, and a turn to the other side.
            if (next == 1) m.input(NavigationMessageTest.state(NavigationMessageTest.step(8, "other road")), false, 2, 4, -1);
            if (next == 2) m.turn(7, 1, 4);
            m.pos(next == 0 ? 60 : 800);
            require(m.visible > 0 && arrows(m).equals(java.util.Arrays.asList(5, 2, 5)),
                    "the arrow comes back with the main " + next + " " + arrows(m));
            m.pos(next == 0 ? 55 : 795);
            require(arrows(m).size() == 3, "only once " + arrows(m));
        }
        // Without a new distance of the phone nothing comes back.
        Manager m = contradictedPassage();
        until(20000, 60);
        require(last(m) == 0 && m.sent == 6 && arrows(m).equals(java.util.Arrays.asList(5, 2)), "a passed turn stays away " + arrows(m));
        // A reroute or an end discards the passed turn. A late drawing does not bring its arrow back, the next turn does.
        for (int status = 2; status <= 3; status++) {
            m = contradictedPassage();
            DanpungNavBridge.navStatus(status);
            m.onNextTurnDistance(60, 60, 1);
            require(arrows(m).equals(java.util.Arrays.asList(5, 2)), "discarded after status " + status + " " + arrows(m));
            m.input(NavigationMessageTest.state(NavigationMessageTest.step(8, "new road")), false, 2, 4, -1);
            m.pos(300);
            require(arrows(m).equals(java.util.Arrays.asList(5, 2, 5)), "new route after status " + status + " " + arrows(m));
        }
        // The turn is passed again after it came back: blank again, once.
        m = contradictedPassage();
        m.pos(20);
        until(10000, 60);
        require(last(m) == 0 && hud(m) == 0 && arrows(m).get(arrows(m).size() - 1) == 2,
                "the second passage blanks the arrow too " + arrows(m));
        // Without the field everything else goes on and only the arrow stays away, as before.
        noCache = true;
        try { m = contradictedPassage(); }
        finally { noCache = false; }
        m.pos(60);
        require(m.visible == 60 && m.hud == 60 && queued() == 1 && arrows(m).equals(java.util.Arrays.asList(5, 2))
                && hudLines(3).size() == 1 && hudLines(3).get(0).contains(" list=0 "), "no field " + arrows(m));
    }

    /** A turn at 6 m and 20 km/h, cleared by the estimate in a tunnel. The arrow was sent once before. */
    private static Manager passed(String policy) throws Exception {
        Manager m = live(policy, 6, 20);
        m.lists = true;
        m.pos(6);
        until(1500, 20);
        require(last(m) == 0 && arrows(m).equals(java.util.Arrays.asList(5, 2)), "arrow, then blank " + arrows(m));
        return m;
    }

    /**
     * Some phones keep sending one small distance of a turn while the car moves on (a recorded drive: 8 m, 40 times in
     * 48 s). Every repeat brings the main back for a new estimate, and that clears it again. The arrow must not blink
     * with it.
     */
    private static void repeatedDistance() throws Exception {
        for (String policy : new String[]{"", P1, P2}) {
            for (int other = 0; other < 2; other++) {
                Manager m = passed(policy);
                record(true);
                for (int i = 2; i <= 20; i++) { until(i * 1000, 20); m.pos(6 - other * (i % 2)); }
                int clears = hudLines(2).size();
                require(clears > 5 && arrows(m).size() == clears + 2, "the estimate goes on clearing " + arrows(m));
                require(java.util.Collections.frequency(arrows(m), 5) == 1, "no arrow blinks " + arrows(m));
                require(m.visible == 6 && m.hud == 6, "main and HUD distance as before");
                require(hudLines(3).get(0).contains(" list=0 "), "recorded " + hudLines(3));
                // A distance that stays longer brings the arrow back, once.
                m.pos(60); m.pos(60); m.pos(58);
                require(m.visible == 58 && java.util.Collections.frequency(arrows(m), 5) == 2
                        && arrows(m).get(arrows(m).size() - 1) == 5, "a new distance " + arrows(m));
            }
            // The next step is another turn, whatever its distance.
            Manager m = passed(policy);
            m.input(NavigationMessageTest.state(NavigationMessageTest.step(8, "other road")), false, 2, 4, -1);
            m.pos(6);
            require(m.visible == 6 && arrows(m).equals(java.util.Arrays.asList(5, 2, 5)), "next step " + arrows(m));
            // Standing just before the turn: the main stays, and so does the arrow.
            m = passed(policy);
            until(2000, 0);
            m.pos(6);
            require(arrows(m).equals(java.util.Arrays.asList(5, 2, 5)), "standing " + arrows(m));
            // Outside the tunnel nothing clears the turn again. A main that stays gets its arrow after three seconds.
            m = passed(policy);
            edge(2, 0);
            for (int i = 2; i <= 8; i++) {
                until(i * 1000, 20);
                m.pos(6);
                require(last(m) == 0 && m.visible == 6 && arrows(m).size() == (i < 5 ? 2 : 3), "outside " + i + " " + arrows(m));
            }
        }
    }

    /** What reached the HUD during an estimate, and what the phone last said when the turn was cleared. */
    private static void hudRecords() throws Exception {
        Manager m = contradictedPassage();
        require(last(m) == 0 && hud(m) == 0, "computed passage");
        only("tunnelhud v=1 role=1 ev=2 near=0 d=0 raw=75 age=1000 heard=1000 list=1 dist=1 main=1");
        // The turn comes back on the main display, with its HUD distance and its HUD arrow.
        m = shownAgain();
        m.pos(55);
        require(m.visible == 55 && m.hud == 55, "main and HUD distance");
        require(hudLines(3).equals(java.util.Collections.singletonList(
                "tunnelhud v=1 role=1 ev=3 near=0 d=60 raw=60 age=1000 heard=0 list=1 dist=0 main=1")),
                "one line for the first main " + hudLines(3));
        // Another turn is not the cleared one.
        m = contradictedPassage();
        m.turn(7, 1, 4); m.pos(60);
        m.turn(8, 2, 4); m.pos(200);
        require(hudLines(3).isEmpty(), "different turn " + hudLines(3));
        // The phone's last distance stays known after the 15 s for which it counts as fresh.
        m = live(P2, 650, 72);
        record(true);
        until(40000, 72);
        only("tunnelhud v=1 role=1 ev=2 near=0 d=0 raw=650 age=32500 heard=32500 list=1 dist=1 main=1");
        for (String line : hudLines(1)) require(line.contains(" raw=650 "), "last phone distance " + line);
        // The same distance again is heard, but it is not a new distance.
        m = live(P2, 100, 60);
        record(true);
        until(3000, 60);
        m.pos(100);
        until(7000, 60);
        only("tunnelhud v=1 role=1 ev=2 near=0 d=0 raw=100 age=6000 heard=3000 list=1 dist=1 main=1");
        // A silent phone. Each second at most one HUD distance, only for a changed value.
        m = live(P2, 100, 60);
        record(true);
        until(7000, 60);
        only("tunnelhud v=1 role=1 ev=2 near=0 d=0 raw=100 age=6000 heard=6000 list=1 dist=1 main=1");
        ArrayList<String> sent = hudLines(1);
        require(sent.size() == 5 && m.mClusterService.hudDistances.size() == 10, "one line per second " + sent
                + " of " + m.mClusterService.hudDistances.size());
        require(sent.get(0).equals("tunnelhud v=1 role=1 ev=1 near=0 d=75 raw=100 age=1500 heard=1500 list=0 dist=1 main=1"),
                "first HUD distance " + sent.get(0));
        // Parked: nothing is sent, so nothing is recorded. Rounded values are recorded as the HUD got them.
        m = live(P2, 1500, 60);
        until(3000, 60);
        until(4000, 0);
        record(true);
        until(60000, 0);
        require(hudLines(1).isEmpty() && hudLines(2).isEmpty(), "no line while parked");
        m = live(P2, 1500, 60);
        record(true);
        until(1500, 60);
        require(hudLines(1).size() == 1 && hudLines(1).get(0).contains(" d=" + hud(m) + " raw=1500 "),
                "HUD value " + hud(m) + " " + hudLines(1));
        // A failed HUD call is a line of its own and still ends the estimate as before.
        for (boolean clear : new boolean[]{false, true}) {
            m = live(P2, 100, 60);
            record(true);
            if (clear) until(5750, 60);
            java.lang.reflect.Field field = HostCpStandardTest.FakeCluster.class.getDeclaredField("hudDistances");
            field.setAccessible(true);
            field.set(m.mClusterService, null);
            until(7000, 60);
            String line = clear ? hudLines(2).get(0) : hudLines(1).get(0);
            require(line.contains(clear ? " list=1 dist=-1 main=1" : " list=0 dist=-1 main=1"), "failed HUD call " + line);
            require(queued() == 0 && hudLines(clear ? 2 : 1).size() == 1, "estimate ended once");
        }
        // Another phone owns the cluster, or the numeric records are off.
        m = live(P2, 100, 60);
        record(true);
        until(5000, 60);
        DanpungMainOwner.sent(2);
        until(7000, 60);
        require(hudLines(2).isEmpty() && !hudLines(1).isEmpty(), "no clear claimed for a peer");
        m = live(P2, 100, 60);
        record(false);
        until(7000, 60);
        require(last(m) == 0 && android.util.Log.LINES.isEmpty(), "records off");
    }

    private static final class Handoff extends DanpungTunnelDrive {
        boolean successor, declined;
        Manager replacement;
        boolean submitted;
        int cleared;
        Handoff() { super(1, DanpungLane.class); }
        boolean owns(Object receiver,Object cluster) { return true; }
        int[] format(int meters) { return new int[]{13,90,2,0}; }
        int submit(Object cluster,int[] turn,float d,int unit,int error) {
            if (replacement!=null && !submitted) {
                submitted=true;
                try {
                    preview(replacement,false,480,SystemClock.T,0,SystemClock.T);
                    sent(replacement,cluster,480,SystemClock.T,SystemClock.T);
                } catch(Exception e) {throw new AssertionError(e);}
            }
            return 0;
        }
        boolean replaced() { successor=true; return true; }
        void passage(Object receiver,Object cluster,int[] done) { cleared++; }
        void forget() { }
    }

    private static void reentrantPhoneReceipt() throws Exception {
        Manager m=live(P2,140,36);
        ((DanpungTunnelDrive)DanpungTunnel.listener).cancel();
        Handoff trial=new Handoff();
        trial.replacement=m;
        try {
            int hudBefore=m.mClusterService.hudDistances.size();
            trial.preview(m,false,140,SystemClock.T,0,SystemClock.T);
            trial.sent(m,m.mClusterService,140,SystemClock.T,SystemClock.T);
            for(int ms=250;ms<=5000 && !trial.submitted;ms+=250) tick(ms,36);
            int hudAfter=m.mClusterService.hudDistances.size();
            int kept=trial.override(SystemClock.T);
            require(trial.submitted && kept==480 && hudBefore==hudAfter && queued()==1,
                    "reentrant position must win, kept="+kept+" stale HUD writes="+(hudAfter-hudBefore));
        } finally { trial.cancel(); }
    }

    private static void declinedHandoffWait() throws Exception {
        Manager m=live(P2,40,36);
        ((DanpungTunnelDrive)DanpungTunnel.listener).cancel();
        Handler original=DanpungGuide.handler;
        final Handoff trial=new Handoff();
        try {
            DanpungGuide.handler=new Handler(android.os.Looper.getMainLooper()) {
                public boolean postDelayed(Runnable r,long delay) {
                    if (r==trial && trial.successor) { trial.declined=true; return false; }
                    return super.postDelayed(r,delay);
                }
            };
            trial.preview(m,false,40,SystemClock.T,0,SystemClock.T);
            trial.sent(m,m.mClusterService,40,SystemClock.T,SystemClock.T);
            require(queued()==1,"test timer armed");
            until(6000,36);
            require(trial.declined,"handoff timer rejection exercised");
            require(trial.cleared==0 && queued()==0,"rejected timer cannot clear the successor "+trial.cleared);
        } finally { trial.cancel();DanpungGuide.handler=original; }
    }

    private static void moduleOff() throws Exception {
        Manager m = live(P2, 160, 36);
        until(2000, 36);
        int before = m.mClusterService.tbt.size();
        require(before > 0 && last(m) == 140, "confirmed estimate before DLanes off");
        HostNativeRunner.lanes().enable(false);
        try {
            tick(2250, 36);
            require(queued() == 0 && m.mClusterService.tbt.size() == before,
                    "lost module stops the timer without a synthetic clear");
            m.pos(118);
            require(m.visible == 118 && m.hud == 118 && queued() == 0, "base guidance while DLanes off");
        } finally {
            HostNativeRunner.lanes().enable(true);
        }
        tick(2500, 36);
        require(queued() == 0 && m.mClusterService.tbt.size() == before, "no replay on re-enable");
        m.pos(112);
        until(4500, 36);
        require(queued() == 1 && last(m) == 92 && hud(m) == 92, "fresh position restarts motion");
    }

    public static void main(String[] args) throws Exception {
        if (args.length > 0) System.load(args[0]);
        splitApproach();
        nearTurn();
        velocity();
        congestion();
        exits();
        livePhone();
        turnInTunnel();
        entryDuringWait();
        waitWithoutResult();
        silentAfterWait();
        stateDuringWait();
        guards();
        oneMissingReply();
        arrowReturns();
        repeatedDistance();
        hudRecords();
        reentrantPhoneReceipt();
        declinedHandoffWait();
        moduleOff();
        resetEdge();
        System.out.println("HostTunnelMotionTest checks=" + checks);
    }
}
