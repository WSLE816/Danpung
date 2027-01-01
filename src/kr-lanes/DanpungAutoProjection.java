package kr.danpung;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.SystemProperties;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicReferenceArray;
import kr.danpung.usbexisting.WirelessPolicy;

public final class DanpungAutoProjection {
    public static final String PROP_AUTOENTER = "persist.danpung.switch.autoenter";
    public static final String PROP_AUTOPLAY = "persist.danpung.switch.autoplay";
    private static final String PROP_RESUME = "persist.danpung.music.resume";
    public static final String PROP_AA_BUFFER = "persist.danpung.aa.buffer";

    public static final int AUDIO_CH_AAC_MEDIA = 20;
    public static final int AUDIO_CH_AAC_GUIDANCE = 21;

    static final int STAGE_ENTER = 1;
    static final int STAGE_PLAY = 2;
    static final int STAGE_PLAY_RETRY = 3;
    private static final int STAGE_RETURN = 4;
    private static final int STAGE_RETURN_LAST = 5;
    private static final int STAGE_CHECK_FRONT = 6;
    // Commands from d-wireless/aa_project/attempt.rs. Values above
    // START are retry delays, never Android method identifiers.
    private static final int CANCEL=2, REQUEST=3, READ_FOCUS=4, GAIN=5, HANDOFF=6, START=7;
    private static final int OFF=3, SWITCHED=5, VETOED=6;

    static final int FRONT=8, MUSIC=9, HELD=10;
    // Only Android names and signatures live here. Rust interprets each
    // typed result, including a failed or missing vehicle query.
    static class Runtime {
        private static final String[] FIELDS={null,null,null,"mModeManager","mUtils","mUtils",
                "mUtils","mUtils","mUtils","mMediaPlaybackInfo","mAudioFocusManager","mGalReceiver","mGpmStartMode"};
        private static final int MODE=3, RECEIVER=11, START_MODE=12;
        private static final int REGULATION=11, SOUND_SETTINGS=12;
        private static final String[] METHODS={"isGpmActivated","isPowerOff","isDisplayOff",
                "isRearViewOn","cr","cB","bD","dO","cd","isMediaPlaying","hasAudioFocus",
                "getStatus","hasAudioFocusPackageNameFromAudioFocusManager"};
        // Polls and the foreground callbacks can overlap. Retain only lookup
        // metadata. Each read still follows the current service and field.
        private static final AtomicReferenceArray<Field> fields = new AtomicReferenceArray<Field>(FIELDS.length);
        private final AtomicReferenceArray<Method> methods = new AtomicReferenceArray<Method>(METHODS.length);
        private static final Object[] NO_ARGS = new Object[0];

        private volatile Handler mainHandler;

        private Handler handler() {
            Handler h = mainHandler;
            if (h != null) return h;
            synchronized (this) {
                if (mainHandler == null) {
                    Looper looper = Looper.getMainLooper();
                    if (looper != null) mainHandler = new Handler(looper);
                }
                return mainHandler;
            }
        }

        private static Object field(Object service, int query) throws Exception {
            if (FIELDS[query] == null) return service;
            Class<?> type = service.getClass();
            Field f = fields.get(query);
            if (f == null || f.getDeclaringClass() != type) {
                f = type.getDeclaredField(FIELDS[query]);
                f.setAccessible(true);
                fields.set(query, f);
            }
            return f.get(service);
        }

        private Object observe(Class<?> type, Object receiver, int query) throws Exception {
            Method m = methods.get(query);
            if (m == null || m.getDeclaringClass() != type) {
                m = type.getMethod(METHODS[query]);
                methods.set(query, m);
            }
            return m.invoke(receiver, NO_ARGS);
        }

        private Object regulatory;
        private int regulation() {
            String type="com.hkmc.regulation.IRegulationManager";
            try {
                if (regulatory==null) regulatory=DanpungStandard.VehicleInput.micom("REGULATION_SERVICE",type);
                return (Integer)observe(Class.forName(type), regulatory, REGULATION);
            } catch (Throwable unavailable) { regulatory=null; return -1; }
        }

        int read(Object service,int query) {
            try {
                // RegulationActivityManager.getStatus() returns 0 even on
                // Binder failure. Require an actual response for playout.
                if (query == REGULATION) return regulation();
                if (query == 7 && "com.android.soundsettings".equals(observe(service.getClass(), service, SOUND_SETTINGS)))
                    return 1;
                if (query < 0 || query > HELD) return -1;
                Object target = field(service, query);
                Object value = observe(target.getClass(), target, query);
                return Boolean.TRUE.equals(value) ? 1 : Boolean.FALSE.equals(value) ? 0 : -1;
            } catch (Throwable unavailable) { return -1; }
        }

