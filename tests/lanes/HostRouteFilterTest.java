// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import kr.danpung.test.RuntimeFixture;

import android.os.Handler;
import android.os.SystemClock;
import android.os.SystemProperties;
import static kr.danpung.NavigationMessageTest.*;

/** Synthetic AA callbacks and real parser/bridge/confirmation with a controllable elapsed clock. */
public final class HostRouteFilterTest {
    static final String P1 = "1.0000000000000001.1,8,40,1000,100,2500,12000,2,600,1,-120,80,1";
    static final String P2 = "1.0000000000000002.1,8,40,1000,100,1500,12000,1,30,1,-120,80,0";
    static final long START = 100000;
    private static int checks;

    static void check(boolean ok, String name) {
        if (!ok) throw new AssertionError(name);
        checks++;
    }

    public static class Manager {
        public HostCpStandardTest.FakeCluster mClusterService = new HostCpStandardTest.FakeCluster();
        int event, side, meters = -1, sent;
        int blanks, visible, hud;
        private void releaseGuidance() {
            if (DanpungNavBridge.deferRelease(this) || !DanpungNavBridge.canClear(this)) return;
            blanks++;
            if (!DanpungNavBridge.clear(this)) throw new AssertionError("clear rejected");
            DanpungNavBridge.released(this);
        }
        boolean fail;
        Runnable onDeliveredTurn;
        int distances;
        /** The HUD list hook of the patched GPM: right after the main, only for a changed arrow. */
        boolean lists;
        /** The name of the field that our GPM rules add. The bridge finds it by reflection. */
        private int mHudType = -1;
        public void onNextTurn(String road, int hand, int kind, int angle, int number) {
            if (!DanpungNavBridge.in(this, road, hand, kind, angle, number)
                    || !DanpungTurn.onGpmTurn(this, road, hand, kind, angle, number)) return;
            if (kind < 0x20) {
                event = kind;
                side = hand;
                if(onDeliveredTurn!=null){
                    Runnable call=onDeliveredTurn;onDeliveredTurn=null;
                    call.run();
                }
            }
        }
        public void onNextTurnDistance(int value, int b, int unit) {
            distances++;
            if (!DanpungNavBridge.distance(this, value, b, unit)
                    || !DanpungTurn.dist(this, value, b, unit) || !DanpungNavBridge.allowMain(this)) return;
            if (!fail) {
                DanpungGuide.aaTbt(mClusterService, 67, value, 0);
                int override = DanpungNavBridge.tunnelDistance(this, 67, 90, 0, 0);
                visible = override > 0 ? override : value;
                DanpungTurn.standard(67, 90, visible, 0);
                DanpungNavBridge.mainSent(this);
                if (lists && mHudType != 100 * event + side) {
                    byte[] list = {(byte) 242, 1, 67, 0, 0};
                    mClusterService.updateTPTurnListNew(list);
                    DanpungResend.f2Aa(list);
                    mHudType = 100 * event + side;
                }
                int[] h = DanpungNavBridge.hudDistance(this, value, 0);
                hud = h == null ? value : h[0] == 0 ? h[2] : h[2] * 1000 + h[1] * 100;
                meters = value;
                sent++;
            }
        }
        void input(byte[] data, boolean isPosition, int hand, int kind, int distance) {
            int wire = isPosition ? DanpungNav.POSITION_KIND : DanpungNav.STATE_KIND;
            bridgeCommit(this, wire, data);
            if (isPosition) onNextTurnDistance(distance, distance, 1);
            else onNextTurn("", hand, kind, -1, -1);
            DanpungNavBridge.in(this, "", wire, DanpungNav.END, data.length, crc(data));
        }
        void turn(int type, int hand, int kind) {
            input(state(step(type, "step" + type)), false, hand, kind, -1);
        }
        void pos(int m) { input(position(m, 3000), true, 0, 0, m); }
        /** With this time to go instead of the usual one, or -1. */
        void timed(int m, int seconds) {
            if (seconds < 0) { pos(m); return; }
            byte[] metres = new Wire().integer(1, m).text(2, Integer.toString(m)).integer(3, 1).bytes();
            input(new Wire().message(1, new Wire().message(1, metres).integer(2, seconds).bytes()).bytes(), true, 0, 0, m);
        }
        /** The form of an alert near a turn: a NAME_CHANGE without a road list. */
        void alert(String text) {
            byte[] step = new Wire().message(1, new Wire().integer(1, 2).bytes())
                    .message(2, new Wire().text(1, text).bytes()).bytes();
            input(state(step), false, 3, 2, -1);
        }
        void assertRight(int m) {
            check(event == 4 && side == 2 && meters == m && DanpungTurn.emittedMeters == m
                    && mClusterService.tbt.isEmpty(), "right " + m + " actual " + event + "/" + side + "/" + meters);
        }
    }

    /** A GPM whose class has no field for the last HUD arrow. */
    public static final class NoCache extends Manager {
        public HostCpStandardTest.FakeCluster mClusterService = super.mClusterService;
    }

    static boolean noCache;

    static Manager manager(String policy) {
        resetLive();
        SystemProperties.S.clear();
        SystemProperties.P.clear();
        SystemProperties.S.put(DanpungRoutePolicy.KEY, policy);
        Handler.Q.clear();
        DanpungGuide.noHandler = false;
        SystemClock.T = START;
        DanpungStandard.sample(60, START);
        return noCache ? new NoCache() : new Manager();
    }

    static void time(long at) { time(at, 60); }

    static void time(long at, int kmh) {
        SystemClock.T = START + at;
        DanpungStandard.sample(kmh, SystemClock.T);
    }

    static void due(long at) { due(at, 60); }

    static void due(long at, int kmh) {
        time(at, kmh);
        route();
    }

    /** Only the filter's callback, without a fresh speed. */
    static void route() {
        // The Android stub has no due-time ordering. Run each filter callback
        // once, leaving unrelated heartbeat and retransmission tasks alone.
        for (Runnable r : new java.util.ArrayList<Runnable>(Handler.Q)) {
            if (r instanceof DanpungAaRoute) {
                Handler.Q.remove(r);
                r.run();
            }
        }
    }

    static Manager right(String policy, int meters) {
        Manager m = manager(policy);
        m.turn(8, 2, 4);
        m.pos(meters);
        m.assertRight(meters);
        return m;
    }

    private static byte[] destination(int type, String address) {
        return new Wire().raw(state(step(type, "step" + type)))
                .message(2, new Wire().text(1, address).bytes()).bytes();
    }

    static void fartherNames(String p) {
        Manager m = right(p, 390);
        int expected = 1, at = 0;
        for (int[] packet : new int[][]{
                {390,675,658,340,325}, {309,594,578,263,251}, {234,519,504,189,159}, {145,430,-1,118,107}}) {
            if (at != 0) { time(at); m.pos(packet[0]); expected++; }
            m.assertRight(packet[0]);
            due(at += 1000); m.turn(2, 3, 2); m.pos(packet[1]);
            if (packet[2] >= 0) { due(at += 1000); m.turn(2, 3, 2); m.pos(packet[2]); }
            due(at += 1000); m.pos(packet[3]);
            m.assertRight(packet[0]);
            check(m.sent == expected && !DanpungNavBridge.allowMain(m), "gauge and turn stay on the same receipt");
            due(at += 1000); m.turn(8, 2, 4); m.pos(packet[4]);
            m.assertRight(packet[4]);
            check(m.sent == ++expected, "single return from farther NAME_CHANGE");
            at += 1000;
        }
        due(at + 13000);
        check(m.sent == expected, "stale candidate cannot reappear");

        // A sustained name change may be genuine. At the first deadline
        // restore the withheld turn too, or a later POSITION blanks the slot.
        m = right(p, 390);
        time(1000); m.turn(2, 3, 2); m.pos(675);
        time(4000); m.turn(2, 3, 2); m.pos(620);
        due(12999); m.assertRight(390);
        due(13000);
        check(m.event == 2 && m.meters == 620 && m.sent == 2, "bounded farther name change");
        time(13001); m.pos(440);
        check(m.meters == 440 && m.sent == 3 && m.mClusterService.tbt.isEmpty(), "no blank after timeout");

        m = manager(p);
        m.input(destination(8, "one"), false, 2, 4, -1); m.pos(390);
        long first = DanpungNav.snapshot(m, SystemClock.T).routeEpoch;
        time(1000); m.input(destination(2, "one"), false, 3, 2, -1); m.pos(675);
        m.assertRight(390);
        time(2000); m.input(destination(2, "two"), false, 3, 2, -1); m.pos(812);
        check(DanpungNav.snapshot(m, SystemClock.T).routeEpoch != first && m.event == 2
                && m.meters == 812, "changed destination bypasses old hold");
        due(14000); check(m.sent == 2, "no old callback across destinations");

        m = right(p, 390);
        time(1000); m.turn(2, 3, 2); m.pos(675);
        time(1500); DanpungNavBridge.navStatus(3);
        check(DanpungNav.snapshot(m, SystemClock.T) == null, "reroute drops old position identity");
        time(1600); m.turn(7, 1, 4); m.pos(700);
        due(14000); check(m.side == 1 && m.meters == 700 && m.sent == 2, "new route owns distance");
    }

    /**
     * GPM draws a moment after the wait ran out, and the next message can come before that. It must not wait again for
     * 12 s. Once a distance is on screen the next name change waits as before. With the time to go of the turn it is an
     * alert, whose first position can come later after its state than the last one.
     */
    static void lateDrawing(String p) {
        for (int far : new int[]{200, 1500}) for (int seconds : new int[]{-1, 692}) {
            Manager m = right(p, 682);
            time(1000); m.turn(2, 3, 2);
            time(1030); m.timed(far, seconds);
            m.assertRight(682);
            m.fail = true;
            due(13000);
            check(m.meters == 682 && m.sent == 1, "the drawing is late");
            m.fail = false;
            time(13005); m.turn(2, 3, 2);
            check(m.sent == 1, "a state alone");
            time(13015); m.timed(far, seconds);
            check(m.event == 2 && m.meters == far, "no second wait for " + far + " m");
            time(14000); m.turn(8, 2, 4);
            time(14010); m.pos(670);
            m.assertRight(670);
            time(15000); m.turn(2, 3, 2);
            time(15010); m.timed(far, seconds);
            due(26900);
            m.assertRight(670);
            due(27000);
            check(m.event == 2 && m.meters == far, "the next wait ends after 12 s");
        }
    }

    /** The native comparison takes ten minutes at most. A turn that is still on screen after that is compared all the same. */
    static void tenMinutes(String p) {
        for (int stop : new int[]{595, 605, 1800}) {
            Manager m = right(p, 30000);
            for (int t = 5; t <= stop; t += 5) {
                time(1000L * t, 0);
                DanpungGuide.beat();
            }
            time(1000L * stop + 1000, 0); m.turn(2, 3, 2);
            time(1000L * stop + 1010, 0); m.pos(200);
            m.assertRight(30000);
            due(1000L * stop + 13000, 0);
            check(m.event == 2 && m.meters == 200, "12 s after a stop of " + stop + " s");
        }
    }

