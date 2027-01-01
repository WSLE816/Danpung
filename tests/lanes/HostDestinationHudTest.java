// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import kr.danpung.test.RuntimeFixture;

import android.os.SystemProperties;
import android.util.Log;
import static kr.danpung.NavigationMessageTest.position;
import static kr.danpung.NavigationMessageTest.state;
import static kr.danpung.NavigationMessageTest.step;

/**
 * An Android Auto destination on the HUD, and the HUD arrow list as long as the same guidance is live. Orders and
 * distances of the 1.0.4-r1 drives, names made up.
 */
public final class HostDestinationHudTest {
    private static int checks;

    private static void is(String expected, String actual, String name) {
        if (!expected.equals(actual)) throw new AssertionError(name + ": expected " + expected + " actual " + actual);
        checks++;
    }

    private static void icons() {
        int[][] cases = {{3,112}, {2,113}, {1,114}, {0,112}};
        // After an unknown distance GPM replaces its icon by 2, and an old turn icon can still be there.
        for (int icon : new int[]{3, 2, 70}) for (int[] c : cases)
            is("" + c[1], "" + DanpungTurn.hudIcon(icon, 19, c[0], 0), "destination side " + c[0] + " icon " + icon);
        is("173", "" + DanpungTurn.hudIcon(173, 9, 2, 0), "fork");
        SystemProperties.set("sys.danpung.hudfork","1");
        try {
            is("66", "" + DanpungTurn.hudIcon(173,9,2,0), "right HUD fork");
            is("71", "" + DanpungTurn.hudIcon(174,9,1,0), "left HUD fork");
            is("174", "" + DanpungTurn.hudIcon(174,9,2,0), "conflicting side");
            is("173", "" + DanpungTurn.hudIcon(173,7,2,0), "same icon, on-ramp");
        } finally { SystemProperties.set("sys.danpung.hudfork",""); }
        is("65", "" + DanpungTurn.hudIcon(65, 14, 2, 0), "straight");
        is("70", "" + DanpungTurn.hudIcon(70, 4, 1, 270), "left");
        is("3", "" + DanpungTurn.hudIcon(3, 0, 3, 0), "no event");
    }

    /** The HUD uses arrow 70 near the last left turn. */
    private static HostGpmModel lastTurn(String policy, boolean arrival) throws Exception {
        HostGpmModel m = HostGpmModel.start(policy);
        SystemProperties.set("persist.danpung.arrival", arrival ? "1" : "0");
        m.state(state(step(7, "first")), "first", 1, 4);
        m.position(position(15, 50), 15);
        m.go(1000, 20);
        m.position(position(9, 44), 9);
        is("70", m.symbols(), "left arrow");
        m.go(2100, 20);
        is("70", m.symbols(), "2 s repeat of the left arrow");
        return m;
    }

    private static void destination(HostGpmModel m, int type, int side) {
        m.state(state(step(type, "goal")), "goal", side, 19);
        is("", m.symbols(), "the state alone waits for its distance");
        m.position(position(35, 35), 35);
    }

    private static void drive(String policy, boolean arrival) throws Exception {
        HostGpmModel m = lastTurn(policy, arrival);
        destination(m, 39, 3);
        is("112/0/35", m.main(), "cluster destination");
        is("112", m.symbols(), "HUD destination with the first distance");
        m.go(3100, 15);
        m.position(position(34, 34), 34);
        m.go(4000, 15);
        is("", m.symbols(), "sent once");
        m.go(4200, 15);
        is("112", m.symbols(), "repeated after 2 s, never the old arrow");
        m.position(position(30, 30), 30);
        is("1", "" + rows("hudturn", " b2=112 "), "log row of the list");
        m.end();
        if (arrival) {
            is("", m.symbols(), "the symbol stays while the last metres are counted");
            m.go(20000, 15);
            is("3 0 0", m.symbols(), "arrival picture, then two empty lists");
        } else is("0 0", m.symbols(), "two empty lists");
        is("1", "" + m.released, "one release");
        // The next route starts with the arrow that was on the HUD before the destination.
        DanpungNavBridge.navStatus(1);
        m.state(state(step(7, "first")), "first", 1, 4);
        m.position(position(300, 900), 300);
        is("70", m.symbols(), "new route");
    }

    private static int rows(String kind, String text) {
        int count = 0;
        for (String line : Log.LINES) if (line.contains(kind + " v=1 ") && line.contains(text)) count++;
        return count;
    }

    private static void sidesAndStops(String policy) throws Exception {
        for (int[] c : new int[][]{{41, 1, 114}, {42, 2, 113}}) {
            HostGpmModel m = lastTurn(policy, false);
            destination(m, c[0], c[1]);
            is(c[2] + "/0/35", m.main(), "cluster side " + c[1]);
            is("" + c[2], m.symbols(), "HUD side " + c[1]);
        }
        // Without a distance the destination appears after 200 ms, and GPM has replaced its icon by 2.
        HostGpmModel m = lastTurn(policy, false);
        m.state(state(step(39, "goal")), "goal", 3, 19);
        m.go(2400, 15);
        m.draw();
        is("112", m.symbols(), "destination without a distance");
        m.position(position(35, 35), 35);
        is("", m.symbols(), "the later distance does not send it again");
        // An intermediate stop: the list keeps the following right turn, and that turn then sends its own list.
        m = lastTurn(policy, false);
        m.ahead = 67;
        m.state(state(step(39, "stop"), step(8, "next")), "stop", 3, 19);
        m.position(position(35, 800), 35);
        byte[] list = m.lists.get(m.lists.size() - 1);
        is("2 112 67", list[1] + " " + (list[2] & 255) + " " + list[3], "stop with a following turn");
        m.ahead = 0;
        m.symbols();
        m.go(4000, 0);
        m.symbols();
        m.state(state(step(8, "next")), "next", 2, 4);
        m.position(position(700, 700), 700);
        is("67", m.symbols(), "turn after the stop");
        // The phone calculates another route at the destination.
        m = lastTurn(policy, false);
        destination(m, 39, 3);
        DanpungNavBridge.navStatus(3);
        m.symbols();
        m.state(state(step(7, "first")), "first", 1, 4);
        m.position(position(60, 200), 60);
        is("70", m.symbols(), "turn after a reroute");
    }

    /** A motorway fork repeats every two seconds. The instruction and road arrive separately. */
    private static void fork(HostGpmModel m, String text, int meters) {
        m.state(state(step(26, text)), "road", 2, 9);
        m.position(position(meters, 90000), meters);
    }

