// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import android.os.SystemProperties;
import java.util.Arrays;

/**
 * The OEM sends the lane layout (0x17ef) on change and its own countdown
 * (0x17e6) separately. An estimate may simplify a compound arrow on the
 * display copy. The original lane geometry and distance stay independent.
 *
 * The Navi process owns the snapshot. Its callers hold DanpungLane.class
 * and never hold DanpungStockCluster's cache lock while calling the cluster.
 */
final class DanpungStockLanes {
    private static final String AA_KEY = "persist.danpung.aa.lanes";
    static final long PAIR_MS = 1500, LABEL_MS = 10000, LAYOUT_MS = 60000;
    private static final long TICK_MS = 500, REPEAT_MS = 2000;
    // Neither side of the pair can renew the other indefinitely if speed is stuck at zero.
    static final long HOLD_MS = 600000, DEPART_MS = 3000;
    private static final int NONE = 0, AA = 1, WAIT_AA = 3;

    private static int scope;
    private static Object cluster;
    private static byte[] layout;
    private static int[] distance;
    private static long layoutAt, confirmedAt, distanceAt, lastSend, checkedAt;
    private static long movingAt = -1, measuredAt;
    private static byte[] displayed;
    private static DanpungGuide.Hint lastAa, lastCp;
    private static int lastMeters = -1;
    private static boolean shown, labelled, scheduled, refresh, holding;

    private DanpungStockLanes() { }

    static int mode() {
        try {
            int value = SystemProperties.getInt(AA_KEY, 0);
            return value == 1 || value == 2 ? value : 0;
        } catch (Throwable unavailable) { return 0; }
    }

    static boolean enabled() { return mode() != 0; }

    private static boolean recent(long now, long stamp, long limit) {
        return now >= stamp && now - stamp <= limit;
    }

    /** GPM only. Do not surrender a real phone recommendation, including a secondary arrow. */
    static boolean yieldToStock(byte[] frame) {
        if (!enabled() || frame == null || frame.length < 19 || (frame[0] & 255) != 0xf1) return false;
        int n = DanpungLane.lanes(frame);
        if (n > 16 || frame.length < 19 + 3 * n) return false;
        for (int i = 0; i < n; ++i) {
            int state = frame[3+i] & 255;
            for (int j = 0; j < 3; ++j) {
                if (frame[19+i*3+j] != 0 && ((state >> (2*j)) & 3) == 2) {
                    return DanpungLaneOffer.yieldSlot(true);
                }
            }
        }
        return DanpungLaneOffer.yieldSlot(false);
    }

    // 매번 속성을 새로 읽고 수명도 다시 검사한다. 바이트가 같을 때만 숫자 해석 결과를 재사용한다.
    // 이 두 사본은 다른 소비자에게 노출하지 않으며 소유권 판정은 저장하지 않는다.
    private static DanpungGuide.Hint readHint(boolean cp, long now) {
        String raw = SystemProperties.get(cp ? DanpungGuide.KEY_CP : DanpungGuide.KEY_AA, "");
        DanpungGuide.Hint last = cp ? lastCp : lastAa;
        if (last != null && last.raw.equals(raw))
            return recent(now, last.up, DanpungGuide.STALE_MS) ? last : null;
        DanpungGuide.Hint parsed = DanpungGuide.parse(raw, now);
        if (cp) lastCp = parsed;
        else lastAa = parsed;
        return parsed;
    }

    /** No cached 200 ms read across a phone takeover. Missing ownership never authorizes a projection write. */
    private static int source(boolean projection, long now) {
        if (!projection || !enabled()) return NONE;
        try {
            if (readHint(true, now) != null) return NONE;
            DanpungGuide.Hint aa = readHint(false, now);
            if (aa == null) return WAIT_AA;
            if (aa.n < 0 || aa.n > 16 || aa.sp < 0 || aa.sp > 1) return NONE;
            return AA;
        } catch (Throwable unavailable) { return NONE; }
    }

    private static boolean slotFree(long now) {
        if (scope != AA) return false;
        try {
            DanpungGuide.Hint aa = readHint(false, now);
            return aa != null && aa.n == 0 && aa.sp == 0 && readHint(true, now) == null;
        } catch (Throwable unavailable) { return false; }
    }

