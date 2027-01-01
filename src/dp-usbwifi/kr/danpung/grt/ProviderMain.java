package kr.danpung.grt;

import android.net.Credentials;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.SystemClock;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import kr.danpung.usbexisting.WirelessPolicy;
import java.nio.ByteBuffer;
import java.io.FileDescriptor;
import java.security.SecureRandom;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Root NEMESIS service. It only observes the external GRT package and serves authorized callers. */
public final class ProviderMain {
    private final ProviderCore core;
    private final Power power = new Power();
    private final ProjectionWatch watch = new ProjectionWatch();
    private final LocalServerSocket server;
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(1, 2, 10L, TimeUnit.SECONDS,
            new ArrayBlockingQueue<Runnable>(8));
    private volatile boolean running = true;
    private Thread poller;

    private ProviderMain() throws Exception {
        if (android.os.Process.myUid() != 0) throw new IllegalStateException("root service required");
        long epoch = new SecureRandom().nextLong() & Long.MAX_VALUE;
        if (epoch == 0) epoch = 1;
        core = new ProviderCore(new SystemProbe(), new ProviderCore.Clock() {
            public long now() { return SystemClock.elapsedRealtime(); }
        }, epoch);
        server = new LocalServerSocket(ProviderCore.SOCKET);
        SystemProbe.publish(core.snapshot().discovery());
    }

    private void run() throws Exception {
        Runtime.getRuntime().addShutdownHook(new Thread(new Runnable() {
            public void run() { stop(); }
        }, "danpung-grt-stop"));
        watch.start();
        poller = new Thread(new Runnable() {
            public void run() {
                int lastStatus = -1;
                ProviderCore.Snapshot last = null;
                while (running) {
                    ProviderCore.Snapshot snapshot = power.poll(core);
                    if (snapshot == last) { power.awaitPoll(); continue; }
                    if (!running) break;
                    if (!publish(snapshot)) {
                        // A persistent property service failure must not spin a busy poller.
                        if (running) power.awaitPoll();
                        continue;
                    }
                    last = snapshot;
                    if (snapshot.status != lastStatus) {
                        // Enumerated status only: never a path, config, address, SSID, PSK or exception message.
                        System.out.println("Danpung GRT provider: " + ProviderCore.statusName(snapshot.status));
                        lastStatus = snapshot.status;
                    }
                    power.awaitPoll();
                }
            }
        }, "danpung-grt-poll");
        poller.setDaemon(true); poller.start();
        try {
            while (running) {
                final LocalSocket socket = server.accept();
                try {
                    workers.execute(new Runnable() { public void run() { serve(socket); } });
                } catch (Throwable ignored) { closeAccepted(socket); }
            }
        } finally { stop(); }
    }

    private synchronized boolean publish(ProviderCore.Snapshot snapshot) {
        if (!running || !power.canPublish(snapshot)) return false;
        boolean published = SystemProbe.publish(snapshot.discovery());
        watch.offer(snapshot, !published || power.parked());
        return published;
    }

    // Keep the existing resume deadline. A repeated OFF poll performs one
    // property read and does not sample the clock, the AP or the built-in radio.
    static final class Power {
        private static final String KEY = "sys.danpung.accstop";
        private static final int BEFORE=0, AFTER=1, CLIENT=2;
        private static final int HOLD=8, RESET=16;
        private int cycle, state;
        private boolean wake;
        private ProviderCore.Snapshot held;

        // A client may observe the power transition first. Latch that edge
        // across the wait boundary without creating a second poller.
        synchronized void awaitPoll() {
            if (!wake) {
                try { wait(ProviderCore.POLL_MS); } catch (InterruptedException ignored) { }
            }
            wake = false;
        }

        synchronized boolean canPublish(ProviderCore.Snapshot s) {
            if (held != null) return s == held;
            // A rapid stop and resume can finish between a successful probe and publication.
            if (s.candidate != null) observe(CLIENT);
            return state==0;
        }

        synchronized boolean parked() { return held!=null||state!=0; }

        private int observe(int phase) {
            String power = SystemProbe.property(KEY);
            int flags = state | (phase << 2);
            ByteBuffer reply = WirelessPolicy.fields(422, flags, cycle, 0, power, null);
            int next = reply == null ? -1 : reply.getInt();
            if (next < 0) {
                reply = WirelessPolicy.fields(422, flags, cycle, 1, power, SystemProbe.property("sys.danpung.accgen"));
                if (reply == null) throw new IllegalStateException("AP power");
                next = reply.getInt();
            }
            cycle = reply.getInt();
            state = next & 3;
            if ((next & 4) != 0) { wake = true; notifyAll(); }
            return next & (HOLD|RESET);
        }

        ProviderCore.Snapshot poll(ProviderCore core) {
            synchronized (core) {
                synchronized (this) {
                    wake = false;
                    int plan=observe(BEFORE);
                    if(plan==HOLD)return park(core);
                    if(plan==RESET)park(core);
                    held = null;
                }
                ProviderCore.Snapshot result = core.refresh();
                synchronized (this) {
                    // A slow source or kernel probe can span OFF, even OFF→ON.
                    return observe(AFTER)==HOLD?park(core):result;
                }
            }
        }

        private ProviderCore.Snapshot park(ProviderCore core) {
            if (held == null) held = core.park();
            state &= 1;
            return held;
        }

