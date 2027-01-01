package kr.danpung;

import kr.danpung.dnative.NativeFiles;
import android.app.Activity;
import android.content.Context;
import android.os.SystemClock;
import android.os.SystemProperties;
import android.view.View;
import com.google.android.projection.protocol.GalReceiver;
import com.google.android.projection.protocol.VendorExtensionBase;
import java.util.concurrent.Callable;
import java.io.File;
import java.lang.reflect.Method;
import kr.danpung.dnative.DAaBridge;
import kr.danpung.usbexisting.WirelessPolicy;

public final class DanpungCarControl extends VendorExtensionBase implements Runnable {
    static final String KEY = "persist.danpung.aa.climate", PROP_DIAG = "sys.danpung.aaclimate",
            KEY_VERSION = "persist.danpung.aa.version", KEY_SEAT_C = "persist.danpung.aa.seat_c";
    static final int SEAT_C_DEFAULT = 18, SEAT_C_MIN = 0, SEAT_C_MAX = 35;
    static final int DIAG_OFF = 0, DIAG_DECLARED = 1, DIAG_OPEN = 2, DIAG_ACTIVE = 3, DIAG_GUARDED = 4;
    static final int QUEUE = 16, MAX_MESSAGE = 8192, MAX_LISTENERS = DanpungCcProto.MAX_LISTENERS, NO_CHANNEL_S = 20;
    // why nothing was declared ("aactl ev=2"): 1 setting off, 2 the session guard, 3 the service id was taken,
    // 4 unused (kept for the design's number), 5 the guard state could not be written, 6 the declaration failed its own
    // check, 7 no native receiver, 8 the start hook threw, 9 one connection without climate after a LISTEN loop
    static final int WHY_PAUSED = 9;
    static final int WHY_SETTING = 1, WHY_GUARD = 2, WHY_REGISTER = 3, WHY_STATE = 5, WHY_NAME = 6, WHY_RECEIVER = 7, WHY_THREW = 8;
    // "aactl ev=12" c: 1 not decodable, 2 a message type this side does not take, 3 dropped (queue full or too long),
    // 4 more listeners than MAX_LISTENERS, 9 our own code threw
    static final int BAD_BODY = 1, BAD_KIND = 2, BAD_DROPPED = 3, BAD_COUNT = 4, BAD_THREW = 9;
    
    // area; 2 the value is not of the declared type; 3 out of range; 4 four requests are unanswered already; 5 the AA
    // screen is not in front; 6 no usable read; 7 the car does not give that value now (DanpungCcProto.NO_VALUE);
    // 8 the write mode or the car's state does not permit the operation (NO_POLICY); 10 DiPO did not send the
    // operation; 11 DiPO refused before it could send; 12 the car kept the old value for 3 seconds; 13 the car showed
    // another value; 14 the operations of one request are used up; 15 this code threw while it carried the request
    // out; 16 superseded by a newer set request for the same pair before dispatch; 21..26 a gate of this side, 20 + the
    // number gate() gives (1 Activity gone, 2 no window focus, 3 video view not shown, 4 call, 5 camera view, 6 stock could not be asked)
    static final int R_DONE = 0, R_FULL = 4, R_BACK = 5,
            R_NOT_SENT = 10, R_OTHER = 13, R_THREW = 15, R_SUPERSEDED = 16, R_GATE = 20;
    // "aactl ev=15" b, why no value could be read: 1 the AA screen is not in front, 10..14 DanpungAaClimateClient.FAIL_*,
    // 15 a reply of another length, 16 DiPO answered with status 3 (c: its reason word)
    static final int NO_FRONT = 1, NO_LENGTH = 15, NO_ANSWER = 16;
    static final int SETS = 4;
    private static final int ENABLED=187, AUTHORIZE=188;
    private static final String[] NO_PACKAGES = new String[0];
    private static final int E_DECLARED = 1, E_OPENED = 2, E_CLOSED = 3;
    /**
     * The AA Activity while it is resumed, with what gate() asks: {Activity, stock's helper object, the video
     * view, its isCalling, its cy}. Written on the main thread by the two hooks, read by the worker. It belongs to the
     * process, not to a session: a session can start while the Activity is already in front.
     */
    private static volatile Object[] screen;

    private static final Object GATE = new Object();
    private static volatile DanpungCarControl current;
    // Each start is distinct, even if GalReceiver itself is reused. No Binder
    // or DCL1 call is made while the registration gate is held.
    private static volatile Object registration;
    private static java.lang.ref.WeakReference<GalReceiver> registering;
    // Reserved across a startup read or between a claimed stop and the
    // completion of its worker shutdown. A nested start retires it once.
    private static DanpungCcGuard armed;
    private static GalReceiver pausedReceiver;
    // Numeric status property in d-aa/records.rs field order. All counter
    // transitions and bounds are applied by d-aa/control/receipts.rs.
    private static final int[] diag = {0,0,0,0,0,0,0,0,1,-1,0,0,0};

    private static int seq;
    private final Object lock = new Object();
    private final GalReceiver receiver;
    private final Context context;
    private final String name;
    private final int[] layoutSpec, declaration;
    private final int shownMask, ventMask, vent2StepMask;
    private final DanpungCcGuard guard;
    private final long startedAt;
    // ---- under lock ----
    private boolean destroyed, subscribed;
    private final byte[][] queue = new byte[QUEUE][];
    // Words 0..3 are transient. 4..8 describe the channel under this receiver's
    // monitor. Remaining words belong to control/channel.rs exclusively.
    private final int[] channel = new int[52];
    private static final int IS_OPEN = 1, LIVE = 2, EVER_OPEN = 4, DECLARED = 8, RESET = 16, EVENT = 32;
    private static final int INIT = 170, DECLARE = 171, OPEN = 172, CLOSE = 173, ENQUEUE = 174,
            ADOPT = 175, NEXT_WORK = 177, SETTLE = 178;

    private boolean flag(int mask) { return (channel[8] & mask) != 0; }
    private long stamp(int index) { return (channel[index] & 0xffffffffL) | ((long)channel[index + 1] << 32); }
    private int transition(int op, long x, long y) {
        int result = DAaBridge.projection(op, channel, null, x, y);
        if (result < 0) {
            channel[8] = 0;
            throw new IllegalStateException("AA channel");
        }
        return result;
    }

    // One pending notice, its DCore registration and the full monotonic timestamp.
    private final int[] noticesState=new int[3];
    private int notice(int action,long now) {
        return DAaBridge.projection(210,noticesState,null,action,now);
    }
    // ---- worker thread only ----
    /** what the phone listens to: the declared pair and the property bytes as the phone wrote them */
    private static final int SLOTS = DanpungCcProto.LISTENER_SLOTS;
    // One channel's receipt. The receiver retains only the original encoded
    // property names, in the form required by sendData.
    private static final int COUNT = 0, HEARD = 1, FORCED = 2, SENT = 3, PREVIOUS = 4;
    private static final int ORDER = 5, LEVELS = ORDER + SLOTS, OBSERVED = LEVELS + SLOTS;
    private final int[] receipt = new int[OBSERVED + SLOTS];
    private final byte[][] heardAs = new byte[SLOTS][];
    private final int[] subscriptions = new int[DanpungCcProto.LISTEN_TRACE];
    // Each successful exchange returns a new immutable array. Cache only the pure
    // display decision, never the foreground, permission or hardware read itself.
    // The final two slots are the panel profile and vent decision of this same snapshot.
    private final int[] displayed = new int[SLOTS + 5];
    private int[] lastSnapshot;
    private int lastEnabled, snapshotDriver;
    /** Last delivery per slot. -2 is unseen, -1 unavailable, 0 and up are levels. */
    private static final int CHANGE_WORDS = 5;
    private final int[] toldLevel = new int[SLOTS], changes = new int[SLOTS * CHANGE_WORDS];
    private int ordinal;
    private final int[] responses = new int[8];
    private void receipt(int event, long reason) {
        try {
            if (DAaBridge.projection(151, responses, null, event, reason) != 1) return;
            String row = DAaBridge.record(102, responses);
            synchronized (GATE) {
                if (row != null && current == this) SystemProperties.set("sys.danpung.aaset", row);
            }
        } catch (Throwable ignored) { /* never block a control reply on diagnostics */ }
    }

    private void replied(int number, int status, int ops, int why) {
        receipt(9, ((long)ops << 8) | (why & 255));
        note(9, number, status, ops, why);
    }
    /** the last usable reply and when it was read; null while the phone is told "unavailable" */
    private int[] values;
    private static final int DEFERRED = 0, BATCH_COUNT = 1, GAP = 3, SPAN = 4, LOCK_AT = 5, CHANNEL_WORDS = 13;
    private static final int DUE = 4, ENABLE_ONLY = 5, PERIODIC = 6, OBSERVE = -2;
    private static final int DEFER = 1, FIRST_DEFER = 2, PAUSE = 4;
    private final int[] timers = new int[21];
    // schedule::worker owns all deadlines, read freshness and channel state.
    private static final int BEGIN_CLOCK=0, CLOSE_CLOCK=1, WAKE=2, REGISTERED=3, GROUP_SENT=4,
            READ_OK=5, READ_FAILED=6, BATCH=7, PUMP=8, AFTER_PUMP=9, FINISHED=10, RETRY=11, WAIT_FOR=12, SLEEP=13;
    private final int[] timing=new int[16];
    /** set requests not answered yet, oldest first; the oldest is the one being carried out */
    private final byte[][] setMessage = new byte[SETS][];
    private final int[][] setParsed = new int[SETS][];
    // Rust owns the SET ring (head, count and four property slots).
    private static final int HEAD = 0, SIZE = 1, PAIRS = 2;
    private final int[] sets = new int[PAIRS + SETS], setNumber = new int[SETS];
    private final int[] incoming = new int[4];
    // d-aa/control/work.rs. The first eight words carry the compare-before-write plan.
    private static final int PHASE = 8, OPERATIONS = 9, SAID = 11, DELAY = 12;
    private static final int CACHE = 0, READ_BACK = 1, ANSWER = 2, OBSERVE_SET = 3, COMPLETE = 4, DISCONNECT = 5;
    private static final int NEED_READ = -1, WRITE = -2, WAIT = -3;
    private final int[] command = new int[22];
    // The worker owns the journal. Only the declaration is needed by the
    // Android settings observer on other threads.
    private final int[] logHistory={0,0,0,-1,-1,-1,-1};
    private volatile boolean seenDeclared;
    private int history(int event,long value){return DAaBridge.projection(211,logHistory,null,event,value);}
    /** set before both threads start; run() serves the two of them */
    private Thread notices;
    /** jobs the worker finished; the PC tests wait on it */
    volatile int handled;