    /** A right fork starts just before a short tunnel. The speed and labels
     * are synthetic. Only the HUD list may change under the comparison flag. */
    private static void forkAcrossTunnel(String policy) throws Exception {
        int[] at={0,980,2000,2990,4040,5010,6030,7000};
        int[] distance={311,311,298,266,247,227,208,203};
        for(int tunnel=0;tunnel<2;tunnel++) {
            String[] reference=new String[at.length];
            for(int option=0;option<2;option++) {
                HostGpmModel m=HostGpmModel.start(policy);
                SystemProperties.set("sys.danpung.hudfork",Integer.toString(option));
                SystemProperties.P.put("persist.danpung.tunnel",tunnel);
                HostRouteFilterTest.edge(1,0);
                DanpungStandard.sample(55,HostGpmModel.START);
                fork(m,"example",distance[0]);
                String icon=option==0?"173":"66";
                is(icon,m.symbols(),"first HUD list");
                for(int i=0;i<at.length;i++) {
                    if(i==1) {
                        m.go(150,55);
                        HostRouteFilterTest.edge(2,1);
                    }
                    if(i>0) {
                        m.go(at[i],55);
                        if(tunnel==1)HostTunnelMotionTest.tick(at[i],55,-1);
                        m.position(position(distance[i],90000),distance[i]);
                    }
                    String main=m.main();
                    check(main.startsWith("25/90/"),"fork cluster "+main);
                    if(option==0)reference[i]=main;
                    else is(reference[i],main,"unchanged main "+i);
                }
                m.go(7040,55);
                HostRouteFilterTest.edge(3,0);
                String repeat=m.symbols();
                check(!repeat.isEmpty(),"fork refresh");
                for(String s:repeat.split(" "))is(icon,s,"HUD repeat across tunnel");
                m.end();
            }
        }
    }

    private static HostGpmModel forkAhead(String policy) throws Exception {
        HostGpmModel m = HostGpmModel.start(policy);
        fork(m, "first text", 8200);
        is("173", m.symbols(), "fork");
        m.go(2100, 90);
        is("173", m.symbols(), "2 s repeat of the fork");
        return m;
    }

    /** The next main of the same guidance brings the list back once, and the repeat goes on. */
    private static void listIsBack(HostGpmModel m, int sent, String name) {
        is("173", m.symbols(), name + ": sent again");
        long at = android.os.SystemClock.T - HostGpmModel.START;
        for (int i = 1; i <= 6; i++) {
            m.go(at + i * 1000, 90);
            m.position(position(8000 - 25 * i, 89000 - 25 * i), 8000 - 25 * i);
        }
        is("173 173 173", m.symbols(), name + ": repeated every 2 s");
        is("" + (sent + 1), "" + m.lists.size(), name + ": one list from GPM");
    }

    private static void listLosses(String policy) throws Exception {
        // The phone changes only the text of the instruction. GPM sees the same arrow and the same road.
        HostGpmModel m = forkAhead(policy);
        int sent = m.lists.size();
        m.go(3000, 90);
        fork(m, "second text", 8100);
        listIsBack(m, sent, "new text");
        // The first main lacks confirmation and the next one succeeds.
        m = forkAhead(policy);
        sent = m.lists.size();
        m.go(3000, 90);
        m.refuse = true;
        m.position(position(8150, 89950), 8150);
        m.refuse = false;
        is("", m.symbols(), "unconfirmed main");
        m.go(4000, 90);
        m.position(position(8100, 89900), 8100);
        listIsBack(m, sent, "after an unconfirmed main");
        // The cluster object is replaced. The old one gets nothing any more.
        m = forkAhead(policy);
        sent = m.lists.size();
        m.go(3000, 90);
        HostCpStandardTest.FakeCluster old = m.mClusterService;
        m.mClusterService = new HostCpStandardTest.FakeCluster();
        m.position(position(8100, 89900), 8100);
        listIsBack(m, sent, "new cluster object");
        is("0", "" + old.ahead.size(), "nothing for the old cluster object");
        // The filter was switched during the guidance.
        m = forkAhead(policy);
        sent = m.lists.size();
        SystemProperties.set(DanpungRoutePolicy.KEY, policy.isEmpty() ? HostRouteFilterTest.P2 : "");
        m.go(4000, 90);
        is("", m.symbols(), "no repeat under another filter");
        m.position(position(8100, 89900), 8100);
        listIsBack(m, sent, "filter switched");
        // A new text with every message: one list per state, and never an empty list between them.
        m = forkAhead(policy);
        for (int i = 1; i <= 5; i++) {
            m.go(2100 + 1000 * i, 90);
            fork(m, "text " + i, 8000 - 25 * i);
        }
        is("173 173 173 173 173", m.symbols(), "a new text every second");
    }

    /** Nothing comes back once the guidance is over or another phone has the display. */
    private static void listStaysAway(String policy) throws Exception {
        for (int way = 0; way < 3; way++) {
            HostGpmModel m = forkAhead(policy);
            if (way == 0) {
                m.go(3000, 90);
                m.refuse = true;
                m.position(position(8150, 89950), 8150);
                m.refuse = false;
                m.end();
                is("0 0", m.symbols(), "end after an unconfirmed main");
            } else if (way == 1) {
                DanpungNavBridge.stopped(m, 1);
                m.end();
                is("0 0", m.symbols(), "session stop");
            } else {
                DanpungMainOwner.sent(DanpungMainOwner.CP);
            }
            m.go(20000, 90);
            is("", m.symbols(), "no list later, way " + way);
        }
        // The lanes of the other phone are on the display: the same arrow is not sent a second time.
        HostGpmModel m = forkAhead(policy);
        m.go(3000, 90);
        long now = android.os.SystemClock.T;
        SystemProperties.S.put(DanpungGuide.KEY_CP, "1;" + now + ";1;3;" + now + ";70;100;1;7;100;0;1");
        fork(m, "second text", 8100);
        m.go(6000, 90);
        is("", m.symbols(), "the other phone owns the display");
    }

