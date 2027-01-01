package kr.danpung.grt;

import java.io.File;

/** Host regression checks for SystemProbe 3-class + external USB AP detection (#14). */
public final class SystemProbeExternalTest {
    private static int checks;

    /** 합성 하드웨어 표본만 제공한다. 순정 위임과 외부 AP 대기는 제품의 분류기가 결정한다. */
    public enum Radio implements ProviderCore.Probe {
        BUILTIN(SystemProbe.WLAN0_BUILTIN, null),
        STOCK_USB(SystemProbe.WLAN0_USB, null),
        GRT(SystemProbe.WLAN0_NONE, "rtwlan0"),
        SOFT_AP(SystemProbe.WLAN0_USB, "wlan0");

        private final int wlan0;
        public final String external;

        Radio(int wlan0, String external) {
            this.wlan0 = wlan0;
            this.external = external;
        }
        public int builtin() {
            return classify(wlan0, this != BUILTIN,
                    this == SOFT_AP, this == GRT, Boolean.FALSE, "NONE", "1");
        }
        public ProviderCore.Sample ap() {
            if (external == null) throw new AssertionError("stock AP probed");
            return new ProviderCore.Sample(new ProviderCore.Candidate(external, "TestAP", "synthetic-only-key",
                    "02:11:22:33:44:55", "192.168.43.1", 24, this == GRT ? 5220 : 2437,
                    this == GRT ? 44 : 6, "1:1/2:2/3:3/5"));
        }
    }

    private static int classify(int kind, boolean usb, boolean host, boolean daemon,
                                Boolean supported, String module, String boot) {
        int step=SystemProbe.initial(kind,supported,module,boot);
        for(int n=0; n<3 && step>=SystemProbe.USB; n++) {
            switch(step) {
                case SystemProbe.USB: step=SystemProbe.observe(step,usb); break;
                case SystemProbe.HOST_USB:
                case SystemProbe.HOST: step=SystemProbe.observe(step,host); break;
                case SystemProbe.DAEMON: step=SystemProbe.observe(step,daemon); break;
                default: throw new AssertionError("unexpected system read " + step);
            }
        }
        if (step>=SystemProbe.USB) throw new AssertionError("non-terminal system probe");
        return step;
    }

    private static void check(String name, boolean pass) {
        checks++;
        if (!pass) throw new AssertionError(name);
    }

    public static void main(String[] args) {
        projectionWatch();
        // Class 1 built-in Wi-Fi always returns BUILTIN_YES with zero delay, even if external signals exist.
        check("class1-non-usb-wlan0",
                classify(
                        SystemProbe.WLAN0_BUILTIN, true, true, true, Boolean.FALSE, "NONE", "1") == ProviderCore.BUILTIN_YES);
        check("class1-supported-true",
                classify(
                        SystemProbe.WLAN0_NONE, true, true, true, Boolean.TRUE, "NONE", "1") == ProviderCore.BUILTIN_YES);
        check("class1-wifi-module",
                classify(
                        SystemProbe.WLAN0_NONE, true, true, true, Boolean.FALSE, "WIFI_BCM", "1") == ProviderCore.BUILTIN_YES);

        // Class 2 stock-managed USB wlan0 (no active external hostapd) returns BUILTIN_YES with zero delay.
        check("class2-stock-usb-wlan0",
                classify(
                        SystemProbe.WLAN0_USB, true, false, true, Boolean.FALSE, "NONE", "1") == ProviderCore.BUILTIN_YES);

        // Class 3 GRT on rtwlan0 (supported USB wireless + active GRT daemon, no external hostapd yet) -> BUILTIN_NO_EXTERNAL.
        check("class3-grt-rtwlan0-external-hold",
                classify(
                        SystemProbe.WLAN0_NONE, true, false, true, Boolean.FALSE, "NONE", "1") == ProviderCore.BUILTIN_NO_EXTERNAL);

        // Class 3 standalone external hostapd (no GRT daemon / no hotspot prop!) on ap0 or usb wlan0 -> BUILTIN_NO_EXTERNAL.
        check("class3-standalone-hostapd-ap0-external-hold",
                classify(
                        SystemProbe.WLAN0_NONE, true, true, false, Boolean.FALSE, "NONE", "1") == ProviderCore.BUILTIN_NO_EXTERNAL);
        check("class3-standalone-hostapd-usb-wlan0-external-hold",
                classify(
                        SystemProbe.WLAN0_USB, true, true, false, Boolean.FALSE, "NONE", "1") == ProviderCore.BUILTIN_NO_EXTERNAL);

        // No active external management (e.g. stale hotspot prop without running daemon) -> plain BUILTIN_NO (0 hold).
        check("no-active-external-manager-no-hold",
                classify(
                        SystemProbe.WLAN0_NONE, true, false, false, Boolean.FALSE, "NONE", "1") == ProviderCore.BUILTIN_NO);

        // No supported USB wireless sysfs interface (unplugged dongle) -> plain BUILTIN_NO (0 hold).
        check("no-usb-wireless-sysfs-no-hold",
                classify(
                        SystemProbe.WLAN0_NONE, false, true, true, Boolean.FALSE, "NONE", "1") == ProviderCore.BUILTIN_NO);

        // Boot incomplete -> BUILTIN_UNCERTAIN (0 hold).
        check("boot-incomplete-uncertain",
                classify(
                        SystemProbe.WLAN0_NONE, true, true, true, Boolean.FALSE, "NONE", "0") == ProviderCore.BUILTIN_UNCERTAIN);

        // Non-existent dirs return false safely.
        check("missing-sysfs-dir-false", !SystemProbe.hasSupportedUsbWireless(new File("/nonexistent-danpung-sysfs")));
        check("missing-grt-prop-false", !SystemProbe.hasActiveGrtDaemon(new File("/proc"), new File("/tmp"), "0"));

        System.out.println("SystemProbeExternalTest " + checks + "/" + checks);
    }

