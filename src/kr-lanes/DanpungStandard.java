package kr.danpung;

import android.os.SystemClock;
import android.os.SystemProperties;
import android.util.Log;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;

public final class DanpungStandard implements Runnable {
     
    static final String AR_KEY = "persist.danpung.ar.dist";
    static final int AR_DEFAULT = 350, AR_MIN = 50, AR_MAX = 1000, AR_STEP = 10;
     
    static final String ROUND_KEY = "persist.danpung.dist.round";
    static final int UNIT_M = 0, UNIT_KM = 1;
    static final long AR_CACHE_MS = 2000L;
     
    static final String SPEED_KEY = "persist.danpung.ar.speed";
    static final String LOW_KMH_KEY = "persist.danpung.ar.low.kmh", LOW_M_KEY = "persist.danpung.ar.low.m";
    static final String HIGH_KMH_KEY = "persist.danpung.ar.high.kmh", HIGH_M_KEY = "persist.danpung.ar.high.m";
    static final int LOW_KMH = 30, LOW_M = 300, HIGH_KMH = 80, HIGH_M = 1000, KMH_MAX = 200, KMH_STEP = 5;
    /** The vehicle reports 0..510 km/h; 511 (0x1ff) and above or below 0 is no speed, as stock DiPO reads it. */
    static final int KMH_INVALID = 511;
    static final long SAMPLE_MS = 2000L, STALE_MS = 5000L, IDLE_MS = 30000L;
    static final int MODE_FIXED = 0, MODE_SPEED = 1, MODE_STALE = 2;
    static final String PUBLISH_PREFIX = "sys.danpung.ar.";
    private static volatile boolean cfgSpeed, cfgRound, cfgMediaFocus;
    static final String MEDIA_FOCUS = "persist.danpung.nav.focus";
    private static volatile int cfgFixed = AR_DEFAULT, cfgLowKmh = LOW_KMH, cfgLowM = LOW_M, cfgHighKmh = HIGH_KMH, cfgHighM = HIGH_M;
    private static volatile int speedKmh = -1;
    private static volatile long speedAt;
    private static volatile boolean speedValid;
    private static volatile long lastUse;
     
    private static volatile long holdUse;
    // The arrival handover and an active tunnel share this one sampler.
    // Six recent samples cover a slow render tick without retaining a trip.
    private static final long[] readings = new long[6];
    private static final int[] speeds = new int[6];
    private static final int[] gears = new int[6];
    private static volatile long gearUntil;
    private static Object reverseService;
    private static Method gearPMethod, reverseMethod;
    private static int nextRead;
    private static final long ARRIVAL_SAMPLE_MS = 250L;
    private static long rapidUntil;
    private static long zeroSince = -1L;
    private static volatile boolean samplerRunning;
    /** Sampler thread only: the cached binder proxy and its getter. */
    private static Object speedService;
    private static Method speedMethod;
    static final int PATH_AA = 1, PATH_CP = 2, PATH_STOCK_CLUSTER = 3, PATH_STOCK_MESSAGE = 4, PATH_STOCK_RESET = 5;
    private static final int MAX_SEQUENCE = 99999999;
    private static int z0;
    private static long windowAt;
    private static boolean windowValid;
    private static final int[][] LAST_TBT = new int[6][];
    private static int tbtSequence;
    private static int tbtGeneration;
    private static Method projectionRoute;

    private DanpungStandard() {
    }

    /** One sampler per process. A failed start is tried again on the next guidance output. */
    private static synchronized void startSampler() {
        if (samplerRunning) return;
        samplerRunning = true;
        try {
            Thread thread = new Thread(new DanpungStandard(), "danpung-arspeed");
            thread.setDaemon(true);
            thread.start();
        } catch (Throwable t) {
            samplerRunning = false;
        }
    }

    static synchronized boolean keepSampling(long now) {
        if ((cfgSpeed || cfgMediaFocus) && now - lastUse <= IDLE_MS) return true;
        if (now >= holdUse && now - holdUse <= IDLE_MS) return true;
        samplerRunning = false;
        return false;
    }

    /**
     * One read-only binder call every 2 s (250 ms during motion estimation), outside the lane lock. It stores the
     * speed, writes the arwin line when the window or its mode changes, and publishes sys.danpung.ar.aa|cp
     * for the control app. It sends nothing to the vehicle.
     */
    @Override
    public void run() {
        boolean released = false;
        try {
            String source = processSource();
            int lastMode = -1, lastWin = -1, lastGeneration = -1;
            long publishedAt = -1;
            while (true) {
                if (!keepSampling(SystemClock.elapsedRealtime())) {
                    released = true;
                    return;
                }
                int speed = readSpeed();
                long taken = SystemClock.elapsedRealtime();
                int gear = taken < gearUntil && speed >= 0 && speed <= 30 ? readGear() : -1;
                sample(speed, taken, gear);
                long now = SystemClock.elapsedRealtime();
                // Rapid sampling feeds local distance only. Manager IPC and
                // diagnostics retain their ordinary publication cadence.
                if (source != null && (publishedAt < 0 || now < publishedAt || now - publishedAt >= SAMPLE_MS)) {
                    publishedAt = now;
                    int[] pick = pick(now);
                    if (DanpungLog.metrics()) {
                        int generation = DanpungLog.generation();
                        if (generation != lastGeneration || pick[0] != lastMode || pick[1] != lastWin) {
                            lastGeneration = generation;
                            lastMode = pick[0];
                            lastWin = pick[1];
                            DanpungLane.metric(source, "arwin v=1 mode=" + pick[0] + " kmh=" + pick[2] + " win=" + pick[1]);
                        }
                    }
                    publish(source, now, pick);
                }
                synchronized (DanpungStandard.class) {
                    long waitAt = SystemClock.elapsedRealtime();
                    DanpungStandard.class.wait(waitAt < rapidUntil ? ARRIVAL_SAMPLE_MS : SAMPLE_MS);
                }
            }
        } catch (Throwable t) {
            // diagnostics and display only; a stale sample keeps the window of the last speed read
        } finally {
            if (!released) {
                synchronized (DanpungStandard.class) {
                    samplerRunning = false;
                }
            }
        }
    }

    /** v1;<elapsed s>;<mode>;<km/h>;<window>. sys.* is never persisted. A refused write changes nothing. */
    private static void publish(String source, long now, int[] pick) {
        try {
            SystemProperties.set(PUBLISH_PREFIX + source, "v1;" + (now / 1000L) + ";" + pick[0] + ";" + pick[2] + ";" + pick[1]);
        } catch (Throwable ignored) {
            // the app then shows no current value
        }
    }

    // Only requested by an AA short-turn candidate. Binder calls stay on the
    // existing speed worker, never under the output or sample lock.
    private static int readGear() {
        try {
            if (gearPMethod == null) gearPMethod = Class.forName("com.hkmc.micom.ISystemService")
                    .getMethod("getGearPStatus");
            if (!Integer.valueOf(0).equals(gearPMethod.invoke(speedService))) return 1;
            if (reverseService == null) {
                Object binder = Class.forName("android.os.ServiceManager").getMethod("getService", String.class)
                        .invoke(null, "com.hkmc.micom.pgs");
                if (binder == null) return -1;
                reverseMethod = Class.forName("com.hkmc.pgs.IPgsService").getMethod("isReverseStatus");
                reverseService = Class.forName("com.hkmc.pgs.IPgsService$Stub")
                        .getMethod("asInterface", Class.forName("android.os.IBinder")).invoke(null, binder);
            }
            return Boolean.FALSE.equals(reverseMethod.invoke(reverseService)) ? 0 : 2;
        } catch (Throwable unavailable) {
            reverseService = null;
            return -1;
        }
    }