    /**
     * A reroute (3), or an end (2) whose release comes late or not at all, discards the turn on display. Whatever makes
     * GPM draw it once more, its arrow is not sent again. Only a new turn of the phone brings a list.
     */
    private static void listOfDiscarded(String policy) throws Exception {
        for (int status = 3; status >= 2; status--) for (int way = 0; way < 6; way++) {
            String name = "status " + status + " way " + way;
            HostGpmModel m = parked(policy);
            DanpungNavBridge.navStatus(status);
            if (way > 0) m.go(3000, 0);
            if (way < 2) m.draw(); // a drawing that was already on its way, or a late one
            else if (way == 2) m.onNextTurnDistance(100, 100, 1); // the callback alone
            else if (way == 3) m.position(position(100, 5000), 100); // a distance without a step
            else if (way == 4) m.state(state(step(7, "new")), "new", 1, 4);
            else m.state(state(step(8, "turn")), "turn", 2, 4);
            m.go(9000, 0);
            is("", m.symbols(), "discarded arrow, " + name);
            if (way < 4) {
                m.state(state(step(8, "turn")), "turn", 2, 4);
                m.position(position(90, 4990), 90);
            } else if (way == 4) {
                m.draw(); // GPM draws a turn without a distance as well
                is("70", m.symbols(), "new turn before its distance, " + name);
                m.position(position(300, 5200), 300);
                m.go(12100, 0);
                is("70", m.symbols(), "new turn, " + name);
                continue;
            } else m.position(position(90, 4990), 90);
            is("67", m.symbols(), "the same turn on the new route, " + name);
            m.go(13100, 0);
            is("67 67", m.symbols(), "and its repeat, " + name);
        }
        // The release of status 2 comes late, after one more drawing.
        HostGpmModel m = parked(policy);
        DanpungNavBridge.navStatus(2);
        m.draw();
        m.go(4000, 0);
        m.releaseGuidance();
        m.go(9000, 0);
        is("0 0", m.symbols(), "late release");
        // Two mains without an answer lost the list. GPM must not keep the order to send it again for the late drawing.
        m = parked(policy);
        m.refuse = true;
        m.draw();
        m.draw();
        m.refuse = false;
        DanpungNavBridge.navStatus(3);
        m.draw();
        m.go(9000, 0);
        is("", m.symbols(), "discarded arrow after unconfirmed mains");
        // CarPlay takes the display after the reroute.
        m = parked(policy);
        DanpungNavBridge.navStatus(3);
        DanpungMainOwner.sent(DanpungMainOwner.CP);
        int mains = m.mClusterService.tbt.size();
        silent(m, 20, 0);
        is("", m.symbols(), "CarPlay after a reroute");
        is("" + mains, "" + m.mClusterService.tbt.size(), "no main for CarPlay after a reroute");
    }

    /** All that the car got so far, and the receipt of the last main. */
    private static String sent(HostGpmModel m) {
        HostCpStandardTest.FakeCluster c = m.mClusterService;
        return "mains " + c.tbt.size() + " lists " + c.ahead.size() + " distances " + c.hudDistances.size()
                + " names " + m.names + " owner " + SystemProperties.get(DanpungMainOwner.KEY, "");
    }

    /** A right turn 110 m ahead with a following step, or 0 for none. The list names the turn and that step. */
    private static HostGpmModel withNext(String policy, int next, int ahead) throws Exception {
        HostGpmModel m = HostGpmModel.start(policy);
        m.go(1000, 0);
        m.ahead = ahead;
        m.state(next == 0 ? state(step(8, "turn")) : state(step(8, "turn"), step(next, "next")), "turn", 2, 4);
        m.position(position(110, 5000), 110);
        is("67", m.symbols(), "arrow with next " + next);
        return m;
    }

    private static final int LATE = 6;

    /** A drawing that was still in GPM's queue, or the last words of the guidance before. */
    private static void late(HostGpmModel m, int way) throws Exception {
        if (way < 2) for (int i = 0; i <= 2 * way; i++) m.draw();
        else if (way < 4) m.turn(); // 3: with the name of another road
        else if (way == 4) m.position(position(100, 5000), 100);
        else m.onNextTurnDistance(100, 100, 1);
        m.go(android.os.SystemClock.T - HostGpmModel.START + 3500, 0);
    }

    /**
     * A reroute (3) or an end (2) takes the turn back. GPM sends its list again as soon as the next step or the road
     * differs from its last list, and both can. Nothing of the old turn goes to the car, and the new turn does.
     */
    private static void discardedStaysAway(String policy) throws Exception {
        // -1: the same following symbol again. The filters get every step with two of the symbols.
        int[] symbols = policy.isEmpty() ? new int[]{-1, 0, 64, 71, 174} : new int[]{-1, 174};
        for (int status = 2; status <= 3; status++) for (int next : new int[]{0, 25, 26, 7})
            for (int ahead : symbols) for (int way = 0; way < LATE; way++) {
                String name = "status " + status + " next " + next + " symbol " + ahead + " way " + way;
                HostGpmModel m = withNext(policy, next, 0);
                if (ahead >= 0) m.ahead = ahead;
                if (way == 3) {
                    m.queued = true;
                    m.state(state(step(8, "turn")), "another road", 2, 4);
                    m.queued = false;
                }
                DanpungNavBridge.navStatus(status);
                String before = sent(m);
                late(m, way);
                is(before, sent(m), "discarded turn, " + name);
                if (way == 1 && status == 2) {
                    m.releaseGuidance();
                    is("0 0", m.symbols(), "release, " + name);
                    before = sent(m);
                    late(m, 2);
                    is(before, sent(m), "after the release, " + name);
                }
                m.symbols();
                m.state(state(step(8, "turn")), "turn", 2, 4); // the new route may begin with the same turn
                m.position(position(90, 4990), 90);
                is("13/90/90", m.main(), "new main, " + name);
                check(m.symbols().startsWith("67"), "new list, " + name);
                check(DanpungMainOwner.ownsActive(DanpungMainOwner.AA), "new owner, " + name);
            }
    }

    /** The first STATE after a reroute or an end is enough. Without a distance the turn appears after 200 ms. */
    private static void stateAlone(String policy) throws Exception {
        for (int status = 2; status <= 3; status++) {
            HostGpmModel m = withNext(policy, 25, 0);
            m.ahead = 64;
            DanpungNavBridge.navStatus(status);
            m.draw();
            String before = sent(m).split(" names")[0];
            m.state(state(step(8, "turn")), "turn", 2, 4);
            is(before, sent(m).split(" names")[0], "waits for its distance, status " + status);
            is("[turn, turn]", "" + m.names, "name of the new turn, status " + status);
            m.go(1300, 0);
            m.draw();
            check(m.main().startsWith("67/0/"), "turn without a distance, status " + status + " " + m.main());
            is("67", m.symbols(), "its list, status " + status);
        }
    }

