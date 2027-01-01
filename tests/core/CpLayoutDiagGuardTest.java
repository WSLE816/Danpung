// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.cpc;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/** Host regression test for C1-02: CpLayoutDiag health guard requires uiSync (en bit 8). */
public final class CpLayoutDiagGuardTest {
    private static void writeSetup(File dir, String line) throws Exception {
        FileOutputStream out = new FileOutputStream(new File(dir, CpLayoutDiag.REC_SETUP));
        try {
            out.write((line + "\n").getBytes(StandardCharsets.US_ASCII));
        } finally {
            out.close();
        }
    }

    private static int lastGe(List<String> lines) {
        for (int i = lines.size() - 1; i >= 0; i--) {
            String l = lines.get(i);
            if (!l.startsWith("cpsess ")) continue;
            int at = l.indexOf(" ge=");
            if (at < 0) continue;
            int end = l.indexOf(' ', at + 4);
            return Integer.parseInt(end < 0 ? l.substring(at + 4) : l.substring(at + 4, end));
        }
        throw new AssertionError("no cpsess line found: " + lines);
    }

    private static boolean runShortWireless(File dir, String setupLine, int syncReady, long durMs, List<String> lines) throws Exception {
        lines.clear();
        writeSetup(dir, setupLine);
        ThemeChannels ch = new ThemeChannels(dir);
        ch.sync.count.ready = syncReady;
        CpLayoutDiag.testNow = 10_000L;
        CpLayoutDiag.sessionStarted(1, ch);
        CpLayoutDiag.testNow = 10_000L + durMs;
        return CpLayoutDiag.sessionEnded(1, ch, 1L, 0, 0);
    }

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAILED: " + msg);
    }

    private static void checkRecords(File dir) throws Exception {
        File file = new File(dir, "records");
        for (String row : new String[] { "1 15 15 1 1\n", "2 15 15 1 1 3 1 1 1 1 1 1 1 1\n" }) {
            Files.write(file.toPath(), row.getBytes(StandardCharsets.US_ASCII));
            int[] setup = CpLayoutDiag.layoutRecord(file, 14, 5);
            check(setup != null && setup.length == (row.startsWith("1") ? 5 : 14), "valid SETUP");
        }
        for (String bad : new String[] { "2 15 15 1 1\n", "1 15 15 1 1", "1 15 15 1 1\n0\n",
                "1 15 -1 1 1\n", "1 0 0 0 000000000\n", "2 15 15 1 1 3 1 1 1 1 1 1 2 1\n" }) {
            Files.write(file.toPath(), bad.getBytes(StandardCharsets.US_ASCII));
            check(CpLayoutDiag.layoutRecord(file, 14, 5) == null, "refuse malformed SETUP");
        }
        Files.write(file.toPath(), "2\n".getBytes(StandardCharsets.US_ASCII));
        int[] bits = CpLayoutDiag.layoutRecord(file, 10, 1);
        check(bits != null && bits.length == 1 && bits[0] == 2, "legacy mask equals v2 tag");
        String head = "1 -3 0\n";
        Files.write(file.toPath(), (head + "1 0 2\n").getBytes(StandardCharsets.US_ASCII));
        check(CpLayoutDiag.firstLineRecord(file, 3, 1)[1] == -3, "signed admit prefix");
        check(CpLayoutDiag.record(file, 3) == null, "whole record cannot consume a prefix");
        for (String bad : new String[] { "1 -0 2\n", "1 01 2\n", "-1 1 2\n", "1  2 3\n", "1 2 3" }) {
            Files.write(file.toPath(), bad.getBytes(StandardCharsets.US_ASCII));
            check(CpLayoutDiag.firstLineRecord(file, 3, 1) == null, "reject non-canonical prefix");
        }
        byte[] longFile = new byte[4097];
        System.arraycopy(head.getBytes(StandardCharsets.US_ASCII), 0, longFile, 0, head.length());
        Files.write(file.toPath(), longFile);
        check(CpLayoutDiag.firstLineRecord(file, 3, 1) == null, "admit total size bound");
        Files.write(file.toPath(), java.util.Arrays.copyOf(longFile, 4096));
        check(CpLayoutDiag.firstLineRecord(file, 3, 1)[1] == -3, "4 KiB admit file");
    }

    public static void main(String[] args) throws Exception {
        File dir = Files.createTempDirectory("cplayout-guard-").toFile();
        final List<String> lines = new ArrayList<String>();
        CpLayoutDiag.Sink sink = new CpLayoutDiag.Sink() {
            @Override public void line(String text) { lines.add(text); }
            @Override public void prop(String key, String value) { }
        };

        try {
            checkRecords(dir);
            // 1. v2 en=7 (VSP + altScreen + viewAreas, NO uiSync): 0 false strikes on repeated short drops
            CpLayoutDiag.reset();
            CpLayoutDiag.sink = sink;
            CpLayoutDiag.testWanted = 1;
            CpLayoutDiag.testNow = 1_000L;
            CpLayoutDiag.attached(dir, false);
            for (int k = 0; k < 3; k++) {
                boolean tripped = runShortWireless(dir, "2 7 7 1 1 3 1 1 1 1 1 1 1 1", 0, 3_000L, lines);
                check(!tripped, "v2 en=7 must never trip guard (iter " + k + ")");
                check(CpLayoutDiag.currentGuardStrikes() == 0, "v2 en=7 strikes must stay 0");
                check(lastGe(lines) == CpLayoutDiag.GE_NOT_THEMED, "v2 en=7 must evaluate GE_NOT_THEMED");
            }

            // 2. v2 en=3 (VSP + altScreen, NO uiSync): 0 false strikes
            for (int k = 0; k < 3; k++) {
                boolean tripped = runShortWireless(dir, "2 3 3 1 1 3 1 1 1 1 1 1 1 1", 0, 2_000L, lines);
                check(!tripped, "v2 en=3 must never trip guard");
                check(CpLayoutDiag.currentGuardStrikes() == 0, "v2 en=3 strikes must stay 0");
                check(lastGe(lines) == CpLayoutDiag.GE_NOT_THEMED, "v2 en=3 must evaluate GE_NOT_THEMED");
            }

            // 3. v2 en=5 (VSP + viewAreas, NO uiSync): both realistic (lt=0,sp=0) and synthetic (lt=1,sp=1) -> 0 strikes
            for (String row : new String[] {
                    "2 5 1 1 0 3 0 4 1 1 1 1 1 1",
                    "2 5 5 1 1 3 1 1 1 1 1 1 1 1"
            }) {
                for (int k = 0; k < 3; k++) {
                    boolean tripped = runShortWireless(dir, row, 0, 2_000L, lines);
                    check(!tripped, "v2 en=5 must never trip guard: " + row);
                    check(CpLayoutDiag.currentGuardStrikes() == 0, "v2 en=5 strikes must stay 0");
                    check(lastGe(lines) == CpLayoutDiag.GE_NOT_THEMED, "v2 en=5 must evaluate GE_NOT_THEMED");
                }
            }

            // 4. v2 en=15 (with uiSync bit 8): 1st short drop = strike 1, en=7 does NOT bump, 2nd en=15 = trips
            check(!runShortWireless(dir, "2 15 15 1 1 3 1 1 1 1 1 1 1 1", 0, 4_000L, lines), "en=15 #1 should not trip yet");
            check(CpLayoutDiag.currentGuardStrikes() == 1, "en=15 #1 should set strike=1");
            check(lastGe(lines) == CpLayoutDiag.GE_STRIKE, "en=15 #1 ge should be GE_STRIKE");

            check(!runShortWireless(dir, "2 7 7 1 1 3 1 1 1 1 1 1 1 1", 0, 4_000L, lines), "en=7 after strike=1 must not trip");
            check(CpLayoutDiag.currentGuardStrikes() == 1, "en=7 must preserve strike=1 without incrementing");
            check(lastGe(lines) == CpLayoutDiag.GE_NOT_THEMED, "en=7 ge should be GE_NOT_THEMED");

            check(runShortWireless(dir, "2 15 15 1 1 3 1 1 1 1 1 1 1 1", 0, 4_000L, lines), "en=15 #2 must trip guard");
            check(CpLayoutDiag.currentGuardStrikes() == 2, "en=15 #2 strikes should be 2");
            check(lastGe(lines) == CpLayoutDiag.GE_TRIPPED, "en=15 #2 ge should be GE_TRIPPED");

            check(!runShortWireless(dir, "2 15 15 1 1 3 1 1 1 1 1 1 1 1", 0, 4_000L, lines), "en=15 #3 already guarded");
            check(lastGe(lines) == CpLayoutDiag.GE_ALREADY_GUARDED, "en=15 #3 ge should be GE_ALREADY_GUARDED");

            // 5. v2 en=9 (VSP + uiSync, no altScreen): still protected by health guard + healthy sy==1 reset
            CpLayoutDiag.reset();
            CpLayoutDiag.sink = sink;
            CpLayoutDiag.testWanted = 1;
            CpLayoutDiag.testNow = 1_000L;
            CpLayoutDiag.attached(dir, false);
            check(!runShortWireless(dir, "2 9 9 1 1 3 1 1 1 1 1 1 1 1", 0, 5_000L, lines), "en=9 #1 strike");
            check(CpLayoutDiag.currentGuardStrikes() == 1, "en=9 #1 strike=1");
            check(!runShortWireless(dir, "2 9 9 1 1 3 1 1 1 1 1 1 1 1", 1, 5_000L, lines), "en=9 sy=1 healthy reset");
            check(CpLayoutDiag.currentGuardStrikes() == 0, "en=9 sy=1 resets strikes to 0");
            check(lastGe(lines) == CpLayoutDiag.GE_HEALTHY_RESET, "en=9 sy=1 ge=GE_HEALTHY_RESET");
            check(!runShortWireless(dir, "2 9 9 1 1 3 1 1 1 1 1 1 1 1", 0, 5_000L, lines), "en=9 strike 1 again");
            check(runShortWireless(dir, "2 9 9 1 1 3 1 1 1 1 1 1 1 1", 0, 5_000L, lines), "en=9 strike 2 trips");

            // 6. v1 legacy setup format: en=7 must not trip; en=15 still strikes and trips
            CpLayoutDiag.reset();
            CpLayoutDiag.sink = sink;
            CpLayoutDiag.testWanted = 1;
            CpLayoutDiag.testNow = 1_000L;
            CpLayoutDiag.attached(dir, false);
            check(!runShortWireless(dir, "1 7 7 1 1", 0, 3_000L, lines), "v1 en=7 must not strike");
            check(CpLayoutDiag.currentGuardStrikes() == 0, "v1 en=7 strikes=0");
            check(lastGe(lines) == CpLayoutDiag.GE_NOT_THEMED, "v1 en=7 GE_NOT_THEMED");
            check(!runShortWireless(dir, "1 15 15 1 1", 0, 3_000L, lines), "v1 en=15 #1 strike");
            check(CpLayoutDiag.currentGuardStrikes() == 1, "v1 en=15 strike=1");
            check(runShortWireless(dir, "1 15 15 1 1", 0, 3_000L, lines), "v1 en=15 #2 trips");
            check(lastGe(lines) == CpLayoutDiag.GE_TRIPPED, "v1 en=15 GE_TRIPPED");

            // No diagnostics requested. Health must see the same channel and
            // SETUP evidence, even when the transport counters have no readers.
            CpLayoutDiag.reset();
            CpLayoutDiag.sink = null;
            CpLayoutDiag.testWanted = 0;
            CpLayoutDiag.attached(dir, false);
            String themed = "2 15 15 1 1 3 1 1 1 1 1 1 1 1";
            check(!runShortWireless(dir,themed,0,4000L,lines) && CpLayoutDiag.currentGuardStrikes()==1,
                    "silent short connection records the first strike");
            check(!runShortWireless(dir,themed,1,4000L,lines) && CpLayoutDiag.currentGuardStrikes()==0,
                    "silent sync restores health");
            check(!CpLayoutDiag.recordPreSessionFailure(null,1000L,11500L)
                    && CpLayoutDiag.currentGuardStrikes()==1,"silent pre-setup strike");
            check(runShortWireless(dir,themed,0,4000L,lines) && CpLayoutDiag.currentGuardStrikes()==2,
                    "silent pre-setup and setup failure share the guard");
            check(lines.isEmpty(),"silent guard emitted lines");
            System.out.println("CpLayoutDiagGuardTest: ALL CHECKS PASSED");
        } finally {
            CpLayoutDiag.reset();
            File[] kids = dir.listFiles();
            if (kids != null) for (File f : kids) f.delete();
            dir.delete();
        }
    }
}
