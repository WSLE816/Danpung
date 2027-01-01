package kr.danpung;

import kr.danpung.test.RuntimeFixture;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

public final class MediaPopupTest {
    private static final String[][] V3_SPEC = {
        {"v", "3", "3"},
        {"src", "1", "2"},
        {"hook", "1", "4"},
        {"changed", "0", "1"},
        {"active", "0", "1"},
        {"state", "-1", "4"},
        {"kind", "0", "4"},
        {"rule", "0", "15"},
        {"why", "0", "24"},
        {"input", "0", "1"},
        {"auto", "0", "1"},
        {"tlen", "0", "512"},
        {"pos_ms", "-1", "86400000"},
        {"dur_ms", "-1", "86400000"},
        {"rem_ms", "-999999", "86400000"},
        {"rst_ms", "-1", "999999"},
        {"key_ms", "-1", "99999"},
        {"touch_ms", "-1", "99999"},
        {"keys", "0", "999999"},
        {"titles", "0", "999999"},
        {"dir", "0", "2"},
    };

    private static void check(int want, int got) {
        if (want != got) throw new AssertionError("expected " + want + ", got " + got);
    }

    private static void checkTrue(boolean ok, String msg) {
        if (!ok) throw new AssertionError(msg);
    }

    private static void verifyV3Grammar(String line) {
        String body = line;
        int idx = body.indexOf("media v=3 ");
        checkTrue(idx >= 0, "missing media v=3 prefix: " + line);
        body = body.substring(idx + "media ".length());
        String[] parts = body.split(" ", -1);
        check(V3_SPEC.length, parts.length);
        for (int i = 0; i < V3_SPEC.length; i++) {
            String key = V3_SPEC[i][0];
            long min = Long.parseLong(V3_SPEC[i][1]);
            long max = Long.parseLong(V3_SPEC[i][2]);
            String token = parts[i];
            int eq = token.indexOf('=');
            checkTrue(eq > 0 && key.equals(token.substring(0, eq)),
                    "field " + i + " expected " + key + " in: " + token + " (" + line + ")");
            String valStr = token.substring(eq + 1);
            checkTrue(!valStr.equals("-0") && !(valStr.length() > 1 && valStr.startsWith("0"))
                    && !(valStr.length() > 2 && valStr.startsWith("-0")),
                    "non-canonical integer in " + token);
            long val = Long.parseLong(valStr);
            checkTrue(val >= min && val <= max,
                    "out of domain " + token + " not in [" + min + ".." + max + "]");
        }
    }

    private static void cpCompletionSequence(boolean auto) {
        android.os.SystemProperties.set("persist.danpung.media.autopopup", auto ? "1" : "0");
        android.os.SystemClock.T = 1000;
        DanpungMediaPopup.cpReset();
        if (DanpungMediaPopup.cpTitle("track0", 2, false, true, 1))
            throw new AssertionError("first CP title");
        DanpungMediaPopup.cpPosition(0);
        int[] durations = {181021, 163021, 156021};
        int[] intervals = {180970, 162990, 156010};
        for (int i = 0; i < durations.length; i++) {
            DanpungMediaPopup.cpDuration(durations[i]);
            android.os.SystemClock.T += intervals[i];
            if (DanpungMediaPopup.cpTitle("track" + (i + 1), 2, false, true, 1) != auto)
                throw new AssertionError("successive CP completion " + i);
        }
    }

    public static void main(String[] args) throws Exception {
        for (boolean previous : new boolean[] {true, false}) {
            DanpungMediaPopup.cpReset();
            android.os.SystemClock.T = 1000;
            DanpungMediaPopup.cpTitle("fixture", 2, false, true, 1);
            DanpungMediaPopup.cpPosition(20000);
            DanpungMediaPopup.cpPhysicalKey(previous);
            android.os.SystemClock.T += 100;
            check(previous ? 1 : 0, DanpungMediaPopup.cpPositionRewind(0) ? 1 : 0);
            check(0, DanpungMediaPopup.cpPositionRewind(100) ? 1 : 0);
            check(0, DanpungMediaPopup.cpTitle("fixture", 2, false, true, 1) ? 1 : 0);
        }
        DanpungMediaPopup m = new DanpungMediaPopup();
        check(0, m.change("a", 186000, false, true, 0));
        m.clock(180000, true, 10000);
        check(2, m.change("b", 182000, false, true, 16300));
        check(0, m.change("b", 182000, true, true, 16500));
        check(3, m.change("c", 140000, false, true, 25000));
        m.key(false, 25100);
        check(0, m.change("c", 140000, false, true, 25200));
        check(1, m.change("d", 165000, false, true, 25500));
        m.clock(100, true, 25600);
        check(2, m.change("e", 190000, false, true, 190500));
        m.key(false, 190520);
        check(1, m.change("f", 120000, false, true, 190570));
        check(0, m.change("f", 120000, false, true, 190650));
        check(0, m.change("g", 0, true, false, 195000));
        m.clock(5000, true, 200000);
        check(4, m.change("h", 10000, false, true, 205000));
        m.clock(2000, false, 205100);
        check(0, m.change("i", 10000, false, true, 225000));
        m.clear();
        check(0, m.change("j", 20000, true, true, 300000));
        check(0, m.change("k", 20000, false, true, 305000));
        m.clock(19500, true, 310000);
        m.clock(0, true, 310500); // The next track's zero position arrived before its title.
        check(2, m.change("l", 80000, false, true, 310700));
        m.source("player A");
        m.source("player B");
        check(0, m.change("first", 150000, false, true, 312000));
        m.key(true, 312500);
        check(1, m.change("first", 150000, true, true, 312600));
        check(0, m.change("first", 150000, true, true, 312800));
        for (int nextPosition = 0; nextPosition <= 2000; nextPosition += 1000) {
            m.clear();
            m.change("before", 186000, false, true, 0);
            m.clock(180000, true, 10000);
            m.clock(nextPosition, true, 16300);
            check(2, m.change("after", 190000, false, true, 16400));
        }
        // Fail-closed popup policy: when auto=false, ONLY explicit KEY (1) is allowed!
        checkTrue(DanpungMediaPopup.enabled(1, false) && DanpungMediaPopup.enabled(1, true)
                && !DanpungMediaPopup.enabled(2, false) && DanpungMediaPopup.enabled(2, true)
                && !DanpungMediaPopup.enabled(3, false) && DanpungMediaPopup.enabled(3, true)
                && !DanpungMediaPopup.enabled(4, false) && DanpungMediaPopup.enabled(4, true)
                && !DanpungMediaPopup.enabled(0, false) && !DanpungMediaPopup.enabled(0, true),
                "popup fail-closed policy");
        cpCompletionSequence(false);
        cpCompletionSequence(true);
        m.clear();
        m.change("initial", 120000, false, true, 1000);
        m.clock(10000, true, 11000);
        m.length(125000, 12000);
        check(3, m.change("live stream", -1, false, true, 50000));
        m.clock(20000, true, 70000);
        check(4, m.change("next", -1, false, true, 73000));
        delayedAndSparse();

        android.os.SystemProperties.set("persist.danpung.media.autopopup", "0");
        DanpungMediaPopup.aaReset();
        android.os.SystemClock.T = 50000;
        DanpungMediaPopup.aaTitle("first", 180, false, true);
        DanpungMediaPopup.aaStatus(3, "player", 30);
        check(0, DanpungMediaPopup.aaTitle("first", 180, false, true) ? 1 : 0);
        // Paused mid-track without HU key/touch stays suppressed when auto=0, fires when touched or auto=1!
        check(0, DanpungMediaPopup.aaTitle("second", 190, false, true) ? 1 : 0);
        DanpungMediaPopup.aaTouch(1); // ACTION_UP on HU screen
        android.os.SystemClock.T += 200;
        check(1, DanpungMediaPopup.aaTitle("third", 200, false, true) ? 1 : 0);
        android.os.SystemProperties.set("persist.danpung.media.autopopup", "1");
        android.os.SystemClock.T += 200;
        check(1, DanpungMediaPopup.aaTitle("fourth", 210, false, true) ? 1 : 0);
        android.os.SystemProperties.set("persist.danpung.media.autopopup", "0");

        android.os.SystemProperties.THROW = true;
        try {
            DanpungMediaPopup.aaReset();
            DanpungMediaPopup.aaTitle("first", 180, false, true);
        } finally {
            android.os.SystemProperties.THROW = false;
        }

        verifyFieldFalseAutoAdvanceFixes();
        verifyTouchAndRewindChain();
        verifyV3AndPostmortemRing();
        verifyLockFreeTouchAndRingRotation();
        navigationFocus();
        pendingFocus();
        rawActions();
        queuedSnapshots();
        System.out.println("physical, automatic, mid-track, duplicate, inactive, touch, v3, ring, lock-free touch,"
                + " async ring and .prev rotation passed");
    }

