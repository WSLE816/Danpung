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
    public static final String PROP_AA_BUFFER = "persist.danpung.aa.buffer";

    public static final int AUDIO_CH_AAC_MEDIA = 20;
    public static final int AUDIO_CH_AAC_GUIDANCE = 21;

    static final int STAGE_ENTER = 1;
    static final int STAGE_PLAY = 2;
    static final int STAGE_PLAY_RETRY = 3;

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
        void onStartMusicPlay(Object service);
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
                service.getClass().getMethod("startMainActivity").invoke(service);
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

        public int requestAudioFocus(Object service) {
            try {
                Object afm = field(service, "mAudioFocusManager");
                if (afm == null) return 0;
                Object r = afm.getClass().getMethod("requestAudioFocus").invoke(afm);
                return (r instanceof Integer) ? ((Integer) r).intValue() : 0;
            } catch (Throwable ignored) {
                return 0;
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

        public void onStartMusicPlay(Object service) {
            if (service == null) return;
            try {
                service.getClass().getMethod("onStartMusicPlay").invoke(service);
            } catch (Throwable ignored) {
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

        Task(int stage, Object service, long gen, int delay) {
            this.stage = stage;
            this.service = service;
            this.gen = gen;
            this.delay = delay;
            due = SystemClock.uptimeMillis() + delay;
        }

        public void run() {
            try {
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
                execute(rt, this);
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

    private static void publishLocked(int facts) {
        boolean changed = observedGeneration != aaSessionGen || sessionFacts != facts;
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

    // Locked. A Handler may still dispatch a removed message it already dequeued.
    private static boolean pending(Task task) {
        return task == enterTask || task == playTask || task == earlierTask
                || (enterTask != null && task == enterTask.wakeup);
    }

    // Locked. Before and after the OEM calls, require the same pending wireless entry.
    private static boolean projectedEntry(Task task) {
        return task != null && WirelessPolicy.decide(17, sessionFacts, 0, 0, 0,
                SystemClock.uptimeMillis(), task.due) == 1;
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
        if (readiness(rt, original) != 1) return;
        synchronized (DanpungAutoProjection.class) {
            if (enterTask != original || !projectedEntry(original) || !autoAllowed(original.service, original.gen)) return;
            enterTask = null;
        }
        if (!rt.startMainActivity(original.service)) {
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

    public static void onGpmStatus(Object service, int status) {
        try {
            if (service == null) return;
            boolean available = WirelessPolicy.available();
            Runtime rt;
            long gen;
            Task a, b, c;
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
                    if (disconnected != null && disconnected.get() != service) retired.add(disconnected);
                    disconnected = null;
                } else if (active != null) {
                    disconnected = active;
                }
                rt = runtime;
                gen = ++aaSessionGen;
                active = action == 2 ? new WeakReference<Object>(service) : null;
                if (active == null) publishLocked(0);
                else {
                    sessionPower = WirelessPolicy.powerCycle();
                    sessionFacts = ACTIVE;
                }
                a = enterTask; b = playTask; c = earlierTask;
                enterTask = playTask = earlierTask = null;
            }
            cancelAll(rt, a, b, c);
            if (action != 2) return;
            // OEM calls may re-enter with a video or terminal event before the mode is known.
            int mode = transport(service);
            synchronized (DanpungAutoProjection.class) {
                if (!live(service, gen)) return;
                publishLocked(sessionFacts | mode);
            }
            int enter = WirelessPolicy.decide(13, STAGE_ENTER, enabled(rt, PROP_AUTOENTER), 0, 0, 0L, 0L);
            int play = WirelessPolicy.decide(13, STAGE_PLAY, enabled(rt, PROP_AUTOPLAY), 0, 0, 0L, 0L);
            synchronized (DanpungAutoProjection.class) {
                if (!live(service, gen)) return;
                a = enterTask = enter > 0 ? new Task(STAGE_ENTER, service, gen, enter) : null;
                b = playTask = play > 0 ? new Task(STAGE_PLAY, service, gen, play) : null;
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
        } catch (Throwable ignored) { }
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
                if (disconnected != null && disconnected.get() == service) disconnected = null;
                if (service != null && relation != 3) retired.add(new WeakReference<Object>(service));
                if (service != null && relation != 1) return;
                rt = runtime;
                aaSessionGen++;
                active = null;
                publishLocked(0);
                a = enterTask; b = playTask; c = earlierTask;
                enterTask = playTask = earlierTask = null;
            }
            cancelAll(rt, a, b, c);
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
        boolean screen = task.stage == STAGE_ENTER;
        int facts = commonFacts(rt, s) | (rt.isDisplayOff(s) ? 4 : 0) | (rt.isRearViewOn(s) ? 8 : 0)
                | (rt.isSosActive(s) ? 32 : 0) | (rt.isConfirmDismissed(s) ? 64 : 0)
                | (!screen && rt.isSoundSettingsFocused(s) ? 128 : 0);
        boolean activeNow = screen ? rt.isGpmForeground(s) : rt.isMediaPlaying(s);
        if (!screen) observe(s, task.gen, PLAYING, activeNow ? PLAYING : 0);
        return WirelessPolicy.decide(12, task.stage, facts, activeNow ? 1 : 0,
                enabled(rt, screen ? PROP_AUTOENTER : PROP_AUTOPLAY), 0L, 0L);
    }

    // A guard query can itself dispatch a session change. Recheck both sides
    // of the call without holding the service monitor across an OEM request.
    private static boolean playAllowed(Runtime rt, Task task) {
        return autoAllowed(task.service, task.gen) && readiness(rt, task) == 1
                && autoAllowed(task.service, task.gen);
    }

    private static void execute(Runtime rt, Task task) {
        Object service = task.service;
        long gen = task.gen;
        if (!autoAllowed(service, gen)) return;
        int action = readiness(rt, task);
        if (!autoAllowed(service, gen)) return;
        if (action == 1 && task.stage == STAGE_ENTER) {
            rt.startMainActivity(service);
            return;
        }
        if (action == 1) {
            rt.cancelTryGetAudioFocus(service);
            if (!playAllowed(rt, task)) return;
            int focus = rt.requestAudioFocus(service);
            if (!live(service, gen)) return;
            boolean held = rt.hasAudioFocus(service), playing = rt.isMediaPlaying(service);
            observe(service, gen, FOCUS | PLAYING, (held || focus == 1 ? FOCUS : 0) | (playing ? PLAYING : 0));
            action = WirelessPolicy.decide(14, task.stage, focus, held ? 1 : 0, playing ? 1 : 0, 0L, 0L);
            if (action == 1) {
                int gain = rt.audioFocusStateGain();
                if (!playAllowed(rt, task)) return;
                rt.setPhoneFocusState(service, gain, true);
                if (playAllowed(rt, task)) {
                    rt.onStartMusicPlay(service);
                    observe(service, gen, REQUESTED, REQUESTED);
                }
                return;
            }
        }
        if (action > 1) {
            Task retry;
            synchronized (DanpungAutoProjection.class) {
                if (!live(service, gen)) return;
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
