package kr.danpung;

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
     
    static final long LEASE_MS = 3500L, RENEW_MS = 1000L, KEEP_MAX_MS = 600000L;
     
    static final long SETTLE_MS = 250L;
    static final int BAR_INDEX = 11, FIELDS = 22, OVER_SPEED_ALARM = 2, WARNING_ZONE4 = 19;
    static final int PATH_AA = 1, PATH_CP = 2;
     
    static final int EV_ON = 1, EV_BAR = 2, EV_YIELD = 3, EV_STOCK = 4, EV_END = 5, EV_EXPIRE = 6, EV_FAIL = 7,
            EV_ATTACH = 8, EV_ATTACH_FAIL = 9, EV_SEND = 10, EV_SEND_END = 11, EV_SEND_FAIL = 12, EV_NOPROJ = 13,
            EV_SEND_GUIDE = 14, EV_SEND_MAIN = 15, EV_SEND_STEP = 16, EV_SEND_MAX = 17;
     
    static final int EV_HELD = 18;
     
    static final int EV_ZONE = 19;
    /** The record indices an ev 19 line carries, in line order: HELD_FIELDS and overSpeedAlarm (2). */
    static final int[] ZONE_FIELDS = {0, 1, 2, 3, 4, 5, 6, 7, 9, 10, 11, 13, 17, 18, 19, 21};
    /** The record indices an ev 18 line carries, in line order: ZONE, warningZone4 (19) and the bar (11). */
    static final int[] HELD_FIELDS = {0, 1, 3, 4, 5, 6, 7, 9, 10, 11, 13, 17, 18, 19, 21};
     
    static final int KEY = 5;
    interface CpRenewal {
        boolean active(int[] key);
    }
    static volatile CpRenewal cpRenewal;
     
    static final int[] ZONE = {0, 1, 3, 4, 5, 6, 7, 9, 10, 13, 17, 18, 21};
    private static final int MAX_SEQUENCE = 99999999;

    // ---- sender state (DiPO, GPM), leaf lock SEND
    private static final Object SEND = new Object();
    private static int sendPath, wantBar, sentBar;
    private static String sendToken;
    private static boolean newReceipt;
    private static long sentAt, lastOutputAt;
    private static boolean senderStarted;
    private static Object application;
     
    private static int outputs;
    private static int[] runKey;
    private static long outputAt;

    // ---- navigation state, leaf lock LOCK
    private static final Object LOCK = new Object();
    private static int[] latest;
    private static long leaseUntil, lastStamp;
    private static String leaseToken;
    private static int resultSequence;
    private static String lastResult;
    private static int leasePath, leaseBar, appliedBar;
    private static boolean applied, yielded;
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

    static boolean arType(int type) {
        return type == 13 || type == 17 || type == 18 || type == 25 || type == 31 || type == 32 || type == 33;
    }

    // ================================================================ sender (DiPO, GPM)

    /** DanpungStandard tbtCp/tbtAa: the final updateTBTInfo type and bar of our own output. Never throws, never blocks. */
    public static void ours(int path, int type, int bar) {
        try {
            if (type == 0) MIRROR.reset();
            else MIRROR.listen();
            int want = arType(type) && bar > 0 && bar <= 100 ? bar : 0;
            long now = now();
            String receipt = want > 0 ? DanpungMainOwner.activeToken(path) : null;
            if (receipt == null) want = 0;
            boolean start = false;
            synchronized (SEND) {
                if (want > 0) {
                    newReceipt = !receipt.equals(sendToken);
                    sendToken = receipt;
                } else newReceipt = false; // use the previous receipt for its own end
                sendPath = path;
                outputs = outputs >= MAX_SEQUENCE ? 1 : outputs + 1;
                runKey = null; // a new output: the next settled renewal tick takes the key of its maneuver
                outputAt = now;
                if (want > 0) lastOutputAt = now;
                boolean changed = want != wantBar;
                wantBar = want;
                if (!senderStarted && want > 0) { // also retried on a repeat after a failed start
                    senderStarted = true;
                    start = true;
                }
                if (!changed && !start && !newReceipt) return;
                SEND.notifyAll();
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
     * bar is repeated every RENEW_MS (ev 0, no line) while the state read before (why 0, key) still holds; the first
     * settled renewal of a run keeps its key, a later one with another key ends (ev 16). Within SETTLE_MS of an output
     * the renewal goes out without the checks. A failed state (why 14 or 15) ends the run at that tick, and so does
     * KEEP_MAX_MS after the last AR output (ev 17, backstop). An end sends 0 and waits for the next output.
     */
    static int[] senderStep(long now, int why, int[] key) {
        synchronized (SEND) {
            if (newReceipt || wantBar != sentBar) {
                newReceipt = false;
                sentBar = wantBar;
                sentAt = now;
                runKey = null;
                return new int[] {sendPath, sentBar, sentBar > 0 ? EV_SEND : EV_SEND_END};
            }
            if (sentBar > 0 && (now < sentAt || now - sentAt >= RENEW_MS)) {
                sentAt = now;
                int end = 0;
                if (now < outputAt || now - outputAt >= SETTLE_MS) { // settled: the checks count
                    if (why != 0) end = why;
                    else if (key == null || key.length != KEY) end = EV_SEND_MAIN;
                    else if (runKey == null) runKey = key.clone();
                    else if (!same(runKey, key)) end = EV_SEND_STEP;
                }
                if (end == 0 && now >= lastOutputAt && now - lastOutputAt >= KEEP_MAX_MS) end = EV_SEND_MAX;
                if (end != 0) {
                    wantBar = 0;
                    sentBar = 0;
                    runKey = null;
                    return new int[] {sendPath, 0, end};
                }
                return new int[] {sendPath, sentBar, 0};
            }
            return null;
        }
    }

    private static boolean same(int[] a, int[] b) {
        if (a.length != b.length) return false;
        for (int i = 0; i < a.length; i++) if (a[i] != b[i]) return false;
        return true;
    }

    /** Under SEND: 0 when a step is due now, -1 to wait for an output, else the milliseconds to the next renewal. */
    private static long dueIn(long now) {
        if (newReceipt || wantBar != sentBar) return 0L;
        if (sentBar <= 0) return -1L;
        if (now < sentAt || now - sentAt >= RENEW_MS) return 0L;
        return RENEW_MS - (now - sentAt);
    }

    private void sender() {
        // Successful AA and CP reads fill all five slots. senderStep keeps a clone.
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
                path = sendPath;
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
                synchronized (LOCK) { delay = leaseUntil - now(); }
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
                path = leasePath;
            }
            perform(path, expire(now()));
        } catch (Throwable ignored) {
            // stock keeps its own record
        }
    }

    /**
     * A lease message: {ev} or {ev, 22 record values} to send. Bar 0 ends the lease of that path. A renewal with the
     * bar already applied sends nothing; a zone record with a bar of its own yields (ev 3 once) and sends nothing.
     */
    static int[] lease(int path, int bar, long now, boolean projecting, String receipt, long stamp) {
        synchronized (LOCK) {
            // Tokens are generated only by successful primary writes, and checked again in
            // the stock process. Never extend a lease by time spent in a broadcast queue.
            if (receipt == null || stamp < 0L || now < stamp || now - stamp >= LEASE_MS
                    || (receipt.equals(leaseToken) && (stamp < lastStamp
                    || (leaseUntil == 0 && stamp == lastStamp)))) return null;
            if (bar == 0) {
                if (path != leasePath || !receipt.equals(leaseToken)) return null;
                lastStamp = stamp;
                decidedCount = stockCount;
                return end(path, EV_END);
            }
            if (bar < 1 || bar > 100 || !DanpungMainOwner.current(path, receipt, now)) return null;
            decidedCount = stockCount;
            if (!projecting) return leaseUntil != 0 ? end(leasePath, EV_NOPROJ) : new int[] {EV_NOPROJ};
            boolean active = leaseUntil != 0 && now < leaseUntil;
            leaseUntil = stamp + LEASE_MS;
            lastStamp = stamp;
            leaseToken = receipt;
            leasePath = path;
            leaseBar = bar;
            if (WARNING.level(now) > 0) {
                // Keep the newest phone lease for the end of the warning, never its entry value.
                applied = false;
                return new int[] {0};
            }
            if (yields(latest)) {
                boolean restore = applied;
                applied = false;
                zoneOn = false;
                int ev = yielded ? 0 : EV_YIELD;
                yielded = true;
                heldPending = heldNote(ev != 0, path, bar, latest); // the ev 18 line, written by perform()
                return restore ? withEvent(ev, latest) : new int[] {ev};
            }
            yielded = false;
            if (active && applied && appliedBar == bar) return new int[] {0}; // a renewal: no call of ours, also in a zone
            int[] record = latest != null ? latest.clone() : neutral();
            record[BAR_INDEX] = bar; // G2: in a zone with stock bar 0 too; every other field stays stock's
            applied = true;
            appliedBar = bar;
            zonePending = zoneNote(false, path, bar, 1, latest); // the ev 19 line, written by perform()
            return withEvent(active ? EV_BAR : EV_ON, record);
        }
    }

    /** The lease ran out (no renewal for LEASE_MS): restore. Nothing while it is still renewed. */
    static int[] expire(long now) {
        synchronized (LOCK) {
            decidedCount = stockCount;
            if (leaseUntil == 0 || (now >= lastStamp && now < leaseUntil)) return new int[] {0};
            return end(leasePath, EV_EXPIRE);
        }
    }

    /** Under LOCK. Ends the lease; the newest stock record goes out unchanged when our bar was the last one sent. */
    private static int[] end(int path, int ev) {
        if (leaseUntil == 0 || (ev == EV_END && path != leasePath)) return new int[] {0};
        leaseUntil = 0;
        yielded = false;
        zoneOn = false;
        if (!applied) return new int[] {ev};
        applied = false;
        int[] record = latest != null ? latest.clone() : neutral();
        if (latest == null) record[BAR_INDEX] = 0;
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

    /** True when the record reports an active camera, trap, warning zone or toll (see ZONE). Null: false. */
    static boolean zone(int[] v) {
        if (v == null) return false;
        for (int i = 0; i < ZONE.length; i++) {
            int x = ZONE[i] < v.length ? v[ZONE[i]] : 0;
            if (x != 0 && x != -1) return true;
        }
        int z4 = WARNING_ZONE4 < v.length ? v[WARNING_ZONE4] : 0;
        return z4 != 0 && z4 != -1 && z4 != 255;
    }

    private static boolean guard() {
        try { return SystemProperties.getInt("persist.danpung.warn.guard", 1) != 0; }
        catch (Throwable ignored) { return true; }
    }

    static boolean yields(int[] v) {
        return zone(v) && guard();
    }

    /** A non-AR arrow has no phone gauge. Pair its empty level with the
     * current camera level, without changing the turn type, distance, angle,
     * or the AR entry window. Never issue an independent main TBT write. */
    static int[] pairWarning(int role, int[] out, int meters) {
        if (out != null && out.length >= 3 && meters > 0 && out[2] == 0 && out[0] >= 64 && (out[0] < 112 || out[0] > 114)) {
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
        private long retry, stamp;
        private int cycle, path, level;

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
            level = 0;
            stamp = now();
        }

        @Override public synchronized void onReceive(Context app, Intent value) {
            try {
                if (!listening || value == null || !WARN_ACTION.equals(value.getAction())
                        || value.getIntExtra("v", 0) != 1) return;
                int gen = value.getIntExtra("gen", -1), p = value.getIntExtra("path", 0);
                int bar = value.getIntExtra("bar", -1);
                long at = value.getLongExtra("at", -1L), t = now();
                if ((p != PATH_AA && p != PATH_CP) || gen < 0 || gen != DanpungMapTheme.generation()
                        || bar < 0 || bar > 100 || bar % 10 != 0
                        || at <= 0 || at < stamp || at > t || t - at >= 2500L) return;
                String receipt = value.getStringExtra("receipt");
                if (bar > 0 && (receipt == null || !receipt.equals(DanpungMainOwner.activeToken(p)))) return;
                stamp = at;
                cycle = gen;
                path = p;
                level = bar;
            } catch (Throwable malformed) { /* never apply unconfirmed samples */ }
        }

        synchronized int read(int role) {
            if (level == 0 || path != role) return 0;
            long t = now();
            if (t < stamp || t - stamp >= 2500L || cycle != DanpungMapTheme.generation()
                    || !guard() || DanpungMainOwner.activeToken(role) == null) level = 0;
            return level;
        }
    }

    /**
     * In projection mode the OEM can keep barGraphLevel at zero for the whole
     * camera approach and send the measured range separately in 0x17e9.
     * All state below belongs to Navi's LOCK. No phone distance is used.
     */
    private static final class Warning implements Runnable {
        // One 50 km/h recording paused for 7 s between adjacent distances.
        // A positive stop sample extends this watchdog, never the owner lifetime.
        private static final long RANGE_MS = 15000L, EARLY_MS = 1200L;
        private long pendingAt;
        private int pendingMeters, pendingCycle;
        private String pendingOwner;
        private Context context;
        private int published;
        private long publishedAt;
        private long stockAt = -1L, measured, lastStop;
        private int meters, window, shown, path, cycle;
        private boolean suspended;
        private String owner;
        private String retryToken;
        private long retryAt;

        // Only the observed metric speed-camera layouts. Exclude speed signs,
        // school zones without a camera, and all records with their own bar.
        private int camera(int[] v) {
            if (v == null || v[BAR_INDEX] != 0 || v[12] <= 0 || v[12] > 150 || v[15] != 1
                    || (v[OVER_SPEED_ALARM] != 0 && v[OVER_SPEED_ALARM] != 1)) return 0;
            if ((v[16] == 1 && (v[21] == 1 || v[21] == 5)) || (v[16] == 5 && v[21] == 3))
                return 256 * v[16] + v[12];
            return 0;
        }

        private void clear() {
            meters = 0;
            suspended = false;
            owner = null;
            lastStop = -1L;
        }

        void record(int[] v, boolean projection, long now) {
            retryToken = null; // a newer OEM call already owns the output
            int key = projection ? camera(v) : 0;
            if (key == 0 || key != camera(latest)) {
                clear();
                if (published != 0) post(0L);
            }
            stockAt = key != 0 ? now : -1L;
            // Some maps report the range up to 600 ms before the camera type.
            // Pair it once, only across an idle -> camera transition.
            if (pendingMeters != 0) {
                if (key != 0 && now >= pendingAt && now - pendingAt <= EARLY_MS && guard()
                        && pendingCycle == DanpungMapTheme.generation() && pendingOwner != null
                        && pendingOwner.equals(source(now))) {
                    start(pendingMeters, pendingAt, pendingOwner, pendingCycle);
                    if (!post(0L)) clear();
                }
                pendingMeters = 0;
                pendingOwner = null;
            }
            shown = 0; // this original stock call will replace the last overlay
        }

        private String source(long now) {
            try {
                String token = SystemProperties.get(DanpungMainOwner.KEY, "");
                int p = token.startsWith("1;1;") ? PATH_AA : PATH_CP;
                if (!DanpungMainOwner.current(p, token, now)) return null;
                return token.substring(0, token.indexOf(';', 4) + 1); // path and writer PID, not per-write serial
            } catch (Throwable unknown) { return null; }
        }

        private boolean current(long now) {
            return owner != null && cycle == DanpungMapTheme.generation() && owner.equals(source(now))
                    && now >= measured && now - measured < KEEP_MAX_MS && guard();
        }

        int level(long now) {
            if (meters <= 0 || suspended || !current(now)) return 0;
            if (DanpungStandard.speedNow(now) == 0) lastStop = now;
            // Give a departing car time to receive the next OEM range. Repeated
            // distances never advance measured or the absolute ten-minute cap.
            if (now - Math.max(measured, lastStop) >= RANGE_MS) {
                // An unknown speed must not leave a stale distance displayed.
                // Retain only the comparison point for a later falling sample.
                suspended = true;
                return 0;
            }
            return DanpungStandard.trapBar(meters, window);
        }

        private boolean post(long delay) {
            if (handler == null) return false;
            handler.removeCallbacks(this);
            return handler.postDelayed(this, delay);
        }

        private void start(int value, long at, String from, int gen) {
            owner = from;
            cycle = gen;
            path = from.startsWith("1;1;") ? PATH_AA : PATH_CP;
            measured = at;
            meters = value;
            window = Math.max(200, value);
        }

        void range(int[] v, long now) {
            // Only an unambiguous metric sample. Do not interpret popup, unit or invalid values.
            boolean valid = v != null && v.length == 10 && v[0] > 0 && v[0] <= 1000
                    && v[1] == 0 && v[2] == 0 && v[3] == 15 && v[4] == 15 && v[5] == 15
                    && v[6] == 0 && v[7] == 65535 && v[8] == 15 && v[9] == 15;
            pendingMeters = 0;
            pendingOwner = null;
            String from = valid && guard() && projecting() ? source(now) : null;
            int gen = from == null ? -1 : DanpungMapTheme.generation();
            if (from == null || gen < 0) {
                clear();
            } else if (camera(latest) == 0) {
                clear();
                if (!zone(latest) && (latest == null || latest[BAR_INDEX] == 0)) {
                    pendingMeters = v[0];
                    pendingAt = now;
                    pendingOwner = from;
                    pendingCycle = gen;
                }
            } else if (meters > 0) {
                if (!current(now) || v[0] > meters) clear();
                else if (v[0] != meters) {
                    meters = v[0];
                    measured = now;
                    suspended = false;
                }
            } else if (stockAt >= 0 && now >= stockAt && now - stockAt <= 2000L) {
                start(v[0], now, from, gen);
            }
            if (meters == 0) stockAt = -1L;
            if (meters > 0 || shown > 0 || published > 0) {
                stockCount++; // an in-flight turn must recheck against the new distance
                if (!post(0L)) clear();
            }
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
                        if (applied || (meters != 0 && !suspended) || now < retryAt || now - retryAt >= 1000L
                                || !DanpungMainOwner.current(path, retry, now)) return;
                    } else if (meters == 0 && shown == 0) return;
                    if (!projecting() || cycle != DanpungMapTheme.generation()) {
                        clear();
                        shown = 0;
                        return; // never replay an old trap record over the next navigation owner
                    }
                    int next = level(now);
                    if (next > 0 && !post(1000L)) next = 0;
                    if (next == 0 && !(suspended && current(now))) {
                        clear();
                        stockAt = -1L;
                    }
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
        return leaseUntil != 0 && now >= lastStamp && now < leaseUntil
                && DanpungMainOwner.current(leasePath, leaseToken, now);
    }

    /**
     * A stock trap record about to go out: remembered as the newest stock record; the bar to put into it, or -1 to
     * leave it. reset = the stock clear on media unmount, which always passes unchanged.
     */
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
            boolean active = projecting && live(now);
            path = leasePath;
            int cameraBar = WARNING.level(now);
            if (cameraBar > 0) {
                WARNING.shown = cameraBar;
                applied = false;
                ev = 0;
                path = WARNING.path;
                bar = cameraBar;
            } else if (reset || !active) {
                if (reset || !projecting) leaseUntil = 0L;
                applied = false;
                zoneOn = false;
                return -1;
            } else if (yields(copy)) {
                applied = false;
                zoneOn = false;
                ev = yielded ? 0 : EV_YIELD;
                yielded = true;
                bar = -1;
                note = heldNote(ev != 0, path, leaseBar, copy);
            } else {
                yielded = false;
                applied = true;
                appliedBar = leaseBar;
                ev = EV_STOCK;
                bar = leaseBar;
                zoneNote = zoneNote(true, path, leaseBar, 0, copy);
            }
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
                if (path != leasePath || !live(now()) || !projecting() || yields(latest) || WARNING.level(now()) > 0) {
                    applied = false;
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
            applied = false; // try again on the next renewal
            if (warning) WARNING.shown = 0;
        }
        line("stocknavi", EV_FAIL, path, record[BAR_INDEX], latest() == null ? 0 : 1, 0);
        return false;
    }

    /** Under LOCK: the newest stock record with our bar while a lease holds and it does not yield, else unchanged. */
    private static int[] correction() {
        if (latest == null) return null;
        int[] record = latest.clone();
        long now = now();
        boolean projection = projecting();
        WARNING.shown = projection ? WARNING.level(now) : 0;
        if (WARNING.shown > 0) {
            record[BAR_INDEX] = WARNING.shown;
            applied = false;
        } else if (projection && live(now) && !yields(latest)) {
            record[BAR_INDEX] = leaseBar;
            applied = true;
            appliedBar = leaseBar;
        } else {
            applied = false;
        }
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
