// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.grt;

import android.os.SystemClock;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;

/**
 * Transfer only the confirmed role, interface and time to DCore over a private pipe.
 * Neither a blocked binder nor the child process can stall the AP lease poller.
 */
final class ProjectionWatch implements Runnable {
    static final int WAIT = 0, STOCK = 1, USB = 2, ABSENT = 3, CLIENT = 4,
            IDLE = 5, INVALID = 6, PARK = 7;
    private final Thread worker = new Thread(this, "danpung-ap-watch");
    private Pulse pending;
    private boolean finished;

    static final class Pulse {
        final int role;
        final long issued;
        final String iface;
        final int ifindex;

        Pulse(int role, long issued, String iface) {
            this(role, issued, iface, 0);
        }

        private Pulse(int role, long issued, String iface, int ifindex) {
            this.role = role;
            this.issued = issued;
            this.iface = iface;
            this.ifindex = ifindex;
        }

        static Pulse from(ProviderCore.Snapshot s, boolean parked) {
            if (parked || s.status == ProviderCore.STOPPING) return new Pulse(PARK, s.issued, "");
            switch (s.status) {
            case ProviderCore.BUILTIN_PRESENT: return new Pulse(STOCK, s.issued, "wlan0");
            case ProviderCore.READY:
                if (s.candidate != null && ProviderCore.validWirelessIface(s.candidate.iface)) {
                    // Both validated hostapd paths bind the last identity component
                    // to the interface index sampled before and after the lease.
                    String identity = s.candidate.identity;
                    int slash = identity == null ? -1 : identity.lastIndexOf('/');
                    if (slash > 0 && identity.substring(slash + 1).matches("[1-9][0-9]{0,8}"))
                        return new Pulse(USB, s.issued, s.candidate.iface,
                                Integer.parseInt(identity.substring(slash + 1)));
                }
                break;
            case ProviderCore.EXTERNAL_ABSENT: return new Pulse(ABSENT, s.issued, "");
            case ProviderCore.STA_MODE: return new Pulse(CLIENT, s.issued, "");
            case ProviderCore.EXTERNAL_STOPPED: return new Pulse(IDLE, s.issued, "");
            case ProviderCore.INVALID_SOURCE:
            case ProviderCore.UNSUPPORTED: return new Pulse(INVALID, s.issued, "");
            default: break;
            }
            return new Pulse(WAIT, s.issued, "");
        }

        // DPW1, role, length, reserved zero, elapsedRealtime, padded ASCII, interface index.
        byte[] frame(long now, int stockIndex) {
            int actual = role;
            if (issued < 0 || now < issued || now - issued >= ProviderCore.LEASE_MS)
                actual = WAIT;
            else if (role == STOCK && stockIndex <= 0)
                actual = IDLE;
            if ((actual == STOCK && !"wlan0".equals(iface))
                    || (actual == USB && (ifindex <= 0 || !ProviderCore.validWirelessIface(iface)))) actual = INVALID;
            int n = actual == STOCK || actual == USB ? iface.length() : 0;
            ByteBuffer out = ByteBuffer.allocate(32);
            out.putInt(0x44505731).put((byte)actual).put((byte)n).putShort((short)0).putLong(issued);
            for (int i = 0; i < n; i++) out.put((byte)iface.charAt(i));
            if (n > 0) out.putInt(28, actual == STOCK ? stockIndex : ifindex);
            return out.array();
        }
    }

    void start() {
        worker.setDaemon(true);
        worker.start();
    }

    synchronized void offer(ProviderCore.Snapshot s, boolean parked) {
        if (finished) return;
        pending = Pulse.from(s, parked);
        notifyAll();
    }

    synchronized void stop() {
        finished = true;
        pending = null;
        notifyAll();
        worker.interrupt();
    }

    private synchronized Pulse take() throws InterruptedException {
        while (!finished && pending == null) wait();
        Pulse result = pending;
        pending = null;
        return result;
    }

    private synchronized boolean superseded() { return finished || pending != null; }

    public void run() {
        if (!NemesisApps.HELPER.equals(System.getenv("DANPUNG_GRT_NATIVE_HELPER"))) return;
        SystemProbe probe = new SystemProbe();
        OutputStream pipe = null;
        long retry = 0;
        try {
            while (true) {
                Pulse p = take();
                if (p == null) return;
                try {
                    if (p.role == PARK) {
                        // EOF also releases both families if a client or the VM dies.
                        if (pipe != null) pipe.close();
                        pipe = null;
                        continue;
                    }
                    int stockIndex = p.role == STOCK ? probe.stockProjectionIndex() : 0;
                    if (superseded()) continue;
                    long now = SystemClock.elapsedRealtime();
                    if (pipe == null) {
                        if (now < retry) continue;
                        File file = NemesisApps.helper();
                        if (file == null) continue;
                        Process child = new ProcessBuilder(file.getPath(), "usbwifi", "watch").redirectErrorStream(true).start();
                        pipe = child.getOutputStream();
                        // There is no response channel. Release the read ends even on rapid park/resume.
                        child.getInputStream().close();
                        child.getErrorStream().close();
                    }
                    pipe.write(p.frame(now, stockIndex));
                    pipe.flush();
                } catch (Exception unavailable) {
                    if (pipe != null) try { pipe.close(); } catch (IOException ignored) { }
                    pipe = null;
                    retry = SystemClock.elapsedRealtime() + 3000;
                }
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } finally {
            if (pipe != null) try { pipe.close(); } catch (IOException ignored) { }
        }
    }
}