    /**
     * A silent phone in a driving car: the turn's own distance comes under the alert's state and stays the turn's, also
     * when the car stands by then. -1: no speed while the phone is silent. 0: no heartbeat between two stops, so nothing
     * shows that the car stood. detour: the way got longer by what the car drove. red: seconds at a red light before, in
     * which the phone repeated the distance.
     */
    static void silentDrive(String p) {
        for (int kmh : new int[]{40, 80, -1, 0}) for (int silent : new int[]{kmh == 0 ? 11 : 10, 25})
                for (int detour = 0; detour < 2; detour++) for (int red = 0; red < (kmh < 0 ? 61 : 1); red += 60) {
            Manager m = right(p, 682);
            // The turn does not stay longer than that.
            if (DanpungRoutePolicy.current().gapSeconds < red + silent) continue;
            for (int t = 0; t < red; t += 5) {
                time(1000L * t, 0); m.timed(682, 3000);
                DanpungGuide.beat();
            }
            time(1000L * red, Math.max(kmh, 0)); m.timed(682, 3000);
            for (int t = 5; t < silent && kmh != 0; t += 5) {
                time(1000L * (red + t), kmh);
                DanpungGuide.beat();
            }
            int now = kmh < 0 ? 60 : 0, drove = silent * (kmh < 0 ? 60 : kmh == 0 ? 30 : kmh) * 10 / 36;
            int left = detour > 0 ? 670 : 682 - drove;
            long at = 1000L * (red + silent);
            time(at, now); m.turn(2, 3, 2);
            time(at + 10, now); m.timed(20, 3000);
            m.assertRight(682);
            time(at + 1000, now); m.timed(left, 3000 - silent);
            m.assertRight(left);
        }
    }

    /**
     * The very first alert after a stop has a time to go that went on. Its distance waits if readings of 0 km/h show that
     * the car stood. It is drawn 12 s later, when the car has stood longer than the message is old, and still counts as
     * an alert's, also when a second one has another text and another time. kmh -1: no speed, so nothing shows a stand.
     */
    static void firstAlertNewTime(String p) throws Exception {
        for (int kmh : new int[]{0, -1}) for (int stop : new int[]{40, 600}) for (int texts = 1; texts < 3; texts++) {
            Manager m = right(p, 682);
            time(0, 0); m.timed(682, 3000);
            for (int t = 5; t <= stop; t += 5) {
                time(1000L * t, kmh);
                DanpungGuide.beat();
            }
            long at = 1000L * stop + 500;
            int camera = kmh < 0 ? 500 : 341;
            time(at, 0); m.alert("a");
            time(at + 10, 0); m.timed(camera, 2999);
            if (kmh < 0) {
                check(m.event == 2 && m.meters == camera, "the car can have driven there");
                continue;
            }
            m.assertRight(682);
            if (texts == 2) {
                time(at + 1000, 0); m.alert("b");
                time(at + 1010, 0); m.timed(341, 2997);
                m.assertRight(682);
            }
            for (int t = 1; t < 3; t++) {
                time(at + 4500 + 5000 * (t - 1), 0);
                DanpungGuide.beat();
            }
            due(at + 11990, 0);
            m.assertRight(682);
            due(at + 12000, 0);
            check(m.event == 2 && m.meters == 341, "12 s after the first one");
            check(HostSameTurnTest.foreign(m), "still an alert's distance");
        }
    }

    /**
     * In a tunnel the phone repeats the distance while the car drives on. Then its first own one comes after an alert.
     * roads: the alert's state has a road list. moves: the time to go went on in the tunnel. The way that the car drove
     * excuses the turn's own distance, but not the alert before it, also when that one has a new time to go.
     */
    static void stuckDistance(String p) {
        for (int roads = 0; roads < 2; roads++) for (int moves = 0; moves < 2; moves++) for (int camera : new int[]{20, 400}) {
            Manager m = right(p, 682);
            int left = 3000;
            for (int t = 0; t <= 20; t += 5) {
                left = 3000 - moves * t;
                time(1000L * t); m.timed(682, left);
                DanpungGuide.beat();
            }
            time(21000);
            if (roads == 1) m.turn(2, 3, 2); else m.alert("a");
            time(21010); m.timed(camera, camera == 20 ? left : left - 1);
            m.assertRight(682);
            time(22000); m.timed(315, 2978);
            m.assertRight(315);
        }
    }

    static void sequence(String p) {
        Manager m = right(p, 677);
        time(1000); m.turn(2, 3, 2);
        time(1016); m.pos(348);
        for (int ms : new int[]{199,200,201,1499,1500,1501,1999,2000,2001,2499,2500,2501}) {
            due(1000 + ms);
            m.assertRight(677);
            check(!DanpungNavBridge.allowMain(m), "no leaked candidate " + ms);
        }
        time(4000); m.turn(2, 3, 2); m.pos(245);
        time(8500); m.pos(524);
        m.assertRight(677);
        time(10041); m.turn(8, 2, 4); m.pos(511);
        m.assertRight(511);

        m = right(p, 1000);
        time(1000); m.pos(300);
        time(2000); m.turn(2, 3, 2); m.pos(289);
        due(4100);
        m.assertRight(1000);
        time(4110); m.turn(7, 1, 4); m.pos(351);
        check(m.event == 4 && m.side == 1 && m.meters == 351, "new turn wins");
        due(15000);
        check(m.side == 1 && m.meters == 351, "delayed old step has no effect");

        m = right(p, 1100);
        time(1000); m.pos(1000); m.assertRight(1000);
        time(2000); m.turn(2, 3, 2); m.pos(980);
        check(m.event == 2 && m.meters == 980, "legitimate name change");
        time(3000); m.turn(36, 3, 14); m.pos(55);
        check(m.event == 14 && m.meters == 55, "straight is independent");

        m = right(p, 650);
        time(1000); m.pos(1300); m.assertRight(650);
        time(1999); m.pos(635); m.assertRight(635);
        time(3000); m.pos(1300); m.assertRight(635);
        time(4100); m.pos(1285); m.assertRight(1285);

        // A busy handler may run the timeout after the next wire packet.
        // At the deadline an unconfirmed spike must never approve a different one.
        for (int gap : new int[]{2000, 2001, 2600}) {
            for (boolean timerFirst : new boolean[]{false, true}) {
                m = right(p, 650);
                time(1000); m.pos(1300); m.assertRight(650);
                if (timerFirst) due(1000 + gap);
                time(1000 + gap); m.pos(2300); m.assertRight(650);
                time(1100 + gap); m.pos(620); m.assertRight(620);
                due(5000 + gap);
                check(m.sent == 2, "rejected increase stays rejected after timeout");
            }
        }

        m = right(p, 1000);
        int limit = DanpungRoutePolicy.current().pairMs;
        time(1000); m.pos(300);
        due(1000 + limit - 1); m.assertRight(1000);
        due(1000 + limit); m.assertRight(300);
        check(m.sent == 2, "exactly one delayed delivery");
        // A real synchronous main receipt during delivery is already a valid
        // baseline. Delaying the next 290 m again would freeze a normal turn.
        time(1100 + limit); m.pos(290); m.assertRight(290);
        due(4200 + limit);
        check(m.sent == 3, "no duplicate after synchronous confirmation");

        m = right(p, 1000);
        time(1000); m.turn(2, 3, 2); m.pos(300);
        time(11900); m.turn(2, 3, 2); m.pos(100);
        due(12999); m.assertRight(1000);
        due(13000);
        check(m.event == 2 && m.meters == 100, "never extend a paired hold");

        m = right(p, 1000);
        time(1000); m.turn(2, 3, 2); m.pos(300);
        time(1200); DanpungNavBridge.navStatus(2);
        due(15000);
        check(m.sent == 1 && DanpungNav.snapshot(m, SystemClock.T) == null, "no revival on end");

        m = right(p, 1000);
        time(1000); m.turn(2, 3, 2); m.pos(300);
        time(1200); DanpungMainOwner.sent(2);
        due(13001);
        check(m.sent == 1 && DanpungMainOwner.ownsActive(2), "CP wins over pending AA");

        m = right(p, 1000);
        time(1000); m.turn(2, 3, 2); m.pos(300);
        SystemProperties.S.put(DanpungRoutePolicy.KEY, "");
        time(1500); DanpungNavBridge.beat(SystemClock.T);
        check(m.event == 2 && m.meters == 300, "off returns to last valid base");
        due(16000);
        check(m.sent == 2, "no older timer");

        m = right(p, 650);
        for (int tick = 5000; tick <= 40000; tick += 5000) {
            time(tick);
            DanpungNavBridge.beat(SystemClock.T);
            if (tick == 20000) m.assertRight(650);
            if (tick == 35000) check((DanpungNav.snapshot(m, SystemClock.T) != null) == p.equals(P1), "30 s cap");
        }
        check(DanpungNav.snapshot(m, SystemClock.T) == null, "passage before cap");
        m = right(p, 650);
        for (int tick = 5000; tick <= 40000; tick += 5000) {
            time(tick);
            if (tick % 10000 == 0 && tick <= 30000) m.turn(8, 2, 4);
            DanpungNavBridge.beat(SystemClock.T);
            if (tick == 20000) m.assertRight(650);
        }
        check(DanpungNav.snapshot(m, SystemClock.T) == null, "direction repeats do not refresh the distance");
    }

    /** Close to the turn at low speed, the same state and distance arrive twice. */
    private static Manager atTurn(String policy, int type, int hand, int event) {
        Manager m = manager(policy);
        time(0, 11); m.turn(type, hand, event); m.pos(6);
        time(833, 12); m.turn(type, hand, event);
        time(850, 12); m.pos(6);
        shown(m, hand, event, 6, "approach");
        return m;
    }

    private static void shown(Manager m, int hand, int event, int meters, String label) {
        check(m.side == hand && m.event == event && m.meters == meters && DanpungTurn.emittedMeters == meters
                && m.mClusterService.tbt.isEmpty(), label + ": expected " + event + "/" + hand + "/" + meters
                + " actual " + m.event + "/" + m.side + "/" + m.meters + " +" + (SystemClock.T - START));
    }