    /** What stays on display after a reroute or an end keeps its limits, whatever the phone still sends of the old turn. */
    private static void discardedEnds(String policy) throws Exception {
        for (int status = 2; status <= 3; status++) for (int way = 0; way < LATE + 1; way += policy.isEmpty() ? 1 : 2) {
            String name = "status " + status + " way " + way;
            for (int kmh = 0; kmh <= 30; kmh += 30) {
                HostGpmModel m = withNext(policy, 25, 0);
                DanpungNavBridge.navStatus(status);
                if (way < LATE) late(m, way);
                else { // an unreadable message
                    DanpungNavBridge.in(m, "", DanpungNav.POSITION_KIND, DanpungNav.INVALID, 0, 0);
                    m.draw();
                    if (kmh > 0) continue;
                }
                silent(m, kmh == 0 ? 595 : 5, kmh);
                check(shown(m), "still there, " + name + " at " + kmh);
                silent(m, 10, kmh);
                is("0/0/0", m.main(), "over, " + name + " at " + kmh);
                silent(m, 30, kmh);
                is("0/0/0", m.main(), "never back, " + name + " at " + kmh);
                is("", m.symbols(), "no arrow, " + name + " at " + kmh);
            }
        }
    }

    /** CarPlay has put up its main. A late drawing of Android Auto does not take it, a new message of its phone does. */
    private static void otherProjection(String policy) throws Exception {
        for (int status : new int[]{0, 2, 3}) for (int way = 0; way < (status == 0 ? 3 : LATE); way++) {
            String name = "status " + status + " way " + way;
            HostGpmModel m = withNext(policy, 25, 0);
            m.ahead = 64;
            if (status != 0) DanpungNavBridge.navStatus(status);
            DanpungMainOwner.sent(DanpungMainOwner.CP);
            if (way == 3) continue;
            String before = sent(m);
            late(m, way);
            is(before, sent(m), "CarPlay keeps its main, " + name);
            check(DanpungMainOwner.ownsActive(DanpungMainOwner.CP), "CarPlay is the owner, " + name);
            // Back to Android Auto, after CarPlay cleared its main or was cut off without a clear.
            if (way == 1) DanpungMainOwner.cleared(DanpungMainOwner.CP);
            if (status != 0) m.state(state(step(8, "turn")), "turn", 2, 4);
            m.position(position(90, 4990), 90);
            is("13/90/90", m.main(), "back to Android Auto, " + name);
            check(DanpungMainOwner.ownsActive(DanpungMainOwner.AA), "Android Auto is the owner, " + name);
            m.go(android.os.SystemClock.T - HostGpmModel.START + 2100, 0);
            check(m.symbols().startsWith("67"), "its list is back, " + name);
            before = m.main();
            m.draw(); // nobody else has written since: GPM may refresh it
            is(before, m.main(), "refresh, " + name);
        }
        // CarPlay writes after the last message of the phone and is gone again: the turn is still the phone's.
        HostGpmModel m = withNext(policy, 0, 0);
        DanpungMainOwner.sent(DanpungMainOwner.CP);
        DanpungMainOwner.cleared(DanpungMainOwner.CP);
        m.draw();
        check(DanpungMainOwner.ownsActive(DanpungMainOwner.AA), "the display is free");
    }

    /** A countdown by the CP owner already on screen is not a new takeover while the first AA draw is queued. */
    private static void queuedTakeover(String policy) throws Exception {
        for (int way = 0; way < 6; way++) {
            HostGpmModel m = HostGpmModel.start(policy);
            m.go(1000, 0);
            HostCpStandardTest.HoldRig cp = new HostCpStandardTest.HoldRig();
            if (way != 1) {
                cp.detail(0, 1, 300);
                cp.route(0, 3200, 300, 1);
                cp.show();
            }
            m.queued = true;
            m.go(2000, 0);
            m.state(state(step(8, "turn")), "turn", 2, 4);
            m.position(position(250, 5000), 250);
            m.go(2005, 0);
            if (way == 2) DanpungMainOwner.cleared(DanpungMainOwner.CP);
            if (way == 3) DanpungCpTurn.sessionCreated();
            if (way == 5) DanpungCpTurn.reset(cp.owner);
            cp.route(0, 3190, 290, 1);
            cp.show();
            if (way == 4) {
                String receipt = DanpungMainOwner.activeToken(DanpungMainOwner.CP);
                int pid = android.os.Process.myPid();
                SystemProperties.set(DanpungMainOwner.KEY, receipt.replace("1;2;" + pid + ";", "1;2;" + (pid + 1) + ";"));
            }
            String before = sent(m);
            m.go(2010, 0);
            m.queued = false;
            m.turn();
            m.draw();
            if (way == 0) {
                is("13/90/250", m.main(), "first AA main after a CP distance tick");
                is("67", m.symbols(), "first AA list");
                is("[turn]", "" + m.names, "first AA road name");
                check(DanpungMainOwner.ownsActive(DanpungMainOwner.AA), "AA takes over");
                DanpungMainOwner.sent(DanpungMainOwner.CP);
                before = sent(m);
                m.turn();
            }
            is(before, sent(m), "a newer CP owner keeps its main, way " + way);
        }
        RuntimeFixture.resetCpTurn();
        RuntimeFixture.resetCpDistances();
    }

    /** 0x20 goes straight to sendDestName. Only the two queued names from mRoad use mayDraw. */
    private static void firstDestination(String policy) throws Exception {
        HostGpmModel m = HostGpmModel.start(policy);
        for (int route = 0; route < 3; route++) {
            DanpungNavBridge.navStart();
            DanpungNavBridge.navStatus(1);
            String destination = "destination " + route;
            check(DanpungNavBridge.in(m, destination, 0, 0x20, -1, -1)
                    && DanpungTurn.onGpmTurn(m, destination, 0, 0x20, -1, -1), "pass 0x20 before first turn, route " + route);
            if (route > 0) {
                check(!DanpungNavBridge.mayDraw(m), "no queued name before first turn, route " + route);
                String before = sent(m);
                m.turn();
                is(before, sent(m), "no previous road, main or HUD, route " + route);
            }
            m.state(state(step(8, "turn")), "turn", 2, 4);
            m.position(position(250, 5000), 250);
            if (route == 1) DanpungNavBridge.navStatus(3);
            else m.end();
            check(!DanpungNavBridge.mayDraw(m), "no queued name after end or reroute, route " + route);
        }
        DanpungNavBridge.navStart();
        DanpungNavBridge.navStatus(1);
        DanpungMainOwner.sent(DanpungMainOwner.CP);
        check(!DanpungNavBridge.mayDraw(m), "no queued name over CarPlay");
    }

