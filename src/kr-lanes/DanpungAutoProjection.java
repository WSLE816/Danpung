package kr.danpung;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemProperties;
import android.util.Log;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

public final class DanpungAutoProjection {
    private static final String TAG = "DanpungAutoAA";
    public static final String PROP_AUTOENTER = "persist.danpung.switch.autoenter";
    public static final String PROP_AUTOPLAY = "persist.danpung.switch.autoplay";
    public static final String PROP_AA_BUFFER = "persist.danpung.aa.buffer";
    static final String PROP_LOG = "persist.danpung.log";

    public static final int AUDIO_CH_PCM_MEDIA = 4;
    public static final int AUDIO_CH_AAC_MEDIA = 20;
    public static final int AUDIO_CH_AAC_GUIDANCE = 21;
    public static final int AUDIO_MODE_WIRED = 1;
    public static final int AUDIO_MODE_WIRELESS = 2;
    public static final int AUDIO_FRAMES_NORMAL = 24;
    public static final int AUDIO_FRAMES_LARGE = 36;

    public static final int STATUS_DISCONNECTED = 1;
    public static final int STATUS_CONNECTED = 6;
    public static final int AUDIOFOCUS_REQUEST_GRANTED = 1;

    public static final long ENTER_DELAY_MS = 350L;
    public static final long PLAY_DELAY_CONNECT_MS = 1600L;
    public static final long PLAY_DELAY_VFOCUS_MS = 800L;
    public static final long PLAY_RETRY_DELAY_MS = 1500L;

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
        void startMainActivity(Object service);
        void cancelTryGetAudioFocus(Object service);
        int requestAudioFocus(Object service);
        boolean hasAudioFocus(Object service);
        void setPhoneFocusState(Object service, int state, boolean unsolicited);
        void onStartMusicPlay(Object service);
        int audioStartMode(Object audioSink);
        boolean laneLogOn();
        void noteAudio(String line);
        void log(String msg);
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

        public void startMainActivity(Object service) {
            if (service == null) return;
            try {
                service.getClass().getMethod("startMainActivity").invoke(service);
            } catch (Throwable ignored) {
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
                return DanpungLog.on();
            } catch (Throwable ignored) {
                return false;
            }
        }

        public void noteAudio(String line) {
            try {
                DanpungLane.note("aa", line);
            } catch (Throwable ignored) {
            }
        }

