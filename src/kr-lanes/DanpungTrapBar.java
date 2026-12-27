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

public final class DanpungTrapBar extends BroadcastReceiver implements Runnable {
    static final String ACTION = "kr.danpung.action.TRAPBAR";
    static final String NAVI = "com.mnsoft.navi";
    /** Held by system-uid processes only (DiPO and GPM run as android.uid.system): no other app can set the bar. */
    static final String PERMISSION = "android.permission.WRITE_SECURE_SETTINGS";
    static final int FLAG_RECEIVER_REGISTERED_ONLY = 0x40000000;
     
    private static final int OUTPUT = 27, STEP = 28, DUE = 29, CHECK = 30, LEASE = 31,
            EXPIRE = 32, STOCK = 33, CORRECT = 34, LIVE = 35, DELAY = 36,
            MIRROR_RECORD = 37, MIRROR_READ = 38, PAIR = 39;
    static final int BAR_INDEX = 11, FIELDS = 22, OVER_SPEED_ALARM = 2;
    static final int PATH_AA = 1, PATH_CP = 2;
     
    static final int EV_ON = 1, EV_BAR = 2, EV_YIELD = 3, EV_STOCK = 4, EV_END = 5, EV_EXPIRE = 6, EV_FAIL = 7,
            EV_ATTACH = 8, EV_ATTACH_FAIL = 9, EV_SEND = 10, EV_SEND_END = 11, EV_SEND_FAIL = 12, EV_NOPROJ = 13,
            EV_SEND_GUIDE = 14, EV_SEND_MAIN = 15, EV_SEND_STEP = 16; // 17 was a ten-minute limit up to 1.0.4-r2
     
    static final int EV_HELD = 18;
     
    static final int EV_ZONE = 19;
    /** The record indices an ev 19 line carries, in line order: HELD_FIELDS and overSpeedAlarm (2). */
    static final int[] ZONE_FIELDS = {0, 1, 2, 3, 4, 5, 6, 7, 9, 10, 11, 13, 17, 18, 19, 21};
    /** The record indices an ev 18 line carries, in line order: warning fields, warningZone4 (19) and the bar (11). */
    static final int[] HELD_FIELDS = {0, 1, 3, 4, 5, 6, 7, 9, 10, 11, 13, 17, 18, 19, 21};
     
    static final int KEY = 5;
    interface CpRenewal {
        boolean active(int[] key);
    }
    static volatile CpRenewal cpRenewal;
     
    private static final int MAX_SEQUENCE = 99999999;

    // ---- sender state (DiPO, GPM), leaf lock SEND
    private static final Object SEND = new Object();
    // Phone sender, keyed by SEND. First nine words form the transaction.
    private static final int[] outbound = new int[24];
    private static String sendToken;
    private static boolean senderStarted;
    private static Object application;
     
    private static int outputs;

    // ---- navigation state, leaf lock LOCK
    private static final Object LOCK = new Object();
    private static int[] latest;
    private static final int BIND = 1, RESTORE = 2, HELD = 4, ZONE = 8, CLOSE = 16, SKIP = 32;
    // Navi policy (trap.rs), keyed by LOCK. [0..3] input, [4..9] decision.
    private static final int EVENT = 4, RESULT_BAR = 5, OWNER_PATH = 6, OWNER_BAR = 7, APPLIED = 8, ACTIONS = 9;
    private static final int[] navi = new int[20];
    private static String leaseToken;
    private static int resultSequence;
    private static String lastResult;
    /** Stock trap records seen, and the count when the last own send was decided (single receiver thread). */
    private static int stockCount, decidedCount;
    private static DanpungTrapBar receiver;
    private static Handler handler;
    private static Method clusterGetter;
    // barresult reasons only. The separate trapbar event numbering is unchanged.
    private static final int WARN_DISTANCE = 8, WARN_RELEASE = 9;
    private static final Warning WARNING = new Warning();
    private static final String WARN_ACTION = "kr.danpung.action.WARN_BAR";
    private static final WarnBar MIRROR = new WarnBar();

    private static int yields;
    private static int[] heldPending;
     
    private static boolean zoneOn;
    private static int zoneRuns, zoneCalls;
    private static int[] zonePending;

