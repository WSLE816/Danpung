package kr.danpung;

import kr.danpung.dnative.DLanesBridge;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.os.SystemProperties;
import android.util.Log;
import java.lang.reflect.Method;

public final class DanpungTrapBar implements Runnable {
    static final String ACTION = "kr.danpung.action.TRAPBAR";
    static final String NAVI = "com.mnsoft.navi";
    /** Held by system-uid processes only (DiPO and GPM run as android.uid.system): no other app can set the bar. */
    static final String PERMISSION = "android.permission.WRITE_SECURE_SETTINGS";
    static final int FLAG_RECEIVER_REGISTERED_ONLY = 0x40000000;
     
    private static final int OUTPUT = 27, STEP = 28, DUE = 29, CHECK = 30, LEASE = 31,
            EXPIRE = 32, STOCK = 33, CORRECT = 34, LIVE = 35, DELAY = 36,
            MIRROR_RECORD = 37, MIRROR_READ = 38, PAIR = 39;
    static final int BAR_INDEX = 11, FIELDS = 22;
    static final int PATH_AA = 1, PATH_CP = 2;
     
    static final int EV_ON = 1, EV_BAR = 2, EV_YIELD = 3, EV_STOCK = 4, EV_END = 5, EV_EXPIRE = 6, EV_FAIL = 7,
            EV_ATTACH = 8, EV_ATTACH_FAIL = 9, EV_SEND = 10, EV_SEND_END = 11, EV_SEND_FAIL = 12, EV_NOPROJ = 13,
            EV_SEND_GUIDE = 14, EV_SEND_MAIN = 15, EV_SEND_STEP = 16; // 17 was a ten-minute limit up to 1.0.4-r2
     
    static final int EV_HELD = 18;
     
    static final int EV_ZONE = 19;
    static final int KEY = 5;
    interface CpRenewal {
        boolean active(int[] key);
    }
    static volatile CpRenewal cpRenewal;
     

    // ---- sender state (DiPO, GPM), leaf lock SEND
    private static final Object SEND = new Object();
    // Phone sender, keyed by SEND. First nine words form the transaction.
    private static final int[] outbound = new int[24];
    private static String sendToken;
    private static boolean senderStarted;
    private static Object application;
     
    private static final int OUTPUT_REVISION = 23;

    // ---- navigation state, leaf lock LOCK
    private static final Object LOCK = new Object();
    private static int[] latest;
    private static final int BIND = 1, RESTORE = 2, HELD = 4, ZONE = 8, CLOSE = 16, SKIP = 32;
    // Navi policy (trap.rs), keyed by LOCK. [0..3] input, [4..9] decision.
    private static final int EVENT = 4, RESULT_BAR = 5, OWNER_PATH = 6, OWNER_BAR = 7, APPLIED = 8, ACTIONS = 9;
    private static final int[] navi = new int[20];
    private static String leaseToken;
    /** The packet itself is the receipt across nested and delayed cluster calls. */
    private static int stockCount, decidedCount;
    private static int[] outstanding;
    private static BroadcastReceiver receiver;
    private static Handler handler;
    private static Method clusterGetter;
    // barresult reasons only. The separate trapbar event numbering is unchanged.
    private static final int WARN_DISTANCE = 8;
    private static final String WARN_ACTION = "kr.danpung.action.WARN_BAR";
    private static final WarnBar MIRROR = new WarnBar();

    private static final int[] observations = new int[31]; // LOCK, 4 state + 5 facts + 22 fields
    private static int[] heldPending, zonePending;
    private static final Object LINE = new Object();
    private static final int[] trace = new int[128]; // LINE, 22 state + packed result

    private DanpungTrapBar() {}

    static long now() {
        return SystemClock.elapsedRealtime();
    }

    public static void ours(int path, int type, int bar) {
        try {
            if (type == 0) MIRROR.reset();
            else MIRROR.listen();
            long now = now();
            String receipt = bar > 0 ? DanpungMainOwner.activeToken(path) : null;
            boolean start;
            synchronized (SEND) {
                outbound[0] = path;
                outbound[1] = type;
                outbound[2] = bar;
                outbound[3] = (receipt != null ? 1 : 0) | (receipt != null && receipt.equals(sendToken) ? 2 : 0)
                        | (senderStarted ? 4 : 0);
                int flags = DLanesBridge.guidance(OUTPUT, outbound, now, 0);
                if (flags < 0) return;
                if ((flags & 4) != 0) sendToken = receipt;
                start = (flags & 2) != 0;
                if (start) senderStarted = true;
                if ((flags & 1) != 0) SEND.notifyAll();
            }
            if (start) {
                try {
                    // No Application (a host JVM, a process without one): no thread; the next AR output tries again.
                    if (application() == null) throw new IllegalStateException("no application");
                    Thread thread = new Thread(new DanpungTrapBar(), "danpung-trapbar");
                    thread.setDaemon(true);
                    thread.start();
                } catch (Throwable t) {
                    synchronized (SEND) {
                        senderStarted = false;
                    }
                }
            }
        } catch (Throwable ignored) {
            // the overlay is optional; the TBT output never depends on it
        }
    }