    // The advertised group and subsequent changes use this same frozen session.
    static final int SESSION_VENT = 0, SESSION_STEPS = 1, SESSION_ENABLED = 2, SESSION_SHOWN = 3;
    // One DAA result supplies the SDP entry, its exact installed group and
    // diagnostics. Slots 8..12 align with the diag[] layout fields.
    static final int SESSION_WORDS = 17;
    private static final int FIRST = 4, OBS_LAYOUT = 5, ENTRY_BYTES = 6, CONFIGS = 7, LAYOUT_ID = 8,
            VENT_CHOICE = 13, SEAT_CAPS = 14, AMBIENT = 15, THRESHOLD = 16;

    private DanpungCarControl(GalReceiver owner, byte[] serviceName, int[] spec, int[] session,
            int[] seed, DanpungCcGuard state, Context app) {
        super(owner);
        receiver = owner;
        context = app;
        receive(144, 0);
        name = new String(serviceName, java.nio.charset.Charset.forName("US-ASCII"));
        layoutSpec = spec;
        declaration = session;
        ventMask = session[SESSION_VENT];
        vent2StepMask = session[SESSION_STEPS];
        guard = state;
        shownMask = session[SESSION_SHOWN];
        startedAt = clock();
        values=seed;
        tick(BEGIN_CLOCK,startedAt,session[FIRST]);
        transition(INIT, startedAt, 0);
        syncLogGen();
    }

    static int clampSeatC(int c) {
        return DAaBridge.event(149, c, 0);
    }

    static final String LAYOUT_FILE = "/data/nemesis/danpung-control/cc.layout";
    /** PC tests point this elsewhere; nothing in the product writes it. */
    static File layoutFile = new File(LAYOUT_FILE);

    /**
     * Reads cc.layout once per session start, including legacy v2 and migrated empty v3 layouts.
     * A single trailing LF/CRLF is optional. A missing, oversized or invalid file falls back to Preset 1.
     */
    static int[] layoutSpec() {
        File primary = layoutFile;
        if (primary == null || primary.getParentFile() == null) return DanpungCcProto.presetSpec(1);
        File dir = primary.getParentFile();
        int[] chosen = DanpungAaSide.splitLayout() ? layoutSpec(new File(dir, "cc.split")) : null;
        if (chosen == null) chosen = layoutSpec(primary);
        return chosen == null ? DanpungCcProto.presetSpec(1) : chosen;
    }

    private static int[] layoutSpec(File file) {
        try {
            if (file==null||!file.isFile()||!file.getCanonicalFile().equals(file.getAbsoluteFile()))return null;
            return DAaBridge.nativeControlLayout(NativeFiles.recordBytes(file,256),-1);
        } catch(Throwable unreadable){return null;}
    }

    /** Preset number 1..7, or 0 when a valid custom layout is active. */
    static int layout() {
        return DanpungCcProto.layoutId(layoutSpec());
    }

    private void declaredLayout() {
        synchronized (diag) { System.arraycopy(declaration, LAYOUT_ID, diag, 8, 5); }
    }

    private static void setDiagSpec(int[] spec, int[] info) {
        if (info == null || info.length < DanpungCcProto.INFO_HEAD) return;
        synchronized (diag) {
            diag[8] = DanpungCcProto.layoutId(spec);
            diag[9] = info[DanpungCcProto.INFO_FP];
            diag[10] = info[DanpungCcProto.INFO_LEFT];
            diag[11] = info[DanpungCcProto.INFO_RIGHT];
            diag[12] = DanpungCcProto.isCompactFan(spec) ? 1 : 0;
        }
    }

    private static boolean countDiag(int event, int a, int b) {
        synchronized (diag) { return DAaBridge.projection(event, diag, null, a, b) == 1; }
    }

    private static boolean controlEnabled() {
        return DAaBridge.projection(ENABLED,new int[]{SystemProperties.getInt(KEY,0),
                "1.6".equals(SystemProperties.get(KEY_VERSION,"6.1"))?1:0},null,0,0)==1;
    }

    private long time(int i) { return (timing[i]&0xffffffffL)|((long)timing[i+1]<<32); }
    private int tick(int event,long now,int value) {
        timing[10]=receipt[COUNT]; timing[11]=sets[SIZE]; timing[12]=shownMask;
        timing[13]=command[PHASE]; timing[14]=value; timing[15]=values==null?0:1;
        int next=DAaBridge.projection(233,timing,null,event,now);
        if(next<0)throw new IllegalStateException("AA worker");
        return next;
    }

    private static long clock() {
        return SystemClock.elapsedRealtime();
    }

    /** For the paths that must finish whatever happens. */
    private static long clockOr(long fallback) {
        try { return clock(); } catch (Throwable noClock) { return fallback; }
    }

    // ---- hooks ------------------------------------------------------------------------------------------------------

    /** End of GalReceiver.init(...): handle is its mNativeGalReceiver, context its mContext. */
    private static void disarmLocked() {
        if (armed != null) { armed.release(); armed = null; }
    }

    public static void start(GalReceiver receiver, long handle, Context context) {
        Object ticket = new Object();
        DanpungCarControl old;
        synchronized (GATE) {
            disarmLocked();
            retireEvents();
            registration = ticket;
            registering = new java.lang.ref.WeakReference<GalReceiver>(receiver);
            old = current;
            current = null;
            pausedReceiver = null;
        }
        try {
            DanpungAaSide.bindReceiver(receiver);
            begin(receiver, handle, context, ticket, old);
        } catch (Throwable broken) {
            note(2, WHY_THREW, 0, 0, 0);
        } finally {
            synchronized (GATE) { if (registration == ticket) disarmLocked(); }
        }
        // Climate failure cannot suppress the independent EV service.
        try { CarIntent.begin(receiver, handle, ticket); }
        catch (Throwable broken) { CarIntent.failed(ticket); }
        try { Radio.start(receiver,handle,context,ticket); }
        catch (Throwable ignored) { /* OEM radio diagnostics are isolated. */ }
    }

    private static void begin(GalReceiver receiver, long handle, Context context, Object ticket, DanpungCarControl old) {
        if (old != null) {
            // Its stop hook never ran: never touch its native side again.
            try { old.end(false); } catch (Throwable ignored) { /* it is out of the way already or never will be */ }
        }
        try {
            if (handle != 0L) {
                DAaBridge.sessionStart(receiver);
                sinkSummary(receiver, 1);
                synchronized (GATE) {
                    if (ticket == registration && context != null && DAaBridge.controlsReady(receiver)) {
                        gal = new GalEvents(context, ticket);
                        gal.start();
                    }
                }
            }
        } catch (Throwable ignored) {}
        checkDiagReset();
        boolean on = controlEnabled();
        File dir = null;
        try { if (context != null) dir = context.getFilesDir(); } catch (Throwable noFiles) { dir = null; }
        DanpungCcGuard guard = DanpungCcGuard.open(dir);
        if (registration != ticket) return;
        int why = DAaBridge.projection(200, new int[]{on ? 1 : 0, receiver != null ? 1 : 0,
                handle != 0L ? 1 : 0, DanpungAaSide.climatePaused() ? 1 : 0}, null, 0, 0);
        int[] spec = null, info = null;
        if (why == 0) {
            spec = DAaBridge.controlsReady(receiver) ? layoutSpec() : null;
            info = spec == null ? null : DAaBridge.nativeControlInfo(spec);
            why = DAaBridge.projection(200, new int[]{info == null ? 0 : info.length,
                    spec != null && DanpungCcProto.isEmptyLayout(spec) ? 1 : 0, guard == null ? 0 : 1},
                    null, 1, 0);
        }
        if (why < 0) return;
        if (why != 0) {
            int effects = DAaBridge.projection(200, new int[]{why, guard != null ? 1 : 0,
                    guard != null && guard.blocked() ? 1 : 0}, null, 4, 0);
            if (effects < 0 || registration != ticket) return;
            if ((effects & 1) != 0) {
                countDiag(137, 0, 0);
                synchronized (GATE) { if (registration != ticket) return; pausedReceiver = receiver; }
                try { SystemProperties.set(PROP_DIAG, "paused"); } catch (Throwable ignored) {}
            }
            if ((effects & 2) != 0 && guard != null && guard.clear()) note(13, 3, 0, 0, 0);
            if ((effects & 4) != 0) {
                countDiag(137, 0, 0);
                publishDiag(DIAG_OFF, guard == null ? 0 : guard.count(), spec, info);
            } else if ((effects & 8) != 0) publishDiag(DIAG_OFF, (effects & 2) != 0 || guard == null ? 0 : guard.count());
            if ((effects & 16) != 0) note(2, why, 0, 0, 0);
            return;
        }
        int go;
        synchronized (GATE) {
            if (registration != ticket) return;
            go = guard.begin();
            why = DAaBridge.event(200, 2, go);
            if (why == 0) armed = guard;
        }
        if ((go & DanpungCcGuard.CARRIED) != 0) note(13, 1, guard.count(), DanpungCcGuard.WHY_MARK, 0);
        publishDiag(why == WHY_GUARD ? DIAG_GUARDED : DIAG_OFF, guard.count());
        if (why == WHY_GUARD) note(13, 2, guard.count(), 0, 0);
        if (why != 0) { note(2, why > 0 ? why : WHY_STATE, 0, 0, 0); return; }
        int threshC = SEAT_C_DEFAULT;
        try { threshC = clampSeatC(SystemProperties.getInt(KEY_SEAT_C, SEAT_C_DEFAULT)); } catch (Throwable ignored) { threshC = SEAT_C_DEFAULT; }
        int[] seed = null;
        int budget = DAaBridge.projection(200, new int[]{info[DanpungCcProto.INFO_SEED]}, null, 5, 0);
        if (budget < 0) return;
        if (budget != 0) {
            try {
                seed = DanpungAaClimateClient.exchange(context, DanpungAaClimateClient.READ, -1, null, budget);
            } catch (Throwable ignored) { seed = null; }
            if (!DanpungCcProto.usable(seed)) seed = null;
        }
        if (registration != ticket) return;
        int[] session = new int[SESSION_WORDS];
        byte[] serviceName = DAaBridge.nativeControlSession(spec, seed, threshC, session);
        if (serviceName == null) {
            note(2, WHY_NAME, 0, 0, 0);
            return;
        }
        DanpungCarControl made = new DanpungCarControl(receiver, serviceName, spec, session, seed, guard, context);
        if (registration != ticket) return;
        boolean registered = false;
        try {
            registered = made.create(DanpungCcProto.SERVICE, handle);
        } finally {
            if (!registered) {
                // Not in the router's table, so nothing can reach it and the response will not carry it.
                made.discard();
                note(2, WHY_REGISTER, 0, 0, 0);
            }
        }
        if (!registered) return;
        synchronized (GATE) {
            if (registration == ticket) {
                current = made;
                armed = null;
            } else registered = false;
        }
        if (!registered) { made.discard(); return; }
        made.receipt(0, made.startedAt);
        Thread worker = new Thread(made, "danpung-cc");
        worker.setDaemon(true);
        made.notices = new Thread(made, "danpung-cc-evt");
        made.notices.setDaemon(true);
        worker.start();
        made.notices.start();
    }

