package kr.danpung;

import android.content.BroadcastReceiver;
import static kr.danpung.DanpungGuide.now;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;
import kr.danpung.dnative.DLanesBridge;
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
    static final int NO_ROUTE_GUIDE = 8;
    private static final int TBT_INFO = 0, MSG_REMAIN = 0x17e6, MSG_SUB2C = 0x17ea, PARSER_TURN_LIST = 0xf2;
    private static final int LIVE = 2, INVALIDATE = 3, OFF = 4, ON = 5, SEEN = 6, DUE = 7,
            SAMPLE = 8, FINISHING = 9, ACTIVE = 10, PLAN = 11, DATA = 12, MSG = 13, PARSER = 14, IDLE = 15;
    private static final int PRIMARY_SLOT = 7, REMAIN_SLOT = 5;
    private static final int[] watch = new int[24];
    private static boolean scheduled;
    private static volatile Object flight;
    private static final ThreadLocal<Boolean> replaying = new ThreadLocal<Boolean>();

    private static int event(int event, long at) {
        int result = DLanesBridge.guidance(161, watch, at, event);
        if (watch[23] != 0) flight = null;
        return result;
    }

    private static final Object LOCK = new Object();
    private static final DanpungStockCluster TASK = new DanpungStockCluster();

    private static Class<?> dataClass, parserClass;
    private static Object msgCluster;
    private static final Frame[] cache = new Frame[8];

    /** Copies never leave the cache. Framework calls receive fresh arrays. */
    private static final class Frame {
        final int type;
        final int[] ints;
        final String[] strings;
        final byte[] bytes;

        Frame(int type, int[] ints, String[] strings, byte[] bytes) {
            this.type = type;
            this.ints = copy(ints);
            this.strings = copy(strings);
            this.bytes = copy(bytes);
        }
    }

    static final String SOUND_ON = "com.mnsoft.navi.action.SOUND_ON", SOUND_OFF = "com.mnsoft.navi.action.SOUND_OFF";
    private static boolean attached;

    private DanpungStockCluster() { }

    /**
     * NAVIGATION.onCreate (through DanpungTrapBar.attachNaviBar): the same SOUND_ON/SOUND_OFF broadcasts that stock
     * NaviETCReceiver handles, delivered on the trapbar HandlerThread. Stock handling is untouched.
     */
    static void attach(Context context, Handler handler) {
        try {
            synchronized (LOCK) {
                if (attached) return;
                attached = true;
            }
            IntentFilter sound = new IntentFilter(SOUND_ON);
            sound.addAction(SOUND_OFF);
            context.registerReceiver(TASK, sound, null, handler);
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

    private static int[] copy(int[] v) { return v == null ? null : v.clone(); }
    private static String[] copy(String[] v) { return v == null ? null : v.clone(); }
    private static byte[] copy(byte[] v) { return v == null ? null : v.clone(); }

    private static boolean mine() {
        return Boolean.TRUE.equals(replaying.get());
    }

    // Called with LOCK held. stock_restore.rs selects the slot and payload types for each OEM path.
    private static void capture(int path, int type, int[] ints, String[] strings, byte[] bytes) {
        watch[15] = type;
        watch[16] = ints == null ? -1 : ints.length;
        watch[17] = strings == null ? 0 : 1;
        watch[18] = bytes == null ? 0 : 1;
        watch[19] = watch[16] > 0 ? ints[0] : 0;
        watch[20] = watch[16] > 2 ? ints[2] : 0;
        int plan = event(path, now());
        if (plan <= 0) return;
        cache[plan & 7] = (plan & 128) != 0 ? null : new Frame(type, (plan & 16) != 0 ? ints : null,
                (plan & 32) != 0 ? strings : null, (plan & 64) != 0 ? bytes : null);
    }

    public static void data(Class<?> owner, boolean proj, int type, int[] ints, double[] doubles,
                            String[] strings, byte[] bytes) {
        try {
            if (mine()) return;
            synchronized (LOCK) {
                if (owner != null) dataClass = owner;
                if (proj) schedule(event(SEEN, now()));
                capture(DATA, type, ints, strings, bytes);
            }
        } catch (Throwable ignored) { }
    }

    public static void parser(Class<?> owner, byte[] frame) {
        try {
            if (mine() || frame == null) return;
            synchronized (LOCK) {
                if (owner != null) parserClass = owner;
                capture(PARSER, PARSER_TURN_LIST, null, null, frame);
            }
        } catch (Throwable ignored) { }
    }

    public static void msg(Object cluster, int type, int[] values) {
        try {
            if (mine()) return;
            synchronized (LOCK) {
                if (cluster != null) msgCluster = cluster;
                capture(MSG, type, values, null, null);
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
            watch[15] = type;
            event(LIVE,now());
        }
    }

    /** NaviSpecialReceiver media/unmount reset (tbtStockReset): every cached frame is void. */
    static void invalidate() {
        if (mine()) return;
        DanpungStockArrival.cancel();
        DanpungStockLanes.reset();
        synchronized (LOCK) {
            java.util.Arrays.fill(cache, null);
            event(INVALIDATE,now());
        }
    }

    /** SOUND_OFF: a phone route may start; watch the projectionRoute() edge for a bounded time. */
    public static void onSoundOff() {
        try {
            DanpungStockArrival.cancel();
            synchronized (LOCK) { schedule(event(OFF,now())); }
        } catch (Throwable ignored) { }
    }
    public static void onSoundOn() {
        try {
            synchronized (LOCK) { schedule(event(ON,now())); }
        } catch (Throwable ignored) { }
    }
    static void projectionSeen() {
        synchronized (LOCK) { schedule(event(SEEN,now())); }
    }

    private static void schedule(long delay) {
        if (delay < 0) return;
        if (scheduled) DanpungTrapBar.cancelNavi(TASK);
        scheduled = DanpungTrapBar.postNavi(TASK, delay);
    }

    @Override
    public void run() {
        tick();
    }

    /** The background step: a due restore, then the edge watch. */
    static void tick() {
        long now = now();
        Object ticket = null;
        synchronized (LOCK) {
            scheduled = false;
            if (event(DUE, now) == 1) flight = ticket = new Object();
        }
        if (ticket != null) restore(false, ticket);
        boolean active;
        synchronized (LOCK) { active = watch[0] != 0; }
        boolean projecting = active && DanpungLane.proj();
        synchronized (LOCK) {
            // A post between the sample and this lock owns its next tick.
            if (!active && watch[0] != 0) return;
            watch[15] = projecting ? 1 : 0;
            watch[16] = scheduled ? 1 : 0;
            schedule(event(SAMPLE,now));
        }
    }

    static void restoreAfterArrival() {
        restore(true);
    }

    static void restore(boolean compassOnly) {
        if (mine()) return;
        Object ticket = new Object();
        synchronized (LOCK) { flight = ticket; }
        restore(compassOnly, ticket);
    }

    private static void restore(boolean compassOnly, Object ticket) {
        if (DanpungStockArrival.hold()) return;
        boolean ending = DanpungMainOwner.aaFinishing();
        boolean active = !ending && DanpungLane.proj();
        Class<?> owner, parser;
        Object cluster;
        Frame[] frames;
        int mask, mode, heading, seq, why, age, kind;
        synchronized (LOCK) {
            if (flight != ticket) return;
            if (ending || active) {
                schedule(event(ending ? FINISHING : ACTIVE, now()));
                return;
            }
            Frame primary = cache[PRIMARY_SLOT], remain = cache[REMAIN_SLOT];
            watch[15] = primary == null ? -1 : primary.ints[0];
            watch[16] = compassOnly ? 1 : 0;
            watch[17] = primary == null ? 0 : 1;
            watch[18] = remain == null ? -1 : remain.ints[3];
            watch[19] = remain != null && DanpungStockLanes.enabled() ? 1 : 0;
            if (event(PLAN, now()) != 1) return;
            mode = watch[15]; heading = watch[17]; seq = watch[18]; why = watch[19];
            age = watch[20]; kind = watch[21]; mask = watch[22];
            owner = dataClass; parser = parserClass; cluster = msgCluster;
            frames = cache.clone();
            if (mode == 2) {
                if (event(IDLE, now()) != 1) return;
                frames[PRIMARY_SLOT] = new Frame(TBT_INFO, java.util.Arrays.copyOfRange(watch, 15, 23), null, null);
            }
        }

        // An OEM method can block or call back through the same hooks. Do not hold LOCK across it.
        int count = 0, sent = 0;
        replaying.set(Boolean.TRUE);
        try {
            for (int i = 0; i < frames.length; i++) {
                Frame f = frames[i];
                if ((mask & (1 << i)) == 0 || f == null) continue;
                synchronized (LOCK) {
                    if (flight != ticket) break;
                    if (i != PRIMARY_SLOT && f != cache[i]) continue;
                }
                boolean ok = deliver(f, owner, parser, cluster, ticket);
                if (ok) count++;
                if (i == PRIMARY_SLOT) sent = ok ? mode : 3;
            }
        } finally {
            replaying.remove();
            synchronized (LOCK) { if (flight == ticket) flight = null; }
        }
        if (DanpungLog.on()) {
            int[] row = new int[128];
            row[0] = seq; row[1] = why; row[2] = sent; row[3] = kind;
            row[4] = heading; row[5] = count; row[6] = age;
            String text = DLanesBridge.line(162, row, 0, 0);
            if (text != null) DanpungLane.note("stocknavi", text);
        }
    }

    private static boolean deliver(Frame f, Class<?> owner, Class<?> parser, Object cluster, Object ticket) {
        try {
            if (f.type==MSG_REMAIN || f.type==MSG_SUB2C) {
                if (cluster==null) return false;
                Method m=DanpungStandard.distanceTarget(cluster,f.type==MSG_REMAIN);
                Object[] args=new Object[f.type==MSG_REMAIN?4:9];
                for (int i=0;i<args.length;i++) args[i]=f.ints[i];
                if (flight != ticket) return false;
                m.invoke(cluster, args);
            } else if (f.type == PARSER_TURN_LIST) {
                if (parser == null) return false;
                Method m = parser.getMethod("sendClusterParser", byte[].class, Integer.TYPE);
                if (flight != ticket) return false;
                m.invoke(null, copy(f.bytes), Integer.valueOf(f.type));
            } else {
                if (owner == null) return false;
                Method m = owner.getMethod("sendClusterData", Integer.TYPE, int[].class, double[].class,
                        String[].class, byte[].class);
                if (flight != ticket) return false;
                m.invoke(null, Integer.valueOf(f.type), copy(f.ints), null, copy(f.strings), copy(f.bytes));
            }
            return true;
        } catch (Throwable failed) { return false; }
    }
}
