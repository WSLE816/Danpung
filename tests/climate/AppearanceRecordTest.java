// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.cpc;

import java.io.File;
import java.nio.file.Files;

/** Run with the host Process and SystemProperties stubs ahead of the API 18 jar. */
public final class AppearanceRecordTest {
    private static void check(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
    }

    public static void main(String[] args) throws Exception {
        File files = new File(".").getCanonicalFile();
        File record = new File(files, DanpungTheme.APPEARANCE);
        try {
            for (String policy : new String[] {"light", "dark", "auto"}) {
                android.os.SystemProperties.set(CpAppearance.PROP, policy);
                int p = CpAppearance.policyOf(policy);
                int night = CpAppearance.effectiveNight(1, p);
                for (String override : new String[] {"", "0", "1", "2"}) {
                    android.os.SystemProperties.set(CpAppearance.OVERRIDE_PROP, override);
                    int setting = CpAppearance.settingForPolicy(p, override);
                    check(DanpungTheme.publishAppearance(files, night, setting), "appearance published");
                    String row = new String(Files.readAllBytes(record.toPath()), "US-ASCII");
                    check(row.equals("3 " + android.os.Process.myPid() + " " + night + " " + setting + " " + p + "\n"),
                            "writer binds mode and setting to the current policy");
                }
            }
            // 0.9.7-r6: all policies/modes default to SETTING_USER (1); auto in S1/S2 still publishes car's mode.
            android.os.SystemProperties.set(CpAppearance.PROP, "auto");
            android.os.SystemProperties.set(CpAppearance.OVERRIDE_PROP, "");
            for (int mode = 0; mode <= 2; mode++) {
                CpAppearance.sessionMode(mode);
                int setting = CpAppearance.SETTING_USER;
                for (int night = 0; night <= 1; night++) {
                    check(DanpungTheme.publishAppearance(files, night, setting), "auto record in mode " + mode);
                    String row = new String(Files.readAllBytes(record.toPath()), "US-ASCII");
                    check(row.equals("3 " + android.os.Process.myPid() + " " + night + " " + setting + " 0\n"),
                            "auto row follows the car in mode " + mode);
                }
                check(!DanpungTheme.publishAppearance(files, 1, CpAppearance.SETTING_AUTO),
                        "stale Automatic setting dropped in mode " + mode);
            }
            for (int mode = 0; mode <= 2; mode++) {
                CpAppearance.sessionMode(mode, CpAppearance.MAP_DIAG_CENTER);
                for (String choice : new String[]{"light", "dark", "auto"}) {
                    android.os.SystemProperties.set(CpAppearance.PROP, choice);
                    int[] resolved = CpAppearance.resolve(1, choice, "");
                    int night = "light".equals(choice) ? 0 : 1;
                    int setting = CpAppearance.SETTING_USER;
                    check(resolved[1] == night && resolved[2] == setting, "selected center state");
                    check(DanpungTheme.publishAppearance(files, night, setting), "center publish");
                    check(!DanpungTheme.publishAppearance(files, night, 0), "stale r5 center setting");
                    check(!DanpungTheme.publishAppearance(files, night, 2), "stale r4 center setting");
                    String row = new String(Files.readAllBytes(record.toPath()), "US-ASCII");
                    check(row.equals(CpAppearance.policyRow(android.os.Process.myPid(), CpAppearance.policyOf(choice),
                            night, setting)), "center row follows explicit policy and releases on auto");
                }
            }
            CpAppearance.sessionMode(0);
            android.os.SystemProperties.set(CpAppearance.PROP, "dark");
            android.os.SystemProperties.set(CpAppearance.OVERRIDE_PROP, "");
            check(!DanpungTheme.publishAppearance(files, 0, 1), "drop delayed light call after selecting dark");
            check(!DanpungTheme.publishAppearance(files, 1, 2), "drop delayed bench call after clearing override");
            check(DanpungTheme.publishAppearance(files, 1, 1), "initial dark");
            byte[] dark=Files.readAllBytes(record.toPath());
            check(record.setLastModified(946684800000L),"set timestamp for deduplication");
            long stamp = record.lastModified();
            check(DanpungTheme.publishAppearance(files, 1, 1) && record.lastModified()==stamp,
                    "identical record is not rewritten");
            Files.delete(record.toPath());
            check(DanpungTheme.publishAppearance(files, 1, 1) && record.isFile(),
                    "same appearance must repair a lost record");
            byte[] wrong=dark.clone();
            wrong[wrong.length-2]='1';
            Files.write(record.toPath(), wrong);
            check(DanpungTheme.publishAppearance(files, 1, 1) &&
                    java.util.Arrays.equals(dark, Files.readAllBytes(record.toPath())),
                    "same length, different appearance must be replaced");
            check(!DanpungTheme.publishAppearance(files,-1,1),"unknown sample cannot become night");
            check(!DanpungTheme.publishAppearance(files,1,-1),"unknown setting cannot be saved");
        } finally {
            DanpungTheme.clearAppearance(files);
        }
        System.out.println("Appearance publisher: legacy, automatic, center and stale calls checked");
    }
}