    private static void navigationFocus() {
        check(30, kr.danpung.dnative.DLanesProbe.focusMeters(0));
        check(80, kr.danpung.dnative.DLanesProbe.focusMeters(-1));
        check(112, kr.danpung.dnative.DLanesProbe.focusMeters(50));
        check(223, kr.danpung.dnative.DLanesProbe.focusMeters(100));
        android.os.SystemProperties.set("persist.danpung.media.autopopup", "1");
        android.os.SystemProperties.set("persist.danpung.nav.focus", "1");
        android.os.SystemClock.T = 99000;
        RuntimeFixture.resetWindow();
        DanpungStandard.window(false);
        DanpungStandard.sample(50, 99000);
        DanpungMediaPopup.aaReset();
        DanpungMediaPopup.aaStatus(2, "player", 5);
        DanpungMediaPopup.aaTitle("baseline", 180, false, true);
        DanpungStandard.shownDistance(100f, 0);
        DanpungStandard.tbtAa(13, 0, 90f, 100f, 0, 0, 0, 20, 0);
        checkTrue(DanpungMediaPopup.aaTitle("unconfirmed", 180, false, true), "no receipt, no focus");
        DanpungMainOwner.sent(1);
        DanpungStandard.barAa(13, 20);
        checkTrue(!DanpungMediaPopup.aaTitle("automatic", 180, false, true), "near AA");
        DanpungStandard.sample(0, 99000);
        DanpungMainOwner.sent(1);
        DanpungStandard.barAa(13, 20);
        checkTrue(!DanpungMediaPopup.aaTitle("stopped", 180, false, true), "red light");
        DanpungMediaPopup.aaKey(87, true, 0);
        checkTrue(DanpungMediaPopup.aaTitle("manual", 180, false, true), "manual AA");
        DanpungStandard.shownDistance(800f, 0);
        DanpungStandard.tbtAa(13, 0, 90f, 800f, 0, 0, 0, 0, 0);
        DanpungMainOwner.sent(1);
        DanpungStandard.barAa(13, 0);
        checkTrue(DanpungMediaPopup.aaTitle("beyond", 180, false, true), "new distant turn");
        DanpungMediaPopup.cpReset();
        DanpungMediaPopup.cpTitle("baseline", 2, false, true, 1);
        DanpungStandard.shownDistance(25f, 0);
        DanpungStandard.tbtCp(32, 0, 0f, 25f, 0, 0, 0, 20, 0);
        DanpungMainOwner.sent(2);
        DanpungStandard.barCp(32, 20);
        checkTrue(!DanpungMediaPopup.cpTitle("automatic", 2, false, true, 1), "CP roundabout");
        checkTrue(DanpungMediaPopup.cpTitle("direct", 2, true, true, 1), "manual CP");
        checkTrue(!DanpungMediaPopup.cpTitle("automated 2", 2, false, true, 1), "CP hold after skip");
        checkTrue(!DanpungMediaPopup.cpTitle("latest", 2, false, true, 1), "CP hold latest");
        DanpungMainOwner.cleared(2);
        checkTrue(DanpungMediaPopup.cpTitle("latest", 2, false, true, 1), "redelivery while fresh");
        checkTrue(!DanpungMediaPopup.cpTitle("latest", 2, false, true, 1), "redelivery once only");
        DanpungMainOwner.sent(2);
        DanpungStandard.barCp(32, 20);
        checkTrue(!DanpungMediaPopup.cpTitle("expired", 2, false, true, 1), "CP hold while near");
        android.os.SystemClock.T += 4000L;
        checkTrue(!DanpungMediaPopup.cpTitle("expired", 2, false, true, 1), "duplicate cannot extend hold");
        android.os.SystemClock.T += 1001L;
        DanpungMainOwner.cleared(2);
        checkTrue(!DanpungMediaPopup.cpTitle("expired", 2, false, true, 1), "stale title dropped");
        checkTrue(DanpungMediaPopup.cpTitle("finished", 2, false, true, 1), "CP clear");
        android.os.SystemProperties.set("persist.danpung.media.autopopup", "0");
        android.os.SystemProperties.set("persist.danpung.nav.focus", "0");
    }

