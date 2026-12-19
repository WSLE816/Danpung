package kr.danpung;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;
import java.lang.reflect.Method;

/**
 * HKMC_Navi_ExSL only. While AA/CarPlay owns route guidance, stock {@code e/a.sendClusterData} and
 * {@code message/a.b} drop the stock cluster frames (TBT idle heading, compass, road name, ...) without a cache,
 * and the projection end leaves the cluster on its own {@code NO_SYMBOL} blank. libExSLNavi repeats an idle frame
 * only on a 22.5 degree heading change or a route state change, so the blank could stay for minutes.
 *
 * <p>This class keeps a deep copy of the latest frame of every suppressed type, observes the projection end
 * ({@code SOUND_ON} after 150 ms, or a bounded {@code projectionRoute()} edge watch that only runs while a projection
 * session was observed) and replays the copies through the same stock entry points ({@code sendClusterData},
 * {@code sendClusterParser}, framework {@code NavigationCluster}). A stock TBT written live after the end is never
 * overwritten. Diagnostics are numeric only: no road or destination text is ever logged.
 */
public final class DanpungStockCluster extends BroadcastReceiver implements Runnable {
    static final int TBT_INFO = 0, TBT_SUB_INFO = 2, TBT_SUB_INFO2 = 3;
    static final int CROSSROAD = 0x64, DEST_NAME = 0x65, TURN_LIST = 0x66;
    static final int MSG_REMAIN = 0x17e6, MSG_SUB2C = 0x17ea, PARSER_TURN_LIST = 0xF2;
    /** Stock NO_ROUTE_GUIDE display type: heading arrow, compass and road name without a route. */
    static final int NO_ROUTE_GUIDE = 8;
    static final long SETTLE_MS = 150L, WATCH_MS = 300L;
    /** SOUND_OFF without a visible projection session watches at most this many ticks (6 s). */
    static final int ARM_TICKS = 20;
    /** A cached route turn this old is a remnant, not a live stock route. */
    static final long STALE_ROUTE_MS = 300000L;

    private static final Object LOCK = new Object();
    private static boolean compassPending;
    private static final DanpungStockCluster TASK = new DanpungStockCluster();
    private static final int MAX_SEQUENCE = 99999999;

    private static Class<?> dataClass, parserClass;
    private static Object msgCluster;
    private static int[] tbt, sub, sub2, destInts, remain, sub2c;
    private static String[] crossroad, destNames;
    private static byte[] turnList;
    private static boolean turnListFromParser;
    private static long tbtAt;
    /** TBT_INFO[2] of the latest NO_ROUTE_GUIDE frame: the heading in 7.5 degree steps (22.5 degree grid). */
    private static int idleHeading;
    /** Live stock TBT writes the cache never saw (message/a.e path); e/a.c frames are cached by data(). */
    private static int liveSeq, tbtCachedSeq, idleOtherSeq;
    private static int endSeq = -1;
    private static boolean watching, seenProjection, observed, scheduled;
    private static int armTicks;
    private static long restoreAt;
    private static int restoreWhy;
    private static int restores;
    private static volatile Thread replaying;

    /** Host tests: clock, no Handler (run() is driven directly) and the replay calls instead of reflection. */
    static volatile Long clockForTest;
    static volatile boolean noScheduleForTest;
    static volatile java.util.List<Object[]> replayForTest;

    static final String SOUND_ON = "com.mnsoft.navi.action.SOUND_ON", SOUND_OFF = "com.mnsoft.navi.action.SOUND_OFF";
    private static boolean attached;

    private DanpungStockCluster() { }

