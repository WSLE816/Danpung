// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import android.os.SystemProperties;
import java.util.Arrays;
import kr.danpung.dnative.DLanesBridge;
import kr.danpung.dnative.DLanesCodec;

/**
 * GPM publishes only an actual primary receipt. Navi matches the numeric sample
 * against its own current OEM geometry. Neither process needs the other one's UID.
 */
final class DanpungLaneEstimate {
    static final String KEY = "sys.danpung.aaroute";
    private static final long SIMULTANEOUS = 250;
    private static final int COUNTDOWN_DRIFT_M = 20, CLEARANCE_M = 10, BRIDGED = 8;
    private static final long STEP_REFRESH_MS = 2000, BRIDGE_MS = 3500, NEXT_TICK_MS = 500;
    private static String used, usedReceipt, retired;
    private static int previousFamily;
    // Choice 1 is a white through arrow before the maneuver; 5 is a
    // confirmed straight maneuver at this junction.
    private static final int STRAIGHT_TURN = 5;
    private static Reversal pending;
    private static boolean published;
    // Navi only. Both display() and the corresponding trace hold DanpungLane.class.
    private static int matchStage;
    // Last independently matched pair on this OEM strip. A repeat may use it
    // briefly, but must never move its clock or qualify a new recommendation.
    private static String matchedRoute, matchedStep;
    private static long matchedAt;
    private static int matchedStock, matchedPhone, matchedChoice, peakKmh;
    private static boolean matchedStopped;
    private static long countdownAt;
    private static int countdownPeak;

    private DanpungLaneEstimate() { }

    static void withdraw() {
        if (!published) return;
        try {
            SystemProperties.set(KEY, "");
            published = false;
        } catch (Throwable denied) { }
    }

    static void publish(long epoch, long step, int family, boolean through, int meters, long measured,
                        int min, int max, String rev) {
        if (DanpungStockLanes.mode() != 2 || family < 1 || family > 4 || meters <= 0 || measured <= 0) {
            withdraw();
            return;
        }
        try {
            int gen = DanpungMapTheme.generation();
            String token = DanpungMainOwner.activeToken(1);
            if (token == null || gen < 0) { withdraw(); return; }
            int pid = token.indexOf(';', 4);
            String writer = token.substring(4, token.indexOf(';', pid + 1));
            // PID + monotone writer serial tie it to the successful main. The
            // measurement clock is deliberately independent of retransmission.
            String value = "2;" + gen + ";" + writer + ";" + epoch + ";" + step
                    + ";" + family + ";" + meters + ";" + measured + ";" + min + ";" + max
                    + (through ? ";1;" : ";0;") + rev;
            if (value.length() > 91) { withdraw(); return; }
            SystemProperties.set(KEY, value);
            published = true;
        } catch (Throwable unavailable) { withdraw(); }
    }

    static void endJunction() {
        traced = null;
        countdownAt = countdownPeak = 0;
        forgetMatch();
        if (used != null) retired = used;
        used = usedReceipt = null;
        previousFamily = 0;
    }

    static void forgetMatch() {
        pending = null;
        clearMatch();
    }

    private static void clearMatch() {
        matchedRoute = matchedStep = null;
        matchedChoice = 0;
        matchedStopped = false;
    }

    // An initially plausible AA turn can be replaced while the OEM is still
    // counting down the same junction. Never switch direction on that first
    // conflict. Only a second independent, moving observation can displace it.
    private static final class Reversal {
        final String route, step;
        final byte[] layout;
        final int stock, phone;
        final long stockAt, measured, serial;

        Reversal(String route, String step, byte[] layout, int stock, long stockAt,
                 int phone, long measured, long serial) {
            this.route = route;
            this.step = step;
            this.layout = layout.clone();
            this.stock = stock;
            this.stockAt = stockAt;
            this.phone = phone;
            this.measured = measured;
            this.serial = serial;
        }
    }

