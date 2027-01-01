// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.cpc;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** The connection record that DiPO keeps without any recording: what is collected, when it is written and what survives. */
final class CpStartsRecordTest {
    /** Every number at its widest. tests/core/test_roundtrip_cp_starts.py sends these rows through DCore's USB save. */
    static final String[] WIDEST = {
        "1 9988 65535 31000000 10402 60000 99999000 99 60000 4 3 7 5 99 3 3 3 7 -1 1 99999010 0 6 99999100 1515\n",
        "1 9989 65535 31000001 10402 60000 99999001 99 60000 4 3 7 5 99 3 3 3 7 -1 1 99999011 0 6 99999101 1515\n",
        "1 9990 65535 31000002 10402 60000 99999002 99 60000 4 3 7 5 99 3 3 3 7 -1 1 99999012 0 6 99999102 1515\n",
        "1 9991 65535 31000003 10402 60000 99999003 99 60000 4 3 7 5 99 3 3 3 7 -1 1 99999013 0 6 99999103 1515\n",
        "1 9992 65535 31000004 10402 60000 99999004 99 60000 4 3 7 5 99 3 3 3 7 -1 1 99999014 0 6 99999104 1515\n",
        "1 9993 65535 31000005 10402 60000 99999005 99 60000 4 3 7 5 99 3 3 3 7 -1 1 99999015 0 6 99999105 1515\n",
        "1 9994 65535 31000006 10402 60000 99999006 99 60000 4 3 7 5 99 3 3 3 7 -1 1 99999016 0 6 99999106 1515\n",
        "1 9995 65535 31000007 10402 60000 99999007 99 60000 4 3 7 5 99 3 3 3 7 -1 1 99999017 0 6 99999107 1515\n",
        "1 9996 65535 31000008 10402 60000 99999008 99 60000 4 3 7 5 99 3 3 3 7 -1 1 99999018 0 6 99999108 1515\n",
        "1 9997 65535 31000009 10402 60000 99999009 99 60000 4 3 7 5 99 3 3 3 7 -1 1 99999019 0 6 99999109 1515\n",
        "1 9998 65535 31000010 10402 60000 99999010 99 60000 4 3 7 5 99 3 3 3 7 -1 1 99999020 0 6 99999110 1515\n",
        "1 9999 65535 31000011 10402 60000 99999011 99 60000 4 3 7 5 99 3 3 3 7 -1 1 99999021 0 6 99999111 1515\n",
    };
    private static int checks;
    private static File dir;
    private static long base;
    private static DanpungTheme.Worker worker;
    private static java.lang.reflect.Field workerField;
    private static final List<String> written = Collections.synchronizedList(new ArrayList<String>());