    /** GPM makes a new manager for the next session. A late drawing of the one before does not touch its guidance. */
    private static void newManager(String policy) throws Exception {
        for (int way = 0; way < 2; way++) {
            HostGpmModel old = withNext(policy, 25, 0);
            old.ahead = 64;
            if (way == 1) DanpungNavBridge.stopped(old, 1);
            HostGpmModel m = new HostGpmModel();
            m.state(state(step(7, "left")), "left", 1, 4);
            m.position(position(300, 900), 300);
            is("70", m.symbols(), "list of the new manager, way " + way);
            String before = sent(old), now = sent(m);
            old.draw();
            old.turn();
            DanpungNavBridge.stopped(old, 1);
            is(before, sent(old), "old manager, way " + way);
            is(now, sent(m), "new manager, way " + way);
            m.position(position(290, 890), 290);
            is("13/270/290", m.main(), "goes on, way " + way);
            m.go(4000, 0);
            is("70", m.symbols(), "repeat, way " + way);
        }
    }

    /** Only the current manager's own input can bring Android Auto back over a newer CarPlay main. */
    private static void retiredInput(String policy) throws Exception {
        for (int way = 0; way < 4; way++) {
            HostGpmModel old = HostGpmModel.start(policy);
            old.go(1000, 0);
            old.state(state(step(8, "first")), "first", 2, 4);
            old.position(position(100, 450), 100);
            old.symbols();
            HostGpmModel m = new HostGpmModel();
            m.go(1800, 0);
            m.state(state(step(7, "second")), "second", 1, 4);
            m.position(position(400, 900), 400);
            is("70", m.symbols(), "current manager");
            check(DanpungNavBridge.retired(old), "previous manager retired");
            m.go(2100, 0);
            DanpungMainOwner.sent(DanpungMainOwner.CP);
            String previous = sent(old), current = sent(m);
            m.go(2200, 0);
            if (way == 1) old.position(position(80, 430), 80);
            if (way == 2) old.onNextTurn("first", 2, 4, -1, -1);
            if (way == 3) {
                old.state(state(step(8, "first")), "first", 2, 4);
                old.position(position(80, 430), 80);
            }
            is(previous, sent(old), "late input of the retired manager, way " + way);
            m.go(2300, 0);
            m.draw();
            m.go(4600, 0);
            is(current, sent(m), "no queued AA draw or repeat over CarPlay, way " + way);
            check(DanpungMainOwner.ownsActive(DanpungMainOwner.CP), "CarPlay still owns the main, way " + way);
            m.position(position(340, 840), 340);
            is("13/270/340", m.main(), "current manager can return, way " + way);
            check(DanpungMainOwner.ownsActive(DanpungMainOwner.AA), "new AA input, way " + way);
        }
    }

    /** The OEM destroy path releases its cluster even if a later callback still references the manager. */
    private static void retiredCallbacks() throws Exception {
        StringBuilder wrong=new StringBuilder();
        for(String policy:new String[]{"",HostRouteFilterTest.P1,HostRouteFilterTest.P2}){
            HostGpmModel live=HostGpmModel.start(policy);
            live.go(1000,0);
            live.state(state(step(7,"live")),"live",1,4);
            live.position(position(325,3000),325);
            java.util.List<HostGpmModel> previous=new java.util.ArrayList<HostGpmModel>();
            for(int i=0;i<12;i++){
                previous.add(live);
                if(DanpungNavBridge.stopped(live,1))live.end();
                DanpungNavBridge.destroying(live);
                live.mClusterService=null;
                live=new HostGpmModel();
                DanpungNavBridge.navStart();
                DanpungNavBridge.navStatus(1);
                live.go(1100+100*i,0);
                live.state(state(step(8,"live")),"live",2,4);
                live.position(position(310-i,3000),310-i);
            }
            int accepted=0,changed=0;
            for(HostGpmModel old:previous){
                if(DanpungNavBridge.in(old,"old",1,4,-1,-1))accepted++;
                if(DanpungNavBridge.distance(old,150,150,1))accepted++;
                if(DanpungNavBridge.mayDraw(old)||DanpungNavBridge.allowMain(old))accepted++;
                if(!DanpungNavBridge.mayDraw(live))changed++;
            }
            if(accepted>0||changed>0)wrong.append(" accepted=").append(accepted).append(" lost=").append(changed);
            // A stop that leaves the same stock manager alive is reversible.
            if(DanpungNavBridge.stopped(live,1))live.end();
            DanpungNavBridge.navStart();
            DanpungNavBridge.navStatus(1);
            live.go(3000,0);
            live.state(state(step(7,"resume")),"resume",1,4);
            live.position(position(200,2000),200);
            if(!DanpungNavBridge.mayDraw(live))wrong.append(" blocked valid restart");
        }
        check(wrong.length()==0,"late callbacks after destroy:"+wrong);
    }

    /** A phone without STATE and POSITION. After a reroute it may send only distances. */
    private static void olderPhone(String policy) throws Exception {
        for (int status = 2; status <= 3; status++) {
            HostGpmModel m = HostGpmModel.start(policy);
            m.go(1000, 0);
            m.onNextTurn("turn", 2, 4, -1, -1);
            m.onNextTurnDistance(110, 110, 1);
            is("13/90/110", m.main(), "older phone");
            is("67", m.symbols(), "its list");
            DanpungNavBridge.navStatus(status);
            String before = sent(m);
            m.draw();
            m.turn();
            is(before, sent(m), "late drawing, status " + status);
            m.onNextTurnDistance(100, 100, 1);
            check(m.main().endsWith("/100"), "distance alone, status " + status);
            DanpungMainOwner.sent(DanpungMainOwner.CP);
            before = sent(m);
            m.draw();
            is(before, sent(m), "CarPlay keeps its main, status " + status);
            m.onNextTurn("left", 1, 4, -1, -1);
            m.onNextTurnDistance(300, 300, 1);
            is("13/270/300", m.main(), "next turn, status " + status);
            is("70", m.symbols(), "next list, status " + status);
        }
    }

    /** A discarded slight exit keeps its symbol: 66 or 71 instead of 81 or 82 would be a new list for GPM. */
    private static void exitDiscarded(String policy) throws Exception {
        for (int status = 3; status >= 2; status--) for (int side = 1; side <= 2; side++) {
            String name = "status " + status + " side " + side, icon = side == 2 ? "81" : "82";
            HostGpmModel m = HostGpmModel.start(policy);
            DanpungStandard.sample(0, android.os.SystemClock.T);
            m.state(state(step(20 + side, "exit")), "exit", side, 3);
            m.position(position(100, 5000), 100);
            is(icon, m.symbols(), "exit, " + name);
            DanpungNavBridge.navStatus(status);
            m.draw();
            m.go(9000, 0);
            is("", m.symbols(), "discarded exit, " + name);
            m.state(state(step(4 + side, "ramp")), "ramp", side, 3);
            m.position(position(90, 4990), 90);
            is(side == 2 ? "66" : "71", m.symbols(), "a slight turn that is no exit, " + name);
        }
    }