        private static int staticInt(String className, String fieldName, int fallback) {
            try {
                Class<?> c = Class.forName(className);
                Field f = c.getField(fieldName);
                return f.getInt(null);
            } catch (Throwable ignored) {
                return fallback;
            }
        }

        public String prop(String key) {
            try {
                String v = SystemProperties.get(key, "");
                return v == null ? "" : v;
            } catch (Throwable ignored) {
                return "";
            }
        }

        public boolean postDelayed(Runnable task, long delayMs) {
            try {
                Handler h = handler();
                return h != null && h.postDelayed(task, delayMs);
            } catch (Throwable ignored) {
                return false;
            }
        }

        public void removeCallbacks(Runnable task) {
            if (task == null) return;
            try {
                Handler h = handler();
                if (h != null) h.removeCallbacks(task);
            } catch (Throwable ignored) {
            }
        }

        public int videoFocusProjected() {
            return staticInt("com.google.android.projection.protocol.VideoSink", "VIDEO_FOCUS_PROJECTED", 1);
        }

        public int audioFocusStateGain() {
            return staticInt("com.google.android.projection.protocol.GalReceiver", "AUDIO_FOCUS_STATE_GAIN", 1);
        }

        public boolean startMainActivity(Object service) {
            if (service == null) return false;
            try {
                long gen = currentGen();
                service.getClass().getMethod("startMainActivity").invoke(service);
                // One observation only. A failed diagnostic must never retry the launch.
                try { postDelayed(new Task(STAGE_CHECK_FRONT, service, gen, 600), 600); }
                catch (Throwable unavailable) { }
                return true;
            } catch (Throwable ignored) {
                return false;
            }
        }

        public int cancelTryGetAudioFocus(Object service) {
            try {
                Object afm = field(service, HELD);
                afm.getClass().getMethod("cancelTryGetAudioFocus").invoke(afm);
                return 0;
            } catch (Throwable unavailable) { return -1; }
        }

        // -1 is a call that failed. The policy treats it like any other refusal.
        public int requestAudioFocus(Object service) {
            try {
                Object afm = field(service, HELD);
                if (afm == null) return -1;
                Object r = afm.getClass().getMethod("requestAudioFocus").invoke(afm);
                return (r instanceof Integer) ? ((Integer) r).intValue() : -1;
            } catch (Throwable ignored) {
                return -1;
            }
        }

        public int setPhoneFocusState(Object service, int state, boolean unsolicited) {
            try {
                Object afm = field(service, HELD);
                afm.getClass().getMethod("setPhoneFocusState", Integer.TYPE, Boolean.TYPE)
                        .invoke(afm, Integer.valueOf(state), Boolean.valueOf(unsolicited));
                return 0;
            } catch (Throwable unavailable) { return -1; }
        }

        public boolean onStartMusicPlay(Object service) {
            if (service == null) return false;
            try {
                service.getClass().getMethod("onStartMusicPlay").invoke(service);
                return true;
            } catch (Throwable ignored) {
                return false;
            }
        }

        public int audioStartMode(Object audioSink) {
            try {
                Object gal = field(audioSink, RECEIVER);
                if (gal == null) return 0;
                Object mode = field(gal, START_MODE);
                return (mode instanceof Integer) ? ((Integer) mode).intValue() : 0;
            } catch (Throwable ignored) {
                return 0;
            }
        }

        public boolean laneLogOn() {
            try {
                return DanpungLog.metrics();
            } catch (Throwable ignored) {
                return false;
            }
        }

        public void noteAudio(String line) {
            try {
                DanpungLane.metric("aa", line);
            } catch (Throwable ignored) {
            }
        }
    }

    static final class Task implements Runnable {
        final int stage;
        final Object service;
        final long gen;
        final int delay;
        final long due;
        Task wakeup;
        // For the aaplay record. step is the last vehicle call made: 1 cancel, 2 request, 3 phone focus, 4 play.
        final long since = connectedAt;
        final int link = WirelessPolicy.decide(18,3,history[FACTS]);
        // 0..8 receiver receipt, 9..15 foreground observations, 16 trace.
        final int[] receipt={0,0,-1,-1,-1,-1,0,0,0,0,0,0,0,0,0,0,0};
        int next(int event,int value) {
            return (int)WirelessPolicy.evaluate(872,stage,event,value,receipt,0,0);
        }

