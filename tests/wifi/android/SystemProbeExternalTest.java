package kr.danpung.grt;

import java.io.File;

/** Host regression checks for SystemProbe 3-class + external USB AP detection (#14). */
public final class SystemProbeExternalTest {
    private static int checks;

    private static void check(String name, boolean pass) {
        checks++;
        if (!pass) throw new AssertionError(name);
    }

    public static void main(String[] args) {
        // Class 1 built-in Wi-Fi always returns BUILTIN_YES with zero delay, even if external signals exist.
        check("class1-non-usb-wlan0",
                SystemProbe.resolveBuiltinClassWithExternal(
                        SystemProbe.WLAN0_BUILTIN, true, true, true, Boolean.FALSE, "NONE", "1") == ProviderCore.BUILTIN_YES);
        check("class1-supported-true",
                SystemProbe.resolveBuiltinClassWithExternal(
                        SystemProbe.WLAN0_NONE, true, true, true, Boolean.TRUE, "NONE", "1") == ProviderCore.BUILTIN_YES);
        check("class1-wifi-module",
                SystemProbe.resolveBuiltinClassWithExternal(
                        SystemProbe.WLAN0_NONE, true, true, true, Boolean.FALSE, "WIFI_BCM", "1") == ProviderCore.BUILTIN_YES);

        // Class 2 stock-managed USB wlan0 (no active external hostapd) returns BUILTIN_YES with zero delay.
        check("class2-stock-usb-wlan0",
                SystemProbe.resolveBuiltinClassWithExternal(
                        SystemProbe.WLAN0_USB, true, false, true, Boolean.FALSE, "NONE", "1") == ProviderCore.BUILTIN_YES);

        // Class 3 GRT on rtwlan0 (supported USB wireless + active GRT daemon, no external hostapd yet) -> BUILTIN_NO_EXTERNAL.
        check("class3-grt-rtwlan0-external-hold",
                SystemProbe.resolveBuiltinClassWithExternal(
                        SystemProbe.WLAN0_NONE, true, false, true, Boolean.FALSE, "NONE", "1") == ProviderCore.BUILTIN_NO_EXTERNAL);

        // Class 3 standalone external hostapd (no GRT daemon / no hotspot prop!) on ap0 or usb wlan0 -> BUILTIN_NO_EXTERNAL.
        check("class3-standalone-hostapd-ap0-external-hold",
                SystemProbe.resolveBuiltinClassWithExternal(
                        SystemProbe.WLAN0_NONE, true, true, false, Boolean.FALSE, "NONE", "1") == ProviderCore.BUILTIN_NO_EXTERNAL);
        check("class3-standalone-hostapd-usb-wlan0-external-hold",
                SystemProbe.resolveBuiltinClassWithExternal(
                        SystemProbe.WLAN0_USB, true, true, false, Boolean.FALSE, "NONE", "1") == ProviderCore.BUILTIN_NO_EXTERNAL);

        // No active external management (e.g. stale hotspot prop without running daemon) -> plain BUILTIN_NO (0 hold).
        check("no-active-external-manager-no-hold",
                SystemProbe.resolveBuiltinClassWithExternal(
                        SystemProbe.WLAN0_NONE, true, false, false, Boolean.FALSE, "NONE", "1") == ProviderCore.BUILTIN_NO);

        // No supported USB wireless sysfs interface (unplugged dongle) -> plain BUILTIN_NO (0 hold).
        check("no-usb-wireless-sysfs-no-hold",
                SystemProbe.resolveBuiltinClassWithExternal(
                        SystemProbe.WLAN0_NONE, false, true, true, Boolean.FALSE, "NONE", "1") == ProviderCore.BUILTIN_NO);

        // Boot incomplete -> BUILTIN_UNCERTAIN (0 hold).
        check("boot-incomplete-uncertain",
                SystemProbe.resolveBuiltinClassWithExternal(
                        SystemProbe.WLAN0_NONE, true, true, true, Boolean.FALSE, "NONE", "0") == ProviderCore.BUILTIN_UNCERTAIN);

        // Non-existent dirs return false safely.
        check("missing-sysfs-dir-false", !SystemProbe.hasSupportedUsbWireless(new File("/nonexistent-danpung-sysfs")));
        check("missing-grt-prop-false", !SystemProbe.hasActiveGrtDaemon(new File("/proc"), new File("/tmp"), "0"));

        System.out.println("SystemProbeExternalTest " + checks + "/" + checks);
    }
}
