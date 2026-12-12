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
            CpAppearance.sessionMode(0);
            android.os.SystemProperties.set(CpAppearance.PROP, "dark");
            android.os.SystemProperties.set(CpAppearance.OVERRIDE_PROP, "");
            check(!DanpungTheme.publishAppearance(files, 0, 1), "drop delayed light call after selecting dark");
            check(!DanpungTheme.publishAppearance(files, 1, 2), "drop delayed bench call after clearing override");
        } finally {
            DanpungTheme.clearAppearance(files);
        }
        System.out.println("Appearance publisher: 12 tagged records, 6 auto session records and 5 stale calls checked");
    }
}
