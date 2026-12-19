// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.SystemClock;
import android.os.SystemProperties;
import android.util.Log;
import java.util.Arrays;
import static kr.danpung.DanpungStandard.*;
import static kr.danpung.DanpungTrapBar.*;

/** Exercises the actual HUD path using only Android stubs and a 22-field OEM record stand-in. */
public final class HostHudTest {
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
        check(record.barGraphLevel == 0, "native zero protected");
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
        attach(navi);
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
            check(stock(v, false, t) == -1, "release cannot replace a still active warning");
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
                if (issue == 1) cam[12] = 0;
                if (issue == 2) cam[16] = 9;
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
                    resetHold();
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
            resetHold();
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

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            trace();
            overlay();
            barTransfer();
            cameraRange();
            releaseRetry();
        } else if ("aa".equals(args[0]) || "cp".equals(args[0])) {
            phone("aa".equals(args[0]));
        } else {
            throw new AssertionError("unknown role");
        }
        stamps();
        System.out.println("HostHudTest passed=" + checks);
    }
}
