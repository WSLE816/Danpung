// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;
import kr.danpung.test.RuntimeFixture;

import android.os.SystemProperties;
import android.util.Log;
import kr.danpung.NavigationMessageTest.Wire;

/**
 * The phone replaces a turn with a NAME_CHANGE and then restores it.
 * Results list the cluster arrow, HUD arrow, cluster metres and HUD metres.
 * Camera alerts use the same message. The test varies ordering, distances and elapsed times.
 */
public final class HostSameTurnTest {
    private static final String ROAD = "Turmfalkenweg", OTHER = "Lindenallee", NEXT = "Ahornstieg";
    private static int checks;
    private static HostGpmModel m;
    /** The arrow of the phone's last state. */
    private static char received;

    /** As the phone does: a turn has its text in both fields, a NAME_CHANGE only in the instruction. */
    private static byte[] step(int type, String text) { return step(type, text, type != 2); }

    static byte[] step(int type, String text, boolean road) {
        Wire w = new Wire().message(1, new Wire().integer(1, type).bytes());
        w.message(2, new Wire().text(1, text).bytes());
        if (road) w.message(4, new Wire().text(1, text).bytes());
        return w.bytes();
    }

    private static byte[] metres(int value) {
        return new Wire().integer(1, value).text(2, Integer.toString(value)).integer(3, 1).bytes();
    }

    /** The time to go moves with the distance, as on a phone. */
    private static byte[] position(int step, int total) { return position(step, 10 + step, total); }

    static byte[] position(int step, int seconds, int total) {
        Wire target = new Wire().message(1, metres(step));
        if (seconds >= 0) target.integer(2, seconds);
        Wire w = new Wire().message(1, target.bytes());
        if (total >= 0) w.message(2, new Wire().message(1, metres(total)).text(2, "12:34").integer(3, 345).bytes());
        return w.bytes();
    }

    private static void state(int type, String text) { state(type, text, type != 2); }

    private static void state(int type, String text, boolean road) {
        int side = type == 8 ? 2 : type == 7 || type == 25 ? 1 : 3;
        int event = type == 2 ? 2 : type == 36 ? 14 : type == 25 ? 9 : 4;
        m.state(NavigationMessageTest.state(step(type, text, road)), text, side, event);
        received = type == 8 ? 'R' : type == 7 ? 'L' : type == 25 ? 'F' : 'S';
    }

    private static void pos(int step, int total) { m.position(position(step, total), step); }

    /** A state and, 10 ms later, its position. */
    private static void send(long at, int kmh, int type, String text, int step, int total) {
        m.go(at, kmh);
        state(type, text);
        m.go(at + 10, kmh);
        pos(step, total);
    }

    private static void start(String policy, int kmh, int step, int total) throws Exception {
        m = HostGpmModel.start(policy);
        send(100, kmh, 8, ROAD, step, total);
        is("R R " + step + " " + step, "turn on screen");
    }

    /** A turn at 357 m that became a NAME_CHANGE at 348 m, still shown as the turn. */
    private static void kept(String policy) throws Exception {
        start(policy, 39, 357, 866);
        send(1000, 39, 2, ROAD, 348, 856);
        is("R R 348 348", "turn kept");
    }

    private static char arrow(int icon, int direction) {
        if (icon == 13) icon = direction == 90 ? 67 : direction == 270 ? 70 : 65;
        return icon == 67 ? 'R' : icon == 70 ? 'L' : icon == 65 ? 'S' : icon == 174 ? 'F' : '-';
    }

    private static String shown() {
        float[] main = m.mClusterService.tbt.get(m.mClusterService.tbt.size() - 1);
        int[] hud = m.mClusterService.hudDistances.get(m.mClusterService.hudDistances.size() - 1);
        return arrow((int) main[0], (int) main[2]) + " " + arrow(m.lists.get(m.lists.size() - 1)[2] & 255, 0)
                + " " + (int) main[3] + " " + hud[2];
    }

    private static void is(String expected, String name) { is(expected, shown(), name); }

    private static void is(String expected, String actual, String name) {
        if (!expected.equals(actual)) throw new AssertionError(name + ": expected " + expected + " actual " + actual);
        checks++;
    }

    private static int rows(String text) {
        int count = 0;
        for (String line : Log.LINES) if (line.contains(text)) count++;
        return count;
    }

    // Two name changes lasting 3.0 s and 1.9 s alternate with the same right turn.
    private static void drive(String policy) throws Exception {
        start(policy, 39, 357, 866);
        m.go(934, 39);
        state(2, ROAD);
        is("R R 357 357", "a state waits for its distance");
        m.go(937, 39);
        pos(348, 856);
        is("R R 348 348", "name change");
        for (int[] p : new int[][]{{1960,337,845}, {2943,326,835}}) {
            m.go(p[0], 35);
            pos(p[1], p[2]);
            is("R R " + p[1] + " " + p[1], "distance only");
        }
        send(3963, 35, 8, ROAD, 317, 825);
        is("R R 317 317", "turn again");
        m.go(4993, 30);
        pos(309, 816);
        send(6225, 29, 2, ROAD, 299, 808);
        is("R R 299 299", "second name change");
        m.go(7024, 29);
        pos(301, 799);
        is("R R 301 301", "a slightly larger distance");
        send(8068, 29, 8, ROAD, 289, 793);
        is("R R 289 289", "turn again");
        is("1", "" + m.lists.size(), "one HUD list in the whole drive");
        String symbols = m.symbols();
        if (!symbols.matches("67( 67){3,4}")) throw new AssertionError("HUD repeat every 2 s: " + symbols);
        is("0", "" + rows("flip ts="), "no flip in the turn log");
        log();
    }

    /** The recorder accepts these fields and ranges only, and no name may reach it. */
    private static void log() {
        int kept = 0;
        for (String line : Log.LINES) {
            if (line.contains(ROAD) || line.contains(OTHER)) throw new AssertionError("road name in the log");
            int at = line.indexOf("navfilter ");
            if (at < 0) continue;
            String row = line.substring(at);
            if (!row.matches("navfilter v=1 seq=\\d{1,8} rev=\\d{1,8} step=\\d{1,8} type=\\d{1,5} base=(-1|\\d{1,8})"
                    + " target=(-1|\\d{1,5}) view=(-1|\\d{1,8}) age=(-1|\\d{1,6}) kmh=(-1|\\d{1,3}) wait=\\d{1,5}"
                    + " why=[0-5] tx=[0-2]")) throw new AssertionError(row);
            if (row.contains(" type=2 ") && row.contains(" target=8 ") && row.endsWith(" wait=0 why=1 tx=0")) {
                kept++;
                is(row.replaceAll(".* base=(\\d+) .*", "$1"), row.replaceAll(".* view=(\\d+) .*", "$1"), "new distance");
            }
        }
        is("5", "" + kept, "one row for each kept distance");
    }

    private static void otherSteps(String policy) throws Exception {
        start(policy, 39, 357, 866);
        send(1000, 39, 2, OTHER, 348, 856);
        is("S S 348 348", "another road");
        start(policy, 39, 357, 866);
        send(1000, 39, 2, " ", 348, 856);
        is("S S 348 348", "no text");
        // The text alone is no proof. Phones also send a plain "turn right", and a road keeps its name after the turn.
        start(policy, 10, 9, 309);
        send(1000, 10, 2, ROAD, 45, 306);
        is("S S 45 45", "the next junction on the same road");
        start(policy, 10, 30, 330);
        send(1000, 10, 2, ROAD, 55, 327);
        is("S S 55 55", "another junction within the distance allowance");
        kept(policy);
        send(2000, 39, 7, OTHER, 338, 845);
        is("L L 338 338", "a left turn");
        kept(policy);
        send(2000, 39, 36, ROAD, 338, 845);
        is("S S 338 338", "straight on");
        kept(policy);
        send(2000, 39, 2, OTHER, 338, 845);
        is("S S 338 338", "a name change to another road");
        // Up to the junction, then the next step 90 m ahead on the same road.
        start(policy, 20, 40, 549);
        send(1000, 20, 2, ROAD, 34, 543);
        int[][] near = {{2000,28,537}, {3000,22,531}, {4000,16,525}, {5000,10,519}, {6000,5,514}};
        for (int[] p : near) {
            m.go(p[0], 20);
            pos(p[1], p[2]);
            is("R R " + p[1] + " " + p[1], "last metres");
        }
        send(7100, 20, 2, ROAD, 90, 509);
        is("S S 90 90", "next step");
        // The distance of the next step comes first, still under the old turn. That step goes straight on.
        for (int again = 0; again < 2; again++) {
            start(policy, 0, 10, 243);
            m.go(3000, 0);
            state(8, ROAD);
            m.go(4400, 50);
            pos(61, 223);
            is("R R 61 61", "distance of the next step before its state");
            if (again == 1) {
                send(5000, 50, 8, ROAD, 53, 215);
                is("R R 53 53", "it was the same turn again");
            }
            send(5600, 50, 2, ROAD, 45, 207);
            is(again == 0 ? "S S 45 45" : "R R 45 45", "name change after an early distance " + again);
        }
        // The same, but the way left after the turn hides it: 1 km or more is rounded to 100 m, and the next step may
        // lie only 10 m behind the turn. Under the same step the distance to a turn does not grow.
        start(policy, 30, 60, 5400);
        int[][] far = {{1500,43}, {2500,35}, {4000,145}, {5000,136}};
        for (int[] p : far) { m.go(p[0], 30); pos(p[1], 5400); }
        is("R R 136 136", "far destination, distance of the next step before its state");
        send(6000, 30, 2, ROAD, 128, 5400);
        is("S S 128 128", "far destination, the next step");
        start(policy, 19, 30, 404);
        int[][] close = {{2000,19,404}, {3000,14,404}, {4000,9,404}, {5000,4,404}, {6000,14,399}};
        for (int[] p : close) { m.go(p[0], 19); pos(p[1], p[2]); }
        is("R R 14 14", "close steps, distance of the next step before its state");
        send(7000, 19, 2, ROAD, 10, 395);
        is("S S 10 10", "close steps, the next step");
        // Another turn came in between and never reached the display.
        start(policy, 39, 357, 866);
        m.go(1000, 39);
        state(7, OTHER);
        m.go(1010, 39);
        state(2, ROAD);
        m.go(1020, 39);
        pos(348, 856);
        is("S S 348 348", "the confirmed turn is not the last one GPM knows");
    }

    private static void bounds(String policy) throws Exception {
        for (int states = 0; states < 2; states++) {
            start(policy, 10, 357, 866);
            m.go(1000, 10);
            state(2, ROAD);
            for (int i = 1; i <= 11; i++) {
                m.go(i * 1000, 10);
                if (states == 1 && i > 1) state(2, ROAD);
                m.go(i * 1000 + 10, 10);
                pos(357 - 3 * i, 866 - 3 * i);
                is("R R " + (357 - 3 * i) + " " + (357 - 3 * i), "kept after " + i + " s");
            }
            m.go(13000, 10);
            if (states == 1) state(2, ROAD);
            m.go(13010, 10);
            pos(318, 827);
            is("S S 318 318", "shown after 12 s");
            m.go(14000, 10);
            pos(315, 824);
            is("S S 315 315", "and it stays");
        }
        kept(policy);
        m.go(30000, 0);
        is("R R 348 348", "a silent phone changes nothing");
        pos(340, 848);
        is("S S 340 340", "the bound counts from the first name change");
        // The rounded way left cannot tell two near junctions apart.
        start(policy, 39, 357, 2400);
        send(1000, 39, 2, ROAD, 348, 2300);
        is("R R 348 348", "far destination");
        start(policy, 39, 120, 2400);
        send(1000, 39, 2, ROAD, 110, 2300);
        is("S S 110 110", "far destination and near turn");
        // The same NAME_CHANGE goes on below 120 m, with and without a repeated state. The next junction is another step.
        for (int states = 0; states < 2; states++) {
            start(policy, 60, 157, 2400);
            int[][] far = {{1000,140,2400}, {2000,123,2400}, {3000,107,2300}, {4000,90,2300}, {5000,73,2300},
                    {6000,57,2300}, {7000,40,2300}, {8000,23,2200}, {9000,7,2200}};
            for (int[] p : far) {
                m.go(p[0], 60);
                if (states == 1 || p[0] == 1000) state(2, ROAD);
                m.go(p[0] + 10, 60);
                pos(p[1], p[2]);
                is("R R " + p[1] + " " + p[1], "far destination, the same message to the junction");
            }
            m.go(10000, 60);
            if (states == 1) state(2, ROAD);
            m.go(10010, 60);
            pos(90, 2200);
            is("S S 90 90", "far destination, after the junction");
            start(policy, 39, 150, 2400);
            send(1000, 39, 2, ROAD, 130, 2400);
            is("R R 130 130", "far destination, first name change");
            send(2000, 39, 8, ROAD, 119, 2300);
            send(3000, 39, 2, ROAD, 108, 2300);
            is("S S 108 108", "far destination, a new name change below 120 m");
            start(policy, 39, 150, 2400);
            send(1000, 39, 2, ROAD, 130, 2400);
            send(2000, 39, 2, OTHER, 119, 2300);
            is("S S 119 119", "far destination, another road below 120 m");
        }
        start(policy, 39, 357, -1);
        send(1000, 39, 2, ROAD, 348, -1);
        is("S S 348 348", "no destination distance");
        m = HostGpmModel.start("");
        send(100, 39, 8, ROAD, 357, 866);
        send(1000, 39, 2, ROAD, 348, 856);
        is("S S 348 348", "filter off");
    }

