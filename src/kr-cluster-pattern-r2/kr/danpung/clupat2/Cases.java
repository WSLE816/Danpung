package kr.danpung.clupat2;

import java.util.ArrayList;
import java.util.List;

final class Cases {
    static final int TYPE = 13;
    static final float DIRECTION = 90f;
    static final int FIXED_DISTANCE = 30;
    static final int FIXED_BAR = 30;
    static final int[] DISTANCES = {457, 400, 300, 200, 150, 100, 50, 30, 20};
    static final int[] BARS = {0, 10, 20, 30, 40, 50, 60, 70, 80, 90, 100};
    /** h: wire 1..9 upward, then 0 and 10 each against its neighbour. */
    static final int[] WIRE_BARS = {10, 20, 30, 40, 50, 60, 70, 80, 90, 0, 10, 0, 10, 100, 90, 100, 90};
    static final int[] SIDES = {0, 0xFFFF, 0, 0xFFFF};
    /** 전체 패턴은 CluDataNew_14 항목을 마지막으로 실행한다. */
    static final String ORDER = "abcdfghijkle";
     
    static final int[] TRAP_BARS = {90, 70, 50, 30, 10, 0, 100};
     
    static final int[] TRAP_IDLE = {0, 0, 3, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1, 9, 0, 0, 0, 1, 0};
     
    static final int[] LANE_COUNTS = {8, 9, 10, 12, 16};
    static final int FAR_TYPE = 0x43;
    static final int FAR_DISTANCE = 300;
     
    static final int[][] SLOT = {{1, 1}, {1, 0}, {0, 1}, {3, 0}};
     
    static final int[][] PAIR = {{0x5, 0x0e, 0x0a}, {0xe, 0x0e, 0x0a}, {0xb, 0x0e, 0x0a}, {0x5, 0x05, 0x07},
        {0x6, 0x10, 0x12}, {0xb, 0x10, 0x12}, {0x6, 0x01, 0x03}, {0x9, 0x09, 0x0c}, {0xe, 0x09, 0x0c}, {0x5, 0x09, 0x0d}};

    private Cases() {
    }

    static Main.Call tbt(int side, int distance, int bar) {
        return new Main.Call(Main.TBT, null, new int[] {TYPE, side, 0, 0, 0, bar, 0}, DIRECTION, (float) distance);
    }

    static Main.Call tbt(int distance, int bar) {
        return tbt(0, distance, bar);
    }

    static Main.Call remain(int distance, int unit, int decimal, int tg) {
        return new Main.Call(Main.REMAIN, null, new int[] {distance, unit, decimal, tg}, 0f, 0f);
    }

    static Main.Call cluNew(int display, int direction, int direction1, int lane, int color) {
        return new Main.Call(Main.CLUNEW, null, new int[] {display, direction, direction1, lane, color}, 0f, 0f);
    }

    static Main.Call sub(int u1, int f1, int i1, int u2, int f2, int i2) {
        return new Main.Call(Main.SUB2C, null, new int[] {u1, f1, i1, u2, f2, i2, 0, 0, 0}, 0f, 0f);
    }

    /** Stock navigation's own "invalid" RemainDis. */
    static Main.Call remainOff() {
        return remain(0xFFFF, 15, 15, 0);
    }

    /** A stock-layout lane frame: n lanes, colour byte [3+k], first arrow [19+3k], the other two arrows 0. */
    static Main.Call laneFrame(int[] colors, int[] arrows) {
        byte[] frame = new byte[81];
        frame[0] = (byte) 0xf1;
        frame[1] = (byte) colors.length;
        for (int k = 0; k < colors.length; k++) {
            frame[3 + k] = (byte) colors[k];
            frame[19 + 3 * k] = (byte) arrows[k];
        }
        return new Main.Call(Main.LANE, frame, null, 0f, 0f);
    }

    /** P1: n straight lanes, white, the last cyan. */
    static Main.Call laneCount(int n) {
        int[] colors = new int[n], arrows = new int[n];
        for (int k = 0; k < n; k++) {
            colors[k] = k == n - 1 ? 2 : 1;
            arrows[k] = 1;
        }
        return laneFrame(colors, arrows);
    }

    /** P2: four straight white lanes, lane index 1 as given. */
    static Main.Call laneSlot(int color, int arrow) {
        int[] colors = {1, color, 1, 1}, arrows = {1, arrow, 1, 1};
        return laneFrame(colors, arrows);
    }

    /** k: lane 1 the pair {colour, first, second}, lane 2 straight white. */
    static Main.Call lanePair(int[] pair) {
        byte[] frame = new byte[81];
        frame[0] = (byte) 0xf1;
        frame[1] = 2;
        frame[3] = (byte) pair[0];
        frame[4] = 1;
        frame[19] = (byte) pair[1];
        frame[20] = (byte) pair[2];
        frame[22] = 1;
        return new Main.Call(Main.LANE, frame, null, 0f, 0f);
    }

    /** l: the idle stock trap record with barGraphLevel = bar. */
    static Main.Call trap(int bar) {
        int[] v = TRAP_IDLE.clone();
        v[11] = bar;
        return new Main.Call(Main.TRAP, null, v, 0f, 0f);
    }