    // The wheels covered the last 6 m at +1800, so the phone's next distance usually belongs to the next turn.
    private static void turnJustPassed(String p) {
        // Field order and times: 141 m in the old right-turn step, the left turn 1.02 s later, 136 m after that.
        Manager m = atTurn(p, 8, 2, 4);
        time(1946, 12); m.pos(141);
        shown(m, 2, 4, 6, "old arrow never takes the next distance");
        check(!DanpungNavBridge.allowMain(m), "queued refresh cannot show it either");
        time(2970, 16); m.turn(7, 1, 4);
        time(2984, 16); m.pos(136);
        shown(m, 1, 4, 136, "new step is immediate");
        due(4000, 16);
        shown(m, 1, 4, 136, "held distance never returns");
        time(4010, 16); m.pos(130);
        shown(m, 1, 4, 130, "next position");
        // The same order where the next instruction is a roundabout, and where the passed one was.
        m = atTurn(p, 8, 2, 4);
        time(1946, 12); m.pos(264);
        shown(m, 2, 4, 6, "turn before a roundabout");
        time(2946, 12); m.turn(35, 1, 13);
        time(2956, 12); m.pos(257);
        shown(m, 1, 13, 257, "roundabout is immediate");
        m = atTurn(p, 32, 2, 13);
        time(1946, 12); m.pos(141);
        shown(m, 2, 13, 6, "roundabout just left");
        time(2970, 16); m.turn(8, 2, 4); m.pos(136);
        shown(m, 2, 4, 136, "turn after a roundabout");

        // A second right turn keeps the step. Its distance waits for one more sample, at most 2 s.
        for (int gap : new int[]{500, 1000, 1999, 2000, 2500, 7000}) for (int next : new int[]{141, 3700}) {
            m = atTurn(p, 8, 2, 4);
            time(1946, 12); m.pos(next);
            shown(m, 2, 4, 6, "first sample " + gap);
            if (gap >= 2000) {
                due(3946, 12);
                shown(m, 2, 4, next, "deadline before " + gap);
            }
            time(1946 + gap, 12); m.pos(next - 4);
            shown(m, 2, 4, next - 4, "second sample after " + gap);
            check(m.sent == (gap >= 2000 ? 4 : 3), "one write each " + gap);
            time(2946 + gap, 12); m.pos(next - 8);
            shown(m, 2, 4, next - 8, "no further hold " + gap);
        }
        // A repeated state between the two samples must not restart the wait.
        m = atTurn(p, 8, 2, 4);
        time(1946, 12); m.pos(108);
        time(2946, 12); m.turn(8, 2, 4);
        shown(m, 2, 4, 6, "repeated state");
        time(2966, 12); m.pos(104);
        shown(m, 2, 4, 104, "same step confirmed");
        // Two unrelated values share the first deadline. The next sample then passes.
        m = atTurn(p, 8, 2, 4);
        time(1946, 12); m.pos(141);
        time(2946, 12); m.pos(900);
        shown(m, 2, 4, 6, "different value");
        time(3946, 12); m.pos(400);
        shown(m, 2, 4, 400, "bounded by the first deadline");

        // One value, then nothing more. No new direction in 2 s means that it belongs to this step. Kept back, it left
        // the passed 6 m on both displays for the whole stop, and a moving car without guidance until the next state.
        for (int stop : new int[]{20000, 116000}) {
            m = atTurn(p, 8, 2, 4);
            time(1946, 12); m.pos(141);
            due(3945, 0);
            shown(m, 2, 4, 6, "until the deadline");
            due(3946, 0);
            shown(m, 2, 4, 141, "shown at the deadline");
            check(m.visible == 141 && m.hud == 141 && m.sent == 3, "both displays, once");
            for (int t = 5000; t <= stop; t += 5000) { due(t, 0); DanpungNavBridge.beat(SystemClock.T); }
            shown(m, 2, 4, 141, "stopped, phone silent for " + stop);
            check(m.sent == 3, "no repetition");
            time(stop + 1000, 12); m.pos(138);
            shown(m, 2, 4, 138, "drives on after " + stop);
        }
        m = atTurn(p, 8, 2, 4);
        time(1946, 12); m.pos(400);
        for (int t = 2250; t <= 19750; t += 250) {
            due(t, 40);
            if (t % 5000 == 0) DanpungNavBridge.beat(SystemClock.T);
        }
        time(19946, 40); m.pos(200);
        shown(m, 2, 4, 200, "moving, phone silent for 18 s");
        // A direction later than that still replaces the shown distance at once.
        m = atTurn(p, 8, 2, 4);
        time(1946, 12); m.pos(141);
        due(3946, 12);
        time(4100, 12); m.turn(7, 1, 4); m.pos(134);
        shown(m, 1, 4, 134, "late new direction");
        // Two values that contradict each other are no confirmation: time alone shows neither.
        m = atTurn(p, 8, 2, 4);
        time(1946, 12); m.pos(141);
        time(2946, 12); m.pos(900);
        due(3946, 12);
        shown(m, 2, 4, 6, "contradicting values");
        time(4946, 12); m.pos(894);
        shown(m, 2, 4, 894, "next value after them");
        // A wait that began before the turn point keeps the ordinary rule, also when the wheels pass it meanwhile.
        m = atTurn(p, 8, 2, 4);
        time(1700, 12); m.pos(141);
        due(3700, 12);
        shown(m, 2, 4, 6, "ordinary wait ends without a display");

        // After 5 s of silence no second sample may come before the old display expires at 15 s: do not wait for one.
        for (int late : new int[]{5850, 5851, 14500}) {
            m = atTurn(p, 8, 2, 4);
            for (int t = 5000; t < late; t += 5000) { due(t, 12); DanpungNavBridge.beat(SystemClock.T); }
            time(late, 12); m.pos(141);
            shown(m, 2, 4, late == 5850 ? 6 : 141, "phone was silent until " + late);
            if (late == 14500) { due(15900, 12); DanpungNavBridge.beat(SystemClock.T); }
            time(late + 1900, 12); m.pos(137);
            shown(m, 2, 4, 137, "no blank after " + late);
        }
        // A red light 6 m before the turn: the unchanged distance keeps arriving for 40 s and is still a live phone.
        m = atTurn(p, 8, 2, 4);
        for (int t = 1000; t <= 41000; t += 1000) {
            time(t, 0); m.pos(6);
            if (t % 5000 == 0) DanpungNavBridge.beat(SystemClock.T);
        }
        time(42000, 20); m.fail = true; m.pos(6); m.fail = false; // GPM may drop an equal value without a new write
        time(43000, 20); m.pos(930);
        shown(m, 2, 4, 6, "turn after a red light");
        time(43900, 20); m.turn(7, 1, 4); m.pos(924);
        shown(m, 1, 4, 924, "left turn after a red light");
        // A smaller distance after the turn point is still never held.
        m = right(p, 650);
        for (int t = 2500; t <= 10000; t += 2500) { time(t, 250); m.pos(650); }
        time(10100, 0); m.pos(20);
        shown(m, 2, 4, 20, "decrease after the turn point");

        // A name change, a reroute, the end and a peer keep their existing priority over the wait.
        m = atTurn(p, 8, 2, 4);
        time(1946, 12); m.pos(141);
        time(2946, 12); m.turn(2, 3, 2); m.pos(135);
        shown(m, 3, 2, 135, "name change after the turn");
        m = atTurn(p, 8, 2, 4);
        time(1946, 12); m.pos(141);
        time(2100, 12); DanpungNavBridge.navStatus(3);
        time(2900, 12); m.turn(7, 1, 4); m.pos(700);
        shown(m, 1, 4, 700, "reroute");
        due(5000, 12); check(m.sent == 3, "nothing left after a reroute");
        m = atTurn(p, 8, 2, 4);
        time(1946, 12); m.pos(141);
        time(2100, 12); DanpungNavBridge.navStatus(2);
        due(5000, 12);
        check(m.sent == 2 && DanpungNav.snapshot(m, SystemClock.T) == null, "no revival after the end");
        m = atTurn(p, 8, 2, 4);
        time(1946, 12); m.pos(141);
        time(2100, 12); DanpungMainOwner.sent(2);
        due(5000, 12);
        check(m.sent == 2 && DanpungMainOwner.ownsActive(2), "peer keeps the display");
        // Without the confirmation option, or without a preset, nothing changes.
        for (String off : new String[]{"", p.replace(",600,1,", ",600,0,").replace(",30,1,", ",30,0,")}) {
            m = atTurn(off, 8, 2, 4);
            check((DanpungRoutePolicy.current() == DanpungRoutePolicy.OFF) == off.isEmpty(), "policy variant");
            time(1946, 12); m.pos(141);
            shown(m, 2, 4, 141, "confirmation off");
        }
    }

    // GPM deduplicates equal output. A turn and its EV_LANES companion can
    // arrive long after the last actual main write, before the matching END.
    static void repeatedPosition() {
        for (String policy : new String[]{"", P1, P2}) {
            Manager m = right(policy, 1600);
            for (int i = 1; i <= 18; ++i) {
                time(i * 1000);
                DanpungStandard.sample(0, SystemClock.T);
                byte[] data = state(step(8, "step8"));
                bridgeCommit(m, DanpungNav.STATE_KIND, data);
                m.onNextTurn("", 2, 4, -1, -1);
                if (i == 17) DanpungNavBridge.beat(SystemClock.T);
                m.onNextTurn("", 0, DanpungTurn.EV_LANES, 0, 0);
                check(DanpungNav.suppressLegacy(m, SystemClock.T), "scope lost inside commit " + i);
                DanpungNavBridge.in(m, "", DanpungNav.STATE_KIND, DanpungNav.END, data.length, crc(data));
                check(DanpungNav.snapshot(m, SystemClock.T) != null, "unexpected invalidation " + i);
                m.fail = true; // Same value, no new mainSent receipt.
                m.pos(1600);
                m.assertRight(1600);
            }
            m.fail = false;
            m.pos(1599);
            m.assertRight(1599);
        }
    }

    static void receiptAndRefresh() {
        for (String p : new String[]{"", P1, P2}) {
            for (int next : new int[]{25, 26, 36}) {
                Manager m = manager(p);
                m.input(state(step(8, "right"), step(next, "after")), false, 2, 4, -1);
                m.pos(1000);
                int expected = next == 25 ? (p.equals(P1) ? 71 : 174) : next == 26 ? (p.equals(P1) ? 66 : 173) : 64;
                check(DanpungNavBridge.nextIcon(m, 64) == expected, "exact next " + next);
                DanpungResend.f2Aa(new byte[]{(byte) 242, 2, 67, (byte) expected, 0});
                SystemProperties.S.put(DanpungRoutePolicy.KEY, p.isEmpty() ? P1 : "");
                time(2001);
                DanpungResend.tick(SystemClock.T);
                check(m.mClusterService.ahead.isEmpty(), "old list never resent under new policy");
                DanpungNavBridge.beat(SystemClock.T);
                time(4001);
                m.turn(8, 2, 4);
                m.pos(800);
                check(DanpungNavBridge.nextIcon(m, expected) == 0, "no prior fork from mHudNext");
                DanpungResend.f2Aa(new byte[]{(byte) 242, 1, 67, 0, 0});
                DanpungNavBridge.unconfirmed(m);
                check(RuntimeFixture.recorded(0, 1) == 0, "unconfirmed drops HUD cache");
            }
            Manager m = right(p, 1000);
            DanpungResend.f2Aa(new byte[]{(byte) 242, 1, 67, 0, 0});
            for (int ms = 5000; ms <= 95000; ms += 5000) {
                SystemClock.T = START + ms;
                DanpungStandard.sample(0, SystemClock.T);
                DanpungNavBridge.beat(SystemClock.T);
                DanpungResend.tick(SystemClock.T);
            }
            check(m.mClusterService.ahead.size() == 19, "held main also keeps the current list after 60 s");
            DanpungNavBridge.navStatus(2);
            for (int i = 0; i < 5; ++i) DanpungResend.tick(SystemClock.T += 2000);
            check(m.mClusterService.ahead.size() == 19, "no HUD after route end");
        }
        check(java.lang.reflect.Modifier.isPublic(DanpungStockArrival.class.getModifiers()),
                "Navi classes in another package can call the arrival gate");
    }