    // Controls and media have independent lifetimes. In particular a car
    // without climate support must still report its actual parked state.
    private static GalEvents gal;
    // OEM Binder and VendorExtension lifetimes only. The opened channel
    // owns its frame, including pending requests and read-back deadlines.
    private static final class Radio extends VendorExtensionBase implements android.content.ServiceConnection {
        private static volatile Radio live;
        final Object ticket;
        final Context app;
        final int[] initial;
        final int[] facts=new int[64];
        final byte[] wire=new byte[640];
        private volatile int[] frame;
        private volatile Object remote;
        private boolean bound, dead;
        private static final String SERVICE="com.hkmc.media.IRadioService";
        private static final String REMOTE="com.hkmc.remote.media.IRemoteRadioService";

        Radio(GalReceiver receiver,Object ticket,Context app,int[] initial) {
            super(receiver);
            this.ticket=ticket;
            this.app=app;
            this.initial=initial;
        }
        private static long now() { return System.nanoTime()/1000000L; }
        static void start(GalReceiver receiver,long handle,Context app,Object token) {
            Radio old;
            synchronized(GATE) {
                if (registration!=token) return;
                old=live; live=null;
            }
            if (old!=null) old.destroy();
            if (app==null || handle==0 || !DAaBridge.controlsReady(receiver)) return;
            int[] state=new int[64];
            flags(app,state);
            if (DAaBridge.projection(224,state,null,0,0)!=1) return;
            Radio instance=new Radio(receiver,token,app,state);
            try {
                if (instance.create(23,handle)) {
                    synchronized(GATE) {
                        if (registration==token && gal!=null && gal.ticket==token) {
                            live=instance;
                            return;
                        }
                    }
                }
            } finally { if (instance!=live) instance.destroy(); }
        }
        static void stop(Object token) {
            Radio old;
            synchronized(GATE) {
                old=live;
                if (old==null || old.ticket!=token) return;
                live=null;
            }
            old.destroy();
        }
        protected String getServiceName() { return "dpradio:"; }
        protected String[] getPackageWhitelist() { return NO_PACKAGES; }
        protected synchronized void onChannelOpened() {
            if (dead || registration!=ticket) return;
            frame=initial.clone();
        }
        protected synchronized void onChannelClosed() { frame=null; }
        protected synchronized int onMessage(byte[] message) {
            if (frame!=null && registration==ticket) DAaBridge.projection(225,frame,message,now(),0);
            return 0;
        }
        public synchronized void destroy() {
            if (dead) return;
            dead=true;
            frame=null;
            remote=null;
            if (bound) try { app.unbindService(this); } catch (Throwable ignored) {}
            super.destroy();
        }
        public synchronized void onServiceConnected(android.content.ComponentName name,android.os.IBinder binder) {
            if (!dead && registration==ticket) try {
                remote=Class.forName(REMOTE+"$Stub").getMethod("asInterface",android.os.IBinder.class).invoke(null,binder);
            } catch(Throwable unavailable) { remote=null; }
        }
        public void onServiceDisconnected(android.content.ComponentName name) { remote=null; }

        private synchronized void bindPresets() {
            if (bound || dead || frame==null || registration!=ticket) return;
            try {
                android.content.Intent i=new android.content.Intent("android.intent.action.REMOTE_RADIO_SERVICE");
                android.content.pm.PackageManager pm=app.getPackageManager();
                java.util.List<android.content.pm.ResolveInfo> services=pm.queryIntentServices(i,0);
                if (services==null || services.size()!=1) return;
                android.content.pm.ServiceInfo info=services.get(0).serviceInfo;
                if (info==null || !info.enabled || !info.exported ||
                        (info.applicationInfo.flags&android.content.pm.ApplicationInfo.FLAG_SYSTEM)==0) return;
                bound=app.bindService(i.setClassName(info.packageName,info.name),this,Context.BIND_AUTO_CREATE);
            } catch(Throwable unavailable) { bound=false; }
        }

        private static void flags(Context context,int[] f) {
            f[0]=f[1]=f[3]=0;
            try {
                f[1]=Integer.parseInt(SystemProperties.get("sys.danpung.aaradio","0"));
                if (f[1]==0) return;
                f[0]="1".equals(SystemProperties.get("sys.danpung.diag",""))?1:0;
                f[2]="1.6".equals(SystemProperties.get(KEY_VERSION,"6.1"))?1:0;
                f[3]=context.checkCallingOrSelfPermission("com.hkmc.permission.ACCESS_RADIO")==0?1:0;
            } catch (Throwable unavailable) { f[3]=0; }
        }

        private static int item(Class<?> type,Object service,String key) throws Exception {
            return (Integer)type.getMethod(key).invoke(service);
        }
        private static int flag(Class<?> type,Object service,String key) throws Exception {
            return (Boolean)type.getMethod(key).invoke(service)?1:0;
        }
        private void stations(Class<?> type,Object service) {
            try {
                java.util.List<?> stations=(java.util.List<?>)type.getMethod("getRadioAllBsmFreqList").invoke(service);
                if (stations==null) return;
                Class<?> row=Class.forName("com.hkmc.media.RadioAllBsmFreqInfo");
                int i=32;
                for (Object station:stations) {
                    if (i==facts.length) break;
                    if (station!=null && flag(row,station,"isValidStation")==1) facts[i++]=item(row,station,"getFreq");
                }
            } catch (Throwable ignored) { /* Some models have no BSM cache. */ }
        }
        private Object sample(DanpungStandard.VehicleInput car,Class<?> api,boolean list) throws Exception {
            java.util.Arrays.fill(facts,4,facts.length,-1);
            Object radio=DanpungStandard.VehicleInput.micom("RADIO_SERVICE",SERVICE);
            String modeApi="com.hkmc.mode.IModeManager", audioApi="com.hkmc.media.IMicomAudioService";
            Object source=DanpungStandard.VehicleInput.micom("MODE_SERVICE",modeApi);
            Object audio=DanpungStandard.VehicleInput.micom("AUDIOSETUP_SERVICE",audioApi);
            facts[4]=item(Class.forName(modeApi),source,"getCurrentMode");
            facts[5]=item(Class.forName(audioApi),audio,"getCurStreamType");
            facts[6]=flag(Class.forName(modeApi),source,"isBlockMedia");
            facts[7]=flag(Class.forName(audioApi),audio,"getUserMuteState");
            facts[8]=item(api,radio,"getLastFMFrequency");
            facts[9]=item(api,radio,"getLastFM2Frequency");
            facts[10]=item(api,radio,"getLastAMFrequency");
            if (list) stations(api,radio);
            facts[12]=car.park();
            facts[13]=car.speed();
            facts[11]=gate();
            return radio;
        }
        private boolean apply(int cmd,int value,Object radio,Object presets,Class<?> api) throws Exception {
            switch (cmd) {
            case 1: case 2: api.getMethod(cmd==1?"seekUp":"seekDown").invoke(radio); return true;
            case 3: case 4: Class.forName(REMOTE).getMethod(cmd==3?"presetNext":"presetPrev").invoke(presets); return true;
            case 5: return (Boolean)api.getMethod("directTune",Integer.TYPE,Boolean.TYPE,Integer.TYPE,Integer.TYPE)
                        .invoke(radio,value,false,0,0);
            default: return false;
            }
        }
        void poll(DanpungStandard.VehicleInput car) {
            int[] row=frame;
            if (row==null || registration!=ticket) return;
            long start=now();
            flags(app,facts);
            int plan;
            synchronized(this) {
                if (frame!=row) return;
                System.arraycopy(facts,0,row,0,4);
                plan=DAaBridge.projection(226,row,null,start,0);
                if (plan<0) { frame=null; return; }
            }
            if (plan==0) return;
            if ((plan&2)!=0) bindPresets();
            Object radio=null;
            Class<?> api=null;
            try {
                api=Class.forName(SERVICE);
                radio=sample(car,api,(plan&4)!=0);
            } catch(Throwable unavailable) { facts[6]=-1; }
            Object presets=remote;
            facts[14]=presets!=null?1:0;
            flags(app,facts);
            synchronized(this) {
                if (registration!=ticket || frame!=row) return;
                System.arraycopy(facts,0,row,0,15);
                if ((plan&4)!=0) System.arraycopy(facts,32,row,32,32);
                int cmd=DAaBridge.projection(227,row,null,now(),start);
                if (cmd>0) {
                    boolean sent=false;
                    try { sent=apply(cmd,row[29],radio,presets,api); } catch(Throwable denied) { }
                    DAaBridge.projection(228,row,null,now(),sent?1:0);
                }
                for (int i=0;i<4 && registration==ticket && frame==row;i++) {
                    int size=DAaBridge.projection(229,row,wire,now(),0);
                    if (size<=0 || size>wire.length) break;
                    sendData(java.util.Arrays.copyOf(wire,size));
                }
            }
        }
    }

