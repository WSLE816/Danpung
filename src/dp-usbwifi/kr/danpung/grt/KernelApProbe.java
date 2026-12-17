package kr.danpung.grt;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;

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
    static int integer(byte[] frame, int offset) {
        return ((frame[offset] & 255) << 24) | ((frame[offset + 1] & 255) << 16)
                | ((frame[offset + 2] & 255) << 8) | (frame[offset + 3] & 255);
    }
    public static Evidence decode(byte[] frame, int expectedIndex) throws IOException {
        if (frame == null || frame.length != 64 || expectedIndex <= 0
                || frame[0] != 'L' || frame[1] != 'N' || frame[2] != 'A' || frame[3] != 'P'
                || frame[4] != 1 || frame[5] < 0 || frame[5] > INVALID || frame[6] != 0 || frame[7] != 64)
            throw new IOException("invalid kernel AP frame");
        int state = frame[5];
        if (state != OK) {
            for (int i = 8; i < 64; i++) if (frame[i] != 0) throw new IOException("invalid failure frame");
            return failure(state);
        }
        int index = integer(frame, 8), type = integer(frame, 12), freq = integer(frame, 16), count = frame[20] & 255;
        if (index != expectedIndex || type != 3 || freq <= 0 || freq > 100000 || count < 1 || count > 32 || frame[21] != 0)
            throw new IOException("invalid live AP evidence");
        for (int i = 28 + count; i < 64; i++) if (frame[i] != 0) throw new IOException("nonzero frame padding");
        String ssid = Charset.forName("UTF-8").newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(frame, 28, count)).toString();
        if (!ProviderCore.clean(ssid)) throw new IOException("invalid live SSID");
        StringBuilder mac = new StringBuilder();
        String hex = "0123456789abcdef";
        for (int i = 22; i < 28; i++) {
            if (i != 22) mac.append(':');
            mac.append(hex.charAt((frame[i] & 255) >>> 4)); mac.append(hex.charAt(frame[i] & 15));
        }
        if (!ProviderCore.mac(mac.toString())) throw new IOException("invalid live address");
        return new Evidence(OK, index, type, freq, ssid, mac.toString());
    }

    static String helperPath() {
        String prop = System.getProperty("danpung.grt.native.helper");
        if (prop != null) return prop;
        String env = System.getenv("DANPUNG_GRT_NATIVE_HELPER");
        return env != null ? env : NemesisApps.HELPER;
    }

    /** One outstanding worker maximum, including a native process that fails to terminate. */
    public static synchronized Evidence query(int ifindex) {
        if (ifindex <= 0 || (active != null && active.isAlive())) return failure(NOT_READY);
        try {
            String path = helperPath();
            if (path == null || path.isEmpty()) return failure(UNSUPPORTED);
            File helper = NemesisApps.HELPER.equals(path) ? NemesisApps.helper() : new File(path);
            if (helper == null) return failure(UNSUPPORTED);
            File parent = helper.getParentFile();
            if (!helper.isAbsolute() || !helper.isFile() || !helper.canExecute()
                    || !helper.getAbsolutePath().equals(helper.getCanonicalPath())
                    || !"DCore".equals(helper.getName()) || parent == null
                    || !("bin".equals(parent.getName()) || "grt-runtime".equals(parent.getName())))
                return failure(UNSUPPORTED);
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