        private ProviderCore.Snapshot sample(ProviderCore core) {
            if(observe(CLIENT)==HOLD)return held;
            ProviderCore.Snapshot next=core.snapshot();
            return next.candidate!=null&&observe(CLIENT)==HOLD?held:next;
        }

        ProviderCore.Snapshot client(ProviderCore core) {
            // A healthy reader never waits for the slow AP probe. Only a
            // revoked sample can require the same lock order as the poller.
            synchronized(this){
                ProviderCore.Snapshot s=sample(core);
                if(s!=null)return s;
            }
            synchronized(core){
                synchronized(this){
                    return state!=0?park(core):sampleOrPark(core);
                }
            }
        }

        private ProviderCore.Snapshot sampleOrPark(ProviderCore core) {
            ProviderCore.Snapshot s=sample(core);
            return s!=null?s:park(core);
        }
    }

    private void serve(LocalSocket socket) {
        boolean requestedStop = false;
        try {
            socket.setSoTimeout(500);
            Credentials peer = socket.getPeerCredentials();
            if (peer == null || (peer.getUid() != 0 && peer.getUid() != 1000)) return;
            int role = ProviderCore.request(new DataInputStream(socket.getInputStream()));
            String process = role == 0 ? "" : SystemProbe.processName(peer.getPid());
            if (!ProviderCore.authorized(peer.getUid(), peer.getPid(), process, role)) return;
            requestedStop = role == 0;
            ProviderCore.Snapshot snapshot = role == 0 ? core.stop() : power.client(core);
            ProviderCore.write(snapshot, new DataOutputStream(socket.getOutputStream()));
        } catch (Throwable ignored) {
            // A refused/failed client cannot cause a credential or caller-detail log.
        } finally {
            closeAccepted(socket);
            if (requestedStop) stop();
        }
    }

    static void closeAccepted(LocalSocket socket) {
        if (socket == null) return;
        FileDescriptor fd = null;
        try { fd = socket.getFileDescriptor(); } catch (Throwable ignored) { }
        try { socket.close(); } catch (Throwable ignored) { }
        WirelessPolicy.finishSocketClose(fd);
    }

    private synchronized void stop() {
        if (!running) return;
        running = false;
        watch.stop();
        SystemProbe.publish(core.stop().discovery());
        if (poller != null) poller.interrupt();
        try { server.close(); } catch (Throwable ignored) { }
        workers.shutdownNow();
    }

    private static void requestStop() {
        if (android.os.Process.myUid() != 0) return;
        final LocalSocket socket = new LocalSocket();
        Thread watchdog = new Thread(new Runnable() {
            public void run() {
                try { Thread.sleep(2000L); } catch (InterruptedException ignored) { }
                try { socket.close(); } catch (Throwable ignored) { }
            }
        }, "danpung-grt-stop-timeout");
        watchdog.setDaemon(true); watchdog.start();
        try {
            // The exact KitKat implementation rejects connect(address, timeout); a watchdog closes this worker.
            socket.connect(new LocalSocketAddress(ProviderCore.SOCKET));
            socket.setSoTimeout(1500);
            Credentials peer = socket.getPeerCredentials();
            if (peer == null || peer.getUid() != 0) return;
            DataOutputStream out = new DataOutputStream(socket.getOutputStream());
            out.writeInt(ProviderCore.MAGIC); out.writeInt(ProviderCore.VERSION); out.writeInt(0); out.flush();
            DataInputStream in = new DataInputStream(socket.getInputStream());
            if (in.readInt() == ProviderCore.MAGIC && in.readInt() == ProviderCore.VERSION) in.readInt();
        } catch (Throwable ignored) {
        } finally {
            try { socket.close(); } catch (Throwable ignored) { }
            SystemProbe.publish("1;10;0;0;0");
        }
    }

    /** Installer capability check: no IPC server, no output, no external mutation; only exit 0 means ready. */
    private static void checkReady() {
        if (android.os.Process.myUid() != 0) System.exit(2);
        Thread watchdog = new Thread(new Runnable() {
            public void run() {
                try { Thread.sleep(15000L); } catch (InterruptedException ignored) { }
                System.exit(124);
            }
        }, "danpung-grt-check-timeout");
        watchdog.setDaemon(true); watchdog.start();
        ProviderCore check = new ProviderCore(new SystemProbe(), new ProviderCore.Clock() {
            public long now() { return SystemClock.elapsedRealtime(); }
        }, 1);
        long deadline = SystemClock.elapsedRealtime() + 14000L;
        try {
            while (SystemClock.elapsedRealtime() < deadline) {
                ProviderCore.Snapshot snapshot = check.refresh();
                int result=WirelessPolicy.decide(416,snapshot.status,0,0,0,0,0);
                if(result>=0)System.exit(result);
                Thread.sleep(ProviderCore.POLL_MS);
            }
        } catch (Throwable ignored) { }
        System.exit(2);
    }

    public static void main(String[] args) {
        if (args.length == 1 && "check".equals(args[0])) { checkReady(); return; }
        if (args.length == 1 && "stop".equals(args[0])) { requestStop(); return; }
        if (args.length != 0) return;
        ProviderMain provider = null;
        try { provider = new ProviderMain(); provider.run(); }
        catch (Throwable ignored) {
            // A second process unable to bind must not overwrite the discovery state of the owner.
            if (provider != null && provider.running) SystemProbe.publish("1;9;0;0;0");
            if (provider == null) System.exit(1);
        }
    }
}
