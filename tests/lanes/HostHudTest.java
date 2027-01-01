// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;
import kr.danpung.test.RuntimeFixture;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.SystemClock;
import android.os.SystemProperties;
import android.util.Log;
import java.util.Arrays;
import static kr.danpung.DanpungStandard.*;
import static kr.danpung.dnative.DLanesProbe.trapBar;
import static kr.danpung.DanpungTrapBar.*;

/** Exercises the actual HUD path using only Android stubs and a 22-field OEM record stand-in. */
public final class HostHudTest {
    // Independent stock input. Product defaults are encoded in d-lanes.
    private static int[] neutral() {
        int[] row = new int[22];
        row[2] = 3;
        return row;
    }

    public static class Record {
        public int fixedSpeed, mobileSpeed, overSpeedAlarm, redlineSpeed, nonSpeed, warningZone,
            curveWarning, mergeWarning, tollGateCurrency, tollGate, displayTG, barGraphLevel, speedLimit,
            busSpeed, speedLimitType, speedLimitUnit, speedInfoType, warningZone2, warningZone3, warningZone4,
            displayCountry, cameraSafetyAlert;
    }

    public static final class Other extends Record { }

    private static int checks;

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
        checks++;
    }

    private static String last(String expected) {
        for (int i = Log.LINES.size() - 1; i >= 0; i--) {
            String text = Log.LINES.get(i);
            if (text.contains(" " + expected + " v=1 ")) return text;
        }
        throw new AssertionError("missing " + expected);
    }

    private static int count(String marker) {
        int n = 0;
        for (String text : Log.LINES) if (text.contains(" " + marker + " v=1 ")) n++;
        return n;
    }

    private static void receipt(String source, String marker, int seq, int path, String fields, int proj, int skip) {
        String suffix = " src=" + source + " " + marker + " v=1 seq=" + seq + " path=" + path
                + " " + fields + " proj=" + proj + " skip=" + skip;
        String actual = last(marker);
        check(actual.endsWith(suffix), suffix + " / " + actual);
    }

    private static void trace() {
        SystemClock.T = 100000L;
        SystemProperties.P.put("persist.danpung.log", 1);
        DanpungLane.projForTest = Boolean.FALSE;
        Log.LINES.clear();
        byte[] sample = {0, 1, -1, 3, 4, 90, 91};
        hudTurnStock(sample);
        String head = "len=7 b0=0 b1=1 b2=255 b3=3 b4=4";
        receipt("stocknavi", "hudturn", 1, 3, head, 0, 0);
        sample[6] = 92;
        hudTurnStock(sample);
        SystemClock.T += 199L;
        sample[0] = 8;
        hudTurnStock(sample);
        check(count("hudturn") == 1, "name bytes or a throttled frame produced a line");
        SystemClock.T++;
        hudTurnStock(sample);
        receipt("stocknavi", "hudturn", 2, 3, head.replace("b0=0", "b0=8"), 0, 1);
        SystemClock.T += 200L;
        DanpungLane.projForTest = Boolean.TRUE;
        hudTurnStock(sample);
        receipt("stocknavi", "hudturn", 3, 3, head.replace("b0=0", "b0=8"), 1, 0);
        hudTurnParser(null);
        receipt("stocknavi", "hudturn", 4, 8, "len=0 b0=-1 b1=-1 b2=-1 b3=-1 b4=-1", 1, 0);
        hudPe03Stock(new byte[] {3, -1});
        receipt("stocknavi", "hudpe", 5, 3, "id=3 len=2 b0=3 b1=255 b2=-1 b3=-1 b4=-1 b5=-1 b6=-1 b7=-1", 1, 0);
        hudPe12Parser(new byte[] {0,1,2,3,4,5,6,7,8});
        receipt("stocknavi", "hudpe", 6, 8, "id=12 len=8 b0=0 b1=1 b2=2 b3=3 b4=4 b5=5 b6=6 b7=7", 1, 0);
        hudMsgStock(0x17e6, new int[] {Integer.MAX_VALUE, Integer.MIN_VALUE});
        receipt("stocknavi", "hudremain", 7, 4, "dist=99999999 unit=-99999999 dec=-1 tg=-1", 1, 0);
        hudMsgStock(0x17e4, new int[] {1, 2, 3});
        receipt("stocknavi", "hudint", 8, 4, "type=6116 n=3 a0=1 a1=2 a2=3 a3=-1 a4=-1 a5=-1 a6=-1 a7=-1 a8=-1 a9=-1", 1, 0);
        hudMsgStock(0x17ea, null);
        receipt("stocknavi", "hudsub2c", 9, 4, "a0=-1 a1=-1 a2=-1 a3=-1 a4=-1 a5=-1 a6=-1 a7=-1 a8=-1", 1, 0);
        check(hudTrapMessage17(0,1,2,3,4,5,6,7,8,9,10,11,12,13,14,15,16) == 11, "unleased bar");
        String body = "n=17";
        for (int i = 0; i < 22; i++) body += " f" + i + "=" + (i < 17 ? i : -1);
        receipt("stocknavi", "hudtrap", 10, 5, body, 1, 0);
        hudTrapReset17(0,1,2,3,4,5,6,7,8,9,10,11,12,13,14,15,16);
        receipt("stocknavi", "hudtrap", 11, 6, body, 1, 0);
        SystemProperties.P.put("persist.danpung.log", 0);
        SystemClock.T += 2100L;
        hudTurnStock(sample);
        check(count("hudturn") == 4, "logging disabled");
        SystemProperties.P.put("persist.danpung.log", 1);
        SystemClock.T += 2100L;
        hudTurnStock(sample);
        receipt("stocknavi", "hudturn", 12, 3, head.replace("b0=0", "b0=8"), 1, 0);
    }

    private static void overlay() throws Exception {
        int[] v = new int[22];
        for (int i = 0; i < v.length; i++) v[i] = i + 1;
        for (Class<?> type : new Class<?>[] {Record.class, Other.class, Record.class}) {
            Object data = build(type, v);
            check(Arrays.equals(v, trapValues(data)), "22 fields round trip");
            check(trapValues(new Object()) == null, "missing field");
            check(Arrays.equals(v, trapValues(data)), "a failed lookup poisoned the next read");
        }
        Record record = (Record) build(Record.class, v);
        long now = SystemClock.T;
        hudTrapStock(record);
        check(record.barGraphLevel == 12, "stock warning bar");
        DanpungMainOwner.sent(2);
        String cp = DanpungMainOwner.activeToken(2);
        check(lease(2, 65, now, true, cp, now)[0] == EV_YIELD, "lease yields to active stock bar");
        record.barGraphLevel = 0;
        hudTrapMessage(record);
        check(record.barGraphLevel == 65, "a warning without a distance leaves the turn bar");
        v = neutral();
        v[12] = 50; v[15] = 1; v[16] = 9;
        record = (Record) build(Record.class, v);
        hudTrapMessage(record);
        check(last("hudtrap").contains(" f11=0 "), "log must describe stock before overlay");
        check(record.barGraphLevel == 65, "bar overlay");
        v[11] = 65;
        check(Arrays.equals(v, trapValues(record)), "non-bar fields changed");
        check(lease(1, 0, now, true, cp, now) == null, "old source cleared current source");
        check(expire(now + 3499)[0] == 0, "lease expired early");
        int[] end = expire(now + 3500);
        v[11] = 0;
        check(end[0] == EV_EXPIRE && Arrays.equals(Arrays.copyOfRange(end, 1, end.length), v),
              "lease expiry must restore stock");
        check(expire(now + 3501)[0] == 0, "duplicate expiry");
        SystemProperties.P.put("persist.danpung.log", 0);
        SystemClock.T += 2100L;
        int lines = count("hudtrap");
        DanpungMainOwner.sent(1);
        String aa = DanpungMainOwner.activeToken(1);
        lease(1, 48, SystemClock.T, true, aa, SystemClock.T);
        record.barGraphLevel = 0;
        hudTrapStock(record);
        check(record.barGraphLevel == 48 && lines == count("hudtrap"), "log switch gated the overlay");
        check(lease(1, 0, SystemClock.T, true, aa, SystemClock.T)[12] == 0, "stock release");
    }

    private static void barTransfer() {
        long t = SystemClock.T = 200000L;
        SystemProperties.P.put("persist.danpung.log", 1);
        SystemProperties.P.put("sys.danpung.diag", 1);
        DanpungMainOwner.sent(1);
        String a = DanpungMainOwner.activeToken(1);
        check(lease(1, 65, t, true, a, t)[12] == 65, "AA initial receipt");
        int[] warning = new int[22], idle = new int[22];
        warning[0] = 1;
        warning[11] = 12;
        check(stock(warning, false, t + 20) == -1, "stock bar wins");
        check(last("barresult").contains("old=12 new=12 why=3 tx=0"), "stock decision receipt");
        t = SystemClock.T += 100;
        DanpungMainOwner.sent(2);
        String b = DanpungMainOwner.activeToken(2);
        check(lease(2, 82, t, true, b, t).length == 1, "CP receipt during warning");
        for (int i = 1; i <= 8; i++) {
            t = SystemClock.T += 1000;
            check(lease(2, 82, t, true, b, t).length == 1, "renew through warning");
            check(lease(1, 65, t, true, a, t) == null && lease(1, 0, t, true, a, t) == null,
                    "late AA positive or zero");
            check(stock(warning, false, t) == -1, "ongoing warning");
        }
        check(stock(idle, false, t + 1) == 82, "newest bar immediately after warning");
        check(stock(warning, false, t + 2) == -1, "another warning");
        SystemProperties.P.put("persist.danpung.warn.guard", 0);
        check(stock(warning, false, t + 3) == 82 && warning[11] == 12, "disabled protects other fields");
        SystemProperties.P.remove("persist.danpung.warn.guard");
        int[] restore = lease(2, 82, t + 10, true, b, t + 10);
        check(Arrays.equals(Arrays.copyOfRange(restore, 1, restore.length), warning), "enable while warning active");
        t += 10;
        for (int age : new int[]{3499, 3500, 3549, 3550}) {
            check(stock(idle, false, t + age) == (age < 3500 ? 82 : -1), "bar expiry " + age);
        }
        check(lease(2, 82, t + 3550, true, b, t) == null, "delayed renewal expires in transit");
        expire(t + 3550);
        t = SystemClock.T += 4000;
        DanpungMainOwner.sent(1);
        String next = DanpungMainOwner.activeToken(1);
        check(lease(1, 52, t, true, next, t)[12] == 52, "AA reconnected");
        check(lease(1, 65, t, true, a, t) == null && lease(1, 0, t, true, a, t) == null, "earlier AA trip");
        check(lease(1, 65, t, true, null, t) == null, "missing receipt");
        DanpungMainOwner.cleared(1);
        check(stock(idle, false, t + 1) == -1, "no restore after end");
        SystemProperties.P.clear();
    }

    private static int[] camera(int speed) {
        int[] v = new int[22];
        v[2] = 1;
        v[12] = speed;
        v[15] = 1;
        v[16] = speed == 30 ? 1 : 5;
        v[20] = 1;
        v[21] = speed == 30 ? 1 : 3;
        return v;
    }

    private static int[] range(int meters) {
        return new int[]{meters, 0, 0, 15, 15, 15, 0, 65535, 15, 15};
    }

    private static int unavailable;
    public static Object absentCluster() {
        unavailable++;
        return null;
    }

    private static boolean replaceBar;
    public static Object changingCluster() {
        unavailable++;
        if (replaceBar) {
            replaceBar=false;
            DanpungMainOwner.sent(2);
            turn(2,73,DanpungMainOwner.activeToken(2));
        }
        return null;
    }

    private static void lateBar() throws Exception {
        java.lang.reflect.Field getter=DanpungTrapBar.class.getDeclaredField("clusterGetter");
        getter.setAccessible(true);
        java.lang.reflect.Method call=DanpungTrapBar.class.getDeclaredMethod("perform",int.class,int[].class);
        call.setAccessible(true);
        Object old=getter.get(null);
        try {
            getter.set(null,HostHudTest.class.getMethod("changingCluster"));
            DanpungLane.projForTest=Boolean.TRUE;
            String issues="";
            for (int i=0;i<2;i++) {
                String token=trip(1,68);
                SystemClock.T++;
                int[] release=turn(1,0,token);
                check(release!=null&&release.length==23,"pending release fixture");
                replaceBar=i==1;
                if (!replaceBar) {
                    DanpungMainOwner.sent(2);
                    turn(2,73,DanpungMainOwner.activeToken(2));
                }
                unavailable=0;
                call.invoke(null,1,(Object)release);
                int[] end=expire(SystemClock.T+3500);
                if (unavailable!=i || end==null || end.length!=23)
                    issues+=" mode="+i+" calls="+unavailable+" restore="+(end==null?-1:end.length);
            }
            check(issues.length()==0,"retired release never writes or cancels the new bar:"+issues);
        } finally {
            getter.set(null,old);
            replaceBar=false;
            Handler.Q.clear();
        }
    }

    private static void releaseRetry() throws Exception {
        java.lang.reflect.Field getter = DanpungTrapBar.class.getDeclaredField("clusterGetter");
        getter.setAccessible(true);
        Object old = getter.get(null);
        try {
            getter.set(null, HostHudTest.class.getMethod("absentCluster"));
            for (int issue = 0; issue < 4; issue++) {
                long now = SystemClock.T += 1000;
                DanpungMainOwner.sent(1);
                stock(camera(30), false, now);
                hudMsgStock(0x17e9, range(200));
                check(stock(camera(30), false, now) == 100, "warning applied before failed release");
                unavailable = 0;
                hudMsgStock(0x17e9, range(65535));
                android.os.Handler.runAll();
                check(unavailable == 1, "initial release attempted once");
                if (issue == 1) stock(camera(50), false, now);
                if (issue == 2) DanpungMainOwner.sent(2);
                SystemClock.T += issue == 3 ? 1000 : 250;
                android.os.Handler.runAll();
                android.os.Handler.runAll();
                check(unavailable == (issue == 0 ? 2 : 1), "release retry guard " + issue);
                stock(neutral(), true, SystemClock.T);
            }
        } finally {
            getter.set(null, old);
        }
    }

    /** In projection the stock trap and the stock countdown are two distinct callbacks. */
    private static void cameraRange() throws Exception {
        Context navi = new Context() {
            @Override public Object getSystemService(String name) { return null; }
        };
        int starts=android.os.HandlerThread.STARTS, quits=android.os.HandlerThread.QUITS;
        Context denied = new Context() {
            @Override public Object getSystemService(String name) { return null; }
            @Override public Intent registerReceiver(BroadcastReceiver r, android.content.IntentFilter f,
                                                      String permission, Handler h) {
                if (r instanceof DanpungTrapBar.StockReceiver) throw new SecurityException("synthetic refusal");
                return super.registerReceiver(r,f,permission,h);
            }
        };
        for (int i=0;i<3;i++) attachNaviBar(denied);
        check(denied.registered.isEmpty() && android.os.HandlerThread.STARTS-starts==3
                && android.os.HandlerThread.QUITS-quits==3, "failed attach side effects receivers="+denied.registered.size()
                        +" starts="+(android.os.HandlerThread.STARTS-starts)+" quits="+(android.os.HandlerThread.QUITS-quits));
        attachNaviBar(navi);
        attachNaviBar(navi);
        check(android.os.HandlerThread.STARTS-starts==4 && android.os.HandlerThread.QUITS-quits==3,
                "one owner on retry");
        DanpungLane.projForTest = Boolean.TRUE;
        SystemProperties.P.put("persist.danpung.log", 0);
        long t = SystemClock.T = 300000L;
        for (int role : new int[]{1, 2}) {
            DanpungMainOwner.sent(role);
            String receipt = DanpungMainOwner.activeToken(role);
            int[] v = camera(30), sample = range(200);
            check(stock(v, false, t) == -1, "camera flags alone do not create a bar");
            hudMsgStock(0x17e9, sample);
            check(Arrays.equals(range(200), sample), "OEM distance was mutated");
            Record send = (Record) build(Record.class, v);
            hudTrapStock(send);
            check(send.barGraphLevel == 100, "camera before phone AR range");
            send.barGraphLevel = 0;
            check(Arrays.equals(v, trapValues(send)), "other fields are stock");
            t = SystemClock.T += 1000;
            v[21] = 5;
            hudMsgStock(0x17e9, range(30));
            check(stock(v, false, t) == 20, "updated warning shape, same camera");
            for (int i = 0; i < 95; ++i) {
                t = SystemClock.T += 1000;
                sample(0, t);
                check(stock(v, false, t) == 20, "stationary camera " + i);
            }
            sample(12, t);
            hudMsgStock(0x17e9, range(20));
            check(lease(role, 100, t, true, receipt, t).length == 1, "phone 348m cannot mask camera 20m");
            hudMsgStock(0x17e9, range(10));
            check(stock(v, false, t) == 10 && v[11] == 0, "camera 10m");
            t = SystemClock.T += 500;
            check(lease(role, 82, t, true, receipt, t).length == 1, "newest turn retained behind warning");
            hudMsgStock(0x17e9, new int[]{65535,15,15,15,15,15,0,65535,15,15});
            check(stock(v, false, t) == 82, "without its distance the warning leaves the turn bar");
            check(stock(neutral(), false, t) == 82, "restore newest turn when camera closes");
            v[11] = 12;
            hudMsgStock(0x17e9, range(10));
            check(stock(v, false, t) == -1, "genuine stock bar always wins");
            lease(role, 0, t, true, receipt, t);
            int[] fifty = camera(50);
            stock(fifty, false, t);
            hudMsgStock(0x17e9, range(300));
            hudMsgStock(0x17e9, range(140));
            check(stock(fifty, false, t) == 50, "50 km/h warning");
            t = SystemClock.T += 7500;
            check(stock(fifty, false, t) == 50, "short gap in 50 km/h approach");
            t = SystemClock.T += 7501;
            sample(45, t);
            check(stock(fifty, false, t) == -1, "stale range while moving");
            t = SystemClock.T += 92000;
            sample(0, t);
            hudMsgStock(0x17e9, range(140));
            check(stock(fifty, false, t) == -1, "late duplicate cannot revive old level");
            hudMsgStock(0x17e9, range(110));
            check(stock(fifty, false, t) == 40, "fresh falling sample after stop keeps camera scale");
            stock(neutral(), false, t);
            for (int delay : new int[]{600, 1500}) {
                int[] ahead = range(300);
                check(DanpungStockJunction.keep(null, 0x17e9, ahead), "OEM distance passes first");
                hudMsgStock(0x17e9, ahead);
                t = SystemClock.T += delay;
                check(stock(fifty, false, t) == (delay < 1200 ? 100 : -1), "early range age " + delay);
                stock(neutral(), false, t);
            }
            for (int issue = 0; issue < 10; issue++) {
                int[] cam = camera(30), distance = range(200);
                if (issue == 0) cam[21] = 0;
                if (issue == 1) cam[2] = 3;
                if (issue == 2) cam[2] = 2;
                if (issue == 3) cam[15] = 0;
                if (issue == 4) distance[1] = 1;
                if (issue == 5) distance[7] = 40;
                if (issue == 6) distance = new int[]{150,0};
                if (issue == 7) SystemProperties.P.put("persist.danpung.warn.guard", 0);
                if (issue == 8) DanpungLane.projForTest = Boolean.FALSE;
                stock(cam, false, t);
                hudMsgStock(0x17e9, distance);
                if (issue == 9) hudMsgStock(0x17e9, range(220));
                check(stock(cam, false, t) == -1, "ambiguous or disabled warning " + issue);
                SystemProperties.P.remove("persist.danpung.warn.guard");
                DanpungLane.projForTest = Boolean.TRUE;
                stock(neutral(), false, t);
            }
            stock(v = camera(30), false, t);
            hudMsgStock(0x17e9, range(180));
            DanpungMainOwner.cleared(role);
            check(stock(v, false, t) == -1, "lost owner");
            stock(neutral(), true, t);
        }
        Handler.Q.clear();
        pairedBar(navi);
        SystemProperties.P.clear();
        for (int role : new int[]{1, 2}) {
            codeChange(role);
            cameraAway(role);
            sectionEnd(role);
            nextCamera(role);
            lateDistance(role);
            noCamera(role);
            turnBesideWarning(role);
            cameraReplaced(role);
            longStop(role);
            guidanceEnds(role);
            distanceFirst(role);
            cameraOwnerChange(role);
            warningCountsFirst(role);
            distanceOwner(role);
            cameraBetween(role);
            warningReturns(role);
            cameraGoesOn(role);
        }
    }

    private static final int[] NO_RANGE = {65535, 15, 15, 15, 15, 15, 0, 65535, 15, 15};

    /** Stock's distance above 1 km, for example 8.5 km. Exactly 1000 m comes as 1.0 km. */
    private static int[] km(int whole, int tenth) {
        return new int[]{whole, tenth, 1, 15, 15, 15, 0, 65535, 15, 15};
    }

    private static int[] trap(int over, int info, int code, int limit) {
        int[] v = new int[22];
        v[2] = over;
        v[12] = limit;
        v[15] = 1;
        v[16] = info;
        v[20] = 1;
        v[21] = code;
        if (code == 53) v[5] = 2;
        if (code == 59) v[5] = 8;
        return v;
    }

    /** The bar that would be sent into the newest stock record now. */
    private static int side() throws Exception {
        java.lang.reflect.Method newest = DanpungTrapBar.class.getDeclaredMethod("correction");
        newest.setAccessible(true);
        return ((int[]) newest.invoke(null))[11];
    }

    private static int stockBar(int[] v) {
        return Math.max(0, stock(v, false, SystemClock.T));
    }

    private static void meters(int[] v) {
        hudMsgStock(0x17e9, v);
    }

    /** A new trip: no record, no distance and no lease of the test before. bar: the turn bar of the phone, or 0. */
    private static String trip(int role, int bar) {
        long t = SystemClock.T += 20000;
        SystemProperties.P.clear();
        Handler.Q.clear();
        stock(new int[22], true, t);
        meters(NO_RANGE);
        DanpungMainOwner.sent(role);
        String receipt = DanpungMainOwner.activeToken(role);
        if (bar > 0) turn(role, bar, receipt);
        return receipt;
    }

    private static int[] turn(int role, int bar, String receipt) {
        return lease(role, bar, SystemClock.T, true, receipt, SystemClock.T);
    }

    /** Camera type, speed limit and overspeed state change during the approach. */
    private static void codeChange(int role) throws Exception {
        String receipt = trip(role, 0);
        check(stockBar(trap(0, 6, 3, 0)) == 0, "no bar before a distance");
        SystemClock.T += 10;
        meters(range(200));
        check(side() == 100, "camera before its speed limit is known");
        SystemClock.T += 300;
        check(stockBar(trap(0, 5, 3, 50)) == 100, "the limit follows, same approach");
        SystemClock.T += 1620;
        meters(range(190));
        SystemClock.T += 14590;
        meters(range(90));
        check(side() == 50, "90 of 200 m");
        SystemClock.T += 690;
        check(stockBar(trap(0, 5, 6, 50)) == 50, "code 3 to 6 at 90 m keeps bar and scale");
        SystemClock.T += 9500;
        check(stockBar(trap(3, 9, 0, 50)) == 0, "stock took the camera away");
        SystemClock.T += 10;
        meters(NO_RANGE);
        SystemClock.T += 540;
        turn(role, 90, receipt);
        check(stockBar(trap(3, 9, 53, 50)) == 0, "still away");
        SystemClock.T += 550;
        check(stockBar(trap(0, 5, 6, 50)) == 0, "no old distance under the returned record");
        SystemClock.T += 10;
        meters(range(200));
        check(side() == 100, "farther than before: the next camera has its own scale");
        SystemClock.T += 650;
        check(stockBar(trap(0, 5, 6, 30)) == 100, "limit 50 to 30");
        meters(range(190));
        SystemClock.T += 2730;
        check(stockBar(trap(1, 5, 6, 30)) == 100, "over the limit");
        SystemClock.T += 640;
        meters(range(150));
        check(side() == 80, "150 of 200 m");
        SystemClock.T += 1000;
        for (int m = 140; m >= 10; m -= 10) {
            int before = side();
            SystemClock.T += 1600;
            turn(role, 90, receipt);
            meters(range(m));
            check(side() > 0 && side() <= before && side() == trapBar(m, 200), "code 6 at " + m);
        }
        SystemClock.T += 2040;
        check(stockBar(trap(3, 9, 0, 30)) == 90, "passed: the turn bar at once");
        meters(NO_RANGE);
        check(side() == 90, "the turn bar stays");
    }

    /** The camera record disappears for 530 ms or 1100 ms during an approach. */
    private static void cameraAway(int role) throws Exception {
        for (int order = 0; order < 4; order++) {
            String receipt = trip(role, 60);
            stockBar(trap(0, 1, 1, 110));
            meters(range(800));
            SystemClock.T += 16290;
            turn(role, 60, receipt);
            meters(range(270));
            check(side() == 40, "270 of 800 m");
            SystemClock.T += 610;
            boolean record = order != 3;
            if (order == 1) meters(NO_RANGE); // the other order of the two calls
            if (record) check(stockBar(trap(3, 9, 0, 110)) == 0, "no turn bar while the camera is away " + order);
            SystemClock.T += 10;
            meters(NO_RANGE);
            check(side() == 0, "neither camera nor turn bar " + order);
            SystemClock.T += 510;
            check(turn(role, 60, receipt).length == 1 && side() == 0, "a renewal waits as well " + order);
            SystemClock.T += 10;
            if (record) check(stockBar(trap(0, 1, 1, 110)) == 0, "the record is back, its distance is not " + order);
            SystemClock.T += 10;
            meters(range(order == 2 ? 270 : 240));
            check(side() == 40, "same scale, no refill " + order);
            SystemClock.T += 700;
            meters(range(220));
            check(side() == 30, "220 of 800 m " + order);
            SystemClock.T += 700;
            meters(range(20));
            check(stockBar(trap(3, 9, 0, 110)) == 60, "passed: turn bar at once " + order);
        }
        for (int away : new int[]{1499, 1500, 4000}) {
            String receipt = trip(role, 60);
            stockBar(trap(0, 1, 1, 110));
            meters(range(800));
            SystemClock.T += 9000;
            turn(role, 60, receipt);
            meters(range(400));
            stockBar(trap(3, 9, 0, 110));
            meters(NO_RANGE);
            SystemClock.T += away;
            check(turn(role, 60, receipt).length == (away < 1500 ? 1 : 23), "the turn bar comes back after " + away);
            check(side() == (away < 1500 ? 0 : 60), "side bar after " + away);
            stockBar(trap(0, 1, 1, 110));
            meters(range(300));
            check(side() == (away < 1500 ? 40 : 100), "scale after " + away);
        }
    }

    /** A section control enters its last kilometre without a new record. */
    private static void sectionEnd(int role) throws Exception {
        for (int code : new int[]{1, 49}) {
            String receipt = trip(role, 0);
            stockBar(trap(0, 1, code, 100));
            meters(range(800));
            SystemClock.T += 9000;
            meters(range(10));
            check(side() == 10, "start of the section");
            SystemClock.T += 900;
            meters(range(0));
            check(side() == 0, "passed");
            SystemClock.T += 590;
            meters(km(8, 5));
            check(side() == 0, "no bar for 8.5 km");
            SystemClock.T += 296000;
            DanpungMainOwner.cleared(role); // the phone calculates a new route
            meters(km(1, 1));
            check(side() == 0, "no bar for 1.1 km");
            SystemClock.T += 4800;
            DanpungMainOwner.sent(role);
            meters(km(1, 0));
            check(side() == 100, "the last kilometre starts the bar, code " + code);
            SystemClock.T += 4500;
            meters(range(800));
            check(side() == 90, "800 of 1000 m");
            SystemClock.T += 4500;
            meters(range(500));
            check(stockBar(trap(1, 1, code, 100)) == 60, "500 of 1000 m");
            SystemClock.T += 4500;
            meters(range(5));
            check(side() == 10, "end of the section");
            check(stockBar(trap(3, 9, 0, 100)) == 0, "closed with the record");
        }
        // The next count after 2.8 km is 700 m, 520 s later.
        trip(role, 0);
        stockBar(trap(0, 1, 1, 100));
        meters(km(12, 1));
        SystemClock.T += 518000;
        meters(km(2, 8));
        SystemClock.T += 2000;
        meters(range(700));
        check(side() == 100, "straight from 2.8 km to 700 m");
    }

    /** Cameras without a speed limit stand close together. Stock counts the next one under the same record. */
    private static void nextCamera(int role) throws Exception {
        trip(role, 0);
        int[] v = trap(0, 9, 8, 0);
        v[4] = 7;
        stockBar(v);
        meters(km(1, 0));
        check(side() == 100, "code 8 at 1000 m");
        SystemClock.T += 9000;
        meters(range(5));
        check(side() == 10, "code 8 passed");
        SystemClock.T += 2100;
        meters(range(400));
        check(side() == 100, "the next one is 400 m ahead");
        SystemClock.T += 5000;
        meters(range(200));
        check(side() == 60, "200 of 400 m");
        SystemClock.T += 700;
        meters(range(210));
        check(side() == 0, "a rise halfway proves nothing");
        SystemClock.T += 700;
        meters(range(190));
        check(side() == 0, "wait for the next record");
        stockBar(v);
        meters(range(180));
        check(side() == 100, "a new record starts again");
    }

    /** A warning without a distance keeps the turn bar. A distance of 1 km or less takes the strip. */
    private static void turnBesideWarning(int role) throws Exception {
        // A school zone stays active for 42 s. The warning may change during that interval.
        String receipt = trip(role, 70);
        for (int code : new int[]{59, 53, 50, 52, 57, 58, 0}) {
            check(stockBar(trap(3, 9, code, 30)) == 70, "warning " + code + " without a distance");
            meters(NO_RANGE);
            SystemClock.T += 1000;
            check(turn(role, 70, receipt)[0] == 0 && side() == 70, "renewal beside " + code);
        }
        check(turn(role, 50, receipt)[12] == 50, "the turn bar goes on falling");

        // Warning 53 counts down without a bar.
        stockBar(trap(3, 9, 53, 50));
        meters(range(110));
        check(side() == 0, "no turn bar beside 110 m");
        SystemClock.T += 1000;
        check(turn(role, 40, receipt)[0] == EV_YIELD, "yield is logged once");
        meters(range(5));
        check(stockBar(trap(3, 9, 53, 0)) == 0, "5 m, only the limit changed");
        SystemClock.T += 420;
        meters(NO_RANGE);
        check(side() == 40, "the distance ended, the warning did not");
        meters(new int[]{100, 0, 0, 0, 1, 0, 0, 65535, 15, 15});
        check(side() == 0, "a distance in another layout counts too");
        check(stockBar(trap(3, 9, 0, 0)) == 40, "idle record");
        meters(range(90));
        check(stockBar(trap(3, 9, 53, 0)) == 0, "the distance came before its warning");
        meters(range(0));
        check(side() == 40, "0 m");

        // The end of the controlled section is still several kilometres away.
        receipt = trip(role, 90);
        check(stockBar(trap(0, 1, 49, 100)) == 90, "section record");
        for (int tenth = 9; tenth >= 6; tenth--) {
            SystemClock.T += 3300;
            turn(role, tenth * 10, receipt);
            meters(km(6, tenth));
            check(side() == tenth * 10, "turn bar at 6." + tenth + " km");
        }
        SystemClock.T += 3000;
        turn(role, 30, receipt);
        meters(km(1, 0));
        check(side() == 100, "its last kilometre");
        SystemClock.T += 1000;
        turn(role, 20, receipt);
        meters(range(900));
        check(turn(role, 20, receipt).length == 1 && side() == 100, "the camera bar stays in front");
        meters(range(10));
        check(side() == 10, "until the end");
        check(stockBar(trap(3, 9, 0, 100)) == 20, "and then the turn");

        // 1.0.1-r2: a camera whose distance has no bar must not get the bar of the turn 74 m ahead
        receipt = trip(role, 50);
        stockBar(trap(0, 5, 3, 50));
        meters(range(290));
        SystemClock.T += 2500;
        turn(role, 50, receipt);
        meters(range(300));
        check(side() == 0 && turn(role, 50, receipt).length == 1, "a distance without a bar");
        meters(range(280));
        check(stockBar(trap(0, 5, 3, 50)) == 0, "still no turn bar");
        meters(range(270));
        check(side() == 100, "the new record starts the bar");
        SystemClock.T += 15001;
        turn(role, 50, receipt);
        check(side() == 0, "no distance for 15 s on the way: empty, not the turn");
        SystemProperties.P.put("persist.danpung.warn.guard", 0);
        check(stockBar(trap(3, 9, 53, 50)) == 50, "option off: the turn first");
        meters(range(110));
        check(side() == 50, "option off: also beside a distance");
        SystemProperties.P.clear();
    }

    /** While the car waits and the phone is silent, the bar lasts as long as main guidance. */
    private static void longStop(int role) throws Exception {
        java.lang.reflect.Field started = DanpungTrapBar.class.getDeclaredField("senderStarted");
        started.setAccessible(true);
        started.set(null, true); // no thread: the steps are called here
        String receipt = trip(role, 60);
        int[] key = {4, 1, 0, 0, 0};
        ours(role, 13, 60);
        check(Arrays.equals(senderStep(SystemClock.T, 0, key), new int[]{role, 60, EV_SEND}), "first output");
        for (int s = 1; s <= 836; s++) {
            SystemClock.T += 1000;
            int[] step = senderStep(SystemClock.T, 0, key);
            check(step != null && step[1] == 60 && step[2] == 0, "turn bar after " + s + " s");
            turn(role, step[1], receipt);
            check(side() == 60, "strip after " + s + " s");
        }
        SystemClock.T += 1000;
        check(Arrays.equals(senderStep(SystemClock.T, EV_SEND_MAIN, key), new int[]{role, 0, EV_SEND_MAIN}),
                "the main guidance ended: so does the bar");
        turn(role, 0, receipt);
        check(side() == 0, "nothing is left");

        trip(role, 0);
        stockBar(trap(0, 1, 1, 100));
        meters(range(400));
        SystemClock.T += 5000;
        meters(range(180));
        for (int s = 1; s <= 836; s++) {
            SystemClock.T += 1000;
            sample(0, SystemClock.T);
            check(side() == 50, "standing 180 m before the camera for " + s + " s");
        }
        DanpungMainOwner.cleared(role);
        check(side() == 0, "without a main guidance no camera bar");
        ours(role, 0, 0);
        started.set(null, false);
    }

    private static void noCamera(int role) throws Exception {
        for (int code : new int[]{0, 50, 52, 53, 57, 58, 59}) {
            trip(role, 0);
            stockBar(trap(3, 9, code, 30));
            meters(range(110));
            check(side() == 0, "no calculated bar for warning " + code);
            meters(range(5));
            check(stockBar(trap(3, 9, code, 30)) == 0, "still none for " + code);
        }
        for (int issue = 0; issue < 5; issue++) {
            trip(role, 0);
            stockBar(trap(0, 3, 2, 100));
            if (issue == 1) meters(km(5, 0));
            SystemClock.T += 136000;
            if (issue < 2) stockBar(trap(3, 9, 0, 100));
            if (issue == 2) stockBar(trap(3, 9, 59, 30));
            if (issue == 3) stockBar(trap(3, 9, 53, 50));
            if (issue == 4) meters(new int[]{5, 0, 2, 15, 15, 15, 0, 65535, 15, 15}); // another unit
            meters(range(200));
            check(side() == 0, "no bar from a stale record " + issue);
            meters(range(190));
            check(side() == 0, "nor later " + issue);
        }
    }

    /** For code 2 the first distance arrives 136 s after the mobile camera announcement. */
    private static void lateDistance(int role) throws Exception {
        for (int order = 0; order < 7; order++) {
            String receipt = trip(role, 0);
            if (order == 1) meters(NO_RANGE);
            if (order == 2) DanpungLane.projForTest = Boolean.FALSE; // the phone starts its guidance under the record
            if (order == 3) stockBar(trap(0, 1, 1, 100)); // another camera, passed at 10 m, stands right before it
            if (order == 3) meters(range(300));
            if (order == 3) meters(range(10));
            stockBar(trap(0, 3, 2, 100));
            SystemClock.T += 10;
            if (order == 0 || order == 3) meters(NO_RANGE);
            if (order == 4) meters(km(5, 0));
            if (order == 4) meters(NO_RANGE); // stock ended this count, the record stands
            DanpungLane.projForTest = Boolean.TRUE;
            SystemClock.T += 100000;
            turn(role, 70, receipt);
            check(side() == 70, "the turn bar until the camera has a distance " + order);
            SystemClock.T += 36400;
            turn(role, 70, receipt);
            int[] way = {200, 180, 140, 130, 90, 70, 60, 40, 20};
            int[] after = {0, 670, 1360, 670, 1350, 670, 690, 610, 670};
            for (int i = 0; i < way.length; i++) {
                SystemClock.T += after[i];
                // For code 3 the phone's guidance starts after one or two distance updates.
                boolean away = order == 5 && i == 0 || order == 6 && i < 2;
                if (away && order == 5) DanpungMainOwner.cleared(role);
                if (order == 6) DanpungLane.projForTest = !away;
                meters(range(way[i]));
                check(side() == (away ? 0 : trapBar(way[i], 200)), "code 2 at " + way[i] + " m " + order);
                if (away && order == 5) DanpungMainOwner.sent(role);
                if (away) receipt = DanpungMainOwner.activeToken(role);
            }
            SystemClock.T += 1350;
            stockBar(trap(0, 3, 2, 100));
            SystemClock.T += 10;
            meters(NO_RANGE);
            turn(role, 60, receipt);
            check(side() == 60, "passed: the record stands, the turn bar is back " + order);
            SystemClock.T += 60000;
            turn(role, 50, receipt);
            meters(range(300));
            check(side() == 100, "the next count under the same record " + order);
        }
    }

    /** A warning replaces the camera without ending its countdown. */
    private static void cameraReplaced(int role) throws Exception {
        for (int code : new int[]{53, 59}) {
            String receipt = trip(role, 80);
            stockBar(trap(0, 5, 3, 50));
            meters(range(300));
            meters(range(10));
            check(side() == 10, "camera passed");
            SystemClock.T += 1210;
            check(stockBar(trap(3, 9, code, 50)) == 80, "the distance was the camera's, not that of " + code);
            SystemClock.T += 1000;
            check(turn(role, 60, receipt)[12] == 60, "the turn bar goes on beside " + code);
            meters(range(110));
            check(side() == 0, "now warning " + code + " counts itself");

            receipt = trip(role, 80);
            stockBar(trap(0, 5, 3, 50));
            meters(range(300));
            SystemClock.T += 1201; // up to 1.2 s it may be the distance of the next warning, see distanceOwner()
            meters(range(240));
            check(stockBar(trap(3, 9, code, 50)) == 0, "the camera may still come back");
            SystemClock.T += 1500;
            turn(role, 70, receipt);
            check(side() == 70, "it did not: the turn bar beside " + code);

            // The first announcement and the only distance arrive together at 10 m.
            receipt = trip(role, 10);
            stockBar(trap(0, 5, 6, 50));
            meters(range(10));
            SystemClock.T += 590;
            check(stockBar(trap(3, 9, code, 50)) == 10, "10 m was the camera's, the turn bar at once");

            // the other order: the distance of the new warning comes up to 600 ms before its record, then the car stands
            for (int from : new int[]{0, 10}) for (int early : new int[]{0, 400, 600}) {
                receipt = trip(role, 50);
                stockBar(trap(0, 5, from == 0 ? 2 : 3, 50));
                if (from > 0) meters(range(300));
                if (from > 0) meters(range(from));
                SystemClock.T += 5000;
                turn(role, 50, receipt);
                meters(range(110));
                SystemClock.T += early;
                meters(range(110));
                check(stockBar(trap(3, 9, code, 50)) == 0, "110 m is the distance of " + code);
                for (int s = 0; s < 13; s++) {
                    SystemClock.T += 1000;
                    turn(role, 50, receipt);
                    check(side() == 0, "no turn bar beside the standing 110 m " + from + "/" + early + "/" + s);
                }
                meters(range(100));
                check(side() == 0, "nor beside 100 m");
                meters(NO_RANGE);
                check(side() == 50, "the distance ended");
            }
        }
        String receipt = trip(role, 80);
        int[] v = trap(0, 5, 3, 50);
        stockBar(v);
        meters(range(300));
        v[11] = 60;
        stock(v, false, SystemClock.T);
        check(side() == 60, "stock's own bar");
        SystemClock.T += 3000;
        turn(role, 70, receipt);
        v[11] = 0;
        check(stockBar(v) == 0, "still the same camera and its distance: no turn bar");
    }

    /** Phone guidance ends on the approach. The OEM does not repaint the strip. */
    private static void guidanceEnds(int role) throws Exception {
        java.lang.reflect.Field getter = DanpungTrapBar.class.getDeclaredField("clusterGetter");
        getter.setAccessible(true);
        Object old = getter.get(null);
        getter.set(null, HostHudTest.class.getMethod("absentCluster"));
        try {
            for (int code : new int[]{3, 6, 8, 9, 49}) for (int order = 0; order < 6; order++) {
                trip(role, 60);
                SystemProperties.P.put("persist.danpung.log", 1);
                SystemProperties.P.put("sys.danpung.diag", 1);
                SystemClock.T += 2100;
                int[] v = trap(0, 5, code, 50);
                stockBar(v);
                meters(code == 49 ? km(1, 0) : range(260));
                Handler.runAll();
                check(stockBar(v) == 100, "our bar stands on the strip " + code);
                unavailable = 0;
                if (order != 1) DanpungMainOwner.cleared(role);
                if (order != 2) DanpungLane.projForTest = Boolean.FALSE;
                if (order == 3) SystemClock.T += 500;
                if (order == 3) meters(range(250));
                if (order == 4) check(stock(v, false, SystemClock.T) == -1, "stock paints the strip itself");
                if (order == 5) SystemProperties.P.put("sys.danpung.accgen", 9);
                SystemClock.T += 500;
                Handler.runAll();
                check(unavailable == (order < 4 ? 1 : 0), "the strip goes back to stock once " + code + "/" + order);
                if (order < 4) check(last("barresult").contains(" path=" + role + " old=0 new=0 why=9 "), "with stock's own bar");
                SystemClock.T += 1000;
                Handler.runAll();
                meters(range(240));
                Handler.runAll();
                check(unavailable == (order < 4 ? 1 : 0) && side() == 0, "nothing more follows " + code + "/" + order);
                DanpungLane.projForTest = Boolean.TRUE;
            }
        } finally {
            getter.set(null, old);
            DanpungLane.projForTest = Boolean.TRUE;
            Handler.Q.clear();
            SystemProperties.P.clear();
        }
    }

    /** The scale of a camera that blinks out belongs to one phone process and ignition cycle only. */
    private static void cameraOwnerChange(int role) throws Exception {
        for (int change = 0; change < 3; change++) for (int order = 0; order < 2; order++) {
            for (int run = 0; run < 2; run++) {
                trip(role, 0);
                int[] camera = trap(0, 5, 3, 50);
                stockBar(camera);
                for (int d = 300; d >= 260; d -= 10) {
                    if (d < 300) SystemClock.T += 1000;
                    meters(range(d));
                    Handler.runAll();
                }
                check(side() == 90, "scale from 300 m");
                SystemClock.T += 200;
                stockBar(trap(3, 9, 0, 50));
                meters(NO_RANGE);
                Handler.runAll();
                SystemClock.T += 200;
                if (change == 1) DanpungMainOwner.sent(3 - role);
                if (change == 2) SystemProperties.P.put("sys.danpung.accgen", 9);
                SystemClock.T += 300;
                if (order == 0) stockBar(camera);
                else meters(range(250));
                if (run == 1) Handler.runAll();
                SystemClock.T += 10;
                if (order == 0) meters(range(250));
                else stockBar(camera);
                Handler.runAll();
                String what = " owner/cycle " + role + "/" + change + "/" + order + "/" + run;
                check(side() == (change == 0 ? 90 : 100), "250 m" + what);
                for (int d = 240; d >= 10; d -= 10) {
                    SystemClock.T += 1000;
                    meters(range(d));
                    Handler.runAll();
                    check(side() == trapBar(d, change == 0 ? 300 : 250), d + " m" + what);
                }
            }
        }
    }

    /** The camera and its distance come back in either order. The same input gives the same scale, and a rise ends the bar. */
    private static void distanceFirst(int role) throws Exception {
        for (int gap : new int[]{0, 50, 100, 500, 600, 1100, 1200, 1201}) for (int order = 0; order < 2; order++) {
            for (int next : new int[]{250, 240, 230}) for (int change = 0; change < 3; change++) {
                trip(role, 0);
                stockBar(trap(0, 5, 3, 50));
                meters(range(800));
                SystemClock.T += 500;
                meters(range(270));
                SystemClock.T += 200;
                stockBar(trap(3, 9, 0, 50));
                meters(NO_RANGE);
                SystemClock.T += 500;
                int[] v = change == 1 ? trap(1, 5, 3, 50) : change == 2 ? trap(0, 1, 6, 30) : trap(0, 5, 3, 50);
                if (order == 0) stockBar(v);
                else meters(range(240));
                SystemClock.T += gap;
                if (order == 0) meters(range(240));
                else stockBar(v);
                // stock's record was away for 500 ms + gap; a distance older than 1.2 s is not the camera's
                boolean kept = order == 0 || gap < 1000, paired = order == 0 || gap <= 1200;
                String what = " " + order + "/" + gap + "/" + next + "/" + change;
                check(side() == (kept ? 40 : paired ? 100 : 0), "240 m" + what);
                SystemClock.T += 3000;
                meters(range(next));
                int want = !paired ? 100 : next > 240 ? 0 : trapBar(next, kept ? 800 : 240);
                check(side() == want, "after 3 s" + what);
                SystemClock.T += 3000;
                meters(range(210));
                check(side() == (!paired ? trapBar(210, Math.max(200, next)) : next > 240 ? 0 : trapBar(210, kept ? 800 : 240)),
                        "after 6 s" + what);
                stockBar(v);
                meters(range(220));
                check(side() == 100, "a new record starts the next camera" + what);
            }
        }
        // the first distance of a camera that was not there before, 10 ms to 600 ms ahead of its record in the logs
        for (int gap : new int[]{10, 600}) {
            trip(role, 0);
            meters(range(300));
            SystemClock.T += gap;
            stockBar(trap(0, 5, 3, 50));
            check(side() == 100, "300 m");
            SystemClock.T += 1000;
            meters(range(310));
            check(side() == 0, "a rise halfway proves nothing in this order either");
            stockBar(trap(0, 5, 3, 50));
            meters(range(290));
            meters(range(30));
            SystemClock.T += 1000;
            meters(range(400));
            check(side() == 100, "passed at 30 m: the next one");
            trip(role, 0);
            meters(range(300));
            DanpungMainOwner.sent(3 - role);
            SystemClock.T += gap;
            stockBar(trap(0, 5, 3, 50));
            check(side() == 0, "the distance came for the other phone");
            meters(range(290));
            check(side() == 100, "the first distance of the new owner");
        }
        trip(role, 0);
    }

    /**
     * The distance of the next warning comes up to 1.2 s before its record and falls meanwhile. Its count began with the
     * first of these distances, not with the last one. So no turn bar stands beside it until stock ends the distance.
     */
    private static void warningCountsFirst(int role) throws Exception {
        int[][] ways = {{110}, {110, 110}, {110, 109}, {110, 105}, {110, 100}, {110, 100, 90}, {110, 100, 100}};
        // from: the camera's last distance (-1: none yet, 1000 and more: a section control)
        for (int from : new int[]{-1, 0, 5, 10, 20, 30, 31, 240, 1000, 4500})
            for (int early : new int[]{0, 50, 100, 200, 400, 600, 1000, 1199, 1200, 1201})
                for (int[] way : ways) for (int change = 0; change < 8; change++) {
                    String what = " " + from + "/" + early + "/" + Arrays.toString(way) + "/" + change;
                    int path = role;
                    String receipt = trip(role, 50);
                    stockBar(trap(0, 5, from < 0 ? 2 : from < 1000 ? 3 : 49, 50));
                    if (from >= 0 && from < 1000) meters(range(300));
                    if (from >= 0) meters(from < 1000 ? range(from) : km(from / 1000, from / 100 % 10));
                    SystemClock.T += 5000;
                    turn(role, 50, receipt);
                    if (change == 7) stockBar(trap(1, 5, 6, 30)); // the camera's kind changes at the same moment
                    for (int i = 0; i < way.length; i++) {
                        meters(range(way[i]));
                        if (i == 0 && change == 1) stockBar(trap(3, 9, 0, 50)); // stock takes the camera away before
                        if (i == 0 && change == 2) stockBar(trap(1, 5, 6, 30)); // or its kind changes
                        if (i == 0 && change == 3) { // the other phone takes over
                            path = 3 - role;
                            DanpungMainOwner.sent(path);
                            receipt = DanpungMainOwner.activeToken(path);
                        }
                        int step = early / way.length;
                        SystemClock.T += i < way.length - 1 ? step : early - step * i;
                    }
                    turn(path, 50, receipt);
                    stockBar(trap(3, 9, 53, 50));
                    boolean camera = change == 5 || change == 6;
                    if (change == 4) SystemClock.T += 300;
                    if (change == 4) stockBar(trap(3, 9, 59, 30)); // the warning's kind changes after
                    if (camera) SystemClock.T += change == 5 ? 500 : 1600;
                    if (camera) stockBar(trap(0, 5, 3, 50)); // the camera comes back, or the next one comes
                    boolean late = early > 1200 && change != 1;
                    for (int s = 1; s <= 7; s++) {
                        SystemClock.T += 1000;
                        turn(path, 50, receipt);
                        if (!late) check(side() == 0, "no turn bar beside the distance, " + s + " s" + what);
                    }
                    if (late && change != 5) check(side() == 50, "the distance is too old for this record" + what);
                    int next = way[way.length - 1] - 10;
                    meters(range(next));
                    int scale = change == 5 && from >= 240 && from <= 1000 ? Math.max(300, from) : 200;
                    check(side() == (camera ? trapBar(next, scale) : 0), "it falls on" + what);
                    meters(NO_RANGE);
                    SystemClock.T += 2000;
                    turn(path, 50, receipt);
                    check(side() == 50, "the distance ended, the turn bar is back" + what);
                }
    }

    /** Whose distance is it: a repeated idle record, another layout, the last kilometre of a section, a camera that returns. */
    private static void distanceOwner(int role) throws Exception {
        for (int code : new int[]{53, 59}) {
            for (int early : new int[]{0, 600, 1200}) for (int issue = 0; issue < 5; issue++) {
                String what = " " + code + "/" + early + "/" + issue, receipt = trip(role, 50);
                stockBar(trap(0, 5, 3, 50));
                meters(range(300));
                meters(range(10));
                if (issue == 1) stockBar(trap(3, 9, 0, 50));
                if (issue == 1) meters(NO_RANGE);
                SystemClock.T += 5000;
                turn(role, 50, receipt);
                int[] first = range(110), second = range(100);
                if (issue == 2) first[3] = second[3] = 0;
                if (issue == 2) first[4] = second[4] = 1;
                if (issue == 3) stockBar(trap(3, 9, code, 50)); // the record is first, at the same moment
                meters(first);
                SystemClock.T += early;
                meters(second);
                if (issue == 1) stockBar(trap(3, 9, 0, 50)); // the idle record once more
                if (issue == 4) meters(NO_RANGE);
                if (issue != 3) stockBar(trap(3, 9, code, 50));
                SystemClock.T += 2000;
                turn(role, 50, receipt);
                check(side() == (issue == 4 ? 50 : 0), "the distance and its end" + what);
                meters(NO_RANGE);
                check(side() == 50, "no distance" + what);
            }

            // a camera came a moment ago: 1.2 s after its first distance this is surely the camera's, and not before
            for (int first = 0; first < 2; first++) for (int next : new int[]{300, 290}) for (int age : new int[]{600, 1200, 1201}) {
                String receipt = trip(role, 50);
                SystemClock.T += 1000;
                if (first == 0) stockBar(trap(0, 5, 3, 50));
                SystemClock.T += 10;
                meters(range(300));
                SystemClock.T += 10;
                if (first == 1) stockBar(trap(0, 5, 3, 50));
                SystemClock.T += age - 10;
                meters(range(next));
                stockBar(trap(3, 9, code, 50));
                SystemClock.T += 2000;
                turn(role, 50, receipt);
                check(side() == (age > 1200 ? 50 : 0), "300 m beside " + code + " " + first + "/" + next + "/" + age);
                meters(NO_RANGE);
                check(side() == 50, "the distance ended " + code);
            }

            // the last distance of the camera and the first one of the warning are one step or more apart
            for (int from : new int[]{110, 120, 150, 200, 210, 211, 240}) {
                String receipt = trip(role, 50);
                stockBar(trap(0, 5, 3, 50));
                meters(range(300));
                meters(range(from));
                SystemClock.T += 5000;
                meters(range(110));
                SystemClock.T += 400;
                meters(range(100));
                SystemClock.T += 200;
                stockBar(trap(3, 9, code, 50));
                SystemClock.T += 2000;
                turn(role, 50, receipt);
                check(side() == (from <= 210 ? 50 : 0), "110 m is the camera's next step after " + from + " m, or a new count");
            }

            // stock drew the bar of the camera itself: nothing is ours to judge there, the strip stays empty as in 1.0.4-r2
            for (int early = 0; early < 4; early++) {
                String own = trip(role, 50);
                int[] v = trap(0, 5, 3, 50);
                if (early == 0) stockBar(v);
                meters(range(early == 0 ? 300 : 160));
                SystemClock.T += early == 0 ? 3000 : 2000;
                v[11] = 60;
                stock(v, false, SystemClock.T);
                SystemClock.T += 3000;
                if (early > 0) meters(range(150));
                SystemClock.T += 3000;
                if (early > 1) meters(range(110)); // the distance of the warning, 40 m nearer than the camera's
                if (early > 1) SystemClock.T += 400;
                if (early > 2) meters(range(100));
                stockBar(trap(3, 9, code, 50));
                SystemClock.T += 2000;
                turn(role, 50, own);
                check(side() == 0, "stock's own bar, then " + code + " " + early);
                meters(NO_RANGE);
                check(side() == 50, "the distance ended " + code + " " + early);
            }

            // a section control in its last kilometre: its count began long before 1.0 km
            for (int last : new int[]{1000, 900}) {
                String receipt = trip(role, 50);
                stockBar(trap(0, 1, 49, 100));
                for (int tenth = 13; tenth > 10; tenth--) {
                    meters(km(1, tenth - 10));
                    SystemClock.T += 4000;
                }
                meters(km(1, 0));
                SystemClock.T += 600;
                if (last == 900) meters(range(900));
                stockBar(trap(3, 9, code, 100));
                SystemClock.T += 2000;
                turn(role, 50, receipt);
                check(side() == 50, "the section's distance is not that of " + code + " at " + last);
            }

            // The camera returns without a new distance and retains its own countdown.
            for (int away : new int[]{10, 530, 1100, 1499}) {
                String receipt = trip(role, 50);
                stockBar(trap(0, 5, 3, 50));
                meters(range(300));
                meters(range(240));
                SystemClock.T += 3000;
                stockBar(trap(3, 9, code == 53 ? code : 0, 50));
                SystemClock.T += away;
                stockBar(trap(0, 5, 3, 50));
                for (int s = 1; s <= 5; s++) {
                    SystemClock.T += 1000;
                    turn(role, 50, receipt);
                    check(side() == 0, "no turn bar beside the camera's 240 m " + code + "/" + away + "/" + s);
                }
                meters(range(230));
                check(side() == trapBar(230, 300), "the camera goes on with its scale");
            }
        }
        trip(role, 0);
    }

    /**
     * Warning 53 goes idle for 370 ms, camera 6 appears for 590 to 1660 ms, then
     * 53 is back. Its distance comes up to 1.2 s earlier, under the idle record, under the camera or with one of them.
     */
    private static void cameraBetween(int role) throws Exception {
        int[][] ways = {{110}, {110, 110}, {110, 109}, {110, 100}, {110, 100, 90}};
        for (int age : new int[]{10, 100, 200, 400, 590, 1000, 1290, 1660, 1900, 1990, 2000, 2001, 2400})
            for (int early : new int[]{0, 50, 100, 200, 400, 600, 660, 1000, 1199, 1200, 1201})
                for (int[] way : ways) for (int order = 0; order < 2; order++) {
                    String what = " " + age + "/" + early + "/" + Arrays.toString(way) + "/" + order;
                    String receipt = trip(role, 50);
                    stockBar(trap(3, 9, 53, 50));
                    SystemClock.T += 3000;
                    stockBar(trap(3, 9, 0, 50));
                    long camera = SystemClock.T + 2000, back = camera + age;
                    boolean came = false;
                    for (int i = 0; i <= way.length; i++) {
                        long at = i < way.length ? back - early + early / way.length * i : back;
                        if (!came && (camera < at || camera == at && (order == 0 || i == way.length))) { // the record first
                            SystemClock.T = camera;
                            came = true;
                            stockBar(trap(0, 5, 6, 50));
                        }
                        SystemClock.T = at;
                        if (i < way.length) meters(range(way[i]));
                    }
                    turn(role, 50, receipt);
                    stockBar(trap(3, 9, 53, 50));
                    for (int s = 1; s <= 7; s++) {
                        SystemClock.T += 1000;
                        turn(role, 50, receipt);
                        if (early <= 1200) check(side() == 0, "no turn bar beside the distance, " + s + " s" + what);
                    }
                    if (early > 1200) check(side() == 50, "the distance is too old for this record" + what);
                    meters(range(way[way.length - 1] - 10));
                    check(side() == 0, "it falls on" + what);
                    meters(NO_RANGE);
                    check(side() == 50, "the distance ended, the turn bar is back" + what);
                }
    }

    /** A warning counts, goes away for a moment and comes back without a new distance. What it counted is still its own. */
    private static void warningReturns(int role) throws Exception {
        for (int code : new int[]{53, 59}) for (int[] way : new int[][]{{110}, {110, 100, 90}, {40, 20}})
            for (int stands : new int[]{0, 500, 5000}) for (int away : new int[]{10, 300, 590, 650, 1290, 1499, 1500, 1660, 20000})
                for (int between = 0; between < 4; between++) {
                    String what = " " + code + "/" + Arrays.toString(way) + "/" + stands + "/" + away + "/" + between;
                    String receipt = trip(role, 50);
                    stockBar(trap(3, 9, code, 50));
                    for (int m : way) {
                        SystemClock.T += 700;
                        meters(range(m));
                    }
                    SystemClock.T += stands;
                    int before = between == 2 ? Math.min(370, away / 2) : 0;
                    if (between == 1 || between == 2) stockBar(trap(3, 9, 0, 50));
                    SystemClock.T += before;
                    if (between != 1) stockBar(trap(0, 5, 6, 50)); // a camera that has no distance yet
                    SystemClock.T += (away - before) / 2;
                    if (between == 3) stockBar(trap(1, 5, 3, 30)); // its kind changes
                    if (between == 1) stockBar(trap(3, 9, 0, 50)); // the idle record once more
                    SystemClock.T += away - before - (away - before) / 2;
                    turn(role, 50, receipt);
                    stockBar(trap(3, 9, code, 50));
                    // under an idle record the warning has ended after 1.5 s; its count may be new enough for the next one.
                    // The time of a camera without a distance does not count: 53, idle for 370 ms, 6 for 1660 ms, 53
                    boolean ended = between == 1 && away >= 1500 && (way[0] == 40 || stands + 700 * (way.length - 1) > 1200);
                    for (int s = 1; s <= 7; s++) {
                        SystemClock.T += 1000;
                        turn(role, 50, receipt);
                        if (!ended) check(side() == 0, "no turn bar beside its own distance, " + s + " s" + what);
                    }
                    if (ended && way[0] != 40) check(side() == 50, "that was another warning" + what);
                    meters(NO_RANGE);
                    check(side() == 50, "the distance ended" + what);
                }

        // Warning 53 counts down, camera 6 takes over until 10 m, then 53 returns and the
        // distance is not ended. It was the camera's, so the turn bar stands beside 53 and 59.
        String seen = trip(role, 50);
        stockBar(trap(3, 9, 53, 30));
        for (int m = 190; m >= 170; m -= 10) {
            SystemClock.T += m == 190 ? 5360 : 18420;
            meters(range(m));
        }
        SystemClock.T += 1950;
        stockBar(trap(1, 5, 6, 30));
        for (int m = 160; m >= 10; m -= 10) {
            SystemClock.T += m == 160 ? 10 : 1090;
            meters(range(m));
            check(side() == trapBar(m, 200), "camera 6 at " + m + " m");
            if (m == 90 || m == 50) stockBar(trap(0, 5, 6, 30));
        }
        SystemClock.T += 1210;
        turn(role, 50, seen);
        for (int[] v : new int[][]{trap(3, 9, 53, 30), trap(3, 9, 53, 0), trap(3, 9, 53, 30), trap(3, 9, 59, 30)}) {
            check(stockBar(v) == 50, "the camera took its distance along");
            SystemClock.T += 2600;
            turn(role, 50, seen);
        }

        // the camera in between has its own distance to the end: that one is not the warning's
        for (int first : new int[]{300, 120, 100}) {
            String receipt = trip(role, 50);
            stockBar(trap(3, 9, 53, 50));
            meters(range(110));
            SystemClock.T += 3000;
            stockBar(trap(0, 5, 6, 50));
            meters(range(first));
            SystemClock.T += 4000;
            meters(range(first - 60));
            SystemClock.T += 4000;
            meters(range(10));
            SystemClock.T += 1300;
            check(stockBar(trap(3, 9, 59, 50)) == 0, "the lease ran out meanwhile");
            turn(role, 50, receipt);
            check(side() == 50, "the camera was passed at 10 m " + first);
        }

        // the early distance was given to the camera that followed, and ends with it
        String receipt = trip(role, 50);
        meters(range(110));
        SystemClock.T += 200;
        stockBar(trap(0, 5, 6, 50));
        check(side() == trapBar(110, 200), "the camera bar");
        SystemClock.T += 3000;
        stockBar(trap(3, 9, 53, 50));
        SystemClock.T += 2000;
        turn(role, 50, receipt);
        check(side() == 50, "110 m was the camera's");
        trip(role, 0);
    }

    /**
     * With a distance, warning 53 counts down, camera 6 appears for 590 to 1660 ms and
     * the count goes on falling, then the warning is back and the car stands. The distance is still that of the warning.
     */
    private static void cameraGoesOn(int role) throws Exception {
        int[][] ways = {{130, 120, 110}, {80, 70}, {60, 50}, {50, 40}, {50, 40, 30}, {40, 30, 20}};
        for (int[] way : ways) for (int stands : new int[]{100, 590, 1200, 1201, 1290, 1660, 2000, 6000, 20000})
            for (int wait : new int[]{0, 60, 340, 1000}) for (int steps = 1; steps < 4; steps++) for (int change = 0; change < 7; change++) {
                if (wait >= stands) continue;
                String what = " " + Arrays.toString(way) + "/" + stands + "/" + wait + "/" + steps + "/" + change;
                String receipt = trip(role, 50);
                stockBar(trap(3, 9, 53, 50));
                for (int m : way) {
                    SystemClock.T += way[0] == 60 ? 300 : 1000; // 60 m: the count is newer than 1.2 s when the idle record comes
                    meters(range(m));
                }
                SystemClock.T += 300;
                if (change == 1 || change == 2) stockBar(trap(3, 9, 0, 50)); // idle for 370 ms before
                if (change == 1 || change == 2) SystemClock.T += 200;
                int m = way[way.length - 1];
                if (change == 2) meters(range(m -= 5)); // the count goes on under it
                if (change == 1 || change == 2) SystemClock.T += 170;
                stockBar(trap(0, 5, 6, 50));
                long came = SystemClock.T, first = 0;
                boolean passed = false; // the camera itself brought the count to 30 m, more than 2 s after its first distance
                for (int i = 0; i < steps; i++) {
                    SystemClock.T = came + wait + (stands - wait) / steps * i;
                    if (change == 3 && i == 1) stockBar(trap(1, 1, 3, 30)); // the camera's kind changes
                    int next = Math.max(5, m - 10);
                    if (first > 0 && m > 30 && next <= 30) passed = SystemClock.T - first > 2000;
                    if (first == 0) first = SystemClock.T;
                    meters(range(m = next));
                    check(side() == trapBar(m, 200), "the camera bar" + what);
                }
                SystemClock.T = came + stands;
                if (change == 4 || change == 5) stockBar(trap(3, 9, 0, 50)); // idle after
                if (change == 4) SystemClock.T += 370;
                if (change == 5) SystemClock.T += 1499;
                turn(role, 50, receipt);
                stockBar(trap(3, 9, change == 6 ? 59 : 53, 50));
                for (int s = 1; s <= 7; s++) {
                    SystemClock.T += 1000;
                    turn(role, 50, receipt);
                    if (!passed) check(side() == 0, "no turn bar beside the warning's own distance, " + s + " s" + what);
                }
                if (passed) check(side() == 50, "the camera was passed" + what);
                meters(range(m = Math.max(5, m - 5)));
                check(side() == 0, "it falls on" + what);
                meters(NO_RANGE);
                check(side() == 50, "the distance ended, the turn bar is back" + what);
            }

        // The camera disappears for 530 ms halfway through the count, returns and is passed.
        for (int other : new int[]{0, 53}) for (int distance = 0; distance < 2; distance++) {
            String receipt = trip(role, 50);
            stockBar(trap(3, 9, 53, 30));
            for (int m = 190; m >= 170; m -= 10) {
                meters(range(m));
                SystemClock.T += 1950;
            }
            stockBar(trap(1, 5, 6, 30));
            for (int m = 160; m >= 10; m -= 10) {
                if (m == 90) stockBar(trap(3, 9, other, 30));
                if (m == 90) SystemClock.T += 530;
                turn(role, 50, receipt);
                if (m == 90) check(side() == 0, "the camera may come back");
                if (m == 90) stockBar(trap(1, 5, 6, 30));
                for (int s = 0; m == 90 && distance == 0 && s < 4; s++) {
                    SystemClock.T += 1000;
                    turn(role, 50, receipt);
                    check(side() == 0, "back without a new distance: no turn bar beside its 100 m " + other + "/" + s);
                }
                meters(range(m));
                check(side() == trapBar(m, 200), "camera 6 at " + m + " m " + other);
                SystemClock.T += 1090;
            }
            turn(role, 50, receipt);
            check(stockBar(trap(3, 9, 53, 30)) == 50, "the camera took its distance along " + other + "/" + distance);
        }
        trip(role, 0);
    }

    private static int[] distant(int role) {
        return role == 1 ? formatHeld(4, 1, 70, 270, 1100, 0)
                : stockHeld(41, 13, 270, 70, 270, 1100);
    }

    /** A camera may be 300 m ahead while the next turn is still over 1 km away. */
    private static void pairedBar(Context navi) throws Exception {
        Context phone = new Context() {
            @Override public Object getSystemService(String name) { return null; }
        };
        java.lang.reflect.Field field = DanpungTrapBar.class.getDeclaredField("application");
        field.setAccessible(true);
        Object old = field.get(null);
        try {
            field.set(null, phone);
            SystemClock.T += 10000;
            ours(1, 70, 0);
            Handler.runAll();
            check(phone.registered.size() == 1 && PERMISSION.equals(phone.registered.get(0)[2]),
                    "protected camera receiver");
            BroadcastReceiver receiver = (BroadcastReceiver) phone.registered.get(0)[0];
            for (int role : new int[]{1, 2}) {
                for (int issue = 0; issue < 9; issue++) {
                    SystemClock.T += 3000;
                    RuntimeFixture.resetHold();
                    DanpungMainOwner.sent(role);
                    stock(camera(50), false, SystemClock.T);
                    navi.broadcasts.clear();
                    hudMsgStock(0x17e9, range(300));
                    Handler.runAll();
                    check(navi.broadcasts.size() == 1, "camera range relay");
                    Intent sample = navi.broadcasts.get(0);
                    check(DanpungLane.packageFor(role == 1 ? "aa" : "cp").equals(sample.pkg)
                            && sample.flags == FLAG_RECEIVER_REGISTERED_ONLY, "target the active app only");
                    if (issue == 1) sample.putExtra("receipt", "bad");
                    if (issue == 2) sample.putExtra("bar", 110);
                    if (issue == 3) sample.putExtra("gen", -1);
                    if (issue == 4) SystemClock.T += 2500;
                    receiver.onReceive(phone, sample);
                    if (issue == 5) SystemClock.T += 2500;
                    if (issue == 6) DanpungMainOwner.cleared(role);
                    if (issue == 7) SystemProperties.P.put("persist.danpung.warn.guard", 0);
                    if (issue == 8) SystemProperties.P.put("sys.danpung.accgen", 9);
                    check(Arrays.equals(distant(role), new int[]{70, 270, issue == 0 ? 100 : 0, 65535}),
                            "preserve distant turn, pair only a current warning " + role + "/" + issue);
                    if (issue == 0) {
                        check(distant(3 - role)[2] == 0, "no cross-projection pairing");
                        check(Arrays.equals(stockHeld(41, 13, 270, 70, 270, 94),
                                new int[]{13, 270, 20, 0}), "preserve phone AR distance and level");
                        check(pairWarning(role, new int[]{112, 0, 0, 65535}, 80)[2] == 0,
                                "destination does not borrow a camera gauge");
                        SystemClock.T += 500;
                        hudMsgStock(0x17e9, range(140));
                        Handler.runAll();
                        receiver.onReceive(phone, navi.broadcasts.get(1));
                        check(distant(role)[2] == 50, "paired level follows the camera countdown");
                    }
                    SystemProperties.P.clear();
                    SystemClock.T += 100;
                    stock(neutral(), true, SystemClock.T);
                    Handler.runAll();
                    receiver.onReceive(phone, navi.broadcasts.get(navi.broadcasts.size() - 1));
                    receiver.onReceive(phone, sample);
                    check(distant(role)[2] == 0, "late camera sample after stock withdrawal");
                }
            }
        } finally {
            field.set(null, old);
            Handler.Q.clear();
            SystemProperties.P.clear();
            RuntimeFixture.resetHold();
        }
    }

    private static void phone(boolean aa) {
        SystemClock.T = 100000L;
        SystemProperties.P.put("persist.danpung.log", 1);
        byte[] frame = {0,1,-1,3,4,90,91};
        for (int i = 0; i < 3; i++) {
            if (aa) {
                hudTurnAa(frame);
                hud2cAa(0,1,2,3,4,5,6,7,8);
            } else {
                hudTurnCp(frame);
                hud2cCp(0,1,2,3,4,5,6,7,8);
            }
            frame[6]++;
        }
        int path = aa ? 1 : 2;
        String label = aa ? "aa" : "cp";
        receipt(label, "hudturn", 1, path, "len=7 b0=0 b1=1 b2=255 b3=3 b4=4", -1, 0);
        receipt(label, "hudsub2c", 2, path, "a0=0 a1=1 a2=2 a3=3 a4=4 a5=5 a6=6 a7=7 a8=8", -1, 0);
        check(count("hudturn") == 1 && count("hudsub2c") == 1, "repeated phone output");
    }

    private static void checkStamp(java.text.SimpleDateFormat expected) {
        String stamp = DanpungLane.stamp();
        int start = stamp.indexOf(" t=");
        int end = stamp.indexOf(" up=");
        long when = Long.parseLong(stamp.substring(start + 3, end));
        if (!stamp.substring(0, start).equals(expected.format(new java.util.Date(when)))
                || !stamp.substring(end + 4).equals(Long.toString(SystemClock.T))) {
            throw new AssertionError("incorrect log timestamp");
        }
    }

    private static void stamps() throws Exception {
        java.util.TimeZone saved = java.util.TimeZone.getDefault();
        try {
            for (String zone : new String[] {"UTC", "Asia/Seoul", "GMT-03:30"}) {
                java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone(zone));
                checkStamp(new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", java.util.Locale.US));
            }
            Thread[] workers = new Thread[4];
            final Throwable[] failures = new Throwable[workers.length];
            for (int i = 0; i < workers.length; i++) {
                final int slot = i;
                workers[i] = new Thread(new Runnable() {
                    public void run() {
                        try {
                            java.text.SimpleDateFormat expected =
                                    new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", java.util.Locale.US);
                            for (int n = 0; n < 256; n++) checkStamp(expected);
                        } catch (Throwable failure) {
                            failures[slot] = failure;
                        }
                    }
                });
                workers[i].start();
            }
            for (int i = 0; i < workers.length; i++) {
                workers[i].join(10000);
                check(!workers[i].isAlive(), "timestamp worker blocked");
                if (failures[i] != null) throw new AssertionError(failures[i]);
            }
        } finally {
            java.util.TimeZone.setDefault(saved);
        }
    }

    private static String traceTurn(int[] cache,int path,int generation,int window) {
        java.util.Arrays.fill(cache,30,40,0);
        cache[30]=path;cache[31]=42;cache[32]=1;
        cache[33]=Float.floatToRawIntBits(330f);
        cache[34]=Float.floatToRawIntBits(210f);
        return kr.danpung.dnative.DLanesBridge.line(126,cache,generation,window);
    }

    private static void nativeCache() {
        int[] row=new int[128+30*6];
        for(int i=1;i<=5;i++){
            String msg=traceTurn(row,i,23,350);
            check(msg!=null && msg.contains("seq="+i+" path="+i+" type=42")
                    && msg.endsWith(" win=350"),"independent TBT route "+i);
        }
        for(int i=1;i<=5;i++)check(traceTurn(row,i,23,200)==null,"duplicate route "+i);
        check(kr.danpung.dnative.DLanesBridge.guidance(214,row,0,0)==1,"reset OEM receipts");
        for(int i=1;i<=5;i++) check((traceTurn(row,i,23,300)!=null)==(i>=3),"reset route "+i);
        check(traceTurn(row,1,24,420).contains("seq=9 path=1"),"generation boundary");
        check(traceTurn(row,9,24,350)==null && traceTurn(new int[307],1,24,300)==null,"bounded cache");
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            trace();
            nativeCache();
            overlay();
            barTransfer();
            cameraRange();
            releaseRetry();
            lateBar();
        } else if ("aa".equals(args[0]) || "cp".equals(args[0])) {
            phone("aa".equals(args[0]));
        } else {
            throw new AssertionError("unknown role");
        }
        stamps();
        System.out.println("HostHudTest passed=" + checks);
    }
}
