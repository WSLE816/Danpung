// SPDX-License-Identifier: GPL-3.0-or-later

// Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI).
package kr.danpung.cpc;

/**
 * CarPlay appearance policy (cp_appearance): auto follows the car's day/night, light and dark pin it. Pure Java, no
 * Android types, so DiPO, the theme worker and host tests share one mapping. The Rust receiver
 * accepts the policy-tagged record and both previous record formats.
 * <p>
 * 0.9.7-r6: every policy (auto/light/dark) and session mode (S0/S1/S2) defaults to SETTING_USER (1) unless an explicit
 * bench override ("0", "1", "2") is set. Keeping USER (1) preserves the iOS CarPlay Appearance settings menu and
 * prevents S2 uiSync from locking dark mode after cmd=19 pref=2 while day/night mode still tracks effectiveNight.
 */
public final class CpAppearance {
    /** persist.danpung.cp.appearance: "auto" (default), "light" or "dark". */
    public static final String PROP = "persist.danpung.cp.appearance";
    /** Bench override of the native appearanceSetting only: "" (none) or "0", "1", "2". */
    public static final String OVERRIDE_PROP = "sys.danpung.cpappear.set";
    /** Diagnostics: v1;policy;carNight;eff;setting;pushes (digits, v, ';' and '-' only). */
    public static final String DIAG_PROP = "sys.danpung.cpappear";

    public static final int POLICY_AUTO = 0, POLICY_LIGHT = 1, POLICY_DARK = 2;
    /** LIVI appearanceSetting, as hooks.c APPEARANCE_AUTOMATIC, APPEARANCE_USER, APPEARANCE_ALWAYS. */
    public static final int SETTING_AUTO = 0, SETTING_USER = 1, SETTING_ALWAYS = 2;
    /** Format number retained for callers of the four-field formatRow method. */
    public static final int RECORD_VERSION = 2;

    /** The CarPlayPolicy mode last sent to libDCarPlay.so: 0 S0 (also unbound), 1 S1, 2 S2. */
    private static volatile int sessionMode;

    private CpAppearance() { }

    /** CarPlayPolicy records the S0/S1/S2 mode it sends, so every producer resolves the same wire setting. */
    static void sessionMode(int mode) {
        sessionMode = mode == 1 || mode == 2 ? mode : 0;
    }

    /** Current CarPlayPolicy session mode (0 S0, 1 S1, 2 S2). */
    public static int currentSessionMode() {
        return sessionMode;
    }

    /** True when auto follows the car through UpdateUIAppearance: a climate session (S1/S2) is current. */
    public static boolean managesAuto(int mode) {
        if (mode == 1 || mode == 2) return true;
        return false;
    }

    /** Convenience overload for reflective callers (DanpungProjectionOwner) checking the current session mode. */
    public static boolean managesAuto() {
        return managesAuto(sessionMode);
    }

    /** "light" and "dark" pin the appearance; anything else (unset, unknown) is auto. */
    public static int policyOf(String raw) {
        if (raw == null) return POLICY_AUTO;
        String value = raw.trim();
        if ("light".equals(value)) return POLICY_LIGHT;
        if ("dark".equals(value)) return POLICY_DARK;
        return POLICY_AUTO;
    }

    /** The wire setting for the current CarPlayPolicy session mode. */
    public static int settingForPolicy(int policy, String overrideRaw) {
        return settingForPolicy(policy, overrideRaw, sessionMode);
    }

    /**
     * 0.9.7-r6: all policies (auto, light, dark) and session modes (S0, S1, S2) default to SETTING_USER (1)
     * so iOS keeps the CarPlay Appearance menu accessible and S2 avoids uiSync dark-lock. Only an explicit
     * bench override ("0", "1", "2") selects another wire setting.
     */
    public static int settingForPolicy(int policy, String overrideRaw, int mode) {
        if ("0".equals(overrideRaw)) return SETTING_AUTO;
        if ("1".equals(overrideRaw)) return SETTING_USER;
        if ("2".equals(overrideRaw)) return SETTING_ALWAYS;
        return SETTING_USER;
    }

    /** DCP2 byte-6 bench wire override code: 0 none, 1 override 0 (AUTO), 2 override 1 (USER), 3 override 2 (ALWAYS). */
    public static int benchOverrideCode(String overrideRaw) {
        if ("0".equals(overrideRaw)) return 1;
        if ("1".equals(overrideRaw)) return 2;
        if ("2".equals(overrideRaw)) return 3;
        return 0;
    }

    /** light 0, dark 1, auto the car's value (-1 unknown, 0 day, 1 night); an unknown policy behaves as auto. */
    public static int effectiveNight(int carNight, int policy) {
        if (policy == POLICY_LIGHT) return 0;
        if (policy == POLICY_DARK) return 1;
        if (carNight == 0 || carNight == 1) return carNight;
        return -1;
    }

    /**
     * One call for the DiPO owner, which reaches this class by name: {policy, effective night, setting} for the car's
     * raw night value and the two property texts.
     */
    public static int[] resolve(int carNight, String policyRaw, String overrideRaw) {
        int policy = policyOf(policyRaw);
        return new int[] { policy, effectiveNight(carNight, policy), settingForPolicy(policy, overrideRaw) };
    }

    /** The appearance record hooks.c reads: "2 pid mode setting\n". */
    public static String formatRow(int pid, int mode, int setting) {
        return RECORD_VERSION + " " + pid + " " + mode + " " + setting + "\n";
    }

    /** Bind a published setting to the policy that selected it for the current session. */
    public static String policyRow(int pid, int policy, int mode, int setting) {
        return "3 " + pid + " " + mode + " " + setting + " " + policy + "\n";
    }

    /** The DIAG_PROP value; every argument is a small integer, so the text holds only digits, 'v', ';' and '-'. */
    public static String diag(int policy, int carNight, int eff, int setting, int pushes) {
        return "v1;" + policy + ";" + carNight + ";" + eff + ";" + setting + ";" + (pushes < 0 ? 0 : pushes > 9999 ? 9999 : pushes);
    }
}