    private static void rawActions() {
        android.os.SystemClock.T=52000;
        android.os.SystemProperties.set("persist.danpung.media.autopopup", "0");
        for (int key=86;key<=89;key++) for (int result : new int[] {-1,0,1})
                for (boolean down : new boolean[]{false,true}) {
            DanpungMediaPopup.aaReset();
            DanpungMediaPopup.aaTitle("start",20,false,true);
            DanpungMediaPopup.aaStatus(2,"origin",0);
            DanpungMediaPopup.aaKey(key,down,result);
            DanpungMediaPopup.aaStatus(2,"",1);
            DanpungMediaPopup.aaStatus(2,null,1);
            DanpungMediaPopup.aaStatus(2,"origin",1);
            boolean sent=DanpungMediaPopup.aaTitle("next",20,false,true);
            checkTrue(sent==(result==0 && down && (key==87 || key==88)), "AA "+key+"/"+result+"/"+down);
        }
        for (int raw : new int[]{-1,0,1,2,3,Integer.MAX_VALUE}) {
            DanpungMediaPopup.cpReset();
            DanpungMediaPopup.cpTitle("start",2,false,true,1);
            DanpungMediaPopup.cpPhysicalKey(false);
            boolean sent=DanpungMediaPopup.cpTitle("change",raw,true,true,1);
            checkTrue(sent==(raw==2), "CP source "+raw);
            checkTrue(DanpungMediaPopup.cpTitle("final",2,false,true,1)==!sent, "CP key "+raw);
        }
    }

    private static final class Recorder implements DanpungSnapshot.Sink {
        final StringBuilder text = new StringBuilder();
        public void persist(String root,int epoch,String body) { text.append(root).append(epoch).append(body); }
    }
    private static void queuedSnapshots() {
        Object io = new Object();
        Recorder a = new Recorder(), b = new Recorder();
        DanpungSnapshot sessions = new DanpungSnapshot("test-session",io,a,a);
        DanpungSnapshot players = new DanpungSnapshot("test-player",io,a,b);
        synchronized(io) {
            String[] rows={"first","last"};
            sessions.submit(a,"R",0,rows,0);
            sessions.submit(a,"R",0,rows,1);
            sessions.submit(a,"R",1,new String[]{"n"},0);
            sessions.submit(a,"R",1,new String[]{"current"},0);
            players.submit(a,"A",1,rows,0);
            players.submit(b,"B",2,rows,1);
            rows[0]="caller mutation";
            players.submit(a,"A",1,rows,0);
            checkTrue(a.text.length()+b.text.length()==0,"no blocking IO while publishing");
            sessions.drain();
            checkTrue("R0last\nfirst\nR1current\n".equals(a.text.toString()),"independent session tails "+a.text);
            a.text.setLength(0);
            players.drain();
            checkTrue("A1caller mutation\nlast\n".equals(a.text.toString())
                    && "B2last\nfirst\n".equals(b.text.toString()),"independent player slots");
        }
    }

    private static void pendingFocus() {
        StringBuilder failed=new StringBuilder();
        android.os.SystemProperties.set("persist.danpung.media.autopopup", "1");
        android.os.SystemProperties.set("persist.danpung.nav.focus", "0");
        for (int src=1;src<=2;src++) for (int event=0;event<7;event++) {
            final int role=src, which=event;
            android.os.SystemClock.T = 99000;
            if(src==1) {
                DanpungMediaPopup.aaReset();
                DanpungMediaPopup.aaStatus(2,"player",1);
                DanpungMediaPopup.aaTitle("base",90,false,true);
            } else {
                DanpungMediaPopup.cpReset();
                DanpungMediaPopup.cpTitle("base",2,false,true,1);
            }
            final boolean[] nested={false};
            android.os.SystemProperties.focusGate = new Runnable() {
                public void run() {
                    if(which==1) android.os.SystemClock.T+=5001;
                    if(which==2) android.os.SystemClock.T--;
                    if(which==3) {
                        if(role==1) DanpungMediaPopup.aaReset(); else DanpungMediaPopup.cpReset();
                    }
                    if(which==4) nested[0]=role==1 ? DanpungMediaPopup.aaTitle("fresh",90,true,true)
                            : DanpungMediaPopup.cpTitle("fresh",2,true,true,1);
                    if(which==5) android.os.SystemClock.T+=5000;
                    if(which==6) android.os.SystemProperties.set("persist.danpung.media.autopopup","0");
                }
            };
            boolean shown=src==1 ? DanpungMediaPopup.aaTitle("earlier",90,false,true)
                    : DanpungMediaPopup.cpTitle("earlier",2,false,true,1);
            if(shown!=(event==0||event==5) || nested[0]!=(event==4)
                    || android.os.SystemProperties.focusGate!=null)failed.append(" ").append(src).append('/').append(event);
            android.os.SystemProperties.focusGate=null;
            android.os.SystemProperties.set("persist.danpung.media.autopopup","1");
        }
        android.os.SystemProperties.set("persist.danpung.media.autopopup","0");
        checkTrue(failed.length()==0,"stale deferred popup"+failed);
    }

