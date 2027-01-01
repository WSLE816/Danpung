package kr.danpung.grt;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import kr.danpung.usbexisting.WirelessPolicy;

/** Owned read-only nl80211 helper boundary. Binary output stays in memory and is never logged. */
public final class KernelApProbe {
    public static final int OK = 0, UNSUPPORTED = 1, NOT_READY = 2, INVALID = 3;
    public static final class Evidence {
        public final int status, ifindex, iftype, frequency;
        public final String ssid, bssid;
        Evidence(int status, int ifindex, int iftype, int frequency, String ssid, String bssid) {
            this.status = status; this.ifindex = ifindex; this.iftype = iftype;
            this.frequency = frequency; this.ssid = ssid; this.bssid = bssid;
        }
    }
    private static Task active;
    private KernelApProbe() { }
    private static Evidence failure(int status) { return new Evidence(status, 0, 0, 0, null, null); }
    public static Evidence decode(byte[] frame, int expectedIndex) throws IOException {
        byte[] result = WirelessPolicy.packet(411, expectedIndex, 0, 0, frame);
        if (result == null) throw new IOException("invalid kernel AP frame");
        ByteBuffer fields = ByteBuffer.wrap(result);
        int status = fields.getInt();
        if (status != OK) return failure(status);
        return new Evidence(OK, expectedIndex, 3, fields.getInt(),
                WirelessPolicy.field(fields), WirelessPolicy.field(fields));
    }

    static String helperPath() {
        String prop = System.getProperty("danpung.grt.native.helper");
        if (prop != null) return prop;
        String env = System.getenv("DANPUNG_GRT_NATIVE_HELPER");
        return env != null ? env : NemesisApps.HELPER;
    }

    /** One outstanding worker maximum, including a native process that fails to terminate. */
    public static synchronized Evidence query(int ifindex) {
        if(WirelessPolicy.decide(418,ifindex,active!=null&&active.isAlive()?1:0,0,0,0,0)!=1)return failure(NOT_READY);
        try {
            String path = helperPath();
            if (path == null || path.isEmpty()) return failure(UNSUPPORTED);
            File helper = NemesisApps.HELPER.equals(path) ? NemesisApps.helper() : new File(path);
            if (helper == null) return failure(UNSUPPORTED);
            File parent = helper.getParentFile();
            int flags=WirelessPolicy.bits(helper.isAbsolute(),helper.isFile(),helper.canExecute(),
                    helper.getAbsolutePath().equals(helper.getCanonicalPath()),"DCore".equals(helper.getName()));
            if (!ProviderCore.query(429,flags,0,0,parent==null?null:parent.getName())) return failure(UNSUPPORTED);
            Task task = new Task(helper.getAbsolutePath(), ifindex); active = task;
            task.setDaemon(true); task.start(); task.join(1000);
            if (task.isAlive()) { task.cancel(); return failure(NOT_READY); }
            return task.frame == null ? failure(NOT_READY) : decode(task.frame, ifindex);
        } catch (Throwable ignored) { if (active != null) active.cancel(); return failure(INVALID); }
    }
    private static final class Task extends Thread {
        final String path; final int index;
        volatile Process process; volatile boolean cancelled; byte[] frame;
        Task(String path, int index) { super("danpung-ap-query"); this.path = path; this.index = index; }
        void cancel() { cancelled = true; Process p = process; if (p != null) p.destroy(); }
        public void run() {
            Process p = null;
            try {
                p = new ProcessBuilder(path, "netlink-ap", Integer.toString(index)).redirectErrorStream(true).start();
                process = p;
                if (cancelled) { p.destroy(); return; }
                InputStream in = p.getInputStream(); byte[] bytes = new byte[65]; int size = 0;
                for (int n; size < bytes.length && (n = in.read(bytes, size, bytes.length - size)) != -1;) size += n;
                if (size == 64 && p.waitFor() == 0 && !cancelled) {
                    byte[] result = new byte[64]; System.arraycopy(bytes, 0, result, 0, 64); frame = result;
                }
            } catch (Throwable ignored) { }
            finally {
                if (p != null) {
                    p.destroy();
                    try { p.getInputStream().close(); } catch (IOException ignored) { }
                    try { p.getOutputStream().close(); } catch (IOException ignored) { }
                    try { p.getErrorStream().close(); } catch (IOException ignored) { }
                }
            }
        }
    }
}
