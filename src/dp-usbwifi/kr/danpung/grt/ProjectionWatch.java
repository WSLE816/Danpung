// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.grt;

import kr.danpung.usbexisting.WirelessPolicy;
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
            ProviderCore.Candidate c = s.candidate;
            ByteBuffer row = WirelessPolicy.fields(418, s.status, parked ? 1 : 0, 0,
                    c == null ? null : c.iface, c == null ? null : c.identity);
            if (row == null) throw new IllegalStateException("AP observer");
            int role = row.getInt(), index = row.getInt();
            return new Pulse(role, s.issued, WirelessPolicy.field(row), index);
        }

        byte[] frame(long now, int stockIndex) {
            ByteBuffer reply = WirelessPolicy.fields(419,role,ifindex,stockIndex,iface,
                    Long.toString(issued), Long.toString(now));
            if (reply == null) throw new IllegalStateException("AP pulse");
            return reply.array();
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
        long failedAt = -1;
        try {
            while (true) {
                Pulse p = take();
                if (p == null) return;
                try {
                    int stockIndex = p.role == STOCK ? probe.stockProjectionIndex() : 0;
                    int plan=WirelessPolicy.decide(417,p.role,superseded()?1:0,pipe==null?0:1,0,
                            SystemClock.elapsedRealtime(),failedAt);
                    if(plan<=0)continue;
                    if(plan==3){
                        // EOF also releases both families if a client or the VM dies.
                        if (pipe != null) pipe.close();
                        pipe = null;
                        continue;
                    }
                    if (plan==1) {
                        File file = NemesisApps.helper();
                        if (file == null) continue;
                        Process child = new ProcessBuilder(file.getPath(), "usbwifi", "watch").redirectErrorStream(true).start();
                        pipe = child.getOutputStream();
                        // There is no response channel. Release the read ends even on rapid park/resume.
                        child.getInputStream().close();
                        child.getErrorStream().close();
                    }
                    // Process creation can block across another observation or park.
                    byte[] frame=p.frame(SystemClock.elapsedRealtime(),stockIndex);
                    if(superseded())continue;
                    pipe.write(frame);
                    pipe.flush();
                } catch (Exception unavailable) {
                    if (pipe != null) try { pipe.close(); } catch (IOException ignored) { }
                    pipe = null;
                    failedAt = SystemClock.elapsedRealtime();
                }
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } finally {
            if (pipe != null) try { pipe.close(); } catch (IOException ignored) { }
        }
    }
}
