// SPDX-License-Identifier: GPL-3.0-or-later

// Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI).
package kr.danpung.cpc;

/**
 * CarPlay appearance policy (cp_appearance): auto follows the car's day/night, light and dark pin it. Pure Java, no
 * Android types, so DiPO, the theme worker and host tests share one mapping. The Rust receiver
 * accepts the policy-tagged record and both previous record formats.
 * <p>
 * On registered projection builds the automatic selection follows the vehicle. A manual choice or test phase also
 * requests that appearance on the center UI. The main map follows the OEM night signal.
 */
public final class CpAppearance {
    /** persist.danpung.cp.appearance: "auto" (default), "light" or "dark". */
    public static final String PROP = "persist.danpung.cp.appearance";
    /** Bench override of the native appearanceSetting only: "" (none) or "0", "1", "2". */
    public static final String OVERRIDE_PROP = "sys.danpung.cpappear.set";
    /** Diagnostics: v1;policy;carNight;eff;setting;pushes (digits, v, ';' and '-' only). */
    public static final String DIAG_PROP = "sys.danpung.cpappear";
    /**
     * Private, volatile comparison profile for a stationary bench test. "d", "r", "m0", "m2", "da" and "signal" select
     * the legacy comparisons. Unset or unknown selects the vehicle default.
     * The value is read once per CarPlay session; choose it before connecting.
     */
    public static final String MAP_DIAG_PROP = "sys.danpung.cpmap.diag";
    /** DCP2 byte 6 bits 4..6 codes for MAP_DIAG_PROP. */
    public static final int MAP_DIAG_D = 0, MAP_DIAG_R = 1, MAP_DIAG_M0 = 2, MAP_DIAG_M2 = 3, MAP_DIAG_DA = 4;
    public static final int MAP_DIAG_SIGNAL = 5;
    public static final int MAP_DIAG_CENTER = 6;

    public static final int POLICY_AUTO = 0, POLICY_LIGHT = 1, POLICY_DARK = 2;
    /** LIVI appearanceSetting, as hooks.c APPEARANCE_AUTOMATIC, APPEARANCE_USER, APPEARANCE_ALWAYS. */
    public static final int SETTING_AUTO = 0, SETTING_USER = 1, SETTING_ALWAYS = 2;
    /** Format number retained for callers of the four-field formatRow method. */
    public static final int RECORD_VERSION = 2;

    /** Keep mode and profile in one snapshot for the DiPO callback and the theme worker. */
    private static volatile int session;
    private static volatile java.lang.reflect.Method projectionNight, projectionEnabled, projectionTest;

    private CpAppearance() { }

    /** CarPlayPolicy records the S0/S1/S2 mode it sends, so every producer resolves the same wire setting. */
    static void sessionMode(int mode) {
        sessionMode(mode, MAP_DIAG_D);
    }

    static void sessionMode(int mode, int profile) {
        session = (profile << 4) | (mode == 1 || mode == 2 ? mode : 0);
    }

    public static boolean signalOnly() {
        return (session >>> 4) == MAP_DIAG_SIGNAL;
    }

    static boolean usesNightSignal(int profile) {
        return profile == MAP_DIAG_SIGNAL || profile == MAP_DIAG_CENTER;
    }

    /** Neither shared day/night profile advertises a center DDP plugin or needs its active pump. */
    public static boolean usesNightSignal() {
        return usesNightSignal(session >>> 4);
    }

    static int phasePolicy(int profile, int phase) {
        if (profile != MAP_DIAG_CENTER) return POLICY_AUTO;
        return phase == 0 ? POLICY_LIGHT : POLICY_DARK;
    }

    /** Validate an already resolved sample without querying vehicle services under the file lock. */
    static int recordPolicy(int night, int setting, String policyRaw, String overrideRaw) {
        int current = session;
        int profile = current >>> 4;
        int phase = testNight(usesNightSignal(profile));
        if (phase >= 0 && phase != night) return -1;
        int policy = phase >= 0 ? phasePolicy(profile, phase) : policyOf(policyRaw);
        if (effectiveNight(night, policy) != night || wireSetting(policy, overrideRaw, current) != setting) return -1;
        return policy;
    }

    /** The shared elapsed-time phase is independent of the OEM bit and the saved light/dark policy. */
    static int testNight(boolean signal) {
        if (!signal) return -1;
        try {
            java.lang.reflect.Method m = projectionTest;
            if (m == null) {
                m = Class.forName("kr.danpung.DanpungProjectionNight").getMethod("testNight");
                projectionTest = m;
            }
            Object value = m.invoke(null);
            if (Integer.valueOf(0).equals(value)) return 0;
            if (Integer.valueOf(1).equals(value)) return 1;
        } catch (Throwable unavailable) { }
        return -1;
    }