    /**
     * One sender step: {path, bar, ev} to broadcast now, or null. A change goes out at once (ev 10, or 11 for 0). A wanted
     * bar is repeated every second (ev 0, no line) while the state read before (why 0, key) still holds; the first
     * settled renewal of a run keeps its key, a later one with another key ends (ev 16). Within 250 ms of an output
     * the renewal goes out without the checks. A failed state (why 14 or 15) ends the run at that tick. There is no
     * limit of time: the bar lasts as long as the main guidance. An end sends 0 and waits for the next output.
     */
    static int[] senderStep(long now, int why, int[] key) {
        synchronized (SEND) {
            outbound[1] = why;
            outbound[2] = key != null && key.length == KEY ? 1 : 0;
            if (outbound[2] == 1) System.arraycopy(key, 0, outbound, 4, KEY);
            return DLanesBridge.guidance(STEP, outbound, now, 0) == 1
                    ? java.util.Arrays.copyOf(outbound, 3) : null;
        }
    }

    private static long dueIn(long now) {
        return DLanesBridge.guidance(DUE, outbound, now, 0) - 1L;
    }

    @Override public void run() {
        // Successful AA and CP reads fill all five slots. Rust takes a copy when settled.
        int[] key = new int[KEY];
        while (true) {
            int path, seen;
            synchronized (SEND) {
                try {
                    long wait = dueIn(now());
                    if (wait != 0L) {
                        if (wait < 0L) SEND.wait();
                        else SEND.wait(wait);
                        continue;
                    }
                } catch (InterruptedException e) {
                    senderStarted = false;
                    return;
                }
                path = outbound[0];
                seen = outbound[OUTPUT_REVISION];
            }
            // Lock order: ours() runs under the DanpungLane monitor (GPM) or the DanpungCpTurn lock (DiPO clearSlots) and
            // then takes SEND, so the state is read with SEND released.
            int why = renewal(path, key);
            int[] step;
            String token;
            long stamp;
            synchronized (SEND) {
                if (outbound[OUTPUT_REVISION] != seen) continue; // an output came meanwhile: read the state again for it
                stamp = now();
                token = sendToken;
                step = senderStep(stamp, why, key);
            }
            if (step != null) broadcast(step[0], step[1], step[2], token, stamp);
        }
    }

    static int renewal(int path, int[] key) {
        try {
            DanpungGuide.Pub p = path == PATH_AA ? DanpungGuide.AA : path == PATH_CP ? DanpungGuide.CP : null;
            if (p == null) return EV_SEND_GUIDE;
            synchronized (DanpungLane.class) {
                // Plain field reads: phoneSuperseded() would also read and publish the hint from this thread.
                if (p.ended() || p.live() != 1 || p.superseded()) return EV_SEND_GUIDE;
            }
            if (path == PATH_AA) {
                if (DanpungAaLink.liveMainCluster() == null) return EV_SEND_MAIN;
                if (!DanpungMainOwner.canClear(DanpungMainOwner.AA)) return EV_SEND_MAIN;
                DanpungStandard.holdIdentity(key);
            } else {
                CpRenewal source = cpRenewal;
                if (source == null || !source.active(key)) return EV_SEND_MAIN;
                if (!DanpungMainOwner.canClear(DanpungMainOwner.CP)) return EV_SEND_MAIN;
            }
            return 0;
        } catch (Throwable t) {
            return EV_SEND_MAIN;
        }
    }

    /** The broadcast to the stock navigation process; a failure only writes ev 12. */
    static void broadcast(int path, int bar, int ev, String token, long stamp) {
        String source = path == PATH_AA ? "aa" : "cp";
        try {
            Context context = application();
            if (context == null) throw new IllegalStateException("no application");
            Intent intent = new Intent(ACTION);
            intent.setPackage(NAVI);
            intent.addFlags(FLAG_RECEIVER_REGISTERED_ONLY);
            intent.putExtra("v", 2);
            intent.putExtra("receipt", token);
            intent.putExtra("at", stamp);
            intent.putExtra("path", path);
            intent.putExtra("bar", bar);
            context.sendBroadcast(intent);
            if (ev != 0) line(source, ev, path, bar, -1, -1);
        } catch (Throwable t) {
            line(source, EV_SEND_FAIL, path, bar, -1, -1);
        }
    }