        Task(int stage, Object service, long gen, int delay) {
            this.stage = stage;
            this.service = service;
            this.gen = gen;
            this.delay = delay;
            due = SystemClock.uptimeMillis() + delay;
        }

        public void run() {
            try {
                if (stage == STAGE_CHECK_FRONT) {
                    if (live(service, gen) && runtime.read(service,FRONT) == 1 && live(service, gen))
                        WirelessPolicy.trace(11, gen, 10);
                    return;
                }
                if (stage == STAGE_ENTER && delay == 0) {
                    runProjectedEntry(this);
                    return;
                }
                Runtime rt;
                Task other = null;
                synchronized (DanpungAutoProjection.class) {
                    if (reservation(this) == 0) return;
                    rt = runtime;
                    if (this == enterTask) {
                        other = wakeup;
                        enterTask = null;
                    } else {
                        other = this == playTask ? earlierTask : playTask;
                        playTask = earlierTask = null;
                    }
                }
                if (other != null) rt.removeCallbacks(other);
                try { execute(rt, this); }
                finally { if (stage == STAGE_PLAY || stage == STAGE_PLAY_RETRY) notePlay(rt, this); }
            } catch (Throwable ignored) { }
        }
    }

    private static volatile Runtime runtime = new Runtime();
    private static long aaSessionGen;
    private static int audioSeq;
    // d-wireless aa_project::session owns rejoin, media, publication and task commands.
    private static final int[] history = new int[11];
    private static final int FACTS=4;
    private static final int CLEAR=0, LEAVE=1, CONFIRM=4, DISMISS=5;
    private static final int OPEN=2, RETIRE=8, FORGET=16, KEEP_PEER=32;
    private static final int DISMISSED=2;
    private static long wirelessPeer, connectedAt;
    // Ephemeral, one handoff only. Never store a phone identifier or a media
    // title outside this process. Screen return and audio remain independent.
    private static boolean rejoin(int event, int arg, boolean same, long time) {
        return WirelessPolicy.evaluate(354, event, arg, same ? 1 : 0, history, time, 0) == 1;
    }

    private static final int VIDEO = 2, FOCUS = 4, PLAYING = 8, WIRELESS = 16, WIRED = 32, REQUESTED = 64;
    private static WeakReference<Object> active, disconnected;
    private static final ArrayList<WeakReference<Object>> retired = new ArrayList<WeakReference<Object>>();
    private static Task enterTask, playTask, earlierTask;

    private DanpungAutoProjection() { }

    static synchronized long currentGen() { return aaSessionGen; }

    private static int enabled(Runtime rt, String key) {
        return WirelessPolicy.autoOption(rt.prop(key));
    }

    private static boolean resumeOnly(Runtime rt) {
        return WirelessPolicy.decide(18,1,"1".equals(rt.prop(PROP_RESUME)) ? 1 : 0,
                "1".equals(rt.prop("sys.danpung.diag")) ? 1 : 0) == 1;
    }

    private static void cancelAll(Runtime rt, Task a, Task b, Task c) {
        if (a != null) {
            rt.removeCallbacks(a);
            if (a.wakeup != null) rt.removeCallbacks(a.wakeup);
        }
        if (b != null) rt.removeCallbacks(b);
        if (c != null) rt.removeCallbacks(c);
    }

    private static synchronized boolean live(Object service, long gen) {
        return aaSessionGen == gen && active != null && active.get() == service;
    }

    // GalReceiverService.getGpmStartMode() exists on both generations. Never infer it from Wi-Fi.
    private static int transport(Object service) {
        try {
            Object mode = service.getClass().getMethod("getGpmStartMode").invoke(service);
            int value = mode instanceof Integer ? ((Integer)mode).intValue() : 0;
            return Math.max(0, WirelessPolicy.decide(578, value));
        } catch (Throwable unknown) { return 0; }
    }

    // Both GPM generations expose the address of the wireless session at slot 2.
    // Keep it in this process only. Missing or placeholder values cannot match.
    private static long peer(Object service) {
        try {
            String value = (String) service.getClass().getMethod("getGpmBtAddress", Integer.TYPE)
                    .invoke(service, Integer.valueOf(2));
            String digits = WirelessPolicy.peerKey(value,1);
            return digits == null ? 0L : Long.parseLong(digits,16);
        } catch (Throwable unavailable) { return 0L; }
    }