    private static void holds(String policy) throws Exception {
        for (int far : new int[]{80, 675}) {
            kept(policy);
            send(2000, 39, 2, ROAD, far, 845);
            is("R R 348 348", "the existing hold for " + far + " m");
            send(3000, 39, 8, ROAD, 326, 835);
            is("R R 326 326", "turn after the hold");
        }
        kept(policy);
        m.go(1500, 39);
        state(8, ROAD);
        is("R R 348 348", "turn state alone");
        m.symbols();
        m.go(4000, 39);
        is("67", m.symbols().split(" ")[0], "HUD repeat after the turn returned");
    }

    /** The car hides an arrow that is not repeated, so a kept turn must not leave the 2 s repeat off. */
    private static void repeats(String policy) throws Exception {
        // The phone is silent past the turn point: our list goes, but GPM still counts it as sent.
        start(policy, 44, 113, 622);
        for (int t = 5000; t <= 15000; t += 5000) {
            m.go(t, 44);
            DanpungNavBridge.beat(android.os.SystemClock.T);
        }
        m.go(16100, 44);
        DanpungNavBridge.beat(android.os.SystemClock.T);
        is("0", m.main().substring(0, 1), "guidance taken down");
        m.go(19000, 10);
        int sent = m.lists.size();
        m.symbols();
        send(20000, 10, 8, ROAD, 30, 539);
        is("67", m.symbols(), "the arrow is sent again");
        send(23000, 10, 2, ROAD, 21, 530);
        is("R R 21 21", "kept after a silent phone");
        m.symbols();
        m.go(27200, 0);
        is("67 67", m.symbols(), "and repeated");
        pos(20, 529);
        is("" + (sent + 1), "" + m.lists.size(), "GPM sends one list");
        // The turn comes back with a following step, so it gets a new step number.
        kept(policy);
        m.symbols();
        m.go(2000, 39);
        m.state(NavigationMessageTest.state(step(8, ROAD), step(36, OTHER)), ROAD, 2, 4);
        m.go(2010, 39);
        pos(337, 845);
        is("R R 337 337", "turn with a following step");
        is("67", m.symbols(), "sent again for the new step");
        m.go(6200, 39);
        is("67 67", m.symbols(), "repeated for the new step");
        is("2", "" + m.lists.size(), "GPM sends one list for the new step");
        // The car refuses a main while the turn is kept, which also drops our list.
        kept(policy);
        m.symbols();
        m.refuse = true;
        m.go(2000, 39);
        pos(337, 845);
        m.refuse = false;
        send(3000, 39, 8, ROAD, 326, 835);
        is("67", m.symbols(), "sent again after a refused write");
    }

    private static void endings(String policy) throws Exception {
        for (int status = 2; status <= 3; status++) {
            kept(policy);
            DanpungNavBridge.navStatus(status);
            DanpungNavBridge.navStatus(1);
            send(3000, 39, 2, ROAD, 326, 835);
            is("S S 326 326", "after status " + status);
        }
        kept(policy);
        SystemProperties.S.put(DanpungRoutePolicy.KEY, "");
        m.go(2000, 39);
        pos(338, 845);
        is("S S 338 338", "filter switched off");
        kept(policy);
        SystemProperties.S.put(DanpungRoutePolicy.KEY, "");
        m.go(2000, 39);
        DanpungNavBridge.beat(android.os.SystemClock.T);
        is("R R 348 348", "switched off, no new message");
        pos(338, 845);
        is("S S 338 338", "switched off before a heartbeat");
        // The main write is refused while the turn is kept. The next message must not blank the cluster.
        for (int back = 0; back < 2; back++) {
            kept(policy);
            m.refuse = true;
            m.go(2000, 39);
            pos(337, 845);
            m.refuse = false;
            is("R R 348 348", "refused write");
            if (back == 0) {
                m.go(3000, 39);
                pos(326, 835);
                is("S S 326 326", "next position after a refused write");
                send(4000, 39, 2, ROAD, 315, 825);
                is("S S 315 315", "next state after a refused write");
                send(5000, 39, 8, ROAD, 305, 815);
                is("R R 305 305", "turn after a refused write");
            } else {
                send(3000, 39, 8, ROAD, 326, 835);
                is("R R 326 326", "turn right after a refused write");
            }
        }
        kept(policy);
        DanpungNavBridge.navStart();
        send(2000, 39, 2, ROAD, 338, 845);
        is("S S 338 338", "a new session");
    }

    /** The words of the phone for a camera. As a road name they must not stay beside a kept step. */
    private static final String CAMERA = "박스형", MOBILE = "이동식";

    /**
     * One message of the phone: a state, if type is not 0, and 10 ms later a distance with its time to go. Without
     * name_change the phone's own picture is expected instead. alert says whether the distance is an alert's.
     */
    private static void phone(long at, int kmh, int type, String text, int metres, int seconds, boolean alert,
            char arrow, int visible) throws Exception {
        m.go(at, kmh);
        if (type != 0) state(type, text, type != 2 || !text.equals(OTHER));
        m.go(at + 10, kmh);
        m.position(position(metres, seconds, 90000), metres);
        String own = picture(received, metres), name = at + " ms, " + metres + " m";
        is(DanpungRoutePolicy.current().paired ? picture(arrow, visible) : own, name);
        is("" + (alert && own.equals(shown())), "" + foreign(), name + ", distance of an alert on screen");
    }

    /** From 1 km on the HUD call of the model holds the whole kilometres. */
    private static String picture(char arrow, int metres) {
        return arrow + " " + arrow + " " + metres + " " + (metres < 1000 ? metres : metres / 1000);
    }

    private static boolean foreign() throws Exception { return foreign(m); }

    /** Whether the filter takes the distance on screen for an alert's. */
    static boolean foreign(Object owner) throws Exception {
        return route(owner).foreign;
    }

    private static DanpungAaRoute route(Object owner) throws Exception {
        java.lang.reflect.Field outputs = DanpungNavBridge.class.getDeclaredField("OUTPUTS");
        outputs.setAccessible(true);
        Object output = ((java.util.Map<?, ?>) outputs.get(null)).get(owner);
        java.lang.reflect.Field route = output.getClass().getDeclaredField("route");
        route.setAccessible(true);
        return (DanpungAaRoute) route.get(output);
    }

    /** The road name on the HUD. */
    private static String word() throws Exception { return word(m.lists.get(m.lists.size() - 1)); }

    private static String word(byte[] list) throws Exception { return new String(list, 5, list.length - 5, "UTF-16LE"); }

    /** The road names of the HUD lists hold no camera word, and the log rows keep their form. */
    private static void clean() throws Exception {
        for (byte[] list : m.lists) {
            String road = word(list);
            if (road.equals(CAMERA) || road.equals(MOBILE)) throw new AssertionError("camera word beside the step");
        }
        for (String line : Log.LINES) {
            if (line.contains("navfilter ") && !line.matches(".* why=[0-5] tx=[0-2]")) throw new AssertionError(line);
        }
        checks++;
    }

    // The camera distance falls during a distant road name change, twice under the step's own state.
    private static void motorway(String policy) throws Exception {
        m = HostGpmModel.start(policy);
        phone(1110, 95, 2, ROAD, 13000, 486, false, 'S', 13000);
        for (int i = 0; i < 15; i++) {
            phone(2410 + 2000 * i, 95, 0, ROAD, 12000, 485 - 2 * i, false, 'S', 12000);
            if (i < 14) phone(3140 + 2000 * i, 95, 2, ROAD, 12000, 484 - 2 * i, false, 'S', 12000);
        }
        phone(30760, 95, 0, ROAD, 12000, 452, false, 'S', 12000);
        phone(31340, 95, 0, ROAD, 1100, 452, true, 'S', 12000);
        phone(32710, 95, 2, ROAD, 12000, 449, false, 'S', 12000);
        phone(33360, 95, 0, ROAD, 1000, 449, true, 'S', 12000);
        phone(34720, 95, 2, CAMERA, 997, 449, true, 'S', 12000);
        phone(35380, 95, 0, CAMERA, 12000, 446, false, 'S', 12000);
        phone(36740, 95, 2, CAMERA, 936, 446, true, 'S', 12000);
        phone(37430, 95, 0, CAMERA, 11000, 443, false, 'S', 11000);
        phone(38750, 95, 2, CAMERA, 874, 443, true, 'S', 11000);
        phone(39400, 95, 0, CAMERA, 11000, 441, false, 'S', 11000);
        phone(40770, 95, 2, CAMERA, 812, 441, true, 'S', 11000);
        phone(41410, 95, 0, CAMERA, 11000, 438, false, 'S', 11000);
        phone(42780, 95, 2, CAMERA, 751, 438, true, 'S', 11000);
        phone(43430, 95, 0, CAMERA, 11000, 436, false, 'S', 11000);
        phone(44800, 95, 2, CAMERA, 689, 436, true, 'S', 11000);
        phone(45460, 95, 0, CAMERA, 658, 436, true, 'S', 11000);
        phone(46810, 95, 2, ROAD, 11000, 432, false, 'S', 11000);
        phone(47480, 95, 0, ROAD, 596, 432, true, 'S', 11000);
        phone(48830, 95, 2, ROAD, 11000, 430, false, 'S', 11000);
        phone(50880, 95, 2, CAMERA, 503, 430, true, 'S', 11000);
        phone(51520, 95, 0, CAMERA, 11000, 426, false, 'S', 11000);
        phone(54930, 95, 2, ROAD, 11000, 423, false, 'S', 11000);
        // A whole kilometre step arrives in between.
        phone(82000, 95, 0, ROAD, 11000, 401, false, 'S', 11000);
        phone(83230, 95, 0, ROAD, 1100, 401, true, 'S', 11000);
        phone(83910, 95, 2, MOBILE, 1000, 401, true, 'S', 11000);
        phone(85260, 95, 0, MOBILE, 10000, 397, false, 'S', 10000);
        phone(85920, 95, 2, ROAD, 10000, 396, false, 'S', 10000);
        if (DanpungRoutePolicy.current().paired) clean();
    }

    // Near a turn the alert repeats the turn's text without a road.
    private static void turnAlerts(String policy) throws Exception {
        m = HostGpmModel.start(policy);
        phone(1150, 89, 8, ROAD, 682, 99, false, 'R', 682);
        phone(2220, 89, 2, OTHER, 341, 99, true, 'R', 682);
        phone(3160, 89, 2, OTHER, 330, 99, true, 'R', 682);
        phone(4230, 89, 0, OTHER, 633, 94, false, 'R', 633);
        phone(5180, 89, 8, ROAD, 633, 92, false, 'R', 633);
        phone(6330, 89, 2, OTHER, 289, 92, true, 'R', 633);
        phone(7220, 89, 2, OTHER, 289, 92, true, 'R', 633);
        phone(8300, 89, 2, OTHER, 264, 92, true, 'R', 633);
        phone(9250, 89, 8, ROAD, 580, 84, false, 'R', 580);
        phone(10310, 89, 0, ROAD, 555, 82, false, 'R', 555);
        phone(12330, 89, 2, OTHER, 213, 82, true, 'R', 555);
        phone(13290, 89, 2, OTHER, 201, 82, true, 'R', 555);
        phone(14360, 89, 0, OTHER, 508, 75, false, 'R', 508);
        phone(15290, 89, 8, ROAD, 508, 73, false, 'R', 508);
        phone(16370, 89, 2, OTHER, 169, 73, true, 'R', 508);
        if (policy.length() > 0) clean();
        // The first alert of a series can come 1 or 2 s after the last distance and with a time that moved as much.
        m = HostGpmModel.start(policy);
        phone(100, 60, 8, ROAD, 520, 62, false, 'R', 520);
        phone(1200, 60, 2, OTHER, 170, 61, true, 'R', 520);
        phone(2200, 60, 0, OTHER, 486, 58, false, 'R', 486);
        // Made up: a camera close to the junction, before and behind it. The distance alone cannot tell the two apart.
        for (int gap : new int[]{-200, -150, -100, -60, -30, -15, 15, 30, 60, 90, 150, 200}) {
            m = HostGpmModel.start(policy);
            phone(100, 60, 8, ROAD, 420, 45, false, 'R', 420);
            for (int i = 0; i < 6; i++) {
                int real = 420 - 34 * i, left = 45 - 4 * i;
                phone(1100 + 2000 * i, 60, 2, OTHER, real - 17 + gap, left, true, 'R', real);
                real -= 34;
                left -= 4;
                if (i % 2 == 0) phone(2100 + 2000 * i, 60, 8, ROAD, real, left, false, 'R', real);
                else phone(2100 + 2000 * i, 60, 0, OTHER, real, left, false, 'R', real);
            }
        }
    }