    /** The process's Application (hidden ActivityThread.currentApplication, read by reflection), cached once found. */
    static Context application() throws Exception {
        Object app = application;
        if (app == null) {
            app = Class.forName("android.app.ActivityThread").getMethod("currentApplication").invoke(null);
            application = app;
        }
        return (Context) app;
    }

    // ================================================================ receiver (stock navigation process)

    /** NAVIGATION.onCreate (the stock navigation Application). Registers once; a failure leaves stock as it was. */
    public static void attachNaviBar(Context context) {
        if (context == null) return;
        HandlerThread thread = null;
        Handler h;
        try {
            synchronized (LOCK) {
                if (receiver != null) return;
                receiver = new StockReceiver();
            }
            thread = new HandlerThread("danpung-trapbar");
            thread.start();
            h = new Handler(thread.getLooper());
            // Commit the protected receiver before publishing the worker to
            // any other observer. Never leave callbacks on a failed worker.
            context.registerReceiver(receiver, new IntentFilter(ACTION), PERMISSION, h);
        } catch (Throwable t) {
            if (thread != null) try { thread.quit(); } catch (Throwable ignored) { }
            synchronized (LOCK) { receiver = null; }
            line("stocknavi", EV_ATTACH_FAIL, 0, 0, -1, -1);
            return;
        }
        synchronized (LOCK) {
            handler = h;
            Warning.INSTANCE.context = context;
        }
        try { DanpungLaneOffer.attachNavi(context); } catch (Throwable ignored) { }
        try { DanpungMapTheme.attachNaviTheme(context, h); } catch (Throwable ignored) { }
        try { DanpungTunnel.attachNavi(context, h); } catch (Throwable ignored) { }
        try { DanpungStockCluster.attach(context, h); } catch (Throwable ignored) { }
        line("stocknavi", EV_ATTACH, 0, 0, -1, -1);
    }

    // Only the stock navigation hook registers this endpoint. The
    // projection apps send broadcasts but never own a cluster lease here.
    static final class StockReceiver extends BroadcastReceiver implements Runnable {
        @Override
        public void onReceive(Context context, Intent intent) {
            try {
                if (intent == null || !ACTION.equals(intent.getAction()) || intent.getIntExtra("v", 0) != 2) return;
                int path = intent.getIntExtra("path", 0), bar = intent.getIntExtra("bar", -1);
                int[] action = lease(path, bar, now(), projecting(), intent.getStringExtra("receipt"),
                        intent.getLongExtra("at", -1L));
                if (action == null) return; // a late broadcast must not postpone the current expiry
                perform(path, action);
                Handler h;
                synchronized (LOCK) {
                    h = handler;
                }
                if (h != null && bar > 0) {
                    h.removeCallbacks(this);
                    long delay;
                    synchronized (LOCK) { delay = DLanesBridge.guidance(DELAY, navi, now(), 0); }
                    h.postDelayed(this, Math.max(0L, delay) + 50L);
                }
            } catch (Throwable ignored) {
                // stock keeps its own record
            }
        }

        @Override
        public void run() {
            try {
                int path;
                synchronized (LOCK) {
                    path = navi[OWNER_PATH];
                }
                perform(path, expire(now()));
            } catch (Throwable ignored) {
                // stock keeps its own record
            }
        }
    }

    /**
     * A lease message: {ev} or {ev, 22 record values} to send. Bar 0 ends the lease of that path. A renewal with the
     * bar already applied sends nothing; a record that yields() (ev 3 once) sends nothing.
     */
    static int[] lease(int path, int bar, long now, boolean projecting, String receipt, long stamp) {
        synchronized (LOCK) {
            if (receipt == null) return null;
            navi[0] = path;
            navi[1] = bar;
            navi[2] = (receipt.equals(leaseToken) ? 1 : 0)
                    | (bar != 0 && DanpungMainOwner.current(path, receipt, now) ? 2 : 0)
                    | (projecting ? 4 : 0);
            // Do not advance a camera timer for a rejected or delayed broadcast.
            if (DLanesBridge.guidance(CHECK, navi, now, stamp) != 1) return null;
            navi[3] = projecting && bar > 0 ? Warning.INSTANCE.level(now) : 0;
            if (projecting && bar > 0 && navi[3] == 0 && yields(latest, now)) navi[2] |= 8;
            if (DLanesBridge.guidance(LEASE, navi, now, stamp) != 1) return null;
            if ((navi[ACTIONS] & BIND) != 0) leaseToken = receipt;
            return action();
        }
    }