    private static void delayedAndSparse() {
        DanpungMediaPopup m = new DanpungMediaPopup();
        m.clock(-1, true, 10);
        check(0, m.change("first", 0, false, true, 10));
        check(4, m.change("second", 0, false, true, 20)); // phone sent no position or duration
        check(0, m.change("second", 0, false, true, 30));
        m.key(false, 100);
        m.key(true, 200);
        check(0, m.change("second", 0, true, true, 500)); // not evidence of a real NEXT
        check(1, m.change("third", 0, false, true, 4900));
        check(1, m.change("fourth", 0, false, true, 5100));
        check(0, m.change("fourth", 0, false, true, 5101));
        m.length(60000, 5300);
        m.clock(8000, true, 5400);
        m.length(60000, 5500); // same duration, next song's length precedes title
        check(3, m.change("fifth", 0, false, true, 5600));
        check(2, m.change("sixth", 0, false, true, 65600));
        m.key(true, 66000);
        m.clock(10000, true, 66100);
        m.clock(0, true, 66200);
        check(1, m.change("sixth", 0, false, true, 66300));
        check(0, m.change("sixth", 0, false, true, 66400));
        m.key(false, 67000);
        m.clear();
        check(0, m.change("new session", 20000, false, true, 67010));
        m.clock(1000, true, 67100);
        m.key(false, 67200);
        check(3, m.change("late", 30000, false, true, 72201)); // expired cannot claim a key
        m.clock(1500, true, 72300);
        check(0, m.change("background", 30000, false, false, 72400));

        // Retired persist.danpung.detail.log must NOT enable logging when persist.danpung.log=0.
        android.util.Log.LINES.clear();
        android.os.SystemProperties.set("persist.danpung.log", "0");
        android.os.SystemProperties.set("persist.danpung.detail.log", "1");
        DanpungLog.reset();
        DanpungMediaPopup.cpReset();
        DanpungMediaPopup.cpIngress(1);
        checkTrue(android.util.Log.LINES.isEmpty(), "retired detail.log must be ignored");
        android.os.SystemProperties.set("persist.danpung.detail.log", "0");

        // With persist.danpung.log=1 (DanpungLog.on()), both media v=2 and media v=3 emit numeric-only lines.
        android.os.SystemProperties.set("persist.danpung.log", "1");
        DanpungLog.reset();
        DanpungMediaPopup.cpReset();
        DanpungMediaPopup.cpIngress(1);
        if (DanpungMediaPopup.cpTitle("SYNTHETIC_SECRET", 1, false, true, 1))
            throw new AssertionError("cached stock replay");
        DanpungMediaPopup.cpIngress(2);
        DanpungMediaPopup.cpTitle("SYNTHETIC_SECRET", 2, false, true, 1);
        DanpungMediaPopup.cpPhysicalKey(false);
        DanpungMediaPopup.cpGate(14);
        String rows = android.util.Log.LINES.toString();
        if (rows.contains("SECRET") || !rows.contains("why=12") || !rows.contains("why=14")
                || !rows.contains("why=2 ") || !rows.contains("keys=1 titles=2"))
            throw new AssertionError("numeric diagnostics v=2/v=3");
        int v3Count = 0;
        for (String line : android.util.Log.LINES) {
            if (line.contains("media v=3 ")) {
                verifyV3Grammar(line);
                v3Count++;
            }
        }
        checkTrue(v3Count >= 4, "expected media v=3 lines alongside v=2");
        android.os.SystemProperties.set("persist.danpung.log", "0");
        DanpungLog.reset();

        // U2: transient empty title preserves manual skip state & baseline; pause/resume stays silent.
        android.os.SystemProperties.set("persist.danpung.media.autopopup", "0");
        DanpungMediaPopup.cpReset();
        android.os.SystemClock.T = 100000;
        check(0, DanpungMediaPopup.cpTitle("song1", 2, false, true, 1) ? 1 : 0);
        // 1. Physical key -> "" -> "song2"
        DanpungMediaPopup.cpPhysicalKey(false);
        android.os.SystemClock.T += 50;
        check(0, DanpungMediaPopup.cpTitle("", 2, false, true, 1) ? 1 : 0);
        android.os.SystemClock.T += 100;
        check(1, DanpungMediaPopup.cpTitle("song2", 2, false, true, 1) ? 1 : 0);
        // 2. Confirmed remote skip -> "" -> "song3"
        android.os.SystemClock.T += 100;
        check(0, DanpungMediaPopup.cpTitle("", 2, false, true, 1) ? 1 : 0);
        android.os.SystemClock.T += 100;
        check(1, DanpungMediaPopup.cpTitle("song3", 2, true, true, 1) ? 1 : 0);
        // 3a. Unconfirmed unknown-timing change without HU key/touch -> suppressed when autopopup=0!
        android.os.SystemClock.T += 100;
        check(0, DanpungMediaPopup.cpTitle("", 2, false, true, 1) ? 1 : 0);
        android.os.SystemClock.T += 100;
        check(0, DanpungMediaPopup.cpTitle("song4", 2, false, true, 1) ? 1 : 0);
        // 3b. Head-unit touchscreen tap -> "" -> "song4b" -> fires KEY even with autopopup=0!
        DanpungMediaPopup.cpTouch(false);
        android.os.SystemClock.T += 100;
        check(0, DanpungMediaPopup.cpTitle("", 2, false, true, 1) ? 1 : 0);
        android.os.SystemClock.T += 100;
        check(1, DanpungMediaPopup.cpTitle("song4b", 2, false, true, 1) ? 1 : 0);
        // 4. Pause/resume transient empty title -> "" -> "" -> "song4b" (same title, no key -> false)
        android.os.SystemClock.T += 100;
        check(0, DanpungMediaPopup.cpTitle("", 2, false, true, 2) ? 1 : 0);
        android.os.SystemClock.T += 50;
        check(0, DanpungMediaPopup.cpTitle("", 2, false, true, 2) ? 1 : 0);
        android.os.SystemClock.T += 100;
        check(0, DanpungMediaPopup.cpTitle("song4b", 2, false, true, 1) ? 1 : 0);
        // 5. Fresh session with CP.title == null + physical key -> first real track shows popup!
        DanpungMediaPopup.cpReset();
        android.os.SystemClock.T += 1000;
        DanpungMediaPopup.cpPhysicalKey(false);
        android.os.SystemClock.T += 100;
        check(1, DanpungMediaPopup.cpTitle("firstAfterKey", 2, false, true, 1) ? 1 : 0);
        // 6. Fresh session with initial "" (even right after tapping into CarPlay!) and no physical key -> baseline (false).
        DanpungMediaPopup.cpReset();
        android.os.SystemClock.T += 1000;
        DanpungMediaPopup.cpTouch(false);
        check(0, DanpungMediaPopup.cpTitle("", 2, false, true, 1) ? 1 : 0);
        android.os.SystemClock.T += 100;
        check(0, DanpungMediaPopup.cpTitle("freshBaseline", 2, false, true, 1) ? 1 : 0);

        // 7. P2-1(a): Momentary focus loss on new title retains unexpired manual key for one-shot fire on focus return.
        for (int autoFlag = 0; autoFlag <= 1; autoFlag++) {
            android.os.SystemProperties.set("persist.danpung.media.autopopup", String.valueOf(autoFlag));
            for (boolean withBlank : new boolean[]{false, true}) {
                DanpungMediaPopup.cpReset();
                android.os.SystemClock.T += 10000;
                check(0, DanpungMediaPopup.cpTitle("trackA", 2, false, true, 1) ? 1 : 0);
                DanpungMediaPopup.cpPhysicalKey(false);
                android.os.SystemClock.T += 30;
                if (withBlank) {
                    check(0, DanpungMediaPopup.cpTitle("", 2, false, false, 1) ? 1 : 0);
                    android.os.SystemClock.T += 20;
                }
                check(0, DanpungMediaPopup.cpTitle("trackB", 2, false, false, 1) ? 1 : 0);
                android.os.SystemClock.T += 100; // focus returns with same title
                check(1, DanpungMediaPopup.cpTitle("trackB", 2, false, true, 1) ? 1 : 0);
                android.os.SystemClock.T += 50; // one-shot: repeat stays silent
                check(0, DanpungMediaPopup.cpTitle("trackB", 2, false, true, 1) ? 1 : 0);
            }
        }
        // Expired deferred manual key (> 5000ms) does not fire on late focus return.
        DanpungMediaPopup.cpReset();
        android.os.SystemClock.T += 10000;
        check(0, DanpungMediaPopup.cpTitle("trackExpA", 2, false, true, 1) ? 1 : 0);
        DanpungMediaPopup.cpPhysicalKey(false);
        android.os.SystemClock.T += 50;
        check(0, DanpungMediaPopup.cpTitle("trackExpB", 2, false, false, 1) ? 1 : 0);
        android.os.SystemClock.T += 5001;
        check(0, DanpungMediaPopup.cpTitle("trackExpB", 2, false, true, 1) ? 1 : 0);

        // 8. P2-1(b): Auto-advance across transient "" (99.9s -> 0s -> "" -> B) stays AUTO (0 when auto=0, 1 when auto=1).
        for (int autoFlag = 0; autoFlag <= 1; autoFlag++) {
            android.os.SystemProperties.set("persist.danpung.media.autopopup", String.valueOf(autoFlag));
            DanpungMediaPopup.cpReset();
            android.os.SystemClock.T += 10000;
            check(0, DanpungMediaPopup.cpTitle("autoSongA", 2, false, true, 1) ? 1 : 0);
            DanpungMediaPopup.cpDuration(100000);
            DanpungMediaPopup.cpPosition(99900);
            android.os.SystemClock.T += 100;
            DanpungMediaPopup.cpPosition(0);
            android.os.SystemClock.T += 50;
            check(0, DanpungMediaPopup.cpTitle("", 2, false, true, 1) ? 1 : 0);
            android.os.SystemClock.T += 50;
            check(autoFlag, DanpungMediaPopup.cpTitle("autoSongB", 2, false, true, 1) ? 1 : 0);
        }
        android.os.SystemProperties.set("persist.danpung.media.autopopup", "0");
    }