    private static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError("starts: " + reason + " " + written);
        checks++;
    }

    private static void prop(String name, String value) {
        android.os.SystemProperties.set(name, value);
    }

    private static void settle() throws Exception {
        for (int i = 0; i < 400 && CpLayoutDiag.pending.get() != 0; i++) Thread.sleep(5);
        check(CpLayoutDiag.pending.get() == 0, "the writer is done");
    }

    /** Another start of the CarPlay service, up ms after the boot. */
    private static void service(long up) throws Exception {
        settle();
        CpLayoutDiag.testNow = base = up;
        CpLayoutDiag.attached(dir);
        worker = new DanpungTheme.Worker(null, dir, new File(dir, "theme"), new File(dir, "climate"));
        workerField.set(null, worker);
        worker.lastState = 2;
        worker.lastWhy = StartSession.WHY_AP;
        prop("sys.danpung.themegate", "");
        written.clear();
    }

    /** The theme worker passes once a second until the given time after the service start. */
    private static void until(long at) throws Exception {
        for (long now = CpLayoutDiag.testNow; now < base + at; ) {
            now = Math.min(base + at, now + 1000);
            CpLayoutDiag.testNow = now;
            CpLayoutDiag.startsTick();
        }
        settle();
    }

    /** The phone arrived age ms ago and is offered now. */
    private static void send(long at, long age, int end) {
        CpLayoutDiag.testNow = base + at;
        DanpungTheme.attachMayWait();
        DanpungTheme.attachHeld(age, end != 0, end);
    }

    private static void session(long at, int transport) {
        CpLayoutDiag.testNow = base + at;
        CpLayoutDiag.sessionStarted(transport, null);
    }

    private static void end(long at, int transport) {
        CpLayoutDiag.testNow = base + at;
        CpLayoutDiag.sessionEnded(transport, null);
    }

    private static int[] row(int index) {
        String[] part = written.get(index).split(" ");
        check(part.length == 25, "25 numbers");
        int[] out = new int[26];
        for (int i = 0; i < 25; i++) out[i + 1] = Integer.parseInt(part[i]);
        return out;
    }

    private static void collecting() throws Exception {
        StartSession.testBuiltInAddresses = new ArrayList<String>();
        prop("sys.danpung.accstop", "0");
        service(26000);
        send(1000, 0, 0);
        check(written.isEmpty() && !new File(dir, CpLayoutDiag.REC_STARTS).exists(), "the Bluetooth thread writes nothing");
        DanpungTheme.attachMayWait();
        StartSession.testBuiltInAddresses = Arrays.asList("192.168.43.1");
        CpLayoutDiag.testNow = base + 1900;
        DanpungTheme.attachMayWait();
        worker.lastState = 3;
        worker.lastWhy = 0;
        DanpungTheme.attachHeld(900, true, 1);
        until(2000);
        prop("sys.danpung.themegate", "v1;1;28500;1;0;28500;0");
        Files.write(new File(dir, CpLayoutDiag.REC_SETUP).toPath(),
                "2 15 7 1 1 2 1 1 1 1 1 4 3 1\n".getBytes(StandardCharsets.US_ASCII));
        session(4000, 1);
        until(5900);
        check(written.isEmpty(), "nothing before the session ran two seconds");
        long wall = System.currentTimeMillis() / 60000;
        until(9000);
        check(written.size() == 1, "one row for one connection");
        int[] r = row(0);
        check(r[4] >= wall && r[4] <= wall + 1, "wall minutes");
        r[4] = 0;
        check(Arrays.equals(r, new int[] { 0, 1, 1, 0x3f2a, 0, 10402, 26000, 27000, 0, 900, 1, 1, 0, 3, 0, 0, 1, 0, 0, 0, 0,
                28500, 1, 0, 30000, 1507 }), "all numbers " + Arrays.toString(r));
        end(9500, 1);
        until(30000);
        check(written.size() == 1, "and never again");

        service(26000);
        send(1000, 0, 0);
        until(12000);
        check(written.isEmpty(), "twelve seconds for a session");
        until(20000);
        check(written.size() == 1 && row(0)[24] == -1 && row(0)[25] == -1, "written without a session");
        session(20500, 1);
        until(40000);
        check(written.size() == 2 && row(1)[24] == 46500 && row(1)[2] == row(0)[2] && row(1)[7] == row(0)[7],
                "a late session writes the same row again, two writes at most");

        service(26000);
        send(1000, 0, 0);
        until(2000);
        send(3000, 0, 0);
        until(4000);
        send(5000, 0, 0);
        until(5500);
        session(6000, 1);
        until(9000);
        check(written.size() == 1 && row(0)[8] == 2 && row(0)[7] == 31000 && row(0)[2] == 1, "three arrivals, one row");
        send(10000, 0, 0);
        until(30000);
        check(written.size() == 2 && row(1)[2] == 2 && row(1)[8] == 0, "the next phone is the next row");
        send(31000, 0, 0);
        until(50000);
        check(written.size() == 3 && row(2)[2] == 3, "a written row is not reused for another arrival");

        service(26000);
        send(1000, 0, 0);
        until(2000);
        session(2100, 1);
        end(3000, 1);
        until(4000);
        check(written.size() == 1 && row(0)[24] == 28100, "a session that ended after a second");

        // The answer in the note belongs to a phone before this one: from the service before, or from this one.
        for (String note : new String[] { "v1;1;20000;1;0;20000;0", "v1;2;28000;0;3;27500;3" }) {
            service(26000);
            prop("sys.danpung.themegate", note);
            until(3000);
            session(4000, 1);
            until(9000);
            check(written.size() == 1, "a session that we did not offer");
            r = row(0);
            for (int f : new int[] { 7, 9, 10, 15, 16, 21, 22, 23 }) check(r[f] == -1, "no arrival, field " + f);
            check(r[8] == 0 && r[11] == 1 && r[13] == 2 && r[24] == 30000, "but the state now");
        }

        service(26000);
        until(3000);
        session(4000, 0);
        until(9000);
        end(10000, 0);
        until(12000);
        CpLayoutDiag.recordPreSessionFailure(null, -1, -1);
        until(40000);
        check(written.isEmpty(), "a wired session leaves no row, also when a wireless attempt fails later");

        service(26000);
        CpLayoutDiag.testNow = base + 1000;
        DanpungTheme.attachMayWait();
        StartSession.testBuiltInAddresses = new ArrayList<String>();
        send(9000, 0, 0);
        until(25000);
        check(row(0)[15] == 0, "an old first look is not used for the next phone");
        DanpungTheme.attachHeld(-5, false, 0);
        until(45000);
        check(row(1)[7] == -1 && row(1)[9] == -1 && row(1)[10] == 0, "an impossible age is unknown");
        prop("sys.danpung.accstop", "1");
        prop(DanpungClimate.PROP_GUARD, "1");
        prop(DanpungClimate.PROP_STD_GUARD, "1");
        send(46000, 1000, 2);
        until(60000);
        check(row(2)[18] == 5 && row(2)[20] == 1 && row(2)[10] == 2, "guards, ignition and the limit");
        prop("sys.danpung.accstop", "");
        prop(DanpungClimate.PROP_GUARD, "");
        prop(DanpungClimate.PROP_STD_GUARD, "");
    }

    /** arrival is 27000; the note is v1;calls;uptime;ok;why;first uptime;first why */
    private static void gate() throws Exception {
        Object[][] table = {
            { "v1;2;39000;1;0;28000;3", 28000, 0, 3 }, { "v1;5;28400;1;0;9000;3", 28400, 1, 0 },
            { "v1;5;26999;1;0;9000;3", -1, -1, -1 }, { "", -1, -1, -1 }, { "v2;2;39000;1;0;28000;3", -1, -1, -1 },
            { "v1;2;39000;1;0;28000", -1, -1, -1 }, { "v1;2;39000;1;0;28000;3;4", -1, -1, -1 },
            { "v1;2;39000;1;x;28000;3", -1, -1, -1 }, { "v1;2;-39000;1;0;28000;3", -1, -1, -1 },
        };
        for (Object[] t : table) {
            service(26000);
            send(1000, 0, 0);
            prop("sys.danpung.themegate", (String) t[0]);
            until(20000);
            int[] r = row(0);
            check(r[21] == (Integer) t[1] && r[22] == (Integer) t[2] && r[23] == (Integer) t[3], "gate " + t[0]);
        }
        prop("sys.danpung.themegate", "");
        check(CpLayoutDiag.bootCode("ffff0000-0000") == 65535 && CpLayoutDiag.bootCode("") == -1
                && CpLayoutDiag.bootCode("GG12") == -1 && CpLayoutDiag.buildCode("danpung-1.0.4-r2") == 10402
                && CpLayoutDiag.buildCode("danpung-1.0.4-r0+12") == 10400 && CpLayoutDiag.buildCode("") == -1
                && CpLayoutDiag.buildCode("other-1.0.4-r2") == -1, "version and boot numbers");
    }

    private static void workerPasses() throws Exception {
        service(26000);
        send(1000, 0, 0);
        worker.start();
        for (int i = 0; i < 100 && written.isEmpty(); i++) {
            CpLayoutDiag.testNow += 1000;
            worker.wake();
            Thread.sleep(20);
        }
        worker.close();
        worker.join(3000);
        settle();
        check(written.size() == 1, "the theme worker writes it by itself");
    }

    private static String line(int number, int boot, int attach, int end) {
        StringBuilder s = new StringBuilder("1 " + number + " " + boot + " 100 10402 " + attach);
        for (int i = 7; i < 25; i++) s.append(" 0");
        return s.append(' ').append(end).toString();
    }

    private static void text() throws Exception {
        String a = line(1, 500, 26000, 7), b = line(2, 500, 26000, 7);
        check(CpLayoutDiag.startsText("", a).equals(a + "\n"), "first row");
        check(CpLayoutDiag.startsText(a + "\n", b).equals(a + "\n" + b + "\n"), "next row");
        String late = line(2, 500, 26000, 9);
        check(CpLayoutDiag.startsText(a + "\n" + b + "\n", late).equals(a + "\n" + late + "\n"), "second write replaces the first");
        check(CpLayoutDiag.startsText(a + "\n", late).equals(a + "\n" + late + "\n"), "a first write that was lost replaces nothing");
        String boot = line(2, 501, 26000, 9), again = line(2, 500, 90000, 9);
        check(CpLayoutDiag.startsText(b + "\n", boot).equals(b + "\n" + boot + "\n")
                && CpLayoutDiag.startsText(b + "\n", again).equals(b + "\n" + again + "\n"), "another boot or service is another row");
        for (String bad : new String[] { "", "garbage", "2" + a.substring(1), a + " 0", a.substring(2), a.replace(" 7", " 07"),
                a.replace(" 7", " +7"), a.replace(" 7", " -7"), a.replace(" 7", " 123456789"), a.replace(" 7", "  7"), a + "\r" })
            check(CpLayoutDiag.startsText(a + "\n" + bad + "\n" + b + "\n", late).equals(a + "\n" + late + "\n"), "damaged line " + bad);
        String all = "";
        for (String row : WIDEST) all = CpLayoutDiag.startsText(all, row.trim());
        check(all.equals(String.join("", WIDEST)) && all.length() <= CpLayoutDiag.STARTS_BYTES, "twelve widest rows fit");
        check(CpLayoutDiag.startsText(all, a).equals(all.substring(WIDEST[0].length()) + a + "\n"), "the oldest row leaves");
    }

    private static void file() throws Exception {
        File file = new File(dir, CpLayoutDiag.REC_STARTS);
        if (File.separatorChar != '/') return;
        String kept = new String(Files.readAllBytes(file.toPath()), StandardCharsets.US_ASCII);
        check(kept.endsWith(written.get(written.size() - 1) + "\n"), "the writer thread keeps the rows");
        String twelve = "";
        for (int i = 1; i <= 14; i++) {
            check(CpLayoutDiag.writeStarts(line(i, 1, 1, 1), dir), "row " + i);
            if (i > 2) twelve += line(i, 1, 1, 1) + "\n";
        }
        check(new String(Files.readAllBytes(file.toPath()), StandardCharsets.US_ASCII).equals(twelve), "the file holds the last twelve");
        int count = written.size();
        check(!CpLayoutDiag.writeStarts("1 2 malformed", dir), "reject malformed replacement row");
        check(!CpLayoutDiag.writeStarts(line(1, 1, 1, 1) + "\n" + line(2, 1, 1, 1), dir), "reject multiple incoming rows");
        check(count == written.size() && new String(Files.readAllBytes(file.toPath()), StandardCharsets.US_ASCII).equals(twelve),
                "invalid input never evicts a valid startup row or reaches the sink");
        check(Files.getPosixFilePermissions(file.toPath()).size() == 2 && !new File(dir, CpLayoutDiag.REC_STARTS + ".tmp").exists(),
                "for its owner only, no temporary file");
        file.delete();
        File other = new File(dir, "other");
        Files.write(other.toPath(), "keep\n".getBytes(StandardCharsets.US_ASCII));
        Files.createSymbolicLink(file.toPath(), other.toPath());
        check(!CpLayoutDiag.writeStarts(line(1, 1, 1, 1), dir) && Files.isSymbolicLink(file.toPath())
                && new String(Files.readAllBytes(other.toPath()), StandardCharsets.US_ASCII).equals("keep\n"), "a link is left alone");
        file.delete();
        check(file.mkdir() && !CpLayoutDiag.writeStarts(line(1, 1, 1, 1), dir) && file.isDirectory(), "a folder is left alone");
        file.delete();
        Files.write(file.toPath(), new byte[3000]);
        check(CpLayoutDiag.writeStarts(line(1, 1, 1, 1), dir) && file.length() == line(1, 1, 1, 1).length() + 1, "an oversized file starts anew");
    }

    static int run(File folder) throws Exception {
        dir = folder;
        File control = new File(folder, "control"), boot = new File(folder, "boot_id");
        control.mkdir();
        Files.write(new File(control, "d.build").toPath(), "danpung-1.0.4-r2+7\n".getBytes(StandardCharsets.US_ASCII));
        Files.write(boot.toPath(), "3f2a0000-1111-4222-8333-444455556666\n".getBytes(StandardCharsets.US_ASCII));
        workerField = DanpungTheme.class.getDeclaredField("worker");
        workerField.setAccessible(true);
        final List<String> threads = Collections.synchronizedList(new ArrayList<String>());
        DanpungClimate.activeControl = control;
        DanpungClimate.activeBootId = boot;
        DanpungClimate.guard = new CrashGuard(new File(folder, DanpungClimate.GUARD));
        DanpungClimate.screenWidthPx = 1920;
        DanpungClimate.projectionWidthPx = 0;
        com.daudio.app.dipo.service.DipoService.live = new com.daudio.app.dipo.service.DipoService();
        com.daudio.app.dipo.service.DipoService.unreadable = false;
        com.daudio.app.dipo.service.DipoService.live.full = true;
        com.daudio.app.dipo.service.DipoService.live.split = false;
        DanpungClimate.expectedWidthPx = DanpungClimate.expectedWidth();
        CpLayoutDiag.sink = new CpLayoutDiag.Sink() {
            @Override public void line(String text) { }
            @Override public void prop(String key, String value) {
                if (!CpLayoutDiag.REC_STARTS.equals(key)) return;
                written.add(value);
                threads.add(Thread.currentThread().getName());
            }
        };
        CpLayoutDiag.testAsync = true;
        for (String guard : new String[] { DanpungClimate.PROP_GUARD, DanpungClimate.PROP_STD_GUARD, DanpungClimate.PROP_THEME_GUARD })
            prop(guard, "");
        try {
            collecting();
            gate();
            workerPasses();
            check(new java.util.HashSet<String>(threads).equals(Collections.singleton("danpung-cpprops")), "only the writer thread writes");
            text();
            file();
        } finally {
            settle();
            CpLayoutDiag.sink = null;
            CpLayoutDiag.testAsync = false;
            CpLayoutDiag.testNow = -1;
            CpLayoutDiag.reset();
            workerField.set(null, null);
            StartSession.testBuiltInAddresses = null;
            DanpungClimate.activeControl = DanpungClimate.activeBootId = null;
            DanpungClimate.guard = null;
        }
        return checks;
    }
}