    private static boolean reversal(Reversal first, String route, String id, byte[] layout,
                                    int stock, long stockAt, int phone, long measured, long serial) {
        if (first != null && first.route.equals(route) && first.step.equals(id)
                && Arrays.equals(first.layout, layout) && stock <= first.stock && stockAt >= first.stockAt
                && (stock == first.stock || stockAt > first.stockAt)) {
            long dt = measured - first.measured;
            // Neither a refreshed main receipt nor a 500 ms render tick is a
            // distance measurement. Keep the original clock on a duplicate.
            if (phone == first.phone && dt >= 0 && serial >= first.serial) {
                pending = first;
                return false;
            }
            if (dt >= SIMULTANEOUS && dt <= BRIDGE_MS && serial > first.serial
                    && phone < first.phone
                    && Math.abs((first.phone - phone) - (first.stock - stock)) <= COUNTDOWN_DRIFT_M)
                return true;
        }
        pending = new Reversal(route, id, layout, stock, stockAt, phone, measured, serial);
        return false;
    }

    private static int confirm(String route, String id, int stock, int phone, long now, int speed, int choice) {
        matchedRoute = route;
        matchedStep = id;
        matchedAt = now;
        matchedStock = stock;
        matchedPhone = phone;
        matchedStopped = speed == 0;
        peakKmh = speed;
        matchedChoice = choice;
        return choice;
    }

    // Reserve one OEM countdown quantum and the next refresh tick on both
    // distances. A slowdown cannot undo travel at an earlier, higher speed.
    private static boolean clearAhead(int meters, long age, long elapsed) {
        // Do not project a departure speed backwards through a confirmed stop.
        long moving = matchedStopped ? elapsed : Math.max(age, elapsed);
        return (moving + NEXT_TICK_MS) * peakKmh < (meters - CLEARANCE_M) * 3600L;
    }

    private static int bridge(String route, String id, int stock, int phone, long now, int speed,
                              long stockAt, long measured) {
        long elapsed = now - matchedAt;
        if (!route.equals(matchedRoute) || elapsed < 0 || elapsed > BRIDGE_MS
                || speed < 0 || peakKmh < 0 || stock > matchedStock || phone > matchedPhone) return 0;
        // AA refreshes the step counter even for the same repeated distance.
        // A different step with a different distance needs a fresh match.
        if (!id.equals(matchedStep) && (phone != matchedPhone || elapsed > STEP_REFRESH_MS)) return 0;
        if (Math.abs((matchedPhone - phone) - (matchedStock - stock)) > COUNTDOWN_DRIFT_M) return 0;
        peakKmh = Math.max(peakKmh, speed);
        if (!clearAhead(stock, now - stockAt, elapsed) || !clearAhead(phone, now - measured, elapsed)) return 0;
        matchStage = BRIDGED;
        return matchedChoice;
    }

    private static byte[] traced;
    // The position hint for protected symbols is diagnostic only. Neither
    // an opaque symbol nor its inferred direction may authorize a turn.
    static void traceGeometry(byte[] layout) {
        if (layout == null || layout.length < 67 || Arrays.equals(traced, layout)) return;
        int count = DanpungLane.lanes(layout);
        if (count < 1 || count > 16) return;
        traced = layout.clone();
        for (int lane = 0; lane < count; lane++) {
            int at = 19 + 3 * lane, state = layout[3 + lane] & 255;
            int a = layout[at] & 255, b = layout[at + 1] & 255, c = layout[at + 2] & 255;
            int reason = DLanesCodec.stockRowReason(state, a, b, c);
            int directions = ((1 << DLanesCodec.family(a)) | (1 << DLanesCodec.family(b))
                    | (1 << DLanesCodec.family(c))) >>> 1;
            if (reason == 2 || reason == 3) directions = lane + 1 == count ? 3 : 1;
            DanpungLane.metric("stocknavi", "stockrow v=1 i=" + (lane + 1) + " n=" + count
                    + " state=" + state + " a=" + a + " b=" + b + " c=" + c
                    + " why=" + reason + " dirs=" + directions);
        }
    }