    private static void publishLocked(int mask, int value) {
        int plan = (int)WirelessPolicy.evaluate(926,mask,value,0,history,aaSessionGen,0);
        if (plan < 0) return;
        if ((plan & 6) != 0) {
            String transport = (plan & 6) == 2 ? "wireless" : (plan & 6) == 4 ? "usb" : "unknown";
            try { SystemProperties.set("sys.danpung.aatr", transport); }
            catch (Throwable ignored) { }
        }
        try { WirelessPolicy.publish(2,aaSessionGen,history[FACTS]); }
        catch (Throwable ignored) { }
    }
    private static synchronized void observe(Object service, long gen, int mask, int facts) {
        if (live(service, gen)) publishLocked(mask,facts);
    }

    private static synchronized boolean autoAllowed(Task task) {
        if (!live(task.service, task.gen)) return false;
        boolean permit = (history[FACTS] & WIRELESS) == 0 || WirelessPolicy.permitsAuto(2, history[0]);
        return WirelessPolicy.decide(18,6,history[1],permit ? 1 : 0,task.stage) == 1;
    }

    /** autoAllowed() for a play attempt. It also keeps why the attempt ended. */
    private static boolean allowed(Task task) {
        boolean ok = autoAllowed(task);
        if (!ok) task.receipt[0] = live(task.service, task.gen) ? VETOED : SWITCHED;
        return ok;
    }

    // One numeric row for each way a play attempt ends, at most two in a connection. Never changes the attempt.
    private static void notePlay(Runtime rt, Task task) {
        try {
            if (!rt.laneLogOn()) return;
            long ms = SystemClock.uptimeMillis() - task.since;
            int[] r = task.receipt;
            String line = WirelessPolicy.line(23, (int)(task.gen & 0xffffffL), task.stage == STAGE_PLAY ? 1 : 2,
                    r[0], r[1], WirelessPolicy.decide(18,5,0,0,0,ms,0), task.link,
                    r[2], r[3], r[4], r[5]);
            if (line != null) rt.noteAudio(line);
        } catch (Throwable ignored) { }
    }

    private static void noteSwitched(Runtime rt, Task play, Task earlier) {
        Task task = play != null ? play : earlier;
        if (task == null) return;
        task.receipt[0] = SWITCHED;
        notePlay(rt, task);
    }

    // Locked. A Handler may still dispatch a removed message it already dequeued.
    // Java compares references only. Rust owns the post/withdraw/replace decision.
    private static int reservation(Task task) {
        int slot = WirelessPolicy.decide(18,0,WirelessPolicy.bits(task == enterTask,task == playTask,
                task == earlierTask, enterTask != null && enterTask.wakeup == task));
        return slot < 0 ? 0 : slot;
    }

    private static boolean projectedEntry(Task task) {
        return task != null && WirelessPolicy.decide(574, task.stage, history[FACTS], (history[1] & DISMISSED) != 0 ? 1 : 0, 0,
                SystemClock.uptimeMillis(), task.due) == 1;
    }

    // A veto is final. Only an actual refused launch may request a recheck.
    private static int openScreen(Runtime rt, Task task) {
        Object s = task.service;
        int before = signals(rt,s,1);
        int setting = enabled(rt,PROP_AUTOENTER);
        int front = rt.read(s,FRONT);
        boolean peer = task.stage == STAGE_ENTER || sameReturn(task);
        int blocked = WirelessPolicy.decide(572,before,signals(rt,s,1));
        if (WirelessPolicy.decide(577,task.stage,setting,allowed(task) ? 1 : 0,
                blocked,front,peer ? 0 : 1) != 1) return 0;
        WirelessPolicy.trace(11,task.gen,9);
        if (rt.startMainActivity(s)) return 1;
        WirelessPolicy.trace(11,task.gen,12);
        return WirelessPolicy.decide(13,STAGE_RETURN,1);
    }

    private static void runProjectedEntry(Task wakeup) {
        Runtime rt;
        Task original;
        synchronized (DanpungAutoProjection.class) {
            original = enterTask;
            if (original == null || original.wakeup != wakeup || !projectedEntry(original)
                    || !autoAllowed(original)) return;
            rt = runtime;
        }
        // The ordinary deadline remains armed if the hint was premature, lost or rejected.
        int action = readiness(rt, original);
        if (action != 1) {
            if (original.stage == STAGE_RETURN && action <= 0) dismissReturn(rt, original.gen);
            return;
        }
        if (original.stage == STAGE_RETURN && !sameReturn(original)) return;
        synchronized (DanpungAutoProjection.class) {
            if (enterTask != original || !projectedEntry(original) || !autoAllowed(original)) return;
            enterTask = null;
        }
        if (openScreen(rt, original) != 1) {
            synchronized (DanpungAutoProjection.class) {
                if (autoAllowed(original) && enterTask == null) {
                    enterTask = original;
                    return;
                }
            }
        }
        rt.removeCallbacks(original);
    }