    /** Everything the car gets for one exit: mains, HUD lists with their repeats, HUD distances, lanes and labels. */
    private static String exit(String policy, int type, int event, int side, boolean late) throws Exception {
        HostGpmModel m = HostGpmModel.start(policy);
        StringBuilder out = new StringBuilder();
        DanpungStandard.sample(90, android.os.SystemClock.T);
        m.state(state(step(type, "exit")), "exit", side, event);
        if (late) { // no distance yet: GPM draws the symbol after 200 ms without one
            m.go(300, 90);
            m.draw();
        }
        int[] meters = {1200, 700, 351, 350, 320, 180, 90, 30, 0};
        for (int i = 0; i < meters.length; i++) {
            m.go(1000 + 3000 * i, meters[i] > 100 ? 90 : 20);
            m.position(position(meters[i], 9000 + meters[i]), meters[i]);
            out.append(meters[i]).append(':').append(m.main()).append(" list ").append(m.symbols()).append('\n');
        }
        for (float[] main : m.mClusterService.tbt) out.append(java.util.Arrays.toString(main));
        for (byte[] list : m.lists) out.append(java.util.Arrays.toString(list));
        for (int[] far : m.mClusterService.hudDistances) out.append(java.util.Arrays.toString(far));
        out.append(m.mClusterService.laneFrames.size()).append(' ').append(m.mClusterService.remainCalls.size());
        return out.toString();
    }

    /** A slight exit (22) on a motorway resembles exits 23 and 24. */
    private static void slightExits(String policy) throws Exception {
        for (boolean late : new boolean[]{false, true}) for (int side = 1; side <= 2; side++) {
            String slight = exit(policy, 20 + side, 3, side, late), full = exit(policy, 22 + side, 8, side, late);
            is(full, slight, "exit side " + side + " late " + late);
            is(side == 2 ? "1200:81/30/1200 list 81" : "1200:82/330/1200 list 82", slight.substring(0, slight.indexOf('\n'))
                    .replaceAll("( 8[12])+$", side == 2 ? " 81" : " 82"), "far exit");
            check(slight.contains(side == 2 ? "350:17/90/350" : "350:18/270/350"), "near exit " + slight);
        }
        // A slight turn (5 left, 6 right) and the ramps up (13 left, 14 right) keep their own symbols.
        for (int[] c : new int[][]{{5, 3, 1}, {6, 3, 2}, {13, 3, 1}, {14, 3, 2}}) {
            String turn = exit(policy, c[0], c[1], c[2], false);
            check(!turn.contains("/30/1200 list 81") && !turn.contains("/330/1200 list 82")
                    && turn.contains(c[2] == 2 ? "350:13/45/350" : "350:13/315/350"), "type " + c[0] + " " + turn);
        }
    }

    private static void check(boolean ok, String name) {
        if (!ok) throw new AssertionError(name);
        checks++;
    }

    /** The symbol in the HUD list of a slight exit, also on the AX1, whose list has ramps of its own (164 and 165). */
    private static void exitLists() {
        for (boolean ax1 : new boolean[]{false, true}) {
            SystemProperties.set("ro.build.product", ax1 ? "AX1.KOR.0000.V039.001.260902" : "");
            for (int side = 1; side <= 2; side++) {
                int icon = side == 2 ? 66 : 71, angle = side == 2 ? 30 : 330;
                DanpungTurn.noteEmitted(8, side, 22 + side);
                int full = DanpungTurn.hudIcon(icon == 66 ? 81 : 82, 8, side, angle);
                is("" + (ax1 ? icon == 66 ? 164 : 165 : icon == 66 ? 81 : 82), "" + full, "exit in the list");
                DanpungTurn.noteEmitted(3, side, 20 + side);
                is("" + full, "" + DanpungTurn.hudIcon(icon, 3, side, angle), "slight exit in the list");
                is("" + icon, "" + DanpungTurn.hudIcon(icon, 3, 3 - side, angle), "another side");
                DanpungTurn.noteEmitted(3, side, 4 + side);
                is("" + icon, "" + DanpungTurn.hudIcon(icon, 3, side, angle), "slight turn in the list");
            }
        }
        SystemProperties.set("ro.build.product", "");
        DanpungTurn.reset("test");
    }

    /** The near window is 100 m here. The far symbol of a slight exit still holds back a media popup, as 66 did. */
    private static void popup() throws Exception {
        HostGpmModel.start("");
        String[] keys = {"persist.danpung.media.autopopup", "persist.danpung.nav.focus"};
        for (String key : keys) SystemProperties.set(key, "1");
        android.os.SystemClock.T += 5000;
        DanpungStandard.sample(90, android.os.SystemClock.T);
        for (int[] c : new int[][]{{3, 22, 1}, {8, 24, 0}}) {
            DanpungTurn.noteEmitted(c[0], 2, c[1]);
            DanpungStandard.shownDistance(180f, 0);
            DanpungStandard.tbtAa(81, 65535, 30f, 180f, 0, 0, 0, 0, 0);
            DanpungMainOwner.sent(DanpungMainOwner.AA);
            DanpungStandard.barAa(81, 0);
            is("" + (c[2] == 1), "" + DanpungStandard.mediaFocus(DanpungTrapBar.PATH_AA, android.os.SystemClock.T),
                    "popup at type " + c[1]);
        }
        for (String key : keys) SystemProperties.set(key, "0");
        android.os.SystemClock.T += 5000;
        DanpungStandard.window();
        DanpungTurn.reset("test");
    }

    /** Every distance and window. Type 0 is a phone without the rich message and CarPlay. */
    private static void exitFormats() {
        for (int side = 1; side <= 2; side++) for (int meters = -1; meters <= 1100; meters++) {
            int icon = side == 2 ? 66 : 71, angle = side == 2 ? 30 : 330;
            DanpungStandard.releaseHold();
            String full = java.util.Arrays.toString(DanpungStandard.formatHeld(8, side, icon == 66 ? 81 : 82, angle, meters, 22 + side));
            DanpungStandard.releaseHold();
            is(full, java.util.Arrays.toString(DanpungStandard.formatHeld(3, side, icon, angle, meters, 20 + side)), "m=" + meters);
            DanpungStandard.releaseHold();
            int[] other = DanpungStandard.formatHeld(3, side, icon, angle, meters, 0);
            check(other[0] == icon || other[0] == 13 && other[1] == (side == 2 ? 45 : 315), "without a type m=" + meters);
        }
        DanpungStandard.releaseHold();
    }