    /** GATE held. An omitted stop hook must retire the old playout grant too. */
    private static void retireEvents() {
        if (gal == null) return;
        GalEvents old = gal;
        gal = null;
        old.interrupt();
        try { GalEvents.finish(); } catch (Throwable ignored) { /* never suppress OEM release */ }
    }

    private static final class GalEvents extends Thread {
        final Object service,ticket;
        GalEvents(Object service,Object ticket) {
            super("danpung-gal");
            this.service=service;
            this.ticket=ticket;
            setDaemon(true);
        }
        private Class<?> scan;
        private void energy(int[] out) {
            // Negative percent means absent. A NaN literal (0x7fc00000)
            // collides with the KitKat resource namespace during V040 porting.
            out[0]=Float.floatToIntBits(-1f);
            out[1]=out[2]=-1;
            try {
                if (scan==null) {
                    String api="com.hkmc.telematics.hscan.tm_interface.TM_HSCANAdapter";
                    try { scan=Class.forName(api); }
                    catch (ClassNotFoundException external) {
                        ClassLoader loader=(ClassLoader)Class.forName("dalvik.system.PathClassLoader")
                                .getConstructor(String.class,ClassLoader.class)
                                .newInstance("/system/framework/com.hkmc.ext.hcan.jar",GalEvents.class.getClassLoader());
                        scan=loader.loadClass(api);
                    }
                }
                Object adapter=scan.getMethod("getDefaultAdapter",Context.class).invoke(null,service);
                try { out[0]=Float.floatToIntBits((Float)scan.getMethod("remainBatteryPercentage").invoke(adapter)); }
                catch (Throwable unavailable) { /* Keep the sentinel. */ }
                out[1]=(Integer)scan.getMethod("ableDriveDistance",Byte.TYPE).invoke(adapter,(byte)0);
            } catch(Throwable unavailable) { /* An absent range must not erase a measured percentage. */ }
            try {
                String type="com.hkmc.hev.IHEVService";
                Object hev=DanpungStandard.VehicleInput.micom("HEV_SERVICE",type);
                int key=Class.forName("com.hkmc.hev.HEVManager$HEVFlag").getField("BMS_EVENERGYCAPA").getInt(null);
                out[2]=(Integer)Class.forName(type).getMethod("getHEVStatus",Integer.TYPE).invoke(hev,key);
            } catch(Throwable unavailable) { /* missing capacity */ }
        }
        static void report(int kind,int... row) {
            String line=DAaBridge.record(kind,row);
            if (line!=null) DanpungLane.metric("aa",line);
            if (kind==218) {
                line=DAaBridge.record(234,row);
                if (line!=null) DanpungLane.metric("aa",line);
            }
        }
        static void finish() {
            int[] row=new int[48];
            long now=System.nanoTime()/1000000L;
            if (DAaBridge.projection(217,row,null,0,now)==1) report(218,row);
            int[] info=new int[38];
            if (DAaBridge.projection(221,info,null,0,now)==1) report(222,info);
            DAaBridge.projection(223,info,null,0,now);
        }
        @Override public void run() {
            DanpungStandard.VehicleInput car=new DanpungStandard.VehicleInput();
            int[] row=new int[48], info=new int[38];
            try {
                while (registration==ticket && !isInterrupted()) {
                    long gen=DanpungAutoProjection.currentGen();
                    long at=System.nanoTime()/1000000L;
                    int plan;
                synchronized (GATE) {
                    if (registration != ticket) return;
                    plan = DAaBridge.projection(215,row,null,0,at);
                }
                    if (plan<=0) { Thread.sleep(250); continue; }
                    if ((plan&6)!=0 && registration==ticket)
                        DanpungAutoProjection.criticalUi(service,gen,plan&6);
                    if ((plan&1)!=0) {
                        Object[] window=screen;
                        int epoch=row[0];
                        row[0]=car.speed();
                        row[1]=car.park();
                        DanpungAutoProjection.readDisplay(service,gen,row);
                        sampleWindow(row,20);
                        row[5]=gen==DanpungAutoProjection.currentGen()?0:1;
                        synchronized(GATE) {
                            if (registration!=ticket) return;
                            if (window!=screen) row[5]=1;
                            if (DAaBridge.projection(216,row,null,epoch,at)!=1) plan &= ~8;
                        }
                    }
                    if ((plan&8)!=0 && registration==ticket) {
                        report(218,row);
                        // Diagnostic only, after the timed grant. Sample even without MediaOptions.
                        if (DanpungLog.developer()) {
                            int[] facts=DanpungAutoProjection.parkingSample(service,car,row[0]);
                            if (registration==ticket) report(232,facts);
                        }
                    }
                    // Account for the sensor call itself. A previous UI or gear
                    // sample can take longer than the HSCAN freshness window.
                    int next;
                    long readAt;
                    synchronized (GATE) {
                        if (registration != ticket) return;
                        readAt=System.nanoTime()/1000000L;
                        next=DAaBridge.projection(219,info,null,0,readAt);
                    }
                    if (next>0) {
                        if ((next&1)!=0) energy(info);
                        boolean publish;
                        synchronized(GATE) {
                            if (registration!=ticket) return;
                            long done=System.nanoTime()/1000000L;
                            if ((next&1)!=0) DAaBridge.projection(220,info,null,readAt,done);
                            publish=(next&2)!=0 && DAaBridge.projection(221,info,null,0,done)==1;
                        }
                        if (publish) report(222,info);
                    }
                    Radio station=Radio.live;
                    if (station!=null && station.ticket==ticket) {
                        try { station.poll(car); } catch (Throwable ignored) { /* continue tracking media */ }
                    }
                    Thread.sleep(plan>>>8);
                }
            } catch (InterruptedException stopped) {
                interrupt();
            } catch (Throwable unavailable) { /* the native parked grant expires */ }
        }
    }

    // Process totals are sampled at existing receiver boundaries. Compare
    // rows in the same PID only. A missing bridge does not imply zero errors.
    private static void sinkSummary(GalReceiver receiver, int event) {
        try {
            if (!DAaBridge.controlsReady(receiver)) return;
            GalEvents.report(235, event);
        } catch (Throwable unavailable) { /* diagnostic only */ }
    }

    /** GalReceiver.doStop, right after nativePrepareShutdown. */
    public static void stop(GalReceiver receiver) {
        try {
            DanpungCarControl mine;
            Object stopping;
            synchronized(GATE) {
                if(registering==null||registering.get()!=receiver)return;
                stopping=registration;
                registration=null;
                registering=null;
                disarmLocked();
                mine=current;
                current=null;
                if(mine!=null)armed=mine.guard;
                if(receiver!=null&&receiver==pausedReceiver){
                    pausedReceiver=null;
                    try {
                        if("paused".equals(SystemProperties.get(PROP_DIAG,"")))SystemProperties.set(PROP_DIAG,"");
                    } catch(Throwable ignored) { }
                }
                // The same GalReceiver can start again from destroy().
                // Release the local bindings before invoking either extension.
                try { DanpungAaSide.releaseReceiver(receiver); } catch(Throwable ignored) { }
                retireEvents();
                sinkSummary(receiver,2);
                try { DAaBridge.sessionEnd(receiver); } catch(Throwable ignored) { }
            }
            try { Radio.stop(stopping); } catch (Throwable ignored) {}
            try { CarIntent.stop(receiver,stopping); }
            finally { if(mine!=null)mine.end(true); }
        }catch(Throwable ignored){ /* never into stock shutdown */ }
    }

    /** Head of GalReceiver.unrecoverableErrorCallback(int). Only the guard looks at it. */
    public static void error(GalReceiver receiver, int status) {
        try {
            DanpungCarControl mine;
            synchronized (GATE) {
                mine = current;
            }
            if (mine == null || mine.receiver != receiver) return;
            long at;
            synchronized (mine.lock) {
                if (mine.destroyed) return;
                at = mine.stamp(4);
            }
            if (mine.guard.error(clock(), at)) mine.counted(DanpungCcGuard.WHY_ERROR, status);
        } catch (Throwable broken) { /* never into stock's error path */ }
    }