    /**
     * NAVIGATION.onCreate (through DanpungTrapBar.attach): the same SOUND_ON/SOUND_OFF broadcasts that stock
     * NaviETCReceiver handles, delivered on the trapbar HandlerThread. Stock handling is untouched.
     */
    static void attach(Context context, Handler handler) {
        try {
            synchronized (LOCK) {
                if (attached) return;
                attached = true;
            }
            context.registerReceiver(TASK, new IntentFilter(SOUND_ON), null, handler);
            context.registerReceiver(TASK, new IntentFilter(SOUND_OFF), null, handler);
            try {
                context.registerReceiver(TASK, new IntentFilter(DanpungStockArrival.ACTION), DanpungTrapBar.PERMISSION, handler);
            } catch (Throwable unavailable) { /* no arrival, normal stock restore */ }
        } catch (Throwable t) {
            synchronized (LOCK) {
                attached = false;
            }
        }
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        try {
            String action = intent == null ? null : intent.getAction();
            if (SOUND_ON.equals(action)) onSoundOn();
            else if (SOUND_OFF.equals(action)) onSoundOff();
            else if (DanpungStockArrival.ACTION.equals(action))
                DanpungStockArrival.receive(intent, DanpungTrapBar.stockCluster());
        } catch (Throwable ignored) {
            // stock keeps its own handling
        }
    }

    static long now() {
        Long test = clockForTest;
        return test != null ? test.longValue() : DanpungGuide.now();
    }

    private static int[] copy(int[] v) { return v == null ? null : v.clone(); }
    private static String[] copy(String[] v) { return v == null ? null : v.clone(); }
    private static byte[] copy(byte[] v) { return v == null ? null : v.clone(); }

    private static boolean mine() {
        return replaying == Thread.currentThread();
    }

    // ------------------------------------------------------------------ stock entry hooks

    /**
     * e/a.sendClusterData right after its own projectionRoute() read (proj), before the early return that drops
     * types 0, 2, 3, 0x64, 0x65 and 0x66 while a phone route is active.
     */
    public static void data(Class<?> owner, boolean proj, int type, int[] ints, double[] doubles,
                            String[] strings, byte[] bytes) {
        try {
            if (mine()) return;
            synchronized (LOCK) {
                if (owner != null) dataClass = owner;
                switch (type) {
                    case TBT_INFO:
                        if (ints == null || ints.length < 8) break;
                        tbt = copy(ints);
                        tbtAt = now();
                        tbtCachedSeq = liveSeq;
                        if (ints[0] == NO_ROUTE_GUIDE) idleHeading = ints[2];
                        break;
                    case TBT_SUB_INFO: if (ints != null) sub = copy(ints); break;
                    case TBT_SUB_INFO2: if (ints != null) sub2 = copy(ints); break;
                    case CROSSROAD: if (strings != null) crossroad = copy(strings); break;
                    case DEST_NAME:
                        if (ints != null || strings != null) {
                            destInts = copy(ints);
                            destNames = copy(strings);
                        }
                        break;
                    case TURN_LIST:
                        if (bytes != null) {
                            turnList = copy(bytes);
                            turnListFromParser = false;
                        }
                        break;
                    default:
                        break;
                }
            }
            if (proj) projectionSeen();
        } catch (Throwable ignored) {
            // the stock frame goes on unchanged
        }
    }

    /** NativeCall.sendClusterParser 0xF2 (TurnListNew), before its projection gate. */
    public static void parser(Class<?> owner, byte[] frame) {
        try {
            if (mine() || frame == null) return;
            synchronized (LOCK) {
                if (owner != null) parserClass = owner;
                turnList = copy(frame);
                turnListFromParser = true;
            }
        } catch (Throwable ignored) { }
    }

    /** message/a.b at entry, with stock's own NavigationCluster (bq): RemainDis 0x17e6 and SubInfo2C 0x17ea. */
    public static void msg(Object cluster, int type, int[] values) {
        try {
            if (mine()) return;
            synchronized (LOCK) {
                if (cluster != null) msgCluster = cluster;
                if (type == MSG_REMAIN) {
                    remain = values != null && values.length >= 4 ? copy(values) : null;
                } else if (type == MSG_SUB2C && values != null && values.length >= 9) sub2c = copy(values);
            }
            if (type == MSG_REMAIN) DanpungStockLanes.remain(cluster, values);
        } catch (Throwable ignored) { }
    }

