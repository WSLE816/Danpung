package kr.danpung;

import android.os.SystemClock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;

/** 실제 GPM 자동 진입·재생 예약에 종료, 새 세션, 콜백 재진입을 끼워 넣는다. */
public final class HostAutoProjectionTest {
    private static int checks;
    private static boolean locked, wrongGain;
    static boolean logging;
    static final ArrayList<String> ROWS = new ArrayList<String>();
    /** 순정 호출의 종류와 순서. 기록을 켜도 같아야 한다. */
    private static final StringBuilder CALLS = new StringBuilder();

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

    /** 순정 서비스 대역. 단풍의 실제 반사 호출이 부르며 이름이 같은 호출에서 예외를 던진다. */
    public static final class Stock {
        final Stock mAudioFocusManager = this;
        final String broken;
        Stock(String broken) { this.broken = broken; }
        private void call(String name) { if (name.equals(broken)) throw new IllegalStateException(name); }
        public int requestAudioFocus() { call("request"); return 1; }
        public void onStartMusicPlay() { call("play"); }
    }
    private static final DanpungAutoProjection.Runtime REAL = new DanpungAutoProjection.Runtime();

    static int facts() {
        try {
            java.lang.reflect.Field f = DanpungAutoProjection.class.getDeclaredField("history");
            f.setAccessible(true);
            return ((int[])f.get(null))[4];
        } catch (Exception error) { throw new AssertionError(error); }
    }

    static final class Fake extends DanpungAutoProjection.Runtime {
        final Service a = new Service(), b = new Service();
        final Map<Long, Runnable> tasks = new LinkedHashMap<Long, Runnable>();
        final ArrayList<Runnable> raced = new ArrayList<Runnable>();
        Object entered, played;
        int enters, plays, requests, cancels, handoffs, posts, reads, blocked;
        boolean playing, denied, foreground, noPlay, noEnter, rejectFocus, rejectWake, rejectEntry, startsOnFocus, held;
        boolean developer, resume;
        String interrupt;
        String blockAt;
        int changeAtEntry, entryReads;
        boolean startOnProperty, loseFocus, stopInFocus;
        int blockReason;
        Object stock;
        String buffer = "0";
        int audioMode = 2;