    /** Reproduces and blocks all 11 real-car false auto-advance popups (CP 8 + Casper AA 3). */
    private static void verifyFieldFalseAutoAdvanceFixes() {
        android.os.SystemProperties.set("persist.danpung.media.autopopup", "0");

        // 1. First-track hasPosition preservation when clock() arrives BEFORE initial title (CP cases 1-2 & AA case 1):
        DanpungMediaPopup.cpReset();
        android.os.SystemClock.T = 10000;
        DanpungMediaPopup.cpPlaying(1);
        DanpungMediaPopup.cpPosition(40000); // position arrived 100ms before first cpTitle!
        DanpungMediaPopup.cpDuration(200000);
        android.os.SystemClock.T += 100;
        check(0, DanpungMediaPopup.cpTitle("first_with_prior_pos", 2, false, true, 1) ? 1 : 0);
        // Play remaining 159.9s with zero further cpPosition callbacks -> natural completion (AUTO, suppressed)!
        android.os.SystemClock.T += 159900;
        check(0, DanpungMediaPopup.cpTitle("second_after_prior_pos", 2, false, true, 1) ? 1 : 0);

        // 2. pendingDuration early arrival (> 1500ms, within 10s) double-clobber & cascade (CP cases 3-4):
        // Song A is 240s; Song B's cpDuration(170s) arrives 2.5s early when Song A is at 238s.
        // Old code overwrote Song A's duration with 170s (remaining = -68s -> why=9 false popup!) AND wiped Song B's duration to -1!
        DanpungMediaPopup m = new DanpungMediaPopup();
        check(0, m.change("songA_240", -1, false, true, 1000));
        m.length(240000, 1100);
        m.clock(237500, true, 238500);
        m.length(170000, 238600); // Song B's duration arrives 2400ms (> 1500ms!) before Song B's title!
        check(2, m.change("songB_170", -1, false, true, 241000)); // Song A judged against 240s -> AUTO (2)!
        // Song B inherited fresh pendingDuration=170000 (not wiped to -1!), so 169s later Song B->C is also AUTO (2)!
        check(2, m.change("songC_next", -1, false, true, 410000));

        // 3. cpPosition(0) -> cpPosition(1000) -> cpPosition(2000) -> cpPosition(3000) arriving 3.5s before cpTitle (CP cases 5-6):
        // Old code wiped endResetAt=-1 as soon as cpPosition(2000) (> 1500ms) ticked!
        DanpungMediaPopup.cpReset();
        android.os.SystemClock.T = 500000;
        check(0, DanpungMediaPopup.cpTitle("streamA", 2, false, true, 1) ? 1 : 0);
        DanpungMediaPopup.cpDuration(195000);
        DanpungMediaPopup.cpPosition(193000);
        android.os.SystemClock.T += 500;
        DanpungMediaPopup.cpPosition(0); // early reset at 193.5s (>= 195s - 4s END_EARLY_MS!)
        for (int tick = 1000; tick <= 4000; tick += 1000) {
            android.os.SystemClock.T += 1000;
            DanpungMediaPopup.cpPosition(tick);
        }
        android.os.SystemClock.T += 400; // 4.4s after cpPosition(0), within END_LATCH_MS=6000ms
        check(0, DanpungMediaPopup.cpTitle("streamB", 2, false, true, 1) ? 1 : 0);

        // 4. Casper AA & CP streaming buffering overhang (remaining < -1500ms: -4s, -12s, -28s) (Casper AA 3 cases + CP case 7):
        for (int overhangSec : new int[]{4, 12, 28}) {
            DanpungMediaPopup.aaReset();
            android.os.SystemClock.T = 800000;
            DanpungMediaPopup.aaStatus(2, "ytmusic", 0);
            check(0, DanpungMediaPopup.aaTitle("aa_track_1", 210, false, true) ? 1 : 0);
            android.os.SystemClock.T += (210 + overhangSec) * 1000L; // remaining = -overhangSec * 1000 < -1500ms!
            check(0, DanpungMediaPopup.aaTitle("aa_track_2", 195, false, true) ? 1 : 0);
        }

        // 5. Incidental map drag / screen touch near natural end of track (CP case 8):
        // Touch happened 800ms before track naturally completed -> naturalEnd wins (AUTO), 0 false popup!
        // Physical SWRC key 800ms before track end STILL wins (KEY -> 1)!
        DanpungMediaPopup.cpReset();
        android.os.SystemClock.T = 1200000;
        check(0, DanpungMediaPopup.cpTitle("endingSong", 2, false, true, 1) ? 1 : 0);
        DanpungMediaPopup.cpDuration(180000);
        DanpungMediaPopup.cpPosition(177500);
        android.os.SystemClock.T += 1000;
        DanpungMediaPopup.cpTouch(false); // Driver pans navigation map 800ms before song finishes!
        android.os.SystemClock.T += 800; // predicted = 179300 >= 176000 -> naturalEnd!
        check(0, DanpungMediaPopup.cpTitle("autoNextDespiteMapTouch", 2, false, true, 1) ? 1 : 0);

        // Contrast: physical key at 178500ms STILL shows popup!
        DanpungMediaPopup.cpDuration(180000);
        DanpungMediaPopup.cpPosition(177500);
        android.os.SystemClock.T += 1000;
        DanpungMediaPopup.cpPhysicalKey(false);
        android.os.SystemClock.T += 800;
        check(1, DanpungMediaPopup.cpTitle("manualKeyNearEnd", 2, false, true, 1) ? 1 : 0);
    }