    /**
     * MainActivity.onResume (hook gpm-cc-resume): the AA screen is in front from here. Main
     * thread. Without stock's helper object or the video view the values are still read, but no operation passes gate().
     */
    public static void resumed(Activity activity, Object stock, View surface) {
        try {
            Object[] now = null;
            if (activity != null) {
                Method calling = null, camera = null;
                try {
                    if (stock != null) {
                        calling = stock.getClass().getMethod("isCalling");
                        camera = stock.getClass().getMethod("cy");
                    }
                } catch (Throwable otherStock) { calling = camera = null; }
                now = new Object[]{activity, stock, surface, calling, camera};
                DanpungAaSide.window = new Object();
            }
            screen = now;
            wake();
        } catch (Throwable broken) { screen = null; }
    }

    /** MainActivity.onPause (hook gpm-cc-pause): from here nothing is read and nothing is written. Main thread. */
    public static void paused(Activity activity) {
        try {
            Object[] was = screen;
            if (was == null || was[0] != activity) return;
            screen = null;
            wake();
        } catch (Throwable broken) { screen = null; }
    }

    private static void wake() {
        DanpungCarControl mine;
        synchronized (GATE) {
            // A replaced or hidden Activity cannot inherit a parked-screen proof.
            if (gal!=null) DAaBridge.event(230,0,0);
            mine = current;
        }
        if (mine != null) synchronized (mine.lock) { mine.lock.notifyAll(); }
    }

    /** The AA Activity is resumed and not on its way out: values may be read. Any thread. */
    private static boolean front() {
        try {
            Object[] now = screen;
            return now != null && !((Activity) now[0]).isFinishing() && screen==now;
        } catch (Throwable gone) { return false; }
    }

    // Bound to the same GalReceiver as the InputSource and guarded independently
    // of climate. Closing or re-opening the channel invalidates pending searches.
    private static final class CarIntent extends VendorExtensionBase {
        final GalReceiver owner;
        private static CarIntent live;
        private static int serial;
        private int opened;
        private boolean dead;

        private final Object ticket;
        private CarIntent(GalReceiver receiver, Object ticket) {
            super(receiver);
            owner = receiver;
            this.ticket = ticket;
        }

        private static Object failedTicket;

        static synchronized void begin(GalReceiver receiver, long handle, Object ticket) {
            if (registration != ticket) return;
            live = null;
            failedTicket = null;
            if (receiver == null || handle == 0 || status(null, -1) != 1) return;
            CarIntent next = new CarIntent(receiver, ticket);
            // 20/21 are the OEM wireless AAC endpoints. Match transport.S.
            if (next.create(22, handle) && registration == ticket && !next.dead) {
                live = next;
                trace(1);
            } else {
                failed(ticket);
                next.destroy();
            }
        }

        static synchronized void failed(Object ticket) {
            if (registration == ticket) { failedTicket = ticket; trace(4); }
        }

        private static void trace(int stage) {
            DanpungLog.i("DanpungLane", "aaci v=1 stage=" + stage);
        }

        // Under CarIntent.class. Retain Java identities only in this process.
        private static int status(Object receiver, int request) {
            int binding = live == null ? (failedTicket != null && failedTicket == registration ? 1 : 0)
                    : live.ticket == registration && live.owner == receiver ? 3 : 2;
            return DAaBridge.projection(169, new int[]{
                    "1".equals(SystemProperties.get("sys.danpung.evm","")) ? 1 : 0,
                    "1".equals(SystemProperties.get("sys.danpung.diag","")) ? 1 : 0,
                    "1.6".equals(SystemProperties.get(KEY_VERSION,"6.1")) ? 1 : 0,
                    "1".equals(SystemProperties.get("sys.danpung.aaev","")) ? 1 : 0,
                    binding, live == null ? 0 : live.opened}, null, request, 0);
        }

        static synchronized void stop(GalReceiver receiver,Object ticket) {
            if(live!=null && live.owner==receiver && live.ticket==ticket)live.destroy();
        }

        public void destroy() {
            synchronized (CarIntent.class) {
                if (dead) return;
                dead = true;
                opened = 0;
                if (live == this) live = null;
                super.destroy();
            }
        }

        protected String getServiceName() { return "dpea1:energy"; }
        protected String[] getPackageWhitelist() { return NO_PACKAGES; }
        protected int onMessage(byte[] ignored) { return 0; }
        protected void onChannelOpened() {
            synchronized (CarIntent.class) {
                if (!dead) {
                    opened = serial = DAaBridge.event(179, serial, 0);
                    if (live == this) trace(2);
                }
            }
        }
        protected void onChannelClosed() {
            synchronized (CarIntent.class) { opened = 0; if (live == this) trace(3); }
        }

        static int transmit(Object receiver,int token,byte[] frame,Callable<Boolean> check) throws Exception {
            CarIntent destination;
            synchronized(CarIntent.class){
                destination=live;
                if(frame==null)return status(receiver,0);
                if(token<=0||destination==null||status(receiver,token)!=1)return -1;
            }
            // The camera query may block or re-enter a shutdown. Do not
            // prevent the actual close from retiring its channel meanwhile.
            if(gate()!=0||check==null||!check.call().booleanValue())return -1;
            synchronized(CarIntent.class){
                if(live!=destination||status(receiver,token)!=1)return -1;
                destination.sendData(frame);
                return 1;
            }
        }
    }

    /** DCore's request is rechecked after the final foreground query. */
    public static int labDestination(Object receiver,int token,byte[] frame,Callable<Boolean> check) throws Exception {
        return CarIntent.transmit(receiver,token,frame,check);
    }

    /** Opaque token for a single resume. Holding it retains no Activity or View. */
    public static Object labWindow() {
        return screen == null ? null : DanpungAaSide.window;
    }

    public static boolean labForeground() { return gate() == 0; }

    private static void viewport(Object[] now,int[] view,int at){
        Activity activity=(Activity)now[0];
        View video=(View)now[2];
        view[at]=activity.isFinishing()?0:1;
        view[at+1]=activity.hasWindowFocus()?1:0;
        view[at+2]=video!=null&&video.isShown()?1:0;
        if(video!=null)view[at+3]=video.getWindowVisibility()==View.VISIBLE?1:0;
    }

    private static void sampleWindow(int[] view, int at) {
        Object[] now=screen;
        java.util.Arrays.fill(view, at, at+12, -1);
        if(now==null)view[at+1]=0;
        if(now!=null)try{
            viewport(now,view,at+1);
            if(view[at+1]==1&&view[at+2]==1&&view[at+3]==1&&view[at+4]==1&&now[1]!=null&&now[3]!=null&&now[4]!=null){
                Method calling=(Method)now[3];
                view[at+5]=Boolean.FALSE.equals(calling.invoke(now[1]))?1:0;
                if(view[at+5]==1)view[at+6]=Boolean.FALSE.equals(((Method)now[4]).invoke(now[1]))?1:0;
                if(view[at+6]==1&&screen==now){
                    view[at+11]=Boolean.FALSE.equals(calling.invoke(now[1]))?1:0;
                    viewport(now,view,at+7);
                }
            }
        }catch(Throwable unknown){ /* unobserved fields keep their sentinel */ }
        view[at]=now==screen?1:0;
    }

    private static int gate() {
        int[] view=new int[12];
        sampleWindow(view,0);
        int reason=DAaBridge.projection(168,view,null,0,0);
        return reason<0?6:reason;
    }

    private static void checkDiagReset() {
        try {
            String prev = SystemProperties.get(PROP_DIAG, "");
            if (prev == null || prev.isEmpty()) {
                countDiag(136, 0, 0);
                DanpungCarControl mine;
                synchronized (GATE) { mine = current; }
                if (mine != null && mine.seenDeclared) mine.declaredLayout();
            }
        } catch (Throwable ignored) { /* diagnostics only */ }
    }

    private static void publishDiag(int state, int fails) {
        publishDiag(state, fails, null, null);
    }

    private static void publishDiag(int state, int fails, int[] spec, int[] info) {
        try {
            checkDiagReset();
            if (spec != null) setDiagSpec(spec, info);
            String value;
            synchronized (diag) {
                diag[0] = state; diag[1] = fails;
                value = DAaBridge.record(100, diag);
            }
            if (value != null) SystemProperties.set(PROP_DIAG, value);
        } catch (Throwable unavailable) { /* diagnostics only */ }
    }

    private int activeDiagState() {
        boolean isOpen, isSub;
        synchronized (lock) {
            if (destroyed) return DIAG_OFF;
            isOpen = flag(IS_OPEN);
            isSub = subscribed;
        }
        int state = DAaBridge.projection(86, new int[]{0, guard.blocked() ? 1 : 0,
                isOpen ? 1 : 0, isSub ? 1 : 0}, null, 0, 0);
        return state < 0 ? DIAG_OFF : state;
    }

    private void refreshDiag() {
        int st = activeDiagState();
        if (st != DIAG_OFF) publishDiag(st, guard.count());
    }

    private void counted(int why, int status) {
        if (guard.blocked()) publishDiag(DIAG_GUARDED, guard.count());
        else refreshDiag();
        note(13, 1, guard.count(), why, status);
        if (guard.blocked()) note(13, 2, guard.count(), 0, 0);
    }

    /** create() said no: free the native object nothing points at. */
    private void discard() {
        synchronized (lock) {
            if (destroyed) return;
            destroyed = true;
            lock.notifyAll();
            try { super.destroy(); } catch (Throwable ignored) { /* nothing more to free */ }
        }
    }