    /** What must not be taken for an alert: it is shown with its first message, except the wait for a new state. */
    private static void realSteps(String policy) throws Exception {
        // The next turn retains the previous step's time.
        m = HostGpmModel.start(policy);
        phone(1000, 60, 7, OTHER, 1300, 152, false, 'L', 1300);
        phone(2430, 60, 8, ROAD, 116, 152, false, 'R', 116);
        phone(3360, 60, 0, ROAD, 109, 30, false, 'R', 109);
    }

    /** The phone counts whole kilometres at distances of 10 km and above. */
    private static void kilometres(String policy) throws Exception {
        m = HostGpmModel.start(policy);
        phone(580, 95, 25, ROAD, 27000, 1024, false, 'F', 27000);
        for (int i = 1; i < 5; i++) phone(580 + 1000 * i, 95, 0, ROAD, 27000, 1024 - i, false, 'F', 27000);
        phone(5620, 95, 0, ROAD, 26000, 1020, false, 'F', 26000);
        m = HostGpmModel.start(policy);
        phone(1000, 95, 8, ROAD, 10000, 397, false, 'R', 10000);
        phone(2000, 95, 0, ROAD, 9900, 396, false, 'R', 9900);
        phone(3000, 95, 0, ROAD, 9000, 395, false, 'R', 9900);
    }

    /** The next distance arrives one second before its state, with no earlier time to go. */
    private static void earlyDistance(String policy) throws Exception {
        for (int state = 0; state < 2; state++) {
            m = HostGpmModel.start(policy);
            phone(840, 110, 2, ROAD, 76, 2, false, 'S', 76);
            phone(1920, 110, 0, ROAD, 9, 1, false, 'S', 9);
            phone(2860, 110, 2, ROAD, 9, -1, false, 'S', 9);
            phone(3960, 110, 0, ROAD, 28000, 1044, false, 'S', 9);
            if (state == 0) {
                phone(4940, 110, 25, ROAD, 28000, 1043, false, 'F', 28000);
            } else if (policy.length() > 0) {
                m.go(5800, 110);
                is(picture('S', 9), "the next step is not there");
                m.go(6100, 110);
                is(picture('S', 28000), "one value alone is shown after 2 s");
            }
        }
    }

    /**
     * At the end of a step or a turn, a camera alert can still have time left after the car has covered the
     * remaining distance.
     */
    private static void alertsBehind(String policy) throws Exception {
        for (int own = 0; own < 2; own++) {
            m = HostGpmModel.start(policy);
            phone(1000, 105, 2, ROAD, 138, 5, false, 'S', 138);
            phone(3030, 109, 0, ROAD, 76, 2, false, 'S', 76);
            phone(4100, 109, 0, ROAD, 9, 1, false, 'S', 9);
            for (int i = 0; i < 3; i++) {
                phone(5060 + 1000 * i, 109, own == 1 ? 0 : 2, own == 1 ? ROAD : CAMERA, 909 - 30 * i, 1, true, 'S', 9);
            }
            phone(8140, 109, 25, ROAD, 28000, 1043, false, 'F', 28000);
            if (policy.length() > 0) clean();
        }
        // A turn, then one to three alerts and the next turn, once with the old time in its first message.
        for (int alerts = 1; alerts < 4; alerts++) {
            m = HostGpmModel.start(policy);
            phone(1000, 45, 8, ROAD, 59, 12, false, 'R', 59);
            phone(2000, 45, 0, ROAD, 46, 9, false, 'R', 46);
            phone(3000, 45, 0, ROAD, 35, 7, false, 'R', 35);
            phone(4000, 45, 0, ROAD, 22, 4, false, 'R', 22);
            for (int i = 0; i < alerts; i++) phone(5000 + 1000 * i, 45, 2, OTHER, 62 - 13 * i, 4, true, 'R', 22);
            phone(5000 + 1000 * alerts, 45, 7, ROAD, 389, alerts == 1 ? 4 : 64, false, 'L', 389);
            phone(6000 + 1000 * alerts, 45, 0, ROAD, 377, 62, false, 'L', 377);
        }
        // The alert must not take the place of the step. The next road is short and has the same time to go.
        m = HostGpmModel.start(policy);
        phone(1000, 80, 2, ROAD, 56, 2, false, 'S', 56);
        phone(2000, 80, 0, ROAD, 35, 1, false, 'S', 35);
        phone(3000, 80, 0, ROAD, 12, 1, false, 'S', 12);
        phone(4000, 80, 2, CAMERA, 355, 1, true, 'S', 12);
        phone(5000, 80, 2, CAMERA, 333, 1, true, 'S', 12);
        phone(6000, 80, 2, NEXT, 35, 1, false, 'S', 35);
        phone(7000, 80, 0, NEXT, 14, 1, false, 'S', 14);
        phone(8000, 80, 8, ROAD, 900, 40, false, 'R', 900);
        // Nothing but alerts behind the point: they go out 12 s after the last distance of the step.
        m = HostGpmModel.start(policy);
        phone(1000, 80, 2, ROAD, 12, 1, false, 'S', 12);
        for (int i = 0; i < 11; i++) phone(2000 + 1000 * i, 80, 2, CAMERA, 600 - 22 * i, 1, true, 'S', 12);
        phone(13020, 80, 2, CAMERA, 358, 1, true, 'S', 358);
        phone(15000, 80, 2, NEXT, 700, 31, false, 'S', 700);
    }

    /** The next road's first message still has the old time and resembles an alert. */
    private static void oldTime(String policy) throws Exception {
        m = HostGpmModel.start(policy);
        phone(1000, 30, 2, ROAD, 80, 8, false, 'S', 80);
        phone(2000, 30, 0, ROAD, 72, 8, false, 'S', 72);
        phone(3000, 30, 0, ROAD, 64, 7, false, 'S', 64);
        phone(4000, 30, 2, NEXT, 455, 7, true, 'S', 64);
        int[][] rest = {{447,45}, {441,45}, {435,44}, {429,44}, {423,44}, {417,44}, {411,44}, {405,43}, {399,43}};
        for (int i = 0; i < rest.length; i++) {
            phone(5000 + 1000 * i, 30, i == 0 ? 2 : 0, NEXT, rest[i][0], rest[i][1], false, 'S', rest[i][0]);
        }
    }

    /**
     * Made up: the car stands and the phone repeats distance and time every 2 s, as at a red light. An alert is held
     * however near it is. Under the road's own state a near one goes out as a correction. It must not keep the step's
     * own distance away.
     */
    private static void standing(String policy) throws Exception {
        for (int run = 0; run < 4; run++) {
            int type = run % 2 == 0 ? 2 : 0;
            String text = run % 2 == 0 ? CAMERA : ROAD;
            m = HostGpmModel.start(policy);
            for (int i = 0; i < 10; i++) phone(1000 + 2000 * i, 0, i == 0 ? 2 : 0, ROAD, 256, 64, false, 'S', 256);
            // 77 m is no way for a standing car, however long it stands. 52 m is one within the allowance for 2 s.
            int camera = run < 2 ? 179 : 204;
            boolean held = run != 3;
            phone(21000, 0, type, text, camera, 64, held, 'S', held ? 256 : camera);
            for (int i = 0; i < 8; i++) phone(22000 + 2000 * i, 0, 2, ROAD, 256, 64, false, 'S', 256);
            if (run % 2 == 0) phone(37000, 0, type, text, 204, 64, true, 'S', 256);
            phone(38000, 5, 2, ROAD, 250, 60, false, 'S', 250);
        }
    }

    /**
     * The car stands, the phone repeats the step, and an alert keeps the time to go. How long the car has stood must not
     * matter. form: 0 the same distance, 1 one metre less once, 2 one metre to and fro, 3 crawling, 4 only
     * the time to go moves, 5 a silent phone: the guidance stays on screen while the car stands, and so does the filter.
     */
    private static void redLight(String policy) throws Exception {
        for (int stop : new int[]{0, 30, 50, 55, 57, 58, 59, 60, 61, 75, 120, 595, 599, 600, 601, 605, 610, 710, 1800}) {
            for (int form = 0; form < 6; form++) {
                // A straight step with an alert of its own state, of the camera's and without a road list, then a turn.
                for (int kind = 0; kind < 5; kind++) redLight(policy, stop, form, kind > 2, kind % 3);
            }
        }
    }

    private static void redLight(String policy, int stop, int form, boolean turn, int kind) throws Exception {
        m = HostGpmModel.start(policy);
        // These drives send so many messages that the log file is the slow part.
        android.os.SystemProperties.P.put(DanpungLog.KEY, 0);
        DanpungLog.reset();
        int type = turn ? 8 : 2, metres = turn ? 682 : 800, seconds = form == 4 ? 300 : 99;
        char arrow = turn ? 'R' : 'S';
        phone(1000, 0, type, ROAD, metres, seconds, false, arrow, metres);
        // Every 5 s in the first minute, then every 20 s, without the steps of 100 ms in between: nothing else happens.
        // Only the heartbeat of 5 s counts the time the car stands.
        for (int i = 1, t = 5; t <= stop; i++, t += t < 60 || form == 5 ? 5 : 20) {
            android.os.SystemClock.T = HostGpmModel.START + 1000 + 1000 * t - 100;
            m.go(1000 + 1000 * t, 0);
            DanpungGuide.beat();
            if (form == 5) continue;
            if (form == 1 && i == 1 || form == 3) metres--;
            if (form == 2) metres += i % 2 == 0 ? 1 : -1;
            if (form == 4) seconds--;
            phone(1000 + 1000 * t, 0, 0, ROAD, metres, seconds, false, arrow, metres);
        }
        // The car may just start again.
        int at = 2000 + 1000 * stop, kmh = stop % 2 == 0 ? 0 : 20, near = turn ? 341 : 300;
        if (kind == 0 && !turn) phone(at, kmh, 0, ROAD, near, seconds, true, arrow, metres);
        else phone(at, kmh, 2, kind == 1 ? CAMERA : OTHER, near, seconds, true, arrow, metres);
        phone(at + 1000, kmh, type, ROAD, metres, seconds, false, arrow, metres);
        // A corrected distance passes with a new time, and a real next turn with the old one. A turn's own rule for
        // nearer distances stays as it was, so it gets a small correction.
        int right = metres - (turn ? 40 : 150);
        phone(at + 2000, kmh, 0, ROAD, right, seconds - 20, false, arrow, right);
        phone(at + 3000, kmh, 7, NEXT, 120, seconds - 20, false, 'L', 120);
        if (policy.length() > 0 && DanpungRoutePolicy.current().paired) clean();
    }

    /**
     * The car stands for some minutes, and the phone repeats the turn or is silent. The first alert has the time to go of
     * the turn, the next ones have a newer one. Their distance must not get the arrow of the turn: the car has not driven.
     */
    private static void newTimeWithAlert(String policy) throws Exception {
        for (int stop : new int[]{60, 300, 595, 605, 1800}) for (int silent = 0; silent < 2; silent++) {
            m = HostGpmModel.start(policy);
            android.os.SystemProperties.P.put(DanpungLog.KEY, 0);
            DanpungLog.reset();
            phone(1000, 0, 8, ROAD, 682, 99, false, 'R', 682);
            for (int t = 5; t <= stop; t += 5) {
                android.os.SystemClock.T = HostGpmModel.START + 1000 + 1000 * t - 100;
                m.go(1000 + 1000 * t, 0);
                DanpungGuide.beat();
                if (silent == 0) phone(1000 + 1000 * t, 0, 0, ROAD, 682, 99, false, 'R', 682);
            }
            int at = 2000 + 1000 * stop;
            phone(at, 0, 2, CAMERA, 341, 99, true, 'R', 682);
            for (int i = 1; i < 12; i++) phone(at + 1000 * i, 0, 2, CAMERA, 341, 99 - i, false, 'R', 682);
            if (stop % 2 == 0) phone(at + 12000, 0, 8, ROAD, 680, 87, false, 'R', 680);
            else phone(at + 12010, 0, 2, CAMERA, 341, 87, false, 'S', 341);
        }
    }