    static int[] expire(long now) {
        synchronized (LOCK) {
            return DLanesBridge.guidance(EXPIRE, navi, now, 0) == 1 ? action() : null;
        }
    }

    private static int[] action() {
        int ev = navi[EVENT], bar = navi[RESULT_BAR], flags = navi[ACTIONS];
        if ((flags & CLOSE) != 0) observations[2] = 0;
        if ((flags & HELD) != 0) heldPending = observation(85, ev != 0, navi[OWNER_PATH], navi[OWNER_BAR], 0, latest);
        if ((flags & ZONE) != 0) zonePending = observation(86, false, navi[OWNER_PATH], navi[OWNER_BAR], 1, latest);
        return packet(ev,bar,flags & RESTORE,latest);
    }

    private static int[] packet(int event, int bar, int flags, int[] record) {
        int[] out = new int[FIELDS+1];
        out[0] = flags | (record == null ? 0 : 1);
        if (record != null) System.arraycopy(record,0,out,1,FIELDS);
        int size = DLanesBridge.guidance(206,out,event,bar);
        if (size != out.length) return size == 1 ? new int[]{out[0]} : null;
        decidedCount = stockCount;
        return outstanding = out;
    }

    private static boolean guard() {
        try { return SystemProperties.getInt("persist.danpung.warn.guard", 1) != 0; }
        catch (Throwable ignored) { return true; }
    }

    /**
     * Under LOCK. A turn bar beside a warning distance would be read as its bar. So our turn bar gives way to a bar of
     * stock's own and to a warning while a distance of 1 km or less stands on the display, but not to a warning without
     * one: the distance that a warning before it left behind does not count.
     */
    private static boolean yields(int[] v, long now) {
        return Warning.INSTANCE.yields(v, now);
    }

    static int[] pairWarning(int role, int[] out, int meters) {
        if (out != null && DLanesBridge.guidance(PAIR, out, 0, meters) == 1) {
            out[2] = MIRROR.read(role);
        }
        return out;
    }

    static boolean warningActive(int role) {
        return MIRROR.read(role) > 0;
    }

    /** Navi may lack write access to shared properties. Receive only its
     * package-targeted, permission-checked samples in the projection app.
     * Registration runs off the synchronous main-TBT output path. */
    private static final class WarnBar extends BroadcastReceiver implements Runnable {
        private volatile boolean listening;
        private long retry;
        // Request 0..4 enters JNI, 5..9 carries the accepted path, bar, cycle and stamp.
        private final int[] packet = new int[10];

        synchronized void listen() {
            if (listening) return;
            long t = now();
            int delay=DLanesBridge.guidance(181,new int[]{3},t,retry);
            if (delay<=0) return;
            retry=t+delay;
            DanpungGuide.post(this, 0L);
        }

        @Override public void run() {
            if (listening) return;
            try {
                Context app = application();
                if (app == null) return;
                app.registerReceiver(this, new IntentFilter(WARN_ACTION), PERMISSION, null);
                listening = true;
            } catch (Throwable unavailable) { /* retry after a later successful turn */ }
        }

        synchronized void reset() {
            packet[0] = 0;
            DLanesBridge.guidance(MIRROR_READ, packet, now(), 0);
        }

        @Override public synchronized void onReceive(Context app, Intent value) {
            try {
                if (!listening || value == null || !WARN_ACTION.equals(value.getAction())
                        || value.getIntExtra("v", 0) != 1) return;
                int gen = value.getIntExtra("gen", -1), p = value.getIntExtra("path", 0);
                int bar = value.getIntExtra("bar", -1);
                long at = value.getLongExtra("at", -1L), t = now();
                String receipt = value.getStringExtra("receipt");
                packet[0] = p;
                packet[1] = bar;
                packet[2] = gen;
                packet[3] = DanpungMapTheme.generation();
                packet[4] = receipt != null && receipt.equals(DanpungMainOwner.activeToken(p)) ? 1 : 0;
                DLanesBridge.guidance(MIRROR_RECORD, packet, t, at);
            } catch (Throwable malformed) { /* never apply unconfirmed samples */ }
        }

        synchronized int read(int role) {
            if (packet[6] == 0 || packet[5] != role) return 0;
            packet[0] = role;
            packet[3] = DanpungMapTheme.generation();
            packet[4] = guard() && DanpungMainOwner.activeToken(role) != null ? 1 : 0;
            int level = Math.max(0, DLanesBridge.guidance(MIRROR_READ, packet, now(), 0));
            return level;
        }
    }

