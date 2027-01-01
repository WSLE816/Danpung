// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import java.util.Arrays;
import kr.danpung.dnative.DLanesBridge;

/** No Android stubs. The same test can run against a restored app with
 * DLanes enabled, without DAA or an active projection session. */
public final class HostTunnelDistanceTest {
    private static int checks;
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("motion #" + checks);
        checks++;
    }

    private static void irregular() {
        java.util.Random random = new java.util.Random(10106L);
        DanpungTunnelDistance d = new DanpungTunnelDistance();
        // Repeatedly reuse the same controller, including after a rejoin.
        for (int route = 0; route < 40; route++) {
            long t = 5000000000L + route * 500000L;
            int base = 30000 + random.nextInt(5000);
            d.start(base, t);
            int speed = 0;
            d.sample(t, speed);
            long twice = 0;
            for (int i = 0; i < 500; i++) {
                int dt = 130 + random.nextInt(321);
                int next = (i / 55) % 2 == 0 ? 0 : random.nextInt(145);
                twice += (speed + next) * dt;
                t += dt;
                if (i % 113 == 1) d.edge(t);
                if (i % 113 == 5) d.edge(-1);
                d.sample(t, next);
                d.sample(t, 160);
                d.sample(t - 1, -1);
                int mode = d.mode(t);
                check(!d.terminal() && mode < DanpungTunnelDistance.MISSING);
                check(d.left() == base - twice / 7200 && d.moved() == twice / 7200);
                check(d.kmh() == next && d.inside() == (i % 113 == 0 || i % 113 >= 5));
                speed = next;
            }
        }
    }

    private static void failure() {
        DanpungTunnelDistance d = new DanpungTunnelDistance();
        d.start(500, 1);
        d.sample(1, 72);
        d.sample(501, 72);
        d.sample(751, -1);
        d.sample(1001, 180);
        check(d.left() == 490);
        d.sample(1251, 180);
        check(d.left() == 478);
        check(d.mode(2252) == DanpungTunnelDistance.MISSING && d.terminal());
        d.sample(2253, 200);
        check(d.left() == 478);
        check(d.fix(400, 2254, 2254) < 0 && d.terminal());
        d.start(10, 1);
        d.sample(1, 36);
        d.sample(1001, 36);
        check(d.mode(1001) == DanpungTunnelDistance.PASSAGE);
        d.start(20, 2000);
        d.sample(2000, 0);
        check(d.mode(1999) == DanpungTunnelDistance.CLOCK);
        d.start(20, 2000);
        d.sample(2000, 0);
        d.edge(2000);
        check(d.mode(2000) == DanpungTunnelDistance.EXIT && !d.inside());
    }

    private static void queued() {
        DanpungTunnelDistance d = new DanpungTunnelDistance();
        d.start(800, 1);
        d.sample(1, 0);
        for (int i = 1; i <= 480; i++) {
            long now = 1L + i * 250L;
            d.sample(now, 0);
            if (i % 4 == 0) check(d.fix(800 - i, now, now) == 800);
            check(d.left() == 800 && d.kmh() == 0 && !d.terminal());
        }
        check(d.inside() && d.moved() == 0);
        d.sample(120251, 72);
        check(d.left() == 798);
        d.edge(120251);
        d.sample(120501, 72);
        check(d.fix(650, 120501, 120501) == 793);
        d.sample(120751, 72);
        check(d.fix(645, 120751, 120751) == 788);
        check(d.mode(120751) == DanpungTunnelDistance.REJOIN);
        for (int i = 1; i <= 8; i++) d.sample(120751 + 250 * i, 72);
        check(!d.terminal() && d.left() == 748);
        check(d.fix(605, 122751, 122751) == 677);
        d.sample(123001, 72);
        check(d.fix(600, 123001, 123001) == -1 && d.left() == 600 && d.terminal());
    }

    private static void frames() {
        for (int n : new int[]{0, 23, 25, 512}) {
            int[] bad = new int[n];
            Arrays.fill(bad, 713);
            int[] original = bad.clone();
            check(DLanesBridge.tunnelMotion(bad, 0, 180, 100, 100) == -2 && Arrays.equals(bad, original));
        }
        check(DLanesBridge.tunnelMotion(null, 0, 180, 100, 100) == -2);
        int[] frame = new int[24];
        check(DLanesBridge.tunnelMotion(frame, 3, 0, 100, 100) == -2);
        check(DLanesBridge.tunnelMotion(frame, 0, 180, 100, 100) == 0);
        int[] saved = frame.clone();
        check(DLanesBridge.tunnelMotion(frame, -1, 0, 0, 0) == -2 && Arrays.equals(frame, saved));
        check(DLanesBridge.tunnelMotion(frame, 0, 1000001, 0, 0) == -2 && Arrays.equals(frame, saved));

        // The old owner crosses a low-word rollover while another one is stationary.
        DanpungTunnelDistance a = new DanpungTunnelDistance(), b = new DanpungTunnelDistance();
        long t = (1L << 32) - 250;
        a.start(15, t);
        b.start(75, t);
        a.sample(t, 72);
        b.sample(t, 0);
        b.edge(t);
        a.sample(t + 500, 72);
        b.sample(t + 500, 0);
        check(a.left() == 5 && a.moved() == 10 && a.inside());
        check(b.left() == 75 && b.moved() == 0 && !b.inside());
        a.sample(t + 750, 72);
        check(a.mode(t + 750) == DanpungTunnelDistance.PASSAGE && b.mode(t + 750) == DanpungTunnelDistance.EXIT);
        a.start(0, t);
        check(a.terminal() && a.mode(t) == DanpungTunnelDistance.CANCEL);
        a.start(55, t);
        check(!a.terminal() && a.left() == 55 && a.moved() == 0);
    }

    private static void replay() {
        long epoch = (1L << 32) - 750;
        int[] history = new int[56];
        for (int i = 0; i < 9; i++) {
            history[0] = 24;
            history[1] = i == 7 ? 1 : 0;
            check(DLanesBridge.guidance(10, history, epoch + 150 * i, 0) == 1);
        }
        DanpungTunnelDistance tunnel = new DanpungTunnelDistance(), near = new DanpungTunnelDistance();
        tunnel.start(100, epoch);
        near.start(200, epoch);
        check(tunnel.replay(14, history, 0, epoch + 1050) == 1);
        check(tunnel.left() == 96 && tunnel.moved() == 4);
        check(near.replay(15, history, epoch + 450, epoch + 1200) == -1);
        check(near.left() == 198 && near.moved() == 2);
        check(tunnel.replay(14, history, 0, epoch + 1200) == 0);
        check(tunnel.left() == 95 && near.left() == 198);
        history[7] = 6;
        check(near.replay(15, history, 0, epoch + 1200) == -1 && near.terminal());
        history[7] = 3;
        check(near.replay(15, history, 0, epoch + 1200) == -1 && near.terminal());
        check(near.mode(epoch + 1200) == DanpungTunnelDistance.CANCEL);
    }

    public static void main(String[] args) {
        frames();
        replay();
        irregular();
        failure();
        queued();
        System.out.println("HostTunnelDistanceTest checks=" + checks);
    }
}