    private static final int REFRESH = 1; // DanpungResend.K_F2

    /** A turn on both displays whose 2 s HUD list refresh is due while the next STATE is only half handled. */
    private static Manager halfState(String policy, int type) {
        Manager m = right(policy, 101);
        DanpungResend.f2Aa(new byte[]{(byte) 242, 1, 67, 0, 0});
        time(2000);
        bridgeCommit(m, DanpungNav.STATE_KIND, state(step(type, "step" + type)));
        return m;
    }

    private static void endState(Manager m, int type) {
        byte[] data = state(step(type, "step" + type));
        DanpungNavBridge.in(m, "", DanpungNav.STATE_KIND, DanpungNav.END, data.length, crc(data));
    }

    // A tick between COMMIT and the turn callback of the same step used to drop the
    // list (why=6) and leave the HUD arrow unchanged for 14 s.
    static void refreshWhileStateIsHandled() {
        for (String p : new String[]{"", P1, P2}) {
            Manager m = halfState(p, 8);
            check(DanpungResend.tick(SystemClock.T), "refresh goes on");
            check(RuntimeFixture.recorded(0, REFRESH) == 5 && m.mClusterService.ahead.isEmpty(),
                    "list kept, nothing sent while the state is open");
            m.onNextTurn("", 2, 4, -1, -1);
            endState(m, 8);
            time(2010); m.pos(93);
            m.assertRight(93);
            time(3000); check(DanpungResend.tick(SystemClock.T), "next tick");
            check(m.mClusterService.ahead.size() == 1 && m.mClusterService.ahead.get(0)[2] == 67, "arrow refreshed");
            time(5000); DanpungResend.tick(SystemClock.T);
            check(m.mClusterService.ahead.size() == 2, "regular cadence");

            m = halfState(p, 7);
            check(RuntimeFixture.recorded(0, REFRESH) == 0, "a new step clears the old arrow at once");
            m = halfState(p, 8);
            endState(m, 8);
            check(!DanpungResend.tick(SystemClock.T) && RuntimeFixture.recorded(0, REFRESH) == 0,
                    "no turn callback for the state");
            m = halfState(p, 8);
            HostCpStandardTest.FakeCluster same = m.mClusterService;
            m.mClusterService = null; // the clear at END fails, so the main still counts as owned
            endState(m, 8);
            m.mClusterService = same;
            check(!DanpungResend.tick(SystemClock.T) && RuntimeFixture.recorded(0, REFRESH) == 0
                    && same.ahead.isEmpty(), "failed clear");
            for (int status : new int[]{2, 3}) {
                m = halfState(p, 8);
                DanpungNavBridge.navStatus(status);
                DanpungResend.tick(SystemClock.T);
                check(RuntimeFixture.recorded(0, REFRESH) == 0, "guidance end or new route " + status);
            }
            for (HostCpStandardTest.FakeCluster other : new HostCpStandardTest.FakeCluster[]{
                    null, new HostCpStandardTest.FakeCluster()}) {
                m = halfState(p, 8);
                m.mClusterService = other;
                check(!DanpungResend.tick(SystemClock.T) && RuntimeFixture.recorded(0, REFRESH) == 0
                        && (other == null || other.ahead.isEmpty()), "changed cluster object");
            }
            m = halfState(p, 8);
            DanpungGuide.AA.cluster = null;
            DanpungResend.f2Aa(new byte[]{(byte) 242, 1, 67, 0, 0});
            m.mClusterService = null;
            check(!DanpungResend.tick(SystemClock.T) && RuntimeFixture.recorded(0, REFRESH) == 0,
                    "list without a cluster");
            m = halfState(p, 8);
            DanpungNavBridge.invalidate(m);
            check(!DanpungResend.tick(SystemClock.T) && RuntimeFixture.recorded(0, REFRESH) == 0, "rejected data");
            m = halfState(p, 8);
            DanpungAaLink.dropMain();
            DanpungResend.tick(SystemClock.T);
            check(RuntimeFixture.recorded(0, REFRESH) == 0, "dropped main");
            // The phone stops in the middle of a state: nothing is sent and the list goes with the old display.
            m = halfState(p, 8);
            for (int ms = 3000; ms <= 25000; ms += 1000) {
                time(ms);
                if (ms % 5000 == 0) DanpungNavBridge.beat(SystemClock.T);
                DanpungResend.tick(SystemClock.T);
            }
            check(m.mClusterService.ahead.isEmpty() && RuntimeFixture.recorded(0, REFRESH) == 0, "unfinished state");
        }
    }

    static void forksAndCircles() {
        for (String p : new String[]{"", P1, P2}) {
            Manager m = manager(p);
            check(DanpungNavBridge.aheadFork(9, 2) == (p.equals(P1) ? 66 : 173), "right fork");
            check(DanpungNavBridge.aheadFork(9, 1) == (p.equals(P1) ? 71 : 174), "left fork");
            check(DanpungNavBridge.aheadFork(9, 3) == 0 && DanpungNavBridge.aheadFork(8, 1) == 0
                    && DanpungNavBridge.aheadFork(3, 2) == 0, "unknown or different event");
            for (int angle : new int[]{-1, 0, 45, 75, 180, 360, 361}) {
                Wire turn = new Wire().integer(1, 32).integer(2, 3);
                if (angle >= 0) turn.integer(3, angle);
                m.input(state(new Wire().message(1, turn.bytes()).bytes()), false, 2, 13, -1);
                m.pos(120);
                int facts = (32 << 3) | ((angle >= 0 && angle <= 360 ? angle + 1 : 0) << 9);
                check(DanpungNavBridge.circleInput(m, 0x63) == facts, "raw angle presence " + angle);
                SystemProperties.S.put("persist.danpung.aa.circle", "ccw");
                check(DanpungNavBridge.circleInput(m, 0x63) == (facts | 2), "manual ccw");
                SystemProperties.S.remove("persist.danpung.aa.circle");
                check(DanpungNavBridge.circleInput(new Manager(), 0x63) == 0, "wrong manager");
            }
            time(15001);
            check(DanpungNavBridge.circleInput(m, 0x63) == 0, "no old roundabout direction");
        }
    }

    static final class App extends android.content.Context {
        public Object getSystemService(String name) { return null; }
    }

    static Manager arrivalManager(String policy) {
        Manager m = manager(policy);
        SystemProperties.set("persist.danpung.arrival", "1");
        return m;
    }

    private static long approachAt = 1000000L;

    // Final AA sample 26 m / trip 40 m, first countdown write times out.
    // The same driver may have consumed the missing response. Never replay.
    private static void arrivalAck(int type, int status, boolean rounded) throws Exception {
        Manager m = arrivalManager(P2);
        long at = approachAt += 30000L;
        if (rounded) SystemProperties.set("persist.danpung.dist.round", "1");
        SystemClock.T = at;
        DanpungStandard.sample(15, at);
        DanpungNavBridge.navStatus(1);
        m.turn(39, 3, 19);
        m.input(position(26, 40), true, 0, 0, 26);
        DanpungNavBridge.navStatus(2);
        m.releaseGuidance();
        check(DanpungArrival.retaining(m), "confirmed destination held");
        kr.danpung.dnative.HostPrimaryBridgeTest.Ack ack =
                new kr.danpung.dnative.HostPrimaryBridgeTest.Ack(type, status);
        try {
            int shown = -1;
            for (int elapsed = 0; elapsed <= 14000; elapsed += 100) {
                SystemClock.T = at + elapsed;
                DanpungStandard.sample(15, SystemClock.T);
                for (Runnable job : new java.util.ArrayList<Runnable>(Handler.Q)) {
                    if (job instanceof DanpungApproach) { Handler.Q.remove(job); job.run(); }
                }
                if (!ack.consumed) continue;
                if (status == -2) {
                    check(!DanpungArrival.retaining(m) && m.mClusterService.tbt.isEmpty() && m.blanks == 0,
                            "superseded power generation cannot be cleared");
                    return;
                }
                int first = ack.sent.get(0);
                for (float[] event : m.mClusterService.tbt) {
                    check((int) event[0] != type || (int) event[3] != first, "never replay the uncertain write");
                    if (event[0] == 3 && shown == -1) shown = elapsed;
                }
                if (type == 3 && shown < 0) shown = elapsed;
                if (shown < 0 || elapsed < shown + 3000) {
                    check(m.blanks == 0 && DanpungArrival.retaining(m), "ACK timeout must not clear the last turn");
                } else {
                    check(m.blanks == 1 && !DanpungArrival.retaining(m), "one final release after icon");
                    check(shown >= 9600 && shown <= 10000, "arrival follows 40 metres of travel");
                    if (type == 112) check(ack.sent.size() > 1 && ack.sent.get(1) < first,
                            "only a new lower value follows the timeout");
                    else check(ack.sent.size() == 1, "arrival icon sent once");
                    return;
                }
            }
            throw new AssertionError("missing arrival or release");
        } finally { ack.reset(); }
    }
    private static void retainBothOutputs() {
        for (int test = 0; test < 12; test++) {
            Manager m = arrivalManager(P2);
            long start = approachAt += 30000L;
            int speed = test == 1 || test == 2 ? 0 : 46;
            SystemClock.T = start;
            DanpungStandard.sample(speed, start);
            DanpungNavBridge.navStatus(1);
            m.turn(39, 3, 19);
            if (test == 8 || test == 9) {
                m.input(position(44, 59), true, 0, 0, 44);
                SystemClock.T = start += 1000;
                m.fail = true; // Position accepted, last UI callback still queued.
            }
            m.input(position(speed == 0 ? 8 : 32, speed == 0 ? 9 + test : 44), true, 0, 0, speed == 0 ? 8 : 32);
            if (test == 9) DanpungNavBridge.unconfirmed(m);
            if (test == 3) SystemProperties.set("persist.danpung.arrival", "0");
            if (test == 4) DanpungNavBridge.navStatus(3);
            DanpungNavBridge.navStatus(2);
            if (test == 8) check(!DanpungNavBridge.allowMain(m), "late handler before release");
            m.releaseGuidance();
            if (test == 3 || test == 4 || test == 9) {
                check(m.blanks == 1 && !DanpungMainOwner.aaFinishing(), "no hold for disabled or reroute");
                continue;
            }
            check(m.blanks == 0 && DanpungMainOwner.aaFinishing() && !DanpungStockArrival.allow(8),
                    "no premature main, trip or HUD clear");
            check(!DanpungNavBridge.stopped(m, 0), "normal focus release");
            check(!DanpungNavBridge.allowMain(m), "late handler cannot replace retained receipt");
            if (test == 10) {
                DanpungNavBridge.destroying(m);
                check(!DanpungMainOwner.aaFinishing() && m.blanks == 1, "release before destroy");
                continue;
            }
            if (test == 11) {
                Manager next = new Manager();
                next.turn(8, 2, 4);
                next.pos(150);
                next.assertRight(150);
                check(!DanpungMainOwner.aaFinishing() && m.blanks == 1, "new receiver without ACTIVE");
                continue;
            }
            int arrivalAt = -1, updates = 0;
            for (int i = 0; i <= 7000; i += 100) {
                SystemClock.T = start + i;
                DanpungStandard.sample(speed, SystemClock.T);
                if (i == 500 && test == 5) DanpungMainOwner.sent(DanpungMainOwner.CP);
                if (i == 500 && test == 6) DanpungNavBridge.navStatus(1);
                if (i == 500 && test == 7) m.releaseGuidance();
                for (Runnable task : new java.util.ArrayList<Runnable>(Handler.Q)) {
                    if (task instanceof DanpungApproach) {
                        Handler.Q.remove(task);
                        task.run();
                    }
                }
                if (i == 500 && test == 5) {
                    check(m.blanks == 0 && !DanpungMainOwner.aaFinishing(), "no blank over CP");
                    break;
                }
                if (m.mClusterService.tbt.size() > updates && arrivalAt < 0) {
                    float[] frame = m.mClusterService.tbt.get(updates);
                    if (frame[0] == 112) {
                        int expected = 32 - (32 * i * speed) / (44 * 3600);
                        check(speed > 0 && frame[3] == expected && expected > 0
                                && m.mClusterService.hudDistances.get(updates)[2] == expected,
                                "held destination countdown " + i);
                        updates++;
                        continue;
                    }
                    arrivalAt = i;
                    check(i == (speed == 0 ? 3000 : 3500), "arrival at " + i);
                    check((speed > 0 ? updates > 1 : updates == 0) && frame[0] == 3
                            && m.mClusterService.hudDistances.get(updates)[2] == 0 && m.mClusterService.ahead.size() == 1
                            && m.mClusterService.ahead.get(0)[2] == 3, "arrived both outputs");
                }
                if (m.blanks > 0) {
                    check(m.blanks == 1 && !DanpungMainOwner.aaFinishing(), "release once");
                    check(test == 2 ? i == 3000 && arrivalAt < 0 : test == 6 ? i == 500 && arrivalAt < 0
                            : arrivalAt >= 0 && i == arrivalAt + 3000, "release at " + i);
                    break;
                }
            }
            check(!DanpungArrival.retaining(m) && (test == 5 || m.blanks == 1), "bounded release");
        }
    }