    /** The phone is silent. Our timers and the 5 s heartbeat of the car go on. */
    private static void silent(HostGpmModel m, int seconds, int kmh) {
        long at = android.os.SystemClock.T - HostGpmModel.START;
        for (int i = 5; i <= seconds; i += 5) {
            m.go(at + i * 1000L, kmh);
            DanpungGuide.beat();
        }
    }

    /** The car is stationary before an upcoming right turn. */
    private static HostGpmModel parked(String policy) throws Exception {
        HostGpmModel m = HostGpmModel.start(policy);
        m.go(1000, 5);
        m.state(state(step(8, "turn")), "turn", 2, 4);
        m.position(position(110, 5000), 110);
        is("13/90/110", m.main(), "right turn");
        is("67", m.symbols(), "right arrow");
        return m;
    }

    private static boolean shown(HostGpmModel m) { return !m.main().startsWith("0/"); }

    private static String route(HostGpmModel m) {
        DanpungNav.Snapshot s = DanpungNav.snapshot(m, android.os.SystemClock.T);
        return s == null ? "none" : "" + s.routeEpoch;
    }

    /** Guidance of a silent phone lasts at most 10 minutes, but the time in which the car stands does not count. */
    private static void longStop(String policy) throws Exception {
        // The phone is silent for 824.5 s and then ends the guidance.
        HostGpmModel m = parked(policy);
        silent(m, 820, 0);
        is("13/90/110", m.main(), "the turn stays while the car stands");
        is("410", "" + m.symbols().split(" ").length, "HUD arrow every 2 s");
        is("1", "" + m.lists.size(), "one list from GPM");
        is("1", "" + m.mClusterService.tbt.size(), "one main");
        m.go(825500, 0);
        m.end();
        is("67 67 0 0", m.symbols(), "two empty lists at the end of guidance");
        is("1", "" + m.released, "guidance released once");
        silent(m, 60, 0);
        is("", m.symbols(), "nothing after the end of guidance");
        // The phone goes on instead: the same turn, no empty list and no second list in between.
        for (int first = 0; first < 2; first++) {
            m = parked(policy);
            silent(m, 835, 0);
            m.go(838000, 4);
            String route = route(m);
            m.symbols();
            if (first == 1) m.state(state(step(8, "turn")), "turn", 2, 4);
            m.position(position(100, 4990), 100);
            is("13/90/100", m.main(), "the turn goes on, state " + first);
            is(route, route(m), "same route");
            is("", m.symbols(), "no second list");
            // From here the 10 minutes start again.
            silent(m, 590, 4);
            check(shown(m), "590 s at 4 km/h");
            silent(m, 20, 4);
            check(!shown(m), "610 s at 4 km/h");
        }
        // The car drives off and the phone says nothing: gone within two heartbeats, and it never comes back.
        m = parked(policy);
        silent(m, 835, 0);
        silent(m, 5, 30);
        check(shown(m), "first heartbeat of the drive");
        silent(m, 5, 30);
        is("0/0/0", m.main(), "old turn while driving");
        m.symbols();
        silent(m, 60, 30);
        is("", m.symbols(), "no old arrow while driving");
        // In slow traffic only the time in motion counts.
        m = parked(policy);
        for (int i = 0; i < 5; i++) {
            silent(m, 100, 5);
            silent(m, 200, 0);
        }
        check(shown(m), "500 s in motion within 1500 s");
        silent(m, 60, 5);
        check(shown(m), "560 s in motion");
        silent(m, 60, 5);
        check(!shown(m), "620 s in motion");
        // Every second reading is 0 km/h: no proof of a stop.
        m = parked(policy);
        for (int i = 0; i < 122; i++) silent(m, 5, i % 2 == 0 ? 5 : 0);
        check(!shown(m), "610 s of stop and go");
    }

    /** Without the proof that the car stands and the phone is there, 10 minutes after the last message it is over. */
    private static void longStopEnds(String policy) throws Exception {
        // No speed at all.
        HostGpmModel m = parked(policy);
        silent(m, 595, -1);
        check(shown(m), "595 s without a speed");
        silent(m, 10, -1);
        check(!shown(m), "605 s without a speed");
        // The speed is lost for good, before and after the 10 minutes: 10 more minutes, and what stood stays left out.
        for (int stood : new int[]{400, 700}) {
            m = parked(policy);
            silent(m, stood, 0);
            silent(m, 590, -1);
            check(shown(m), "590 s without a speed after " + stood);
            silent(m, 15, -1);
            check(!shown(m), "605 s without a speed after " + stood);
        }
        // Ignition off. The head unit still runs and the car still reads 0 km/h.
        m = parked(policy);
        silent(m, 300, 0);
        SystemProperties.set("sys.danpung.accstop", "1");
        silent(m, 310, 0);
        check(!shown(m), "ignition off");
        m = parked(policy);
        silent(m, 700, 0);
        silent(m, 10, -1);
        SystemProperties.set("sys.danpung.accstop", "1");
        silent(m, 5, -1);
        check(!shown(m), "ignition off without a speed");
        // Off and on again between two heartbeats, with and without a speed.
        for (int kmh = -1; kmh <= 0; kmh++) {
            m = parked(policy);
            SystemProperties.set("sys.danpung.accgen", "4");
            silent(m, 700, 0);
            check(shown(m), "700 s of one ignition cycle");
            SystemProperties.set("sys.danpung.accgen", "5");
            silent(m, 5, kmh);
            check(!shown(m), "next ignition cycle at " + kmh);
        }
        // The head unit slept: no heartbeat for 20 minutes. The first readings afterwards are 0 km/h again.
        m = parked(policy);
        silent(m, 300, 0);
        android.os.SystemClock.T += 1200000;
        silent(m, 5, 0);
        check(!shown(m), "head unit slept");
        // The session of the phone ends, or CarPlay takes the display.
        for (int way = 0; way < 2; way++) {
            m = parked(policy);
            silent(m, 700, 0);
            m.symbols();
            if (way == 0) {
                DanpungNavBridge.stopped(m, 1);
                check(!shown(m), "session stop after 700 s");
            } else DanpungMainOwner.sent(DanpungMainOwner.CP);
            int mains = m.mClusterService.tbt.size();
            silent(m, 30, 0);
            is("" + mains, "" + m.mClusterService.tbt.size(), "no main later, way " + way);
            is("", m.symbols(), "no list later, way " + way);
            is("0", "" + DanpungStandard.stood, "no time left over for the next guidance, way " + way);
        }
    }