    /**
     * DanpungStandard.tbtStock/tbtStockMessage: a stock TBT really went out (never our replay). An e/a.c frame
     * already is the cached frame (data() saw it), so replaying the cache re-sends exactly it, which also repairs a
     * late phone-side blank (DiPO's DISABLE stop lands 10-20 ms after SOUND_ON). Only a message/a.e frame is newer
     * than the cache and vetoes the cached TBT.
     */
    static void liveTbt(int type, boolean messagePath) {
        if (mine() || !messagePath) return;
        synchronized (LOCK) {
            liveSeq = liveSeq >= MAX_SEQUENCE ? 1 : liveSeq + 1;
            if (type == NO_ROUTE_GUIDE || type == 0) idleOtherSeq = liveSeq;
        }
    }

    /** NaviSpecialReceiver media/unmount reset (tbtStockReset): every cached frame is void. */
    static void invalidate() {
        if (mine()) return;
        DanpungStockArrival.cancel();
        DanpungStockLanes.reset();
        synchronized (LOCK) {
            tbt = sub = sub2 = destInts = remain = sub2c = null;
            crossroad = destNames = null;
            turnList = null;
            idleHeading = 0;
            compassPending = false;
            restoreAt = 0L;
            liveSeq = liveSeq >= MAX_SEQUENCE ? 1 : liveSeq + 1;
        }
    }

    /** SOUND_OFF: a phone route may start; watch the projectionRoute() edge for a bounded time. */
    public static void onSoundOff() {
        try {
            DanpungStockArrival.cancel();
            synchronized (LOCK) {
                compassPending = false;
                observed = true;
                if (!watching) {
                    watching = true;
                    seenProjection = false;
                    armTicks = ARM_TICKS;
                }
                restoreAt = 0L;
                schedule(WATCH_MS);
            }
        } catch (Throwable ignored) { }
    }

    /** SOUND_ON (stock answers 0xfa5 in parallel): restore once after a 150 ms settle. */
    public static void onSoundOn() {
        try {
            synchronized (LOCK) {
                if (!observed && !watching) return; // no phone route seen in this process: nothing was suppressed
                endSeq = liveSeq;
                restoreAt = now() + SETTLE_MS;
                restoreWhy = 1;
                schedule(SETTLE_MS);
            }
        } catch (Throwable ignored) { }
    }

    /** A stock gate saw projectionRoute() true. Starts the edge watch once; idle polling stays zero. */
    static void projectionSeen() {
        synchronized (LOCK) {
            observed = true;
            seenProjection = true;
            if (watching) return;
            watching = true;
            armTicks = ARM_TICKS;
            schedule(WATCH_MS);
        }
    }

    /** Under LOCK. One pending task at most. */
    private static void schedule(long delay) {
        if (noScheduleForTest) {
            scheduled = true;
            return;
        }
        if (scheduled) DanpungTrapBar.cancelNavi(TASK);
        scheduled = DanpungTrapBar.postNavi(TASK, delay < 0L ? 0L : delay);
    }

    @Override
    public void run() {
        tick();
    }

    /** The background step: a due restore, then the edge watch. */
    static void tick() {
        long now = now();
        boolean restoreNow = false;
        synchronized (LOCK) {
            scheduled = false;
            if (restoreAt != 0L && now - restoreAt >= 0L) {
                restoreAt = 0L;
                restoreNow = true;
            }
        }
        if (restoreNow) restore();
        boolean watch;
        synchronized (LOCK) {
            watch = watching;
        }
        if (watch) {
            boolean proj = DanpungLane.proj();
            synchronized (LOCK) {
                if (proj) {
                    seenProjection = true;
                    schedule(WATCH_MS);
                } else if (seenProjection) {
                    watching = false;
                    seenProjection = false;
                    if (restoreAt == 0L) {
                        endSeq = liveSeq;
                        restoreAt = now + SETTLE_MS;
                        restoreWhy = 2;
                    }
                    schedule(restoreAt - now);
                } else if (--armTicks > 0) {
                    schedule(WATCH_MS);
                } else {
                    watching = false;
                    if (restoreAt != 0L) schedule(restoreAt - now);
                }
            }
        } else {
            synchronized (LOCK) {
                if (restoreAt != 0L && !scheduled) schedule(restoreAt - now);
            }
        }
    }