    private static void approach(App app, String policy, int step, int total, int kmh, long arrival) {
        Manager m = arrivalManager(policy);
        approachAt += 30000L;
        long t = approachAt;
        SystemClock.T = t;
        DanpungStandard.sample(kmh, t);
        DanpungNavBridge.navStatus(1);
        m.turn(39, 3, 19);
        m.input(position(step, total), true, 0, 0, step);
        int count = app.broadcasts.size();
        DanpungNavBridge.navStatus(2);
        check(DanpungNavBridge.clear(m), "clearHudExtras");
        DanpungNavBridge.released(m);
        // The same receiver's NATIVE focus callback follows real INACTIVE.
        // It stops an already released manager with mNavLive == 0.
        SystemClock.T += 10L;
        check(!DanpungNavBridge.stopped(m, 0), "no duplicate release");
        check(app.broadcasts.size() == count + 1, "arrival independent of filter");
        android.content.Intent request = app.broadcasts.get(count);
        check(request.getIntExtra("meters", -1) == Math.max(step, total), "longer estimate");
        DanpungStockArrival.receive(request, m.mClusterService);
        java.util.ArrayList<float[]> frames = m.mClusterService.tbt;
        check(frames.size() == 1 && frames.get(0)[0] == 112 && frames.get(0)[3] == step
                && !DanpungStockArrival.allow(8), "destination held without showing a distance jump");
        int updates = 0;
        for (int i = 100; i <= 15100; i += 100) {
            SystemClock.T = t + i;
            if (i == 200 && arrival == -2L) SystemProperties.set("persist.danpung.arrival", "0");
            if (i == 200 && arrival == -3L) DanpungMainOwner.sent(2);
            if (i == 200 && arrival == -4L) DanpungNavBridge.oemSoundOn(null, true);
            if (i == 200 && arrival == -5L) DanpungNavBridge.stopped(m, 1);
            DanpungStandard.sample(kmh, SystemClock.T);
            runArrival();
            if (frames.size() > updates + 1 && frames.get(updates + 1)[0] == 112) {
                int expected = step - step * kmh * i / (Math.max(step, total) * 3600);
                check(arrival > i && frames.get(updates + 1)[3] == expected && expected > 0
                        && frames.get(updates)[3] > expected && m.mClusterService.hudDistances.get(updates + 1)[2] == expected,
                        "remaining distance " + i);
                updates++;
            }
            if (arrival > 0 && i == arrival - 100) check(updates > 1 && frames.size() == updates + 1, "early arrival");
            if (arrival > 0 && i == arrival)
                check(frames.size() == updates + 2 && frames.get(updates + 1)[0] == 3
                        && DanpungStockArrival.hold(), "arrived");
            if (arrival > 0 && i == arrival + 2900) check(frames.size() == updates + 2, "full 3 seconds");
            if (arrival > 0 && i == arrival + 3000)
                check(frames.size() == updates + 3 && frames.get(updates + 2)[0] == 0
                        && !DanpungStockArrival.hold(), "compass");
        }
        if (arrival < 0) check(arrival == -3L ? frames.size() == 1
                : frames.size() == 2 && frames.get(1)[0] == 0, "never fabricate an arrival or erase CP");
        check(!DanpungStockArrival.hold(), "bounded after end");
        DanpungArrival.cancel();
    }

    // No real MICOM service exists on the host. Only the samples supplied by
    // each test may affect the stop clock, including failed reads.
    static void useSyntheticSpeed() throws Exception {
        RuntimeFixture.resetSpeed();
        java.lang.reflect.Field running = DanpungStandard.class.getDeclaredField("samplerRunning");
        running.setAccessible(true);
        running.setBoolean(null, true);
    }

    // The receiver can be stationary or have no MICOM reading when AA ends.
    // Never turn missing samples, a paused clock or a different owner into travel.
    private static void stoppedEnd(App app, int scenario) throws Exception {
        Manager m = arrivalManager(P2);
        long t = approachAt += 30000L;
        SystemClock.T = t;
        DanpungStandard.sample(scenario == 1 ? 36 : 0, t);
        DanpungNavBridge.navStatus(1);
        m.turn(39, 3, 19);
        int meters = scenario == 4 ? 0 : 10;
        m.input(position(meters, meters), true, 0, 0, meters);
        DanpungNavBridge.navStatus(2);
        check(DanpungNavBridge.clear(m), "stationary clear");
        DanpungNavBridge.released(m);
        android.content.Intent request = app.broadcasts.get(app.broadcasts.size() - 1);
        java.util.ArrayList<float[]> frames = m.mClusterService.tbt;
        StockPlayback.reset();
        java.util.ArrayList<Object[]> replay = new java.util.ArrayList<Object[]>();
        StockPlayback.replay = replay;
        try {
            DanpungStockCluster.data(StockPlayback.class, false, 0, new int[]{13,0,0,0,0,0,0,0}, null, null, null);
            DanpungStockCluster.data(StockPlayback.class, false, 2, new int[]{1}, null, null, null);
            if (scenario == 1 || scenario == 3 || scenario == 5) useSyntheticSpeed();
            DanpungStockArrival.receive(request, m.mClusterService);
            if (scenario == 4) check(frames.get(0)[0] == 3, "confirmed zero metres even at rest");
            else check(frames.get(0)[0] == 112, "wait for movement");
            int updates = 0;
            for (int i = 100; i <= 7500; i += 100) {
                SystemClock.T = t + i;
                if (scenario == 2 && i >= 2900 || scenario == 3 && i >= 1200
                        || scenario == 7 && i >= 3100) DanpungStandard.sample(36, SystemClock.T);
                else if (scenario == 5 && i == 1600) DanpungStandard.sample(0, SystemClock.T);
                else if (scenario != 1 && scenario != 3 && scenario != 5) DanpungStandard.sample(0, SystemClock.T);
                if (scenario == 6 && i == 2700) DanpungMainOwner.sent(2);
                runArrival();
                if (scenario == 6) continue;
                if (i == 2900 && scenario != 3)
                    check(DanpungStockArrival.hold() && frames.size() == 1, "keep through 2.9s " + scenario);
                if (scenario == 0 || scenario == 7) {
                    if (i == 3000) check(frames.size() == 2 && frames.get(1)[0] == 3
                            && !DanpungStockArrival.allow(8), "near destination stop " + scenario);
                    if (i == 5900) check(frames.size() == 2, "hold icon after subsequent samples");
                    if (i == 6000) check(frames.size() == 3 && frames.get(2)[0] == 0
                            && !DanpungStockArrival.hold(), "release near stop " + scenario);
                } else if (scenario == 2 || scenario == 3) {
                    int when = scenario == 2 ? 3900 : 2200;
                    if (frames.size() > updates + 1 && frames.get(updates + 1)[0] == 112) {
                        check(i < when && frames.get(updates + 1)[3] == (when - i) / 100,
                                "deduct only after restart " + scenario);
                        updates++;
                    }
                    if (i == when - 100) check(updates > 0 && frames.size() == updates + 1, "no stopped time");
                    if (i == when) check(frames.size() == updates + 2 && frames.get(updates + 1)[0] == 3, "resume " + scenario);
                    if (i == when + 3000) check(frames.size() == updates + 3 && frames.get(updates + 2)[0] == 0, "release after resume");
                } else if (i == 3000) {
                    check(frames.size() == 2 && frames.get(1)[0] == 0 && !DanpungStockArrival.hold(),
                            "three second deadline " + scenario);
                }
            }
            if (scenario == 6) check(frames.size() == 1 && replay.isEmpty(), "never clear takeover");
            else {
                check(replay.size() == 1 && ((Integer)replay.get(0)[0]).intValue() == 0
                        && ((int[])replay.get(0)[1])[0] == 8, "restore compass, never an old turn");
                boolean arrival = scenario == 0 || scenario == 2 || scenario == 3 || scenario == 7;
                check(frames.size() == updates + (arrival ? 3 : 2), "no late resurrection");
            }
        } finally {
            StockPlayback.replay = null;
            StockPlayback.reset();
            DanpungStockArrival.cancel();
            DanpungArrival.cancel();
        }
    }

    /** Drive both senders through their actual ownership handover and a separate Navi speed stream. */
    private static final class Handover {
        final Manager manager;
        final java.util.List<float[]> frames;
        final long start = approachAt += 70000L;
        final String label;

        Handover(App app, boolean cp, int target, int speed, String name) throws Exception {
            this(app, cp, target, speed, name, 0);
        }

        Handover(App app, boolean cp, int target, int speed, String name, int delay) throws Exception {
            this(app, cp, target, speed, name, delay, false);
        }