    private static void trace(String action) {
        if (!DanpungLog.metrics()) return;
        String detail = "";
        if (("pass".equals(action) || "repeat".equals(action)) && DanpungLog.developer() && mode() == 2) {
            int directions = DanpungLaneEstimate.choices(layout);
            detail = " pockets=" + (layout[2] & 255) + " match=" + DanpungLaneEstimate.matchStage()
                    + " choices=" + directions
                    + " estimate=" + DanpungLaneEstimate.selected(layout, displayed, directions);
        }
        DanpungLane.metric("stocknavi", "stocklanes v=1 source=" + scope + " action=" + action
                + " n=" + DanpungLane.lanes(layout) + " meters=" + meters(distance) + detail);
    }

    /** Exact OEM fields. 65535/15/15 is OFF and tg!=0 is a different (toll) display. */
    static int meters(int[] values) {
        if (values == null || values.length < 4 || values[3] != 0) return -1;
        int d = values[0], unit = values[1], dec = values[2];
        if (d < 0 || d >= 0xffff) return -1;
        if (unit == 0 && dec == 0) return d;
        if (unit == 1 && dec >= 0 && dec < 10) return d * 1000 + dec * 100;
        return -1;
    }

    private static void release(boolean clear) {
        DanpungLaneEstimate.forgetMatch();
        if (clear && scope == AA && slotFree(DanpungGuide.now())) {
            if (shown) DanpungLane.sendLane(cluster, DanpungLane.clearFrame(layout), false);
            if (labelled) DanpungGuide.call(cluster, DanpungGuide.OFF, "stocknavi");
        }
        shown = labelled = false;
        displayed = null;
        stopHold();
    }

    private static void drop(boolean clear) {
        if (scope != NONE && (shown || labelled)) trace("end");
        release(clear);
        DanpungLaneEstimate.endJunction();
        DanpungLaneOffer.publish(false);
        layout = null;
        lastAa = lastCp = null;
        distance = null;
        lastMeters = -1;
        cluster = null;
        scope = NONE;
        refresh = false;
        checkedAt = layoutAt = confirmedAt = distanceAt = measuredAt = lastSend = 0;
    }

    private static boolean bind(Object target, boolean projection, long now) {
        int next = source(projection, now);
        boolean confirmed = scope == WAIT_AA && next == AA;
        if (scope == AA && !recent(now, checkedAt, DanpungGuide.STALE_MS)) drop(false);
        if (target == null || target != cluster || next != scope && !confirmed
                || scope == WAIT_AA && !recent(now, layout == null ? distanceAt : layoutAt, PAIR_MS)) {
            drop(projection && target == cluster);
        }
        if (next == NONE || target == null) return false;
        scope = next;
        cluster = target;
        checkedAt = now;
        return true;
    }

    private static void stopHold() {
        holding = false;
        movingAt = -1;
    }

    /**
     * Start Navi's own asynchronous speed sampler before the label expires. Only a live AA
     * owner with an empty slot can hold a displayed pair. A missing or stale sample is not
     * evidence of a stop. The first positive speed gives the OEM countdown time to arrive.
     */
    private static boolean hold(long now, boolean free) {
        if (free && shown && layout != null && lastMeters > 0 && distance != null
                && recent(now, layoutAt, HOLD_MS) && recent(now, distanceAt, HOLD_MS)) {
            int speed = DanpungStandard.holdSpeed(now);
            if (speed == 0 && !holding && recent(now, distanceAt, LABEL_MS)
                    && recent(now, confirmedAt, LAYOUT_MS)) {
                holding = true;
                trace("hold");
            }
            if (holding && speed >= 0) {
                if (speed > 0 && movingAt < 0) movingAt = now;
                if (movingAt < 0 || recent(now, movingAt, DEPART_MS)) return true;
            }
        }
        stopHold();
        return false;
    }

    private static boolean validLayout(long now, boolean held) {
        return recent(now, layoutAt, HOLD_MS) && (held || recent(now, confirmedAt, LAYOUT_MS));
    }

    private static void schedule() {
        if (scheduled || scope == NONE) return;
        scheduled = DanpungGuide.post(new Runnable() {
            public void run() {
                synchronized (DanpungLane.class) {
                    scheduled = false;
                    tick();
                }
            }
        }, TICK_MS);
    }

    private static void label(boolean repeat) {
        if (distance != null && (repeat || !labelled)) {
            labelled = DanpungGuide.call(cluster, distance.clone(), "stocknavi");
        } else if (distance == null && labelled) {
            if (DanpungGuide.call(cluster, DanpungGuide.OFF, "stocknavi")) labelled = false;
        }
    }