    private static void verifyTouchAndRewindChain() {
        android.os.SystemProperties.set("persist.danpung.media.autopopup", "0");

        // 1. CP touchscreen: press=true (DOWN/MOVE) does NOT arm; press=false (UP) arms for 3500ms one-shot.
        DanpungMediaPopup.cpReset();
        android.os.SystemClock.T = 2000000;
        check(0, DanpungMediaPopup.cpTitle("baseCp", 2, false, true, 1) ? 1 : 0);
        DanpungMediaPopup.cpDuration(200000);
        DanpungMediaPopup.cpPosition(30000);
        DanpungMediaPopup.cpTouch(true); // finger down only -> not armed
        android.os.SystemClock.T += 200;
        check(0, DanpungMediaPopup.cpTitle("notTouchedUp", 2, false, true, 1) ? 1 : 0);
        DanpungMediaPopup.cpDuration(200000);
        DanpungMediaPopup.cpPosition(25000);
        DanpungMediaPopup.cpTouch(false); // finger release -> armed!
        android.os.SystemClock.T += 3400; // within TOUCH_MS=3500
        check(1, DanpungMediaPopup.cpTitle("pickedByTouch", 2, false, true, 1) ? 1 : 0);
        // One-shot consumed: immediate next unconfirmed change does NOT reuse the touch!
        DanpungMediaPopup.cpDuration(200000);
        DanpungMediaPopup.cpPosition(10000);
        android.os.SystemClock.T += 100;
        check(0, DanpungMediaPopup.cpTitle("noDoubleClaim", 2, false, true, 1) ? 1 : 0);
        // Expired touch (> 3500ms) does not fire.
        DanpungMediaPopup.cpTouch(false);
        android.os.SystemClock.T += 3501;
        check(0, DanpungMediaPopup.cpTitle("expiredTouch", 2, false, true, 1) ? 1 : 0);

        // 2. CP touchpad: state!=0 ignored, state==0 arms.
        DanpungMediaPopup.cpDuration(200000);
        DanpungMediaPopup.cpPosition(20000);
        DanpungMediaPopup.cpTouchPad(1);
        android.os.SystemClock.T += 100;
        check(0, DanpungMediaPopup.cpTitle("padDownOnly", 2, false, true, 1) ? 1 : 0);
        DanpungMediaPopup.cpDuration(200000);
        DanpungMediaPopup.cpPosition(20000);
        DanpungMediaPopup.cpTouchPad(0);
        android.os.SystemClock.T += 500;
        check(1, DanpungMediaPopup.cpTitle("padClickPicked", 2, false, true, 1) ? 1 : 0);

        // 3. AA touchscreen: actionMasked 0 (DOWN) / 2 (MOVE) / 5 (POINTER_DOWN) ignored; 1 (UP) & 6 (POINTER_UP) arm.
        DanpungMediaPopup.aaReset();
        android.os.SystemClock.T = 2100000;
        DanpungMediaPopup.aaStatus(2, "spotify", 15);
        check(0, DanpungMediaPopup.aaTitle("aaBase", 200, false, true) ? 1 : 0);
        DanpungMediaPopup.aaTouch(0);
        DanpungMediaPopup.aaTouch(2);
        DanpungMediaPopup.aaTouch(5);
        android.os.SystemClock.T += 200;
        check(0, DanpungMediaPopup.aaTitle("aaMoveIgnored", 200, false, true) ? 1 : 0);
        DanpungMediaPopup.aaStatus(2, "spotify", 15);
        DanpungMediaPopup.aaTouch(6); // ACTION_POINTER_UP
        android.os.SystemClock.T += 400;
        check(1, DanpungMediaPopup.aaTitle("aaPointerUpPicked", 180, false, true) ? 1 : 0);

        // 4. Double-tap PREV chain after cpPositionRewind(0) consumes first PREV key:
        // Within REWIND_CHAIN_MS=2000ms -> actual previous track title change fires KEY (1)!
        DanpungMediaPopup.cpReset();
        android.os.SystemClock.T = 2200000;
        check(0, DanpungMediaPopup.cpTitle("currentTrack", 2, false, true, 1) ? 1 : 0);
        DanpungMediaPopup.cpDuration(200000);
        DanpungMediaPopup.cpPosition(45000);
        DanpungMediaPopup.cpPhysicalKey(true); // first PREV
        android.os.SystemClock.T += 120;
        check(1, DanpungMediaPopup.cpPositionRewind(0) ? 1 : 0); // consumes first PREV, latches rewindKeyAt
        android.os.SystemClock.T += 800; // second PREV coalesced or title arrives within 2000ms
        check(1, DanpungMediaPopup.cpTitle("previousTrack", 2, false, true, 1) ? 1 : 0);

        // After REWIND_CHAIN_MS (> 2000ms) -> expired, does not claim late title change!
        DanpungMediaPopup.cpReset();
        android.os.SystemClock.T = 2300000;
        check(0, DanpungMediaPopup.cpTitle("currentTrack2", 2, false, true, 1) ? 1 : 0);
        DanpungMediaPopup.cpDuration(200000);
        DanpungMediaPopup.cpPosition(45000);
        DanpungMediaPopup.cpPhysicalKey(true);
        android.os.SystemClock.T += 100;
        check(1, DanpungMediaPopup.cpPositionRewind(0) ? 1 : 0);
        android.os.SystemClock.T += 2001;
        check(0, DanpungMediaPopup.cpTitle("lateTrack", 2, false, true, 1) ? 1 : 0);
    }