    /** Direction bits (S/R/L/U = 1/2/4/8) for usable ordinary arrows. */
    static int choices(byte[] f) {
        return DLanesBridge.stockDirections(f);
    }

    static int matchStage() { return matchStage; }

    /** Diagnostic only. White through arrows count only when other directions were dimmed. */
    static int selected(byte[] layout, byte[] displayed) {
        return selected(layout, displayed, choices(layout));
    }

    static int selected(byte[] layout, byte[] displayed, int directions) {
        if (directions == 0 || !DanpungLane.stockFrame(displayed) || layout[1] != displayed[1]) return 0;
        boolean changed = false, through = false;
        for (int i = 0; i < DanpungLane.lanes(displayed); i++) {
            int at = 19 + i * 3;
            if (DLanesCodec.stockRowReason(layout[3 + i] & 255, layout[at] & 255,
                    layout[at + 1] & 255, layout[at + 2] & 255) != 0) continue;
            int colour = displayed[3 + i] & 3;
            int direction = DLanesCodec.family(displayed[19 + 3 * i] & 255);
            if (colour == 2) return direction == DanpungLane.FAM_S ? STRAIGHT_TURN : direction;
            if (colour == 1 && direction == DanpungLane.FAM_S) through = true;
            if (layout[3 + i] != displayed[3 + i]) changed = true;
        }
        return through && changed ? DanpungLane.FAM_S : 0;
    }

    private static boolean policy(String revision) {
        String raw = SystemProperties.get("sys.danpung.nav", "");
        return revision.isEmpty() ? raw.isEmpty() : revision.length() == 16 && raw.startsWith("1." + revision + ".");
    }