    /** The session is over. withNative false: the stop hook never ran, the native object is left alone. */
    private void end(boolean withNative) {
        long declared, since;
        boolean wasOpen;
        synchronized (lock) {
            if (destroyed) return;
            destroyed = true; // from here nothing is sent
            notice(3,0);
            wasOpen = flag(IS_OPEN);
            subscribed = false;
            java.util.Arrays.fill(queue, null);
            declared = stamp(4);
            since = stamp(6);
            java.util.Arrays.fill(channel, 0);
            lock.notifyAll();
        }
        long now=clockOr(Long.MAX_VALUE/4);
        if(wasOpen)note(4,DanpungCcProto.SERVICE,now-since,0,0);
        if(!withNative){guard.abandon();return;}
        try {
            synchronized(GATE) {
                if(armed!=guard)return;
                armed=null;
                int result=guard.stop(now,declared);
                if(result==DanpungCcGuard.CLEARED)note(13,3,0,0,0);
                int end=DAaBridge.projection(200,new int[]{current==null?1:0,
                        controlEnabled()?1:0,guard.blocked()?1:0,guard.count()},null,3,0);
                if(end>=0)publishDiag(end&255,end>>>8);
            }
        } finally {
            // No monitor or old-session publication spans the OEM callback.
            try { super.destroy(); } catch(Throwable ignored) { }
        }
    }

    /** Stock's destroy() is public; anyone who calls it gets the guarded one. */
    public void destroy() {
        try {
            synchronized (GATE) {
                if(current==this){current=null;armed=guard;}
            }
            end(true);
        } catch (Throwable broken) { /* nothing to add */ }
    }

    // ---- stock callbacks (any thread of the native library) --------------------------------------------------------

    protected String getServiceName() {
        signal(DECLARE);
        return name;
    }

    protected String[] getPackageWhitelist() { return NO_PACKAGES; }
    protected void onChannelOpened() { signal(OPEN); }
    protected void onChannelClosed() { signal(CLOSE); }

    private void signal(int operation) {
        try {
            synchronized (lock) {
                if (destroyed || transition(operation, clockOr(0L), 0) == 0) return;
                if (operation == CLOSE) {
                    subscribed = false;
                    notice(2,0);
                    java.util.Arrays.fill(queue, null);
                }
                lock.notifyAll();
            }
        } catch (Throwable ignored) { /* never into the receive thread */ }
    }

    protected int onMessage(byte[] message) {
        try {
            synchronized (lock) {
                if (destroyed || message == null) return 0;
                int slot = DAaBridge.projection(ENQUEUE, channel, message, 0, 0);
                if (slot > 0) queue[slot - 1] = message.clone();
                lock.notifyAll();
            }
        } catch (Throwable ignored) { /* never into the receive thread */ }
        return 0;
    }

    private boolean currentChannelLocked() {
        return current==this && !destroyed && flag(LIVE);
    }

    /** The one way out, including SET responses and late changes from the previous channel. */
    private boolean send(byte[] message) {
        synchronized (lock) {
            if (!currentChannelLocked() || message == null) return false;
            sendData(message);
            return true;
        }
    }

    // ---- worker -----------------------------------------------------------------------------------------------------

    /**
     * The second thread waits for DCore's change notice and wakes the worker, which alone reads, sends and writes. A
     * notice that was not taken yet covers everything after it, so a turning knob cannot pile up work.
     */
    private void waitForChanges() {
        try {
            for (;;) {
                int action;
                synchronized(lock) {
                    while((action=notice(0,0))==1)lock.wait();
                }
                if(action==2)DanpungAaClimateClient.stopWaiting();
                else if(action==3) {
                    int reply=DanpungAaClimateClient.waitChange();
                    synchronized(lock) {
                        if(notice(reply+7,clock())>0)lock.notifyAll();
                    }
                } else return;
            }
        } catch(Throwable ended) { /* periodic reads are scheduled independently */ }
    }

    private void follow(boolean on) {
        synchronized(lock) {
            if(on&&!currentChannelLocked())return;
            if(notice(on?1:2,0)>0)lock.notifyAll();
        }
    }

    public void run() {
        if(Thread.currentThread()==notices){waitForChanges();return;}
        try {
            for(;;){
                byte[] packet=null;
                int next,flags;
                long value;
                synchronized(lock){
                    if(destroyed)return;
                    if(flag(RESET)){
                        closed();
                        channel[0]=shownMask;
                        channel[1]=timing[9];
                        if(transition(ADOPT,0,0)==1)tick(WAKE,0,0);
                    }
                    if(!flag(EVENT)){
                        boolean visible=front();
                        if(destroyed||flag(RESET))continue;
                        channel[0]=(noticesState[0]>>1)&1;
                        channel[1]=timing[6];
                        channel[2]=visible?1:0;
                    }
                    next=transition(NEXT_WORK,clock(),time(0));
                    if(next>=10){lock.wait(next-10L);continue;}
                    flags=channel[8];
                    value=stamp(0);
                    if(next==3){
                        packet=queue[channel[0]];
                        queue[channel[0]]=null;
                    }
                }
                try{
                    checkLogReplay();
                    switch(next){
                        case 1: car();break;
                        case 2: note(12,(int)(value>>>32),(int)value,BAD_DROPPED,0);break;
                        case 3: message(packet);break;
                        case 4: settled((flags&DECLARED)!=0,(flags&EVER_OPEN)!=0);break;
                        case 5: continue;
                        case 6: case 7: case 8: happened(next-5,value);break;
                        default: return;
                    }
                }catch(Throwable broken){
                    if(next==1)stumbled();
                    note(12,packet==null?0:DAaBridge.projection(203,incoming,packet,1,0),
                            packet==null?0:packet.length,BAD_THREW,0);
                }
                handled++;
            }
        }catch(Throwable ended){ /* Never unwind into stock. */ }
        finally {
            try { closed(); } catch (Throwable unavailable) { /* Worker exits without issuing another command. */ }
        }
    }

    private void observeLayout() {
        synchronized (GATE) {
            if (current != this || timing[9] < 0) return;
            WirelessPolicy.buttons(13, declaration[OBS_LAYOUT], declaration[FIRST], timing[9]);
        }
    }

    private void happened(int what, long value) {
        synchronized (lock) {
            if (destroyed) return;
        }
        if (what == E_DECLARED) {
            guard.declared();
            synchronized (lock) {
                if (destroyed) return;
            }
            seenDeclared = true;
            observeLayout();
            checkDiagReset();
            declaredLayout();
            countDiag(137, 0, 0);
        } else if (what == E_OPENED) {
            checkDiagReset();
            countDiag(139, DIAG_OPEN, 0);
        } else {
            countDiag(138, 0, 0);
        }
        int st = activeDiagState();
        int effect = DAaBridge.projection(201, new int[]{what, shownMask, timing[9], st,
                guard.blocked() ? 1 : 0}, null, 0, 0);
        if (effect < 0) return;
        history(what,value);
        if ((effect & 1) != 0) {
            java.util.Arrays.fill(subscriptions, DanpungCcProto.LISTEN_BUFFER, subscriptions.length, 0);
        }
        if ((effect & 2) != 0) tick(WAKE,0,0);
        if (what == E_DECLARED) countDiag(139, effect >>> 8, 1);
        if ((effect & 4) != 0) publishDiag(st, guard.count());
        if (what == E_CLOSED) note(4, DanpungCcProto.SERVICE, value, 0, 0);
        else {
            syncLogGen();
            reportHandshake(what);
        }
    }

    private void settleIfDue(long now) {
        long declared;
        synchronized (lock) {
            if (destroyed) return;
            transition(SETTLE, now, 0);
            declared = stamp(4);
        }
        if (guard.settleIfDue(now, startedAt, declared)) {
            int st = activeDiagState();
            if (!guard.blocked() && declared >= 0 && st != DIAG_OFF) publishDiag(st, guard.count());
            note(13, 3, 0, 0, 0);
        }
    }

    /** 20 s after the declaration, or after the start when nothing was declared. */
    private void settled(boolean declared, boolean everOpened) {
        synchronized (lock) { if (destroyed) return; }
        boolean cleared = guard.settled(declared);
        int st = activeDiagState();
        if (declared && !guard.blocked() && st != DIAG_OFF) publishDiag(st, guard.count());
        if (declared && !everOpened) note(14, NO_CHANNEL_S, 0, 0, 0);
        if (cleared) note(13, 3, 0, 0, 0);
    }

    private void message(byte[] m) {
        switch (DAaBridge.projection(203, incoming, m, 0, 0)) {
            case 1: listen(m); break;
            case 2: set(m); break;
            case 0: note(incoming[0], incoming[1], incoming[2], incoming[3], 0); break;
        }
    }

    private void syncLogGen() {
        if (DanpungLog.on()) history(6,DanpungLog.generation());
    }

    private void reportListeners(int offset) {
        int n = subscriptions[offset], ok = subscriptions[offset + 1];
        note(5, n, ok, n - ok, subscriptions[offset + 2]);
        for (int i = offset + 3; i < offset + 3 + 4 * n; i += 4)
            note(6, subscriptions[i], subscriptions[i + 1], subscriptions[i + 2], subscriptions[i + 3]);
    }

    private void reportHandshake(int events) {
        if ((events & 1) != 0) {
            note(1, DanpungCcProto.SERVICE, declaration[ENTRY_BYTES], declaration[CONFIGS], declaration[LAYOUT_ID]);
            note(17, declaration[VENT_CHOICE], declaration[SEAT_CAPS], declaration[AMBIENT], declaration[THRESHOLD]);
        }
        if ((events & 2) != 0)
            note(3, DanpungCcProto.SERVICE, (logHistory[1]&0xffffffffL) | ((long)logHistory[2]<<32), 0, 0);
        if ((events & 4) != 0) reportListeners(DanpungCcProto.LISTEN_BUFFER);
    }

    private void checkLogReplay() {
        if (!DanpungLog.on()) return;
        int replay = history(7, DanpungLog.generation());
        if (replay > 0) reportHandshake(replay);
    }