    /** Replays the cached stock frames once the phone route is really gone. */
    static void restore() {
        restore(false);
    }

    static void restoreAfterArrival() {
        restore(true);
    }

    private static void restore(boolean compassOnly) {
        if (DanpungStockArrival.hold()) return;
        if (DanpungMainOwner.aaFinishing()) {
            // AA still owns both outputs. Restore the compass after it
            // releases them, even if the idle heading did not change.
            synchronized (LOCK) {
                compassPending = true;
                restoreAt = now() + SETTLE_MS;
                schedule(SETTLE_MS);
            }
            return;
        }
        if (DanpungLane.proj()) {
            // SOUND_ON can precede the projectionRoute() flip: keep watching, restore at the falling edge.
            synchronized (LOCK) {
                observed = true;
                seenProjection = true;
                if (!watching) {
                    watching = true;
                    armTicks = ARM_TICKS;
                }
                schedule(WATCH_MS);
            }
            return;
        }
        Class<?> owner, parserOwner;
        Object cluster;
        int[] t, s1, s2, di, rm, sc;
        String[] cr, dn;
        byte[] tl;
        boolean fromParser, liveAfterEnd, idleAfter;
        long age;
        int heading, why;
        synchronized (LOCK) {
            owner = dataClass; parserOwner = parserClass; cluster = msgCluster;
            t = copy(tbt); s1 = copy(sub); s2 = copy(sub2); di = copy(destInts); rm = copy(remain); sc = copy(sub2c);
            // The restore list has no matching F1 lane strip. A cached ordinary
            // distance belongs to that old strip even when it is less than 10 s old.
            // New stock callbacks and tollgate distances pass independently.
            if (rm != null && rm[3] == 0 && DanpungStockLanes.enabled()) rm = null;
            cr = copy(crossroad); dn = copy(destNames); tl = copy(turnList); fromParser = turnListFromParser;
            liveAfterEnd = endSeq >= 0 && liveSeq != endSeq;
            idleAfter = idleOtherSeq != 0 && idleOtherSeq - tbtCachedSeq > 0;
            age = t == null ? -1L : now() - tbtAt;
            heading = idleHeading;
            why = restoreWhy;
            // A live native route takes over via allow(). After a completed
            // phone handover only the idle heading and road name are relevant.
            if (compassOnly || compassPending) {
                compassPending = false;
                if (t != null && t[0] != NO_ROUTE_GUIDE) t = null;
                s1 = s2 = sc = rm = di = null;
                dn = null;
                tl = null;
            }
            observed = false;
            restores = restores >= MAX_SEQUENCE ? 1 : restores + 1;
        }
        int frames = 0, tbtMode;
        replaying = Thread.currentThread();
        try {
            if (cr != null && send(owner, CROSSROAD, null, cr, null)) frames++;
            if ((di != null || dn != null) && send(owner, DEST_NAME, di, dn, null)) frames++;
            if (s1 != null && send(owner, TBT_SUB_INFO, s1, null, null)) frames++;
            if (s2 != null && send(owner, TBT_SUB_INFO2, s2, null, null)) frames++;
            if (sc != null && cluster(cluster, "updateTBTSubInfo2C", sc, 9)) frames++;
            if (rm != null && cluster(cluster, "updateRemainDis", rm, 4)) frames++;
            if (tl != null && (fromParser ? parse(parserOwner, tl) : send(owner, TURN_LIST, null, null, tl))) frames++;
            if (liveAfterEnd) {
                tbtMode = 0; // a newer live stock TBT is already on the cluster
            } else if (t != null && (t[0] == NO_ROUTE_GUIDE
                    || (!idleAfter && age >= 0L && age <= STALE_ROUTE_MS))) {
                tbtMode = send(owner, TBT_INFO, t, null, null) ? 1 : 3;
            } else {
                // No stock frame, or only an ended route's turn: the stock idle frame with the last heading.
                int[] idle = {NO_ROUTE_GUIDE, 0, heading, 0, 0, 0, 15, 0};
                tbtMode = send(owner, TBT_INFO, idle, null, null) ? 2 : 3;
            }
            if (tbtMode == 1 || tbtMode == 2) frames++;
        } finally {
            replaying = null;
        }
        if (DanpungLog.on()) {
            DanpungLane.note("stocknavi", "stockrestore v=1 seq=" + restores + " why=" + why + " tbt=" + tbtMode
                    + " type=" + (t == null ? -1 : DanpungStandard.clamp(t[0], -1, 255))
                    + " head=" + DanpungStandard.clamp(heading * 15 / 2, 0, 359)
                    + " n=" + frames + " age=" + (age < 0L ? -1 : ((int) Math.min(age, 86400000L)) / 1000));
        }
    }