    // Keep the original deadline until the Handler accepts an earlier one. Never post under the lock.
    private static void post(Runtime rt, Task task) {
        if (task == null) return;
        synchronized (DanpungAutoProjection.class) {
            if (reservation(task) == 0) return;
        }
        boolean sent = false;
        try { sent = rt.postDelayed(task, task.delay); } catch (Throwable ignored) { }
        Task remove = null;
        synchronized (DanpungAutoProjection.class) {
            switch (WirelessPolicy.decide(576, reservation(task), sent ? 1 : 0)) {
                case 1: remove = task; break;
                case 2: enterTask = null; break;
                case 3: playTask = null; break;
                case 4: earlierTask = null; break;
                case 5: remove = playTask; playTask = task; earlierTask = null; break;
                case 6: enterTask.wakeup = null; break;
                default: break;
            }
        }
        if (remove != null) rt.removeCallbacks(remove);
    }

    // Identity is local to GalReceiverService. Do not pass Android objects or device keys to Rust.
    private static int owner(Object service) {
        if (active != null && active.get() == service) return 1;
        for (int i = retired.size() - 1; i >= 0; i--) {
            Object old = retired.get(i).get();
            if (old == null) retired.remove(i);
            else if (old == service) return 3;
        }
        return active == null || active.get() == null ? 0 : 2;
    }

    // ConnectionHandler has just checked the real foreground Activity. The
    // later status notification can arrive after the OEM has gone home.
    public static void beforeWirelessLeave(Object service, boolean wasForeground) {
        try {
            long gen;
            Runtime rt;
            synchronized (DanpungAutoProjection.class) {
                gen = aaSessionGen;
                if (service == null || !live(service, gen) || (history[FACTS] & WIRELESS) == 0) return;
                wirelessPeer = 0;
                rejoin(CLEAR, 1, false, 0);
                rt = runtime;
            }
            dismissReturn(rt, gen);
            if (!wasForeground) return;
            long previous = peer(service);
            if (previous == 0L) return;
            boolean resume = resumeOnly(rt);
            int facts = resume ? WirelessPolicy.bits(true, enabled(rt, PROP_AUTOPLAY) == 1,
                    rt.read(service,MUSIC)==1, rt.read(service,HELD)==1, aaAudioSource(service)) : 0;
            synchronized (DanpungAutoProjection.class) {
                if (live(service, gen) && rejoin(LEAVE, facts, false, SystemClock.elapsedRealtime()))
                    wirelessPeer = previous;
            }
        } catch (Throwable ignored) { }
    }

