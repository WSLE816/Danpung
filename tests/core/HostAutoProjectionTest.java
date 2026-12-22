package kr.danpung;

import android.os.SystemClock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;

/** 실제 GPM 자동 진입·재생 예약에 종료, 새 세션, 콜백 재진입을 끼워 넣는다. */
public final class HostAutoProjectionTest {
    private static int checks;
    private static boolean locked, wrongGain;

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
        checks++;
    }

    static final class Service {
        final Service mModeManager = this;
        int source = 116;
        public int getCurrentMode() { return source; }
        int mode = 2;
        int duringRead;
        String peer;
        public String getGpmBtAddress(int slot) { return slot == 2 ? peer : null; }
        public int getGpmStartMode() {
            if (duringRead == 1) DanpungAutoProjection.onVideoFocusMode(this, 1);
            if (duringRead == 2) DanpungAutoProjection.onServiceDestroy(this);
            return mode;
        }
    }

    static int facts() {
        try {
            java.lang.reflect.Field f = DanpungAutoProjection.class.getDeclaredField("sessionFacts");
            f.setAccessible(true);
            return f.getInt(null);
        } catch (Exception error) { throw new AssertionError(error); }
    }

    static final class Fake implements DanpungAutoProjection.Runtime {
        final Service a = new Service(), b = new Service();
        final Map<Long, Runnable> tasks = new LinkedHashMap<Long, Runnable>();
        final ArrayList<Runnable> raced = new ArrayList<Runnable>();
        Object entered, played;
        int enters, plays, requests, cancels, handoffs, posts, reads, blocked;
        boolean playing, denied, foreground, noPlay, noEnter, rejectFocus, rejectWake, rejectEntry, startsOnFocus, held;
        boolean developer, resume;
        String interrupt;
        String blockAt;
        int blockReason;

        Fake() {
            SystemClock.T = 10000L;
            DanpungAutoProjection.useRuntime(this);
        }
        void signal(String point) {
            locked |= Thread.holdsLock(DanpungAutoProjection.class);
            if (point.equals(blockAt)) blocked = blockReason;
            if (point.equals(interrupt)) {
                interrupt = null;
                DanpungAutoProjection.onGpmStatus(a, 1);
                DanpungAutoProjection.onGpmStatus(b, 6);
            }
        }
        public String prop(String key) {
            reads++;
            if (DanpungAutoProjection.PROP_AUTOPLAY.equals(key)) return noPlay ? "0" : "1";
            if (DanpungAutoProjection.PROP_AUTOENTER.equals(key)) return noEnter ? "0" : "1";
            if ("sys.danpung.diag".equals(key)) return developer ? "1" : "0";
            if ("persist.danpung.music.resume".equals(key)) return resume ? "1" : "0";
            return "0";
        }
        public boolean postDelayed(Runnable r, long ms) {
            posts++;
            if (rejectFocus && ms == 800) return false;
            if (rejectWake && ms == 0) return false;
            signal("post");
            if (tasks.containsKey(ms)) raced.add(r);
            else tasks.put(ms, r);
            return true;
        }
        public void removeCallbacks(Runnable r) { tasks.values().remove(r); raced.remove(r); }
        void fire(long ms) {
            Runnable r = tasks.remove(ms);
            check(r != null, "no task at " + ms);
            r.run();
        }
        public boolean isGpmActivated(Object s) { return blocked != 1; }
        public boolean isPowerOff(Object s) { return blocked == 2; }
        public boolean isDisplayOff(Object s) { return blocked == 3; }
        public boolean isRearViewOn(Object s) { return blocked == 4; }
        public boolean isModemCalling(Object s) { return blocked == 5; }
        public boolean isSosActive(Object s) { return blocked == 6; }
        public boolean isConfirmDismissed(Object s) { return blocked != 7; }
        public boolean isSoundSettingsFocused(Object s) { return blocked == 8; }
        public boolean isGpmForeground(Object s) { signal("foreground"); return foreground; }
        public boolean isMediaPlaying(Object s) { signal("media"); return playing; }
        public int videoFocusProjected() { signal("video"); return 1; }
        public int audioFocusStateGain() { signal("gain"); return 1; }
        public boolean startMainActivity(Object s) {
            if (rejectEntry) return false;
            entered = s;
            enters++;
            return true;
        }
        public void cancelTryGetAudioFocus(Object s) { cancels++; signal("cancel"); }
        public int requestAudioFocus(Object s) {
            requests++;
            signal("request");
            if (startsOnFocus) playing = true;
            return denied ? 0 : 1;
        }
        public boolean hasAudioFocus(Object s) { return held; }
        public void setPhoneFocusState(Object s, int state, boolean unsolicited) {
            wrongGain |= state != 1 || !unsolicited;
            handoffs++;
            signal("handoff");
        }
        public void onStartMusicPlay(Object s) { played = s; plays++; }
        public int audioStartMode(Object sink) { return 2; }
        public boolean laneLogOn() { return false; }
        public void noteAudio(String line) { }
        public void log(String msg) { }
    }

    static void replace() {
        Fake f = new Fake();
        DanpungAutoProjection.onGpmStatus(f.a, 6);
        Runnable enter = f.tasks.get(350L), play = f.tasks.get(1600L);
        check(enter != null && play != null, "GPM native decisions unavailable");
        long old = DanpungAutoProjection.currentGen();
        DanpungAutoProjection.onGpmStatus(f.b, 6);
        check(DanpungAutoProjection.currentGen() != old, "service B ignored");
        DanpungAutoProjection.onGpmStatus(f.a, 6);
        DanpungAutoProjection.onVideoFocusMode(f.a, 1);
        DanpungAutoProjection.onGpmStatus(f.a, 1);
        DanpungAutoProjection.onServiceDestroy(f.a);
        enter.run();
        play.run();
        check(f.tasks.size() == 2 && f.enters + f.plays == 0, "old service cancelled B");
        f.fire(350);
        f.fire(1600);
        check(f.entered == f.b && f.played == f.b, "wrong service");
        DanpungAutoProjection.onGpmStatus(f.b, 6);
        check(f.tasks.isEmpty(), "duplicate status replay");
    }

    static void observed() {
        Fake f = new Fake();
        DanpungAutoProjection.onGpmStatus(f.a, 6);
        check(facts() == 17, "wireless status 6 only");
        check("wireless".equals(android.os.SystemProperties.get("sys.danpung.aatr","")), "wireless diagnostics");
        DanpungAutoProjection.onVideoFocusMode(f.a, 1);
        check(facts() == 19, "projected");
        f.fire(800);
        check(facts() == 87, "focus and request without playback confirmation");
        DanpungAutoProjection.onVideoFocusMode(f.a, 0);
        check(facts() == 85, "video lost after play");
        f.b.mode = 1;
        DanpungAutoProjection.onGpmStatus(f.b, 6);
        DanpungAutoProjection.onServiceDestroy(f.a);
        check(facts() == 33, "new wired owner");
        check("usb".equals(android.os.SystemProperties.get("sys.danpung.aatr","")), "wired diagnostics after retiring previous owner");
        f.playing = true;
        f.fire(1600);
        check(facts() == 41, "already playing without request");
        DanpungAutoProjection.onGpmStatus(f.b, 1);
        check(facts() == 0, "disconnected");
        check("unknown".equals(android.os.SystemProperties.get("sys.danpung.aatr","")), "idle diagnostics");
        f.b.mode = 0;
        f.noPlay = true;
        DanpungAutoProjection.onGpmStatus(f.b, 6);
        DanpungAutoProjection.onVideoFocusMode(f.b, 1);
        check(facts() == 3 && f.tasks.size() == 1, "unknown transport, autoplay disabled");
        check("unknown".equals(android.os.SystemProperties.get("sys.danpung.aatr","")), "unconfirmed transport");
        DanpungAutoProjection.onServiceDestroy(f.b);
        check(facts() == 0, "destroyed");
        f = new Fake();
        f.a.duringRead = 1;
        DanpungAutoProjection.onGpmStatus(f.a, 6);
        check(facts() == 19, "projected during transport read");
        check(f.tasks.containsKey(0L) && f.tasks.containsKey(800L) && !f.tasks.containsKey(1600L),
                "projected callback lost before tasks were armed");
        f.b.duringRead = 2;
        DanpungAutoProjection.onGpmStatus(f.b, 6);
        check(facts() == 0 && f.tasks.isEmpty(), "destroyed during transport read");
    }

    static void reconnect() {
        Fake f = new Fake();
        DanpungAutoProjection.onGpmStatus(f.a, 6);
        Runnable first = f.tasks.get(350L);
        DanpungAutoProjection.onGpmStatus(f.a, 2);
        check(f.tasks.isEmpty(), "old status 6 reservations");
        DanpungAutoProjection.onGpmStatus(f.a, 6);
        first.run();
        check(f.enters == 0, "obsolete token on same service");
        DanpungAutoProjection.onGpmStatus(f.a, 1);
        DanpungAutoProjection.onGpmStatus(f.b, 6);
        DanpungAutoProjection.onGpmStatus(f.a, 6);
        f.fire(350);
        check(f.entered == f.b, "late status 6 resurrected old service");
    }

    static Fake returning(int seconds, boolean foreground, String before, String after, int mode) {
        Fake f = new Fake();
        f.a.mode = mode;
        f.a.peer = before;
        f.noPlay = true;
        DanpungAutoProjection.onGpmStatus(f.a, 6);
        DanpungAutoProjection.beforeWirelessLeave(f.a, foreground);
        f.foreground = false; // OEM can already be on its native home page.
        DanpungAutoProjection.onGpmStatus(f.a, 1);
        check(f.tasks.isEmpty(), "departing tasks");
        SystemClock.T += seconds * 1000L;
        f.foreground = false;
        f.a.peer = after;
        DanpungAutoProjection.onGpmStatus(f.a, 6);
        return f;
    }

    static void shortAbsence() {
        String a = "12:34:56:78:9A:BC", b = "12:34:56:78:9A:BD";
        for (int seconds : new int[]{60, 300, 900}) {
            for (int reason : new int[]{1, 7, 0}) {
                Fake f = returning(seconds, true, a, "123456789abc", 2);
                f.blocked = reason;
                f.rejectEntry = reason == 0;
                SystemClock.T += 350;
                f.fire(350);
                check(f.enters == 0 && f.tasks.size() == 1 && f.tasks.containsKey(500L), "one recheck " + reason);
                Runnable retry = f.tasks.get(500L);
                f.blocked = 0;
                f.rejectEntry = false;
                SystemClock.T += 250;
                DanpungAutoProjection.onVideoFocusMode(f.a, 1);
                DanpungAutoProjection.onGpmStatus(f.a, 6);
                check(f.tasks.size() == 1 && f.tasks.get(500L) == retry, "late focus must not duplicate a recheck");
                SystemClock.T += 250;
                f.fire(500);
                retry.run();
                check(f.enters == 1 && f.entered == f.a && f.tasks.isEmpty() && f.requests == 0, "one return");
            }
        }
        for (int why = 0; why < 16; why++) {
            Fake f = returning(60, true, a, a, 2);
            f.blocked = 7;
            SystemClock.T += 350;
            f.fire(350);
            Runnable retry = f.tasks.get(500L);
            check(retry != null, "pending recheck " + why);
            f.blocked = why <= 7 ? why : 0;
            if (why == 0) f.rejectEntry = true;
            if (why == 8) f.a.peer = b;
            if (why == 9) f.foreground = true;
            if (why == 10) f.noEnter = true;
            if (why == 11) f.a.mode = 1;
            if (why == 12) DanpungAutoProjection.onVideoFocusMode(f.a, 0);
            if (why == 13) DanpungAutoProjection.onGpmStatus(f.a, 2);
            if (why == 14) DanpungAutoProjection.onServiceDestroy(f.a);
            if (why == 15) f.a.peer = null;
            if (why >= 12 && why <= 14) check(f.tasks.isEmpty(), "cancel callback " + why);
            SystemClock.T += 500;
            if (f.tasks.containsKey(500L)) f.fire(500);
            retry.run();
            check(f.enters == 0 && f.tasks.isEmpty() && f.requests == 0, "stale or inhibited return " + why);
        }
        for (int why = 0; why < 16; why++) {
            String first = why == 0 ? null : why == 1 ? "00:00:00:00:00:00" : why == 2 ? "invalid" : a;
            Fake f = returning(why == 3 ? 1800 : 60, why != 4, first, why == 5 ? b : first, why == 6 ? 1 : 2);
            f.blocked = why < 7 ? 1 : why < 12 ? why - 5 : 7;
            if (why == 12) f.foreground = true;
            if (why == 13) f.noEnter = true;
            if (why == 14) f.a.peer = b;
            if (why == 15) DanpungAutoProjection.onVideoFocusMode(f.a, 0);
            if (f.tasks.containsKey(350L)) f.fire(350);
            check(f.enters == 0 && f.tasks.isEmpty(), "no new return opportunity " + why);
        }
        for (int why = 0; why < 5; why++) {
            Fake f = new Fake();
            f.a.peer = f.b.peer = a;
            f.noPlay = true;
            DanpungAutoProjection.onGpmStatus(f.a, 6);
            DanpungAutoProjection.onVideoFocusMode(f.a, 1);
            if (why == 1) DanpungAutoProjection.beforeWirelessLeave(f.b, true);
            if (why >= 2) DanpungAutoProjection.beforeWirelessLeave(f.a, true);
            if (why == 2) DanpungAutoProjection.beforeWirelessLeave(f.a, false);
            DanpungAutoProjection.onGpmStatus(f.a, 1);
            if (why == 3) DanpungAutoProjection.onServiceDestroy(f.a);
            SystemClock.T += 60000;
            DanpungAutoProjection.onGpmStatus(why >= 3 ? f.b : f.a, 6);
            f.blocked = 7;
            f.fire(350);
            check(f.tasks.isEmpty(), "require actual foreground on same service " + why);
        }
        Fake f = returning(60, true, a, a, 2);
        f.blocked = 7;
        f.fire(350);
        Runnable pending = f.tasks.get(500L);
        DanpungAutoProjection.beforeWirelessLeave(f.a, true);
        f.blocked = 0;
        pending.run();
        check(f.tasks.isEmpty() && f.enters == 0, "leave before terminal notification");
        f = returning(60, true, a, a, 2);
        f.fire(350);
        check(f.enters == 1 && f.tasks.isEmpty(), "ordinary deadline on same-phone return");
    }

    static void focus() {
        Fake f = new Fake();
        DanpungAutoProjection.onGpmStatus(f.a, 6);
        int reads = f.reads;
        DanpungAutoProjection.onGpmStatus(f.a, 6);
        check(f.reads == reads, "duplicate status queried properties");
        DanpungAutoProjection.onVideoFocusMode(f.b, 1);
        check(!f.tasks.containsKey(800L), "foreign video");
        Runnable late = f.tasks.get(1600L);
        f.rejectFocus = true;
        DanpungAutoProjection.onVideoFocusMode(f.a, 1);
        check(f.tasks.get(1600L) == late, "failed acceleration lost fallback");
        f.rejectFocus = false;
        DanpungAutoProjection.onVideoFocusMode(f.a, 1);
        int posts = f.posts;
        DanpungAutoProjection.onVideoFocusMode(f.a, 1);
        check(f.posts == posts && f.tasks.size() == 3 && f.tasks.containsKey(0L)
                && f.tasks.containsKey(350L) && f.tasks.containsKey(800L), "redundant play");
        late.run();
        check(f.requests == 0, "obsolete connect task");
        f.fire(800);
        check(f.plays == 1 && f.played == f.a, "early focus");
        DanpungAutoProjection.onGpmStatus(f.a, 1);
        DanpungAutoProjection.onGpmStatus(f.a, 6);
        SystemClock.T += 800;
        DanpungAutoProjection.onVideoFocusMode(f.a, 1);
        check(!f.tasks.containsKey(800L), "late focus must not delay play");
        f.fire(1600);
        check(f.plays == 2, "reconnected");
    }

    static void earlyEntry() {
        Fake f = new Fake();
        DanpungAutoProjection.onGpmStatus(f.a, 6);
        Runnable deadline = f.tasks.get(350L);
        SystemClock.T += 80;
        DanpungAutoProjection.onVideoFocusMode(f.a, 1);
        f.fire(0);
        check(f.enters == 1 && !f.tasks.containsKey(350L), "early wireless entry");
        deadline.run();
        DanpungAutoProjection.onVideoFocusMode(f.a, 1);
        check(f.enters == 1 && f.tasks.size() == 1 && f.tasks.containsKey(800L),
                "late entry replay or video changed the play deadline");
        for (int reason = 0; reason <= 11; reason++) {
            f = new Fake();
            DanpungAutoProjection.onGpmStatus(f.a, 6);
            deadline = f.tasks.get(350L);
            f.rejectWake = reason == 0;
            DanpungAutoProjection.onVideoFocusMode(f.a, 1);
            if (reason == 8) DanpungAutoProjection.onVideoFocusMode(f.a, 0);
            if (reason == 9) f.noEnter = true;
            if (reason == 10) f.foreground = true;
            if (reason == 11) f.rejectEntry = true;
            f.blocked = reason;
            if (!f.rejectWake) f.fire(0);
            check(f.enters == 0 && f.tasks.get(350L) == deadline, "lost fallback " + reason);
            f.noEnter = f.foreground = f.rejectEntry = false;
            f.blocked = 0;
            f.fire(350);
            check(f.enters == 1, "ordinary deadline " + reason);
        }
        for (int mode : new int[]{0, 1}) {
            f = new Fake();
            f.a.mode = mode;
            DanpungAutoProjection.onGpmStatus(f.a, 6);
            DanpungAutoProjection.onVideoFocusMode(f.a, 1);
            check(!f.tasks.containsKey(0L) && f.tasks.containsKey(350L), "unknown or wired early entry");
        }
        f = new Fake();
        DanpungAutoProjection.onGpmStatus(f.a, 6);
        DanpungAutoProjection.onVideoFocusMode(f.a, 1);
        Runnable wake = f.tasks.get(0L);
        f.interrupt = "foreground";
        f.fire(0);
        wake.run();
        check(f.enters == 0 && f.tasks.size() == 2 && f.tasks.containsKey(350L),
                "old readiness entered replacement service");
        SystemClock.T += 350;
        DanpungAutoProjection.onVideoFocusMode(f.b, 1);
        check(!f.tasks.containsKey(0L), "deadline already due");
    }

    static void interrupt(String point) {
        Fake f = new Fake();
        f.interrupt = point;
        DanpungAutoProjection.onGpmStatus(f.a, 6);
        if (point.equals("foreground")) f.fire(350);
        else if (point.equals("video")) DanpungAutoProjection.onVideoFocusMode(f.a, 1);
        else if (!point.equals("post")) f.fire(1600);
        check(f.interrupt == null && f.enters + f.plays == 0, "stale effect at " + point);
        if (point.equals("media")) check(f.cancels == 0, "stale cancel");
        if (point.equals("cancel")) check(f.requests == 0, "stale request");
        if (point.equals("gain")) check(f.handoffs == 0, "stale gain");
        check(f.tasks.size() == 2 && f.raced.isEmpty(), "replacement tasks at " + point);
        f.fire(350);
        f.fire(1600);
        check(f.played == f.b && f.entered == f.b, "replacement lost at " + point);
    }

    static void guards() {
        for (int block = 1; block <= 8; block++) {
            Fake f = new Fake();
            f.blocked = block;
            DanpungAutoProjection.onGpmStatus(f.a, 6);
            f.fire(350);
            f.fire(1600);
            f.fire(1500);
            check(f.enters == (block == 8 ? 1 : 0) && f.requests == 0 && f.plays == 0 && f.tasks.isEmpty(), "guard " + block);
        }
        Fake f = new Fake();
        f.playing = f.foreground = true;
        DanpungAutoProjection.onGpmStatus(f.a, 6);
        f.fire(350);
        f.fire(1600);
        check(f.enters + f.plays + f.cancels == 0 && f.tasks.isEmpty(), "already active");
        DanpungAutoProjection.onGpmStatus(f.a, 1);
        f.playing = false;
        f.denied = true;
        DanpungAutoProjection.onGpmStatus(f.a, 6);
        f.fire(1600);
        f.denied = false;
        f.fire(1500);
        check(f.requests == 2 && f.plays == 1, "one retry");
        DanpungAutoProjection.onServiceDestroy(f.a);
        check(f.tasks.isEmpty(), "destroy cleanup");
        DanpungAutoProjection.onGpmStatus(f.b, 6);
        f.noEnter = f.noPlay = true;
        f.fire(350);
        f.fire(1600);
        check(f.enters == 0 && f.plays == 1, "disabled while waiting");
        f = new Fake();
        f.startsOnFocus = true;
        DanpungAutoProjection.onGpmStatus(f.a, 6);
        f.fire(1600);
        check(f.handoffs + f.plays == 0, "media started during focus");
        f = new Fake();
        f.denied = f.held = true;
        DanpungAutoProjection.onGpmStatus(f.a, 6);
        f.fire(1600);
        check(f.handoffs == 1 && f.plays == 1, "already held focus");
        for (int channel : new int[]{4, 20, 21}) {
            check(DanpungAutoProjection.selectAudioFrames(2, channel, 24, "large") == (channel == 21 ? 24 : 36), "wireless");
            check(DanpungAutoProjection.selectAudioFrames(1, channel, 24, "1") == 24, "wired");
            check(DanpungAutoProjection.selectAudioFrames(2, channel, 24, "0") == 24, "normal");
        }
    }

    static void musicResume() {
        for (int variant=0; variant<8; variant++) {
            Fake f=new Fake();
            f.resume=true;
            f.developer=variant!=7;
            f.a.peer="12:34:56:78:9A:BC";
            DanpungAutoProjection.onGpmStatus(f.a,6);
            f.fire(1600);
            check(f.plays==(f.developer?0:1),"unknown startup policy");
            int starts=f.plays;
            f.playing=variant!=1; f.held=variant!=2;
            DanpungAutoProjection.beforeWirelessLeave(f.a, true);
            f.playing=f.held=false;
            DanpungAutoProjection.onGpmStatus(f.a,1);
            if (variant==3) f.a.peer="12:34:56:78:9A:BD";
            if (variant==4) f.a.source=2;
            if (variant==5) f.a.mode=1;
            android.os.SystemClock.T += variant==6?1000000:5000;
            DanpungAutoProjection.onGpmStatus(f.a,6);
            f.fire(1600);
            check(f.plays-starts==((variant==0||variant==7)?1:0),"resume variant "+variant);
            if (variant>0 && variant<7) check(f.requests==0,"unexpected focus "+variant);
        }
    }

    public static void main(String[] args) {
        for (String point : new String[]{"cancel", "request", "gain"}) {
            for (int reason : new int[]{2, 3, 4, 5, 6, 8}) {
                Fake f = new Fake();
                f.blockAt = point;
                f.blockReason = reason;
                DanpungAutoProjection.onGpmStatus(f.a, 6);
                f.fire(1600);
                check(f.plays == 0 && f.handoffs == 0 && f.requests == ("cancel".equals(point) ? 0 : 1),
                        "AA focus guard changed at " + point + " reason=" + reason);
            }
        }
        String errors = "";
        for (String part : new String[]{"replace", "reconnect", "focus", "post", "foreground", "video", "media",
                "cancel", "request", "gain", "handoff", "guards", "earlyEntry"}) {
            try {
                if (part.equals("replace")) replace();
                else if (part.equals("reconnect")) reconnect();
                else if (part.equals("focus")) focus();
                else if (part.equals("earlyEntry")) earlyEntry();
                else if (part.equals("guards")) guards();
                else interrupt(part);
            } catch (AssertionError failure) { errors += " " + part + "(" + failure.getMessage() + ")"; }
        }
        DanpungAutoProjection.useRuntime(null);
        check(!locked && !wrongGain, "external call under lock or wrong gain");
        if (!errors.isEmpty()) throw new AssertionError(errors);
        observed();
        shortAbsence();
        musicResume();
        DanpungAutoProjection.useRuntime(null);
        System.out.println("HostAutoProjectionTest passed " + checks);
    }
}