    // ---- trapbar line state, leaf lock LINE
    private static final Object LINE = new Object();
    private static int lineSequence, lineGeneration;
    private static String lastLine;
    /** The key of the last ev 18 line written: yield number, path, our bar; and the log generation it belongs to. */
    private static int heldYield, heldPath, heldBar, heldGeneration;
    /** The key of the last ev 19 line written: zone run, path, our bar; and the log generation it belongs to. */
    private static int zoneRun, zonePath, zoneBar, zoneGeneration;

    private final boolean navigation;

    public DanpungTrapBar() {
        this(false);
    }

    private DanpungTrapBar(boolean navigation) {
        this.navigation = navigation;
    }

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
                outputs = outputs >= MAX_SEQUENCE ? 1 : outputs + 1;
                if ((flags & 4) != 0) sendToken = receipt;
                start = (flags & 2) != 0;
                if (start) senderStarted = true;
                if ((flags & 1) != 0) SEND.notifyAll();
            }
            if (start) {
                try {
                    // No Application (a host JVM, a process without one): no thread; the next AR output tries again.
                    if (application() == null) throw new IllegalStateException("no application");
                    Thread thread = new Thread(new DanpungTrapBar(false), "danpung-trapbar");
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

    private void sender() {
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
                seen = outputs;
            }
            // Lock order: ours() runs under the DanpungLane monitor (GPM) or the DanpungCpTurn lock (DiPO clearSlots) and
            // then takes SEND, so the state is read with SEND released.
            int why = renewal(path, key);
            int[] step;
            String token;
            long stamp;
            synchronized (SEND) {
                if (outputs != seen) continue; // an output came meanwhile: read the state again for it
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
                if (p.ended || p.live != 1 || p.superseded) return EV_SEND_GUIDE;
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
    public static void attach(Context context) {
        try {
            synchronized (LOCK) {
                if (receiver != null) return;
                receiver = new DanpungTrapBar(true);
            }
            HandlerThread thread = new HandlerThread("danpung-trapbar");
            thread.start();
            Handler h = new Handler(thread.getLooper());
            synchronized (LOCK) {
                handler = h;
                WARNING.context = context;
            }
            DanpungLaneOffer.attachNavi(context);
            try { DanpungMapTheme.attach(context, h); } catch (Throwable ignored) { }
            try { DanpungTunnel.attachNavi(context, h); } catch (Throwable ignored) { }
            context.registerReceiver(receiver, new IntentFilter(ACTION), PERMISSION, h);
            DanpungStockCluster.attach(context, h);
            line("stocknavi", EV_ATTACH, 0, 0, -1, -1);
        } catch (Throwable t) {
            synchronized (LOCK) {
                receiver = null; // a later attach may try again
                handler = null;
            }
            line("stocknavi", EV_ATTACH_FAIL, 0, 0, -1, -1);
        }
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        try {
            if (intent == null || !ACTION.equals(intent.getAction()) || intent.getIntExtra("v", 0) != 2) return;
            int path = intent.getIntExtra("path", 0), bar = intent.getIntExtra("bar", -1);
            if ((path != PATH_AA && path != PATH_CP) || bar < 0 || bar > 100) return;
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
        if (!navigation) {
            sender();
            return;
        }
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
            navi[3] = projecting && bar > 0 ? WARNING.level(now) : 0;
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
        decidedCount = stockCount;
        int ev = navi[EVENT], bar = navi[RESULT_BAR], flags = navi[ACTIONS];
        if ((flags & CLOSE) != 0) zoneOn = false;
        if ((flags & HELD) != 0) heldPending = heldNote(ev != 0, navi[OWNER_PATH], navi[OWNER_BAR], latest);
        if ((flags & ZONE) != 0) zonePending = zoneNote(false, navi[OWNER_PATH], navi[OWNER_BAR], 1, latest);
        if (bar < 0 && (flags & RESTORE) == 0) return new int[] {ev};
        int[] record = latest != null ? latest.clone() : neutral();
        if (bar >= 0) record[BAR_INDEX] = bar;
        return withEvent(ev, record);
    }

    private static int[] withEvent(int ev, int[] record) {
        int[] out = new int[FIELDS + 1];
        out[0] = ev;
        System.arraycopy(record, 0, out, 1, FIELDS);
        return out;
    }

    static int[] neutral() {
        int[] record = new int[FIELDS];
        record[OVER_SPEED_ALARM] = 3;
        return record;
    }

    /** True when the record reports an active camera, trap, warning zone or toll. Null: false. */
    static boolean zone(int[] v) {
        return v != null && DLanesBridge.guidance(25, v, 0, 0) == 1;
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
        return WARNING.yields(v, now);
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
            if (t < retry) return;
            retry = t + 5000L;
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
        private static final int RECORD = 20, RANGE = 21, READ = 22, YIELD = 23,
                CANCEL = 24, RETAIN = 26;
        private static final int BIND = 1, QUEUE = 2, WAKE = 4, SCHEDULE = 8,
                RECHECK = 16, ACTIVE = 32, SUSPENDED = 64;
        // The broadcast and Handler transaction stays on the Navi thread.
        // warning.rs owns the countdown, scale and warning lifetimes.
        private final int[] state = new int[86];
        private Context context;
        private int published, shown, path, cycle;
        private long publishedAt, retryAt;
        private String owner, pendingOwner, retryToken;

        private boolean post(long delay) {
            if (handler == null) return false;
            handler.removeCallbacks(this);
            return handler.postDelayed(this, delay);
        }

        private boolean active() { return (state[8] & ACTIVE) != 0; }
        private boolean suspended() { return (state[8] & SUSPENDED) != 0; }

        // Caller holds LOCK. Only comparison results for the owner and
        // pending writer are passed across JNI. No receipt leaves the JVM.
        private int event(int op, int[] input, boolean projection, long now) {
            boolean enabled = op != CANCEL && guard();
            String writer = enabled && (op == RANGE || owner != null || pendingOwner != null) ? DanpungMainOwner.writer(now) : null;
            state[0] = writer == null ? 0 : writer.startsWith("1;1;") ? PATH_AA : PATH_CP;
            state[1] = writer == null ? -1 : DanpungMapTheme.generation();
            state[2] = (enabled ? 1 : 0) | (projection ? 2 : 0)
                    | (writer != null && writer.equals(owner) ? 4 : 0)
                    | (writer != null && writer.equals(pendingOwner) ? 8 : 0)
                    | (latest == null ? 0 : 16) | (published == 0 ? 0 : 32);
            state[3] = op == READ ? DanpungStandard.speedNow(now) : -1;
            state[4] = shown;
            state[5] = input == null ? 0 : Math.min(input.length, FIELDS);
            if (latest != null) System.arraycopy(latest, 0, state, 10, FIELDS);
            if (input != null) System.arraycopy(input, 0, state, 32, state[5]);
            if (DLanesBridge.guidance(op, state, now, 0) != 1) {
                java.util.Arrays.fill(state, 0);
                owner = pendingOwner = null;
                return op == YIELD ? 1 : 0;
            }
            path = state[6];
            cycle = state[7];
            int actions = state[8], result = state[9];
            if (!active()) owner = null;
            else if ((actions & BIND) != 0) owner = writer;
            if (op == RECORD || op == RANGE) pendingOwner = (actions & QUEUE) != 0 ? writer : null;
            if ((actions & RECHECK) != 0) stockCount++;
            if ((actions & (SCHEDULE | WAKE)) != 0 && !post(0L) && (actions & SCHEDULE) != 0) clear();
            return result;
        }

        private void clear() { event(CANCEL, null, false, 0); }
        boolean yields(int[] v, long now) { return event(YIELD, v, false, now) == 1; }
        int level(long now) { return active() && !suspended() ? event(READ, null, false, now) : 0; }

        void record(int[] v, boolean projection, long now) {
            retryToken = null;
            event(RECORD, v, projection, now);
            shown = 0;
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
                        if (navi[APPLIED] != 0 || (active() && !suspended()) || now < retryAt || now - retryAt >= 1000L
                                || !DanpungMainOwner.current(path, retry, now)) return;
                    } else if (!active() && shown == 0) return;
                    boolean phone = projecting();
                    if (cycle != DanpungMapTheme.generation() || !phone && shown == 0) {
                        clear();
                        shown = 0;
                        return;
                    }
                    // Stock takes the route back without painting the strip. Give it its own newest record once.
                    if (!phone) clear();
                    int next = level(now);
                    if (next > 0 && !post(1000L)) next = 0;
                    if (next == 0 && event(RETAIN, null, false, now) == 0) clear();
                    if (latest == null || retry == null && shown == next) return;
                    role = path;
                    if (next == 0 && retry == null) release = SystemProperties.get(DanpungMainOwner.KEY, "");
                    sequence = decidedCount = stockCount;
                    action = withEvent(next > 0 ? WARN_DISTANCE : WARN_RELEASE, latest);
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
                    if (bar == published && (bar == 0 || t - publishedAt < 1000L)) return;
                    String receipt = SystemProperties.get(DanpungMainOwner.KEY, "");
                    if (bar > 0 && !DanpungMainOwner.current(path, receipt, t)) return;
                    intent = new Intent(WARN_ACTION)
                            .setPackage(DanpungLane.packageFor(path == PATH_AA ? "aa" : "cp"))
                            .addFlags(FLAG_RECEIVER_REGISTERED_ONLY)
                            .putExtra("v", 1).putExtra("path", path).putExtra("gen", cycle)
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
            WARNING.range(values, now());
        }
    }

    private static boolean live(long now) {
        return DLanesBridge.guidance(LIVE, navi, now, 0) == 1 && DanpungMainOwner.current(navi[OWNER_PATH], leaseToken, now);
    }

    private static boolean display(int op, boolean projection, long now) {
        int camera = projection ? WARNING.level(now) : 0;
        navi[2] = (projection ? 4 : 0) | (projection && live(now) ? 2 : 0)
                | (projection && camera == 0 && yields(latest, now) ? 8 : 0);
        navi[3] = camera;
        if (DLanesBridge.guidance(op, navi, now, 0) != 1) return false;
        WARNING.shown = camera;
        if ((navi[ACTIONS] & CLOSE) != 0) zoneOn = false;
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
            WARNING.record(copy, projecting, now);
            latest = copy;
            stockCount++;
            if (!display(STOCK, projecting, now) || (navi[ACTIONS] & SKIP) != 0) return -1;
            path = WARNING.shown > 0 ? WARNING.path : navi[OWNER_PATH];
            ev = navi[EVENT];
            bar = navi[RESULT_BAR];
            if ((navi[ACTIONS] & HELD) != 0) note = heldNote(ev != 0, path, navi[OWNER_BAR], copy);
            if ((navi[ACTIONS] & ZONE) != 0) zoneNote = zoneNote(true, path, navi[OWNER_BAR], 0, copy);
        }
        if (ev != 0) line("stocknavi", ev, path, bar < 0 ? copy[BAR_INDEX] : bar, 1, bar < 0 ? 1 : 0);
        decision(path, copy[BAR_INDEX], bar < 0 ? copy[BAR_INDEX] : bar,
                bar < 0 ? EV_YIELD : ev == 0 ? WARN_DISTANCE : EV_STOCK, 0);
        held(note);
        zoned(zoneNote);
        return bar;
    }

    /**
     * Under LOCK, for the ev 18 line only: {yield number, path, our held-back bar, HELD_FIELDS values of record}. first
     * = this call starts the yield. Never throws and changes nothing the overlay reads; null when there is nothing to say.
     */
    private static int[] heldNote(boolean first, int path, int bar, int[] record) {
        try {
            if (first) yields = yields >= MAX_SEQUENCE ? 1 : yields + 1;
            if (record == null || bar <= 0) return null;
            int[] note = new int[3 + HELD_FIELDS.length];
            note[0] = yields;
            note[1] = path;
            note[2] = bar;
            for (int i = 0; i < HELD_FIELDS.length; i++) {
                note[3 + i] = HELD_FIELDS[i] < record.length ? record[HELD_FIELDS[i]] : 0;
            }
            return note;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Under LOCK, for the ev 19 line only: keeps the zone run (our bar in force while the newest stock record is a
     * zone with bar 0) and returns {run, path, our bar, own, calls, ZONE_FIELDS values of record}, or null when the
     * record is no zone (the run ends). stockCall = this is a stock trap call (counted). Never throws and changes
     * nothing the overlay reads.
     */
    private static int[] zoneNote(boolean stockCall, int path, int bar, int own, int[] record) {
        try {
            if (!zone(record)) {
                zoneOn = false;
                return null;
            }
            if (!zoneOn) {
                zoneOn = true;
                zoneRuns = zoneRuns >= MAX_SEQUENCE ? 1 : zoneRuns + 1;
                zoneCalls = 0;
            }
            if (stockCall && zoneCalls < MAX_SEQUENCE) zoneCalls++;
            if (bar <= 0) return null;
            int[] note = new int[5 + ZONE_FIELDS.length];
            note[0] = zoneRuns;
            note[1] = path;
            note[2] = bar;
            note[3] = own;
            note[4] = zoneCalls;
            for (int i = 0; i < ZONE_FIELDS.length; i++) {
                note[5 + i] = ZONE_FIELDS[i] < record.length ? record[ZONE_FIELDS[i]] : 0;
            }
            return note;
        } catch (Throwable t) {
            return null;
        }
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
                note = heldPending;
                heldPending = null;
                zoneNote = zonePending;
                zonePending = null;
            }
            held(note);
            if (sent) zoned(zoneNote);
        }
    }

    /**
     * Sends {ev, record} when it carries a record (our own trap call through stock's NavigationCluster), then the line.
     * True when a call of ours went out.
     */
    private static boolean act(int path, int[] action) {
        if (action == null || action[0] == 0 && action.length == 1) return false;
        String source = path == PATH_AA ? "aa" : "cp";
        if (action.length == 1) {
            line("stocknavi", action[0], path, -1, latest() == null ? 0 : 1, action[0] == EV_YIELD ? 1 : 0);
            return false;
        }
        int[] record = new int[FIELDS];
        System.arraycopy(action, 1, record, 0, FIELDS);
        boolean warning = action[0] == WARN_DISTANCE || action[0] == WARN_RELEASE;
        int before;
        synchronized (LOCK) {
            before = latest == null ? -1 : latest[BAR_INDEX];
            if (action[0] == WARN_RELEASE && stockCount != decidedCount) return false;
            if (action[0] == EV_ON || action[0] == EV_BAR) {
                if (path != navi[OWNER_PATH] || !live(now()) || !projecting() || yields(latest, now()) || WARNING.level(now()) > 0) {
                    navi[APPLIED] = 0;
                    return false;
                }
            }
            if (warning || stockCount != decidedCount) {
                record = correction();
                if (record == null) return false;
                decidedCount = stockCount;
            }
        }
        boolean success = send(record);
        decision(path, before, record[BAR_INDEX], action[0], success ? 1 : 2);
        if (success) {
            DanpungStandard.hudTrap(source, path == PATH_AA ? DanpungStandard.TRAP_AA : DanpungStandard.TRAP_CP, record);
            if (!warning && action[0] != 0) line("stocknavi", action[0], path, record[BAR_INDEX], latest() == null ? 0 : 1, 0);
            // A stock record came in after the decision: ours may have gone out over it. Send the state as it is now.
            for (int round = 0; round < 3; round++) {
                int[] fix;
                synchronized (LOCK) {
                    if (stockCount == decidedCount) break;
                    decidedCount = stockCount;
                    fix = correction();
                }
                if (fix == null || !send(fix)) break;
                DanpungStandard.hudTrap(source, path == PATH_AA ? DanpungStandard.TRAP_AA : DanpungStandard.TRAP_CP, fix);
            }
            return true;
        }
        synchronized (LOCK) {
            navi[APPLIED] = 0; // try again on the next renewal
            if (warning) WARNING.shown = 0;
        }
        line("stocknavi", EV_FAIL, path, record[BAR_INDEX], latest() == null ? 0 : 1, 0);
        return false;
    }

    /** Under LOCK: the newest stock record with our bar while a lease holds and it does not yield, else unchanged. */
    private static int[] correction() {
        if (latest == null) return null;
        int[] record = latest.clone();
        if (display(CORRECT, projecting(), now()) && navi[RESULT_BAR] >= 0) record[BAR_INDEX] = navi[RESULT_BAR];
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
    static boolean send(int[] record) {
        try {
            Object cluster = stockCluster();
            if (cluster == null) return false;
            Class<?> type = Class.forName("com.hkmc.cluster.NavigationCluster$NaviTbtTrapInfo");
            return deliver(cluster, build(type, record));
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

    // ================================================================ trapbar line

    /**
     * trapbar v=1 seq= ev= path= bar= stock= zone=: numbers only, logcat only (the filter's nav stream), on change
     * of everything but seq, only while the log switch is on. stock 1 = a stock record is known, zone 1 = it yields.
     */
    /** tx=0: argument handed to the stock call, 1: our call returned, 2: our call failed. */
    private static void decision(int path, int before, int after, int reason, int tx) {
        try {
            if (!DanpungLog.developer()) return;
            String body = " path=" + path + " old=" + DanpungStandard.clamp(before, -1, 255)
                    + " new=" + DanpungStandard.clamp(after, -1, 255) + " why=" + reason + " tx=" + tx;
            int seq;
            synchronized (LINE) {
                if (body.equals(lastResult)) return;
                lastResult = body;
                resultSequence = resultSequence >= MAX_SEQUENCE ? 1 : resultSequence + 1;
                seq = resultSequence;
            }
            DanpungLane.note("stocknavi", "barresult v=1 seq=" + seq + body);
        } catch (Throwable ignored) { }
    }

    static void line(String source, int ev, int path, int bar, int stock, int zone) {
        try {
            if (!DanpungLog.metrics()) return;
            String body = "ev=" + ev + " path=" + path + " bar=" + DanpungStandard.clamp(bar, -1, 100) + " stock=" + stock
                    + " zone=" + zone;
            int sequence;
            synchronized (LINE) {
                int generation = DanpungLog.generation();
                if (generation != lineGeneration) {
                    lineGeneration = generation;
                    lastLine = null;
                }
                if (body.equals(lastLine)) return;
                lastLine = body;
                lineSequence = lineSequence >= MAX_SEQUENCE ? 1 : lineSequence + 1;
                sequence = lineSequence;
            }
            Log.i(DanpungLane.TAG, (DanpungLog.on() ? DanpungLane.stamp() : "dp") + " src=" + source + " trapbar v=1 seq=" + sequence + " " + body);
        } catch (Throwable ignored) {
            // diagnostics only
        }
    }

    private static void held(int[] note) {
        try {
            if (note == null || note.length != 3 + HELD_FIELDS.length || !DanpungLog.metrics()) return;
            StringBuilder body = new StringBuilder("ev=").append(EV_HELD).append(" path=").append(note[1]).append(" bar=")
                    .append(DanpungStandard.clamp(note[2], -1, 100)).append(" stock=1 zone=1");
            for (int i = 0; i < HELD_FIELDS.length; i++) {
                body.append(" f").append(HELD_FIELDS[i]).append('=')
                        .append(DanpungStandard.clamp(note[3 + i], -99999999, 99999999));
            }
            String text = body.toString();
            int sequence;
            synchronized (LINE) {
                int generation = DanpungLog.generation();
                if (generation != heldGeneration) {
                    heldGeneration = generation;
                    heldYield = 0;
                }
                if (note[0] == heldYield && note[1] == heldPath && note[2] == heldBar) return;
                heldYield = note[0];
                heldPath = note[1];
                heldBar = note[2];
                lastLine = text;
                lineSequence = lineSequence >= MAX_SEQUENCE ? 1 : lineSequence + 1;
                sequence = lineSequence;
            }
            Log.i(DanpungLane.TAG, (DanpungLog.on() ? DanpungLane.stamp() : "dp") + " src=stocknavi trapbar v=1 seq=" + sequence + " " + text);
        } catch (Throwable ignored) {
            // diagnostics only
        }
    }

    private static void zoned(int[] note) {
        try {
            if (note == null || note.length != 5 + ZONE_FIELDS.length || !DanpungLog.metrics()) return;
            StringBuilder body = new StringBuilder("ev=").append(EV_ZONE).append(" path=").append(note[1]).append(" bar=")
                    .append(DanpungStandard.clamp(note[2], -1, 100)).append(" stock=1 zone=0 own=").append(note[3] != 0 ? 1 : 0)
                    .append(" calls=").append(DanpungStandard.clamp(note[4], 0, MAX_SEQUENCE));
            for (int i = 0; i < ZONE_FIELDS.length; i++) {
                body.append(" f").append(ZONE_FIELDS[i]).append('=')
                        .append(DanpungStandard.clamp(note[5 + i], -99999999, 99999999));
            }
            String text = body.toString();
            int sequence;
            synchronized (LINE) {
                int generation = DanpungLog.generation();
                if (generation != zoneGeneration) {
                    zoneGeneration = generation;
                    zoneRun = 0;
                }
                if (note[0] == zoneRun && note[1] == zonePath && note[2] == zoneBar) return;
                zoneRun = note[0];
                zonePath = note[1];
                zoneBar = note[2];
                // lastLine stays the ev 1/2/4 line before this one: a stock repeat with the same bar writes no ev 4 again
                lineSequence = lineSequence >= MAX_SEQUENCE ? 1 : lineSequence + 1;
                sequence = lineSequence;
            }
            Log.i(DanpungLane.TAG, (DanpungLog.on() ? DanpungLane.stamp() : "dp") + " src=stocknavi trapbar v=1 seq=" + sequence + " " + text);
        } catch (Throwable ignored) {
            // diagnostics only
        }
    }
}