    public static void onGpmStatus(Object service, int status) {
        try {
            if (service == null) return;
            Runtime rt;
            long gen;
            long previous = 0L;
            Task a, b, c, off = null;
            int action;
            synchronized (DanpungAutoProjection.class) {
                int prior = WirelessPolicy.bits(disconnected!=null,disconnected!=null && disconnected.get()==service);
                action=(int)WirelessPolicy.evaluate(925,status,owner(service),prior,history,SystemClock.elapsedRealtime(),0);
                if (action==0) return;
                if (action==1) { publishLocked(0,0); return; }
                if (action>0 && (action&OPEN)!=0) {
                    if ((action&RETIRE)!=0) retired.add(active);
                    if ((action&FORGET)!=0) retired.add(disconnected);
                    if ((action&KEEP_PEER)!=0) previous=wirelessPeer;
                    connectedAt=SystemClock.uptimeMillis();
                    wirelessPeer=0;
                    disconnected=null;
                    active=new WeakReference<Object>(service);
                } else {
                    if (action<0 || (action&KEEP_PEER)==0) wirelessPeer=0;
                    if (active!=null) disconnected=active;
                    active=null;
                }
                rt=runtime;
                gen=++aaSessionGen;
                kr.danpung.dnative.DAaBridge.event(230,0,0);
                if (active==null) publishLocked(127,0);
                a = enterTask; b = playTask; c = earlierTask;
                enterTask = playTask = earlierTask = null;
            }
            cancelAll(rt, a, b, c);
            noteSwitched(rt, b, c);
            if (action<0 || (action&OPEN)==0) return;
            // OEM calls may re-enter with a video or terminal event before the mode is known.
            int mode = transport(service);
            long current = previous != 0L && mode == WIRELESS ? peer(service) : 0L;
            synchronized (DanpungAutoProjection.class) {
                if (!live(service, gen)) return;
                if (rejoin(CONFIRM,0,current != 0 && current == previous,0)) wirelessPeer = current;
                publishLocked(WIRELESS|WIRED,mode);
            }
            int enter = enabled(rt, PROP_AUTOENTER), play = enabled(rt, PROP_AUTOPLAY);
            synchronized (DanpungAutoProjection.class) {
                int identity=WirelessPolicy.bits(previous!=0,current!=0 && previous==current);
                if (!live(service,gen) || WirelessPolicy.evaluate(927,enter,play,identity,history,0,0)!=1) return;
                int enterMs=history[7], playMs=history[8], stage=history[9];
                if (stage == STAGE_RETURN) WirelessPolicy.trace(11, gen, 2);
                if (history[10] != 0) WirelessPolicy.trace(11, gen, 3);
                a = enterTask = enterMs>0 ? new Task(stage,service,gen,enterMs) : null;
                b = playTask = playMs>0 ? new Task(STAGE_PLAY,service,gen,playMs) : null;
                if (playMs==0) off = new Task(STAGE_PLAY,service,gen,0);
            }
            if (off != null) {
                off.receipt[0] = OFF;
                notePlay(rt, off);
            }
            post(rt, a);
            post(rt, b);
            // A focus callback can arrive inside the mode or settings reads above.
            accelerateProjection(rt, service, gen);
        } catch (Throwable ignored) { }
    }

    public static void onVideoFocusMode(Object service, int mode) {
        try {
            Runtime rt;
            long generation;
            synchronized (DanpungAutoProjection.class) {
                generation = aaSessionGen;
                if (service == null || !live(service, generation)) return;
                rt = runtime;
            }
            int projected = rt.videoFocusProjected();
            observe(service, generation, VIDEO, mode == projected ? VIDEO : 0);
            if (mode == projected) accelerateProjection(rt, service, generation);
            else dismissReturn(rt, generation);
        } catch (Throwable ignored) { }
    }

    /** Only an existing automatic request may wake. A phone hint cannot
     * manufacture video focus, launch a new request, or start music. */
    static void criticalUi(Object service,long generation,int action) {
        Runtime rt;
        Task cancelled=null, wake=null;
        synchronized (DanpungAutoProjection.class) {
            if (service == null || !live(service, generation)) return;
            rt = runtime;
            Task slot = enterTask != null && enterTask.wakeup == null ? enterTask : null;
            int effect = (int)WirelessPolicy.evaluate(579, action, slot == null ? 0 : slot.stage,
                    history[FACTS], history, SystemClock.uptimeMillis(), slot == null ? 0 : slot.due);
            if (effect==1) {
                cancelled=enterTask;
                enterTask=null;
            } else if (effect==2) {
                wake=enterTask.wakeup=new Task(STAGE_ENTER,service,aaSessionGen,0);
            }
        }
        cancelAll(rt,cancelled,null,null);
        post(rt,wake);
    }

    static int[] parkingSample(Object service,DanpungStandard.VehicleInput car,int epoch) {
        return new int[]{epoch,car.speed(),car.park(),car.read(2),car.read(3),runtime.read(service,Runtime.REGULATION)};
    }

    static void readDisplay(Object service,long gen,int[] row) {
        Runtime rt=runtime;
        if (!live(service,gen)) { row[2]=row[3]=-1; return; }
        sample(rt,service,1,row,6);
        row[2]=rt.read(service,Runtime.REGULATION);
        row[4]=rt.read(service,FRONT);
        sample(rt,service,1,row,13);
        row[3]=live(service,gen) ? 1 : -1;
    }

    private static void dismissReturn(Runtime rt, long gen) {
        Task pending;
        synchronized (DanpungAutoProjection.class) {
            if (aaSessionGen != gen) return;
            pending = enterTask;
            if (!rejoin(DISMISS, pending == null ? 0 : pending.stage,false,0)) return;
            enterTask = null;
        }
        cancelAll(rt, pending, null, null);
    }

