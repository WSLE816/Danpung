// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import android.os.SystemProperties;
import java.util.Arrays;
import kr.danpung.dnative.DLanesCodec;

/**
 * GPM publishes only an actual primary receipt. Navi matches the numeric sample
 * against its own current OEM geometry. Neither process needs the other one's UID.
 */
final class DanpungLaneEstimate {
    static final String KEY = "sys.danpung.aaroute";
    private static final long MAX_SKEW = 2500, SIMULTANEOUS = 250;
    // Compare in km/h * ms. Allow one additional OEM countdown quantum
    // between a possible turn and an earlier, through-only junction.
    private static final int TURN_M = 25, THROUGH_M = TURN_M + 10;
    private static final int COUNTDOWN_DRIFT_M = 20, CLEARANCE_M = 10, BRIDGED = 8;
    private static final long STEP_REFRESH_MS = 2000, BRIDGE_MS = 3500, NEXT_TICK_MS = 500;
    private static final int STALE_MARGIN_KMH = 144; // additional 40 m/s of separation while AA is quiet
    private static String used, retired;
    private static int previousFamily;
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
        if (DanpungStockLanes.mode() != 2 || family < 2 || family > 4 || meters <= 0 || measured <= 0) {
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
        forgetMatch();
        if (used != null) retired = used;
        used = null;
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

    /** Direction bits (S/R/L/U = 1/2/4/8). Zero protects unknown or already marked lanes. */
    static int choices(byte[] f) {
        if (!DanpungLane.stockFrame(f)) return 0;
        int count = DanpungLane.lanes(f);
        // F1[2] draws the pocket brackets. Its two nibbles mark dividers
        // from the left and right edges, independently of the arrow colours.
        // Keep this byte verbatim, including a bracket on a straight lane.
        int pockets = f[2] & 255;
        int left = 32 - Integer.numberOfLeadingZeros(pockets >>> 4);
        int right = 32 - Integer.numberOfLeadingZeros(pockets & 15);
        if (left + right >= count) return 0;
        int mask = 0;
        for (int lane = 0; lane < count; lane++) {
            int state = f[3 + lane] & 255;
            int at = 19 + lane * 3;
            int a = f[at] & 255, b = f[at + 1] & 255, c = f[at + 2] & 255;
            if (state != (c != 0 ? 21 : b != 0 ? 5 : 1) || !DLanesCodec.knownGroup(a, b, c)) return 0;
            mask |= (1 << DLanesCodec.family(a)) | (1 << DLanesCodec.family(b)) | (1 << DLanesCodec.family(c));
        }
        return mask >>> 1;
    }

    static int matchStage() { return matchStage; }

    /** Diagnostic only. White through arrows count only when other directions were dimmed. */
    static int selected(byte[] layout, byte[] displayed) {
        if (choices(layout) == 0 || !DanpungLane.stockFrame(displayed) || layout[1] != displayed[1]) return 0;
        boolean changed = false, through = false;
        for (int i = 0; i < DanpungLane.lanes(displayed); i++) {
            int colour = displayed[3 + i] & 3;
            int direction = DLanesCodec.family(displayed[19 + 3 * i] & 255);
            if (colour == 2) return direction;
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
        if (family < 2 || family > 4 || phone < 1 || phone > 10000000
                || min < -250 || max > 250 || min > 0 || max < 0 || measured <= 0 || measured > now
                || now - measured > DanpungStockLanes.HOLD_MS || now - stockAt > DanpungStockLanes.HOLD_MS) return 0;
        String id = f[1] + ":" + f[2] + ":" + f[4] + ":" + f[5];
        if (id.equals(retired) || Long.parseLong(f[4]) <= 0 || Long.parseLong(f[5]) <= 0) return 0;
        String route = f[1] + ":" + f[2] + ":" + f[4] + ":" + family + ":" + f[11] + ":" + f[12]
                + ":" + min + ":" + max;
        int speed = DanpungStandard.speedNow(now);
        long skew = stockAt - measured, age = now - measured;
        boolean passed = speed > 0 && (age * speed >= phone * 3600L
                || (now - stockAt) * speed >= stock * 3600L);
        if (passed && !matchedStopped) return 0;
        if (!paired || speed != 0 && (age > DanpungStockLanes.LABEL_MS || now - stockAt > MAX_SKEW))
            return bridge(route, id, stock, phone, now, speed, stockAt, measured);
        if (speed < 0 && (age > MAX_SKEW || Math.abs(skew) > SIMULTANEOUS)) return 0;
        long delta = ((long) phone - stock) * 3600L - skew * Math.max(speed, 0);
        if (passed) return 0;
        // At kilometre scale either source can report in 100 m increments.
        // Demand extra separation and do not infer the exact turn from such a pair.
        int coarse = (phone >= 1000 ? 100 : 0) + (stock >= 1000 ? 100 : 0);
        // AA can repeat a rounded kilometre value or hold a camera warning.
        // Require increasingly strong evidence for through travel during this
        // gap. Never loosen the freshness requirement for a turn.
        boolean delayed = speed > 0 && age > MAX_SKEW;
        long margin = (THROUGH_M + coarse) * 3600L + (delayed ? age * STALE_MARGIN_KMH : 0L);
        matchStage = 6; // distance comparison and permitted directions
        if (delta > margin) {
            // A pass-through is not the phone's turn. Do not retire that turn when
            // this strip ends, even across several junctions with the same AA step.
            if (through && family != DanpungLane.FAM_U && used == null && (available & 1) != 0)
                return confirm(route, id, stock, phone, now, speed, DanpungLane.FAM_S);
        }
        if (delayed || coarse != 0 || delta < Math.max(-TURN_M, min) * 3600L
                || delta > Math.min(TURN_M, max) * 3600L || (available & (1 << (family - 1))) == 0) {
            if (matchedChoice == family && coarse == 0 && delta >= min * 3600L && delta <= max * 3600L
                    && Math.abs(delta) <= (TURN_M + COUNTDOWN_DRIFT_M) * 3600L)
                return bridge(route, id, stock, phone, now, speed, stockAt, measured);
            return 0;
        }
        if (used != null && family != previousFamily) {
            // Both pairs must pass the normal receipt, geometry, distance and
            // freshness checks. A new writer or route needs its own junction.
            int split = used.lastIndexOf(':');
            if (first != null && now - first.measured > BRIDGE_MS) first = null;
            if (speed <= 0 || owner.stamp < measured || split != id.lastIndexOf(':')
                    || !id.regionMatches(0, used, 0, split)
                    || Long.parseLong(f[5]) <= Long.parseLong(used.substring(split + 1))
                    || !reversal(first, route, id, layout, stock, stockAt, phone, measured, owner.serial))
                return 0;
        }
        used = id;
        previousFamily = family;
        return confirm(route, id, stock, phone, now, speed, family);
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
            byte[] out = new byte[layout.length];
            // At earlier junctions straight is permitted (white), not the next turn
            // (cyan). Both modes dim nonmatching arrows, including side branches.
            int colored = DanpungLane.colour(layout, match, 2, match != DanpungLane.FAM_S, out);
            if (colored <= 0) return layout;
            matchStage = bridged ? BRIDGED : 0;
            // The cluster masks a cyan branch behind a grey stem (0x0b).
            // The generic codec protects that branch with a white stem, which
            // would still suggest driving straight. For the estimate only, show
            // the matching branch alone on those compound lanes.
            int count = match == DanpungLane.FAM_S ? 0 : DanpungLane.lanes(out);
            for (int lane = 0; lane < count; lane++) {
                int state = out[3 + lane] & 255;
                if ((state & 3) != 1 || ((state >> 2) & 3) != 2 && ((state >> 4) & 3) != 2) continue;
                int at = 19 + 3 * lane;
                out[3 + lane] = 2;
                out[at] = (byte) (match == DanpungLane.FAM_R ? 3 : match == DanpungLane.FAM_L ? 7 : 5);
                out[at + 1] = out[at + 2] = 0;
            }
            rendered = true;
            return out;
        } catch (Throwable unavailable) { return layout; }
        finally {
            if (!rendered) clearMatch();
        }
    }
}