    /**
     * In projection mode the OEM can keep barGraphLevel at zero for the whole
     * camera approach and send the measured range separately in 0x17e9.
     * All state below belongs to Navi's LOCK. No phone distance is used.
     */
    private static final class Warning implements Runnable {
        static final Warning INSTANCE = new Warning();
        private static final int RECORD = 20, RANGE = 21, READ = 22, YIELD = 23,
                CANCEL = 24, TICK = 26;
        private static final int RETRY = 64, NO_TIMER = 128, POST = 256, OWN_RELEASE = 512;
        private static final int SHOWN = 4, PATH = 6, CYCLE = 7;
        private static final int BIND = 1, QUEUE = 2, WAKE = 4, SCHEDULE = 8,
                RECHECK = 16, ACTIVE = 32, READABLE = 64;
        // The broadcast and Handler transaction stays on the Navi thread.
        // warning.rs owns the countdown, scale and warning lifetimes.
        private final int[] state = new int[86];
        private Context context;
        private int published;
        private long publishedAt, retryAt;
        private String owner, pendingOwner, retryToken;

        private boolean post(long delay) {
            if (handler == null) return false;
            handler.removeCallbacks(this);
            return handler.postDelayed(this, delay);
        }



        // Caller holds LOCK. Only comparison results for the owner and
        // pending writer are passed across JNI. No receipt leaves the JVM.
        private int event(int op, int[] input, boolean projection, long now) {
            return event(op, input, projection, now, 0);
        }
        private int event(int op, int[] input, boolean projection, long now, int timer) {
            boolean enabled = op != CANCEL && guard();
            String writer = enabled && (op == RANGE || owner != null || pendingOwner != null) ? DanpungMainOwner.writer(now) : null;
            state[0] = writer == null ? 0 : writer.startsWith("1;1;") ? PATH_AA : PATH_CP;
            state[1] = writer == null && op != TICK ? -1 : DanpungMapTheme.generation();
            state[2] = timer | (enabled ? 1 : 0) | (projection ? 2 : 0)
                    | (writer != null && writer.equals(owner) ? 4 : 0)
                    | (writer != null && writer.equals(pendingOwner) ? 8 : 0)
                    | (latest == null ? 0 : 16) | (published == 0 ? 0 : 32);
            state[3] = op == READ || op == TICK ? DanpungStandard.speedNow(now) : -1;
            state[5] = input == null ? 0 : Math.min(input.length, FIELDS);
            if (latest != null) System.arraycopy(latest, 0, state, 10, FIELDS);
            if (input != null) System.arraycopy(input, 0, state, 32, state[5]);
            if (DLanesBridge.guidance(op, state, now, 0) != 1) {
                java.util.Arrays.fill(state, 0);
                owner = pendingOwner = null;
                return op == YIELD ? 1 : 0;
            }
            int actions = state[8], result = state[9];
            if ((actions & ACTIVE) == 0) owner = null;
            else if ((actions & BIND) != 0) owner = writer;
            if (op == RECORD || op == RANGE) pendingOwner = (actions & QUEUE) != 0 ? writer : null;
            if ((actions & RECHECK) != 0) stockCount++;
            if ((actions & (SCHEDULE | WAKE)) != 0 && !post(0L) && (actions & SCHEDULE) != 0) clear();
            return result;
        }

        private void clear() { event(CANCEL, null, false, 0); }
        boolean yields(int[] v, long now) { return event(YIELD, v, false, now) == 1; }
        int level(long now) { return (state[8] & READABLE) != 0 ? event(READ, null, false, now) : 0; }

        void record(int[] v, boolean projection, long now) {
            retryToken = null;
            event(RECORD, v, projection, now);
            state[SHOWN] = 0;
        }

        void range(int[] v, long now) {
            event(RANGE, v, projecting(), now);
        }