    private static void accelerateProjection(Runtime rt, Object service, long generation) {
        Task wake = null, original;
        int video;
        synchronized (DanpungAutoProjection.class) {
            video = history[FACTS] & VIDEO;
            if (!live(service, generation) || video == 0) return;
            if (enterTask != null && enterTask.wakeup == null && projectedEntry(enterTask))
                wake = enterTask.wakeup = new Task(STAGE_ENTER, service, generation, 0);
            original = playTask;
        }
        post(rt, wake);
        if (original == null || original.stage != STAGE_PLAY || original.service != service) return;
        int delay = WirelessPolicy.decide(11, video, VIDEO, enabled(rt, PROP_AUTOPLAY),
                0, SystemClock.uptimeMillis(), original.due);
        if (delay <= 0) return;
        Task earlier;
        synchronized (DanpungAutoProjection.class) {
            if (playTask != original || earlierTask != null || (history[FACTS] & VIDEO) == 0) return;
            earlier = earlierTask = new Task(STAGE_PLAY, service, original.gen, delay);
        }
        post(rt, earlier);
    }

    public static void onServiceDestroy(Object service) {
        try {
            Runtime rt;
            Task a, b, c;
            synchronized (DanpungAutoProjection.class) {
                int relation = owner(service);
                if (disconnected != null && disconnected.get() == service) {
                    disconnected = null;
                    wirelessPeer = 0;
                    rejoin(CLEAR,0,false,0);
                }
                if (service != null && relation != 3) retired.add(new WeakReference<Object>(service));
                if (service != null && relation != 1) return;
                rt = runtime;
                aaSessionGen++;
                active = null;
                wirelessPeer = 0;
                rejoin(CLEAR,0,false,0);
                kr.danpung.dnative.DAaBridge.event(230,0,0);
                publishLocked(127,0);
                a = enterTask; b = playTask; c = earlierTask;
                enterTask = playTask = earlierTask = null;
            }
            cancelAll(rt, a, b, c);
            noteSwitched(rt, b, c);
        } catch (Throwable ignored) { }
    }

    private static void sample(Runtime rt,Object s,int kind,int[] values,int at) {
        values[at+0]=rt.read(s,0);
        values[at+1]=rt.read(s,1);
        values[at+4]=rt.read(s,4);
        if (kind!=0) {
            values[at+2]=rt.read(s,2);
            values[at+3]=rt.read(s,3);
            values[at+5]=rt.read(s,5);
            values[at+6]=rt.read(s,6);
            if (kind==2) values[at+7]=rt.read(s,7);
        }
    }

    private static int signals(Runtime rt, Object s, int kind) {
        int[] values=new int[8];
        sample(rt,s,kind,values,0);
        return (int)WirelessPolicy.evaluate(873,kind,0,0,values,0,0);
    }

    public static boolean mediaPopupActive(Object service) {
        try {
            if (service == null) return false;
            long gen = currentGen();
            Runtime rt = runtime;
            if (!live(service,gen)) return false;
            int facts = signals(rt,service,0);
            Object mode = Runtime.field(service, Runtime.MODE);
            int current = ((Integer) mode.getClass().getMethod("getCurrentMode").invoke(mode)).intValue();
            boolean focused = rt.read(service,HELD)==1;
            observe(service, gen, FOCUS, focused ? FOCUS : 0);
            facts = WirelessPolicy.decide(572,facts,signals(rt,service,0));
            return live(service,gen) && WirelessPolicy.decide(16, facts, current, focused ? 1 : 0) == 1;
        } catch (Throwable unavailable) {
            return false;
        }
    }

    private static int readiness(Runtime rt, Task task) {
        Object s = task.service;
        boolean screen = task.stage == STAGE_ENTER || task.stage >= STAGE_RETURN;
        int before = signals(rt,s,screen ? 1 : 2);
        int[] row = task.receipt;
        row[9] = rt.read(s,screen ? FRONT : MUSIC);
        row[11] = enabled(rt,screen ? PROP_AUTOENTER : PROP_AUTOPLAY);
        boolean resume = !screen && resumeOnly(rt);
        if (resume) {
            synchronized (DanpungAutoProjection.class) { row[13] = history[1]; }
            row[14] = sameReturn(task) ? 1 : 0;
            row[15] = aaAudioSource(s) ? 1 : 0;
        }
        row[12] = row[7] != 0 ? rt.read(s,HELD) : 0;
        row[10] = screen ? row[9] : rt.read(s,MUSIC);
        if (!screen && row[10]>=0) observe(s,task.gen,PLAYING,row[10]==1 ? PLAYING : 0);
        int action=(int)WirelessPolicy.evaluate(872,task.stage,0,resume?1:0,row,before,signals(rt,s,screen ? 1 : 2));
        if (screen && action >= 0) WirelessPolicy.trace(11, task.gen, row[16]);
        return action;
    }