    /** Worker-owned tables retain the last successful delivery across incremental subscriptions. */
    private boolean receive(int event, int mask) {
        return DAaBridge.projection(event, receipt, null, mask, 0) == 1;
    }

    private boolean deferBatch(int mask, boolean same, boolean accepted, long now) {
        int kind = (same ? 1 : 0) | (accepted ? 2 : 0);
        int action = DAaBridge.nativeControlRefresh(kind, mask, shownMask, timing[9], now, timers);
        if (action < 0) return false;
        if ((action & PAUSE) != 0) {
            boolean active, armed;
            synchronized (GATE) {
                active = current == this;
                armed = active && DanpungAaSide.requestPause(now);
            }
            if (active) note(13, armed ? 6 : 7, 4, timers[SPAN], now - startedAt);
        }
        if ((action & FIRST_DEFER) != 0)
            note(13, 4, Integer.bitCount(mask), timers[GAP], now - startedAt);
        return (action & DEFER) != 0;
    }

    private void refreshIfDue(long now) {
        if (timers[DEFERRED] == 0) return;
        int due = DAaBridge.nativeControlRefresh(DUE, 0, shownMask, timing[9], now, timers);
        if (due <= 0) return;
        if (!receive(147, due)) return;
        note(13, 5, timers[BATCH_COUNT], Integer.bitCount(due), now - startedAt);
    }

    private void resetLock() {
        timers[LOCK_AT] = timers[LOCK_AT + 1] = 0;
    }

    /** 0x8003: every declared property and area (including bits==0 property-scoped subscriptions) is accepted and merged into active listeners. */
    private void listen(byte[] m) {
        byte[] reply = DanpungCcProto.subscribe(m, layoutSpec, subscriptions);
        int n = subscriptions[0];
        if (reply == null || n < 0 || n > MAX_LISTENERS) {
            note(12, DanpungCcProto.LISTEN_REQUEST, m.length, n == -2 ? BAD_COUNT : BAD_BODY, 0);
            return;
        }
        int accepted = subscriptions[1], canonicalSeen = subscriptions[DanpungCcProto.LISTEN_PLAN];
        boolean same = true;
        history(4,0);
        syncLogGen();
        reportListeners(0);
        int row = DanpungCcProto.LISTEN_PLAN + 1;
        for (int i = 0, count = Integer.bitCount(canonicalSeen); i < count; i++, row += 3) {
            int pair = subscriptions[row], from = subscriptions[row + 1];
            byte[] source = from < 0 ? DanpungCcProto.property(pair, ventMask) : m;
            if (source == null) return;
            byte[] property = from < 0 ? source : java.util.Arrays.copyOfRange(source, from, subscriptions[row + 2]);
            same &= java.util.Arrays.equals(heardAs[pair], property);
            heardAs[pair] = property;
            receipt[OBSERVED + i] = pair;
        }
        if (!receive(145, canonicalSeen)) return;
        boolean nowOpen;
        synchronized (lock) {
            if (destroyed) return;
            nowOpen = currentChannelLocked();
            if (nowOpen) subscribed = receipt[COUNT] > 0;
        }
        if (nowOpen) {
            checkDiagReset();
            countDiag(140, receipt[COUNT], n - accepted);
            if (!guard.blocked()) publishDiag(activeDiagState(), guard.count());
        }
        if (!send(reply)) return;
        int next = tick(REGISTERED,0,canonicalSeen);
        if (next != 3) {
            if (next > 0) resetLock();
            return;
        }
        long now = clock();
        if (deferBatch(canonicalSeen, same, accepted == n, now)) return;
        if (!receive(147, canonicalSeen)) return;
        int[] snap = read(true);
        int action=tick(BATCH,clock(),snap==null?0:1);
        if (action<=2) unavailable(action==2);
        else follow(action==4);
    }

    /**
     * 0x8001: what can be refused without the car is refused here (-26); the rest waits its turn in the queue of four
     * and is carried out by work().
     */
    private void set(byte[] m) {
        int[] parsed = new int[DanpungCcProto.QUEUED_WORDS];
        parsed[DanpungCcProto.S_HEAD] = sets[HEAD];
        parsed[DanpungCcProto.S_COUNT] = sets[SIZE];
        parsed[DanpungCcProto.S_ACTIVE] = command[PHASE] == 0 && command[OPERATIONS] == 0 ? 0 : 1;
        System.arraycopy(sets, PAIRS, parsed, DanpungCcProto.S_SLOTS, SETS);
        if (!DAaBridge.nativeControlSet(m, layoutSpec, ventMask, vent2StepMask, parsed)) {
            receipt(12, 0);
            note(12, DanpungCcProto.SET_REQUEST, m.length, BAD_BODY, 0);
            return;
        }
        checkDiagReset();
        countDiag(141, 0, 0);
        receipt(8, 0);
        refreshDiag();
        int number = ordinal = DAaBridge.next(ordinal);
        note(8, parsed[DanpungCcProto.S_PROPERTY_ID], parsed[DanpungCcProto.S_BITS],
                parsed[DanpungCcProto.S_SHOWN], number);
        int why = DAaBridge.event(180, parsed[DanpungCcProto.S_REASON], front() ? 1 : 0);
        if (why < 0) return;
        if (why != R_DONE) {
            if (send(DanpungCcProto.setResponse(m, parsed, DanpungCcProto.SET_FAILED))) replied(number, DanpungCcProto.SET_FAILED, 0, why);
            return;
        }
        int at = parsed[DanpungCcProto.S_DEST];
        if (parsed[DanpungCcProto.S_REPLACE] != 0) {
            if (send(DanpungCcProto.setResponse(setMessage[at], setParsed[at], DanpungCcProto.OK)))
                replied(setNumber[at], DanpungCcProto.OK, 0, R_SUPERSEDED);
        }
        int published = DAaBridge.projection(204, sets, null, at, parsed[DanpungCcProto.S_PAIR]);
        if (published < 0) throw new IllegalStateException("AA SET queue");
        if (published == 1) tick(WAKE,0,0);
        setMessage[at] = m;
        setParsed[at] = parsed;
        setNumber[at] = number;
    }

    private void car() {
        long now = clock();
        settleIfDue(now);
        boolean inFront = front(), up;
        long noticed;
        synchronized (lock) {
            up = currentChannelLocked();
            noticed=notice(4,0)==1&&inFront ?
                    (noticesState[1]&0xffffffffL)|((long)noticesState[2]<<32):-1L;
            lock.notifyAll();
        }
        if (!up) {
            closed();
            return;
        }
        if (!inFront) {
            resetLock();
            follow(false);
            while (sets[SIZE] > 0) done(DanpungCcProto.SET_FAILED, R_BACK, now);
        }
        int plan=tick(PUMP,now,WirelessPolicy.bits(inFront,noticed>=0));
        if ((plan&8)!=0) resetLock();
        int action=plan&7;
        if (action==0) return;
        if (action <= 3) {
            if (action == 3) read(false);
            work(clock());
            if (action == 1) return;
        } else {
            if (!receive(148, 0)) return;
            if (action >= 6) {
                if (read(true) != null) follow(action == 7);
            } else if (action == 5) read(false);
            if (receipt[SENT] != 0)
                note(15, 2, noticed < 0 ? -1 : clock() - noticed, receipt[SENT], Integer.bitCount(receipt[SENT]));
        }
        if (tick(AFTER_PUMP,clock(),action)==2) unavailable(true);
    }

    /** Reject the pending write once. The worker schedules observation separately. */
    private void stumbled() {
        try {
            if (sets[SIZE] > 0) done(DanpungCcProto.SET_FAILED, R_THREW, clockOr(0L));
        } catch (Throwable again) {
            java.util.Arrays.fill(sets, 0);
            finishSet(COMPLETE, 0, 0, R_THREW, clockOr(0L));
        }
        tick(RETRY,clockOr(0L),0);
    }

    /** The channel is closed or the session over: nothing is owed to the phone any more. */
    private void closed() {
        java.util.Arrays.fill(heardAs, null);
        receive(144, 0);
        lastSnapshot = null;
        java.util.Arrays.fill(setMessage, null);
        java.util.Arrays.fill(setParsed, null);
        java.util.Arrays.fill(sets, 0);
        finishSet(DISCONNECT, 0, 0, 0, clockOr(0L));
        values = null;
        java.util.Arrays.fill(timers, 0, CHANNEL_WORDS, 0);
        history(5,0);
        // A phone that opens the channel again starts from the declaration or from the last group it was sent; if one
        // was sent, the next read sends the group again whatever it holds.
        tick(CLOSE_CLOCK,0,0);
        follow(false);
    }

    /**
     * Operation 0. A usable reply is kept and told to the phone; anything else is one line and null. group false: a read
     * between two one-second reads, which may only give buttons back.
     */
    private int[] read(boolean group) {
        int[] why = {DanpungAaClimateClient.FAIL_IO, -1};
        int[] reply = null;
        try {
            reply = DanpungAaClimateClient.exchange(context, DanpungAaClimateClient.READ, -1, why);
        } catch (RuntimeException gone) { reply = null; }
        synchronized (lock) {
            if (!currentChannelLocked()) return null;
        }
        if (DanpungCcProto.usable(reply)) {
            values = reply;
            tick(READ_OK,clock(),0);
            reading(true, reply, why);
            tell(reply, group);
            return reply;
        }
        follow(false);
        tick(READ_FAILED,0,0);
        resetLock();
        reading(false, reply, why);
        return null;
    }