        Fake() {
            SystemClock.T = 10000L;
            kr.danpung.test.RuntimeFixture.replaceAutoRuntime(this);
        }
        void signal(String point) {
            CALLS.append(point).append(' ');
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
            CALLS.append("prop ");
            if (DanpungAutoProjection.PROP_AA_BUFFER.equals(key)) return buffer;
            if (DanpungAutoProjection.PROP_AUTOPLAY.equals(key)) {
                if (startOnProperty && handoffs != 0) playing = true;
                return noPlay ? "0" : "1";
            }
            if (DanpungAutoProjection.PROP_AUTOENTER.equals(key)) {
                if (changeAtEntry != 0 && ++entryReads == 2) {
                    if (changeAtEntry == 1) foreground = true;
                    if (changeAtEntry == 2) blocked = 4;
                    if (changeAtEntry == 3) a.peer = "12:34:56:78:9A:BD";
                    if (changeAtEntry == 4) DanpungAutoProjection.onVideoFocusMode(a, 0);
                    if (changeAtEntry == 5) DanpungAutoProjection.criticalUi(a,DanpungAutoProjection.currentGen(),4);
                }
                return noEnter ? "0" : "1";
            }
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
        public void removeCallbacks(Runnable r) { CALLS.append("remove "); tasks.values().remove(r); raced.remove(r); }
        void fire(long ms) {
            Runnable r = tasks.remove(ms);
            check(r != null, "no task at " + ms);
            r.run();
        }
        @Override int read(Object s,int query) {
            switch(query) {
                case 0: return blocked!=1?1:0;
                case 6: return blocked!=7?1:0;
                case 1: case 2: case 3: case 4: case 5: case 7: return blocked==query+1?1:0;
                case 8: signal("foreground"); return foreground ? 1 : 0;
                case 11: signal("regulation"); return 0;
                case 9: signal("media"); return playing ? 1 : 0;
                case 10:
                    CALLS.append("held ");
                    if (stopInFocus) DanpungAutoProjection.onServiceDestroy(s);
                    return held ? 1 : 0;
                default: throw new AssertionError("unexpected OEM query "+query);
            }
        }
        public int videoFocusProjected() { signal("video"); return 1; }
        public int audioFocusStateGain() { signal("gain"); if(loseFocus)held=false; return 1; }
        public boolean startMainActivity(Object s) {
            CALLS.append("enter ");
            if (rejectEntry) return false;
            entered = s;
            enters++;
            return true;
        }
        public int cancelTryGetAudioFocus(Object s) { cancels++; signal("cancel"); return 0; }
        public int requestAudioFocus(Object s) {
            requests++;
            signal("request");
            if (startsOnFocus) playing = true;
            return stock != null ? REAL.requestAudioFocus(stock) : denied ? 0 : 1;
        }
        public int setPhoneFocusState(Object s, int state, boolean unsolicited) {
            wrongGain |= state != 1 || !unsolicited;
            handoffs++;
            signal("handoff");
            return 0;
        }
        public boolean onStartMusicPlay(Object s) {
            CALLS.append("play ");
            played = s;
            plays++;
            return stock == null || REAL.onStartMusicPlay(stock);
        }
        public int audioStartMode(Object sink) { return audioMode; }
        public boolean laneLogOn() { locked |= Thread.holdsLock(DanpungAutoProjection.class); return logging; }
        public void noteAudio(String line) {
            locked |= Thread.holdsLock(DanpungAutoProjection.class);
            check(logging, "row written while recording is off");
            ROWS.add(line);
        }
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
        for (String value : new String[]{"000000000000","FF:ff:FF:FF:FF:FF","020000000000","02:00:00:00:00:00",
                "12-34-56-78-9A-bc","123456789abＣ","123456789abz",":123456789ABC"}) {
            check(kr.danpung.usbexisting.WirelessPolicy.peerKey(value,1)==null, "reject placeholder or bad shape");
        }
        check("123456789Abc".equals(kr.danpung.usbexisting.WirelessPolicy.peerKey("12-34-56-78-9A-bc",2)),
                "diagnostic spelling");
        check(kr.danpung.usbexisting.WirelessPolicy.peerKey("123456789abc",2)==null, "diagnostic pairs");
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

    static void sampledDisplay() {
        for (int reason=0; reason<=7; reason++) {
            Fake f=new Fake();
            DanpungAutoProjection.onGpmStatus(f.a,6);
            f.foreground=true;
            f.blockAt="regulation"; f.blockReason=reason;
            int[] data=new int[32];
            java.util.Arrays.fill(data,-19);
            DanpungAutoProjection.readDisplay(f.a,DanpungAutoProjection.currentGen(),data);
            check(data[2]==0 && data[3]==1 && data[4]==1 && data[5]==-19 && data[20]==-19,
                    "parked receiver sample boundaries");
            for (int i=0; i<7; i++) {
                int normal=i==0||i==6?1:0;
                check(data[6+i]==normal && data[13+i]==(reason==i+1?1-normal:normal),
                        "independent before/after observer "+i);
            }
            f.interrupt="foreground";
            DanpungAutoProjection.readDisplay(f.a,DanpungAutoProjection.currentGen(),data);
            check(data[3]==-1,"service changed in parked check");
            DanpungAutoProjection.readDisplay(f.a,DanpungAutoProjection.currentGen(),data);
            check(data[3]==-1 && data[2]==-1,"retired service cannot renew");
        }
    }

    static void critical() {
        Fake f = new Fake();
        DanpungAutoProjection.onGpmStatus(f.a, 6);
        long first = DanpungAutoProjection.currentGen();
        DanpungAutoProjection.onGpmStatus(f.a, 1);
        DanpungAutoProjection.onGpmStatus(f.a, 6);
        Runnable fresh = f.tasks.get(350L);
        check(first != DanpungAutoProjection.currentGen() && fresh != null, "fresh GPM connection");
        // GAL dequeued the previous hint before the service object was reused.
        DanpungAutoProjection.criticalUi(f.a,first,4);
        int[] sample = new int[32];
        DanpungAutoProjection.readDisplay(f.a,first,sample);
        check(sample[2]==-1 && sample[3]==-1, "unusable pre-reconnect park read");
        check(f.tasks.get(350L)==fresh,"an old native hint cancelled the new connection");
        f.fire(350);
        check(f.enters==1,"old hint cannot veto another connection's screen");
        f = new Fake();
        DanpungAutoProjection.onGpmStatus(f.a, 6);
        Runnable entry = f.tasks.get(350L);
        Runnable play = f.tasks.get(1600L);
        DanpungAutoProjection.criticalUi(f.b,DanpungAutoProjection.currentGen(),4);
        DanpungAutoProjection.criticalUi(f.a,DanpungAutoProjection.currentGen(),2);
        check(f.tasks.get(350L) == entry && f.tasks.get(1600L) == play && f.tasks.size()==2,
                "a foreign request or hint without video focus cannot act");
        DanpungAutoProjection.criticalUi(f.a,DanpungAutoProjection.currentGen(),4);
        entry.run();
        check(f.enters == 0 && f.tasks.get(1600L)==play && !f.tasks.containsKey(350L),
                "native critical UI revokes pending entry only");
        DanpungAutoProjection.onVideoFocusMode(f.a,1);
        DanpungAutoProjection.criticalUi(f.a,DanpungAutoProjection.currentGen(),2);
        check(!f.tasks.containsKey(0L) && f.enters==0,"a hint cannot recreate a cancelled entry");
        f=new Fake();
        DanpungAutoProjection.onGpmStatus(f.a,6);
        DanpungAutoProjection.onVideoFocusMode(f.a,1);
        Runnable early=f.tasks.get(0L);
        DanpungAutoProjection.criticalUi(f.a,DanpungAutoProjection.currentGen(),4);
        early.run();
        check(f.enters==0 && !f.tasks.containsKey(0L),"queued wake must honor native focus");
        for (int delay : new int[]{350,0}) {
            f=new Fake();
            DanpungAutoProjection.onGpmStatus(f.a,6);
            if (delay==0) DanpungAutoProjection.onVideoFocusMode(f.a,1);
            f.changeAtEntry=5;
            f.fire(delay);
            check(f.enters==0 && !f.tasks.containsKey(350L),
                    "native focus in final foreground check lost to detached entry "+delay);
            f.fire(delay==0?800:1600);
            check(f.plays==1,"a screen veto must leave audio reservations alone");
            DanpungAutoProjection.onGpmStatus(f.a,1);
            DanpungAutoProjection.onGpmStatus(f.a,6);
            f.fire(350);
            check(f.enters==1,"a new session cannot inherit a native UI indication");
        }
    }

    static void focus() {
        sampledDisplay();
        critical();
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
        String late = "";
        for (int when = 0; when < 2; ++when) for (int guard = 1; guard <= 7; guard++) {
            Fake changed = new Fake();
            changed.blockAt = "foreground";
            changed.blockReason = guard;
            DanpungAutoProjection.onGpmStatus(changed.a, 6);
            if (when == 0) changed.fire(350);
            else {
                DanpungAutoProjection.onVideoFocusMode(changed.a, 1);
                changed.fire(0);
                if (changed.tasks.containsKey(350L)) changed.fire(350);
            }
            if (changed.enters != 0) late += " " + when + "/" + guard;
        }
        check(late.isEmpty(), "late AA guard during foreground read" + late);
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
        loggingBuffer(f);
    }

    private static void loggingBuffer(Fake f) {
        boolean old=logging;
        logging=false;
        for (int channel : new int[]{4,20,21,3}) for(int transport:new int[]{1,2})
            for(String buf:new String[]{"large","1","0","","large ","LARGE",null,"large1"}) {
                f.buffer=buf;f.audioMode=transport;
                int expected=transport==2 && (channel==4 || channel==20)
                        && ("1".equals(buf) || "large".equals(buf)) ? 36 : 24;
                check(DanpungAutoProjection.aaAudioFrames(null,channel,24)==expected,"audio buffer "+channel);
            }
        logging=old;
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

    private static void ended(String name, String... expected) {
        check(ROWS.size() == expected.length, name + " rows " + ROWS);
        for (int i = 0; i < expected.length; i++) {
            String row = ROWS.get(i), fields = row.replaceFirst("^aaplay v=1 gen=[1-9][0-9]* ", "");
            check(!fields.equals(row) && fields.equals(expected[i]), name + " " + row);
        }
        ROWS.clear();
    }

    /** 자동 재생이 끝날 수 있는 모든 자리에 숫자 기록이 한 줄씩 남는다. */
    static void outcomes() {
        logging = true;
        ROWS.clear();
        for (int mode : new int[]{2, 1, 0}) {
            Fake f = new Fake();
            f.a.mode = mode;
            DanpungAutoProjection.onGpmStatus(f.a, 6);
            SystemClock.T += 1600;
            f.fire(1600);
            ended("sent", "try=1 res=1 step=4 ms=1600 wl=" + (mode == 2 ? 1 : mode == 1 ? 2 : 0)
                    + " guard=65 focus=1 held=0 play=0");
        }
        Fake f = new Fake();
        f.playing = true;
        DanpungAutoProjection.onGpmStatus(f.a, 6);
        DanpungAutoProjection.onVideoFocusMode(f.a, 1);
        SystemClock.T += 800;
        f.fire(800);
        ended("already playing", "try=1 res=2 step=0 ms=800 wl=1 guard=65 focus=-1 held=-1 play=1");
        f = new Fake();
        f.startsOnFocus = true;
        DanpungAutoProjection.onGpmStatus(f.a, 6);
        f.fire(1600);
        ended("started by focus", "try=1 res=2 step=2 ms=0 wl=1 guard=65 focus=1 held=0 play=1");
        f = new Fake();
        f.noPlay = true;
        DanpungAutoProjection.onGpmStatus(f.a, 6);
        DanpungAutoProjection.onGpmStatus(f.a, 1);
        ended("setting off", "try=1 res=3 step=0 ms=0 wl=1 guard=-1 focus=-1 held=-1 play=-1");
        f = new Fake();
        DanpungAutoProjection.onGpmStatus(f.a, 6);
        f.noPlay = true;
        f.fire(1600);
        ended("setting off while waiting", "try=1 res=3 step=0 ms=0 wl=1 guard=65 focus=-1 held=-1 play=0");
        f = new Fake();
        f.resume = f.developer = true;
        DanpungAutoProjection.onGpmStatus(f.a, 6);
        f.fire(1600);
        ended("not resumed", "try=1 res=4 step=0 ms=0 wl=1 guard=65 focus=-1 held=-1 play=0");
        for (int end = 0; end < 3; end++) {
            f = new Fake();
            DanpungAutoProjection.onGpmStatus(f.a, 6);
            SystemClock.T += 400;
            if (end == 0) DanpungAutoProjection.onGpmStatus(f.a, 1);
            if (end == 1) DanpungAutoProjection.onServiceDestroy(f.a);
            if (end == 2) DanpungAutoProjection.onGpmStatus(f.b, 6);
            ended("switched " + end, "try=1 res=5 step=0 ms=400 wl=1 guard=-1 focus=-1 held=-1 play=-1");
        }
        String[] points = {"cancel", "request", "gain", "handoff"};
        int[] steps = {1, 2, 2, 3};
        for (int i = 0; i < points.length; i++) {
            f = new Fake();
            f.interrupt = points[i];
            DanpungAutoProjection.onGpmStatus(f.a, 6);
            f.fire(1600);
            ended("switched at " + points[i], "try=1 res=5 step=" + steps[i] + " ms=0 wl=1 guard=65 focus="
                    + (i == 0 ? -1 : 1) + " held=" + (i < 2 ? -1 : 0) + " play=0");
        }
        int[] facts = {0, 64, 67, 69, 73, 81, 97, 1, 193};
        for (int reason = 1; reason <= 8; reason++) {
            f = new Fake();
            f.blocked = reason;
            DanpungAutoProjection.onGpmStatus(f.a, 6);
            SystemClock.T += 1600;
            f.fire(1600);
            SystemClock.T += 1500;
            f.fire(1500);
            String tail = " wl=1 guard=" + facts[reason] + " focus=-1 held=-1 play=0";
            ended("guard " + reason, "try=1 res=7 step=0 ms=1600" + tail, "try=2 res=8 step=0 ms=3100" + tail);
        }
        f = new Fake();
        f.blockAt = "cancel";
        f.blockReason = 4;
        DanpungAutoProjection.onGpmStatus(f.a, 6);
        f.fire(1600);
        ended("guard after cancel", "try=1 res=8 step=1 ms=0 wl=1 guard=73 focus=-1 held=-1 play=0");
        f = new Fake();
        f.denied = true;
        DanpungAutoProjection.onGpmStatus(f.a, 6);
        f.fire(1600);
        f.fire(1500);
        ended("focus refused", "try=1 res=9 step=2 ms=0 wl=1 guard=65 focus=0 held=0 play=0",
                "try=2 res=10 step=2 ms=0 wl=1 guard=65 focus=0 held=0 play=0");
        // 실제 반사 호출이 실패하면 명령을 보냈다고 적지 않는다. 재시도 횟수와 순서는 거절일 때와 같다.
        for (String broken : new String[]{"", "play"}) {
            f = new Fake();
            f.stock = new Stock(broken);
            DanpungAutoProjection.onGpmStatus(f.a, 6);
            f.fire(1600);
            ended("vehicle call " + broken, "try=1 res=" + (broken.isEmpty() ? 1 : 0)
                    + " step=4 ms=0 wl=1 guard=65 focus=1 held=0 play=0");
            check(f.plays == 1 && !f.tasks.containsKey(1500L), "failed play must not be repeated");
            check(((facts() & 64)!=0)==broken.isEmpty(), "only successful play request is published");
        }
        for (Object stock : new Object[]{new Stock("request"), new Object()}) {
            f = new Fake();
            f.stock = stock;
            DanpungAutoProjection.onGpmStatus(f.a, 6);
            f.fire(1600);
            f.fire(1500);
            ended("focus call failed", "try=1 res=9 step=2 ms=0 wl=1 guard=65 focus=-1 held=0 play=0",
                    "try=2 res=10 step=2 ms=0 wl=1 guard=65 focus=-1 held=0 play=0");
            check(f.requests == 2 && f.handoffs + f.plays == 0, "failed focus call changed the attempt");
        }
        kr.danpung.test.RuntimeFixture.replaceAutoRuntime(REAL);
    }

    static void finalGate() {
        StringBuilder bad=new StringBuilder();
        String a="12:34:56:78:9A:BC";
        for (int change=1;change<=4;change++) {
            Fake f=returning(60,true,a,a,2);
            f.changeAtEntry=change;
            f.fire(350);
            if (f.tasks.containsKey(500L)) f.fire(500);
            if (f.enters!=0 || f.entryReads<2)bad.append(" return=").append(change);
        }
        Fake f=new Fake();
        f.startOnProperty=true;
        DanpungAutoProjection.onGpmStatus(f.a,6);
        f.fire(1600);
        if (!f.playing || f.plays!=0) bad.append(" already-playing");
        f=new Fake();
        f.denied=f.held=f.loseFocus=true;
        DanpungAutoProjection.onGpmStatus(f.a,6);
        f.fire(1600);
        if(f.held || f.plays!=0 || f.handoffs!=0) bad.append(" lost-held-focus");
        f=new Fake();
        f.a.peer=a;
        DanpungAutoProjection.onGpmStatus(f.a,6);
        Runnable enter=f.tasks.get(350L), play=f.tasks.get(1600L);
        DanpungAutoProjection.beforeWirelessLeave(f.a,true);
        enter.run();play.run();
        if (f.enters + f.plays + f.requests != 0) bad.append(" leaving");
        f=new Fake();
        f.held=true;
        DanpungAutoProjection.onGpmStatus(f.a,6);
        check(DanpungAutoProjection.mediaPopupActive(f.a),"live popup");
        f.stopInFocus=true;
        if(DanpungAutoProjection.mediaPopupActive(f.a)) bad.append(" retired popup");
        f.stopInFocus=false;
        DanpungAutoProjection.onGpmStatus(f.b,6);
        if(DanpungAutoProjection.mediaPopupActive(f.a) || !DanpungAutoProjection.mediaPopupActive(f.b))
            bad.append(" replaced owner popup");
        check(bad.length()==0, "stale auto permission"+bad);
    }

    /** Both stock services expose these exact public signatures. */
    public static final class Projection {
        private final Projection mUtils=this, mAudioFocusManager=this, mMediaPlaybackInfo=this, mModeManager=this;
        int bad, starts, cancels, plays, grants;
        boolean fact(int id, boolean value) {
            if (bad==id) throw new IllegalStateException("read");
            return value;
        }
        public int getGpmStartMode() {return 2;}
        public boolean isGpmActivated(){return fact(1,true);}
        public boolean isPowerOff(){return fact(2,false);}
        public boolean isDisplayOff(){return fact(3,false);}
        public boolean isRearViewOn(){return fact(4,false);}
        public boolean cr(){return fact(5,false);}
        public boolean cB(){return fact(6,false);}
        public boolean bD(){return fact(7,true);}
        public boolean dO(){return fact(8,false);}
        public boolean cd(){return fact(9,false);}
        public boolean isMediaPlaying(){return fact(10,false);}
        public String hasAudioFocusPackageNameFromAudioFocusManager(){fact(11,false);return "";}
        public void startMainActivity(){starts++;}
        public void cancelTryGetAudioFocus(){cancels++;fact(12,true);}
        public int requestAudioFocus(){grants++;return 1;}
        public boolean hasAudioFocus(){return false;}
        public void setPhoneFocusState(int state,boolean unsolicited){fact(13,true);}
        public void onStartMusicPlay(){plays++;}
    }

    static void platformFailures() {
        StringBuilder bad=new StringBuilder();
        for(int failure=0;failure<=13;failure++){
            android.os.Handler.Q.clear();
            kr.danpung.test.RuntimeFixture.replaceAutoRuntime(REAL);
            android.os.SystemProperties.set(DanpungAutoProjection.PROP_AUTOENTER,"1");
            android.os.SystemProperties.set(DanpungAutoProjection.PROP_AUTOPLAY,"1");
            Projection p=new Projection();
            p.bad=failure;
            DanpungAutoProjection.onGpmStatus(p,6);
            android.os.Handler.runAll();
            android.os.Handler.runAll();
            int screen = failure==0 || failure==8 || failure>=10 ? 1 : 0;
            int music = failure==0 || failure==9 ? 1 : 0;
            int requests = failure==13 ? 1 : music;
            int cancels = failure==12 ? 1 : requests;
            if (p.starts!=screen || p.plays!=music || p.grants!=requests || p.cancels!=cancels) {
                bad.append(" #").append(failure).append('=').append(p.starts).append('/').append(p.plays);
            }
            DanpungAutoProjection.onServiceDestroy(p);
        }
        android.os.Handler.Q.clear();
        android.os.SystemProperties.S.remove(DanpungAutoProjection.PROP_AUTOENTER);
        android.os.SystemProperties.S.remove(DanpungAutoProjection.PROP_AUTOPLAY);
        check(bad.length()==0,"OEM read failed and granted automation"+bad);
    }

    private static void all() {
        platformFailures();
        finalGate();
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
        kr.danpung.test.RuntimeFixture.replaceAutoRuntime(REAL);
        check(!locked && !wrongGain, "external call under lock or wrong gain");
        if (!errors.isEmpty()) throw new AssertionError(errors);
        observed();
        shortAbsence();
        musicResume();
        kr.danpung.test.RuntimeFixture.replaceAutoRuntime(REAL);
    }

    public static final class Replaceable {
        Object mUtils, mModeManager;
        boolean call;
        int reads;
        public boolean cr() { reads++; return call; }
        public boolean isRearViewOn() { reads++; return call; }
    }

    private static void liveLookups() {
        Replaceable live = new Replaceable();
        Projection other = new Projection();
        live.mUtils = live.mModeManager = live;
        check(REAL.read(live, 4) == 0 && REAL.read(live, 3) == 0, "initial call and rear flags");
        live.call = true;
        check(REAL.read(live, 4) == 1 && REAL.read(live, 3) == 1 && live.reads == 4,
                "never reuse an earlier vehicle answer");
        live.mUtils = live.mModeManager = other;
        check(REAL.read(live, 4) == 0 && REAL.read(live, 3) == 0, "new targets on the same service");
        other.bad = 5;
        check(REAL.read(live, 4) == -1, "newly unavailable target remains unknown");
        other.bad = 0;
        live.mUtils = null;
        check(REAL.read(live, 4) == -1 && REAL.read(other, 4) == 0, "service replacement after null");
        check(REAL.read(live, 12) == -1 && REAL.read(live, -1) == -1, "adapter slots are not vehicle queries");
        live.mUtils = live;
        check(REAL.read(live, 4) == 1 && live.reads == 5, "replacement did not retain previous fields");
    }

    public static void main(String[] args) {
        liveLookups();
        all();
        String quiet = CALLS.toString();
        CALLS.setLength(0);
        logging = true;
        all();
        check(quiet.equals(CALLS.toString()), "recording changed a vehicle call");
        Map<String, Integer> connections = new LinkedHashMap<String, Integer>();
        for (String row : ROWS) {
            String gen = row.split(" ")[2];
            Integer rows = connections.get(gen);
            connections.put(gen, rows == null ? 1 : rows + 1);
            check(row.matches("aaplay v=1( [a-z]+=-?[0-9]{1,8}){10}"), "not numeric " + row);
        }
        for (Map.Entry<String, Integer> entry : connections.entrySet())
            check(entry.getValue() <= 2, "more than two rows " + entry);
        outcomes();
        logging=true;
        Fake sink=new Fake();
        sink.buffer="large";
        check(DanpungAutoProjection.aaAudioFrames(sink,20,24)==36,"AAC media return");
        check(DanpungAutoProjection.aaAudioFrames(sink,21,24)==24,"AAC guidance return");
        check(ROWS.size()==2 && ROWS.get(0).endsWith(" ch=20 mode=2 frames=36 aac=1 buf=1")
                && ROWS.get(1).endsWith(" ch=21 mode=2 frames=24 aac=1 buf=1"), "actual audio row "+ROWS);
        ROWS.clear();
        check(!locked, "row written under lock");
        System.out.println("HostAutoProjectionTest passed " + checks);
    }
}