        @Override public void run() {
            try {
                long now = now();
                DanpungStandard.holdSpeed(now);
                int[] action;
                int role;
                String release = null;
                int sequence;
                synchronized (LOCK) {
                    String retry = retryToken;
                    retryToken = null;
                    if (retry != null) {
                        // One bounded attempt. Recompute the current bar in act(), never replay
                        // an earlier lease value or a record from before a phone takeover.
                        int[] status={1,navi[APPLIED],state[8]&READABLE};
                        if (DLanesBridge.guidance(181,status,now,retryAt)!=1
                                || !DanpungMainOwner.current(state[PATH],retry,now)) return;
                    }
                    boolean phone = projecting();
                    int flags = retry == null ? 0 : RETRY;
                    int plan = event(TICK, null, phone, now, flags);
                    if ((plan & POST) != 0 && !post(1000L))
                        plan = event(TICK, null, phone, now, flags | NO_TIMER);
                    if ((plan & 255) == 0) return;
                    role = state[PATH];
                    if ((plan & OWN_RELEASE) != 0) release = SystemProperties.get(DanpungMainOwner.KEY, "");
                    sequence = stockCount;
                    action = packet(plan & 255, -1, RESTORE, latest);
                }
                if (!perform(role, action) && release != null) {
                    synchronized (LOCK) {
                        if (sequence == stockCount && DanpungMainOwner.current(role, release, now())
                                && post(250L)) {
                            retryToken = release;
                            retryAt = now;
                        }
                    }
                }
            } catch (Throwable ignored) {
                // The original range callback is never intercepted or replaced.
            } finally {
                publish();
            }
        }

        /** Only the Navi handler runs this method. A stationary camera gets
         * a heartbeat even when the trap record itself did not change. */
        private void publish() {
            try {
                Intent intent;
                Context app;
                synchronized (LOCK) {
                    app = context;
                    if (app == null) return;
                    long t = now();
                    int bar = level(t);
                    if (DLanesBridge.guidance(181,new int[]{2,bar,published},t,publishedAt)!=1) return;
                    String receipt = SystemProperties.get(DanpungMainOwner.KEY, "");
                    int path = state[PATH];
                    if (bar > 0 && !DanpungMainOwner.current(path, receipt, t)) return;
                    intent = new Intent(WARN_ACTION)
                            .setPackage(DanpungLane.packageFor(path == PATH_AA ? "aa" : "cp"))
                            .addFlags(FLAG_RECEIVER_REGISTERED_ONLY)
                            .putExtra("v", 1).putExtra("path", path).putExtra("gen", state[CYCLE])
                            .putExtra("bar", bar).putExtra("at", t).putExtra("receipt", receipt);
                    published = bar;
                    publishedAt = t;
                }
                app.sendBroadcast(intent);
            } catch (Throwable unavailable) { /* projection drops old samples automatically */ }
        }
    }

    static void warningDistance(int[] values) {
        synchronized (LOCK) {
            Warning.INSTANCE.range(values, now());
        }
    }

    private static boolean live(long now) {
        return DLanesBridge.guidance(LIVE, navi, now, 0) == 1 && DanpungMainOwner.current(navi[OWNER_PATH], leaseToken, now);
    }

    private static boolean applyStockWarning(int op, boolean projection, long now) {
        int camera = projection ? Warning.INSTANCE.level(now) : 0;
        navi[2] = (projection ? 4 : 0) | (projection && live(now) ? 2 : 0)
                | (projection && camera == 0 && yields(latest, now) ? 8 : 0);
        navi[3] = camera;
        if (DLanesBridge.guidance(op, navi, now, 0) != 1) return false;
        Warning.INSTANCE.state[Warning.SHOWN] = camera;
        if ((navi[ACTIONS] & CLOSE) != 0) observations[2] = 0;
        return true;
    }

    static int stock(int[] values, boolean reset, long now) {
        if (values == null) return -1;
        int[] copy = new int[FIELDS];
        System.arraycopy(values, 0, copy, 0, Math.min(values.length, FIELDS));
        boolean projecting = !reset && projecting();
        int ev, bar, path;
        int[] note = null, zoneNote = null;
        synchronized (LOCK) {
            Warning.INSTANCE.record(copy, projecting, now);
            latest = copy;
            stockCount++;
            if (!applyStockWarning(STOCK, projecting, now) || (navi[ACTIONS] & SKIP) != 0) return -1;
            path = Warning.INSTANCE.state[Warning.SHOWN] > 0 ? Warning.INSTANCE.state[Warning.PATH] : navi[OWNER_PATH];
            ev = navi[EVENT];
            bar = navi[RESULT_BAR];
            if ((navi[ACTIONS] & HELD) != 0) note = observation(85, ev != 0, path, navi[OWNER_BAR], 0, copy);
            if ((navi[ACTIONS] & ZONE) != 0) zoneNote = observation(86, true, path, navi[OWNER_BAR], 0, copy);
        }
        if (ev != 0) line("stocknavi", ev, path, bar < 0 ? copy[BAR_INDEX] : bar, 1, bar < 0 ? 1 : 0);
        decision(path, copy[BAR_INDEX], bar < 0 ? copy[BAR_INDEX] : bar,
                bar < 0 ? EV_YIELD : ev == 0 ? WARN_DISTANCE : EV_STOCK, 0);
        held(note);
        zoned(zoneNote);
        return bar;
    }