        public void log(String msg) {
            try {
                Log.i(TAG, msg);
            } catch (Throwable ignored) {
            }
        }
    }

    static final class Task implements Runnable {
        final int stage;
        final Object service;
        final long gen;

        Task(int stage, Object service, long gen) {
            this.stage = stage;
            this.service = service;
            this.gen = gen;
        }

        public void run() {
            if (stage == STAGE_ENTER) {
                runEnter(service, gen);
            } else if (stage == STAGE_PLAY) {
                runPlay(service, gen, false);
            } else if (stage == STAGE_PLAY_RETRY) {
                runPlay(service, gen, true);
            }
        }
    }

    private static final Runtime DEFAULT_RUNTIME = new ReflectRuntime();
    private static volatile Runtime runtime = DEFAULT_RUNTIME;
    private static long aaSessionGen;
    private static int audioSeq;
    private static int lastStatus = -1;
    private static boolean playDone;
    private static boolean playAttempted;
    private static Runnable enterTask;
    private static Runnable playTask;
    private static Runnable vfocusPlayTask;
    private static Runnable retryTask;

    private DanpungAutoProjection() {
    }

    static void useRuntime(Runtime custom) {
        Runnable oldEnter;
        Runnable oldPlay;
        Runnable oldVfocus;
        Runnable oldRetry;
        Runtime prev = runtime;
        synchronized (DanpungAutoProjection.class) {
            aaSessionGen++;
            lastStatus = -1;
            playDone = false;
            playAttempted = false;
            oldEnter = enterTask;
            oldPlay = playTask;
            oldVfocus = vfocusPlayTask;
            oldRetry = retryTask;
            enterTask = null;
            playTask = null;
            vfocusPlayTask = null;
            retryTask = null;
            runtime = custom == null ? DEFAULT_RUNTIME : custom;
        }
        cancelAll(prev, oldEnter, oldPlay, oldVfocus, oldRetry);
    }

    static long currentGen() {
        synchronized (DanpungAutoProjection.class) {
            return aaSessionGen;
        }
    }

    private static boolean propEnabled(Runtime rt, String key) {
        return !"0".equals(rt.prop(key));
    }

    private static void note(Runtime rt, String msg) {
        if (propEnabled(rt, PROP_LOG)) {
            rt.log(msg);
        }
    }

    private static void cancelAll(Runtime rt, Runnable a, Runnable b, Runnable c, Runnable d) {
        if (rt == null) return;
        if (a != null) rt.removeCallbacks(a);
        if (b != null) rt.removeCallbacks(b);
        if (c != null) rt.removeCallbacks(c);
        if (d != null) rt.removeCallbacks(d);
    }

    public static void onGpmStatus(Object service, int status) {
        try {
            Runtime rt = runtime;
            if (status <= STATUS_DISCONNECTED) {
                Runnable oldEnter;
                Runnable oldPlay;
                Runnable oldVfocus;
                Runnable oldRetry;
                long gen;
                synchronized (DanpungAutoProjection.class) {
                    gen = ++aaSessionGen;
                    lastStatus = status;
                    playDone = true;
                    playAttempted = true;
                    oldEnter = enterTask;
                    oldPlay = playTask;
                    oldVfocus = vfocusPlayTask;
                    oldRetry = retryTask;
                    enterTask = null;
                    playTask = null;
                    vfocusPlayTask = null;
                    retryTask = null;
                }
                cancelAll(rt, oldEnter, oldPlay, oldVfocus, oldRetry);
                note(rt, "aa auto cancel status=" + status + " gen=" + gen);
                return;
            }
            if (status != STATUS_CONNECTED) {
                synchronized (DanpungAutoProjection.class) {
                    lastStatus = status;
                }
                return;
            }
            if (service == null) return;
            boolean wantEnter = propEnabled(rt, PROP_AUTOENTER);
            boolean wantPlay = propEnabled(rt, PROP_AUTOPLAY);
            Runnable oldEnter;
            Runnable oldPlay;
            Runnable oldVfocus;
            Runnable oldRetry;
            Runnable newEnter = null;
            Runnable newPlay = null;
            long gen;
            synchronized (DanpungAutoProjection.class) {
                if (lastStatus == STATUS_CONNECTED) return;
                gen = ++aaSessionGen;
                lastStatus = STATUS_CONNECTED;
                playDone = !wantPlay;
                playAttempted = false;
                oldEnter = enterTask;
                oldPlay = playTask;
                oldVfocus = vfocusPlayTask;
                oldRetry = retryTask;
                enterTask = wantEnter ? new Task(STAGE_ENTER, service, gen) : null;
                playTask = wantPlay ? new Task(STAGE_PLAY, service, gen) : null;
                vfocusPlayTask = null;
                retryTask = null;
                newEnter = enterTask;
                newPlay = playTask;
            }
            cancelAll(rt, oldEnter, oldPlay, oldVfocus, oldRetry);
            if (newEnter != null) rt.postDelayed(newEnter, ENTER_DELAY_MS);
            if (newPlay != null) rt.postDelayed(newPlay, PLAY_DELAY_CONNECT_MS);
            note(rt, "aa auto arm gen=" + gen + " enter=" + (newEnter != null ? 1 : 0) + " play=" + (newPlay != null ? 1 : 0));
        } catch (Throwable ignored) {
        }
    }

    public static void onVideoFocusMode(Object service, int mode) {
        try {
            if (service == null) return;
            Runtime rt = runtime;
            if (mode != rt.videoFocusProjected()) return;
            if (!propEnabled(rt, PROP_AUTOPLAY)) return;
            Runnable newPlay;
            long gen;
            synchronized (DanpungAutoProjection.class) {
                // Keep the earliest scheduled play due time: do not cancel the connect-armed playTask,
                // and do not overwrite an already-armed vfocusPlayTask with a later video focus notification.
                if (lastStatus != STATUS_CONNECTED || playDone || playAttempted || vfocusPlayTask != null) return;
                gen = aaSessionGen;
                newPlay = new Task(STAGE_PLAY, service, gen);
                vfocusPlayTask = newPlay;
            }
            rt.postDelayed(newPlay, PLAY_DELAY_VFOCUS_MS);
            note(rt, "aa auto vfocus gen=" + gen);
        } catch (Throwable ignored) {
        }
    }

    public static void onServiceDestroy(Object service) {
        try {
            Runtime rt = runtime;
            Runnable oldEnter;
            Runnable oldPlay;
            Runnable oldVfocus;
            Runnable oldRetry;
            synchronized (DanpungAutoProjection.class) {
                aaSessionGen++;
                lastStatus = -1;
                playDone = true;
                playAttempted = true;
                oldEnter = enterTask;
                oldPlay = playTask;
                oldVfocus = vfocusPlayTask;
                oldRetry = retryTask;
                enterTask = null;
                playTask = null;
                vfocusPlayTask = null;
                retryTask = null;
            }
            cancelAll(rt, oldEnter, oldPlay, oldVfocus, oldRetry);
        } catch (Throwable ignored) {
        }
    }

    public static boolean mediaPopupActive(Object service) {
        try {
            Runtime rt = runtime;
            if (service == null || !rt.isGpmActivated(service) || rt.isPowerOff(service)
                    || rt.isModemCalling(service) || !rt.hasAudioFocus(service)) return false;
            Object mode = ReflectRuntime.field(service, "mModeManager");
            return Integer.valueOf(116).equals(mode.getClass().getMethod("getCurrentMode").invoke(mode));
        } catch (Exception unavailable) {
            return false;
        }
    }

    private static boolean allSafe(Runtime rt, Object service, boolean checkSoundSettings) {
        if (service == null) return false;
        if (!rt.isGpmActivated(service)) return false;
        if (rt.isPowerOff(service)) return false;
        if (rt.isDisplayOff(service)) return false;
        if (rt.isRearViewOn(service)) return false;
        if (rt.isModemCalling(service)) return false;
        if (rt.isSosActive(service)) return false;
        if (!rt.isConfirmDismissed(service)) return false;
        if (checkSoundSettings && rt.isSoundSettingsFocused(service)) return false;
        return true;
    }

    static void runEnter(Object service, long gen) {
        try {
            Runtime rt = runtime;
            synchronized (DanpungAutoProjection.class) {
                if (gen != aaSessionGen || lastStatus != STATUS_CONNECTED) return;
                enterTask = null;
            }
            if (!propEnabled(rt, PROP_AUTOENTER)) return;
            if (!allSafe(rt, service, false)) {
                note(rt, "aa auto enter blocked gen=" + gen);
                return;
            }
            if (rt.isGpmForeground(service)) {
                note(rt, "aa auto enter already_fg gen=" + gen);
                return;
            }
            rt.startMainActivity(service);
            note(rt, "aa auto enter started gen=" + gen);
        } catch (Throwable ignored) {
        }
    }

    private static void scheduleRetryOrFinish(Runtime rt, Object service, long gen, boolean isRetry) {
        if (!isRetry) {
            Runnable nextRetry = null;
            synchronized (DanpungAutoProjection.class) {
                if (gen == aaSessionGen && lastStatus == STATUS_CONNECTED && !playDone) {
                    nextRetry = new Task(STAGE_PLAY_RETRY, service, gen);
                    retryTask = nextRetry;
                }
            }
            if (nextRetry != null) rt.postDelayed(nextRetry, PLAY_RETRY_DELAY_MS);
        } else {
            synchronized (DanpungAutoProjection.class) {
                if (gen == aaSessionGen) playDone = true;
            }
        }
    }

    static void runPlay(Object service, long gen, boolean isRetry) {
        try {
            Runtime rt = runtime;
            Runnable cancelPlay = null;
            Runnable cancelVfocus = null;
            synchronized (DanpungAutoProjection.class) {
                if (gen != aaSessionGen || lastStatus != STATUS_CONNECTED || playDone) return;
                if (!isRetry) {
                    if (playAttempted) return;
                    playAttempted = true;
                    cancelPlay = playTask;
                    cancelVfocus = vfocusPlayTask;
                    playTask = null;
                    vfocusPlayTask = null;
                } else {
                    retryTask = null;
                }
            }
            cancelAll(rt, cancelPlay, cancelVfocus, null, null);
            if (!propEnabled(rt, PROP_AUTOPLAY)) {
                synchronized (DanpungAutoProjection.class) {
                    if (gen == aaSessionGen) playDone = true;
                }
                return;
            }
            if (!allSafe(rt, service, true)) {
                note(rt, "aa auto play blocked gen=" + gen + " retry=" + (isRetry ? 1 : 0));
                scheduleRetryOrFinish(rt, service, gen, isRetry);
                return;
            }
            // Already playing -> strict NO-OP (never pause or interrupt active playback).
            if (rt.isMediaPlaying(service)) {
                Runnable pendingRetry;
                synchronized (DanpungAutoProjection.class) {
                    if (gen == aaSessionGen) playDone = true;
                    pendingRetry = retryTask;
                    retryTask = null;
                }
                if (pendingRetry != null) rt.removeCallbacks(pendingRetry);
                note(rt, "aa auto play noop_playing gen=" + gen + " retry=" + (isRetry ? 1 : 0));
                return;
            }
            rt.cancelTryGetAudioFocus(service);
            int focus = rt.requestAudioFocus(service);
            if (focus == AUDIOFOCUS_REQUEST_GRANTED || rt.hasAudioFocus(service)) {
                // Re-check session generation after requesting audio focus so a replaced/disconnected
                // session never receives a stale PLAY handoff, and finish the session on handoff so a
                // user pause is never overridden by a delayed retry.
                Runnable pendingRetry;
                synchronized (DanpungAutoProjection.class) {
                    if (gen != aaSessionGen || lastStatus != STATUS_CONNECTED || playDone) return;
                    playDone = true;
                    pendingRetry = retryTask;
                    retryTask = null;
                }
                if (pendingRetry != null) rt.removeCallbacks(pendingRetry);
                rt.setPhoneFocusState(service, rt.audioFocusStateGain(), true);
                rt.onStartMusicPlay(service);
                note(rt, "aa auto play sent gen=" + gen + " focus=" + focus + " retry=" + (isRetry ? 1 : 0));
                return;
            }
            note(rt, "aa auto play focus_denied=" + focus + " gen=" + gen + " retry=" + (isRetry ? 1 : 0));
            scheduleRetryOrFinish(rt, service, gen, isRetry);
        } catch (Throwable ignored) {
        }
    }

    /** Pure frame-budget selector for AudioSink.init(IJ)Z: wireless AA Media (ch=4 PCM, ch=20 AAC-LC) gets 36 frames when buffer=large. */
    static int selectAudioFrames(int startMode, int serviceId, int stockFrames, String bufProp) {
        boolean large = "1".equals(bufProp) || "large".equals(bufProp);
        boolean wirelessMedia = startMode == AUDIO_MODE_WIRELESS
                && (serviceId == AUDIO_CH_PCM_MEDIA || serviceId == AUDIO_CH_AAC_MEDIA)
                && stockFrames >= AUDIO_FRAMES_NORMAL;
        return wirelessMedia && large ? AUDIO_FRAMES_LARGE : stockFrames;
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
