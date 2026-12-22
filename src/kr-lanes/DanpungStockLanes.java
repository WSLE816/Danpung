// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import android.os.SystemProperties;
import java.util.Arrays;
import kr.danpung.dnative.DLanesBridge;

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
    private static final long TICK_MS = 500;
    // Neither side of the pair can renew the other indefinitely if speed is stuck at zero.
    static final long HOLD_MS = 600000, DEPART_MS = 3000;
    private static final int NONE = 0, AA = 1, PASSIVE = 2, WAIT_AA = 3;
    // Protocol shared with d-lanes/stock.rs. A passive OEM strip has no output rights.
    private static final int CLEAR = 0, FRAME = 1, DISTANCE = 2, REJOIN = 3,
            CHANGED = 4, SENT = 5, RELEASE = 6;
    private static int generation = -1;
    private static boolean pairedSinceRelease, rejoining;
    // A live fuse switch may leave the DSO with an older input or output.
    // Re-enable each operation only after capturing its next complete value.
    private static boolean nativeInput, nativeOutput;
    private static int[] deliveredLabel;

    private static int scope;
    private static Object cluster;
    private static byte[] layout;
    private static int[] distance;
    private static long layoutAt, confirmedAt, distanceAt, checkedAt;
    private static long deliveredPhoneAt;
    private static long movingAt = -1, measuredAt;
    private static byte[] displayed;
    private static DanpungGuide.Hint lastAa, lastCp;
    private static int lastMeters = -1;
    private static boolean shown, labelled, scheduled, holding;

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
        try {
            if (readHint(true, now) != null) return NONE;
            if (!projection || !enabled()) return PASSIVE;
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
            DanpungLaneEstimate.traceGeometry(layout);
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
        deliveredLabel = null;
        if (nativeOutput) DLanesBridge.stockState(RELEASE, null, -1, 0);
        nativeOutput = false;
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
        generation = -1;
        rejoining = pairedSinceRelease = false;
        checkedAt = layoutAt = confirmedAt = distanceAt = measuredAt = 0;
        nativeInput = false;
        DLanesBridge.stockState(CLEAR, null, -1, 0);
    }

    // AA owns the recommendation only. A route change can leave the same
    // junction counting down for minutes without another shape callback.
    private static void changeOwner(int next, boolean projection) {
        // A phone lane can take and release the slot between two callbacks.
        // lt changes on a real phone lane write, up is just a heartbeat.
        if (shown && next == AA && lastAa != null && lastAa.lt != deliveredPhoneAt
                && lastAa.lt >= 0 && lastAa.lt <= lastAa.up) {
            deliveredPhoneAt = lastAa.lt;
            displayed = null;
            deliveredLabel = null;
            nativeOutput = false;
        }
        if (scope == AA && next != AA) {
            if (shown || labelled) trace("end");
            release(projection && !enabled());
            DanpungLaneEstimate.endJunction();
            DanpungLaneOffer.publish(false);
            pairedSinceRelease = false;
            rejoining = layout != null;
        }
        if (next == PASSIVE || next == WAIT_AA && rejoining) {
            scope = PASSIVE;
        } else {
            scope = next;
        }
    }

    private static boolean bind(Object target, boolean projection, long now) {
        int gen = DanpungMapTheme.generation();
        int next = source(projection, now);
        if (scope != NONE && (target != cluster || gen != generation || next == NONE
                || !recent(now, checkedAt, DanpungGuide.STALE_MS)
                || scope == WAIT_AA && !recent(now, layout == null ? distanceAt : layoutAt, PAIR_MS))) {
            drop(false);
        }
        if (gen < 0 || target == null || next == NONE) return false;
        generation = gen;
        cluster = target;
        checkedAt = now;
        changeOwner(next, projection);
        return true;
    }

    // A dormant shape is reusable only with a new positive OEM countdown.
    // The timing/equipment guards still apply even when JNI is unavailable.
    private static boolean rejoin(long now) {
        if (!rejoining) return true;
        if (!pairedSinceRelease || distance == null || lastMeters <= 0
                || !recent(now, distanceAt, LABEL_MS)) return false;
        if (!nativeInput) {
            rejoining = false;
            return true;
        }
        byte[] recovered = new byte[layout.length];
        int result = DLanesBridge.stockState(REJOIN, recovered, lastMeters, now);
        if (result == 0) return false;
        if (result == 1) {
            if (!Arrays.equals(layout, recovered)) return false;
            layout = recovered;
        }
        rejoining = false;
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
        if (scheduled || scope == NONE || scope == PASSIVE && !enabled()) return;
        scheduled = DanpungGuide.post(new Runnable() {
            public void run() {
                synchronized (DanpungLane.class) {
                    scheduled = false;
                    tick();
                }
            }
        }, TICK_MS);
    }

    // Geometry and distance are independent OEM messages. The caller
    // retries a failed write without forcing a second write of its sibling.
    private static void label() {
        if (Arrays.equals(distance, deliveredLabel)) return;
        int[] value = distance;
        if (DanpungGuide.call(cluster, value == null ? DanpungGuide.OFF : value.clone(), "stocknavi")) {
            deliveredLabel = value;
            labelled = value != null;
        }
    }

    private static boolean changed(byte[] picture) {
        if (!shown || displayed == null) return true;
        int change = nativeOutput ? DLanesBridge.stockState(CHANGED, picture, -1, 0) : -1;
        return change < 0 ? !Arrays.equals(displayed, picture) : change != 0;
    }

    private static void issued(byte[] picture, String action) {
        shown = true;
        DanpungLane.projectedStockShown();
        deliveredPhoneAt = lastAa == null ? 0 : lastAa.lt;
        displayed = picture.clone();
        nativeOutput = DLanesBridge.stockState(SENT, displayed, -1, 0) == 1;
        trace(action);
    }

    /** True only when this genuine stock frame may pass the projection gate. */
    static boolean frame(Object target, byte[] frame, boolean projection) {
        long now = DanpungGuide.now();
        if (!bind(target, projection, now)) return false;
        if (!DanpungLane.stockFrame(frame) || frame.length > 81) {
            drop(projection);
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
        if (changed) {
            layout = frame.clone();
            if (scope == PASSIVE) pairedSinceRelease = false;
        }
        layoutAt = confirmedAt = now;
        nativeInput = DLanesBridge.stockState(FRAME, layout, meters(distance), now) == 1;
        schedule();
        rejoining = scope == PASSIVE;
        if (scope != AA) return false;
        DanpungLaneOffer.publish(true);
        if (!slotFree(now)) {
            release(false);
            return false;
        }
        label();
        return true;
    }

    private static byte[] picture(byte[] raw, long now) {
        return DanpungLaneEstimate.display(raw, meters(distance), measuredAt, now);
    }

    static byte[] present(byte[] frame) {
        byte[] out = picture(frame, DanpungGuide.now());
        if (!changed(out)) return null;
        // The stock hook returns before the original method delivers the
        // frame. Do not immediately follow that pass with a second send.
        issued(out, "pass");
        return out;
    }

    static void remain(Object target, int[] values) {
        synchronized (DanpungLane.class) {
            try {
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
                } else if (layout != null && next < lastMeters
                        && (held || recent(now, distanceAt, LABEL_MS))) {
                    // A lower OEM distance confirms continuity. Keep the original F1 clock
                    // for both the absolute cap and the new-junction arrival order.
                    confirmedAt = now;
                    if (held) {
                        stopHold();
                        trace("resume");
                    }
                }
                if (next != lastMeters || distance == null) measuredAt = now;
                if (distance == null || next != lastMeters || distance[1] != values[1])
                    distance = Arrays.copyOf(values, 4);
                lastMeters = next;
                distanceAt = now;
                // Fresh OEM data can be observed with the option off, but
                // no old disabled pair may come back just by toggling it.
                pairedSinceRelease = next > 0 && enabled();
                if (DLanesBridge.stockState(DISTANCE, null, next, now) != 1) nativeInput = false;
                schedule();
                if (scope != AA || layout == null) return;
                if (!free) { release(false); return; }
                if (shown) {
                    label();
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
            if (!recent(now, checkedAt, DanpungGuide.STALE_MS)
                    || generation != DanpungMapTheme.generation() || next == NONE) {
                drop(false);
                return;
            }
            checkedAt = now;
            if (scope == WAIT_AA) {
                if (!recent(now, layout == null ? distanceAt : layoutAt, PAIR_MS)) { drop(false); return; }
                if (next == scope) { schedule(); return; }
            }
            changeOwner(next, projection);
            boolean free = scope == AA && slotFree(now);
            boolean held = hold(now, free);
            if (layout == null ? !recent(now, distanceAt, PAIR_MS) : !validLayout(now, held)) {
                drop(projection);
                return;
            }
            if (!held && distance != null && !recent(now, distanceAt, LABEL_MS)) distance = null;
            if (layout != null && scope == AA && rejoin(now)) {
                DanpungLaneOffer.publish(true);
                if (!free) {
                    if (shown || labelled) release(false);
                } else {
                    byte[] out = picture(layout, now);
                    if (changed(out) && slotFree(now) && DanpungLane.sendLane(cluster, out.clone(), false)) {
                        issued(out, "repeat");
                    }
                    if (shown && slotFree(now)) label();
                }
            }
            schedule();
        } catch (Throwable unavailable) { drop(false); }
    }
}