    /** A gap in the speed adds nothing to the time the car has stood, and takes nothing away. */
    private static void speedGaps(String policy) throws Exception {
        // 650 s of standing, then no reading for 6 s: one heartbeat without a speed.
        HostGpmModel m = parked(policy);
        silent(m, 650, 0);
        android.os.SystemClock.T += 6000;
        is("-1", "" + DanpungStandard.speedNow(android.os.SystemClock.T), "no speed");
        DanpungGuide.beat();
        is("13/90/110", m.main(), "656 s, one heartbeat without a speed");
        silent(m, 55, 0);
        is("13/90/110", m.main(), "711 s");
        silent(m, 1090, 0);
        is("13/90/110", m.main(), "1801 s");
        is("1", "" + m.lists.size(), "one list from GPM");
        // Many gaps: together they may last 10 minutes.
        m = parked(policy);
        for (int i = 0; i < 9; i++) {
            silent(m, 200, 0);
            silent(m, 60, -1);
        }
        check(shown(m), "540 s of gaps within 2340 s");
        silent(m, 75, -1);
        check(!shown(m), "615 s of gaps");
        // The car drove during the gap. Its first readings are above 10 km/h: gone within two heartbeats.
        m = parked(policy);
        silent(m, 650, 0);
        silent(m, 60, -1);
        silent(m, 5, 30);
        check(shown(m), "first heartbeat of the drive");
        silent(m, 5, 30);
        is("0/0/0", m.main(), "old turn after a drive in the gap");
        silent(m, 60, 0);
        is("0/0/0", m.main(), "never back");
        // New guidance starts over: nothing of the first stop is left for the second.
        m = parked(policy);
        silent(m, 650, 0);
        m.position(position(100, 4990), 100);
        silent(m, 590, -1);
        check(shown(m), "590 s after the new distance");
        silent(m, 15, -1);
        check(!shown(m), "605 s after the new distance");
    }

    /** Standing keeps only the step that the phone still has. After a reroute it ends 10 minutes after the last message. */
    private static void longStopDiscarded(String policy) throws Exception {
        for (int way = 0; way < 7; way++) {
            String name = "way " + way;
            HostGpmModel m = parked(policy);
            if (way == 4) silent(m, 400, 0);
            if (way < 5) DanpungNavBridge.navStatus(way == 1 ? 2 : 3);
            if (way == 2) m.draw();
            // Another turn, whose distance never comes: the turn on display is over.
            if (way == 3 || way == 5) m.state(state(step(7, "new")), "new", 1, 4);
            if (way == 6) { // with a reroute after more than 10 minutes there is nothing left to wait for
                silent(m, 700, 0);
                check(shown(m), "700 s, " + name);
                DanpungNavBridge.navStatus(3);
                silent(m, 5, 0);
                is("0/0/0", m.main(), "reroute after 700 s");
                continue;
            }
            silent(m, way == 4 ? 200 : 600, 0);
            check(shown(m), "600 s, " + name);
            m.symbols();
            for (int seconds : new int[]{5, 105, 1090}) { // 605, 710 and 1800 s
                silent(m, seconds, 0);
                is("0/0/0", m.main(), seconds + " s more, " + name);
            }
            is("", m.symbols(), "no arrow, " + name);
            is("0", "" + DanpungStandard.stood, "no time left over, " + name);
        }
        // The same car with a live guidance, silent or with a phone that repeats its distance.
        for (int every : new int[]{0, 5}) {
            HostGpmModel m = parked(policy);
            for (int i = 0; i < 360; i++) {
                if (every != 0) m.position(position(110, 5000), 110);
                silent(m, 5, 0);
            }
            is("13/90/110", m.main(), "1800 s of live guidance, repeated " + (every != 0));
            is("900", "" + m.symbols().split(" ").length, "its arrow every 2 s");
            is("1", "" + m.lists.size(), "one list from GPM");
        }
    }

    /** The two display rules with the same limit: the AR picture outside its window of 350 m, and the media popup. */
    private static void longStopNear(String policy) throws Exception {
        for (int[] c : new int[][]{{330, 330}, {330, 380}, {25, 25}}) {
            HostGpmModel m = HostGpmModel.start(policy);
            SystemProperties.set("persist.danpung.media.autopopup", "1");
            SystemProperties.set("persist.danpung.nav.focus", "1");
            RuntimeFixture.resetWindow();
            m.go(1000, 5);
            m.state(state(step(8, "turn")), "turn", 2, 4);
            m.position(position(c[0], 5000), c[0]);
            is("13/90/" + c[0], m.main(), "AR picture");
            DanpungStandard.shownDistance(c[0], 0);
            DanpungStandard.tbtAa(13, 0, 90f, c[0], 0, 0, 0, 0, 0);
            DanpungStandard.barAa(13, 0);
            for (int i = 0; i < 2; i++) {
                is("" + (c[0] == 25), "" + DanpungStandard.mediaFocus(DanpungTrapBar.PATH_AA, android.os.SystemClock.T),
                        "popup waits at " + c[0] + " m, " + i * 800 + " s");
                if (i == 0) silent(m, 800, 0);
            }
            m.position(position(c[1], 5000), c[1]);
            is("13/90/" + c[1], m.main(), "AR picture after 800 s");
        }
        SystemProperties.set("persist.danpung.nav.focus", "0");
        RuntimeFixture.resetWindow();
        DanpungStandard.window();
        DanpungStandard.releaseHold();
    }

    public static void main(String[] args) throws Exception {
        retiredCallbacks();
        if(args.length==1&&"destroy".equals(args[0])){System.out.println("retired across 36 managers, 3 restarts OK");return;}
        icons();
        exitFormats();
        exitLists();
        popup();
        for (String policy : new String[]{"", HostRouteFilterTest.P1, HostRouteFilterTest.P2}) {
            drive(policy, false);
            drive(policy, true);
            sidesAndStops(policy);
            forkAcrossTunnel(policy);
            listLosses(policy);
            listStaysAway(policy);
            listOfDiscarded(policy);
            slightExits(policy);
            exitDiscarded(policy);
            discardedStaysAway(policy);
            stateAlone(policy);
            discardedEnds(policy);
            otherProjection(policy);
            firstDestination(policy);
            queuedTakeover(policy);
            newManager(policy);
            retiredInput(policy);
            olderPhone(policy);
            longStop(policy);
            longStopEnds(policy);
            speedGaps(policy);
            longStopDiscarded(policy);
            longStopNear(policy);
        }
        RuntimeFixture.resetSpeed();
        System.out.println("HostDestinationHudTest checks=" + checks);
    }
}