    static Main.Call tbtFar() {
        return new Main.Call(Main.TBT, null, new int[] {FAR_TYPE, 0, 0, 0, 0, gauge(FAR_DISTANCE), 0}, DIRECTION,
                (float) FAR_DISTANCE);
    }

    static Main.Call laneClear() {
        byte[] frame = new byte[81];
        frame[0] = (byte) 0xf1;
        return new Main.Call(Main.LANE, frame, null, 0f, 0f);
    }

    /** GPM "no turn": bar 0xFE, error -2. */
    static Main.Call offGpm() {
        return new Main.Call(Main.TBT, null, new int[] {2, 0xFFFF, 0, 0, 0, 0xFE, -2}, 0f, -1f);
    }

    /** Stock navigation reset form. */
    static Main.Call offNavi() {
        return new Main.Call(Main.TBT, null, new int[] {1, 0, 0, 0, 0, 0, 0}, 0f, 0f);
    }

    static int gauge(int meters) {
        return (meters * 100 + 228) / 457;
    }

    private static Main.Call[] one(Main.Call... calls) {
        return calls;
    }

    private static Main.Call base() {
        return tbt(FIXED_DISTANCE, FIXED_BAR);
    }

    /** The steps of one case, each sent whole by one "step" run; null for another letter. */
    static Main.Call[][] steps(char letter) {
        List<Main.Call[]> s = new ArrayList<Main.Call[]>();
        switch (letter) {
            case 'a':
                for (int i = 0; i < BARS.length; i++) {
                    s.add(one(tbt(FIXED_DISTANCE, BARS[i])));
                }
                break;
            case 'b':
                for (int i = 0; i < DISTANCES.length; i++) {
                    s.add(one(tbt(DISTANCES[i], FIXED_BAR)));
                }
                break;
            case 'c':
                for (int i = 0; i < DISTANCES.length; i++) {
                    s.add(one(tbt(DISTANCES[i], gauge(DISTANCES[i]))));
                }
                break;
            case 'd':
                for (int i = 0; i < DISTANCES.length; i++) {
                    s.add(one(tbt(DISTANCES[i], FIXED_BAR), remain(DISTANCES[i], 0, 0, 0)));
                }
                break;
            case 'e':
                s.add(one(base()));
                s.add(one(base(), cluNew(1, 0x43, 0, 0, 0)));
                s.add(one(base(), cluNew(1, 0x46, 0, 0, 0)));
                s.add(one(base(), cluNew(1, 0x43, 0x46, 1, 1)));
                s.add(one(base(), cluNew(2, 0x43, 0x46, 1, 1)));
                s.add(one(base(), cluNew(1, TYPE, 0, 0, 0)));
                s.add(one(base(), cluNew(0, 0, 0, 0, 0)));
                break;
            case 'f':
                s.add(one(base()));
                s.add(one(base(), sub(0, 0, 300, 0, 0, 0)));
                s.add(one(base(), sub(1, 5, 1, 0, 0, 0)));
                s.add(one(base(), sub(0, 0, 300, 0, 0, 800)));
                s.add(one(base(), sub(0, 0, 0, 0, 0, 0)));
                break;
            case 'g':
                for (int i = 0; i < SIDES.length; i++) {
                    s.add(one(tbt(SIDES[i], FIXED_DISTANCE, FIXED_BAR)));
                }
                break;
            case 'h':
                for (int i = 0; i < WIRE_BARS.length; i++) {
                    s.add(one(tbt(FIXED_DISTANCE, WIRE_BARS[i])));
                }
                break;
            case 'i':
                for (int i = 0; i < LANE_COUNTS.length; i++) {
                    s.add(one(tbtFar(), laneCount(LANE_COUNTS[i])));
                }
                break;
            case 'j':
                for (int i = 0; i < SLOT.length; i++) {
                    s.add(one(tbtFar(), laneSlot(SLOT[i][0], SLOT[i][1])));
                }
                break;
            case 'k':
                for (int i = 0; i < PAIR.length; i++) {
                    s.add(one(tbtFar(), lanePair(PAIR[i])));
                }
                s.add(one(tbtFar(), laneFrame(new int[] {1, 2, 3}, new int[] {1, 1, 1})));
                break;
            case 'l':
                s.add(one(base()));
                for (int i = 0; i < TRAP_BARS.length; i++) {
                    s.add(one(base(), trap(TRAP_BARS[i])));
                }
                break;
            default:
                return null;
        }
        return s.toArray(new Main.Call[s.size()][]);
    }

    /** Stock "off" forms for mask: lanes always; the zero frames of clunew and sub only for a type that was sent. */
    static Main.Call[] clearSequence(int mask) {
        List<Main.Call> c = new ArrayList<Main.Call>();
        c.add(laneClear());
        if ((mask & Main.T_CLU) != 0) {
            c.add(new Main.Call(Main.CLUNEW_OR_14, null, new int[] {0, 0, 0, 0, 0}, 0f, 0f));
        }
        if ((mask & Main.T_REM) != 0) {
            c.add(remainOff());
        }
        if ((mask & Main.T_SUB) != 0) {
            c.add(sub(0, 0, 0, 0, 0, 0));
        }
        if ((mask & Main.T_TRAP) != 0) {
            c.add(trap(0));
        }
        if ((mask & Main.T_TBT) != 0) {
            c.add(offGpm());
            c.add(offNavi());
        }
        return c.toArray(new Main.Call[c.size()]);
    }
}