    /** Time-align a nearby pair only. Unknown speed is never a stationary observation. */
    private static int family(int stock, long stockAt, long now, int available, byte[] layout, Reversal first) {
        matchStage = 2; // OEM distance
        if (stock <= 0 || stockAt <= 0 || now < stockAt) return 0;
        matchStage = 3; // AA measurement, policy and ignition
        String raw = SystemProperties.get(KEY, "");
        if (raw.length() == 0 || raw.length() > 91) return 0;
        String[] f = raw.split(";", -1);
        if (f.length != 13 || !"2".equals(f[0]) || !policy(f[12])) return 0;
        boolean through = "1".equals(f[11]);
        if (!through && !"0".equals(f[11])) return 0;
        int gen = DanpungMapTheme.generation();
        if (gen < 0 || Integer.parseInt(f[1]) != gen) return 0;
        matchStage = 4; // main write receipt
        String token = SystemProperties.get(DanpungMainOwner.KEY, "");
        DanpungMainOwner.Receipt owner = DanpungMainOwner.currentReceipt(1, token, now);
        if (owner == null) return 0;
        boolean paired = token.startsWith("1;1;" + f[2] + ";" + f[3] + ";");
        if (!paired) {
            // GPM publishes the primary receipt just before the lane sample.
            // Only tolerate that ordering for a newer write by the same sender.
            long serial = Long.parseLong(f[3]);
            if (!owner.sameWriter(f[2]) || serial <= 0 || owner.serial <= serial
                    || now - owner.stamp > SIMULTANEOUS) return 0;
        }
        matchStage = 5; // bounds, freshness and passage
        int family = Integer.parseInt(f[6]), phone = Integer.parseInt(f[7]);
        int min = Integer.parseInt(f[9]), max = Integer.parseInt(f[10]);
        long measured = Long.parseLong(f[8]);
        if (family < 1 || family > 4 || phone < 1 || phone > 10000000
                || min < -250 || max > 250 || min > 0 || max < 0 || measured <= 0 || measured > now
                || now - measured > DanpungStockLanes.HOLD_MS || now - stockAt > DanpungStockLanes.HOLD_MS) return 0;
        String id = f[1] + ":" + f[2] + ":" + f[4] + ":" + f[5];
        if (id.equals(retired) || Long.parseLong(f[4]) <= 0 || Long.parseLong(f[5]) <= 0) return 0;
        int split = id.lastIndexOf(':');
        if (used != null && (split != used.lastIndexOf(':') || !id.regionMatches(0, used, 0, split))) {
            // A new destination can reuse the exact OEM strip. Retire the old
            // recommendation only after the new writer/epoch owns the main.
            if (!paired || owner.stamp < measured || token.equals(usedReceipt)
                    || !used.startsWith(f[1] + ":")) return 0;
            endJunction();
            first = null;
        }
        String route = f[1] + ":" + f[2] + ":" + f[4] + ":" + family + ":" + f[11] + ":" + f[12]
                + ":" + min + ":" + max;
        int speed = DanpungStandard.speedNow(now);
        // Same sample and same physical strip. A lower speed must not
        // resurrect it after passage. The native codec checks the bound.
        if (stockAt != countdownAt || speed == 0) countdownPeak = 0;
        countdownAt = stockAt;
        countdownPeak = Math.max(countdownPeak, speed);
        int flags = (paired ? DLanesBridge.PAIRED : 0) | (matchedStopped ? DLanesBridge.STOPPED : 0)
                | (countdownPeak << 8);
        if (through && used == null && (available & 1) != 0)
            flags |= DLanesBridge.ALLOW_THROUGH;
        if ((available & (1 << (family - 1))) != 0) flags |= DLanesBridge.ALLOW_TURN;
        int choice = family == DanpungLane.FAM_S ? STRAIGHT_TURN : family;
        if (matchedChoice == choice) flags |= DLanesBridge.SAME_TURN;
        // Both ages were checked against HOLD_MS before narrowing to 32 bits.
        int decision = DLanesBridge.compareJunction(stock, phone, (int) (now - stockAt),
                (int) (now - measured), speed, min, max, flags);
        if (decision >= 0) matchStage = 6;
        if (decision == DLanesBridge.BRIDGE_AGE || decision == DLanesBridge.BRIDGE_DRIFT)
            return bridge(route, id, stock, phone, now, speed, stockAt, measured);
        // A pass-through does not retire the phone's next turn at this junction.
        if (decision == DLanesBridge.THROUGH)
            return confirm(route, id, stock, phone, now, speed, DanpungLane.FAM_S);
        if (decision != DLanesBridge.TURN) return 0;
        if (used != null && family != previousFamily) {
            // Both pairs must pass the normal receipt, geometry, distance and
            // freshness checks within the same route.
            if (first != null && now - first.measured > BRIDGE_MS) first = null;
            if (speed <= 0 || owner.stamp < measured
                    || Long.parseLong(f[5]) <= Long.parseLong(used.substring(split + 1))
                    || !reversal(first, route, id, layout, stock, stockAt, phone, measured, owner.serial))
                return 0;
        }
        used = id;
        usedReceipt = token;
        previousFamily = family;
        return confirm(route, id, stock, phone, now, speed, choice);
    }

    static byte[] display(byte[] layout, int stock, long stockAt, long now) {
        boolean rendered = false;
        // A candidate survives only an eligible conflict. An invalid sample,
        // geometry change, mode change, withdrawal or stale receipt breaks it.
        Reversal first = pending;
        pending = null;
        try {
            matchStage = 1; // geometry and colour
            if (DanpungStockLanes.mode() != 2) return layout;
            int available = choices(layout);
            if (available == 0) return layout;
            int match = family(stock, stockAt, now, available, layout, first);
            if (match == 0) return layout;
            boolean bridged = matchStage == BRIDGED;
            matchStage = 7; // codec
            byte[] out = DLanesBridge.renderJunction(layout, match);
            if (out == null) return layout;
            matchStage = bridged ? BRIDGED : 0;
            rendered = true;
            return out;
        } catch (Throwable unavailable) { return layout; }
        finally {
            if (!rendered) clearMatch();
        }
    }
}