    /** Current CarPlayPolicy session mode (0 S0, 1 S1, 2 S2). */
    public static int currentSessionMode() {
        return session & 3;
    }

    /** True when auto follows the car through UpdateUIAppearance: a climate session (S1/S2) is current. */
    public static boolean managesAuto(int mode) {
        if (mode == 1 || mode == 2) return true;
        return false;
    }

    /** The owner also needs a first setNightMode push and subsequent corrections in signal-only S0. */
    public static boolean managesAuto() {
        int current = session;
        return usesNightSignal(current >>> 4) || managesAuto(current & 3);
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
        return wireSetting(policy, overrideRaw, session);
    }

    private static int wireSetting(int policy, String overrideRaw, int current) {
        // Profile 6 follows the same USER setting. Main map transitions use OEM setNightMode.
        return settingForPolicy(policy, overrideRaw, current & 3);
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

    /** Shared DCP2 and owner diagnostic mapping. A legacy bench wire override explicitly selects that path. */
    public static int mapDiagCode(String raw, int benchCode) {
        String value = raw == null ? "" : raw.trim();
        if ("r".equals(value)) return MAP_DIAG_R;
        if ("m0".equals(value)) return MAP_DIAG_M0;
        if ("m2".equals(value)) return MAP_DIAG_M2;
        if ("da".equals(value)) return MAP_DIAG_DA;
        if ("d".equals(value) || benchCode != 0) return MAP_DIAG_D;
        try {
            java.lang.reflect.Method m = projectionEnabled;
            if (m == null) {
                m = Class.forName("kr.danpung.DanpungProjectionNight").getMethod("enabled");
                projectionEnabled = m;
            }
            if (Boolean.TRUE.equals(m.invoke(null))) return "signal".equals(value) ? MAP_DIAG_SIGNAL : MAP_DIAG_CENTER;
        } catch (Throwable unavailable) { }
        return MAP_DIAG_D;
    }

    public static int mapDiagCode(String raw) {
        return mapDiagCode(raw, 0);
    }

    /** Reflective entry point for the projection owner, compiled separately from the climate module. */
    public static int mapDiagProfile(String raw, String overrideRaw) {
        return mapDiagCode(raw, benchOverrideCode(overrideRaw));
    }

    /** light 0, dark 1, auto the car's value (-1 unknown, 0 day, 1 night); an unknown policy behaves as auto. */
    public static int effectiveNight(int carNight, int policy) {
        if (policy == POLICY_LIGHT) return 0;
        if (policy == POLICY_DARK) return 1;
        if (carNight == 0 || carNight == 1) return carNight;
        return -1;
    }

    /** The shared helper belongs to the later lanes DEX stage. Host-only and older
     * installations retain the OEM bit when the helper or its input is unavailable. */
    static int autoNight(int raw, int policy, int mode) {
        return autoNight(raw, policy, mode, usesNightSignal());
    }

    static int autoNight(int raw, int policy, int mode, boolean signal) {
        if (policy != POLICY_AUTO || (!signal && !managesAuto(mode)) || raw < -1 || raw > 1) return raw;
        try {
            java.lang.reflect.Method m = projectionNight;
            if (m == null) {
                m = Class.forName("kr.danpung.DanpungProjectionNight").getMethod("forCp", Integer.TYPE);
                projectionNight = m;
            }
            Object result = m.invoke(null, Integer.valueOf(raw));
            if (Integer.valueOf(0).equals(result)) return 0;
            if (Integer.valueOf(1).equals(result)) return 1;
        } catch (Throwable unavailable) { }
        return raw;
    }

    /**
     * One snapshot for the DiPO owner and worker: {wire policy, effective night, setting, test phase}.
     * The test leaves the saved policy and last genuine OEM value intact. Each center phase carries
     * its own policy tag so a stale automatic file cannot override a new phase at session start.
     */
    public static int[] resolve(int carNight, String policyRaw, String overrideRaw) {
        int policy = policyOf(policyRaw);
        int current = session;
        int profile = current >>> 4;
        boolean signal = usesNightSignal(profile);
        int test = testNight(signal);
        if (test >= 0) {
            policy = phasePolicy(profile, test);
            return new int[] { policy, test, wireSetting(policy, overrideRaw, current), test };
        }
        int source = autoNight(carNight, policy, current & 3, signal);
        return new int[] { policy, effectiveNight(source, policy), wireSetting(policy, overrideRaw, current), -1 };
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