    private static boolean sameReturn(Task task) {
        if (transport(task.service) != WIRELESS) return false;
        long current = peer(task.service);
        synchronized (DanpungAutoProjection.class) {
            return WirelessPolicy.decide(575, (history[1] & DISMISSED) != 0 ? 1 : 0, current != 0L ? 1 : 0,
                    current == wirelessPeer ? 1 : 0, autoAllowed(task) ? 1 : 0) == 1;
        }
    }

    // Use the vehicle's current source, not the most recently visible screen.
    private static boolean aaAudioSource(Object service) {
        try {
            Object manager = Runtime.field(service, Runtime.MODE);
            Object value = manager.getClass().getMethod("getCurrentMode").invoke(manager);
            return value instanceof Integer && WirelessPolicy.decide(18,2,(Integer)value) == 1;
        } catch (Throwable unavailable) { return false; }
    }

    // Native transitions select each next call. The Handler only holds
    // the actual service, its focus constant and the posted task objects.
    private static void execute(Runtime rt, Task task) {
        Object s=task.service;
        long gen=task.gen;
        int action=0, gain=0;
        while (allowed(task)) {
            if (action==0) action=readiness(rt,task);
            if (action<=0 || !allowed(task)) return;
            if (task.stage>=STAGE_RETURN && !sameReturn(task)) return;
            switch (action) {
                case 1:
                    action=openScreen(rt,task);
                    if (task.stage!=STAGE_RETURN || action<=1) return;
                    break;
                case CANCEL:
                    action=task.next(CANCEL,rt.cancelTryGetAudioFocus(s));
                    continue;
                case REQUEST:
                    action=task.next(REQUEST,rt.requestAudioFocus(s));
                    continue;
                case READ_FOCUS:
                    int held=rt.read(s,HELD), music=rt.read(s,MUSIC);
                    action=task.next(READ_FOCUS,music<0 ? 4 : WirelessPolicy.bits(held==1,music==1));
                    if (music>=0) observe(s,gen,FOCUS | PLAYING,task.receipt[8]);
                    if (action<=0) return;
                    continue;
                case GAIN:
                    gain=rt.audioFocusStateGain();
                    action=task.next(GAIN,0);
                    continue;
                case HANDOFF:
                    action=task.next(HANDOFF,rt.setPhoneFocusState(s,gain,true));
                    continue;
                case START:
                    task.next(START,rt.onStartMusicPlay(s) ? 1 : 0);
                    observe(s,gen,REQUESTED,task.receipt[8] & REQUESTED);
                    return;
                default: break;
            }
            Task retry;
            synchronized (DanpungAutoProjection.class) {
                if (!allowed(task)) return;
                if (task.stage==STAGE_RETURN) {
                    if ((history[1]&DISMISSED)!=0 || enterTask!=null) return;
                    retry=enterTask=new Task(STAGE_RETURN_LAST,s,gen,action);
                } else retry=playTask=new Task(STAGE_PLAY_RETRY,s,gen,action);
            }
            post(rt,retry);
            return;
        }
    }

    private static int frames(int startMode, int serviceId, int stockFrames, int[] sample) {
        int value = (int)WirelessPolicy.evaluate(874,startMode,serviceId,stockFrames,sample,0,0);
        return value < 0 ? stockFrames : value;
    }

    private static int[] buffer(String value) {
        int n=value==null || value.length()>5 ? 0 : value.length();
        int[] sample=new int[1+n];
        for (int i=0;i<n;i++) sample[i+1]=value.charAt(i);
        return sample;
    }

    public static int aaAudioFrames(Object audioSink, int serviceId, int stockFrames) {
        try {
            Runtime rt = runtime;
            int startMode = rt.audioStartMode(audioSink);
            int[] sample=buffer(rt.prop(PROP_AA_BUFFER));
            int chosen=frames(startMode,serviceId,stockFrames,sample);
            if (rt.laneLogOn()) {
                int n;
                synchronized (DanpungAutoProjection.class) {
                    n = audioSeq = WirelessPolicy.nextSequence(audioSeq,99999999);
                }
                String line = WirelessPolicy.line(24, n, serviceId, startMode, chosen, 0, sample[0]);
                if (line != null) rt.noteAudio(line);
            }
            return chosen;
        } catch (Throwable ignored) {
            return stockFrames;
        }
    }
}