    /** LOCK holds the source only until the event is copied. Logging and Binder can re-enter. */
    private static int[] observation(int op, boolean edge, int path, int bar, int own, int[] record) {
        if (record == null && op == 86) { observations[2] = 0; return null; }
        int[] row = observations;
        row[4] = edge ? 1 : 0;
        row[5] = path;
        row[6] = bar;
        row[7] = own;
        java.util.Arrays.fill(row, 9, row.length, 0);
        if (record != null) System.arraycopy(record, 0, row, 9, Math.min(22, record.length));
        if (DLanesBridge.guidance(op, row, 0, 0) != 1 || record == null) return null;
        return java.util.Arrays.copyOfRange(row, 4, row.length);
    }

    /** DanpungStandard.hudTrapStock/hudTrapMessage: the stock record object, changed in place during a lease. */
    static void stockRecord(Object record, int[] values) {
        try {
            int bar = stock(values, false, now());
            if (bar >= 0) DanpungStandard.setTrapBar(record, bar);
        } catch (Throwable ignored) {
            // the stock record goes out as stock built it
        }
    }

    /** DanpungStandard.hudTrapMessage17: the 17-int call; returns the barGraphLevel argument to send. */
    static int stock17(int[] values) {
        try {
            int bar = stock(values, false, now());
            return bar >= 0 ? bar : values[BAR_INDEX];
        } catch (Throwable t) {
            return values[BAR_INDEX];
        }
    }

    /** DanpungStandard.hudTrapReset17: the stock clear on media unmount, remembered, never changed. */
    static void stockReset(int[] values) {
        try {
            stock(values, true, now());
        } catch (Throwable ignored) {
            // diagnostics only
        }
    }

    private static boolean perform(int path, int[] action) {
        boolean sent = false;
        try {
            sent = act(path, action);
            return sent;
        } finally {
            int[] note, zoneNote;
            synchronized (LOCK) {
                if (outstanding == action) outstanding = null;
                note = outstanding == null ? heldPending : null;
                zoneNote = outstanding == null ? zonePending : null;
                if (outstanding == null) heldPending = zonePending = null;
            }
            held(note);
            if (sent) zoned(zoneNote);
        }
    }

    private static int applyBarReceipt(int[] action, int phase, boolean sent) {
        int facts = (stockCount != decidedCount ? 1 : 0) | (action != outstanding ? 2 : 0) | (sent ? 4 : 0);
        return DLanesBridge.guidance(207,action,facts,phase);
    }

    private static boolean act(int path, int[] action) {
        if (action == null || action[0] == 0 && action.length == 1) return false;
        String source = path == PATH_AA ? "aa" : "cp";
        if (action.length == 1) {
            line("stocknavi", action[0], path, -1, latest() == null ? 0 : 1, action[0] == EV_YIELD ? 1 : 0);
            return false;
        }
        int[] record = new int[FIELDS];
        System.arraycopy(action, 1, record, 0, FIELDS);
        boolean warning;
        int before;
        synchronized (LOCK) {
            int plan = applyBarReceipt(action,0,false);
            if (plan <= 0) return false;
            warning = (plan & 8) != 0;
            before = latest == null ? -1 : latest[BAR_INDEX];
            if ((plan & 2) != 0) {
                if (path != navi[OWNER_PATH] || !live(now()) || !projecting() || yields(latest, now()) || Warning.INSTANCE.level(now()) > 0) {
                    navi[APPLIED] = 0;
                    return false;
                }
            }
            if ((plan & 4) != 0 || stockCount != decidedCount) {
                record = correction();
                if (record == null) return false;
                decidedCount = stockCount;
            }
        }
        boolean success = send(action,record);
        synchronized (LOCK) {
            int done = applyBarReceipt(action,1,success);
            if (done <= 0) return false;
            if ((done & 16) != 0) navi[APPLIED] = 0;
            if ((done & 32) != 0) Warning.INSTANCE.state[Warning.SHOWN] = 0;
        }
        decision(path, before, record[BAR_INDEX], action[0], success ? 1 : 2);
        if (!success) {
            line("stocknavi", EV_FAIL, path, record[BAR_INDEX], latest() == null ? 0 : 1, 0);
            return false;
        }
        int role = path == PATH_AA ? DanpungStandard.TRAP_AA : DanpungStandard.TRAP_CP;
        DanpungStandard.hudTrap(source, role, record);
        if (!warning && action[0] != 0) line("stocknavi", action[0], path, record[BAR_INDEX], latest() == null ? 0 : 1, 0);
        for (int phase = 2; ; phase++) {
            int[] fix;
            synchronized (LOCK) {
                if (applyBarReceipt(action,phase,false) != 4) break;
                decidedCount = stockCount;
                fix = correction();
            }
            if (fix == null || !send(action,fix)) break;
            DanpungStandard.hudTrap(source, role, fix);
        }
        return true;
    }