    /** Publish each DCL1 result transition once, without recording vehicle values. */
    private void reading(boolean live, int[] reply, int[] transport) {
        int n = reply == null ? -1 : reply.length;
        int key = DAaBridge.projection(101, new int[]{live ? 1 : 0, n, transport[0],
                n > 0 ? reply[0] : 0, n > 1 ? reply[1] : 0}, null, 0, 0);
        if(history(8,key)!=1)return;
        int why = (key >>> 8) & 255;
        checkDiagReset();
        if (countDiag(143, live ? 1 : 0, why)) refreshDiag();
        note(15, key >>> 16, why, key & 255, transport[1]);
    }

    private int pendingMask() {
        return DAaBridge.projection(88, sets, null, 0, 0);
    }

    private int prepareDisplay(int[] s) {
        if (lastSnapshot != null && receipt[PREVIOUS] == snapshotDriver && java.util.Arrays.equals(lastSnapshot, s))
            return lastEnabled;
        lastSnapshot = null;
        lastEnabled = DAaBridge.nativeControlSnapshot(s[DanpungAaClimateClient.CAN_WRITE], s,
                ventMask, vent2StepMask, receipt[PREVIOUS], displayed);
        if (lastEnabled >= 0) {
            lastSnapshot = s;
            snapshotDriver = receipt[PREVIOUS];
        }
        return lastEnabled;
    }

    private void countSent(int sent) {
        if (sent == 0) return;
        checkDiagReset();
        countDiag(142, sent, 0);
        refreshDiag();
    }

    private void explainControls(int[] s) {
        if (!DanpungLog.metrics()) return;
        if (s == null && DAaBridge.nativeControlSnapshot(0, null, ventMask, vent2StepMask, -1, displayed) < 0) return;
        int profile = displayed[SLOTS];
        int reason=displayed[SLOTS+1];
        long status=(profile&0xffffffffL)|((long)(reason&65535)<<32)
                |((long)(shownMask>>DanpungCcProto.PAIR_DIRECTION&1)<<48);
        int log=history(9,status);
        if(log<0)return;
        if((log&1)!=0)note(19,displayed[SLOTS+2],profile,displayed[SLOTS+3],displayed[SLOTS+4]);
        if((log&2)==0)return;
        note(18, reason, s == null ? -1 : s[DanpungAaClimateClient.VENT_MODE],
                s == null ? -1 : s[DanpungAaClimateClient.AUTO],
                s == null ? -1 : s[DanpungAaClimateClient.CAN_WRITE]);
    }

    /** d-aa supplies kind, wire value, status, delivered level and log value per slot.
     * Commit only the successful prefix, in the receiver's subscription order. */
    private boolean publishReadings(boolean live, boolean expired) {
        if (receipt[HEARD] == 0) return true;
        System.arraycopy(receipt, LEVELS, toldLevel, 0, SLOTS);
        int mask = DAaBridge.nativeControlChanges(displayed, toldLevel, live ? 1 : expired ? 2 : 0,
                receipt[HEARD], pendingMask(), receipt[FORCED], changes);
        if (mask < 0) return false;
        int accepted = 0;
        try {
            for (int i = 0; i < receipt[COUNT]; i++) {
                int pair = receipt[ORDER + i], bit = 1 << pair;
                if ((mask & bit) == 0) continue;
                byte[] property = heardAs[pair];
                int row = pair * CHANGE_WORDS, status = changes[row + 2];
                if (!send(DanpungCcProto.changeEvent(property, 0, property.length,
                        changes[row], changes[row + 1], status))) return false;
                receipt[OBSERVED + pair] = changes[row + 3];
                accepted |= bit;
                note(7, pair, 0, changes[row + 4], status);
            }
        } finally {
            if (accepted != 0 && receive(146, accepted)) countSent(Integer.bitCount(accepted));
        }
        return true;
    }

    /** 0x8005 changes precede a possible 0x8007 group update. */
    private void tell(int[] s, boolean group) {
        refreshIfDue(clock());
        int allowed = prepareDisplay(s);
        DAaBridge.nativeControlWork(OBSERVE_SET, 0, 0, ventMask, vent2StepMask, clock(), time(4),
                allowed < 0 ? null : s, pendingMask(), command);
        if (allowed < 0 || !publishReadings(true, false)) return;
        explainControls(s);
        // Never send 0x8007 while the AA Activity is not in front (wireless auto-connect / transient background).
        if (!front()) { resetLock(); return; }
        int mask = DAaBridge.nativeControlRefresh(group ? PERIODIC : ENABLE_ONLY, allowed,
                shownMask, timing[9], clock(), timers);
        if (mask == OBSERVE) observeLayout();
        if (mask < 0) return;
        byte[] update = DanpungCcProto.groupUpdate(layoutSpec, mask, ventMask);
        if (send(update)) {
            tick(GROUP_SENT,0,mask);
            observeLayout();
            int mode = s[DanpungAaClimateClient.CAN_WRITE];
            note(11, mode, mask, 0, 0);
        }
    }

    /** A failed incremental LISTEN must not withdraw other fresh values. New controls without a
     * reading remain unavailable. Read-only capabilities do not require the daemon. */
    private void unavailable(boolean expired) {
        if (expired) {
            values = lastSnapshot = null;
            explainControls(null);
        }
        resetLock();
        publishReadings(false, expired);
    }

    /** Rust chooses the next action from one immutable snapshot. Java owns the clock,
     * actual reads and writes, and all foreground and channel checks. */
    private void work(long now) {
        int pair = sets[PAIRS + sets[HEAD]], target = setParsed[sets[HEAD]][DanpungCcProto.S_TARGET];
        int action = DAaBridge.nativeControlWork(CACHE, pair, target, ventMask, vent2StepMask,
                now, time(4), timing[7]!=0 ? null : values, 0, command);
        if (action == NEED_READ) {
            int[] reply = read(true);
            // A close during the read retires this request. It is not a
            // failed SET on the next channel and has no response there.
            synchronized (lock) {
                if (!currentChannelLocked()) { tick(SLEEP,0,0); return; }
            }
            now=clock();
            action = DAaBridge.nativeControlWork(READ_BACK, pair, target, ventMask, vent2StepMask,
                    now, time(4), reply, 0, command);
        }
        // At most one retry after a status-2 correction of a stale cached plan.
        long inspected=time(4);
        for (int attempt = 0; action == WRITE && attempt < 2; attempt++) {
            int gate = gate();
            if (gate != 0) { done(DanpungCcProto.SET_FAILED, R_GATE + gate, clock()); return; }
            int op = command[DanpungCcProto.STEP_OP], expected = command[DanpungCcProto.STEP_EXPECTED];
            int[] failed = {DanpungAaClimateClient.FAIL_IO, -1};
            int[] answer;
            // Authorize each dispatch, including the status-2 retry. Do not
            // hold the callback lock during a blocking exchange.
            // The foreground and camera checks above may block. A plan
            // computed before them cannot outlive the reading it used.
            now=clock();
            if (DAaBridge.event(AUTHORIZE, now,inspected)!=1) {
                done(DanpungCcProto.SET_FAILED,R_NOT_SENT,now);
                return;
            }
            synchronized (lock) {
                if (!currentChannelLocked()) { tick(SLEEP,0,0); return; }
            }
            try {
                answer = DanpungAaClimateClient.exchange(context, op, expected, failed);
            } catch (RuntimeException gone) { answer = null; }
            now = clock();
            inspected=now;
            command[SAID] = 0;
            action = DAaBridge.nativeControlWork(ANSWER, pair, target, ventMask, vent2StepMask,
                    now, time(4), answer, failed[0], command);
            if (command[SAID] != 0) note(16, setNumber[sets[HEAD]], op, expected, command[SAID]);
            if (command[SAID] == 2) {
                values = answer;
                tick(READ_OK,now,0);
                tell(answer, true);
            }
        }
        if (action == WAIT) { tick(WAIT_FOR,now,command[DELAY]); return; }
        if (action < 0) action = R_NOT_SENT;
        done(action == R_DONE ? DanpungCcProto.OK : DanpungCcProto.SET_FAILED, action, now);
    }

    private void finishSet(int stage, int pair, int target, int status, long now) {
        DAaBridge.nativeControlWork(stage, pair, target, ventMask, vent2StepMask, now, 0, null, status, command);
    }

    /** Answers the oldest set request and takes it off the queue; flushes 0x8005 before 0x8002 if no newer set is queued for pair. */
    private void done(int status, int why, long now) {
        int at = sets[HEAD];
        byte[] msg = setMessage[at];
        int[] parsed = setParsed[at];
        int pair = sets[PAIRS + at], number = setNumber[at], ops = command[OPERATIONS];
        finishSet(COMPLETE, pair, parsed[DanpungCcProto.S_TARGET], status, now);
        setMessage[at] = null;
        setParsed[at] = null;
        if (DAaBridge.projection(204, sets, null, at, -1) < 0)
            throw new IllegalStateException("AA SET completion");
        if (values!=null) {
            int action=DAaBridge.projection(190,new int[]{timing[7],pendingMask(),pair},null,clock(),time(4));
            if (action==1) tell(values,true);
            if (action==2) unavailable(true);
        }
        if (send(DanpungCcProto.setResponse(msg, parsed, status))) replied(number, status, ops, why);
        tick(FINISHED,now,0);
    }

    /** libDAA writes the bounded event and converts full-width timestamps. */
    private static void note(int ev, int a, long b, int c, long d) {
        try {
            if (!DanpungLog.metrics()) return;
            int n;
            synchronized (GATE) {
                n = seq = DAaBridge.next(seq);
            }
            String line = DAaBridge.record(99, n, ev, a, (int)b, c, (int)d, (int)(b >>> 32), (int)(d >>> 32));
            if (line != null) DanpungLane.metric("aa", line);
        } catch (Throwable diagnosticsOnly) { /* never into the session */ }
    }
}