    private static boolean send(Class<?> owner, int type, int[] ints, String[] strings, byte[] bytes) {
        try {
            java.util.List<Object[]> test = replayForTest;
            if (test != null) {
                test.add(new Object[] {Integer.valueOf(type), ints, strings, bytes});
                return true;
            }
            if (owner == null) return false;
            Method m = owner.getMethod("sendClusterData", Integer.TYPE, int[].class, double[].class,
                    String[].class, byte[].class);
            m.invoke(null, Integer.valueOf(type), ints, null, strings, bytes);
            return true;
        } catch (Throwable failed) {
            return false;
        }
    }

    private static boolean parse(Class<?> owner, byte[] frame) {
        try {
            java.util.List<Object[]> test = replayForTest;
            if (test != null) {
                test.add(new Object[] {Integer.valueOf(PARSER_TURN_LIST), null, null, frame});
                return true;
            }
            if (owner == null) return false;
            owner.getMethod("sendClusterParser", byte[].class, Integer.TYPE)
                    .invoke(null, frame, Integer.valueOf(PARSER_TURN_LIST));
            return true;
        } catch (Throwable failed) {
            return false;
        }
    }

    private static boolean cluster(Object cluster, String method, int[] values, int count) {
        try {
            java.util.List<Object[]> test = replayForTest;
            if (test != null) {
                test.add(new Object[] {method, values, null, null});
                return true;
            }
            if (cluster == null || values.length < count) return false;
            Class<?>[] types = new Class<?>[count];
            Object[] args = new Object[count];
            for (int i = 0; i < count; i++) {
                types[i] = Integer.TYPE;
                args[i] = Integer.valueOf(values[i]);
            }
            cluster.getClass().getMethod(method, types).invoke(cluster, args);
            return true;
        } catch (Throwable failed) {
            return false;
        }
    }

    static void resetForTest() {
        synchronized (LOCK) {
            dataClass = parserClass = null;
            msgCluster = null;
            tbt = sub = sub2 = destInts = remain = sub2c = null;
            crossroad = destNames = null;
            turnList = null;
            turnListFromParser = false;
            tbtAt = 0L;
            idleHeading = 0;
            liveSeq = tbtCachedSeq = idleOtherSeq = 0;
            endSeq = -1;
            watching = seenProjection = observed = scheduled = false;
            armTicks = 0;
            restoreAt = 0L;
            restoreWhy = 0;
            restores = 0;
            attached = false;
        }
        replaying = null;
    }

    static BroadcastReceiver receiverForTest() {
        return TASK;
    }

    static boolean watchingForTest() {
        synchronized (LOCK) {
            return watching;
        }
    }

    static long restoreAtForTest() {
        synchronized (LOCK) {
            return restoreAt;
        }
    }
}
