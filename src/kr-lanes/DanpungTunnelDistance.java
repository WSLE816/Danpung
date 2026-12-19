// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

/**
 * Distance for one confirmed manoeuvre. Only the OEM state selects the tunnel.
 * Timestamps validate measurements and integrate wheel speed. Neither elapsed
 * nor moving time decides when to leave a tunnel, including in a queue.
 */
final class DanpungTunnelDistance {
    static final int PHONE = 0, DRIVE = 1, STOP = 2, EXIT = 3, REJOIN = 4,
            MISSING = 5, PASSAGE = 6, CLOCK = 7, OUTSIDE = 8, CANCEL = 9;
    static final long SEED_MS = 3000L, SPEED_MS = 1000L;
    private static final int SCALE = 7200; // (v0 + v1) km/h * ms per metre
    private long start, sampleAt, changedAt, exitAt, candidateAt, goodAt;
    private int speed, fraction, travelled, visible, reference, raw, candidate, candidateTravel;
    private int paired, reason;
    private boolean estimated;

    void start(int meters, long at) {
        start = changedAt = goodAt = at;
        sampleAt = exitAt = candidateAt = -1;
        raw = visible = reference = meters;
        travelled = fraction = paired = 0;
        speed = -1;
        estimated = false;
        reason = PHONE;
    }

    // Replaying the same sample never adds distance. Do not integrate over
    // invalid samples or extrapolate from an old speed after a service gap.
    void sample(long at, int kmh) {
        if (at < start || at <= sampleAt || terminal()) return;
        boolean first = sampleAt < 0;
        int before = speed;
        long dt = at - (first ? start : sampleAt);
        sampleAt = at;
        speed = kmh >= 0 && kmh < 511 ? kmh : -1;
        if (at - goodAt > SPEED_MS) { reason = MISSING; return; }
        if (speed < 0) return;
        goodAt = at;
        if (first || before < 0) return;
        int sum = fraction + (before + speed) * (int) dt;
        int advance = sum / SCALE;
        fraction = sum - advance * SCALE;
        travelled += advance;
        reference -= advance;
        visible -= advance;
        if (estimated && inside() && advance > 0 && visible != reference) {
            // Shed an earlier in-tolerance offset only while moving.
            visible += visible < reference ? 1 : -1;
        }
        if (visible <= 0) reason = inside() ? PASSAGE : OUTSIDE;
    }

    // At an exit, stop painting immediately. Retain only an internal
    // comparison for a new phone fix or an adjacent tunnel on the same step.
    void edge(long exit) {
        if (exit == exitAt || terminal()) return;
        if (paired > 0) reference = visible;
        paired = 0;
        candidateAt = -1;
        exitAt = exit;
    }

    int mode(long now) {
        if (terminal()) return reason;
        if (now < start || now < sampleAt || now < changedAt) return reason = CLOCK;
        if (now - goodAt > SPEED_MS) return reason = MISSING;
        if (speed < 0) return MISSING;
        if (!inside()) return paired > 0 ? REJOIN : EXIT;
        // Frequent, coherent phone positions stay authoritative. Wait for
        // a material displacement, not a clock expiry or a GPS availability bit.
        int allowance = speed == 0 ? 0 : Math.max(3, speed / 3);
        if (raw - visible > allowance) estimated = true;
        if (!estimated) return PHONE;
        return speed == 0 ? STOP : DRIVE;
    }

    // The owner checked route, step and metric units. Repeated distances
    // cannot advance the integral or count as another GPS observation.
    int fix(int meters, long at, long now) {
        if (meters <= 0 || terminal() || at < start || at > now) return -1;
        if (speed < 0 || now - goodAt > SPEED_MS) {
            reason = MISSING;
            return -1;
        }
        if (meters == raw || at <= changedAt) return estimated || !inside() ? visible : -1;
        raw = meters;
        changedAt = at;
        if (!inside()) return recover(meters, at);

        int tolerance = Math.min(18, 4 + speed / 6);
        boolean coherent = Math.abs(meters - reference) <= tolerance
                && Math.abs(meters - visible) <= tolerance && (speed != 0 || meters == visible);
        if (!coherent || estimated && Math.abs(meters - visible) > 3) {
            estimated = true;
            return visible;
        }
        visible = meters;
        estimated = false;
        return -1;
    }

    // Reconcile by successive independent *positions*, not an exit timer.
    // A single divergent value is untrusted. After two matching displacements
    // approach the phone in two steps. Actual wheel travel is counted once.
    private int recover(int meters, long at) {
        if (at < exitAt) return visible;
        if (Math.abs(meters - visible) <= 3 && (speed > 0 || meters == visible)) {
            visible = meters;
            reason = OUTSIDE;
            return -1;
        }
        int error = candidate - meters - (travelled - candidateTravel);
        boolean same = candidateAt >= 0 && at > candidateAt && Math.abs(error) <= 8 + Math.min(12, speed / 6);
        candidateAt = at;
        candidate = meters;
        candidateTravel = travelled;
        if (!same || speed == 0) {
            paired = 0;
            return visible;
        }
        if (++paired == 1) return visible;
        if (paired == 2) {
            visible += (meters - visible) / 2;
            return visible;
        }
        visible = meters;
        reason = OUTSIDE;
        return -1;
    }

    boolean inside() { return exitAt < 0; }
    boolean terminal() { return reason >= MISSING; }
    int left() { return visible; }
    int kmh() { return speed; }
    int raw() { return raw; }
    int moved() { return travelled; }
}