    private static void verifyV3AndPostmortemRing() throws Exception {
        String savedRoot = DanpungMediaPopup.dataRoot;
        Path tempRoot = Files.createTempDirectory("danpung-media-ring-test");
        try {
            // 1. When app dir does not exist under dataRoot, silent no-op (0 files created).
            DanpungMediaPopup.dataRoot = tempRoot.resolve("nonexistent").toString() + File.separator;
            android.os.SystemProperties.set("persist.danpung.log", "0");
            android.os.SystemProperties.set("persist.danpung.media.autopopup", "0");
            DanpungLog.reset();
            DanpungMediaPopup.cpReset();
            android.os.SystemClock.T = 3000000;
            DanpungMediaPopup.cpTitle("GhostSecret", 2, false, true, 1);
            RuntimeFixture.flushMedia();
            checkTrue(!Files.exists(tempRoot.resolve("nonexistent")), "must not mkdirs nonexistent app root");

            // 2. Real 16-slot ring under <root>/com.daudio.app.dipo/files/danpung-media.ring while log=off!
            Path dipoFiles = tempRoot.resolve("com.daudio.app.dipo").resolve("files");
            Files.createDirectories(dipoFiles);
            DanpungMediaPopup.dataRoot = tempRoot.toString() + File.separator;
            DanpungMediaPopup.cpReset();
            // Clear ring state via reflection / package helper on CP
            java.lang.reflect.Field cpField = DanpungMediaPopup.class.getDeclaredField("CP");
            cpField.setAccessible(true);
            DanpungMediaPopup cpInst = (DanpungMediaPopup) cpField.get(null);
            RuntimeFixture.clearRing(cpInst);
            android.util.Log.LINES.clear();

            // Record 20 actual track transitions while log=off (titles have lengths 101..120 so we can verify FIFO order!).
            for (int i = 1; i <= 20; i++) {
                android.os.SystemClock.T += 1000;
                DanpungMediaPopup.cpPhysicalKey(false);
                android.os.SystemClock.T += 50;
                StringBuilder secretTitle = new StringBuilder("PRIVATE_SONG_");
                while (secretTitle.length() < 100 + i) secretTitle.append('X');
                DanpungMediaPopup.cpIngress(2);
                checkTrue(i == 1 ? DanpungMediaPopup.cpTitle(secretTitle.toString(), 2, false, true, 1)
                        : DanpungMediaPopup.cpTitle(secretTitle.toString(), 2, false, true, 1),
                        "physical key transition " + i);
            }
            checkTrue(android.util.Log.LINES.isEmpty(), "log=off must emit 0 live logcat lines");
            Path ringPath = dipoFiles.resolve("danpung-media.ring");
            Path tmpPath = dipoFiles.resolve(".danpung-media.ring.tmp");
            // Async: the daemon "Danpung-MediaRing" thread writes the final snapshot without any test flush.
            checkTrue(awaitRing(ringPath, 16, " tlen=120 ", 10000L), "background writer must persist the final ring");
            checkTrue(writerThreadIsDaemon(), "ring writer must be one daemon thread named Danpung-MediaRing");
            RuntimeFixture.flushMedia();
            checkTrue(Files.isRegularFile(ringPath) && !Files.exists(tmpPath), "ring persisted atomically without leftover .tmp");
            checkTrue(!Files.exists(dipoFiles.resolve("danpung-media.ring.prev")),
                    "no pre-existing ring -> no .prev rotation");
            String ringContent = new String(Files.readAllBytes(ringPath), StandardCharsets.US_ASCII);
            checkTrue(!ringContent.contains("PRIVATE_SONG"), "ring must never contain raw title text");
            String[] ringLines = ringContent.trim().split("\n");
            check(16, ringLines.length);
            for (int i = 0; i < 16; i++) {
                verifyV3Grammar(ringLines[i]);
                int expectedTlen = 100 + (i + 5); // transitions 5..20 retained!
                checkTrue(ringLines[i].contains(" tlen=" + expectedTlen + " "),
                        "slot " + i + " expected tlen=" + expectedTlen + ", got: " + ringLines[i]);
            }

            // 3. Switch log=off -> log=on: next callback replays the 16 ring entries ONCE!
            android.os.SystemProperties.set("persist.danpung.log", "1");
            DanpungLog.reset();
            android.os.SystemClock.T += 2500;
            DanpungMediaPopup.cpPosition(1000);
            List<String> replayed = new ArrayList<String>();
            for (String line : android.util.Log.LINES) {
                if (line.contains("media v=3 ")) {
                    verifyV3Grammar(line);
                    replayed.add(line);
                }
            }
            check(16, replayed.size());
            checkTrue(replayed.get(0).contains(" tlen=105 ") && replayed.get(15).contains(" tlen=120 "),
                    "replay order must match oldest->newest 16 transitions");
            // Subsequent callbacks in same log=on generation must NOT replay again!
            android.util.Log.LINES.clear();
            DanpungMediaPopup.cpPosition(2000);
            checkTrue(android.util.Log.LINES.isEmpty(), "replay must be strictly one-shot per off->on transition");

            // 4. Symlink rejection: if danpung-media.ring is a symlink (if host OS permits creating symlink), target is untouched.
            RuntimeFixture.flushMedia();
            Files.deleteIfExists(ringPath);
            Path canary = tempRoot.resolve("canary.txt");
            Files.write(canary, "KEEP".getBytes(StandardCharsets.US_ASCII));
            boolean symlinkCreated = false;
            try {
                Files.createSymbolicLink(ringPath, canary);
                symlinkCreated = true;
            } catch (Throwable unsupportedOnUnprivilegedWindows) {
                symlinkCreated = false;
            }
            if (symlinkCreated) {
                DanpungMediaPopup.cpPhysicalKey(false);
                android.os.SystemClock.T += 50;
                DanpungMediaPopup.cpTitle("afterSymlink", 2, false, true, 1);
                RuntimeFixture.flushMedia();
                checkTrue("KEEP".equals(new String(Files.readAllBytes(canary), StandardCharsets.US_ASCII)),
                        "symlink target must never be overwritten");
            }
        } finally {
            RuntimeFixture.flushMedia();
            DanpungMediaPopup.dataRoot = savedRoot;
            android.os.SystemProperties.set("persist.danpung.log", "0");
            android.os.SystemProperties.set("persist.danpung.media.autopopup", "0");
            DanpungLog.reset();
            android.util.Log.LINES.clear();
            deleteTree(tempRoot.toFile());
        }
    }

    /** Polls (real time) until the ring has {@code lines} rows and the last one contains {@code lastToken}. */
    private static boolean awaitRing(Path ringPath, int lines, String lastToken, long timeoutMs) throws Exception {
        long deadline = System.nanoTime() + timeoutMs * 1000000L;
        while (System.nanoTime() < deadline) {
            try {
                if (Files.isRegularFile(ringPath)) {
                    String[] rows = new String(Files.readAllBytes(ringPath), StandardCharsets.US_ASCII).trim().split("\n");
                    if (rows.length == lines && rows[lines - 1].contains(lastToken)) return true;
                }
            } catch (java.io.IOException replacedWhileReading) { /* retry */ }
            Thread.sleep(10L);
        }
        return false;
    }

