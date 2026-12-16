// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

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
        check(lease(2, 65, now, true)[0] == EV_YIELD, "lease yields to active stock bar");
        record.barGraphLevel = 0;
        hudTrapMessage(record);
        check(last("hudtrap").contains(" f11=0 "), "log must describe stock before overlay");
        check(record.barGraphLevel == 65, "bar overlay");
        v[11] = 65;
        check(Arrays.equals(v, trapValues(record)), "non-bar fields changed");
        check(lease(1, 0, now, true)[0] == 0, "old source cleared current source");
        check(expire(now + 3499)[0] == 0, "lease expired early");
        int[] end = expire(now + 3500);
        v[11] = 0;
        check(end[0] == EV_EXPIRE && Arrays.equals(Arrays.copyOfRange(end, 1, end.length), v),
              "lease expiry must restore stock");
        check(expire(now + 3501)[0] == 0, "duplicate expiry");
        SystemProperties.P.put("persist.danpung.log", 0);
        SystemClock.T += 2100L;
        int lines = count("hudtrap");
        lease(1, 48, SystemClock.T, true);
        record.barGraphLevel = 0;
        hudTrapStock(record);
        check(record.barGraphLevel == 48 && lines == count("hudtrap"), "log switch gated the overlay");
        check(lease(1, 0, SystemClock.T, true)[12] == 0, "stock release");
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
        } else if ("aa".equals(args[0]) || "cp".equals(args[0])) {
            phone("aa".equals(args[0]));
        } else {
            throw new AssertionError("unknown role");
        }
        stamps();
        System.out.println("HostHudTest passed=" + checks);
    }
}
