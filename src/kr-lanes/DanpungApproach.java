// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

/** Identical elapsed-time, crossing and consecutive-stop rules for both output owners. */
class DanpungApproach {
    static final long SHOW_MS = 3000, PAUSE_MS = 3000, LIMIT_MS = 15000, LATE_MS = 1500;
    // A real 40 m handover can take 48 s at a 3 km/h crawl. Keep a
    // separate hard stop because a cancellation can look like a route end.
    private static final long CRAWL_MS = 60000L;
    // Counts are in km/h * ms. Keep the exact boundary even at 10.001 m.
    static final long NEAR_UNITS = 10L * 3600L;
    static final long SAMPLE_GRACE_MS = 500L;
    final long requested;
    final int meters, display, initialSpeed;
    private final String source;
    private final boolean round;
    private long sentAt, movedAt = -1;
    private int sentMeters;
    long last, progress, shown = -1;
    long paused = -1, stoppedAt = -1, stoppedMs;
    boolean parked;
    int observedSpeed = -1;
    boolean painted;

    DanpungApproach(String source, long at, int target, int step, int speed) {
        this.source = source;
        last = requested = sentAt = at;
        meters = target;
        display = sentMeters = step;
        initialSpeed = speed;
        round = DanpungStandard.rounding();
    }

    // The last step and the trip can lag each other. Consume the longer
    // distance for crossing, but shrink the displayed step in proportion.
    // Ceiling prevents a premature zero. Never feed this estimate back into
    // the crossing, near-stop or route-state logic.
    final int nextDistance(long now) {
        if (observedSpeed <= 0 || progress <= 0 || now - sentAt < 250L) return -1;
        long total = meters * 3600L;
        if (progress >= total) return -1;
        int left = (int) ((display * (total - progress) + total - 1) / total);
        if (left >= sentMeters) return -1;
        sentAt = now;
        sentMeters = left;
        return left;
    }

    // Freeze the setting for this brief handover. Keep HUD metres exact and
    // avoid changing the live route formatter's raw distance / unit registers.
    final int mainDistance(int raw) {
        if (!round || raw <= 0) return raw;
        int[] shown = DanpungStandard.shown(raw, DanpungStandard.UNIT_M);
        return shown == null || shown[1] == 0 ? raw : shown[1];
    }

    final boolean hudDistance(Object cluster, int raw) {
        try {
            Class<?> n = Integer.TYPE;
            cluster.getClass().getMethod("updateTBTSubInfo2C", n, n, n, n, n, n, n, n, n)
                    .invoke(cluster, 0, 0, raw, 0, 0, 0, 0, 0, 0);
            return true;
        } catch (Throwable unavailable) { return false; }
    }

    final boolean approaching(long now) {
        if (now < last || now - requested > CRAWL_MS) return false;
        // Include the last sample at 15 s. Beyond it require at least
        // one metre of measured travel, a live callback chain and recent
        // motion. Use the sample's time, never the time of a cached read.
        // Leave room for a 3 s stop and two asynchronous poll boundaries.
        if (now - requested > LIMIT_MS && (progress < 3600L || movedAt < 0
                || now - last > SAMPLE_GRACE_MS
                || now - movedAt > PAUSE_MS + 2 * SAMPLE_GRACE_MS)) return false;
        if (paused < 0 || now - paused < PAUSE_MS) return true;
        // Reserve the display for the final zero sample. Never extend a
        // missing-speed timeout or restart the clock on intermittent reads.
        return stoppedAt >= 0 && now - stoppedAt <= PAUSE_MS + SAMPLE_GRACE_MS;
    }

    // Never integrate a stale GPM speed after the handover. A confirmed
    // zero-distance destination needs no speed evidence, including at rest.
    final boolean advance(long now) {
        if (meters == 0) return true;
        int kmh;
        long zero, sampled;
        synchronized (DanpungStandard.class) {
            kmh = DanpungStandard.arrivalSpeed(now, requested);
            zero = DanpungStandard.arrivalZeroStart(now, requested);
            sampled = DanpungStandard.arrivalSampleTime();
        }
        if (kmh <= 0) {
            // A slow projection-release edge can consume up to 1500 ms
            // before Navi can poll MICOM. Start the wait at its first poll.
            if (paused < 0) paused = now;
            if (meters * 3600L - progress <= NEAR_UNITS && stoppedAt == -1L
                    && zero >= 0 && zero - paused <= SAMPLE_GRACE_MS)
                stoppedAt = zero;
            if (stoppedAt >= 0 && zero != stoppedAt) {
                stoppedAt = -2L; // broken proof, no second grace period
                stoppedMs = 0;
            }
            if (stoppedAt >= 0) {
                stoppedMs = sampled - stoppedAt;
                parked = stoppedMs >= PAUSE_MS;
            }
        } else if (paused >= 0) {
            // A late restart cannot use the final sample grace to revive a route.
            stoppedAt = -1L;
            stoppedMs = 0;
            if (now - paused < PAUSE_MS) paused = -1;
        } else if (now > last && now - last <= 500L) {
            int previousSpeed = painted ? observedSpeed : initialSpeed;
            if (previousSpeed > 0) {
                progress += (now - last) * Math.min(previousSpeed, kmh);
                movedAt = sampled;
            }
        }
        if (DanpungLog.developer() && painted && (kmh <= 0 || observedSpeed <= 0) && kmh != observedSpeed)
            DanpungLane.note(source, "arrival v=1 kmh=" + kmh + " elapsed=" + (now - requested)
                    + " travelled=" + (progress / 3600L) + " target=" + meters);
        observedSpeed = kmh;
        last = now;
        return parked || progress >= meters * 3600L;
    }
}
