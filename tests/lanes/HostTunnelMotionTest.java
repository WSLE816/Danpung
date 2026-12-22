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
            long lastPhone = DanpungGuide.AA.lastTbt;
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
                    && DanpungGuide.AA.lastTbt == lastPhone && receipt.equals(DanpungMainOwner.activeToken(1)),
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

    public static void main(String[] args) throws Exception {
        if (args.length > 0) {
            System.load(args[0]);
            nearTurn();
        }
        velocity();
        congestion();
        exits();
        livePhone();
        guards();
        oneMissingReply();
        resetEdge();
        System.out.println("HostTunnelMotionTest checks=" + checks);
    }
}