    /** True only when this genuine stock frame may pass the projection gate. */
    static boolean frame(Object target, byte[] frame) {
        long now = DanpungGuide.now();
        if (!bind(target, true, now)) return false;
        if (!DanpungLane.stockFrame(frame) || frame.length > 81) {
            drop(true);
            return false;
        }
        boolean changed = !Arrays.equals(layout, frame);
        if (changed) {
            stopHold();
            if (layout != null) DanpungLaneEstimate.endJunction();
        }
        if (changed && !recent(now, distanceAt, PAIR_MS)) {
            distance = null;
            lastMeters = -1;
        }
        // A fresh F1 renews its own display slot, never the measurement or estimate.
        if (changed) layout = frame.clone();
        layoutAt = confirmedAt = now;
        schedule();
        if (scope == WAIT_AA) return false;
        DanpungLaneOffer.publish(true);
        if (!slotFree(now)) {
            release(false);
            return false;
        }
        refresh = !shown;
        shown = true;
        lastSend = now;
        label(changed);
        return true;
    }

    private static byte[] picture(byte[] raw, long now) {
        return DanpungLaneEstimate.display(raw, meters(distance), measuredAt, now);
    }

    static byte[] present(byte[] frame) {
        byte[] out = picture(frame, DanpungGuide.now());
        displayed = out.clone();
        trace("pass");
        return out;
    }

    static void remain(Object target, int[] values) {
        synchronized (DanpungLane.class) {
            try {
                if (scope == NONE && !enabled()) return;
                boolean projection = DanpungStandard.projection();
                long now = DanpungGuide.now();
                if (!bind(target, projection, now)) return;
                int next = meters(values);
                if (next < 0) {
                    drop(projection);
                    return;
                }
                boolean free = slotFree(now);
                boolean held = hold(now, free);
                if (lastMeters >= 0 && next > lastMeters) DanpungLaneEstimate.forgetMatch();
                // A new junction can follow 5 m directly without an intervening OFF.
                if (layout != null && (lastMeters >= 0 && next > lastMeters + (held ? 0 : 20)
                        && (layoutAt <= distanceAt || !recent(now, layoutAt, PAIR_MS))
                        || !validLayout(now, held))) {
                    drop(projection);
                    if (!bind(target, projection, now)) return;
                } else if (held && next < lastMeters) {
                    // A lower OEM distance confirms continuity. Keep the original F1 clock
                    // for both the absolute cap and the new-junction arrival order.
                    confirmedAt = now;
                    stopHold();
                    trace("resume");
                }
                if (next != lastMeters || distance == null) measuredAt = now;
                distance = Arrays.copyOf(values, 4);
                lastMeters = next;
                distanceAt = now;
                schedule();
                if (scope != AA || layout == null) return;
                if (!free) { release(false); return; }
                if (shown) {
                    label(true);
                    trace("distance");
                }
            } catch (Throwable ignored) { drop(false); }
        }
    }

    static void reset() {
        synchronized (DanpungLane.class) {
            if (scope != NONE) drop(false);
        }
    }

    static void tick() {
        if (scope == NONE) return;
        try {
            long now = DanpungGuide.now();
            boolean projection = DanpungStandard.projection();
            int next = source(projection, now);
            if (!recent(now, checkedAt, DanpungGuide.STALE_MS)) { drop(false); return; }
            checkedAt = now;
            if (scope == WAIT_AA) {
                if (!recent(now, layout == null ? distanceAt : layoutAt, PAIR_MS)) { drop(false); return; }
                if (next == scope) { schedule(); return; }
                if (next == AA) scope = next;
            }
            boolean free = next == AA && slotFree(now);
            boolean held = hold(now, free);
            if (next != scope || (layout == null
                    ? !recent(now, distanceAt, PAIR_MS) : !validLayout(now, held))) {
                drop(projection);
                return;
            }
            if (!held && distance != null && !recent(now, distanceAt, LABEL_MS)) distance = null;
            if (layout != null) {
                DanpungLaneOffer.publish(projection);
                if (!free) release(false);
                else {
                    byte[] out = picture(layout, now);
                    if (refresh || !shown || !Arrays.equals(displayed, out) || !recent(now, lastSend, REPEAT_MS-1)) {
                        if (slotFree(now) && DanpungLane.sendLane(cluster, out.clone(), false)) {
                            displayed = out;
                            shown = true;
                            refresh = false;
                            lastSend = now;
                            label(true);
                            trace("repeat");
                        }
                    } else if (labelled && distance == null) label(false);
                }
            }
            schedule();
        } catch (Throwable unavailable) { drop(false); }
    }
}