    /** The phone sends nothing until then. Only the 5 s heartbeat goes on. kmh -1: no speed can be read. */
    private static void quiet(long until, int kmh) {
        for (long at = android.os.SystemClock.T - HostGpmModel.START; (at += 5000 - at % 5000) <= until; ) {
            m.go(at, kmh);
            DanpungGuide.beat();
        }
        m.go(until, kmh);
    }

    /**
     * The same with the new time in the first alert after the stop (form 0), and with a camera beyond the turn (form 2). A
     * car that stood all the time did not move. The turn's own distance can still follow under the alert's state.
     */
    private static void newTimeUnderAlert(String policy) throws Exception {
        for (int stop : new int[]{60, 600}) for (int form = 0; form < 3; form++) {
            int camera = form == 2 ? 1200 : 341, at = 4000 + 1000 * stop;
            m = HostGpmModel.start(policy);
            phone(1000, 0, 8, ROAD, 682, 99, false, 'R', 682);
            phone(2000, 0, 2, CAMERA, camera, 99, true, 'R', 682);
            phone(3000, 0, 8, ROAD, 680, 98, false, 'R', 680);
            quiet(at, 0);
            if (form > 0) phone(at, 0, 2, CAMERA, camera, 98, true, 'R', 680);
            phone(at + 1000, 0, 2, CAMERA, camera, 97, false, 'R', 680);
            phone(at + 2000, 0, 0, CAMERA, 679, 96, false, 'R', 679);
        }
    }

    /**
     * The very first alert, and it comes after a stop with a silent phone. As in the recordings its time to go is 1 or 2 s
     * less than the turn's, has no road list, and is repeated by the next alert. The car stood, so the distance is no
     * turn's however long that was. The turn's own distance follows under the alert's state or under its own at once.
     * text: the second alert has another one. Without gap.increase a camera beyond the turn is shown as received.
     */
    private static void firstAlertNewTime(String policy) throws Exception {
        for (int stop : new int[]{30, 40, 60, 300, 595, 605, 710}) for (int less = 1; less < 3; less++)
            for (int camera : new int[]{341, 150, 1200}) for (int text = 0; text < 2; text++) for (int own = 0; own < 2; own++) {
                int at = 1000 + 1000 * stop, time = 99 - less;
                m = HostGpmModel.start(policy);
                android.os.SystemProperties.P.put(DanpungLog.KEY, 0);
                DanpungLog.reset();
                boolean waits = camera < 682 || DanpungRoutePolicy.current().confirm;
                char arrow = waits ? 'R' : 'S';
                phone(1000, 0, 8, ROAD, 682, 99, false, 'R', 682);
                quiet(at, 0);
                phone(at, 0, 2, OTHER, camera, time, true, arrow, waits ? 682 : camera);
                m.go(at + 990, 0);
                state(2, text == 0 ? OTHER : CAMERA, false);
                phone(at + 1000, 0, 0, OTHER, camera, time, true, arrow, waits ? 682 : camera);
                if (!waits) continue;
                if (own == 0) phone(at + 2000, 0, 8, ROAD, 680, time - 1, false, 'R', 680);
                else phone(at + 2000, 0, 0, OTHER, 680, time - 1, false, 'R', 680);
                // Only alerts from now on: they go out 12 s after the first one and are still known as alerts.
                phone(at + 3000, 0, 2, OTHER, camera, time - 2, true, 'R', 680);
                quiet(at + 14900, 0);
                if (DanpungRoutePolicy.current().paired) is("R R 680 680", "before the limit");
                quiet(at + 15100, 0);
                is(picture('S', camera), "after the limit");
                is("true", "" + foreign(), "after the limit, distance of an alert on screen");
            }
    }

    /**
     * The car drives, the phone is silent, and the first message after that is an alert with the old time to go. The next
     * one is the turn's own distance, still under the alert's state. It belongs to the turn however far the car came,
     * also after a stop, and stays when the phone is silent again. red: seconds at a red light before, with the distance
     * repeated, if the policy keeps the turn so long. brake: the car stands from the first alert on. unread: no speed
     * until then, but not after a stop: its 0 km/h is held for some seconds. After two alerts the time to go is later
     * than before, as in a traffic jam.
     */
    private static void silentDrive(String policy) throws Exception {
        for (int kmh : new int[]{40, 60, 80}) for (int silent : new int[]{5, 10, 13, 20, 25}) for (int alerts = 1; alerts < 3; alerts++)
            for (int red = 0; red < 61; red += 60) for (int brake = 0; brake < 2; brake++)
                for (int unread = 0; unread < 2 - brake && red + unread < 61; unread++) {
                m = HostGpmModel.start(policy);
                if (DanpungRoutePolicy.current().gapSeconds < red + silent) continue;
                android.os.SystemProperties.P.put(DanpungLog.KEY, 0);
                DanpungLog.reset();
                phone(1000, red > 0 ? 0 : kmh, 8, ROAD, 682, 99, false, 'R', 682);
                for (int t = 5; t <= red; t += 5) phone(1000 + 1000 * t, 0, 0, ROAD, 682, 99, false, 'R', 682);
                int at = 1000 + 1000 * (red + silent), now = brake == 1 ? 0 : kmh;
                double left = 682 - silent * kmh / 3.6;
                quiet(at, unread == 1 ? -1 : kmh);
                for (int i = 0; i < alerts; i++, at += 1000) {
                    phone(at, now, 2, CAMERA, Math.max(20, (int) left - 341), 99, true, 'R', 682);
                    left -= now / 3.6;
                }
                if (left < 30) continue;
                phone(at, now, 0, CAMERA, (int) left, alerts == 2 ? 120 : 99 - silent, false, 'R', (int) left);
                String own = shown();
                quiet(at + 40000, 0);
                is(own, "after " + silent + " s at " + kmh + " km/h, silent again");
            }
    }

    /**
     * The turn is reached. The next step's distance comes under the state of an alert and before its own: farther and with
     * a later time to go. The standing car does not hold it back. Only its state brings the new arrow, as without an alert.
     */
    private static void nextUnderAlert(String policy) throws Exception {
        m = HostGpmModel.start(policy);
        phone(500, 8, 8, ROAD, 4, 3, false, 'R', 4);
        phone(1000, 8, 0, ROAD, 2, 3, false, 'R', 2);
        m.go(2000, 0);
        state(2, CAMERA, false);
        phone(6100, 0, 0, CAMERA, 31, 3, true, 'R', 2);
        phone(7100, 0, 0, CAMERA, 87, 12, false, 'R', 87);
        phone(8200, 0, 2, NEXT, 87, 12, false, 'S', 87);
    }

    /**
     * An alert is shown 12 s after it came. When the phone goes on 15 s after its last message, the guidance must not be
     * over although the drawing is younger: a distance without a state of its own is enough.
     */
    private static void silentAfterAlert(String policy) throws Exception {
        for (int turn = 0; turn < 2; turn++) for (int gap : new int[]{14900, 15100, 17000, 19800, 24000, 28800, 31000, 60000})
            for (int states = 0; states < 2; states++) {
                char arrow = turn == 1 ? 'R' : 'S';
                int metres = turn == 1 ? 682 : 800, type = turn == 1 ? 8 : 2, at = 2010 + gap;
                m = HostGpmModel.start(policy);
                phone(1000, 0, type, ROAD, metres, 99, false, arrow, metres);
                phone(2000, 0, 2, CAMERA, 341, 99, true, arrow, metres);
                quiet(at, 0);
                is(picture('S', 341), "alert after 12 s");
                if (states == 1) phone(at, 0, type, ROAD, metres, 98, false, arrow, metres);
                else phone(at, 0, 0, CAMERA, metres, 98, false, 'S', metres);
                is("true", "" + DanpungNav.snapshot(m, android.os.SystemClock.T).fresh, "guidance goes on");
                // The filter still knows the step.
                phone(at + 1000, 0, type, ROAD, metres, 98, false, arrow, metres);
                phone(at + 2000, 0, 2, CAMERA, 341, 98, true, arrow, metres);
            }
    }

    /**
     * The car stands before a turn, the phone is silent, and the next message is another road. It has a road list, as every
     * recorded road after a turn, and goes out at once however far it is and whatever its time to go.
     */
    private static void roadAfterStop(String policy) throws Exception {
        for (int stop : new int[]{60, 605}) for (int metres : new int[]{400, 900}) for (int seconds : new int[]{58, 98, 130}) {
            m = HostGpmModel.start(policy);
            phone(1000, 0, 8, ROAD, 682, 99, false, 'R', 682);
            quiet(1000 + 1000 * stop, 0);
            phone(1000 + 1000 * stop, 0, 2, NEXT, metres, seconds, false, 'S', metres);
        }
        // A road without a list that corrects its distance after a stop is still the same road: the next alert waits.
        m = HostGpmModel.start(policy);
        phone(500, 20, 2, OTHER, 805, 100, false, 'S', 805);
        phone(1000, 0, 2, OTHER, 800, 99, false, 'S', 800);
        quiet(61000, 0);
        phone(61000, 0, 2, OTHER, 700, 90, false, 'S', 700);
        phone(62000, 0, 2, CAMERA, 745, 90, true, 'S', 700);
    }

    /** The next road can come right after an alert and nearer than the turn before. It has a state of its own: no wait. */
    private static void roadAfterAlert(String policy) throws Exception {
        for (int stop : new int[]{10, 60, 605}) {
            m = HostGpmModel.start(policy);
            android.os.SystemProperties.P.put(DanpungLog.KEY, 0);
            DanpungLog.reset();
            phone(1000, 0, 8, ROAD, 193, 45, false, 'R', 193);
            for (int t = 5; t <= stop; t += 5) phone(1000 + 1000 * t, 0, 0, ROAD, 193, 45, false, 'R', 193);
            int at = 2000 + 1000 * stop;
            phone(at, 4, 0, ROAD, 193, 45, false, 'R', 193);
            phone(at + 1200, 4, 2, CAMERA, 112, 45, true, 'R', 193);
            phone(at + 2100, 4, 2, OTHER, 124, 53, false, 'S', 124);
            phone(at + 3200, 4, 0, OTHER, 122, 53, false, 'S', 122);
        }
    }

    /**
     * The car stands on a road. After an alert the distance of the next road comes under the alert's state and before its
     * own. The next alert waits for it like for any other distance on screen.
     */
    private static void distanceBeforeRoad(String policy) throws Exception {
        for (int stop : new int[]{20, 60, 605}) {
            m = HostGpmModel.start(policy);
            android.os.SystemProperties.P.put(DanpungLog.KEY, 0);
            DanpungLog.reset();
            phone(1000, 0, 2, ROAD, 329, 45, false, 'S', 329);
            for (int t = 5; t <= stop; t += 5) phone(1000 + 1000 * t, 0, 2, ROAD, 329, 45, false, 'S', 329);
            int at = 2000 + 1000 * stop;
            phone(at, 0, 2, CAMERA, 153, 45, true, 'S', 329);
            phone(at + 1000, 0, 0, CAMERA, 203, 84, false, 'S', 203);
            phone(at + 2500, 0, 2, CAMERA, 153, 84, true, 'S', 203);
            phone(at + 3600, 0, 2, CAMERA, 153, 84, true, 'S', 203);
            phone(at + 4600, 0, 2, NEXT, 203, 84, false, 'S', 203);
        }
    }

    /** Goes on for so long and sees that the HUD arrow was sent again at least every 3 s: the car hides an old one. */
    private static void repeated(long until, int symbol, String name) {
        long now = android.os.SystemClock.T - HostGpmModel.START, last = now;
        while (now < until) {
            m.go(now = Math.min(until, now + 100), 0);
            String sent = m.symbols();
            if (sent.length() > 0) {
                is("" + symbol, sent.substring(sent.lastIndexOf(' ') + 1), name + ", HUD arrow");
                last = now;
            }
            if (now - last > 3000) throw new AssertionError(name + ", no HUD arrow for 3 s at " + now + " ms");
        }
        checks++;
    }