    /** ISystemService.getVehicleSpeed(): the speed automotive-service received from MICOM. -1 when unreadable. */
    static int readSpeed() {
        try {
            Object service = speedService;
            Method method = speedMethod;
            if (service == null || method == null) {
                String name = (String) Class.forName("com.hkmc.Service").getField("SYSTEM_SERVICE").get(null);
                Object binder = Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, name);
                if (binder == null) return -1;
                service = Class.forName("com.hkmc.micom.ISystemService$Stub")
                        .getMethod("asInterface", Class.forName("android.os.IBinder")).invoke(null, binder);
                if (service == null) return -1;
                method = Class.forName("com.hkmc.micom.ISystemService").getMethod("getVehicleSpeed");
                speedService = service;
                speedMethod = method;
            }
            return ((Integer) method.invoke(service)).intValue();
        } catch (Throwable t) {
            speedService = null; // a dead service is looked up again on the next sample
            speedMethod = null;
            return -1;
        }
    }

    /** aa in GPM, cp in DiPO, null elsewhere (no line, no publication). The probe never initializes a class. */
    static String processSource() {
        if (hasClass("com.google.android.projection.sink.navigation.GpmNaviTBTManager")) return "aa";
        if (hasClass("com.daudio.app.dipo.e.u")) return "cp";
        return null;
    }

    private static boolean hasClass(String name) {
        try {
            Class.forName(name, false, DanpungStandard.class.getClassLoader());
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Active AR switch distance. Settings are cached for 2 s like DanpungLog.on(); the speed is the newest sample.
     * Any error reads as the default. A call from a guidance output keeps the speed sampler running.
     */
    public static int window() {
        return window(true);
    }

    /** active=false (the tbtout log) never starts the sampler, so a process without guidance makes no binder call. */
    static int window(boolean active) {
        try {
            long now = SystemClock.elapsedRealtime();
            refresh(now);
            if (active && (cfgSpeed || cfgMediaFocus)) {
                lastUse = now;
                if (!samplerRunning) startSampler();
            }
            return pick(now)[1];
        } catch (Throwable t) {
            return AR_DEFAULT;
        }
    }

    /** The 2 s settings cache shared by the window and the distance rounding; never starts the sampler. */
    private static void refresh(long now) {
        if (!windowValid || now < windowAt || now - windowAt >= AR_CACHE_MS) {
            loadConfig();
            windowAt = now;
            windowValid = true;
        }
    }

    static boolean rounding() {
        try {
            refresh(SystemClock.elapsedRealtime());
            return cfgRound;
        } catch (Throwable t) {
            return false;
        }
    }

    private static void loadConfig() {
        cfgRound = SystemProperties.getInt(ROUND_KEY, 0) == 1;
        cfgMediaFocus = SystemProperties.getInt(MEDIA_FOCUS, 0) == 1
                && SystemProperties.getInt("persist.danpung.media.autopopup", 0) == 1;
        int fixed = parseWindow(SystemProperties.getInt(AR_KEY, AR_DEFAULT));
        boolean speed = SystemProperties.getInt(SPEED_KEY, 0) == 1;
        int lowKmh = LOW_KMH, lowM = LOW_M, highKmh = HIGH_KMH, highM = HIGH_M;
        if (speed) {
            lowKmh = parseKmh(SystemProperties.getInt(LOW_KMH_KEY, LOW_KMH), LOW_KMH);
            lowM = parseMeters(SystemProperties.getInt(LOW_M_KEY, LOW_M), LOW_M);
            highKmh = parseKmh(SystemProperties.getInt(HIGH_KMH_KEY, HIGH_KMH), HIGH_KMH);
            highM = parseMeters(SystemProperties.getInt(HIGH_M_KEY, HIGH_M), HIGH_M);
        }
        cfgFixed = fixed;
        cfgLowKmh = lowKmh;
        cfgLowM = lowM;
        cfgHighKmh = highKmh;
        cfgHighM = highM;
        // An empty speed band cannot be interpolated: the fixed window applies.
        cfgSpeed = speed && lowKmh < highKmh;
    }

    static int parseWindow(int value) {
        return parseMeters(value, AR_DEFAULT);
    }

    static int parseMeters(int value, int fallback) {
        return value >= AR_MIN && value <= AR_MAX && value % AR_STEP == 0 ? value : fallback;
    }

    static int parseKmh(int value, int fallback) {
        return value >= 0 && value <= KMH_MAX && value % KMH_STEP == 0 ? value : fallback;
    }

    static int[] pick(long now) {
        if (!cfgSpeed) return new int[] {MODE_FIXED, cfgFixed, -1};
        long at = speedAt;
        int kmh = speedKmh;
        boolean valid = speedValid;
        int win = valid ? interpolate(kmh, cfgLowKmh, cfgLowM, cfgHighKmh, cfgHighM) : cfgLowM;
        if (!valid || now < at || now - at > STALE_MS) return new int[] {MODE_STALE, win, -1};
        return new int[] {MODE_SPEED, win, kmh};
    }

    /** Low point at and below lowKmh, high point at and above highKmh, linear between, rounded to 10 m. Integers only. */
    static int interpolate(int kmh, int lowKmh, int lowM, int highKmh, int highM) {
        if (kmh <= lowKmh) return lowM;
        if (kmh >= highKmh) return highM;
        int span = highKmh - lowKmh;
        int total = lowM * span + (highM - lowM) * (kmh - lowKmh); // meters x span, always >= 50 x span
        int win = (total * 2 + span * AR_STEP) / (span * AR_STEP * 2) * AR_STEP;
        return clamp(win, AR_MIN, AR_MAX);
    }

    /** One speed reading. A missing one keeps the older sample, which turns stale after 5 s but still sets the window. */
    static void sample(int kmh, long now) { sample(kmh, now, -1); }

    static synchronized void sample(int kmh, long now, int gear) {
        gears[nextRead] = gear;
        readings[nextRead] = now;
        speeds[nextRead] = kmh;
        if (++nextRead == readings.length) nextRead = 0;
        // Only actual, uninterrupted MICOM observations can prove a stop.
        // Keep AR's last usable speed on a failed read, but drop the proof.
        if (kmh != 0 || now < 0) zeroSince = -1L;
        else if (zeroSince < 0 || !speedValid || now < speedAt || now - speedAt > 2 * ARRIVAL_SAMPLE_MS)
            zeroSince = now;
        if (kmh < 0 || kmh >= KMH_INVALID) return;
        speedKmh = kmh;
        speedAt = now;
        speedValid = true;
    }

    // Don't reuse an earlier positive AR sample to move a stopped vehicle.
    // A failed read during arrival expires in two polls, not five seconds.
    static synchronized int arrivalSpeed(long now, long requested) {
        rapid(now);
        return speedValid && speedAt >= requested && speedAt <= now && now - speedAt <= 2 * ARRIVAL_SAMPLE_MS
                ? speedKmh : -1;
    }

    static synchronized void tunnelSamples(DanpungTunnelDistance distance, long now) {
        rapid(now);
        int at = nextRead;
        for (int i = 0; i < readings.length; i++) {
            if (readings[at] > 0 && readings[at] <= now) distance.sample(readings[at], speeds[at]);
            if (++at == readings.length) at = 0;
        }
    }

    // A failed gear/speed observation breaks the short-turn estimate. Do
    // not integrate a sample captured before the P/R probe was requested.
    static synchronized int nearSamples(DanpungTunnelDistance motion, long start, long now) {
        gearUntil = now + 750L;
        rapid(now);
        int gear = -1;
        int at = nextRead;
        for (int i = 0; i < readings.length; i++) {
            long timestamp = readings[at];
            if (timestamp > start && timestamp <= now) {
                gear = gears[at];
                if (gear != 0 || speeds[at] < 0 || speeds[at] > 30) return -1;
                motion.sample(timestamp, speeds[at]);
            }
            if (++at == readings.length) at = 0;
        }
        return gear;
    }

    private static void rapid(long now) {
        holdUse = now;
        boolean wake = rapidUntil <= now;
        rapidUntil = now + 750L;
        if (!samplerRunning) startSampler();
        else if (wake) DanpungStandard.class.notifyAll();
    }

    // Called with the sampler monitor held. A handler tick is not a sample.
    static long arrivalZeroStart(long now, long requested) {
        if (zeroSince < 0 || !speedValid || speedKmh != 0 || speedAt < requested
                || speedAt > now || now - speedAt > 2 * ARRIVAL_SAMPLE_MS) return -1L;
        // Even if the car was already at rest before the phone ended
        // guidance, start the proof at the first post-handover sample.
        if (zeroSince < requested) zeroSince = speedAt;
        return zeroSince;
    }

    static long arrivalSampleTime() { return speedAt; }

    static int holdSpeed(long now) {
        holdUse = now;
        if (!samplerRunning) startSampler();
        return speedNow(now);
    }

    /** The newest valid reading in km/h, or -1 when none is younger than STALE_MS. */
    static int speedNow(long now) {
        long at = speedAt;
        int kmh = speedKmh;
        if (!speedValid || now < at || now - at > STALE_MS) return -1;
        return kmh;
    }

    /** Test hook: forget the cached window. */
    static void resetWindow() {
        windowValid = false;
    }

    /** Test hook: forget the speed sample and the sampler state. */
    static synchronized void resetSpeed() {
        java.util.Arrays.fill(readings, 0L);
        nextRead = 0;
        speedValid = false;
        speedKmh = -1;
        speedAt = 0L;
        lastUse = 0L;
        holdUse = rapidUntil = gearUntil = 0L;
        zeroSince = -1L;
        samplerRunning = false;
    }

    static boolean samplerRunning() {
        return samplerRunning;
    }

    /** {display type, direction degrees, distance bar, side-street bits}; androidx type unknown (0). */
    static int[] format(int event, int side, int icon, int iconDirection, int meters) {
        return format(event, side, icon, iconDirection, meters, 0);
    }

    /**
     * As above with the androidx maneuver type of the validated current AA step, 0 when unknown
     * (legacy callbacks, CP, no rich scope). Only event 14 reads it: the native parser sends both
     * depart (1) and straight (36) as event 14, side 3.
     */
    static int[] format(int event, int side, int icon, int iconDirection, int meters, int type) {
        int win = window();
        return format(event, side, icon, iconDirection, meters, type, win, win);
    }

    private static int[] format(int event, int side, int icon, int iconDirection, int meters, int type, int win,
                                int scale) {
        if (event == 19) {
            return stock(side == 2 ? 113 : side == 1 ? 114 : 112, 0, icon, iconDirection, meters, win, scale);
        }
        if (meters < 0 || meters > win) return result(icon, iconDirection, 0);
        int bar = bar(meters, scale);
        boolean right = side == 2;
        boolean left = side == 1;
        switch (event) {
            case 14: // straight (androidx depart 1 and straight 36 both arrive as 14)

                // 0 m for 2 min 35 s while moving), 1 m and more is AR. Unknown (-1) is far above.
                if (type == 1 || meters == 0) return result(icon, iconDirection, 0);
                return stock(13, 0, icon, iconDirection, meters, win, scale);
            case 10: 
                return stock(13, 0, icon, iconDirection, meters, win, scale);
            case 2: // visual TBT compatibility only; never a lane recommendation
                return stock(13, right ? 90 : left ? 270 : 0, icon, iconDirection, meters, win, scale);
            case 3:
                if (right || left) return stock(13, right ? 45 : 315, icon, iconDirection, meters, win, scale);
                break;
            case 4:
                if (right || left) return stock(13, right ? 90 : 270, icon, iconDirection, meters, win, scale);
                break;
            case 5:
                if (right || left) return stock(13, right ? 135 : 225, icon, iconDirection, meters, win, scale);
                break;
            case 6:
                return stock(31, right ? 90 : 270, icon, iconDirection, meters, win, scale);
            case 7: // ON_RAMP: slight turn into highway ramp (straight when side unspecified)
                return stock(13, right ? 45 : left ? 315 : 0, icon, iconDirection, meters, win, scale);
            case 9:
                if (right || left) return stock(25, right ? 90 : 270, icon, iconDirection, meters, win, scale);
                break;
            case 8:
                if (right || left) return stock(right ? 17 : 18, right ? 90 : 270, icon, iconDirection, meters, win, scale);
                break;
            case 12: case 13: {
                // The AR roundabout type follows the big-arrow icon, never the legacy side.
                // The native parser reports a right-hand-traffic CCW roundabout (androidx
                // 34/35) as TurnSide LEFT, and the KR GPM draws event 13 with the side-blind
                // 0x60..0x6a family (CCW). 32 = 'EXIT ROUNABOUT Trs RIGHT' (CCW),
                // 33 = 'EXIT ROUNDABOUT Trs LEFT' (CW); event 12 keeps GPM's own 0x20/0x21.
                boolean leftTraffic = icon == 33 || (icon >= 0xc0 && icon <= 0xca);
                return stock(leftTraffic ? 33 : 32, iconDirection, icon, iconDirection, meters, win, scale);
            }
            default:
                break;
        }
        return result(icon, iconDirection, bar);
    }

    static int[] stock(int standardType, int directionDegrees, int projectionIcon,
                       int projectionDegrees, int exactMeters) {
        int win = window();
        return stock(standardType, directionDegrees, projectionIcon, projectionDegrees, exactMeters, win, win);
    }

    private static int[] stock(int standardType, int directionDegrees, int projectionIcon,
                               int projectionDegrees, int exactMeters, int win, int scale) {
        if (standardType == 3) return result(3, 0, 0); // explicit arrived state
        if (standardType >= 112 && standardType <= 114) {
            if (exactMeters >= 0 && exactMeters < 20) return result(3, 0, 0);
            return result(standardType, 0, 0);
        }
        if (exactMeters < 0 || exactMeters > win) return result(projectionIcon, projectionDegrees, 0);
        int angle = ((directionDegrees % 360) + 360) % 360;
        return result(standardType, angle, bar(exactMeters, scale));
    }

    /** The gauge for an output that keeps its icon outside the AR window: 0 there, never a pinned bar. */
    static int gauge(int exactMeters) {
        int win = window();
        return gauge(exactMeters, win, win);
    }

    private static int gauge(int exactMeters, int win, int scale) {
        return exactMeters < 0 || exactMeters > win ? 0 : bar(exactMeters, scale);
    }

    static final int HOLD_RISE_M = 50;
    static final long HOLD_MAX_MS = 600000L;
    private static final Object HOLD = new Object(); // leaf lock, never held around another lock
    private static boolean held;
    private static long heldAt;
    private static int heldStep, heldType, heldDirection, heldIcon, heldMin;
    private static int heldSpeedWindow;
    /** Test and diagnostics: outputs kept by the hold outside the window since the last test reset. */
    static int holdKept;

    static int[] formatHeld(int event, int side, int icon, int iconDirection, int meters, int type) {
        if (event == 19 && DanpungTurn.arrivalOnEnd) {
            releaseHold();
            return result(side == 2 ? 113 : side == 1 ? 114 : 112, 0, 0);
        }
        int win = window(); // every output keeps the sampler and the arwin trace alive, also while held
        int[] normal = format(event, side, icon, iconDirection, meters, type, win, win);
        int[] out = hold(0, icon, normal, format(event, side, icon, iconDirection, meters, type, ((z0 - 1) >>> 1), win),
                format(event, side, icon, iconDirection, meters, type, -1, win), meters, win);
        return DanpungTrapBar.pairWarning(DanpungTrapBar.PATH_AA, out, meters);
    }

    static int[] stockHeld(int step, int standardType, int directionDegrees, int projectionIcon,
                           int projectionDegrees, int exactMeters) {
        int win = window();
        int[] normal = stock(standardType, directionDegrees, projectionIcon, projectionDegrees, exactMeters, win, win);
        int[] out = hold(step, projectionIcon, normal,
                stock(standardType, directionDegrees, projectionIcon, projectionDegrees, exactMeters, ((z0 - 1) >>> 1), win),
                stock(standardType, directionDegrees, projectionIcon, projectionDegrees, exactMeters, -1, win),
                exactMeters, win);
        return DanpungTrapBar.pairWarning(DanpungTrapBar.PATH_CP, out, exactMeters);
    }

    static int[] gaugeHeld(int step, int shape, int direction, int projection, int side, int exactMeters) {
        int win = window();
        int[] out = hold(step, projection, new int[] {shape, direction, gauge(exactMeters, win, win), side},
                new int[] {shape, direction, gauge(exactMeters, ((z0 - 1) >>> 1), win), side},
                new int[] {shape, direction, 0, side}, exactMeters, win);
        return DanpungTrapBar.pairWarning(DanpungTrapBar.PATH_CP, out, exactMeters);
    }

    /** A CP step key from the RouteGuidance component and the current maneuver index; never 0. */
    static int cpStep(int component, int index) {
        return 1 + (((component & 0x7fff) << 16) | (index & 0xffff));
    }

    /** normal = against the window, wide = the same step inside any window, outside = outside every window. */
    private static int[] hold(int step, int icon, int[] normal, int[] wide, int[] outside, int meters, int win) {
        synchronized (HOLD) {
            if (meters < 0 || sameOutput(wide, outside)) { // no window decision for this output
                held = false;
                return noted(normal, meters, win);
            }
            long now = SystemClock.elapsedRealtime();
            boolean same = held && step == heldStep && wide[0] == heldType && wide[1] == heldDirection
                    && icon == heldIcon && meters <= heldMin + HOLD_RISE_M && now >= heldAt && now - heldAt <= HOLD_MAX_MS;
            if (!same && meters > win) {
                held = false;
                return noted(normal, meters, win);
            }
            if (!same) {
                heldStep = step;
                heldType = wide[0];
                heldDirection = wide[1];
                heldIcon = icon;
                heldMin = meters;
                held = true;
            } else if (meters < heldMin) heldMin = meters;
            heldAt = now;
            // Speed selects AR entry. Once in AR the distance scale belongs to this maneuver:
            
            if (!cfgSpeed) heldSpeedWindow = 0;
            else if (!same || heldSpeedWindow == 0) heldSpeedWindow = win;
            int[] out = meters <= win ? normal : wide;
            if (heldSpeedWindow > 0 && out[2] > 0) out[2] = bar(meters, heldSpeedWindow);
            if (meters > win) {
                holdKept = holdKept >= MAX_SEQUENCE ? 1 : holdKept + 1;
            }
            
            return noted(out, meters, heldSpeedWindow > 0 ? heldSpeedWindow : win);
        }
    }

    private static boolean noteSet;
    private static int noteType, noteTbt, noteTrap;

    /** Under HOLD: out is what the formatter returns; scale is the window its TBT bar was computed over. */
    private static int[] noted(int[] out, int meters, int scale) {
        noteType = out[0];
        noteTbt = out[2];
        noteTrap = out[2] > 0 ? trapBar(meters, scale) : 0;
        noteSet = true;
        return out;
    }

    static int trapFor(int type, int bar) {
        if (bar <= 0) return bar;
        synchronized (HOLD) {
            if (!noteSet) return bar;
            noteSet = false;
            return type == noteType && bar == noteTbt ? noteTrap : bar;
        }
    }

    /** Four-int outputs; a plain loop (no library call in the hold path). */
    private static boolean sameOutput(int[] a, int[] b) {
        if (a.length != b.length) return false;
        for (int i = 0; i < a.length; i++) if (a[i] != b[i]) return false;
        return true;
    }

    public static void releaseHold() {
        synchronized (HOLD) {
            held = false;
        }
    }

    /** Test hook: no hold and a zero counter. */
    static void resetHold() {
        synchronized (HOLD) {
            held = false;
            heldAt = 0L;
            heldStep = 0;
            heldType = 0;
            heldDirection = 0;
            heldIcon = 0;
            heldMin = 0;
            holdKept = 0;
            noteSet = false;
            noteType = noteTbt = noteTrap = 0;
        }
    }

    static boolean holding() {
        synchronized (HOLD) {
            return held;
        }
    }

    static void holdIdentity(int[] key) {
        synchronized (HOLD) {
            key[0] = held ? 1 : 0;
            key[1] = held ? heldStep : 0;
            key[2] = held ? heldType : 0;
            key[3] = held ? heldDirection : 0;
            key[4] = held ? heldIcon : 0;
        }
    }

    /** The bar against the current window (tests and callers outside the formatter). */
    static int bar(int exactMeters) {
        return bar(exactMeters, window(false));
    }

    static int bar(int exactMeters, int win) {
        if (exactMeters < 0 || win <= 0) return 0;
        int level = exactMeters >= win ? 9 : exactMeters * 10 / win; // here 0 <= d < W <= 1000, no overflow
        return 10 * (level < 1 ? 1 : level > 9 ? 9 : level);
    }

    static int trapBar(int exactMeters, int win) {
        if (exactMeters <= 0 || win <= 0) return 0;
        int level = exactMeters >= win ? 9 : exactMeters * 10 / win; // here 0 < d < W <= 1000, no overflow
        return 10 * ((level > 9 ? 9 : level) + 1);
    }

    public static float shownDistance(float distance, int unit) {
        rawDistance = distance;
        rawUnit = unit;
        lastShownUnit = unit;
        try {
            int[] shown = shown(distance, unit, rounding());
            if (shown == null) return distance;
            lastShownUnit = shown[0];
            return shown[0] == UNIT_KM ? shown[1] / 10f : (float) shown[1];
        } catch (Throwable t) {
            lastShownUnit = unit;
            return distance;
        }
    }

    /**
     * The unit to send with shownDistance(distance, unit); the hooks call it right after that call. It returns the unit
     * decided there, so value and unit come from one setting read: the 2 s settings cache can reload between the two
     * calls, and with the setting just toggled 960 m would otherwise go out as 1.0 with unit m (or 960 with unit km).
     * The arguments are the hook's register pair and are not read again.
     */
    public static int shownUnit(float distance, int unit) {
        return lastShownUnit;
    }

    /** The unit shownDistance decided with its value (one caller per process, as rawDistance). */
    private static int lastShownUnit;

    /**
     * The raw arguments of the last shownDistance call. DiPO hands the same registers to its HUD distance after the
     * main call; the hook puts these back first, so the HUD split (hud(), km from 1,000 m) starts from the phone.
     * One caller per process: DiPO's owned update method is synchronized, GPM's runs under the DanpungLane monitor.
     */
    private static float rawDistance;
    private static int rawUnit;

    public static float rawDistance() {
        return rawDistance;
    }

    public static int rawUnit() {
        return rawUnit;
    }

    /**
     * {unit, value} with dist_round on: unit 0 with whole meters, unit 1 with tenths of a km; null keeps the input.
     * The rules (and the 1,000 m km switch that ignores dist_round) live in shown(distance, unit, round) and the
     * HUD split in hud(distance, unit), both at the end of this class so the line anchors above stay put.
     * Float and int arithmetic only (no long, double or library call, no lookup table, no static initializer).
     */
    static int[] shown(float distance, int unit) {
        return shown(distance, unit, true);
    }

    // Examples with dist_round on: 264 m -> 260 m, 550 m -> 600 m, 960 m -> 1.0 km, 1,440 m -> 1.4 km.
    // With dist_round off: 960 m stays 960 m, 999.9 m shows 999 m, 1,000 m -> 1.0 km, 4,900 m -> 4.9 km.
    // HUD SubInfo2C {unit, decimal, whole}: 999 m keeps the OEM split, 4,900 m -> {1, 9, 4}, 5,900 m -> {1, 9, 5}.
    // Only the km switch and its tenth are shared by the main TBT and the HUD; dist_round never rounds the HUD.
    // Imperial and unknown units, zero, negative, NaN and infinity keep the phone's value everywhere.

    // Resolve a local fallback only after an explicit refusal. Callers recheck
    // their own lease after reflection, immediately before the synchronous write.
    static Method localClearTarget(Object cluster) throws NoSuchMethodException {
        return cluster.getClass().getMethod("updateTBTInfo", Integer.TYPE, Integer.TYPE, Float.TYPE,
                Float.TYPE, Integer.TYPE, Integer.TYPE, Integer.TYPE, Integer.TYPE, Integer.TYPE);
    }

    static void clearLocally(Method target, Object cluster) throws Exception {
        target.invoke(cluster, 0, 0, 0f, 0f, -1, 0, 0, 0, -1);
    }

    // A single primary writer per projection process. Only a confirmed write
    // can publish the cue to another thread. Issuing a formatter call, parsing
    // a later turn or receiving a rejected output never changes popup policy.
    private static volatile String focusedReceipt;
    private static float proposedDirection;
    private static int focusedType;
    private static float focusedDirection, focusedDistance;

    static int focusMeters(int kmh) {
        if (kmh < 0 || kmh >= KMH_INVALID) return 80;
        return Math.min(500, Math.max(30, (kmh * 20 + 8) / 9)); // ceil(8 seconds)
    }

    private static void confirmFocus(int role, int type) {
        if (!cfgMediaFocus) { focusedReceipt = null; return; }
        try {
            long now = SystemClock.elapsedRealtime();
            float m = rawDistance == 0f && (rawUnit == UNIT_M || rawUnit == UNIT_KM)
                    ? 0f : meters(rawDistance, rawUnit);
            // Type 13 with a zero bearing is straight; AR icons for forks,
            // U turns and roundabouts retain their own type codes.
            boolean arrival = type == 3 || (type >= 112 && type <= 114 && m >= 0 && m <= 60);
            boolean turning = (DanpungTrapBar.arType(type) && (type != 13 || proposedDirection != 0f))
                    || type == 66 || type == 71 || type == 173 || type == 174;
            int speed = speedNow(now);
            boolean stopped = speed == 0 && focusedReceipt != null && type == focusedType
                    && proposedDirection == focusedDirection && m <= focusedDistance + 10;
            boolean near = arrival || (turning && m >= 0 && (m <= focusMeters(speed) || stopped));
            focusedType = type;
            focusedDirection = proposedDirection;
            focusedDistance = m;
            focusedReceipt = near ? DanpungMainOwner.activeToken(role) : null;
        } catch (Throwable unavailable) { focusedReceipt = null; }
    }

    static boolean mediaFocus(int role, long now) {
        try {
            if (DanpungMainOwner.arrivalFocus(role, now) || DanpungTrapBar.warningActive(role)) return true;
            String token = focusedReceipt;
            DanpungMainOwner.Receipt current = DanpungMainOwner.currentReceipt(role, token, now);
            return current != null && now - current.stamp <= HOLD_MAX_MS;
        } catch (Throwable unavailable) { return false; }
    }

    /** Called by the two successful primary paths only. A formatter or failed Binder call has no lease. */
    public static void barAa(int type, int bar) {
        confirmFocus(DanpungTrapBar.PATH_AA, type);
        DanpungTrapBar.ours(DanpungTrapBar.PATH_AA, type, trapFor(type, bar));
    }

    public static void barCp(int type, int bar) {
        confirmFocus(DanpungTrapBar.PATH_CP, type);
        DanpungTrapBar.ours(DanpungTrapBar.PATH_CP, type, trapFor(type, bar));
    }

    public static void tbtAa(int type, int side, float direction, float distance, int a5, int a6,
                             int unit, int bar, int error) {
        proposedDirection = direction;
        if (a5 == -1) focusedReceipt = null;
        if (a5 == -1) DanpungTrapBar.ours(DanpungTrapBar.PATH_AA, 0, 0);
        tbt("aa", PATH_AA, type, side, direction, distance, a5, a6, unit, bar, error);
    }

    public static void tbtCp(int type, int side, float direction, float distance, int a5, int a6,
                             int unit, int bar, int error) {
        proposedDirection = direction;
        if (a5 == -1) focusedReceipt = null;
        if (a5 == -1) DanpungTrapBar.ours(DanpungTrapBar.PATH_CP, 0, 0);
        tbt("cp", PATH_CP, type, side, direction, distance, a5, a6, unit, bar, error);
    }

    public static void tbtStock(int type, int side, float direction, float distance, int a5, int a6,
                                int unit, int bar, int error) {
        try { DanpungStockCluster.liveTbt(type, false); } catch (Throwable ignored) { }
        stockTbt(PATH_STOCK_CLUSTER, type, side, direction, distance, a5, a6, unit, bar, error);
    }

    public static void tbtStockMessage(int type, int side, float direction, float distance, int a5, int a6,
                                       int unit, int bar, int error) {
        try { DanpungStockCluster.liveTbt(type, true); } catch (Throwable ignored) { }
        stockTbt(PATH_STOCK_MESSAGE, type, side, direction, distance, a5, a6, unit, bar, error);
    }

    public static void tbtStockReset(int type, int side, float direction, float distance, int a5, int a6,
                                     int unit, int bar, int error) {
        try { DanpungStockCluster.invalidate(); } catch (Throwable ignored) { }
        try {
            if (!DanpungLog.on()) return;
            synchronized (LAST_TBT) {
                LAST_TBT[PATH_STOCK_CLUSTER] = null;
                LAST_TBT[PATH_STOCK_MESSAGE] = null;
                LAST_TBT[PATH_STOCK_RESET] = null;
            }
            stockTbt(PATH_STOCK_RESET, type, side, direction, distance, a5, a6, unit, bar, error);
        } catch (Throwable ignored) {
            // diagnostics only
        }
    }

    private static void stockTbt(int path, int type, int side, float direction, float distance, int a5, int a6,
                                 int unit, int bar, int error) {
        try {
            if (!DanpungLog.on() || projection()) return;
            tbt("stocknavi", path, type, side, direction, distance, a5, a6, unit, bar, error);
        } catch (Throwable ignored) {
            // diagnostics only; an unreadable route owner logs nothing
        }
    }

    /** The route owner (V039 b.i, V040 NaviConfig) exists only in the stock navigation process, the only caller of this path (and DanpungTrapBar). */
    static boolean projection() throws Exception {
        if (DanpungLane.projForTest != null) return DanpungLane.projForTest.booleanValue();
        Method method = projectionRoute;
        if (method == null) {
            method = DanpungLane.naviProjectionRoute();
            projectionRoute = method;
        }
        return ((Boolean) method.invoke(null)).booleanValue();
    }

    private static void tbt(String source, int path, int type, int side, float direction, float distance,
                            int a5, int a6, int unit, int bar, int error) {
        try {
            if (!DanpungLog.metrics()) return;
            int[] line = {clamp(type, -1, 65535), clamp(side, -1, 65535), rounded(direction, 1f, 3600),
                    rounded(distance, 10f, 100000000), clamp(a5, -65536, 65536), clamp(a6, -65536, 65536),
                    clamp(unit, -1, 255), clamp(bar, -1, 255), clamp(error, -16, 16)};
            int sequence;
            synchronized (LAST_TBT) { // leaf lock: the note below runs outside it
                int generation = DanpungLog.generation();
                if (generation != tbtGeneration) { // a new log start records the current arguments once
                    tbtGeneration = generation;
                    Arrays.fill(LAST_TBT, null);
                }
                if (Arrays.equals(line, LAST_TBT[path])) return;
                LAST_TBT[path] = line;
                tbtSequence = tbtSequence >= MAX_SEQUENCE ? 1 : tbtSequence + 1;
                sequence = tbtSequence;
            }
            DanpungLane.metric(source, "tbtout v=1 seq=" + sequence + " path=" + path + " type=" + line[0]
                    + " side=" + line[1] + " dir=" + line[2] + " d10=" + line[3] + " a5=" + line[4]
                    + " a6=" + line[5] + " unit=" + line[6] + " bar=" + line[7] + " err=" + line[8]
                    + " win=" + window(false));
        } catch (Throwable ignored) {
            // diagnostics only
        }
    }

    private static int rounded(float value, float scale, int maximum) {
        if (Float.isNaN(value) || Float.isInfinite(value)) return -1;
        return clamp(Math.round(value * scale), -1, maximum);
    }

    static int clamp(int value, int minimum, int maximum) {
        return value < minimum ? minimum : value > maximum ? maximum : value;
    }

    private static int[] result(int type, int direction, int bar) {
        return new int[] {type, direction, bar, type < 64 ? 0 : 65535};
    }

    // a trap-bar lease the stock trap hooks hand the record to DanpungTrapBar, which may put our bar into it). Lines go to logcat
    // only (tag DanpungLane, the filter's nav stream with its per-minute hud quota), never to the app's own 512 KiB
    // danpung-lane.log, where they would push out tbtout and cplabel; only while the log switch is on. Stock lines carry proj (1 = the
    // upstream projection gate is active, 0 = not, -1 unreadable) and are written whether or not stock is muted: the
    // trap record, PE03/PE12 and CluDataNew_14 are not projection-gated.
    // Rate: one line per key only when its numbers change, at most one per HUD_MIN_MS; a change inside that window is
    // counted (skip=) and the next call after it writes the newest numbers. No timer: the last held change can be lost.
    // No text: TurnListNew carries a UTF-16 road name from byte 5, so only its length and bytes 0..4 are kept; PE03/PE12
    // bytes are logged whenever persist.danpung.log=1 (DanpungLog.on()). updateTBTSubInfo2 is not hooked:
    // the service body is empty on this firmware, nothing it carries reaches the cluster or the HUD.

    static final long HUD_MIN_MS = 200L;
    /** hudtrap path: 1 aa, 2 cp (ours, for the trap-bar overlay D4b), 3..6 stock (see the hook list). */
    static final int TRAP_AA = 1, TRAP_CP = 2, TRAP_STOCK = 3, TRAP_MESSAGE = 4, TRAP_MESSAGE17 = 5, TRAP_RESET17 = 6;
    /** hudturn and hudpe path: 1 aa, 2 cp, 3 stock e/a.sendClusterData, 8 stock NativeCall.sendClusterParser. */
    static final int HUD_SEND = 3, HUD_PARSER = 8;
    /** hudsub2c path: 1 aa, 2 cp, 4 stock message/a.b 0x17ea. hudremain and hudint path 4. */
    static final int HUD_MESSAGE = 4;
    static final int MSG_REMAIN = 0x17e6, MSG_SUB2C = 0x17ea;
    /**
     * The other types stock message/a.b handles (its packed-switch 0x17e4..0x17ec; 0x17e7, 0x17e8, 0x17eb and anything
     * outside return at once): CluDataNew_14, theme, warning distance 2, ISLA add. One hudint key each.
     */
    static final int[] MSG_INT = {0x17e4, 0x17e5, 0x17e9, 0x17ec};
    /** NavigationCluster$NaviTbtTrapInfo field order; updateTBTTrapInfo's 17 ints are the first 17 (stock message/a.i). */
    static final String[] TRAP_FIELDS = {"fixedSpeed", "mobileSpeed", "overSpeedAlarm", "redlineSpeed", "nonSpeed",
            "warningZone", "curveWarning", "mergeWarning", "tollGateCurrency", "tollGate", "displayTG", "barGraphLevel",
            "speedLimit", "busSpeed", "speedLimitType", "speedLimitUnit", "speedInfoType", "warningZone2", "warningZone3",
            "warningZone4", "displayCountry", "cameraSafetyAlert"};
    // Keys: trap 0..6 (by path), turn 7..15 (by path), pe 16..19, sub2c 20..24 (by path), remain 25, int 26..29 (by type).
    private static final int K_TRAP = 0, K_TURN = 7, K_PE = 16, K_SUB2C = 20, K_REMAIN = 25, K_INT = 26, K_COUNT = 30;
    private static final int[][] LAST_HUD = new int[K_COUNT][];
    private static final long[] HUD_AT = new long[K_COUNT];
    private static final int[] HUD_SKIP = new int[K_COUNT];
    private static int hudSequence, hudGeneration;
    private static Class<?> trapClass;
    private static Field[] trapFields;

    public static void hudTrapStock(Object record) {
        stockTrap(TRAP_STOCK, record);
    }

    /** Stock message/a.i([B)V, updateTBTTrapInfoNew; as hudTrapStock. */
    public static void hudTrapMessage(Object record) {
        stockTrap(TRAP_MESSAGE, record);
    }

    public static int hudTrapMessage17(int a0, int a1, int a2, int a3, int a4, int a5, int a6, int a7, int a8, int a9,
                                       int a10, int a11, int a12, int a13, int a14, int a15, int a16) {
        int[] values = {a0, a1, a2, a3, a4, a5, a6, a7, a8, a9, a10, a11, a12, a13, a14, a15, a16};
        hudTrap("stocknavi", TRAP_MESSAGE17, values);
        return DanpungTrapBar.stock17(values);
    }

    /** Stock NaviSpecialReceiver.onReceive, updateTBTTrapInfo(17 ints) on media unmount; remembered, never changed. */
    public static void hudTrapReset17(int a0, int a1, int a2, int a3, int a4, int a5, int a6, int a7, int a8, int a9,
                                      int a10, int a11, int a12, int a13, int a14, int a15, int a16) {
        int[] values = {a0, a1, a2, a3, a4, a5, a6, a7, a8, a9, a10, a11, a12, a13, a14, a15, a16};
        hudTrap("stocknavi", TRAP_RESET17, values);
        DanpungTrapBar.stockReset(values);
    }

    private static void stockTrap(int path, Object record) {
        int[] values = trapValues(record);
        // Record the unchanged stock values before applying any leased bar.
        hudTrap("stocknavi", path, values);
        DanpungTrapBar.stockRecord(record, values);
    }

    /** Publish a layout only after all field lookups for this OEM class succeed. */
    private static Field[] trapLayout(Class<?> type) throws NoSuchFieldException {
        synchronized (TRAP_FIELDS) {
            if (trapClass != type) {
                Field[] found = new Field[TRAP_FIELDS.length];
                for (int i = 0; i < found.length; i++) found[i] = type.getField(TRAP_FIELDS[i]);
                trapFields = found;
                trapClass = type;
            }
            return trapFields;
        }
    }

    // Keep the reflecting caller the same for reads and writes on a cached Field.
    static void fillTrap(Object record, int[] values) throws Exception {
        Field[] fields = trapLayout(record.getClass());
        for (int i = 0; i < fields.length; i++) fields[i].setInt(record, values[i]);
    }

    static void setTrapBar(Object record, int bar) throws Exception {
        trapLayout(record.getClass())[DanpungTrapBar.BAR_INDEX].setInt(record, bar);
    }

    /** The 22 int fields of a trap record by name, or null when any of them cannot be read. */
    static int[] trapValues(Object record) {
        try {
            if (record == null) return null;
            Field[] fields = trapLayout(record.getClass());
            int[] out = new int[fields.length];
            for (int i = 0; i < out.length; i++) out[i] = fields[i].getInt(record);
            return out;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * One hudtrap line: n = 22 for a record, 17 for the int call (f17..f21 = -1), 0 for an unreadable record. Paths 1
     * and 2 are for our own trap output (D4b), which calls this with its source.
     */
    static void hudTrap(String source, int path, int[] values) {
        try {
            if (!DanpungLog.on()) return;
            int n = values == null ? 0 : Math.min(values.length, TRAP_FIELDS.length);
            int[] line = new int[TRAP_FIELDS.length + 2];
            line[0] = n;
            for (int i = 0; i < TRAP_FIELDS.length; i++) line[i + 1] = i < n ? clamp(values[i], -99999999, 99999999) : -1;
            hud(source, K_TRAP + path, "hudtrap", path, line);
        } catch (Throwable ignored) {
            // diagnostics only
        }
    }

    /** Stock e/a.sendClusterData updateTPTurnListNew. */
    public static void hudTurnStock(byte[] frame) {
        turn("stocknavi", HUD_SEND, frame);
    }

    public static void hudTurnParser(byte[] frame) {
        turn("stocknavi", HUD_PARSER, frame);
    }

    public static void hudTurnCp(byte[] frame) {
        try { DanpungResend.f2Cp(frame); } catch (Throwable ignored) { }
        turn("cp", PATH_CP, frame);
    }

    public static void hudTurnAa(byte[] frame) {
        try { DanpungResend.f2Aa(frame); } catch (Throwable ignored) { }
        turn("aa", PATH_AA, frame);
    }

    /** len and bytes 0..4 only: from byte 5 the frame holds a UTF-16LE road name, never read here. */
    private static void turn(String source, int path, byte[] frame) {
        try {
            if (!DanpungLog.on()) return;
            int[] line = new int[7];
            line[0] = frame == null ? 0 : Math.min(frame.length, 255);
            for (int i = 0; i < 5; i++) line[i + 1] = frame != null && i < frame.length ? frame[i] & 255 : -1;
            hud(source, K_TURN + path, "hudturn", path, line);
        } catch (Throwable ignored) {
            // diagnostics only
        }
    }

    /** Stock e/a.sendClusterData updateHuCluPE03. */
    public static void hudPe03Stock(byte[] data) {
        pe(HUD_SEND, 3, data);
    }

    /** Stock e/a.sendClusterData updateHuCluPE12. */
    public static void hudPe12Stock(byte[] data) {
        pe(HUD_SEND, 12, data);
    }

    /** Stock NativeCall.sendClusterParser updateHuCluPE03. */
    public static void hudPe03Parser(byte[] data) {
        pe(HUD_PARSER, 3, data);
    }

    /** Stock NativeCall.sendClusterParser updateHuCluPE12. */
    public static void hudPe12Parser(byte[] data) {
        pe(HUD_PARSER, 12, data);
    }

    /** Eight bytes at most (the service buffer); logged whenever DanpungLog.on() (persist.danpung.log=1). */
    private static void pe(int path, int id, byte[] data) {
        try {
            if (!DanpungLog.on()) return;
            boolean bytes = detail();
            int[] line = new int[11];
            line[0] = id;
            line[1] = data == null ? 0 : Math.min(data.length, 8);
            for (int i = 0; i < 8; i++) line[i + 2] = bytes && data != null && i < line[1] ? data[i] & 255 : -1;
            hud("stocknavi", K_PE + (path == HUD_SEND ? 0 : 2) + (id == 3 ? 0 : 1), "hudpe", path, line);
        } catch (Throwable ignored) {
            // diagnostics only
        }
    }

    /** DiPO u.sendHudDist updateTBTSubInfo2C arguments. */
    public static void hud2cCp(int a0, int a1, int a2, int a3, int a4, int a5, int a6, int a7, int a8) {
        sub2c("cp", PATH_CP, a0, a1, a2, a3, a4, a5, a6, a7, a8);
    }

    /** GPM sendHudDist updateTBTSubInfo2C arguments. */
    public static void hud2cAa(int a0, int a1, int a2, int a3, int a4, int a5, int a6, int a7, int a8) {
        sub2c("aa", PATH_AA, a0, a1, a2, a3, a4, a5, a6, a7, a8);
    }

    private static void sub2c(String source, int path, int a0, int a1, int a2, int a3, int a4, int a5, int a6, int a7, int a8) {
        try {
            if (!DanpungLog.on()) return;
            ints(source, K_SUB2C + path, "hudsub2c", path, new int[] {a0, a1, a2, a3, a4, a5, a6, a7, a8}, 9, 0);
        } catch (Throwable ignored) {
            // diagnostics only
        }
    }

    /**
     * Stock message/a.b(I[I[D[String) at entry, except 0x17e9 recorded after the OEM range call returns.
     * (RemainDis and SubInfo2C are muted
     * while projecting, the other types pass): 0x17e6 hudremain, 0x17ea hudsub2c path 4, MSG_INT hudint (a key per
     * type), anything stock does not handle nothing.
     */
    public static void hudMsgStock(int type, int[] values) {
        try {
            // The factory method has already returned. Logging is optional.
            if (type == 0x17e9) DanpungTrapBar.warningDistance(values);
            if (!DanpungLog.on()) return;
            if (type == MSG_REMAIN) {
                int[] line = new int[5];
                for (int i = 0; i < 4; i++) line[i] = values != null && i < values.length ? clamp(values[i], -99999999, 99999999) : -1;
                hud("stocknavi", K_REMAIN, "hudremain", HUD_MESSAGE, line);
            } else if (type == MSG_SUB2C) {
                ints("stocknavi", K_SUB2C + HUD_MESSAGE, "hudsub2c", HUD_MESSAGE, values, 9, 0);
            } else {
                for (int k = 0; k < MSG_INT.length; k++)
                    if (MSG_INT[k] == type) ints("stocknavi", K_INT + k, "hudint", HUD_MESSAGE, values, 10, type);
            }
        } catch (Throwable ignored) {
            // diagnostics only
        }
    }

    /** a0.. from values, -1 past its end; hudint also carries the message type and the real length n. */
    private static void ints(String source, int key, String marker, int path, int[] values, int width, int type) {
        int[] line = new int[width + 3];
        line[0] = clamp(type, 0, 65535);
        line[1] = values == null ? 0 : Math.min(values.length, 16);
        for (int i = 0; i < width; i++)
            line[i + 2] = values != null && i < values.length ? clamp(values[i], -99999999, 99999999) : -1;
        hud(source, key, marker, path, line);
    }

    /** Always on whenever DanpungLog.on() (persist.danpung.log == 1). */
    static boolean detail() {
        return DanpungLog.on();
    }

    /** proj for a stock line: 1, 0, or -1 when unreadable; -1 for our own sources. */
    private static int hudProjection(String source) {
        if (!"stocknavi".equals(source)) return -1;
        try {
            return projection() ? 1 : 0;
        } catch (Throwable t) {
            return -1;
        }
    }

    // Each caller owns a fresh numeric snapshot. The final slot holds the projection
    // state for deduplication. Never retain the OEM array or format a rejected row.
    private static void hud(String source, int key, String marker, int path, int[] line) {
        try {
            if (!DanpungLog.on()) return;
            int proj = hudProjection(source);
            line[line.length - 1] = proj;
            int sequence, skipped;
            synchronized (LAST_HUD) { // leaf lock: the note below runs outside it
                int generation = DanpungLog.generation();
                if (generation != hudGeneration) { // a new log start records the current numbers once
                    hudGeneration = generation;
                    Arrays.fill(LAST_HUD, null);
                    Arrays.fill(HUD_SKIP, 0);
                }
                if (Arrays.equals(line, LAST_HUD[key])) return;
                long now = SystemClock.elapsedRealtime();
                if (LAST_HUD[key] != null && now >= HUD_AT[key] && now - HUD_AT[key] < HUD_MIN_MS) {
                    if (HUD_SKIP[key] < 9999) HUD_SKIP[key]++;
                    return;
                }
                LAST_HUD[key] = line;
                HUD_AT[key] = now;
                skipped = HUD_SKIP[key];
                HUD_SKIP[key] = 0;
                hudSequence = hudSequence >= MAX_SEQUENCE ? 1 : hudSequence + 1;
                sequence = hudSequence;
            }
            if (!DanpungLog.on()) return;
            StringBuilder text = new StringBuilder(224);
            text.append(DanpungLane.stamp()).append(" src=").append(source).append(' ').append(marker)
                    .append(" v=1 seq=").append(sequence).append(" path=").append(path);
            if (key == K_REMAIN) {
                text.append(" dist=").append(line[0]).append(" unit=").append(line[1])
                        .append(" dec=").append(line[2]).append(" tg=").append(line[3]);
            } else {
                char prefix = 'a';
                int first = 2;
                if (key < K_TURN) {
                    text.append(" n=").append(line[0]);
                    prefix = 'f';
                    first = 1;
                } else if (key < K_PE) {
                    text.append(" len=").append(line[0]);
                    prefix = 'b';
                    first = 1;
                } else if (key < K_SUB2C) {
                    text.append(" id=").append(line[0]).append(" len=").append(line[1]);
                    prefix = 'b';
                } else if (key >= K_INT) {
                    text.append(" type=").append(line[0]).append(" n=").append(line[1]);
                }
                for (int i = first; i < line.length - 1; i++)
                    text.append(' ').append(prefix).append(i - first).append('=').append(line[i]);
            }
            text.append(" proj=").append(proj).append(" skip=").append(skipped);
            Log.i(DanpungLane.TAG, text.toString());
        } catch (Throwable ignored) {
            // diagnostics only
        }
    }

    /** Largest tenths of a km the main TBT carries: its whole part is a signed 16-bit field (32,767.9 km). */
    static final int MAX_TENTHS = 327679;
    /** Largest whole km of the HUD SubInfo2C distance: a 12-bit field the OEM saturates at 4,095. */
    static final int HUD_MAX_WHOLE = 4095;

    /**
     * Metres of a finite positive metric distance (unit m or km) whose nearest tenth of a km fits the main TBT,
     * else -1: imperial or unknown units, zero, negative, NaN, infinity and out-of-range values keep the input.
     */
    static float meters(float distance, int unit) {
        if (unit != UNIT_M && unit != UNIT_KM) return -1f;
        if (!(distance > 0f)) return -1f; // also NaN
        float meters = unit == UNIT_KM ? distance * 1000f : distance;
        if (!(meters < 32767950f)) return -1f; // also infinity; tenths(meters) <= MAX_TENTHS
        return meters;
    }

    /** The nearest tenth of a km, the single rounding the main TBT and the HUD share (1,049 m 10, 1,050 m 11). */
    static int tenths(float meters) {
        return (int) (meters / 100f + 0.5f);
    }

    /**
     * {unit, value}: unit 0 with whole meters, unit 1 with tenths of a km; null keeps the input. From 1,000 m on
     * the cluster always gets the nearest 0.1 km (unit km) whatever dist_round says; below, dist_round off keeps
     * the phone's metres (999.x m capped to 999 so unit m never shows 1000) and dist_round on applies the stock
     * steps (10 m, 100 m, and 950 m and up as km). Float and int arithmetic only (no long, double or library call,
     * no lookup table, no static initializer).
     */
    static int[] shown(float distance, int unit, boolean round) {
        float meters = meters(distance, unit);
        if (!(meters > 0f)) return null;
        if (meters >= 1000f) {
            int t = tenths(meters);
            return t > MAX_TENTHS ? null : new int[] {UNIT_KM, t};
        }
        if (!round) return unit == UNIT_M && distance > 999f ? new int[] {UNIT_M, 999} : null;
        int dm = (int) (meters * 10f + 0.5f); // decimetres, nearest
        if (dm <= 0) return null;
        if (dm >= 9500) return new int[] {UNIT_KM, (dm + 500) / 1000}; // 950..999.9 m: 1.0 km
        if (dm >= 3000) return new int[] {UNIT_M, (dm + 500) / 1000 * 100};
        return new int[] {UNIT_M, (dm + 50) / 100 * 10};
    }

    /**
     * HUD SubInfo2C distance {unit, decimal, whole} for the phone's (distance, unit), or null to keep the OEM's
     * own split: from 1,000 m on always unit km with the main TBT's nearest tenth (4,900 m {1, 9, 4}), taken from
     * that integer and not re-extracted from a float (1.4f would give decimal 3). Applied before the OEM's 12-bit
     * clamp, so 4,900 m and 5,900 m no longer reach the HUD as 4,095 m. Below 1,000 m the HUD keeps the phone's
     * metres (dist_round never rounds the HUD). Beyond 4,095.9 km it saturates there, like the OEM.
     */
    public static int[] hud(float distance, int unit) {
        float meters = meters(distance, unit);
        if (!(meters >= 1000f)) return null;
        int t = tenths(meters);
        if (t > HUD_MAX_WHOLE * 10 + 9) t = HUD_MAX_WHOLE * 10 + 9;
        return new int[] {UNIT_KM, t % 10, t / 10};
    }
}
