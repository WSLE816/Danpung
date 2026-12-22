// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import kr.danpung.dnative.DAaBridge;

/**
 * Optional display decisions, independent of the wire parser and Android UI.
 * Only AA supplies inputs. The base step/position pair is never rewritten.
 * Call confirm only after the owner actually sent a matching main.
 */
final class DanpungRouteFilter {
    static final int PASS = 0, NAME = 1, LOW = 2, PAIR = 3, RISE = 4, FAR_NAME = 5;
    static final int OTHER = 0, TURN = 1, RENAME = 2, DESTINATION = 3;
    static final long CONFIRM_MS = 2000L;

    static final class Input {
        final long at, epoch, step;
        final int kind, type, meters, speed;
        final boolean position;

        Input(long now, long route, long generation, int family, int code, int distance, int kmh, boolean sample) {
            at = now; epoch = route; step = generation; kind = family; type = code;
            meters = distance; speed = kmh; position = sample;
        }
    }

    private long epoch, step, measured = -1, previous = -1, travel;
    private int kind, type, meters = -1, candidate = -1;
    private long first;
    int waiting;
    long deadline;
    private boolean crossed;

    void reset() {
        cancel();
        measured = previous = -1;
        travel = 0;
        meters = -1;
        crossed = false;
    }

    void cancel() {
        waiting = PASS;
        first = deadline = 0;
        candidate = -1;
    }

    void confirm(Input input) {
        if (!input.position || input.meters < 0) return;
        // Repainting or repeating a rounded distance is not evidence of fresh movement.
        if (measured >= 0 && input.at >= measured && epoch == input.epoch && step == input.step
                && type == input.type && meters == input.meters) return;
        epoch = input.epoch; step = input.step; type = input.type; kind = input.kind;
        meters = input.meters;
        measured = previous = input.at;
        travel = 0;
        crossed = false;
    }

    // Integral in km/h * ms, bounded to a single heartbeat per trusted reading.
    // Never synthesize a displayed distance or extrapolate during missing readings.
    private void advance(long now, int speed) {
        if (previous < 0) return;
        if (now < previous) return;
        if (speed > 0 && speed < 511) travel += Math.min(5000L, now - previous) * speed;
        previous = now;
        if (meters > 0 && travel >= (long) meters * 3600L) crossed = true;
    }

    boolean passed(long now, int speed) {
        advance(now, speed);
        return crossed || measured < 0 || now < measured;
    }

    boolean mayBridge(DanpungRoutePolicy p, long now, int speed) {
        return p.gap != DanpungRoutePolicy.ORIGINAL && speed >= 0 && kind == TURN && meters > 0
                && !passed(now, speed) && now - measured <= 1000L * p.gapSeconds;
    }

    long distanceAt() { return measured; }
    int distance() { return meters; }
    int maneuver() { return measured < 0 ? -1 : type; }

    private int waitFor(int decision, Input i, int ms) {
        if (waiting == PASS) first = i.at;
        waiting = decision;
        candidate = i.meters;
        deadline = first + ms;
        return decision;
    }

    private int delta(Input i, DanpungRoutePolicy p) {
        try {
            return DAaBridge.nativeRouteDelta(meters, i.meters, (int)(i.at - measured),
                    i.speed, p.base, p.longFrom, p.extra, p.margin);
        } catch (LinkageError unavailable) {
            // Preserve the display filter on an older receiver without this entry point.
            int kmh = i.speed >= 0 && i.speed < 511 ? i.speed : 144;
            long allowance = p.base + (meters >= p.longFrom ? p.extra : 0);
            long delta = (long)i.meters - meters;
            return (Math.abs(delta) - allowance) * 3600L >
                    (i.at - measured) * (kmh * 1000L + 3600L * p.margin) / 1000L
                    ? Long.signum(delta) : 0;
        }
    }

    /** A held NAME_CHANGE keeps the entire previous display until a real step or the first deadline. */
    int decide(Input i, DanpungRoutePolicy p) {
        if (p == DanpungRoutePolicy.OFF || i.epoch != epoch || measured < 0 || i.at < measured
                || i.at - measured > 600000L || kind != TURN || meters <= 0 || passed(i.at, i.speed)) {
            cancel();
            return PASS;
        }
        if (waiting != PASS && (i.at < first || i.at >= deadline)) {
            // A timed-out increase is discarded. A new sample must pass the
            // same test whether it ran before or after the delayed callback.
            boolean retry = waiting == RISE && i.at >= deadline;
            cancel();
            if (!retry) return PASS;
        }
        if (i.kind == RENAME && p.paired) {
            if (waiting == RISE) cancel();
            // Some senders alternate a farther NAME_CHANGE and the real turn.
            // All packets of that excursion belong to the same candidate, even
            // a position which returns to the right range before the turn does.
            if (waiting == FAR_NAME) return waitFor(FAR_NAME, i, p.holdMs);
            if (waiting == PAIR || waiting == LOW) return waitFor(PAIR, i, p.holdMs);
            if (!i.position || i.meters < 0) return waitFor(NAME, i, p.pairMs);
            int change = delta(i, p);
            if (change < 0) return waitFor(PAIR, i, p.holdMs);
            if (change > 0 && p.confirm) return waitFor(FAR_NAME, i, p.holdMs);
            cancel();
            return PASS;
        }
        if (i.step != step || i.type != type || i.kind != TURN) {
            cancel();
            return PASS;
        }
        if (!i.position || i.meters < 0) return waiting;
        int change = delta(i, p);
        if (p.paired && change < 0) {
            if (waiting != LOW) cancel();
            return waitFor(LOW, i, p.pairMs);
        }
        if (p.confirm && change > 0) {
            boolean second = waiting == RISE && Math.abs((long) candidate - i.meters) <= 100;
            if (!second) {
                if (waiting != RISE) cancel();
                return waitFor(RISE, i, (int) CONFIRM_MS);
            }
        }
        cancel();
        return PASS;
    }
}