    /**
     * A state and its position are one message and get one decision. The 12 s of a wait end once: neither a state that
     * comes just before or after that moment nor its position starts them again, and a state never goes out alone. The
     * HUD arrow goes on in all of this. form: 0 the state comes at the limit and before the timer, 1 a new text 5 ms
     * before it, 2 a new text 5 ms before every second, 3 the first position comes 3 s late, 4 it never comes, 5 only the
     * state of the step on screen comes again, 6 the filter setting changes, 7 the same between state and position,
     * 8 and 9 as 0 and 1 with a new text whose position comes 5 s late.
     */
    private static void halves(String policy) throws Exception {
        for (int form = 0; form < 10; form++) for (int turn = 0; turn < 2; turn++) {
            String name = "form " + form + (turn == 1 ? ", turn" : ", road"), other = CAMERA + " 50";
            char arrow = turn == 1 ? 'R' : 'S';
            int type = turn == 1 ? 8 : 2, symbol = turn == 1 ? 67 : 65, metres = turn == 1 ? 682 : 800;
            byte[] alert = position(341, 99, 90000);
            m = HostGpmModel.start(policy);
            // The road is proved by its time to go.
            phone(100, 5, type, ROAD, metres + 2, 100, false, arrow, metres + 2);
            phone(1000, 0, type, ROAD, metres, 99, false, arrow, metres);
            String step = shown();
            m.symbols();
            m.go(2000, 0);
            state(2, CAMERA, false);
            if (form == 3) m.go(5000, 0);
            else if (form != 4 && form != 7) m.go(2010, 0);
            if (form == 4) {
                repeated(30000, symbol, name);
                is(step, name + ", no position");
                phone(30000, 0, type, ROAD, metres, 99, false, arrow, metres);
                continue;
            }
            if (form == 7) {
                SystemProperties.S.put(DanpungRoutePolicy.KEY, policy.equals(HostRouteFilterTest.P1)
                        ? HostRouteFilterTest.P2 : HostRouteFilterTest.P1);
                DanpungGuide.beat();
                is(step, name + ", state before the change");
                m.go(2010, 0);
            }
            m.position(alert, 341);
            if (form == 7) {
                is(picture('S', 341), name + ", as received");
                repeated(12000, 65, name);
                continue;
            }
            is(step, name + ", first alert");
            if (form == 5) {
                m.go(3000, 0);
                state(type, ROAD, true);
                repeated(12000, symbol, name);
                is(step, name + ", the step's own state");
                if (turn == 0) {
                    // Its distance is an alert's and is dropped after 2 s.
                    m.position(alert, 341);
                    repeated(20000, symbol, name + ", alert");
                    is(step, name + ", alert under it");
                }
                phone(20000, 0, 0, ROAD, metres, 99, false, arrow, metres);
                repeated(26000, symbol, name + ", step again");
                continue;
            }
            if (form == 6) {
                SystemProperties.S.put(DanpungRoutePolicy.KEY, policy.equals(HostRouteFilterTest.P1)
                        ? HostRouteFilterTest.P2 : HostRouteFilterTest.P1);
                m.go(3000, 0);
                state(2, other, false);
                m.go(3010, 0);
                m.position(alert, 341);
                is(picture('S', 341), name + ", as received");
                repeated(12000, 65, name);
                continue;
            }
            for (int i = 3; form == 2 && i < 14; i++) {
                repeated(1000 * i - 5, symbol, name);
                state(2, i % 2 == 0 ? CAMERA : other, false);
                m.go(1000 * i + 15, 0);
                m.position(alert, 341);
                is(step, name + ", waiting");
            }
            // The time counts from the first message that was whole within the time for a pair.
            int limit = form == 3 ? 17000 : 14000;
            repeated(limit - 5, symbol, name);
            is(step, name + ", before the limit");
            if (form == 0 || form == 8) android.os.SystemClock.T = HostGpmModel.START + limit;
            state(2, form == 1 || form > 7 ? other : CAMERA, false);
            if (form > 7) repeated(limit + 5000, symbol, name + ", only a state");
            else m.go(limit + 15, 0);
            if (form != 0 && form != 3) is(step, name + ", half a message");
            m.position(alert, 341);
            is(picture('S', 341), name + ", after the limit");
            repeated(24000, 65, name + ", after the limit");
            // The step comes back, and the next alert waits its own 12 s.
            phone(24000, 0, type, ROAD, metres, 99, false, arrow, metres);
            m.symbols();
            phone(25000, 0, 2, CAMERA, 341, 99, true, arrow, metres);
            repeated(36900, symbol, name + ", next alert");
            is(step, name + ", next alert");
            repeated(38000, 65, name + ", next limit");
            is(picture('S', 341), name + ", next limit");
        }
    }

    /**
     * Made up: the first distance of a road or route is an alert's, and the car stands, so that the time to go tells
     * nothing. More than three alerts never came in a row, so the fourth distance of the step is believed.
     */
    private static void firstAlert(String policy) throws Exception {
        for (int run = 0; run < 8; run++) {
            // The camera is nearer than the step or beyond it, and comes once or twice.
            int camera = (run & 1) == 0 ? 300 : 380, metres = (run & 1) == 0 ? 800 : 64, at = 1000;
            m = HostGpmModel.start(policy);
            if ((run & 2) != 0) {
                phone(1000, 40, 2, ROAD, 25, 2, false, 'S', 25);
                phone(2000, 20, 0, ROAD, 12, 1, false, 'S', 12);
                at = 3000;
            }
            phone(at, 0, 2, CAMERA, camera, 99, false, 'S', camera);
            if ((run & 4) != 0) phone(at += 2000, 0, 0, CAMERA, camera, 99, false, 'S', camera);
            for (int i = 0; i < 3; i++) phone(at += 2000, 0, i == 0 ? 2 : 0, NEXT, metres, 99, true, 'S', camera);
            phone(at += 2000, 0, 0, NEXT, metres, 99, false, 'S', metres);
            // From here on the camera is known, however often the two take turns.
            for (int i = 0; i < 10; i++) {
                phone(at += 1000, 0, 2, CAMERA, camera, 99, true, 'S', metres);
                phone(at += 1000, 0, 2, NEXT, metres, 99, false, 'S', metres);
            }
        }
        // The two take turns from the start, and nothing tells them apart: 12 s, then as received, until the time moves.
        m = HostGpmModel.start(policy);
        phone(1000, 0, 2, CAMERA, 300, 99, false, 'S', 300);
        for (int i = 0; i < 3; i++) {
            phone(3000 + 4000 * i, 0, 2, NEXT, 800, 99, true, 'S', 300);
            phone(5000 + 4000 * i, 0, 2, CAMERA, 300, 99, false, 'S', 300);
        }
        for (int i = 0; i < 5; i++) {
            phone(15000 + 4000 * i, 0, 2, NEXT, 800, 99, true, 'S', 800);
            phone(17000 + 4000 * i, 0, 2, CAMERA, 300, 99, false, 'S', 300);
        }
        phone(35000, 10, 2, NEXT, 795, 97, false, 'S', 795);
        phone(37000, 10, 2, CAMERA, 292, 97, true, 'S', 795);
        // A second camera close to the road and under its state: two distances in turn are not one four times in a row.
        m = HostGpmModel.start(policy);
        phone(1000, 0, 2, CAMERA, 300, 99, false, 'S', 300);
        for (int i = 0; i < 20; i++) {
            int metres = i % 2 == 0 ? 800 : 760;
            phone(2000 + 1000 * i, 0, i % 2 == 0 ? 2 : 0, NEXT, metres, 99, true, 'S', i < 12 ? 300 : metres);
        }
    }

    /**
     * Made up: the road's own distance comes first, then a camera takes turns with it while the car stands or crawls.
     * The time to go tells nothing, but the camera is nearer than the road ends: it waits as long as the road is
     * repeated. A camera beyond the road waits as well once the road is proved. form: 0 guidance starts at the red
     * light, 1 after a turn, 2 under the road's own state, 3 crawling, 4 and 5 beyond the road, which was proved by
     * four distances in a row or by its time to go.
     */
    private static void takingTurns(String policy) throws Exception {
        for (int form = 0; form < 6; form++) {
            m = HostGpmModel.start(policy);
            android.os.SystemProperties.P.put(DanpungLog.KEY, 0);
            DanpungLog.reset();
            int at = 1000, kmh = form == 3 ? 4 : 0, metres = 800;
            if (form > 0 && form < 4) {
                phone(1000, 40, 8, OTHER, 30, 4, false, 'R', 30);
                phone(2000, 30, 0, OTHER, 20, 3, false, 'R', 20);
                phone(3000, 20, 0, OTHER, 13, 2, false, 'R', 13);
                phone(4000, 15, 0, OTHER, 8, 1, false, 'R', 8);
                phone(6500, 12, 2, ROAD, 799, 99, false, 'S', 799);
                phone(at = 7500, 5, 0, ROAD, 798, 99, false, 'S', 798);
                metres = 797;
            } else {
                if (form == 5) phone(100, 30, 2, ROAD, 806, 100, false, 'S', 806);
                for (int i = 0; i < (form == 4 ? 4 : 1); i++) phone(at += 1000, 0, 2, ROAD, 800, 99, false, 'S', 800);
            }
            for (int i = 0; i < 40; i++) {
                int camera = metres + (form < 4 ? -500 : 400);
                int before = form == 0 || form > 3 ? 800 : i == 0 ? 798 : form == 3 ? metres + 2 : metres;
                phone(at += 1000, kmh, form == 2 ? 0 : 2, form == 2 ? ROAD : CAMERA, camera, 99, true, 'S', before);
                phone(at += 1000, kmh, form == 2 ? 0 : 2, ROAD, metres, 99, false, 'S', metres);
                if (form == 3) metres -= 2;
            }
            phone(at + 1000, 25, 2, ROAD, metres - 12, 96, false, 'S', metres - 12);
            if (policy.length() > 0) clean();
        }
    }

