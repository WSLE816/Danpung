package kr.danpung;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;
import java.lang.reflect.Field;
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
    private static long sentAt, lastOutputAt;
    private static boolean senderStarted;
    private static Object application;
     
    private static int outputs;
    private static int[] runKey;
    private static long outputAt;

    // ---- navigation state, leaf lock LOCK
    private static final Object LOCK = new Object();
    private static int[] latest;
    private static long leaseUntil;
    private static int leasePath, leaseBar, appliedBar;
    private static boolean applied, yielded;
    /** Stock trap records seen, and the count when the last own send was decided (single receiver thread). */
    private static int stockCount, decidedCount;
    private static DanpungTrapBar receiver;
    private static Handler handler;
    private static Method clusterGetter;
     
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

    /** Test hooks: a clock, no thread, recorded broadcasts and own trap sends instead of the real calls. */
    static volatile Long clockForTest;
    static volatile boolean noThreadForTest;
    static volatile java.util.List<int[]> broadcastsForTest;
    static volatile java.util.List<int[]> sentForTest;
    static volatile Object clusterForTest;
    /** Test hook: runs once inside the next own send, before it goes out (a stock record arriving meanwhile). */
    static volatile Runnable beforeSendForTest;
    /** Test hook: {why, key[KEY]} instead of the real state reads of {@link #renewal}; null reads the real state. */
    static volatile int[] renewalForTest;

    private final boolean navigation;

    public DanpungTrapBar() {
        this(false);
    }

    private DanpungTrapBar(boolean navigation) {
        this.navigation = navigation;
    }

    static long now() {
        Long test = clockForTest;
        return test != null ? test.longValue() : SystemClock.elapsedRealtime();
    }

    static boolean arType(int type) {
        return type == 13 || type == 17 || type == 18 || type == 25 || type == 31 || type == 32 || type == 33;
    }

    // ================================================================ sender (DiPO, GPM)

    /** DanpungStandard tbtCp/tbtAa: the final updateTBTInfo type and bar of our own output. Never throws, never blocks. */
    public static void ours(int path, int type, int bar) {
        try {
            int want = arType(type) && bar > 0 && bar <= 100 ? bar : 0;
            long now = now();
            boolean start = false;
            synchronized (SEND) {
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
                if (!changed && !start) return;
                SEND.notifyAll();
            }
            if (start && !noThreadForTest) {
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

    /** One sender step with the state read now (host tests; the thread reads it the same way, see sender()). */
    static int[] senderStep(long now) {
        int path;
        synchronized (SEND) {
            path = sendPath;
        }
        int[] key = new int[KEY];
        int why = renewal(path, key);
        return senderStep(now, why, key);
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
            if (wantBar != sentBar) {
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
        if (wantBar != sentBar) return 0L;
        if (sentBar <= 0) return -1L;
        if (now < sentAt || now - sentAt >= RENEW_MS) return 0L;
        return RENEW_MS - (now - sentAt);
    }

    private void sender() {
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
            int[] key = new int[KEY];
            int why = renewal(path, key);
            int[] step;
            synchronized (SEND) {
                if (outputs != seen) continue; // an output came meanwhile: read the state again for it
                step = senderStep(now(), why, key);
            }
            if (step != null) broadcast(step[0], step[1], step[2]);
        }
    }

    static int renewal(int path, int[] key) {
        try {
            int[] test = renewalForTest;
            if (test != null) {
                System.arraycopy(test, 1, key, 0, KEY);
                return test[0];
            }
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
    static void broadcast(int path, int bar, int ev) {
        String source = path == PATH_AA ? "aa" : "cp";
        try {
            java.util.List<int[]> test = broadcastsForTest;
            if (test != null) {
                test.add(new int[] {path, bar});
            } else {
                Context context = application();
                if (context == null) throw new IllegalStateException("no application");
                Intent intent = new Intent(ACTION);
                intent.setPackage(NAVI);
                intent.addFlags(FLAG_RECEIVER_REGISTERED_ONLY);
                intent.putExtra("v", 1);
                intent.putExtra("path", path);
                intent.putExtra("bar", bar);
                context.sendBroadcast(intent);
            }
            if (ev != 0) line(source, ev, path, bar, -1, -1);
        } catch (Throwable t) {
            line(source, EV_SEND_FAIL, path, bar, -1, -1);
        }
    }

    /** The process's Application (hidden ActivityThread.currentApplication, read by reflection), cached once found. */
    private static Context application() throws Exception {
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
            }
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
            if (intent == null || !ACTION.equals(intent.getAction()) || intent.getIntExtra("v", 0) != 1) return;
            int path = intent.getIntExtra("path", 0), bar = intent.getIntExtra("bar", -1);
            if ((path != PATH_AA && path != PATH_CP) || bar < 0 || bar > 100) return;
            perform(path, lease(path, bar, now(), projecting()));
            Handler h;
            synchronized (LOCK) {
                h = handler;
            }
            if (h != null && bar > 0) {
                h.removeCallbacks(this);
                h.postDelayed(this, LEASE_MS + 50L);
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
    static int[] lease(int path, int bar, long now) {
        return lease(path, bar, now, projecting());
    }

    /** As above with the projection gate read before the lock: off (or unreadable) ends any lease (ev 13). */
    static int[] lease(int path, int bar, long now, boolean projecting) {
        synchronized (LOCK) {
            decidedCount = stockCount;
            if (bar <= 0) return end(path, EV_END);
            if (!projecting) return leaseUntil != 0 ? end(leasePath, EV_NOPROJ) : new int[] {EV_NOPROJ};
            boolean active = leaseUntil != 0;
            leaseUntil = now + LEASE_MS;
            if (leaseUntil == 0) leaseUntil = 1;
            leasePath = path;
            leaseBar = bar;
            if (yields(latest)) {
                applied = false;
                zoneOn = false;
                int ev = yielded ? 0 : EV_YIELD;
                yielded = true;
                heldPending = heldNote(ev != 0, path, bar, latest); // the ev 18 line, written by perform()
                return new int[] {ev};
            }
            yielded = false;
            if (applied && appliedBar == bar) return new int[] {0}; // a renewal: no call of ours, also in a zone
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
            if (leaseUntil == 0 || now < leaseUntil) return new int[] {0};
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

    static boolean yields(int[] v) {
        return zone(v) && v.length > BAR_INDEX && v[BAR_INDEX] != 0;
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
            latest = copy;
            stockCount++;
            boolean active = leaseUntil != 0 && now < leaseUntil && projecting;
            path = leasePath;
            if (reset || !active) {
                applied = false;
                zoneOn = false;
                return -1;
            }
            if (yields(copy)) {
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
                bar = leaseBar; // G2: also into a zone record whose own bar is 0, in place, no call of ours
                zoneNote = zoneNote(true, path, leaseBar, 0, copy);
            }
        }
        if (ev != 0) line("stocknavi", ev, path, bar < 0 ? copy[BAR_INDEX] : bar, 1, bar < 0 ? 1 : 0);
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
    static void stockRecord(Object record) {
        try {
            int bar = stock(DanpungStandard.trapValues(record), false, now());
            if (bar >= 0) record.getClass().getField("barGraphLevel").setInt(record, bar);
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

    private static void perform(int path, int[] action) {
        boolean sent = false;
        try {
            sent = act(path, action);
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
        if (send(record)) {
            DanpungStandard.hudTrap(source, path == PATH_AA ? DanpungStandard.TRAP_AA : DanpungStandard.TRAP_CP, record);
            if (action[0] != 0) line("stocknavi", action[0], path, record[BAR_INDEX], latest() == null ? 0 : 1, 0);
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
        }
        line("stocknavi", EV_FAIL, path, record[BAR_INDEX], latest() == null ? 0 : 1, 0);
        return false;
    }

    /** Under LOCK: the newest stock record with our bar while a lease holds and it does not yield, else unchanged. */
    private static int[] correction() {
        if (latest == null) return null;
        int[] record = latest.clone();
        if (leaseUntil != 0 && !yields(latest)) {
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

    /** updateTBTTrapInfoNew on stock's own NavigationCluster with a new NaviTbtTrapInfo; false on any failure. */
    static boolean send(int[] record) {
        try {
            Runnable hook = beforeSendForTest;
            if (hook != null) {
                beforeSendForTest = null;
                hook.run();
            }
            java.util.List<int[]> test = sentForTest;
            if (test != null) {
                test.add(record.clone());
                return true;
            }
            Object cluster = clusterForTest;
            if (cluster == null) {
                Method getter = clusterGetter;
                if (getter == null) {
                    getter = Class.forName("com.mnsoft.navi.message.a").getMethod("al");
                    clusterGetter = getter;
                }
                cluster = getter.invoke(null);
            }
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
        for (int i = 0; i < FIELDS; i++) {
            Field field = type.getField(DanpungStandard.TRAP_FIELDS[i]);
            field.setInt(record, values[i]);
        }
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
    static void line(String source, int ev, int path, int bar, int stock, int zone) {
        try {
            if (!DanpungLog.on()) return;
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
            Log.i(DanpungLane.TAG, DanpungLane.stamp() + " src=" + source + " trapbar v=1 seq=" + sequence + " " + body);
        } catch (Throwable ignored) {
            // diagnostics only
        }
    }

    private static void held(int[] note) {
        try {
            if (note == null || note.length != 3 + HELD_FIELDS.length || !DanpungLog.on()) return;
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
            Log.i(DanpungLane.TAG, DanpungLane.stamp() + " src=stocknavi trapbar v=1 seq=" + sequence + " " + text);
        } catch (Throwable ignored) {
            // diagnostics only
        }
    }

    private static void zoned(int[] note) {
        try {
            if (note == null || note.length != 5 + ZONE_FIELDS.length || !DanpungLog.on()) return;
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
            Log.i(DanpungLane.TAG, DanpungLane.stamp() + " src=stocknavi trapbar v=1 seq=" + sequence + " " + text);
        } catch (Throwable ignored) {
            // diagnostics only
        }
    }

    /** Host tests: forget every state. */
    static void resetForTest() {
        synchronized (SEND) {
            sendPath = wantBar = sentBar = outputs = 0;
            sentAt = lastOutputAt = outputAt = 0L;
            senderStarted = false;
            runKey = null;
        }
        synchronized (LOCK) {
            latest = null;
            leaseUntil = 0L;
            leasePath = leaseBar = appliedBar = 0;
            applied = yielded = false;
            stockCount = decidedCount = 0;
            receiver = null;
            handler = null;
            yields = 0;
            heldPending = null;
            zoneOn = false;
            zoneRuns = zoneCalls = 0;
            zonePending = null;
        }
        synchronized (LINE) {
            lineSequence = 0;
            lastLine = null;
            heldYield = heldPath = heldBar = 0;
            zoneRun = zonePath = zoneBar = 0;
        }
    }
}