    private static void projectionWatch() {
        for (int state : new int[] {10, 11, 12, 13, 14}) for (int mode : new int[] {-1, 0, 1, 2, 3}) {
            check("only-live-connectivity-ap", SystemProbe.connectivityMode(state, mode)
                    == (state == 13 && mode == 2));
        }
        check("reject-binder-anomalies", !SystemProbe.connectivityMode(null, 2)
                && !SystemProbe.connectivityMode("13", 2) && !SystemProbe.connectivityMode(13, true));
        for (int status = 0; status <= ProviderCore.STOPPING; status++) {
            ProviderCore.Candidate ap = status == ProviderCore.READY ? Radio.GRT.ap().candidate : null;
            ProviderCore.Snapshot s = new ProviderCore.Snapshot(status, 1, 1, 5010, 8010, ap);
            ProjectionWatch.Pulse p = ProjectionWatch.Pulse.from(s, false);
            byte[] frame = p.frame(5500, 123);
            check("pulse-format", frame.length == 32 && frame[0] == 'D' && frame[1] == 'P'
                    && frame[2] == 'W' && frame[3] == '1' && frame[6] == 0 && frame[7] == 0
                    && java.nio.ByteBuffer.wrap(frame).getLong(8) == 5010);
            boolean external = status == ProviderCore.READY;
            boolean stock = status == ProviderCore.BUILTIN_PRESENT;
            check("active-roles-only", (frame[4] == 1) == stock && (frame[4] == 2) == external);
            check("absence-needs-confirmation", (frame[4] == 3) == (status == ProviderCore.EXTERNAL_ABSENT));
            String iface = external ? "rtwlan0" : stock ? "wlan0" : "";
            check("no-credentials", frame[5] == iface.length() && new String(frame,16,12).trim().equals(iface));
            for (int j = 16 + frame[5]; j < 28; j++) check("zero-padded", frame[j] == 0);
            check("verified-ifindex", java.nio.ByteBuffer.wrap(frame).getInt(28) == (stock ? 123 : external ? 5 : 0));
            check("expired-and-rolled-back", p.frame(8010, 123)[4] == 0 && p.frame(5009, 123)[4] == 0);
            check("stop-wins", ProjectionWatch.Pulse.from(s, true).frame(5500,123)[4] == 7);
            if (stock) check("no-stock-exception-for-sta", p.frame(5599,0)[4] == 5);
        }
        check("reject-non-wifi", new ProjectionWatch.Pulse(2,5000,"eth0").frame(5010,123)[4] == 6);
    }
}