    /**
     * The phone sends the road's distance under the camera's state as well, and in a slow car it moves by a metre while
     * the time to go stands. N: the road's state and distance, B: the camera's, r: the road's distance under the camera's
     * state, R and b: the two distances without a state. After a first N each order of two or three of them comes again
     * and again, and the recorded one with one metre less in its first group. The road's distance is always shown at
     * once and never marked, and the camera waits however long it takes. form: 0 one metre less from the fourth
     * message on, 1 crawling.
     */
    private static void underCamera(String policy) throws Exception {
        String all = "NBrRb", orders = "BBRRNBBRNRBBRNRBBRNRBBRNRBBRNRBBRNR";
        for (char a : all.toCharArray()) for (char b : all.toCharArray()) {
            orders += " " + a + b;
            for (char c : all.toCharArray()) orders += " " + a + b + c;
        }
        for (String order : orders.split(" ")) {
            if (!order.matches(".*[Bb].*") || !order.matches(".*[NrR].*")) continue;
            for (int form = 0; form < 2; form++) {
                m = HostGpmModel.start(policy);
                android.os.SystemProperties.P.put(DanpungLog.KEY, 0);
                DanpungLog.reset();
                int metres = 800, visible = 800;
                phone(1000, 0, 2, ROAD, 800, 99, false, 'S', 800);
                for (int i = 0; i < Math.max(20, order.length()); i++) {
                    char c = order.charAt(i % order.length());
                    boolean camera = c == 'B' || c == 'b';
                    if (form == 1 || i == 3) metres--;
                    if (!camera) visible = metres;
                    phone(2000 + 1000 * i, 4 * form, c == 'R' || c == 'b' ? 0 : 2, c == 'N' ? ROAD : CAMERA,
                            camera ? metres - 500 : metres, 99, camera, 'S', visible);
                }
            }
        }
        // A camera whose time to go moves on after three with the old one is no proof: the road comes back at once.
        m = HostGpmModel.start(policy);
        phone(1000, 30, 2, ROAD, 806, 100, false, 'S', 806);
        for (int i = 0; i < 5; i++) phone(2000 + 1000 * i, 0, 2, ROAD, 800, 99, false, 'S', 800);
        for (int i = 0; i < 3; i++) phone(7000 + 1000 * i, 0, 2, CAMERA, 300, 99, true, 'S', 800);
        phone(10000, 0, 2, CAMERA, 300, 98, false, 'S', 300);
        for (int i = 11; i < 40; i += 2) {
            phone(1000 * i, 0, 2, ROAD, 800, 98, false, 'S', 800);
            phone(1000 * i + 1000, 0, 2, CAMERA, 300, 98, true, 'S', 800);
        }
        // The car brakes: it has driven more than its last speed tells.
        m = HostGpmModel.start(policy);
        phone(1000, 12, 2, ROAD, 800, 99, false, 'S', 800);
        phone(2000, 2, 2, CAMERA, 290, 99, true, 'S', 800);
        for (int i = 0; i < 15; i++) {
            phone(4000 + 3000 * i, 2, 0, CAMERA, 788 - i, 99, false, 'S', 788 - i);
            phone(6000 + 3000 * i, 2, 2, CAMERA, 288 - i, 99, true, 'S', 788 - i);
        }
        // How fast it was before tells nothing.
        m = HostGpmModel.start(policy);
        phone(1000, 95, 2, ROAD, 500, 20, false, 'S', 500);
        phone(6000, 0, 2, CAMERA, 400, 20, true, 'S', 500);
        // A queue moves up between two distances of the road. The camera has to wait all the same.
        m = HostGpmModel.start(policy);
        phone(1000, 30, 2, ROAD, 806, 100, false, 'S', 806);
        phone(2000, 0, 2, ROAD, 800, 99, false, 'S', 800);
        phone(4000, 0, 2, CAMERA, 300, 99, true, 'S', 800);
        for (int i = 0; i < 10; i++) {
            phone(7000 + 4000 * i, 0, 2, ROAD, 782, 99, false, 'S', 782);
            phone(9000 + 4000 * i, 0, 2, CAMERA, 282, 99, true, 'S', 782);
        }
        // A camera close to the end of the road stays a camera, however long the last distance of the road is ago.
        m = HostGpmModel.start(policy);
        phone(1000, 20, 2, ROAD, 142, 14, false, 'S', 142);
        phone(2000, 20, 2, CAMERA, 60, 14, true, 'S', 142);
        for (int i = 0, at = 6000; i < 7; at += 1000 * ++i) {
            phone(at, 0, 2, ROAD, 42, 5, false, 'S', 42);
            phone(at + 1000 * i + 500, 0, 2, CAMERA, 25, 5, true, 'S', 42);
        }
        // Crawling through half a minute of silence as well: only 5 s of it count.
        m = HostGpmModel.start(policy);
        phone(1000, 8, 2, ROAD, 300, 60, false, 'S', 300);
        phone(2000, 8, 2, CAMERA, 100, 60, true, 'S', 300);
        phone(3000, 8, 2, ROAD, 300, 60, false, 'S', 300);
        phone(33000, 8, 2, CAMERA, 250, 60, true, 'S', 300);
        // Close to a turn an alert without a road list stays one, however little its distance differs.
        m = HostGpmModel.start(policy);
        phone(1000, 4, 8, ROAD, 60, 10, false, 'R', 60);
        phone(2000, 4, 2, OTHER, 100, 10, true, 'R', 60);
        phone(3000, 4, 0, OTHER, 52, 10, true, 'R', 60);
        // With a road list only the state tells it, once it has carried an alert. Before that it can be the next road.
        m = HostGpmModel.start(policy);
        phone(1000, 4, 8, ROAD, 682, 99, false, 'R', 682);
        phone(2000, 4, 2, CAMERA, 341, 99, true, 'R', 682);
        phone(3000, 4, 0, CAMERA, 640, 99, true, 'R', 682);
        m = HostGpmModel.start(policy);
        phone(1000, 4, 8, ROAD, 60, 10, false, 'R', 60);
        phone(2000, 4, 2, NEXT, 90, 10, false, 'S', 90);
        // Without a road list the turn's own distance comes again and again under the camera's state.
        m = HostGpmModel.start(policy);
        phone(1000, 4, 8, ROAD, 682, 99, false, 'R', 682);
        phone(2000, 4, 2, OTHER, 341, 99, true, 'R', 682);
        for (int i = 3; i < 9; i++) phone(1000 * i, 4, 2, OTHER, 680, 98, false, 'R', 680);
        // From 1 km on the phone sends whole 100 m. A camera one of them nearer is no road.
        m = HostGpmModel.start(policy);
        phone(1000, 0, 2, ROAD, 1200, 99, false, 'S', 1200);
        phone(3000, 0, 2, CAMERA, 1100, 99, true, 'S', 1200);
        // A correction with a new time to go leaves the road proved: a camera beyond it waits as long as the road comes.
        m = HostGpmModel.start(policy);
        phone(1000, 9, 2, ROAD, 806, 100, false, 'S', 806);
        phone(2000, 9, 2, ROAD, 800, 99, false, 'S', 800);
        phone(3000, 9, 2, ROAD, 760, 96, false, 'S', 760);
        for (int i = 4; i < 24; i += 2) {
            phone(1000 * i, 0, 2, CAMERA, 1100, 96, true, 'S', 760);
            phone(1000 * i + 1000, 0, 2, ROAD, 760, 96, false, 'S', 760);
        }
    }

    /**
     * Made up: a new road in a car that stands, crawls or drives, and a camera so near to it that the car could drive the
     * difference in the time between two messages. They come at uneven intervals. The time to go moves only with the road
     * and in a driving car. A speed of -1 is unknown, and the car stands. Messages as in underCamera(), without four of
     * the camera in a row. role: 0 the camera comes first and is nearer. The road's
     * distance can wait, but only until 12 s after its first one, and not at all when the car can drive the difference
     * in a second. 1 the road comes first and the camera is nearer: it is never shown. 2 the road comes first and the
     * camera is beyond it. In 1 and 2 every distance of the road is shown at once, and always with its name.
     */
    private static void closeCamera(String policy) throws Exception {
        for (int role = 0; role < 3; role++) for (int apart : new int[]{45, 50, 80, 150, 180}) {
            for (int[] gaps : new int[][]{{1, 2}, {1, 3, 2}, {3, 1, 1}}) {
                for (String order : "BN BrN BBNN BRNRB BBbNNN".split(" ")) {
                    for (int kmh : new int[]{-1, 0, 6, 20}) closeCamera(policy, role, apart, gaps, order, kmh);
                }
            }
        }
    }

    private static void closeCamera(String policy, int role, int apart, int[] gaps, String order, int kmh) throws Exception {
        String name = role + " " + apart + " m " + java.util.Arrays.toString(gaps) + " " + order + " " + kmh + " km/h ";
        m = HostGpmModel.start(policy);
        android.os.SystemProperties.P.put(DanpungLog.KEY, 0);
        DanpungLog.reset();
        boolean filter = DanpungRoutePolicy.current().paired;
        long at = 1000, road = 0;
        int seconds = 99;
        for (int i = 0; at < 30000; at += 1000 * gaps[i++ % gaps.length]) {
            // Those from the camera first start with the camera, the others with the road.
            char c = role == 0 ? order.charAt(i % order.length()) : i == 0 ? 'N' : order.charAt((i - 1) % order.length());
            boolean camera = c == 'B' || c == 'b';
            int driven = (int) (Math.max(0, kmh) * (at - 1000) / 3600), near = (apart < 100 ? 300 : 1200) - driven;
            int metres = camera == (role < 2) ? near : near + apart;
            if (kmh > 10 && !camera) seconds = 99 - driven / 8;
            m.go(at, kmh);
            if (c == 'N') state(2, ROAD, true);
            if (c == 'B' || c == 'r') state(2, CAMERA, true);
            m.position(position(metres, seconds, 90000), metres);
            int visible = (int) m.mClusterService.tbt.get(m.mClusterService.tbt.size() - 1)[3];
            if (!camera && road == 0) road = at;
            if (filter && camera ? role == 1 && visible == metres : visible != metres
                    && (!filter || role > 0 || apart == 45 || at - road >= 12000)) {
                throw new AssertionError(name + at + " ms, " + (camera ? "camera" : "road") + " at " + metres
                        + " m, on screen " + visible + " m, first road distance at " + road + " ms");
            }
            if (c == 'N' && visible == metres) is(ROAD, word(), name + at + " ms, road name");
            checks++;
        }
    }

    /**
     * Made up: the time to go has moved with the road, then the car brakes to a red light, and a camera lies 11 to 20 m
     * beyond the road's point. Its first distance is near enough to be shown. It must not take the place of the road: every
     * further distance of the road is shown at once and unmarked, with the road's name when it comes with its own state.
     * The camera itself can still be shown. order: messages after the car has stopped, as in underCamera().
     */
    private static void cameraBehind(String policy) throws Exception {
        for (int beyond : new int[]{11, 14, 20}) for (String order : "N NB BNR BBN".split(" ")) {
            m = HostGpmModel.start(policy);
            phone(1000, 40, 2, ROAD, 100, 20, false, 'S', 100);
            phone(2000, 33, 0, ROAD, 90, 18, false, 'S', 90);
            phone(3000, 25, 0, ROAD, 82, 16, false, 'S', 82);
            phone(4000, 18, 0, ROAD, 76, 15, false, 'S', 76);
            int at = beyond == 20 ? 7000 : 5000, first = (beyond == 20 ? 72 : 74) + beyond;
            phone(at, 8, 2, CAMERA, first, 15, false, 'S', first);
            for (int i = 0; i < 40; i++) {
                char c = order.charAt(i % order.length());
                at += 1000;
                if (c == 'B') {
                    m.go(at, 0);
                    state(2, CAMERA, true);
                    m.position(position(72 + beyond, 15, 90000), 72 + beyond);
                    continue;
                }
                phone(at, 0, c == 'N' ? 2 : 0, ROAD, 72, 15, false, 'S', 72);
                if (c == 'N') is(ROAD, word(), beyond + " m beyond, " + order + ", " + at + " ms, road name");
            }
        }
        // The camera is there from the road's second message on, and the last metres before the stop prove nothing.
        m = HostGpmModel.start(policy);
        int[][] road = {{20,51,10}, {20,39,7}, {20,28,5}, {20,17,3}, {6,10,2}};
        int[] camera = {56, 45, 34, 24, 21};
        for (int i = 0; i < 25; i++) {
            int[] now = road[Math.min(i, 4)];
            int at = 1000 + 2000 * i, kmh = i > 4 ? 0 : now[0];
            phone(at, kmh, 2, ROAD, now[1], now[2], false, 'S', now[1]);
            is(ROAD, word(), at + " ms, road name");
            m.go(at + 1000, i < 3 ? 20 : i == 3 ? 13 : 0);
            state(2, CAMERA, true);
            m.position(position(camera[Math.min(i, 4)], now[2], 90000), camera[Math.min(i, 4)]);
        }
        // A road after a turn, or one with a new time to go, does take the place of the step: a camera is compared with it,
        // and a correction under its own state goes out.
        m = HostGpmModel.start(policy);
        phone(1000, 4, 8, ROAD, 60, 10, false, 'R', 60);
        phone(2000, 4, 2, NEXT, 90, 10, false, 'S', 90);
        phone(3000, 4, 2, CAMERA, 60, 10, true, 'S', 90);
        m = HostGpmModel.start(policy);
        phone(1000, 5, 2, ROAD, 300, 60, false, 'S', 300);
        phone(2000, 5, 0, ROAD, 298, 59, false, 'S', 298);
        phone(3000, 5, 2, NEXT, 296, 58, false, 'S', 296);
        phone(4000, 5, 0, NEXT, 270, 58, false, 'S', 270);
    }

    /**
     * No camera: from 1 km on the phone counts 100 m, and the road's text can change with such a step while the time to
     * go stands still. Test a single step followed by a stop and a sequence of steps every two seconds.
     */
    private static void rounding(String policy) throws Exception {
        m = HostGpmModel.start(policy);
        phone(1000, 25, 2, ROAD, 1500, 171, false, 'S', 1500);
        phone(2000, 25, 0, ROAD, 1400, 170, false, 'S', 1400);
        phone(3000, 22, 0, ROAD, 1400, 169, false, 'S', 1400);
        phone(4000, 14, 2, NEXT, 1300, 169, false, 'S', 1300);
        for (int i = 5; i < 18; i++) phone(1000 * i, i == 5 ? 5 : 0, 0, NEXT, 1300, 169, false, 'S', 1300);
        m = HostGpmModel.start(policy);
        for (int i = 0; i < 20; i++) {
            int metres = 2000 - 100 * ((i + 1) / 5);
            phone(1000 + 1000 * i, 20, i % 2 == 0 ? 2 : 0, i % 4 < 2 ? ROAD : NEXT, metres, 300 - (i + 1) / 2, false, 'S', metres);
        }
        // A farther distance is no such step, nor is one between two whole 100 m.
        for (int[] camera : new int[][]{{1200, 1300}, {1250, 1150}}) {
            m = HostGpmModel.start(policy);
            phone(1000, 10, 2, ROAD, camera[0], 100, false, 'S', camera[0]);
            phone(2000, 10, 0, ROAD, camera[0], 99, false, 'S', camera[0]);
            phone(3000, 10, 2, CAMERA, camera[1], 99, true, 'S', camera[0]);
        }
    }