    private static int[] correction() {
        if (latest == null) return null;
        int[] record = latest.clone();
        if (applyStockWarning(CORRECT, projecting(), now()) && navi[RESULT_BAR] >= 0) record[BAR_INDEX] = navi[RESULT_BAR];
        return record;
    }

    /** Navigation process: a task on the trapbar HandlerThread (attach()), else on the main looper. */
    static boolean postNavi(Runnable task, long delay) {
        Handler h;
        synchronized (LOCK) {
            h = handler;
        }
        try {
            if (h != null) return h.postDelayed(task, delay);
        } catch (Throwable ignored) {
            // fall back to the main looper
        }
        return DanpungGuide.post(task, delay);
    }

    static void cancelNavi(Runnable task) {
        Handler h;
        synchronized (LOCK) {
            h = handler;
        }
        try {
            if (h != null) h.removeCallbacks(task);
            Handler main = DanpungGuide.handler;
            if (main != null) main.removeCallbacks(task);
        } catch (Throwable ignored) {
            // nothing pending
        }
    }

    /** Stock's projection gate (phone guidance owns the route); unreadable counts as off. */
    static boolean projecting() {
        try {
            return DanpungStandard.projection();
        } catch (Throwable t) {
            return false;
        }
    }

    private static int[] latest() {
        synchronized (LOCK) {
            return latest;
        }
    }

    static Object stockCluster() throws Exception {
        Method getter = clusterGetter;
        if (getter == null) {
            getter = Class.forName("com.mnsoft.navi.message.a").getMethod("al");
            clusterGetter = getter;
        }
        return getter.invoke(null);
    }

    /** updateTBTTrapInfoNew on stock's own NavigationCluster with a new NaviTbtTrapInfo; false on any failure. */
    private static boolean send(int[] action, int[] record) {
        try {
            Object cluster = stockCluster();
            if (cluster == null) return false;
            Class<?> type = Class.forName("com.hkmc.cluster.NavigationCluster$NaviTbtTrapInfo");
            Object value = build(type, record);
            synchronized (LOCK) {
                if (action != outstanding || stockCount != decidedCount) return false;
            }
            return deliver(cluster, value);
        } catch (Throwable t) {
            return false;
        }
    }

    /** A new record object of type with the 22 fields by name (DanpungStandard.TRAP_FIELDS). */
    static Object build(Class<?> type, int[] values) throws Exception {
        Object record = type.newInstance();
        DanpungStandard.fillTrap(record, values);
        return record;
    }

    static boolean deliver(Object cluster, Object record) throws Exception {
        cluster.getClass().getMethod("updateTBTTrapInfoNew", record.getClass()).invoke(cluster, record);
        return true;
    }

    private static void decision(int path, int before, int after, int reason, int tx) {
        if (DanpungLog.developer()) emit("stocknavi", 87, new int[]{path, before, after, reason, tx});
    }

    static void line(String source, int ev, int path, int bar, int stock, int zone) {
        if (DanpungLog.metrics()) emit(source, 88, new int[]{ev, path, bar, stock, zone});
    }

    private static void held(int[] note) { if (note != null && DanpungLog.metrics()) emit("stocknavi", 89, note); }
    private static void zoned(int[] note) { if (note != null && DanpungLog.metrics()) emit("stocknavi", 90, note); }

    private static void emit(String source, int op, int[] note) {
        try {
            String message;
            synchronized (LINE) {
                System.arraycopy(note, 0, trace, 22, note.length);
                int n = DLanesBridge.guidance(op, trace, DanpungLog.generation(), 0L);
                message = n <= 400 ? DLanesBridge.packedText(trace, 22, n) : null;
                if (message == null) return;
            }
            if (op == 87) DanpungLane.note(source, message);
            else Log.i(DanpungLane.TAG, (DanpungLog.on() ? DanpungLane.stamp() : "dp") + " src=" + source + " " + message);
        } catch (Throwable unavailable) { /* Diagnostics never change the active bar. */ }
    }
}