        Handover(App app, boolean cp, int target, int speed, String name, int delay, boolean round) throws Exception {
            label = (cp ? "CP " : "AA ") + name;
            manager = arrivalManager(P2);
            frames = manager.mClusterService.tbt;
            SystemClock.T = start;
            DanpungStandard.sample(speed, start);
            int display = Math.min(target, 10);
            int count = app.broadcasts.size();
            if (cp) {
                DanpungMainOwner.sent(2);
                String active = DanpungMainOwner.activeToken(2);
                check(!DanpungMainOwner.publishCp(target, display, 113, active), label + " still active");
                DanpungMainOwner.cleared(2);
                String clear = DanpungMainOwner.clearedToken(2);
                check(DanpungMainOwner.publishCp(target, display, 113, clear), label + " release");
            } else {
                DanpungNavBridge.navStatus(1);
                manager.turn(39, 3, 19);
                manager.input(position(display, target), true, 0, 0, display);
                check(app.broadcasts.size() == count, label + " still active");
                DanpungNavBridge.navStatus(2);
                check(DanpungNavBridge.clear(manager), label + " release");
                DanpungNavBridge.released(manager);
            }
            check(app.broadcasts.size() == count + 1, label + " single request");
            android.content.Intent msg = app.broadcasts.get(count);
            check(msg.getIntExtra("meters", -1) == target && msg.getIntExtra("role", -1) == (cp ? 2 : 1),
                    label + " longer distance and source");
            SystemProperties.set("persist.danpung.dist.round", round ? "1" : "0");
            useSyntheticSpeed();
            if (delay > 0) {
                DanpungLane.projForTest = Boolean.TRUE;
                try {
                    DanpungStockArrival.receive(msg, manager.mClusterService);
                    check(frames.isEmpty(), label + " no write while phone still owns screen");
                } finally {
                    DanpungLane.projForTest = Boolean.FALSE;
                }
                tick(delay, speed);
            } else {
                if (speed >= 0) DanpungStandard.sample(speed, start);
                DanpungStockArrival.receive(msg, manager.mClusterService);
            }
            check(frames.size() == 1 && frames.get(0)[0] == (cp ? 113 : 112)
                    && frames.get(0)[3] == display, label + " preserve last destination");
        }

        void tick(int elapsed, int speed) {
            SystemClock.T = start + elapsed;
            DanpungStandard.sample(speed, SystemClock.T);
            runArrival();
        }

        void expectArrival(int elapsed) {
            check(frames.size() == 2 && frames.get(1)[0] == 3 && DanpungStockArrival.hold(),
                    label + " confirmed after " + elapsed);
            tick(elapsed + 2999, 0);
            check(frames.size() == 2 && !DanpungStockArrival.allow(8), label + " retain icon");
            tick(elapsed + 3000, 0);
            check(frames.size() == 3 && frames.get(2)[0] == 0 && !DanpungStockArrival.hold(),
                    label + " release exactly once");
        }

        void expectClear() {
            check(frames.size() == 2 && frames.get(1)[0] == 0 && !DanpungStockArrival.hold(),
                    label + " no synthetic arrival");
        }
    }

    private static void slowApproach(App app, boolean cp) throws Exception {
        for (int[] route : new int[][]{{25,6,15000}, {40,5,28800}, {40,3,48000}, {60,5,43200}}) {
            int speed = route[1], crossing = route[2];
            Handover hand = new Handover(app, cp, route[0], speed, "crawl " + crossing);
            for (int t = 100; t < crossing; t += 100) {
                hand.tick(t, speed);
                check(DanpungStockArrival.hold() && !DanpungStockArrival.allow(8), hand.label + " active " + t);
                float[] frame = hand.frames.get(hand.frames.size() - 1);
                check(frame[0] == (cp ? 113 : 112) && frame[3] > 0, hand.label + " destination " + t);
            }
            hand.tick(crossing, speed);
            int n = hand.frames.size();
            check(n > 2 && hand.frames.get(n - 1)[0] == 3, hand.label + " arrived");
            hand.tick(crossing + 2999, 0);
            check(hand.frames.size() == n && !DanpungStockArrival.allow(8), hand.label + " icon retained");
            hand.tick(crossing + 3000, 0);
            check(hand.frames.size() == n + 1 && hand.frames.get(n)[0] == 0
                    && !DanpungStockArrival.hold(), hand.label + " compass");
        }
        for (int reason = 0; reason < 6; reason++) {
            Handover hand = new Handover(app, cp, reason == 4 ? 24 : 60, 5, "extension guard " + reason);
            for (int t = 100; t <= 16000; t += 100) hand.tick(t, 5);
            check(DanpungStockArrival.hold(), hand.label + " still moving");
            int n = hand.frames.size();
            if (reason == 0) {
                DanpungMainOwner.sent(cp ? 1 : 2);
                hand.tick(16100, 5);
                check(hand.frames.size() == n && !DanpungStockArrival.hold(), hand.label + " peer wins");
            } else if (reason == 1) {
                hand.tick(16501, 5);
                check(!DanpungStockArrival.hold(), hand.label + " stalled callback");
            } else if (reason == 5) {
                for (int t = 16100; t <= 62000; t += 100) hand.tick(t, 1);
                check(!DanpungStockArrival.hold(), hand.label + " movement bounded");
            } else {
                for (int t = 16100; t <= 19600; t += 100) hand.tick(t, reason == 2 ? -1 : 0);
                check(DanpungStockArrival.hold() == (reason == 4), hand.label + " stop vs missing");
                check(hand.frames.get(hand.frames.size() - 1)[0] == (reason == 4 ? 3 : 0), hand.label + " icon");
                hand.tick(22100, 0);
            }
            if (reason != 4)
                for (float[] frame : hand.frames) check(frame[0] != 3, hand.label + " no fabricated arrival");
        }
    }

    // GPM retains both slots instead of handing over to Navi when it can delay release.
    private static void heldCrawl() {
        Manager m = arrivalManager(P2);
        long at = approachAt += 70000L;
        SystemClock.T = at;
        DanpungStandard.sample(5, at);
        DanpungNavBridge.navStatus(1);
        m.turn(39, 3, 19);
        m.input(position(26, 40), true, 0, 0, 26);
        DanpungNavBridge.navStatus(2);
        m.releaseGuidance();
        for (int elapsed = 0; elapsed <= 31800; elapsed += 100) {
            SystemClock.T = at + elapsed;
            DanpungStandard.sample(5, SystemClock.T);
            for (Runnable job : new java.util.ArrayList<Runnable>(Handler.Q)) {
                if (job instanceof DanpungApproach) { Handler.Q.remove(job); job.run(); }
            }
            if (elapsed < 31800) check(m.blanks == 0 && !DanpungStockArrival.allow(8)
                    && DanpungMainOwner.aaFinishing() && DanpungArrival.retaining(m), "retained " + elapsed);
            int n = m.mClusterService.tbt.size();
            if (elapsed >= 28800 && elapsed < 31800)
                check(m.mClusterService.tbt.get(n - 1)[0] == 3
                        && m.mClusterService.ahead.get(0)[2] == 3, "both slots arrived");
        }
        check(m.blanks == 1 && !DanpungMainOwner.aaFinishing(), "single delayed release");
    }

    private static void nearStop(App app, boolean cp) throws Exception {
        for (boolean round : new boolean[]{false, true}) {
            Handover moving = new Handover(app, cp, 20, 18, "countdown rounding=" + round, 0, round);
            HostCpStandardTest.FakeCluster cluster = moving.manager.mClusterService;
            int icon = cp ? 113 : 112;
            check(cluster.ahead.size() == 1 && cluster.ahead.get(0)[2] == icon, moving.label + " HUD icon");
            for (int i = 1; i <= 7; i++) {
                moving.tick(i * 500, 18);
                int raw = 10 - 5 * i / 4;
                int main = round && raw >= 5 ? 10 : raw;
                float[] frame = moving.frames.get(moving.frames.size() - 1);
                check(frame[0] == icon && frame[3] == main && frame[6] == 0
                        && java.util.Arrays.equals(cluster.hudDistances.get(i), new int[]{0,0,raw,0,0,0,0,0,0}),
                        moving.label + " HUD and main " + i);
            }
            int count = round ? 4 : 8;
            check(moving.frames.size() == count && cluster.ahead.size() == 1, moving.label + " no duplicate writes");
            moving.tick(4000, 18);
            check(moving.frames.size() == count + 1 && moving.frames.get(count)[0] == 3
                    && cluster.ahead.get(1)[2] == 3 && cluster.hudDistances.get(8)[2] == 0, moving.label + " arrival");
            moving.tick(7000, 0);
            check(moving.frames.size() == count + 2 && moving.frames.get(count + 1)[0] == 0
                    && cluster.ahead.get(2)[1] == 0 && cluster.hudDistances.get(9)[2] == 0, moving.label + " clear");
        }

        Handover h = new Handover(app, cp, 10, 0, "10 m, 500 ms samples");
        for (int i = 500; i < 3000; i += 500) h.tick(i, 0);
        h.tick(2999, 0);
        check(h.frames.size() == 1 && DanpungStockArrival.hold(), h.label + " no early icon");
        h.tick(3000, 0);
        h.expectArrival(3000);

        h = new Handover(app, cp, 11, 0, "10 m displayed, 11 m remaining");
        for (int i = 250; i <= 3000; i += 250) h.tick(i, 0);
        h.expectClear();

        // The decision uses exact integrated distance, not rounded display metres.
        for (int speed : new int[]{35, 36}) {
            h = new Handover(app, cp, 11, speed, "100 ms at " + speed);
            h.tick(100, speed);
            for (int i = 200; i <= 3200; i += 250) h.tick(i, 0);
            if (speed == 36) h.expectArrival(3200);
            else h.expectClear();
        }

        // An asynchronous first read must not borrow time from the phone.
        h = new Handover(app, cp, 10, -1, "first zero at 500 ms");
        for (int i = 500; i <= 3000; i += 250) h.tick(i, 0);
        h.tick(3499, 0);
        check(h.frames.size() == 1 && DanpungStockArrival.hold(), h.label + " wait for proof");
        h.tick(3500, 0);
        h.expectArrival(3500);

        for (int delay : new int[]{750, 1500}) {
            h = new Handover(app, cp, 10, 0, "slow projection release " + delay, delay);
            for (int i = 250; i <= 3000; i += 250) h.tick(delay + i, 0);
            h.expectArrival(delay + 3000);
        }

        // A continuous stream may straddle the request. Only its first
        // actual post-request zero starts the three seconds of proof.
        h = new Handover(app, cp, 10, -1, "already stopped before handover");
        DanpungStandard.sample(0, h.start - 250);
        for (int i = 250; i <= 3000; i += 250) h.tick(i, 0);
        check(h.frames.size() == 1 && DanpungStockArrival.hold(), h.label + " ignore pre-request zero");
        h.tick(3250, 0);
        h.expectArrival(3250);

        // Re-reading the same cached zero at 3000 ms is not a new sample.
        h = new Handover(app, cp, 10, 0, "last sample delayed");
        for (int i = 250; i <= 2750; i += 250) h.tick(i, 0);
        SystemClock.T = h.start + 3000;
        runArrival();
        check(h.frames.size() == 1 && DanpungStockArrival.hold(), h.label + " no cached proof");
        h.tick(3250, 0);
        h.expectArrival(3250);

        for (int bad : new int[]{-1, 511}) {
            h = new Handover(app, cp, 10, 0, "invalid sample " + bad);
            for (int i = 250; i <= 3000; i += 250) h.tick(i, i == 1500 ? bad : 0);
            h.expectClear();
        }
        h = new Handover(app, cp, 10, 0, "501 ms gap");
        h.tick(501, 0);
        for (int i = 750; i <= 3000; i += 250) h.tick(i, 0);
        h.expectClear();

        h = new Handover(app, cp, 10, 0, "out-of-order speed");
        h.tick(250, 0);
        DanpungStandard.sample(0, h.start + 249);
        for (int i = 500; i <= 3000; i += 250) h.tick(i, 0);
        h.expectClear();

        h = new Handover(app, cp, 10, 0, "moving at deadline");
        for (int i = 250; i <= 2750; i += 250) h.tick(i, 0);
        h.tick(3000, 1);
        h.expectClear();

        h = new Handover(app, cp, 10, 0, "new phone at deadline");
        for (int i = 250; i <= 2750; i += 250) h.tick(i, 0);
        DanpungMainOwner.sent(cp ? 1 : 2);
        h.tick(3000, 0);
        check(h.frames.size() == 1 && !DanpungStockArrival.hold(), h.label + " no writes");
        DanpungMainOwner.cancelCp();
        DanpungArrival.cancel();
    }