    /**
     * Made up: a camera beyond the road once or every fourth time, a nearer one in turn with the road. The farther one
     * can be the end of the road and is shown 12 s after its first distance. The nearer one has nothing of that limit.
     */
    private static void twoCameras(String policy) throws Exception {
        for (int again = 0; again < 2; again++) {
            m = HostGpmModel.start(policy);
            for (int i = 0; i < 30; i++) {
                boolean road = i % 2 == 0, far = i == 1 || again == 1 && i % 4 == 1;
                phone(1000 + 1000 * i, 0, 2, road ? ROAD : far ? MOBILE : CAMERA, road ? 800 : far ? 1300 : 300, 99,
                        !road, 'S', far && i > 12 ? 1300 : 800);
            }
        }
    }

    /**
     * Every order of nine distances, a farther and a nearer one with the same time to go, 2 s apart in a standing car.
     * The first one is the step's until the other one comes four times in a row. The nearer one waits as long as the
     * farther one is repeated, the farther one 12 s, or for good once the nearer one has come four times in a row.
     */
    private static void everyOrder(String policy) throws Exception {
        for (int order = 0; order < 512; order++) {
            m = HostGpmModel.start(policy);
            android.os.SystemProperties.P.put(DanpungLog.KEY, 0);
            DanpungLog.reset();
            boolean step = (order & 1) == 0, last = step, proved = false;
            int row = 0;
            long since = 0;
            for (int i = 0; i < 9; i++) {
                boolean far = (order >> i & 1) == 0;
                long at = 1000 + 2000 * i;
                row = far == last ? row + 1 : 1;
                last = far;
                if (row == 4 && !proved) {
                    step = far;
                    proved = true;
                }
                if (far != step && since == 0) since = at;
                boolean late = far != step && at - since >= 12000;
                phone(at, 0, 2, far ? ROAD : CAMERA, far ? 800 : 300, 99, far != step, 'S', (late ? far : step) ? 800 : 300);
                if (far == step && (far || proved)) since = 0;
            }
        }
    }

    /**
     * Made up: after a red light with a camera the next road is nearer than the last one, by much or by little, and keeps
     * its time to go. The old distance does not come any more, so the new one is shown with its fourth message, or 12 s
     * after the first one if the last road was proved.
     */
    private static void nearerRoad(String policy) throws Exception {
        for (int proved = 0; proved < 2; proved++) for (int metres : new int[]{120, 750}) {
            m = HostGpmModel.start(policy);
            if (proved == 1) phone(100, 30, 2, ROAD, 806, 100, false, 'S', 806);
            phone(1000, 0, 2, ROAD, 800, 99, false, 'S', 800);
            for (int i = 0; i < 10; i++) {
                phone(2000 + 2000 * i, 0, 2, CAMERA, 300, 99, true, 'S', 800);
                phone(3000 + 2000 * i, 0, 2, ROAD, 800, 99, false, 'S', 800);
            }
            for (int i = 0; i < 8; i++) {
                boolean old = i < (proved == 1 ? 6 : 3);
                phone(23000 + 2000 * i, 0, i == 0 ? 2 : 0, NEXT, metres, 99, old || proved == 1, 'S', old ? 800 : metres);
            }
        }
    }

    /**
     * Made up: the last distance before the alert got lost, so its time to go is newer and it goes out. The step comes
     * back with that time at once, and the next alert is held again.
     */
    private static void newerTime(String policy) throws Exception {
        m = HostGpmModel.start(policy);
        phone(1000, 45, 2, ROAD, 254, 19, false, 'S', 254);
        phone(2500, 45, 2, CAMERA, 396, 19, true, 'S', 254);
        phone(3500, 45, 2, ROAD, 223, 17, false, 'S', 223);
        phone(5700, 45, 2, ROAD, 195, 14, false, 'S', 195);
        phone(8200, 6, 2, CAMERA, 342, 13, false, 'S', 342);
        phone(9200, 6, 2, ROAD, 180, 13, false, 'S', 180);
        // The road's distance under the camera's state keeps the road's name.
        phone(10200, 6, 2, CAMERA, 178, 13, false, 'S', 178);
        if (DanpungRoutePolicy.current().paired) is(ROAD, word(), "road name");
        phone(11200, 6, 2, CAMERA, 337, 13, true, 'S', 178);
        phone(13200, 6, 2, ROAD, 174, 13, false, 'S', 174);
    }

    /**
     * Made up: the first alert comes 6 s after the last distance, and nothing else follows. At 15 s the heartbeat clears
     * the guidance of a moving car, so the alerts go out before that.
     */
    private static void onlyAlerts(String policy) throws Exception {
        for (int turn = 0; turn < 2; turn++) {
            int metres = turn == 1 ? 22 : 1500;
            char arrow = turn == 1 ? 'R' : 'S';
            m = HostGpmModel.start(policy);
            // An own preset without gap.increase shows the farther alerts at once.
            if (turn == 1 && DanpungRoutePolicy.current().paired && !DanpungRoutePolicy.current().confirm) continue;
            phone(500, 95, turn == 1 ? 8 : 2, ROAD, metres + 13, 61, false, arrow, metres + 13);
            phone(1000, 95, 0, ROAD, metres, 60, false, arrow, metres);
            for (int at = 2000; at < 24000; at += 1000) {
                m.go(at, 95);
                if (at % 5000 == 2000) DanpungGuide.beat();
                if (at < 7000) continue;
                int camera = 900 - 26 * (at - 7000) / 1000;
                boolean held = at < 13000;
                // Slowing down does not bring the wait back.
                phone(at, at < 20000 ? 95 : 5, at == 7000 ? 2 : 0, OTHER, camera, 60, true, held ? arrow : 'S', held ? metres : camera);
            }
            phone(24000, 95, 2, NEXT, 1000, 40, false, 'S', 1000);
        }
    }

    private static void alertBounds(String policy) throws Exception {
        for (int turn = 0; turn < 2; turn++) {
            String text = turn == 1 ? OTHER : CAMERA;
            char arrow = turn == 1 ? 'R' : 'S';
            int metres = turn == 1 ? 682 : 12000;
            m = HostGpmModel.start(policy);
            phone(100, 30, turn == 1 ? 8 : 2, ROAD, metres, 99, false, arrow, metres);
            for (int i = 0; i < 12; i++) phone(1000 + 1000 * i, 30, 2, text, 341 - 8 * i, 99, true, arrow, metres);
            // The phone sends nothing else: the wait ends 12 s after the first alert, as for every name change.
            phone(13020, 30, 2, text, 245, 99, true, 'S', 245);
            // It got on screen once and must not hold back the real distance.
            if (turn == 1) phone(14000, 30, 8, ROAD, 580, 84, false, 'R', 580);
            else phone(14000, 30, 0, text, 12000, 84, false, 'S', 12000);
        }
        // Under the state on screen an alert is dropped after 2 s, whatever follows.
        m = HostGpmModel.start(policy);
        phone(100, 95, 2, ROAD, 12000, 452, false, 'S', 12000);
        phone(1000, 95, 0, ROAD, 1100, 452, true, 'S', 12000);
        m.go(5000, 95);
        is(picture('S', 12000), "dropped, not shown");
        phone(6000, 95, 0, ROAD, 960, 452, true, 'S', 12000);
        phone(7000, 95, 0, ROAD, 12000, 446, false, 'S', 12000);
        // The distance before an alert got lost: nothing tells the alert, but the next real distance comes at once.
        m = HostGpmModel.start(policy);
        phone(100, 95, 2, ROAD, 12000, 452, false, 'S', 12000);
        m.go(2000, 95);
        state(2, CAMERA, true);
        m.position(position(997, 449, 90000), 997);
        is(picture('S', 997), "the time to go moved");
        phone(2700, 95, 0, CAMERA, 12000, 446, false, 'S', 12000);
        // The same after a main without a receipt. The alerts behind the next real distance are held again.
        m = HostGpmModel.start(policy);
        phone(100, 95, 2, ROAD, 12000, 452, false, 'S', 12000);
        m.refuse = true;
        m.go(1000, 95);
        m.position(position(11000, 449, 90000), 11000);
        m.refuse = false;
        phone(1700, 95, 2, CAMERA, 997, 449, false, 'S', 997);
        phone(2400, 95, 0, CAMERA, 11000, 446, false, 'S', 11000);
        phone(3700, 95, 2, CAMERA, 936, 446, true, 'S', 11000);
        phone(4400, 95, 0, CAMERA, 11000, 443, false, 'S', 11000);
        // Without a time to go nothing marks an alert. The rules for turns stay.
        m = HostGpmModel.start(policy);
        phone(100, 95, 2, ROAD, 12000, -1, false, 'S', 12000);
        phone(1000, 95, 2, CAMERA, 997, -1, false, 'S', 997);
        m = HostGpmModel.start(policy);
        phone(100, 89, 8, ROAD, 682, -1, false, 'R', 682);
        phone(1000, 89, 2, OTHER, 341, -1, false, 'R', 682);
        phone(2000, 89, 0, OTHER, 633, -1, false, 'R', 682);
        phone(3000, 89, 8, ROAD, 610, -1, false, 'R', 610);
        // A new route forgets the old distance.
        m = HostGpmModel.start(policy);
        phone(100, 95, 2, ROAD, 12000, 452, false, 'S', 12000);
        DanpungNavBridge.navStatus(2);
        DanpungNavBridge.navStatus(1);
        phone(1000, 95, 2, ROAD, 997, 452, false, 'S', 997);
    }

    /** A cancelled or unrelated wait must not grant the next alert a free pass. */
    private static void separateAlerts(String policy) throws Exception {
        for (boolean change : new boolean[]{false, true}) {
            m = HostGpmModel.start(change ? "" : policy);
            phone(1000, 0, 8, ROAD, 682, 99, false, 'R', 682);
            if (change) {
                SystemProperties.S.put(DanpungRoutePolicy.KEY, policy);
            } else {
                phone(2000, 0, 2, OTHER, 341, 99, true, 'R', 682);
                m.go(4000, 0);
                state(8, ROAD);
            }
            long next = change ? 3000 : 15000;
            int alert = change ? 341 : 280;
            phone(next, 0, 2, OTHER, alert, 99, true, 'R', 682);
            m.go(next + 11999, 0);
            is(picture('R', 682), "new wait before deadline");
            m.go(next + 12000, 0);
            is(picture('S', alert), "new wait expires exactly once");
        }
        // An alert sent at its deadline has no authority to restart the car's clock.
        m = HostGpmModel.start(policy);
        phone(1000, 0, 8, ROAD, 682, 99, false, 'R', 682);
        for (int s = 5; s <= 65; s += 5) {
            m.go(1000 + s * 1000, 0);
            DanpungGuide.beat();
            if (s == 50) phone(51000, 0, 2, OTHER, 341, 99, true, 'R', 682);
        }
        is(picture('S', 341), "first alert expired");
        m.go(67000, 0);
        state(2, CAMERA, false);
        m.go(67010, 0);
        m.position(position(200, 98, 90000), 200);
        is(picture('S', 200), "second alert after the hold");
        is("true", "" + foreign(), "time standing still belongs to the original turn");
    }

    private static void noPosition(String policy) throws Exception {
        // A queued drawing of the old turn is not a receipt for the unpaired
        // state. Its late position still has to wait for its own deadline.
        for (int callback = 0; callback < 3; callback++) {
            m = HostGpmModel.start(policy);
            m.go(1000, 0);
            m.state(NavigationMessageTest.state(step(8, ROAD), step(25, NEXT)), ROAD, 2, 4);
            m.go(1010, 0);
            m.position(position(682, 99, 90000), 682);
            int next = m.lists.get(m.lists.size() - 1)[3] & 255;
            if (next == 0) throw new AssertionError("missing upcoming fork");
            m.go(2000, 0);
            state(2, OTHER);
            int late = 2000 + DanpungRoutePolicy.current().pairMs;
            m.go(late + 200, 0);
            if (callback == 0) m.draw();
            if (callback == 1) m.turn();
            if (callback == 2) m.onNextTurnDistance(682, 682, 1);
            is("" + next, "" + (m.lists.get(m.lists.size() - 1)[3] & 255), "redraw preserves fork");
            m.go(late + 510, 0);
            m.position(position(341, 99, 90000), 341);
            is(picture('R', 682), "redraw during a split alert " + callback);
            m.go(late + 12509, 0);
            is(picture('R', 682), "wait from the late position");
            m.go(late + 12510, 0);
            is(picture('S', 341), "one completed wait");
        }
        for (boolean refresh : new boolean[]{false, true}) {
            m = HostGpmModel.start(policy);
            m.go(1000, 18);
            state(8, ROAD);
            m.go(1010, 18);
            m.position(position(40, 8, 80), 40);
            m.go(2000, 18);
            state(2, OTHER);
            if (refresh) {
                m.go(2010, 18);
                m.position(position(30, 8, 80), 30);
                m.go(13000, 18);
                state(2, CAMERA, false);
            }
            m.go(refresh ? 16000 : 5000, 18);
            is("false", "" + route(m).pending(), "no pending wait without a timer");
            is("true", "" + DanpungNavBridge.allowMain(m), "confirmed main can draw");
            m.draw();
            is("40", "" + route(m).filter.distance(), "redraw retains approach distance");
            is(picture('R', 40), "never send a state alone");
        }
    }

