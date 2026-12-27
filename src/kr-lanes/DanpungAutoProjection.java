package kr.danpung;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.SystemProperties;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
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
    // aaplay results. Records only, nothing reads them back. 0 means the play call or the attempt itself failed.
    // VETOED is a live session without permission: a new or stopped ignition cycle, or a handover to CarPlay.
    private static final int SENT = 1, ALREADY = 2, OFF = 3, NOT_RESUMED = 4, SWITCHED = 5, VETOED = 6,
            BLOCKED_RETRY = 7, BLOCKED = 8, REFUSED_RETRY = 9, REFUSED = 10;
    // Fifteen minutes away, plus up to a minute for the wireless handshake.
    private static final long RETURN_WINDOW_MS = 960000L;

    public interface Runtime {
        String prop(String key);
        boolean postDelayed(Runnable task, long delayMs);
        void removeCallbacks(Runnable task);
        int videoFocusProjected();
        int audioFocusStateGain();
        boolean isGpmActivated(Object service);
        boolean isPowerOff(Object service);
        boolean isDisplayOff(Object service);
        boolean isRearViewOn(Object service);
        boolean isModemCalling(Object service);
        boolean isSosActive(Object service);
        boolean isConfirmDismissed(Object service);
        boolean isGpmForeground(Object service);
        boolean isSoundSettingsFocused(Object service);
        boolean isMediaPlaying(Object service);
        boolean startMainActivity(Object service);
        void cancelTryGetAudioFocus(Object service);
        int requestAudioFocus(Object service);
        boolean hasAudioFocus(Object service);
        void setPhoneFocusState(Object service, int state, boolean unsolicited);
        /** false when the vehicle call threw or does not exist. Only the aaplay record uses it. */
        boolean onStartMusicPlay(Object service);
        int audioStartMode(Object audioSink);
        boolean laneLogOn();
        void noteAudio(String line);
    }

    static final class ReflectRuntime implements Runtime {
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

        private static Object field(Object target, String name) throws Exception {
            if (target == null) return null;
            Field f = target.getClass().getDeclaredField(name);
            f.setAccessible(true);
            return f.get(target);
        }

        private static boolean callBool(Object target, String name, boolean fallback) {
            if (target == null) return fallback;
            try {
                Method m = target.getClass().getMethod(name);
                Object r = m.invoke(target);
                return (r instanceof Boolean) ? ((Boolean) r).booleanValue() : fallback;
            } catch (Throwable ignored) {
                return fallback;
            }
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

        public boolean isGpmActivated(Object service) {
            return callBool(service, "isGpmActivated", false);
        }

        public boolean isPowerOff(Object service) {
            return callBool(service, "isPowerOff", true);
        }

        public boolean isDisplayOff(Object service) {
            return callBool(service, "isDisplayOff", true);
        }

        public boolean isRearViewOn(Object service) {
            try {
                Object mm = field(service, "mModeManager");
                return callBool(mm, "isRearViewOn", true);
            } catch (Throwable ignored) {
                return true;
            }
        }

        public boolean isModemCalling(Object service) {
            try {
                Object u = field(service, "mUtils");
                return callBool(u, "cr", true);
            } catch (Throwable ignored) {
                return true;
            }
        }

        public boolean isSosActive(Object service) {
            try {
                Object u = field(service, "mUtils");
                return callBool(u, "cB", true);
            } catch (Throwable ignored) {
                return true;
            }
        }

        public boolean isConfirmDismissed(Object service) {
            try {
                Object u = field(service, "mUtils");
                return callBool(u, "bD", false);
            } catch (Throwable ignored) {
                return false;
            }
        }

        public boolean isGpmForeground(Object service) {
            try {
                Object u = field(service, "mUtils");
                return callBool(u, "cd", false);
            } catch (Throwable ignored) {
                return false;
            }
        }

        public boolean isSoundSettingsFocused(Object service) {
            if (service == null) return true;
            try {
                Object pkg = service.getClass().getMethod("hasAudioFocusPackageNameFromAudioFocusManager").invoke(service);
                if ("com.android.soundsettings".equals(pkg)) return true;
            } catch (Throwable ignored) {
                return true;
            }
            try {
                Object u = field(service, "mUtils");
                return callBool(u, "dO", true);
            } catch (Throwable ignored) {
                return true;
            }
        }

        public boolean isMediaPlaying(Object service) {
            try {
                Object info = field(service, "mMediaPlaybackInfo");
                return callBool(info, "isMediaPlaying", false);
            } catch (Throwable ignored) {
                return false;
            }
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

        public void cancelTryGetAudioFocus(Object service) {
            try {
                Object afm = field(service, "mAudioFocusManager");
                if (afm != null) afm.getClass().getMethod("cancelTryGetAudioFocus").invoke(afm);
            } catch (Throwable ignored) {
            }
        }

        // -1 is a call that failed. The policy treats it like any other refusal.
        public int requestAudioFocus(Object service) {
            try {
                Object afm = field(service, "mAudioFocusManager");
                if (afm == null) return -1;
                Object r = afm.getClass().getMethod("requestAudioFocus").invoke(afm);
                return (r instanceof Integer) ? ((Integer) r).intValue() : -1;
            } catch (Throwable ignored) {
                return -1;
            }
        }

        public boolean hasAudioFocus(Object service) {
            try {
                Object afm = field(service, "mAudioFocusManager");
                return callBool(afm, "hasAudioFocus", false);
            } catch (Throwable ignored) {
                return false;
            }
        }

        public void setPhoneFocusState(Object service, int state, boolean unsolicited) {
            try {
                Object afm = field(service, "mAudioFocusManager");
                if (afm == null) return;
                afm.getClass().getMethod("setPhoneFocusState", Integer.TYPE, Boolean.TYPE)
                        .invoke(afm, Integer.valueOf(state), Boolean.valueOf(unsolicited));
            } catch (Throwable ignored) {
            }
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
                Object gal = field(audioSink, "mGalReceiver");
                if (gal == null) return 0;
                Object mode = field(gal, "mGpmStartMode");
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
        final int link = (sessionFacts & WIRELESS) != 0 ? 1 : (sessionFacts & WIRED) != 0 ? 2 : 0;
        int result, step, guard = -1, focus = -1, held = -1, playing = -1;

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
                    if (live(service, gen) && runtime.isGpmForeground(service) && live(service, gen))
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
                    if (!pending(this)) return;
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

    private static final Runtime DEFAULT_RUNTIME = new ReflectRuntime();
    private static volatile Runtime runtime = DEFAULT_RUNTIME;
    private static long aaSessionGen;
    private static long observedGeneration;
    private static int audioSeq;
    private static int sessionFacts;
    private static int sessionPower;
    private static long wirelessPeer, leftAt, connectedAt;
    // Ephemeral, one handoff only. Never store a phone identifier or a media
    // title outside this process. Screen return and audio remain independent.
    private static boolean departedPlaying, resumePlaying;
    private static boolean dismissed;
    private static final int ACTIVE = 1, VIDEO = 2, FOCUS = 4, PLAYING = 8, WIRELESS = 16, WIRED = 32, REQUESTED = 64;
    private static WeakReference<Object> active, disconnected;
    private static final ArrayList<WeakReference<Object>> retired = new ArrayList<WeakReference<Object>>();
    private static Task enterTask, playTask, earlierTask;

    private DanpungAutoProjection() { }

    static void useRuntime(Runtime custom) {
        Runtime prev;
        Task a, b, c;
        synchronized (DanpungAutoProjection.class) {
            prev = runtime;
            runtime = custom == null ? DEFAULT_RUNTIME : custom;
            aaSessionGen++;
            active = disconnected = null;
            wirelessPeer = leftAt = 0L;
            departedPlaying = resumePlaying = false;
            dismissed = false;
            sessionFacts = 0;
            retired.clear();
            a = enterTask; b = playTask; c = earlierTask;
            enterTask = playTask = earlierTask = null;
        }
        cancelAll(prev, a, b, c);
    }

    static synchronized long currentGen() { return aaSessionGen; }

    private static int enabled(Runtime rt, String key) {
        return "0".equals(rt.prop(key)) ? 0 : 1;
    }

    private static boolean resumeOnly(Runtime rt) {
        return "1".equals(rt.prop(PROP_RESUME)) && "1".equals(rt.prop("sys.danpung.diag"));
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
            return Integer.valueOf(2).equals(mode) ? WIRELESS : Integer.valueOf(1).equals(mode) ? WIRED : 0;
        } catch (Throwable unknown) { return 0; }
    }

    // Both GPM generations expose the address of the wireless session at slot 2.
    // Keep it in this process only. Missing or placeholder values cannot match.
    private static long peer(Object service) {
        try {
            String value = (String) service.getClass().getMethod("getGpmBtAddress", Integer.TYPE)
                    .invoke(service, Integer.valueOf(2));
            if (value == null || value.length() != 17 && value.length() != 12) return 0L;
            long result = 0L;
            for (int i = 0; i < value.length(); i++) {
                char c = value.charAt(i);
                if (value.length() == 17 && i % 3 == 2) {
                    if (c != ':') return 0L;
                } else {
                    int digit = Character.digit(c, 16);
                    if (c > 127 || digit < 0) return 0L;
                    result = (result << 4) | digit;
                }
            }
            return result == 0xffffffffffffL || result == 0x020000000000L ? 0L : result;
        } catch (Throwable unavailable) { return 0L; }
    }

    private static void publishLocked(int facts) {
        boolean changed = observedGeneration != aaSessionGen || sessionFacts != facts;
        int transportMask = ACTIVE | WIRELESS | WIRED;
        if (observedGeneration != aaSessionGen || (sessionFacts & transportMask) != (facts & transportMask)) {
            // Diagnostics must never infer a cable just because the AP went away.
            String transport = "unknown";
            if ((facts & transportMask) == (ACTIVE | WIRELESS)) transport = "wireless";
            if ((facts & transportMask) == (ACTIVE | WIRED)) transport = "usb";
            try { SystemProperties.set("sys.danpung.aatr", transport); }
            catch (Throwable ignored) { }
        }
        observedGeneration = aaSessionGen;
        sessionFacts = facts;
        try {
            if (changed || WirelessPolicy.needsResync(2)) WirelessPolicy.publish(2, aaSessionGen, facts);
        } catch (Throwable ignored) { }
    }

    private static synchronized void observe(Object service, long gen, int mask, int facts) {
        if (live(service, gen) && (sessionFacts & ACTIVE) != 0)
            publishLocked((sessionFacts - (sessionFacts & mask)) | facts);
    }

    private static synchronized boolean autoAllowed(Object service, long gen) {
        if (!live(service, gen)) return false;
        return (sessionFacts & WIRELESS) == 0 || WirelessPolicy.permitsAuto(2, sessionPower);
    }

    /** autoAllowed() for a play attempt. It also keeps why the attempt ended. */
    private static boolean allowed(Task task) {
        boolean ok = autoAllowed(task.service, task.gen);
        if (!ok) task.result = live(task.service, task.gen) ? VETOED : SWITCHED;
        return ok;
    }

    // One numeric row for each way a play attempt ends, at most two in a connection. Never changes the attempt.
    private static void notePlay(Runtime rt, Task task) {
        try {
            if (!rt.laneLogOn()) return;
            long ms = SystemClock.uptimeMillis() - task.since;
            rt.noteAudio("aaplay v=1 gen=" + (task.gen & 0xffffffL) + " try=" + (task.stage == STAGE_PLAY ? 1 : 2)
                    + " res=" + task.result + " step=" + task.step
                    + " ms=" + (ms < 0L ? 0L : ms > 999999L ? 999999L : ms) + " wl=" + task.link
                    + " guard=" + task.guard + " focus=" + task.focus + " held=" + task.held + " play=" + task.playing);
        } catch (Throwable ignored) { }
    }

    private static void noteSwitched(Runtime rt, Task play, Task earlier) {
        Task task = play != null ? play : earlier;
        if (task == null) return;
        task.result = SWITCHED;
        notePlay(rt, task);
    }

    // Locked. A Handler may still dispatch a removed message it already dequeued.
    private static boolean pending(Task task) {
        return task == enterTask || task == playTask || task == earlierTask
                || (enterTask != null && task == enterTask.wakeup);
    }

    // Locked. Before and after the OEM calls, require the same pending wireless entry.
    private static boolean projectedEntry(Task task) {
        return task != null && task.stage != STAGE_RETURN_LAST && (task.stage != STAGE_RETURN || !dismissed)
                && WirelessPolicy.decide(17, sessionFacts, 0, 0, 0,
                SystemClock.uptimeMillis(), task.due) == 1;
    }

    private static boolean openScreen(Runtime rt, Task task) {
        WirelessPolicy.trace(11, task.gen, 9);
        boolean accepted = rt.startMainActivity(task.service);
        if (!accepted) WirelessPolicy.trace(11, task.gen, 12);
        return accepted;
    }

    private static void runProjectedEntry(Task wakeup) {
        Runtime rt;
        Task original;
        synchronized (DanpungAutoProjection.class) {
            original = enterTask;
            if (original == null || original.wakeup != wakeup || !projectedEntry(original)
                    || !autoAllowed(original.service, original.gen)) return;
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
            if (enterTask != original || !projectedEntry(original) || !autoAllowed(original.service, original.gen)) return;
            enterTask = null;
        }
        if (!openScreen(rt, original)) {
            synchronized (DanpungAutoProjection.class) {
                if (live(original.service, original.gen) && enterTask == null) {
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
            if (!pending(task)) return;
        }
        boolean sent = false;
        try { sent = rt.postDelayed(task, task.delay); } catch (Throwable ignored) { }
        Task remove = null;
        synchronized (DanpungAutoProjection.class) {
            if (!pending(task)) {
                if (sent) remove = task;
            } else if (!sent) {
                if (task == enterTask) enterTask = null;
                if (task == earlierTask) earlierTask = null;
                if (task == playTask) playTask = null;
            } else if (task == earlierTask) {
                remove = playTask;
                playTask = task;
                earlierTask = null;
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
                if (service == null || !live(service, gen) || (sessionFacts & WIRELESS) == 0) return;
                wirelessPeer = leftAt = 0L;
                departedPlaying = resumePlaying = false;
                rt = runtime;
            }
            dismissReturn(rt, gen);
            if (!wasForeground) return;
            long previous = peer(service);
            boolean playing = previous != 0L && resumeOnly(rt) && enabled(rt, PROP_AUTOPLAY) == 1
                    && rt.isMediaPlaying(service) && rt.hasAudioFocus(service) && aaAudioSource(service);
            synchronized (DanpungAutoProjection.class) {
                if (previous != 0L && live(service, gen)) {
                    wirelessPeer = previous;
                    leftAt = SystemClock.elapsedRealtime();
                    departedPlaying = playing;
                }
            }
        } catch (Throwable ignored) { }
    }

    public static void onGpmStatus(Object service, int status) {
        try {
            if (service == null) return;
            boolean available = WirelessPolicy.available();
            Runtime rt;
            long gen;
            long previous = 0L;
            Task a, b, c, off = null;
            int action;
            synchronized (DanpungAutoProjection.class) {
                int relation = owner(service);
                action = available ? WirelessPolicy.decide(10, status, relation, 0, 0, 0L, 0L) : -1;
                if (action == 0) {
                    if (relation == 1 && sessionFacts != 0) publishLocked(sessionFacts);
                    return;
                }
                // The same service may reconnect after an END. A different service retires its callbacks.
                if (action == 2) {
                    if (relation == 2) retired.add(active);
                    int cycle = WirelessPolicy.powerCycle();
                    if (disconnected != null && disconnected.get() == service && leftAt > 0L) {
                        long age = SystemClock.elapsedRealtime() - leftAt;
                        if (age >= 0L && age <= RETURN_WINDOW_MS && cycle >= 0
                                && sessionPower == cycle) previous = wirelessPeer;
                    }
                    sessionPower = cycle;
                    connectedAt = SystemClock.uptimeMillis();
                    resumePlaying = previous != 0L && departedPlaying;
                    departedPlaying = false;
                    wirelessPeer = leftAt = 0L;
                    dismissed = false;
                    if (disconnected != null && disconnected.get() != service) retired.add(disconnected);
                    disconnected = null;
                } else if (active != null) {
                    if (action != 1 || leftAt <= 0L) wirelessPeer = leftAt = 0L;
                    disconnected = active;
                }
                rt = runtime;
                gen = ++aaSessionGen;
                active = action == 2 ? new WeakReference<Object>(service) : null;
                if (active == null) publishLocked(0);
                else sessionFacts = ACTIVE;
                a = enterTask; b = playTask; c = earlierTask;
                enterTask = playTask = earlierTask = null;
            }
            cancelAll(rt, a, b, c);
            noteSwitched(rt, b, c);
            if (action != 2) return;
            // OEM calls may re-enter with a video or terminal event before the mode is known.
            int mode = transport(service);
            long current = previous != 0L && mode == WIRELESS ? peer(service) : 0L;
            synchronized (DanpungAutoProjection.class) {
                if (!live(service, gen)) return;
                if (current == previous && !dismissed) wirelessPeer = current;
                else resumePlaying = false;
                publishLocked(sessionFacts | mode);
            }
            int enter = WirelessPolicy.decide(13, STAGE_ENTER, enabled(rt, PROP_AUTOENTER), 0, 0, 0L, 0L);
            int play = WirelessPolicy.decide(13, STAGE_PLAY, enabled(rt, PROP_AUTOPLAY), 0, 0, 0L, 0L);
            synchronized (DanpungAutoProjection.class) {
                if (!live(service, gen)) return;
                int stage = previous != 0L && previous == current ? STAGE_RETURN : STAGE_ENTER;
                if (stage == STAGE_RETURN) WirelessPolicy.trace(11, gen, 2);
                if (enter <= 0) WirelessPolicy.trace(11, gen, 3);
                a = enterTask = enter > 0 && (stage != STAGE_RETURN || !dismissed)
                        ? new Task(stage, service, gen, enter) : null;
                b = playTask = play > 0 ? new Task(STAGE_PLAY, service, gen, play) : null;
                if (play == 0) off = new Task(STAGE_PLAY, service, gen, 0);
            }
            if (off != null) {
                off.result = OFF;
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

    private static void dismissReturn(Runtime rt, long gen) {
        Task pending;
        synchronized (DanpungAutoProjection.class) {
            if (aaSessionGen != gen) return;
            dismissed = true;
            pending = enterTask;
            if (pending == null || pending.stage < STAGE_RETURN) return;
            enterTask = null;
        }
        cancelAll(rt, pending, null, null);
    }

    private static void accelerateProjection(Runtime rt, Object service, long generation) {
        Task wake = null, original;
        int video;
        synchronized (DanpungAutoProjection.class) {
            video = sessionFacts & VIDEO;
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
            if (playTask != original || earlierTask != null || (sessionFacts & VIDEO) == 0) return;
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
                    wirelessPeer = leftAt = 0L;
                }
                if (service != null && relation != 3) retired.add(new WeakReference<Object>(service));
                if (service != null && relation != 1) return;
                rt = runtime;
                aaSessionGen++;
                active = null;
                wirelessPeer = leftAt = 0L;
                publishLocked(0);
                a = enterTask; b = playTask; c = earlierTask;
                enterTask = playTask = earlierTask = null;
            }
            cancelAll(rt, a, b, c);
            noteSwitched(rt, b, c);
        } catch (Throwable ignored) { }
    }

    private static int commonFacts(Runtime rt, Object service) {
        return (rt.isGpmActivated(service) ? 1 : 0) | (rt.isPowerOff(service) ? 2 : 0)
                | (rt.isModemCalling(service) ? 16 : 0);
    }

    public static boolean mediaPopupActive(Object service) {
        try {
            if (service == null) return false;
            long gen = currentGen();
            Runtime rt = runtime;
            int facts = commonFacts(rt, service);
            Object mode = ReflectRuntime.field(service, "mModeManager");
            int current = ((Integer) mode.getClass().getMethod("getCurrentMode").invoke(mode)).intValue();
            boolean focused = rt.hasAudioFocus(service);
            observe(service, gen, FOCUS, focused ? FOCUS : 0);
            return WirelessPolicy.decide(16, facts, current, focused ? 1 : 0, 0, 0L, 0L) == 1;
        } catch (Throwable unavailable) {
            return false;
        }
    }

    private static int readiness(Runtime rt, Task task) {
        Object s = task.service;
        boolean screen = task.stage == STAGE_ENTER || task.stage >= STAGE_RETURN;
        int facts = commonFacts(rt, s) | (rt.isDisplayOff(s) ? 4 : 0) | (rt.isRearViewOn(s) ? 8 : 0)
                | (rt.isSosActive(s) ? 32 : 0) | (rt.isConfirmDismissed(s) ? 64 : 0)
                | (!screen && rt.isSoundSettingsFocused(s) ? 128 : 0);
        boolean activeNow = screen ? rt.isGpmForeground(s) : rt.isMediaPlaying(s);
        if (!screen) observe(s, task.gen, PLAYING, activeNow ? PLAYING : 0);
        int stage = task.stage == STAGE_RETURN_LAST ? STAGE_RETURN : task.stage;
        int setting = enabled(rt, screen ? PROP_AUTOENTER : PROP_AUTOPLAY);
        int ended = activeNow ? ALREADY : setting == 0 ? OFF : 0;
        task.guard = facts;
        task.playing = activeNow ? 1 : 0;
        task.result = ended != 0 ? ended : NOT_RESUMED;
        if (!screen && resumeOnly(rt)) {
            // Unknown, wired, replacement, lost peer or a user leaving the
            // screen cannot inherit the old play command. No focus request.
            synchronized (DanpungAutoProjection.class) {
                if (!resumePlaying) return 0;
            }
            if (!sameReturn(task) || !aaAudioSource(s)) return 0;
        }
        if (screen) WirelessPolicy.trace(11, task.gen, 128 | facts | (activeNow ? 256 : 0) | (setting == 1 ? 512 : 0));
        int action = WirelessPolicy.decide(12, stage, facts, activeNow ? 1 : 0, setting, 0L, 0L);
        task.result = ended != 0 || action == 1 ? ended : action > 1 ? BLOCKED_RETRY : BLOCKED;
        return action;
    }

    private static boolean sameReturn(Task task) {
        if (transport(task.service) != WIRELESS) return false;
        long current = peer(task.service);
        synchronized (DanpungAutoProjection.class) {
            return !dismissed && current != 0L && current == wirelessPeer
                    && autoAllowed(task.service, task.gen);
        }
    }

    // Use the vehicle's current source, not the most recently visible screen.
    private static boolean aaAudioSource(Object service) {
        try {
            Object manager = ReflectRuntime.field(service, "mModeManager");
            return Integer.valueOf(116).equals(manager.getClass().getMethod("getCurrentMode").invoke(manager));
        } catch (Throwable unavailable) { return false; }
    }

    // A guard query can itself dispatch a session change. Recheck both sides
    // of the call without holding the service monitor across an OEM request.
    private static boolean playAllowed(Runtime rt, Task task) {
        if (!allowed(task)) return false;
        boolean ready = readiness(rt, task) == 1;
        // No second attempt is posted from here.
        if (task.result == BLOCKED_RETRY) task.result = BLOCKED;
        return ready && allowed(task);
    }

    private static void execute(Runtime rt, Task task) {
        Object service = task.service;
        long gen = task.gen;
        if (!allowed(task)) return;
        int action = readiness(rt, task);
        if (!allowed(task)) return;
        if (task.stage >= STAGE_RETURN) {
            if (action <= 0 || !sameReturn(task)) return;
            if (action == 1) {
                if (openScreen(rt, task)) return;
                action = WirelessPolicy.decide(13, STAGE_RETURN, 1, 0, 0, 0L, 0L);
            }
            if (task.stage == STAGE_RETURN_LAST || action <= 1) return;
            Task retry;
            synchronized (DanpungAutoProjection.class) {
                if (dismissed || !live(service, gen) || enterTask != null) return;
                retry = enterTask = new Task(STAGE_RETURN_LAST, service, gen, action);
            }
            post(rt, retry);
            return;
        }
        if (action == 1 && task.stage == STAGE_ENTER) {
            openScreen(rt, task);
            return;
        }
        if (action == 1) {
            rt.cancelTryGetAudioFocus(service);
            task.step = 1;
            if (!playAllowed(rt, task)) return;
            int focus = rt.requestAudioFocus(service);
            task.step = 2;
            task.focus = focus < 0 ? -1 : focus > 9 ? 9 : focus;
            if (!live(service, gen)) {
                task.result = SWITCHED;
                return;
            }
            boolean held = rt.hasAudioFocus(service), playing = rt.isMediaPlaying(service);
            task.held = held ? 1 : 0;
            task.playing = playing ? 1 : 0;
            observe(service, gen, FOCUS | PLAYING, (held || focus == 1 ? FOCUS : 0) | (playing ? PLAYING : 0));
            action = WirelessPolicy.decide(14, task.stage, focus, held ? 1 : 0, playing ? 1 : 0, 0L, 0L);
            if (action == 1) {
                int gain = rt.audioFocusStateGain();
                if (!playAllowed(rt, task)) return;
                rt.setPhoneFocusState(service, gain, true);
                task.step = 3;
                if (playAllowed(rt, task)) {
                    boolean sent = rt.onStartMusicPlay(service);
                    task.step = 4;
                    task.result = sent ? SENT : 0;
                    observe(service, gen, REQUESTED, REQUESTED);
                }
                return;
            }
            task.result = playing ? ALREADY : action > 1 ? REFUSED_RETRY : REFUSED;
        }
        if (action > 1) {
            Task retry;
            synchronized (DanpungAutoProjection.class) {
                if (!live(service, gen)) {
                    task.result = SWITCHED;
                    return;
                }
                retry = playTask = new Task(STAGE_PLAY_RETRY, service, gen, action);
            }
            post(rt, retry);
        }
    }

    /** Pure frame-budget selector for AudioSink.init(IJ)Z: wireless AA Media (ch=4 PCM, ch=20 AAC-LC) gets 36 frames when buffer=large. */
    static int selectAudioFrames(int startMode, int serviceId, int stockFrames, String bufProp) {
        boolean large = "1".equals(bufProp) || "large".equals(bufProp);
        int frames = WirelessPolicy.decide(15, startMode, serviceId, stockFrames, large ? 1 : 0, 0L, 0L);
        return frames < 0 ? stockFrames : frames;
    }

    public static int aaAudioFrames(Object audioSink, int serviceId, int stockFrames) {
        try {
            Runtime rt = runtime;
            int startMode = rt.audioStartMode(audioSink);
            String bufProp = rt.prop(PROP_AA_BUFFER);
            int buf = ("1".equals(bufProp) || "large".equals(bufProp)) ? 1 : 0;
            int chosen = selectAudioFrames(startMode, serviceId, stockFrames, bufProp);
            if (rt.laneLogOn()) {
                int n;
                synchronized (DanpungAutoProjection.class) {
                    if (audioSeq >= 99999999) audioSeq = 0;
                    n = ++audioSeq;
                }
                int ch = serviceId < 0 ? 0 : serviceId > 99 ? 99 : serviceId;
                int mode = startMode < 0 ? 0 : startMode > 9 ? 9 : startMode;
                int frames = chosen < 1 ? 1 : chosen > 99 ? 99 : chosen;
                int aac = (serviceId == AUDIO_CH_AAC_MEDIA || serviceId == AUDIO_CH_AAC_GUIDANCE) ? 1 : 0;
                rt.noteAudio("aaaudio v=1 seq=" + n + " ch=" + ch + " mode=" + mode
                        + " frames=" + frames + " aac=" + aac + " buf=" + buf);
            }
            return chosen;
        } catch (Throwable ignored) {
            return stockFrames;
        }
    }
}