    private static void arrival() throws Exception {
        App app = new App();
        java.lang.reflect.Field a = DanpungTrapBar.class.getDeclaredField("application");
        a.setAccessible(true);
        a.set(null, app);
        DanpungLane.projForTest = Boolean.FALSE;
        try {
            for (int meters : new int[]{-1, 0, 19, 20, 26, 30, 31, 32, 60, 61}) {
                for (int total : new int[]{-1, 26, 30, 31, 40, 49, 60, 61}) {
                    Manager m = arrivalManager(P1);
                    m.turn(39, 3, 19);
                    byte[] pos = total < 0 ? new Wire().message(1, new Wire().message(1,
                            new Wire().integer(1, meters).bytes()).bytes()).bytes() : position(meters, total);
                    m.input(pos, true, 0, 0, meters);
                    if (meters >= 0) check(DanpungTurn.standard(112, 0, meters, 0)[0] == 112, "destination before end");
                    boolean eligible = meters >= 0 && meters <= 60 && total <= 60;
                    int n = app.broadcasts.size();
                    DanpungNavBridge.navStatus(2);
                    if (eligible) {
                        check(DanpungNavBridge.canClear(m) && DanpungNavBridge.clear(m),
                                "stock release path through clearHudExtras");
                    }
                    DanpungNavBridge.released(m);
                    DanpungNavBridge.navStatus(2);
                    DanpungNavBridge.released(m);
                    check(app.broadcasts.size() == n + (eligible ? 1 : 0), "arrival " + meters + "/" + total);
                    DanpungArrival.cancel();
                }
            }
            for (int failure = 0; failure < 5; failure++) {
                Manager m = arrivalManager(P1);
                m.turn(39, 3, 19);
                m.fail = failure == 3;
                m.input(position(20, 25), true, 0, 0, 20);
                int n = app.broadcasts.size();
                if (failure == 0) DanpungNavBridge.stopped(m, 1);
                if (failure == 1) DanpungNavBridge.navStatus(3);
                if (failure == 2) DanpungMainOwner.sent(2);
                DanpungNavBridge.navStatus(2);
                if (failure == 4) DanpungNavBridge.unconfirmed(m);
                DanpungNavBridge.released(m);
                check(app.broadcasts.size() == n, "no false arrival " + failure);
                DanpungNavBridge.navStatus(1);
            }
            for (int mode = 0; mode < 7; mode++) {
                Manager m = arrivalManager(P1);
                time(500000L + mode * 30000L + 1);
                m.turn(39, 3, 19);
                m.input(position(0, 0), true, 0, 0, 0);
                DanpungNavBridge.navStatus(2);
                DanpungNavBridge.released(m);
                android.content.Intent msg = app.broadcasts.get(app.broadcasts.size() - 1);
                long t = SystemClock.T;
                if (mode == 4) DanpungGuide.noHandler = true;
                if (mode == 5) SystemClock.T += 1501;
                DanpungStockArrival.receive(msg, m.mClusterService);
                if (mode == 4 || mode == 5) {
                    check(!DanpungStockArrival.hold() && m.mClusterService.tbt.isEmpty(), "failed or late request");
                    continue;
                }
                DanpungStockArrival.receive(msg, m.mClusterService);
                check(DanpungStockArrival.hold() && !DanpungStockArrival.allow(8)
                        && m.mClusterService.tbt.size() == 1 && m.mClusterService.tbt.get(0)[0] == 3, "arrived once");
                SystemClock.T = t + 2999;
                if (mode == 1) DanpungMainOwner.sent(2);
                if (mode == 2) check(DanpungStockArrival.allow(13), "new stock TBT");
                if (mode == 3) SystemProperties.S.put("sys.danpung.accstop", "1");
                if (mode == 6) DanpungNavBridge.navStatus(1);
                runArrival();
                if (mode == 0) {
                    check(m.mClusterService.tbt.size() == 1 && DanpungStockArrival.hold(), "2999 ms");
                    SystemClock.T = t + 3000;
                    runArrival();
                    check(m.mClusterService.tbt.size() == 2 && !DanpungStockArrival.hold(), "3000 ms");
                    SystemClock.T = t + 3500;
                    runArrival();
                    check(!DanpungStockArrival.hold() && DanpungStockArrival.allow(8), "3500 ms");
                } else {
                    check(!DanpungStockArrival.hold() && m.mClusterService.tbt.size() == (mode == 6 ? 2 : 1),
                            "old arrival gives way " + mode);
                }
            }
            for (int scenario = 0; scenario < 8; scenario++) stoppedEnd(app, scenario);
            nearStop(app, false);
            nearStop(app, true);
            slowApproach(app, false);
            slowApproach(app, true);
            heldCrawl();
            for (String policy : new String[]{"", P1, P2}) {
                approach(app, policy, 32, 44, 42, 3800L);
                approach(app, policy, 44, 32, 42, 3800L);
                approach(app, policy, 26, 40, 36, 4000L);
                approach(app, policy, 10, 15, 0, -1L);
                approach(app, policy, 32, 44, 42, -2L);
                approach(app, policy, 32, 44, 42, -3L);
                approach(app, policy, 32, 44, 42, -4L);
                approach(app, policy, 32, 44, 42, -5L);
                Manager m = manager(policy);
                m.turn(39, 3, 19);
                m.input(position(19, 20), true, 0, 0, 19);
                check(DanpungTurn.standard(112, 0, 19, 0)[0] == 3, "base early arrival unchanged");
            }
        } finally {
            DanpungLane.projForTest = null;
            DanpungStockArrival.cancel();
            DanpungArrival.cancel();
            a.set(null, null);
        }
    }

    private static void runArrival() {
        for (Runnable r : new java.util.ArrayList<Runnable>(Handler.Q)) {
            if (r instanceof DanpungStockArrival) {
                Handler.Q.remove(r);
                r.run();
            }
        }
    }

    private static void diagnostics() {
        Manager m = right(P2, 1000);
        android.util.Log.LINES.clear();
        SystemProperties.P.put("sys.danpung.diag", 1);
        time(2100); m.pos(998);
        SystemProperties.P.put("sys.danpung.diag", 0);
        SystemProperties.P.put("persist.danpung.log", 1);
        time(4200); m.pos(990);
        for (String line : android.util.Log.LINES)
            if (line.contains(" navfilter ")) throw new AssertionError("trace outside developer logging");
        android.util.Log.LINES.clear();
        SystemProperties.P.put("sys.danpung.diag", 1);
        time(5200); m.pos(300);
        due(6700); m.assertRight(300);
        boolean held = false, confirmed = false;
        String seq = null;
        int lines = 0;
        for (String line : android.util.Log.LINES) {
            int mark = line.indexOf("navfilter v=1 seq=");
            if (mark < 0) continue;
            lines++;
            String item = line.substring(mark);
            check(item.matches("navfilter v=1( [a-z]+=-?[0-9]+)+"), "closed numeric schema");
            if (item.endsWith(" tx=0")) {
                seq = item.split(" ")[2];
                held = item.contains("type=8 base=300 target=8 view=990 age=1000 kmh=60 wait=1500 why=2");
            }
            if (item.endsWith(" tx=1"))
                confirmed = item.split(" ")[2].equals(seq) && item.contains("target=8 view=300 age=1500 kmh=60 wait=0");
        }
        check(lines == 2 && held && confirmed, "one decision and one synchronous receipt");
        SystemProperties.P.clear();
        time(9000);
        DanpungLog.on();
        android.util.Log.LINES.clear();
    }

    static void edge(int sequence, int state) throws Exception {
        java.lang.reflect.Field receiver = DanpungTunnel.class.getDeclaredField("projection");
        receiver.setAccessible(true);
        if (sequence == 1) {
            receiver.set(null, null);
            DanpungTunnel.attachProjection(1);
        }
        long now = SystemClock.T;
        android.content.Intent event = new android.content.Intent("kr.danpung.action.TUNNEL_SAMPLE")
                .putExtra("v", 1).putExtra("side", 1).putExtra("gen", 0).putExtra("seq", sequence)
                .putExtra("sent", now).putExtra("epoch", START).putExtra("at", now).putExtra("state", state);
        ((DanpungTunnel) receiver.get(null)).onReceive(null, event);
        check(DanpungTunnel.projectionState(now) == state, "tunnel relay");
    }

    /** A missing module disables the filter. The GPM callback must still reach base guidance. */
    private static void withoutNative() throws Exception {
        try {
            kr.danpung.dnative.DAaBridge.nativeRouteFilter(new int[0]);
            throw new AssertionError("DAA loaded in the missing-library test");
        } catch (UnsatisfiedLinkError expected) {
            // The following calls go through the production hook, with no catch in the test.
        }
        useSyntheticSpeed();
        for (String policy : new String[]{P1, P2}) {
            Manager m = right(policy, 390);
            time(1000); m.turn(2, 3, 2); m.pos(675);
            check(m.event == 2 && m.meters == 675 && m.sent == 2, "base guidance without DAA");
            time(2000); m.pos(658);
            due(14000);
            check(m.event == 2 && m.meters == 658 && m.sent == 3, "no delayed filtered output without DAA");
            HostTunnelMotionTest.withoutNative(policy);
        }
        System.out.println("HostRouteFilterTest missing DAA checks=" + checks);
    }

    private static void interruptedDelivery() {
        StringBuilder bad=new StringBuilder();
        for (String policy:new String[]{P1,P2}) for(int i=0;i<5;i++) {
            final int change=i;
            final Manager m=right(policy,1000);
            time(1000);m.turn(2,3,2);m.pos(300);
            m.assertRight(1000);
            final int before=m.distances;
            m.onDeliveredTurn=new Runnable(){public void run(){
                if(change==1)DanpungMainOwner.sent(2);
                if(change==2)DanpungNavBridge.navStatus(2);
                if(change==3)DanpungNavBridge.navStatus(3);
                if(change==4)DanpungNavBridge.destroying(m);
            }};
            due(13000);
            if(m.onDeliveredTurn!=null||m.distances!=before+(i==0?1:0)||m.sent!=(i==0?2:1)
                    ||i==1&&!DanpungMainOwner.ownsActive(2))
                bad.append(" c").append(i).append(" distances=").append(m.distances-before)
                        .append(" sent=").append(m.sent).append(" cp=").append(DanpungMainOwner.ownsActive(2));
        }
        check(bad.length()==0,"retired turn delivered a distance:"+bad);
    }