    private static boolean writerThreadIsDaemon() {
        int found = 0;
        boolean daemon = true;
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            if ("Danpung-MediaRing".equals(t.getName())) {
                found++;
                daemon &= t.isDaemon();
            }
        }
        return found == 1 && daemon;
    }

    private static DanpungMediaPopup instance(String name) throws Exception {
        java.lang.reflect.Field f = DanpungMediaPopup.class.getDeclaredField(name);
        f.setAccessible(true);
        return (DanpungMediaPopup) f.get(null);
    }

    /**
     * Touch entry points must complete while another thread holds the CP and AA monitors (even with a pending
     * replay and log=on), the ring write must complete outside those monitors, and a ring left by the previous
     * process is rotated once to danpung-media.ring.prev per (dataRoot, src).
     */
    private static void verifyLockFreeTouchAndRingRotation() throws Exception {
        String savedRoot = DanpungMediaPopup.dataRoot;
        Path tempRoot = Files.createTempDirectory("danpung-media-rot-test");
        final DanpungMediaPopup cpInst = instance("CP");
        final DanpungMediaPopup aaInst = instance("AA");
        try {
            Path dipoFiles = tempRoot.resolve("com.daudio.app.dipo").resolve("files");
            Path sinkFiles = tempRoot.resolve("com.google.android.projection.sink").resolve("files");
            Files.createDirectories(dipoFiles);
            Files.createDirectories(sinkFiles);
            Path cpRing = dipoFiles.resolve("danpung-media.ring");
            Path cpPrev = dipoFiles.resolve("danpung-media.ring.prev");
            Path aaRing = sinkFiles.resolve("danpung-media.ring");
            Path aaPrev = sinkFiles.resolve("danpung-media.ring.prev");
            Files.write(cpRing, "OLD_CP_RING\n".getBytes(StandardCharsets.US_ASCII));
            Files.write(aaRing, "OLD_AA_RING\n".getBytes(StandardCharsets.US_ASCII));
            RuntimeFixture.flushMedia();
            DanpungMediaPopup.dataRoot = tempRoot.toString() + File.separator;
            android.os.SystemProperties.set("persist.danpung.log", "0");
            android.os.SystemProperties.set("persist.danpung.media.autopopup", "0");
            DanpungLog.reset();
            RuntimeFixture.clearRing(cpInst);
            RuntimeFixture.clearRing(aaInst);

            // 1. First CP transition (log=off -> one unreplayed ring row) rotates the old ring to .prev exactly once.
            DanpungMediaPopup.cpReset();
            android.os.SystemClock.T = 4000000;
            DanpungMediaPopup.cpTitle("lockBase", 2, false, true, 1);
            DanpungMediaPopup.cpDuration(200000);
            DanpungMediaPopup.cpPosition(20000);
            RuntimeFixture.flushMedia();
            checkTrue("OLD_CP_RING\n".equals(new String(Files.readAllBytes(cpPrev), StandardCharsets.US_ASCII)),
                    "first write per process rotates the previous CP ring to .prev");
            String cp1 = new String(Files.readAllBytes(cpRing), StandardCharsets.US_ASCII);
            checkTrue(cp1.split("\n").length == 1 && cp1.startsWith("media v=3 "), "new CP ring after rotation");

            // 2. Touch entry points never take the CP/AA monitors; the ring flush runs outside them too.
            android.os.SystemProperties.set("persist.danpung.log", "1");
            DanpungLog.reset();
            final boolean[] done = new boolean[1];
            Thread toucher = new Thread(new Runnable() {
                @Override
                public void run() {
                    DanpungMediaPopup.cpTouch(false);
                    DanpungMediaPopup.cpTouchPad(0);
                    DanpungMediaPopup.aaTouch(1);
                    DanpungMediaPopup.aaTouch(6);
                    RuntimeFixture.flushMedia();
                    done[0] = true;
                }
            }, "touch-while-monitors-held");
            boolean heldBoth;
            synchronized (cpInst) {
                synchronized (aaInst) {
                    heldBoth = Thread.holdsLock(cpInst) && Thread.holdsLock(aaInst);
                    toucher.start();
                    toucher.join(5000L);
                }
            }
            toucher.join(5000L);
            checkTrue(heldBoth && done[0], "touch entry points and ring flush must not block on the CP/AA monitors");
            android.util.Log.LINES.clear();
            android.os.SystemClock.T += 300;
            check(1, DanpungMediaPopup.cpTitle("lockTouched", 2, false, true, 1) ? 1 : 0); // lock-free touch armed KEY
            int replayed = 0;
            for (String line : android.util.Log.LINES) {
                if (line.contains("media v=3 ") && line.contains(" tlen=8 ")) replayed++;
            }
            check(1, replayed); // the pending log=off row is replayed exactly once on the next media callback
            android.os.SystemProperties.set("persist.danpung.log", "0");
            DanpungLog.reset();

            // 3. Later writes in the same process never rotate again.
            RuntimeFixture.flushMedia();
            checkTrue("OLD_CP_RING\n".equals(new String(Files.readAllBytes(cpPrev), StandardCharsets.US_ASCII)),
                    ".prev rotation must happen once per (dataRoot, src)");
            check(2, new String(Files.readAllBytes(cpRing), StandardCharsets.US_ASCII).trim().split("\n").length);
            checkTrue(!Files.exists(dipoFiles.resolve(".danpung-media.ring.tmp")), "no leftover CP .tmp");

            // 4. AA (src=1) rotates its own ring independently of CP.
            DanpungMediaPopup.aaReset();
            DanpungMediaPopup.aaStatus(2, "player", 10);
            DanpungMediaPopup.aaTitle("aaFirst", 200, false, true);
            DanpungMediaPopup.aaTitle("aaSecond", 200, true, true);
            RuntimeFixture.flushMedia();
            checkTrue("OLD_AA_RING\n".equals(new String(Files.readAllBytes(aaPrev), StandardCharsets.US_ASCII)),
                    "first AA write rotates the previous AA ring to .prev");
            String aaRows = new String(Files.readAllBytes(aaRing), StandardCharsets.US_ASCII);
            checkTrue(aaRows.trim().split("\n").length == 2 && aaRows.contains("media v=3 src=1 ")
                    && !aaRows.contains("aaFirst"), "AA ring rows are numeric v=3");
            DanpungMediaPopup.aaTitle("aaThird", 200, true, true);
            RuntimeFixture.flushMedia();
            checkTrue("OLD_AA_RING\n".equals(new String(Files.readAllBytes(aaPrev), StandardCharsets.US_ASCII)),
                    "AA .prev rotation must happen once");
        } finally {
            RuntimeFixture.flushMedia();
            DanpungMediaPopup.dataRoot = savedRoot;
            android.os.SystemProperties.set("persist.danpung.log", "0");
            android.os.SystemProperties.set("persist.danpung.media.autopopup", "0");
            DanpungLog.reset();
            android.util.Log.LINES.clear();
            deleteTree(tempRoot.toFile());
        }
    }

    private static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        try {
            if (f.isDirectory() && f.getCanonicalFile().equals(f.getAbsoluteFile())) {
                File[] children = f.listFiles();
                if (children != null) {
                    for (File c : children) deleteTree(c);
                }
            }
        } catch (java.io.IOException ignored) { }
        f.delete();
    }
}