    private static void alertTimeout(String policy) throws Exception {
        for (boolean detached : new boolean[]{false, true}) {
            m = HostGpmModel.start(policy);
            phone(1000, 0, 8, ROAD, 682, 99, false, 'R', 682);
            phone(2000, 0, 2, OTHER, 341, 99, true, 'R', 682);
            if (detached) {
                m.go(13000, 0);
                state(2, CAMERA, false);
            } else m.queued = true;
            m.go(14000, 0);
            m.go(detached ? 16000 : 14008, 0);
            state(2, NEXT, false);
            m.go(detached ? 16015 : 14023, 0);
            m.position(position(334, 99, 90000), 334);
            m.queued = false;
            m.draw();
            is(picture('S', 334), "released sequence, new text and position");
            m.go(17000, 0);
            m.position(position(327, 99, 90000), 327);
            is(picture('S', 327), "no second freeze, detached=" + detached);
        }

        m = HostGpmModel.start(policy);
        phone(1000, 49, 8, ROAD, 560, 39, false, 'R', 560);
        phone(2500, 49, 2, OTHER, 28, 37, true, 'R', 560);
        m.go(4000, 49);
        state(8, ROAD);
        m.go(8000, 49);
        state(2, CAMERA, true);
        for (int i = 0; i < 4; i++) {
            m.go(8013 + 1000 * i, 49);
            if (i == 2) state(2, CAMERA, true);
            int d = 254 - (int)(i * 49 / 3.6);
            m.position(position(d, 32 - i, 90000), d);
            is(picture('R', 560), "a state alone retains the camera ETA");
        }
    }

    private static void refusedPreviousDraw(String policy) throws Exception {
        m = HostGpmModel.start(policy);
        phone(1000, 30, 8, ROAD, 1200, 90, false, 'R', 1200);
        phone(3000, 30, 2, OTHER, 320, 90, true, 'R', 1200);
        m.go(5000, 30);
        state(8, ROAD);
        m.queued = true;
        m.go(5013, 30);
        m.position(position(1167, 86, 90000), 1167);
        m.go(5015, 30);
        state(2, OTHER, false);
        m.queued = false;
        m.refuse = true;
        m.draw();
        m.refuse = false;
        m.go(5028, 30);
        m.position(position(303, 86, 90000), 303);
        is(picture('S', 303), "refusal belongs to the earlier queued main");
    }

    private static void cancelledAlert(String policy, boolean turn) throws Exception {
        m = HostGpmModel.start(policy);
        int type = turn ? 8 : 2, distance = turn ? 682 : 800;
        char arrow = turn ? 'R' : 'S';
        phone(1000, 0, type, ROAD, distance, 99, false, arrow, distance);
        phone(2000, 0, 2, OTHER, turn ? 341 : 500, 99, true, arrow, distance);
        if (turn) {
            m.go(13000, 0);
            state(2, CAMERA, false);
        }
        m.go(turn ? 14500 : 4000, 0);
        state(type, ROAD, true);
        int start = turn ? 16000 : 15000, near = turn ? 650 : 280;
        m.go(start, 0);
        state(2, NEXT, false);
        m.go(start + 10, 0);
        m.position(position(near, 99, 90000), near);
        is(picture(arrow, distance), "second camera has its own wait");
        is("3", "" + route(m).filter.waiting, "camera pair");
        m.go(start + 11999, 0);
        is(picture(arrow, distance), "second camera wait not shortened");
        m.go(start + 12000, 0);
        is(picture('S', near), "second camera wait not extended");
    }

    private static void latePreset(String policy) throws Exception {
        for (int at : new int[]{3600, 4700}) {
            m = HostGpmModel.start(policy);
            phone(1000, 0, 8, ROAD, 682, 99, false, 'R', 682);
            m.go(2000, 0);
            state(2, OTHER);
            m.go(at, 0);
            SystemProperties.S.put(DanpungRoutePolicy.KEY, policy.equals(HostRouteFilterTest.P1)
                    ? HostRouteFilterTest.P2 : HostRouteFilterTest.P1);
            m.go(at + 500, 0);
            m.position(position(341, 99, 90000), 341);
            is(picture('R', 682), "late alert after a preset switch");
            is("3", "" + route(m).filter.waiting, "evaluate late position with new preset");
        }
    }

    private static void queuedTurn(String policy) throws Exception {
        for (int eta : new int[]{25, 80}) {
            m = HostGpmModel.start(policy);
            m.go(1000, 36);
            state(2, ROAD, true);
            m.go(1010, 36);
            m.position(position(800, 80, 5000), 800);
            m.queued = true;
            m.go(2000, 36);
            state(8, NEXT);
            m.position(position(250, 25, 5000), 250);
            m.go(2005, 36);
            long expectedDeadline = DanpungGuide.now() + 12000L;
            state(2, OTHER, false);
            m.position(position(235, eta, 5000), 235);
            m.go(2010, 36);
            m.queued = false;
            m.turn();
            is(picture('R', 250), "camera carrying either ETA behind queued turn");
            m.go(2210, 36);
            m.position(position(233, eta, 5000), 233);
            m.go(11000, 36);
            is(picture('R', 250), "camera repeat after main receipt");
            is("" + expectedDeadline, "" + route(m).filter.deadline, "preserve original deadline");
            m.go(14005, 36);
            is("false", "" + route(m).pending(), "no renewed hold on expiry");
        }
        for (int gap : new int[]{0, 5, 100}) for (int order = 0; order < 3; ++order) {
            m = HostGpmModel.start(policy);
            m.go(1000, 36);
            state(2, ROAD, true);
            m.go(1010, 36);
            m.position(position(800, 80, 5000), 800);
            m.symbols();
            m.queued = true;
            m.go(2000, 36);
            if (order == 0) state(8, NEXT);
            else {
                m.ahead = 67;
                m.state(NavigationMessageTest.state(step(8, NEXT), step(25, ROAD)), NEXT, 2, 4);
            }
            m.position(position(250, 25, 4450), 250);
            m.go(2000 + gap, 36);
            state(2, OTHER, false);
            m.position(position(200, 80, 4450), 200);
            m.go(2010 + gap, 36);
            m.queued = false;
            if (order == 2) m.draw();
            m.turn();
            is(picture('R', 250), "accepted step before held camera");
            is(NEXT, m.names.get(m.names.size() - 1), "name and arrow agree");
            is("250", "" + route(m).filter.distance(), "receipt for previous accepted position");
            is("true", "" + route(m).pending(), "later alert remains held");
            m.go(2100 + gap, 36);
            m.draw();
            is(picture('R', 250), "redraw cannot release the camera");
            if (order != 0) is(policy.equals(HostRouteFilterTest.P1) ? "71" : "174",
                    "" + (m.lists.get(m.lists.size() - 1)[3] & 255), "upcoming fork belongs to accepted step");
        }
    }

    private static void repeatedState(String policy) throws Exception {
        m = HostGpmModel.start(policy);
        phone(1000, 0, 8, ROAD, 682, 99, false, 'R', 682);
        int ticks = 0;
        for (int time = 2000; time < 10000; time += 250) {
            m.go(time, 0);
            if (time % 2000 == 0) state(2, OTHER, false);
            if (route(m).pending()) ticks++;
        }
        is("" + (DanpungRoutePolicy.current().pairMs / 250), "" + ticks, "only one pairing window");
        is(picture('R', 682), "repeated states have no distance");
        m.go(10000, 0);
        m.position(position(341, 99, 90000), 341);
        is(picture('R', 682), "still filter the late position");
    }

    /** Keep the old object reachable. GC timing must not decide whether the next GPM can start. */
    private static void reconnectAfterCarPlay(String policy, boolean legacy, int pause) throws Exception {
        start(policy, 40, 400, 6000);
        for (int i = 1; i <= 4; ++i) send(i * 1000, 40, 8, ROAD, 400 - 10 * i, 6000);
        String peer = "1;2;777;" + ((1L << 32) + 7) + ";";
        SystemProperties.S.put("sys.danpung.main", peer + android.os.SystemClock.T + ";1");
        m.go(4310, 40);
        HostGpmModel old = m;
        if (DanpungNavBridge.stopped(old, 1)) old.end();
        DanpungNavBridge.destroying(old);
        old.mClusterService = null;
        m = new HostGpmModel();
        m.go(9310, 40);
        SystemProperties.S.put("sys.danpung.main", peer + android.os.SystemClock.T + ";0");
        m.go(9310 + pause, 40);
        DanpungNavBridge.navStart();
        if (DanpungNavBridge.stopped(m, 0)) throw new AssertionError("no live route yet");
        DanpungNavBridge.navStatus(1);
        m.mClusterService.tbt.clear();
        for (int i = 0; i < 6; i++) {
            // A duplicate destroy on the old instance cannot clear the new owner.
            if (i == 2) DanpungNavBridge.destroying(old);
            int at = 9500 + pause + i * 1000, d = 600 - i * 10;
            if (legacy) {
                m.go(at, 40);
                m.onNextTurn(OTHER, 1, 4, -1, -1);
                m.onNextTurnDistance(d, d, 1);
            } else send(at, 40, 7, OTHER, d, 6000);
        }
        int mains = 0;
        for (float[] f : m.mClusterService.tbt) if (f[0] != 0) ++mains;
        if (mains < 6 || DanpungNavBridge.retired(m)) {
            throw new AssertionError("AA reconnect " + policy + "/" + legacy + "/" + pause + " mains=" + mains);
        }
        checks++;
    }

    public static void main(String[] args) throws Exception {
        for (String policy : new String[]{"", HostRouteFilterTest.P1, HostRouteFilterTest.P2})
            for (boolean legacy : new boolean[]{false, true})
                for (int pause : new int[]{0, 2000, 60000})
                    reconnectAfterCarPlay(policy, legacy, pause);

        for (String policy : new String[]{HostRouteFilterTest.P1, HostRouteFilterTest.P2}) {
            alertTimeout(policy);
            refusedPreviousDraw(policy);
            cancelledAlert(policy, false);
            cancelledAlert(policy, true);
            latePreset(policy);
            queuedTurn(policy);
            repeatedState(policy);
            separateAlerts(policy);
            noPosition(policy);
            drive(policy);
            otherSteps(policy);
            bounds(policy);
            holds(policy);
            repeats(policy);
            endings(policy);
            alertBounds(policy);
            newTimeWithAlert(policy);
            newTimeUnderAlert(policy);
            silentDrive(policy);
            roadAfterStop(policy);
            roadAfterAlert(policy);
            distanceBeforeRoad(policy);
            halves(policy);
        }
        // Without a filter everything stays as received, and the alerts are still marked.
        for (String policy : new String[]{HostRouteFilterTest.P1, HostRouteFilterTest.P2, ""}) {
            motorway(policy);
            turnAlerts(policy);
            realSteps(policy);
            kilometres(policy);
            earlyDistance(policy);
            alertsBehind(policy);
            oldTime(policy);
            standing(policy);
            redLight(policy);
            nextUnderAlert(policy);
            silentAfterAlert(policy);
            firstAlertNewTime(policy);
            firstAlert(policy);
            takingTurns(policy);
            underCamera(policy);
            closeCamera(policy);
            cameraBehind(policy);
            rounding(policy);
            twoCameras(policy);
            everyOrder(policy);
            nearerRoad(policy);
            newerTime(policy);
            onlyAlerts(policy);
        }
        // Own presets. Without name_change every alert is shown, without gap.increase the nearer ones still wait.
        for (String policy : new String[]{"1.0000000000000003.0,8,40,1000,100,1500,12000,1,30,1,-120,80,0",
                "1.0000000000000004.1,8,40,1000,100,1500,12000,1,30,0,-120,80,0"}) {
            motorway(policy);
            standing(policy);
            redLight(policy);
            firstAlertNewTime(policy);
            onlyAlerts(policy);
        }
        // Without gap holding a silent phone's turn ends sooner, but the filter still knows how long the car stood.
        newTimeWithAlert(HostRouteFilterTest.P2.replace(",12000,1,30,", ",12000,0,30,"));
        RuntimeFixture.resetSpeed();
        System.out.println("HostSameTurnTest checks=" + checks);
    }
}
