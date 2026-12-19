// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

/** No Android or test stubs. The same test class can be run against a
 * restored app on a KitKat VM, without starting a projection session. */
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

    public static void main(String[] args) {
        irregular();
        failure();
        queued();
        System.out.println("HostTunnelDistanceTest checks=" + checks);
    }
}
