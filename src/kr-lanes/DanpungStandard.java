package kr.danpung;

import kr.danpung.dnative.DLanesBridge;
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
     
    static final String SPEED_KEY = "persist.danpung.ar.speed";
    static final String LOW_KMH_KEY = "persist.danpung.ar.low.kmh", LOW_M_KEY = "persist.danpung.ar.low.m";
    static final String HIGH_KMH_KEY = "persist.danpung.ar.high.kmh", HIGH_M_KEY = "persist.danpung.ar.high.m";
    static final int LOW_KMH = 30, LOW_M = 300, HIGH_KMH = 80, HIGH_M = 1000, KMH_MAX = 200, KMH_STEP = 5;
    /** The vehicle reports 0..510 km/h; 511 (0x1ff) and above or below 0 is no speed, as stock DiPO reads it. */
    static final int KMH_INVALID = 511;
    static final long STALE_MS = 5000L;
    static final int MODE_FIXED = 0, MODE_SPEED = 1, MODE_STALE = 2;
    static final String PUBLISH_PREFIX = "sys.danpung.ar.";
    static final String MEDIA_FOCUS = "persist.danpung.nav.focus";
    private static final String[] RANGE_KEYS={SPEED_KEY, AR_KEY, LOW_KMH_KEY, LOW_M_KEY, HIGH_KMH_KEY,
            HIGH_M_KEY, ROUND_KEY, MEDIA_FOCUS, "persist.danpung.media.autopopup"};
    private static volatile int[] config = new int[RANGE_KEYS.length];
    // One sampler monitor owns the timer (11), settings (9), and current speed
    // plus its elapsed clock (3). Rust returns the display tuple in those three words.
    private static final int[] cadence=new int[23], noFields=new int[0];
    private static final int INSPECT=7, REPORT=8, ROUND=9, FETCH_SETTINGS=2;
    private static final int START=0, ALIVE=1, RAPID=2, NEAR=3, HOLD=4, GEAR=5, SLEEP=6;

    private static synchronized int sampling(int event,long now,long argument) {
        cadence[0]=event;
        System.arraycopy(config,0,cadence,11,9);
        return DLanesBridge.guidance(175,cadence,now,argument);
    }

    private static Object reverseService;
    private static Method reverseMethod;
    private static volatile boolean samplerRunning;
    private static final VehicleInput SENSOR = new VehicleInput();
    static final int PATH_AA = 1, PATH_CP = 2, PATH_STOCK_CLUSTER = 3, PATH_STOCK_MESSAGE = 4, PATH_STOCK_RESET = 5;
    private static long windowAt;
    private static boolean windowValid;
    private static final int[] LAST_TBT = new int[128 + 6 * 30];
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
        if (sampling(ALIVE,now,0)==1) return true;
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
            int[] report = new int[128];
            long publishedAt = -1;
            while (true) {
                if (!keepSampling(SystemClock.elapsedRealtime())) {
                    released = true;
                    return;
                }
                int speed = readSpeed();
                long taken = SystemClock.elapsedRealtime();
                int gear = sampling(GEAR,taken,speed)==1 ? readGear() : -1;
                sample(speed, taken, gear);
                long now = SystemClock.elapsedRealtime();
                // Rapid sampling feeds local distance only. Manager IPC and
                // diagnostics retain their ordinary publication cadence.
                if (source!=null && DLanesBridge.guidance(176,noFields,now,publishedAt)==1) {
                    publishedAt = now;
                    publish(source,now,report);
                }
                synchronized (DanpungStandard.class) {
                    long waitAt = SystemClock.elapsedRealtime();
                    int delay=sampling(SLEEP,waitAt,0);
                    if (delay<=0) return;
                    DanpungStandard.class.wait(delay);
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
    private static void publish(String source,long now,int[] report) {
        try {
            report[3]=DanpungLog.metrics()?1:0;
            if (range(REPORT,now,report)<0) return;
            String pair=DLanesBridge.line(197,report,now,DanpungLog.generation());
            if(pair==null)return;
            int at=pair.indexOf('\n');
            if(at>0)DanpungLane.metric(source,pair.substring(at+1));
            SystemProperties.set(PUBLISH_PREFIX+source,at<0?pair:pair.substring(0,at));
        } catch (Throwable ignored) { }
    }

    // Only requested by an AA short-turn candidate. Binder calls stay on the
    // existing speed worker, never under the output or sample lock.
    private static int readGear() {
        try {
            int parked = SENSOR.park();
            if (parked != 0) return parked == 1 ? 1 : -1;
            if (reverseService == null) {
                reverseMethod = Class.forName("com.hkmc.pgs.IPgsService").getMethod("isReverseStatus");
                reverseService = VehicleInput.binder("com.hkmc.micom.pgs", "com.hkmc.pgs.IPgsService");
            }
            return Boolean.FALSE.equals(reverseMethod.invoke(reverseService)) ? 0 : 2;
        } catch (Throwable unavailable) {
            reverseService = null;
            return -1;
        }
    }

    // Per-worker Binder proxy. The speed sampler and the AA receiver do
    // not share references during service replacement or block one another.
    static final class VehicleInput {
        private Object service;
        private static final String[] NAMES={"getVehicleSpeed","getGearPStatus","getParkingBrakeStatus","getEPBStatus"};
        private final Method[] sensors = new Method[NAMES.length];
        static Object binder(String name,String type) throws Exception {
            Object b=Class.forName("android.os.ServiceManager").getMethod("getService",String.class).invoke(null,name);
            return b==null ? null : Class.forName(type+"$Stub")
                    .getMethod("asInterface",Class.forName("android.os.IBinder")).invoke(null,b);
        }
        static Object micom(String key,String type) throws Exception {
            return binder((String)Class.forName("com.hkmc.Service").getField(key).get(null),type);
        }
        int read(int index) {
            try {
                if (service == null) {
                    service = micom("SYSTEM_SERVICE","com.hkmc.micom.ISystemService");
                    if (service == null) return -1;
                }
                if (sensors[index] == null) sensors[index] = Class.forName("com.hkmc.micom.ISystemService").getMethod(NAMES[index]);
                return (Integer) sensors[index].invoke(service);
            } catch (Throwable t) {
                service = null;
                return -1;
            }
        }
        int speed() { return read(0); }
        int park() { return read(1); }
    }

    static int readSpeed() { return SENSOR.speed(); }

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
            int meters = range(active ? START : INSPECT, SystemClock.elapsedRealtime(), null);
            if (meters > 0) return meters;
        } catch (Throwable unavailable) { }
        return AR_DEFAULT;
    }

    static boolean rounding() {
        try { return range(ROUND,SystemClock.elapsedRealtime(),null) == 1; }
        catch (Throwable unavailable) { return false; }
    }

    private static synchronized int range(int event, long now, int[] report) {
        for (int attempt=0; ; attempt++) {
            synchronized (samples) { System.arraycopy(samples,2,cadence,20,3); }
            int plan = sampling(event, now, windowValid ? windowAt : -1);
            if (plan == FETCH_SETTINGS) {
                if (attempt != 0 || !loadConfig()) return -1;
                windowAt = now;
                windowValid = true;
                continue;
            }
            if (plan < 0) return -1;
            if (event == ROUND) return config[6];
            if (plan == 1 && !samplerRunning) startSampler();
            if (report != null) System.arraycopy(cadence,20,report,4,3);
            return cadence[21];
        }
    }

    private static boolean loadConfig() {
        int[] values = new int[RANGE_KEYS.length];
        for (int i=0; i<values.length; i++) values[i]=SystemProperties.getInt(RANGE_KEYS[i], -1);
        if (DLanesBridge.guidance(CONFIG, values, 0, 0) != 1) return false;
        config = values;
        return true;
    }

    // 8 header words, 6 OEM samples of 4 words and one 24-word manoeuvre.
    // Copy the current owner's frame only under the sampler monitor.
    private static final int SAMPLE = 10, SPEED = 11, ADVANCE = 41,
            TUNNEL = 14, APPROACH = 15, STAND = 16;
    private static final int[] samples = new int[56], stationary = new int[9];
    private static long value(int[] state, int index) {
        return ((long)state[index + 1] << 32) | (state[index] & 0xffffffffL);
    }

    static void sample(int kmh, long now) { sample(kmh, now, -1); }
    static synchronized void sample(int kmh, long now, int gear) {
        synchronized (samples) {
            samples[0] = kmh;
            samples[1] = gear;
            if (DLanesBridge.guidance(SAMPLE, samples, now, 0) != 1) Arrays.fill(samples, 0);
        }
    }

    private static int measured(int query, long now, long requested) {
        synchronized (samples) {
            return Math.max(0, DLanesBridge.guidance(query, samples, now, requested)) - 1;
        }
    }
    // Same lock spans the sample copy and the accepted start of the zero interval.
    static synchronized int advanceArrival(int[] state, long now, boolean observe) {
        if (observe) rapid(now,RAPID);
        synchronized (samples) {
            System.arraycopy(samples, 2, state, 0, 5);
            int result = DLanesBridge.guidance(ADVANCE, state, now, 0);
            if (result >= 0) System.arraycopy(state, 3, samples, 5, 2);
            return result;
        }
    }

    static synchronized void tunnelSamples(DanpungTunnelDistance distance, long now) {
        rapid(now,RAPID);
        replay(TUNNEL, distance, 0, now);
    }
    static synchronized int nearSamples(DanpungTunnelDistance motion, long start, long now) {
        rapid(now,NEAR);
        return replay(APPROACH, motion, start, now);
    }
    private static int replay(int op, DanpungTunnelDistance motion, long start, long now) {
        synchronized (samples) {
            return motion.replay(op, samples, start, now);
        }
    }

    private static void rapid(long now,int event) {
        int wake=sampling(event,now,0);
        if (wake<0) return;
        if (!samplerRunning) startSampler();
        else if (wake==1) DanpungStandard.class.notifyAll();
    }

    static int holdSpeed(long now) {
        if (sampling(HOLD,now,0)>=0 && !samplerRunning) startSampler();
        return speedNow(now);
    }
    static int speedNow(long now) { return measured(SPEED, now, 0); }

    static volatile long stood;
    static void stand(long guidance, long now) {
        int cycle = DanpungMapTheme.generation(), kmh = cycle < 0 ? -1 : holdSpeed(now);
        synchronized (stationary) {
            stationary[0] = cycle; stationary[1] = kmh;
            long old = stood;
            stationary[7] = (int)old; stationary[8] = (int)(old >>> 32);
            stood = DLanesBridge.guidance(STAND, stationary, now, guidance) == 1 ? value(stationary, 7) : 0;
        }
    }

    private static final int AA = 1, CP = 2, GAUGE = 3, CONSUME = 4,
            DISTANCE = 6, LEVEL = 7, FOCUS = 8, CONFIG = 9;
    private static final int HISTORY = 9;
    private static final int[] display = new int[23];

    private static int[] render(int mode, int step, int kind, int side, int icon, int degrees,
                                int meters, int detail) {
        // The final phone symbol owns no AR bar. Leave the new owner's
        // configuration cache and speed sampler untouched at this handover.
        // For an explicit destination the formatter uses no AR scale.
        // Avoid warming the settings cache before the handover.
        boolean ending = DLanesBridge.guidance(215,noFields,mode,kind)==1
                && (mode==AA ? DanpungTurn.arrivalOnEnd : DanpungMainOwner.explicitArrival());
        int win = ending ? 0 : window();
        long now = SystemClock.elapsedRealtime();
        int flags = 1 | (config[0] << 1) | (ending ? 4 : 0);
        int[] out;
        int status;
        synchronized (display) {
            display[0] = kind; display[1] = side; display[2] = icon; display[3] = degrees;
            display[4] = meters; display[5] = detail; display[6] = win;
            display[7] = step; display[8] = flags;
            status = DLanesBridge.guidance(mode, display, now, stood);
            if (status < 1) {
                Arrays.fill(display, 0);
                return null;
            }
            out = Arrays.copyOf(display, 4);
        }
        if (status == 2) return out;
        return DanpungTrapBar.pairWarning(mode == AA ? PATH_AA : PATH_CP, out, meters);
    }

    static int[] formatHeld(int event, int side, int icon, int direction, int meters, int type) {
        return render(AA, 0, event, side, icon, direction, meters, type);
    }
    static int[] stockHeld(int step, int type, int angle, int projection, int degrees, int meters) {
        return render(CP, step, type, angle, projection, degrees, meters, 0);
    }
    static int[] gaugeHeld(int step, int shape, int direction, int projection, int side, int meters) {
        return render(GAUGE, step, shape, direction, projection, 0, meters, side);
    }
    static int cpStep(int component, int index) {
        int[] id={component,index};
        return DLanesBridge.guidance(125,id,0,0)==1?id[0]:0;
    }

    static int trapFor(int type, int bar) {
        if (bar <= 0) return bar;
        synchronized (display) {
            display[0] = type; display[1] = bar;
            return DLanesBridge.guidance(CONSUME, display, 0, 0) == 1 ? display[1] : bar;
        }
    }

    public static void releaseHold() {
        synchronized (display) { display[HISTORY] = 0; }
    }
    static void holdIdentity(int[] key) {
        synchronized (display) {
            if (display[HISTORY] == 0) Arrays.fill(key, 0, 5, 0);
            else System.arraycopy(display, HISTORY, key, 0, 5);
        }
    }

    static int bar(int meters) { return bar(meters, window(false)); }
    static int bar(int meters, int scale) {
        return Math.max(0, DLanesBridge.guidance(LEVEL, new int[]{meters, scale, 0}, 0, 0));
    }

    // Both displays share the 1 km switch and the rounded tenth. Only
    // primary TBT can round metres. The HUD keeps the OEM split below 1 km.
    public static float shownDistance(float distance, int unit) {
        rawDistance = distance;
        rawUnit = unit;
        lastShownUnit = unit;
        try {
            int[] v={Float.floatToRawIntBits(distance),unit,rounding()?1:0,-1};
            if(DLanesBridge.guidance(198,v,0,0)!=1)return distance;
            lastShownUnit=v[1];
            return Float.intBitsToFloat(v[0]);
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

    // Resolve a local fallback only after an explicit refusal. Callers recheck
    // their own lease after reflection, immediately before the synchronous write.
    static Method localClearTarget(Object cluster) throws NoSuchMethodException {
        return cluster.getClass().getMethod("updateTBTInfo", Integer.TYPE, Integer.TYPE, Float.TYPE,
                Float.TYPE, Integer.TYPE, Integer.TYPE, Integer.TYPE, Integer.TYPE, Integer.TYPE);
    }

    // These are the common API 19 entry points. Compare a local Method with
    // its receiver, so another app callback cannot change the target mid-call.
    private static volatile Method turnList, lanes, hudDistance, remainDistance;

    static void writeList(Object cluster, byte[] frame, boolean turns) throws Exception {
        Method m=turns?turnList:lanes;
        if (m==null || !m.getDeclaringClass().isInstance(cluster)) {
            m=cluster.getClass().getMethod(turns?"updateTPTurnListNew":"updateLaneInfo",byte[].class);
            if (turns) turnList=m; else lanes=m;
        }
        m.invoke(cluster,(Object)frame);
    }

    static Method distanceTarget(Object cluster,boolean remain) throws NoSuchMethodException {
        Method m=remain?remainDistance:hudDistance;
        if (m==null || !m.getDeclaringClass().isInstance(cluster)) {
            Class<?>[] types=new Class<?>[remain?4:9];
            Arrays.fill(types,Integer.TYPE);
            m=cluster.getClass().getMethod(remain?"updateRemainDis":"updateTBTSubInfo2C",types);
            if (remain) remainDistance=m; else hudDistance=m;
        }
        return m;
    }

    static void remain(Object cluster, int[] v) throws Exception {
        distanceTarget(cluster,true).invoke(cluster,v[0],v[1],v[2],v[3]);
    }

    static void hudRange(Object cluster, int unit, int fraction, int value) throws Exception {
        distanceTarget(cluster,false).invoke(cluster,unit,fraction,value,0,0,0,0,0,0);
    }

    static void writeTurn(Method method, Object cluster, int type, int side, float direction,
                          float distance, int unit, int bar, int error) throws Exception {
        method.invoke(cluster, type, side, direction, distance, 0, 0, unit, bar, error);
    }

    static void clearLocally(Method target, Object cluster) throws Exception {
        target.invoke(cluster, 0, 0, 0f, 0f, -1, 0, 0, 0, -1);
    }

    // A single primary writer per projection process. Only a confirmed write
    // can publish the cue to another thread. Issuing a formatter call, parsing
    // a later turn or receiving a rejected output never changes popup policy.
    private static volatile String focusedReceipt;
    private static float proposedDirection;
    // One writer per role. The native focus receipt is kept in words 5..7.
    private static final int[] focus = new int[11];

    private static void confirmFocus(int role, int type) {
        if (config[7] != 1) { focusedReceipt = null; return; }
        try {
            focus[0]=type; focus[1]=Float.floatToRawIntBits(proposedDirection);
            focus[2]=Float.floatToRawIntBits(rawDistance);
            focus[3]=speedNow(SystemClock.elapsedRealtime());
            focus[4]=focusedReceipt==null?0:1;
            focus[8]=DanpungTurn.emittedEvent; focus[9]=DanpungTurn.emittedType;
            focus[10]=rawUnit;
            focusedReceipt=DLanesBridge.guidance(FOCUS,focus,0,0)==1 ? DanpungMainOwner.activeToken(role):null;
        } catch (Throwable unavailable) { focusedReceipt = null; }
    }

    static boolean mediaFocus(int role, long now) {
        try {
            if (DanpungMainOwner.arrivalFocus(role, now) || DanpungTrapBar.warningActive(role)) return true;
            return DanpungMainOwner.held(role, focusedReceipt, now);
        } catch (Throwable unavailable) { return false; }
    }

    /** Called by the two successful primary paths only. A formatter or failed Binder call has no lease. */
    static void tunnelTurn(int path, int[] turn, float distance, int unit, int error) {
        tbt(path, turn[0], turn[3], turn[1], distance, 0, 0, unit, turn[2], error);
        rememberSentBar(path, turn[0], turn[2]);
    }

    private static void rememberSentBar(int role, int type, int bar) {
        confirmFocus(role, type);
        DanpungTrapBar.ours(role, type, trapFor(type, bar));
    }

    public static void barAa(int type, int bar) { rememberSentBar(PATH_AA, type, bar); }
    public static void barCp(int type, int bar) { rememberSentBar(PATH_CP, type, bar); }

    public static void tbtAa(int type, int side, float direction, float distance, int a5, int a6,
                             int unit, int bar, int error) {
        tbt(PATH_AA, type, side, direction, distance, a5, a6, unit, bar, error);
    }

    public static void tbtCp(int type, int side, float direction, float distance, int a5, int a6,
                             int unit, int bar, int error) {
        tbt(PATH_CP, type, side, direction, distance, a5, a6, unit, bar, error);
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
                DLanesBridge.guidance(214,LAST_TBT,0,0);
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
            tbt(path, type, side, direction, distance, a5, a6, unit, bar, error);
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

    private static void tbt(int path, int type, int side, float direction, float distance,
                            int a5, int a6, int unit, int bar, int error) {
        if (path == PATH_AA || path == PATH_CP) {
            proposedDirection = direction;
            if (a5 == -1) {
                focusedReceipt = null;
                DanpungTrapBar.ours(path, 0, 0);
            }
        }
        try {
            if (!DanpungLog.metrics()) return;
            int win=window(false);
            String message;
            synchronized (LAST_TBT) {
                int[] row=LAST_TBT;
                row[30]=path; row[31]=type; row[32]=side;
                row[33]=Float.floatToRawIntBits(direction);
                row[34]=Float.floatToRawIntBits(distance);
                row[35]=a5; row[36]=a6; row[37]=unit; row[38]=bar; row[39]=error;
                message=numericLine(126,row,win);
            }
            if (message!=null) DanpungLane.metric(path==PATH_AA ? "aa" : path==PATH_CP ? "cp" : "stocknavi",message);
        } catch(Throwable ignored) { }
    }

    // a trap-bar lease the stock trap hooks hand the record to DanpungTrapBar, which may put our bar into it). Lines go to logcat
    // only (tag DanpungLane, the filter's nav stream with its per-minute hud quota), never to the app's own 512 KiB
    // danpung-lane.log, where they would push out tbtout and cplabel; only while the log switch is on. Stock lines carry proj (1 = the
    // upstream projection gate is active, 0 = not, -1 unreadable) and are written whether or not stock is muted: the
    // trap record, PE03/PE12 and CluDataNew_14 are not projection-gated.
    // Rate: one line per key only when its numbers change, at most one per 200 ms; a change inside that window is
    // counted (skip=) and the next call after it writes the newest numbers. No timer: the last held change can be lost.
    // No text: TurnListNew carries a UTF-16 road name from byte 5, so only its length and bytes 0..4 are kept; PE03/PE12
    // bytes are logged whenever persist.danpung.log=1 (DanpungLog.on()). updateTBTSubInfo2 is not hooked:
    // the service body is empty on this firmware, nothing it carries reaches the cluster or the HUD.

    /** hudtrap path: 1 aa, 2 cp (ours, for the trap-bar overlay D4b), 3..6 stock (see the hook list). */
    static final int TRAP_AA = 1, TRAP_CP = 2, TRAP_STOCK = 3, TRAP_MESSAGE = 4, TRAP_MESSAGE17 = 5, TRAP_RESET17 = 6;
    /** hudturn and hudpe path: 1 aa, 2 cp, 3 stock e/a.sendClusterData, 8 stock NativeCall.sendClusterParser. */
    static final int HUD_SEND = 3, HUD_PARSER = 8;
    /** NavigationCluster$NaviTbtTrapInfo field order; updateTBTTrapInfo's 17 ints are the first 17 (stock message/a.i). */
    static final String[] TRAP_FIELDS = {"fixedSpeed", "mobileSpeed", "overSpeedAlarm", "redlineSpeed", "nonSpeed",
            "warningZone", "curveWarning", "mergeWarning", "tollGateCurrency", "tollGate", "displayTG", "barGraphLevel",
            "speedLimit", "busSpeed", "speedLimitType", "speedLimitUnit", "speedInfoType", "warningZone2", "warningZone3",
            "warningZone4", "displayCountry", "cameraSafetyAlert"};
    private static final int[] LAST_HUD = new int[128 + 30 * 30];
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

    static void hudTrap(String source,int path,int[] values) {
        hud(source,0,path,values,null);
    }

    /** Stock e/a.sendClusterData updateTPTurnListNew. */
    public static void hudTurnStock(byte[] frame) {
        turn("stocknavi", HUD_SEND, frame);
    }

    public static void hudTurnParser(byte[] frame) {
        turn("stocknavi", HUD_PARSER, frame);
    }

    static boolean simpleFork() {
        try { return "1".equals(SystemProperties.get("sys.danpung.hudfork","")); }
        catch (Throwable unavailable) { return false; }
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
        hud(source,1,path,null,frame);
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

    private static void pe(int path,int id,byte[] bytes) {
        hud("stocknavi",id,path,null,bytes);
    }

    /** DiPO u.sendHudDist updateTBTSubInfo2C arguments. */
    public static void hud2cCp(int a0, int a1, int a2, int a3, int a4, int a5, int a6, int a7, int a8) {
        if (DanpungLog.on()) hud("cp",2,PATH_CP,new int[]{a0,a1,a2,a3,a4,a5,a6,a7,a8},null);
    }

    /** GPM sendHudDist updateTBTSubInfo2C arguments. */
    public static void hud2cAa(int a0, int a1, int a2, int a3, int a4, int a5, int a6, int a7, int a8) {
        if (DanpungLog.on()) hud("aa",2,PATH_AA,new int[]{a0,a1,a2,a3,a4,a5,a6,a7,a8},null);
    }

    public static void hudMsgStock(int type,int[] values) {
        try {
            // Independent of logging, and only after the stock range call.
            if(type==0x17e9)DanpungTrapBar.warningDistance(values);
            hud("stocknavi",type,0,values,null);
        } catch(Throwable ignored) { }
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

    // Rust updates this key's receipt and returns one packed, numeric line.
    static String numericLine(int op, int[] words, long at) throws Exception {
        return DLanesBridge.line(op, words, DanpungLog.generation(), at);
    }

    // Rust chooses the slot and allowed prefix before the VM touches
    // any payload. Turn-list road-name bytes stay in the stock array.
    private static void hud(String source,int kind,int port,int[] values,byte[] bytes) {
        try {
            if (!DanpungLog.on()) return;
            int plan=DLanesBridge.guidance(196,noFields,kind,port);
            if (plan<0) return;
            int n=values!=null?values.length:bytes!=null?bytes.length:0;
            int take=Math.min(n,plan>>>5);
            int proj=hudProjection(source);
            String message;
            synchronized (LAST_HUD) {
                int[] row=LAST_HUD;
                row[30]=kind; row[31]=port; row[32]=n; row[33]=proj;
                if(values!=null)System.arraycopy(values,0,row,34,take);
                else for(int i=0;i<take;i++)row[i+34]=bytes[i]&255;
                message=numericLine(91,row,SystemClock.elapsedRealtime());
            }
            if(message!=null && DanpungLog.on())
                Log.i(DanpungLane.TAG,DanpungLane.stamp()+" src="+source+" "+message);
        } catch(Throwable ignored) { }
    }

    /** Transfer the exact binary32 value from the OEM distance callback. */
    static float meters(float distance, int unit) {
        int[] v = {Float.floatToRawIntBits(distance), unit, 0, -1};
        return DLanesBridge.guidance(DISTANCE, v, 0, 0) < 0 ? -1f : Float.intBitsToFloat(v[0]);
    }

    public static int[] hud(float distance, int unit) {
        int[] v = {Float.floatToRawIntBits(distance), unit, 0, -1};
        return DLanesBridge.guidance(199,v,0,0)==1?Arrays.copyOf(v,3):null;
    }
}