    private static void interruptedInvalidation() {
        StringBuilder bad = new StringBuilder();
        for (String policy : new String[]{"",P1,P2}) for (final int test : new int[]{0,1,2,3}) {
            final Manager m = right(policy, 1000);
            m.mClusterService.duringMain = new Runnable() {
                public void run() {
                    if ((test & 2) != 0) time(1100);
                    m.turn(8, 2, 4);
                    m.pos(999);
                }
            };
            if ((test & 1) == 0) DanpungNavBridge.invalidate(m);
            else DanpungNavBridge.stopped(m, 1);
            boolean kept = DanpungNavBridge.mainKept();
            DanpungNav.Snapshot retained = DanpungNav.snapshot(m, DanpungGuide.now());
            boolean fresh = retained != null && retained.fresh && retained.currentDistance == 999;
            if (!kept || !fresh || m.mClusterService.duringMain != null || m.sent != 2)
                bad.append(" test=").append(test).append(" sent=").append(m.sent).append(" kept=").append(kept).append(" fresh=").append(fresh);
        }
        check(bad.length() == 0, "old invalidation erased new navigation" + bad);
    }
    private static void interruptedClear() {
        StringBuilder bad=new StringBuilder();
        for(String p:new String[]{"",P1,P2})for (int i=0;i<=3;i++) {
            final int role=i;
            final Manager m=right(p,1000);
            final String[] newer={null};
            m.mClusterService.duringMain=new Runnable(){public void run(){
                if(role==3) {
                    m.turn(8,2,4);m.pos(999);
                } else if(role!=0) DanpungMainOwner.sent(role);
                if(role!=0)newer[0]=DanpungMainOwner.activeToken(role==3?1:role);
            }};
            DanpungNavBridge.dropMain();
            if(m.mClusterService.duringMain!=null||m.mClusterService.tbt.size()!=1||
                    (role==0?!DanpungMainOwner.ownsClear(1):newer[0]==null
                    ||!newer[0].equals(SystemProperties.get(DanpungMainOwner.KEY,""))
                    ||role==3&&!DanpungNavBridge.mainKept()))
                bad.append(" role=").append(role).append(" new=").append(newer[0]!=null)
                    .append(" cleared=").append(DanpungMainOwner.ownsClear(1));
        }
        check(bad.length()==0,"old clear took new write:"+bad);
    }

    private static void fencedDelivery() throws Exception {
        StringBuilder bad=new StringBuilder();
        App context=new App();
        java.lang.reflect.Field app=DanpungTrapBar.class.getDeclaredField("application");
        app.setAccessible(true);
        Object previous=app.get(null);
        app.set(null,context);
        try {
            for(int i=0;i<6;i++) for(int r=1;r<=2;r++){
                final int mode=i,role=r;
                arrivalManager(P1);
                if(r==1)DanpungMainOwner.sent(1);
                else DanpungMainOwner.cleared(2);
                String token=SystemProperties.get(DanpungMainOwner.KEY,"");
                int n=context.broadcasts.size();
                SystemProperties.afterArrival=new Runnable(){public void run(){
                    if(mode==1)DanpungMainOwner.sent(3-role);
                    if(mode==2)SystemProperties.set("sys.danpung.accstop","1");
                    if(mode==3)SystemProperties.set("persist.danpung.arrival","0");
                    if(mode==4)SystemProperties.set(DanpungMainOwner.ARRIVAL,"newer");
                    if(mode==5)SystemProperties.set("sys.danpung.accgen","8420");
                }};
                boolean sent=DanpungMainOwner.publishArrival(r,DanpungMapTheme.generation(),20,20,112,0,token);
                if(SystemProperties.afterArrival!=null || sent!=(i==0)||context.broadcasts.size()!=n+(i==0?1:0)
                        ||!(i==0?token:i==4?"newer":"").equals(SystemProperties.get(DanpungMainOwner.ARRIVAL,"")))
                    bad.append(" receipt").append(i).append('/').append(r).append(" sent=").append(sent);
            }
        }finally{SystemProperties.afterArrival=null;app.set(null,previous);}
        byte[] row=new Wire().message(1,new Wire().integer(1,1).integer(2,1).bytes()).bytes();
        for(String policy:new String[]{P1,P2})for(int i=0;i<3;i++){
            final int mode=i;
            final Manager m=right(policy,1000);
            time(1000);m.input(state(step(2,"step2",row,row)),false,3,2,-1);m.pos(300);
            m.assertRight(1000);
            final int before=m.distances;
            m.mClusterService.duringLane=new Runnable(){public void run(){
                if(mode==1)DanpungMainOwner.sent(2);
                if(mode==2)DanpungMainOwner.sent(1);
            }};
            due(13000);
            if(m.mClusterService.duringLane!=null||m.distances!=before+(i==0?1:0)||m.event!=(i==0?2:4)
                    ||i==1&&!DanpungMainOwner.ownsActive(2))
                bad.append(" draw").append(i).append(" hook=").append(m.mClusterService.duringLane==null)
                        .append(" ev=").append(m.event).append(" dist=").append(m.distances-before);
        }
        check(bad.length()==0,"obsolete notification or callback:"+bad);
    }

    private static void brokenTurnBridge() throws Exception {
        java.lang.reflect.Field slot = DanpungAaLink.class.getDeclaredField("port");
        slot.setAccessible(true);
        final int[] calls = new int[1];
        Object prior = DanpungAaLink.port();
        Object missing = java.lang.reflect.Proxy.newProxyInstance(DanpungAaLink.Port.class.getClassLoader(),
                new Class<?>[] { DanpungAaLink.Port.class }, new java.lang.reflect.InvocationHandler() {
            public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] args) {
                calls[0]++;
                throw new NoClassDefFoundError("receiver class no longer linked");
            }
        });
        slot.set(null, missing);
        try {
            check(DanpungAaLink.turn(1, new int[0], 0, 0) == -1, "broken turn port rejects sample");
            check(DanpungAaLink.turn(1, new int[0], 0, 0) == -1 && !DanpungAaLink.mainKept()
                    && calls[0] == 1 && DanpungAaLink.port() == null, "broken turn port latched once");
        } finally {
            slot.set(null, prior);
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length==1 && "--clear".equals(args[0])) {
            useSyntheticSpeed();interruptedClear();
            System.out.println("AA clear callback: 12 trials passed");return;
        }
        if (args.length==1 && "--fenced".equals(args[0])) {
            useSyntheticSpeed();fencedDelivery();
            System.out.println("AA and CP publication changes: 18 trials passed");return;
        }
        if (args.length == 1 && "--no-native".equals(args[0])) {
            withoutNative();
            return;
        }
        if (args.length == 1 && "--delivery".equals(args[0])) {
            useSyntheticSpeed();interruptedDelivery();
            System.out.println("AA delayed callbacks: 10 trials passed");return;
        }
        if (args.length > 0) System.load(args[0]);
        useSyntheticSpeed();
        interruptedDelivery();
        fencedDelivery();
        interruptedClear();
        DanpungRoutePolicy row = DanpungRoutePolicy.decode(
                "1.fedcba9876543210.1,8,40,1000,100,1500,12000,1,30,0,-120,80,1");
        int[] filter = new int[28];
        row.fill(filter);
        check(row.trace == 0xfedcba && row.revision.equals("fedcba9876543210") && row.alternateFork
                && row.paired && !row.confirm && row.minDelta == -120 && row.maxDelta == 80
                && java.util.Arrays.equals(java.util.Arrays.copyOfRange(filter,17,28),
                    new int[]{1,0,8,40,1000,100,1500,12000,1,30,1}), "decoded native policy");
        DanpungRoutePolicy disabled = DanpungRoutePolicy.decode(null);
        disabled.fill(filter);
        check(disabled == DanpungRoutePolicy.OFF && disabled.trace == 0 && !disabled.alternateFork
                && disabled.minDelta == -120 && disabled.maxDelta == 80
                && java.util.Arrays.equals(java.util.Arrays.copyOfRange(filter,17,28),
                    new int[]{0,0,8,40,1000,100,1500,12000,0,30,0}), "native defaults");
        Manager off = right("", 677);
        time(1000); off.turn(2, 3, 2); off.pos(348);
        check(off.event == 2 && off.meters == 348, "off uses base guidance");
        for (String bad : new String[]{"", "2." + P2.substring(2), P2 + ",0", P2 + ",120,5", P2.replace(",30,1,", ",61,1,"),
                P1.replace("12000", "2499"), P1.replace(",80,", ",251,"), P1.replace(",-120,", ",+1,")})
            check(DanpungRoutePolicy.decode(bad) == DanpungRoutePolicy.OFF, "malformed policy");
        sequence(P1); sequence(P2);
        fartherNames(P1); fartherNames(P2);
        lateDrawing(P1); lateDrawing(P2);
        tenMinutes(P1); tenMinutes(P2);
        silentDrive(P1); silentDrive(P2);
        stuckDistance(P1); stuckDistance(P2);
        firstAlertNewTime(P1); firstAlertNewTime(P2);
        turnJustPassed(P1); turnJustPassed(P2);
        Manager raw = right("", 390);
        time(1000); raw.turn(2, 3, 2); raw.pos(675);
        check(raw.event == 2 && raw.meters == 675, "farther name without filter");
        forksAndCircles();
        repeatedPosition();
        refreshWhileStateIsHandled();
        receiptAndRefresh();
        retainBothOutputs();
        arrivalAck(112, -1, false);
        arrivalAck(112, -1, true);
        arrivalAck(3, -1, false);
        arrivalAck(112, -2, false);
        arrival();
        RuntimeFixture.resetSpeed();
        diagnostics();
        interruptedInvalidation();
        brokenTurnBridge();
        RuntimeFixture.resetTurn();
        DanpungTurn.noteEmitted(3, 2, 22);
        int exit = DanpungTurn.hudIcon(66, 3, 2, 30);
        check(exit == 81 || exit == 164, "live right exit uses its HUD variant");
        DanpungTurn.tunnelMeters = 175;
        DanpungTurn.reset("navstatus-3");
        check(DanpungTurn.hudIcon(66, 3, 2, 30) == exit, "delayed drawing must keep the old symbol");
        DanpungTurn.noteEmitted(3, 2, 6);
        int ordinary = DanpungTurn.hudIcon(66, 3, 2, 30);
        check(ordinary == 66, "retired right exit must not affect a later HUD icon, got " + ordinary);
        int unknown = DanpungTurn.hudIcon(66, 3, 0, 30);
        check(unknown == 66, "side zero is not an exit receipt, got " + unknown);
        check(DanpungTurn.tunnelMeters == -1, "retired tunnel distance must be empty");
        System.out.println("HostRouteFilterTest checks=" + checks);
    }
}
