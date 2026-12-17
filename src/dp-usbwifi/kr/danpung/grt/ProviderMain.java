package kr.danpung.grt;

import android.net.Credentials;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.SystemClock;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.FileDescriptor;
import java.io.IOException;
import java.lang.reflect.Method;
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
        private int cycle;
        private boolean stopped, needsPark, wake;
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
            if (s.candidate != null) stopped(true);
            return !stopped && !needsPark;
        }

        synchronized boolean parked() { return held != null || stopped || needsPark; }

        private boolean changedCycle() {
            String value = SystemProbe.property("sys.danpung.accgen");
            if (value == null || value.length() == 0 || value.length() > 8) return false;
            int current = 0;
            for (int i = 0; i < value.length(); i++) {
                int digit = value.charAt(i) - '0';
                if (digit < 0 || digit > 9) return false;
                current = current * 10 + digit;
            }
            if (current == cycle) return false;
            cycle = current;
            return true;
        }

        private boolean stopped(boolean client) {
            boolean before = stopped;
            String value = SystemProbe.property(KEY);
            if ("0".equals(value)) stopped = false;
            if ("1".equals(value)) stopped = true;
            // No additional property reads on repeated OFF. A missing reading
            // cannot resume a parked provider or revoke the last known cycle.
            boolean crossed = !stopped && changedCycle();
            if (before != stopped || crossed) {
                if (stopped || crossed) needsPark = true;
                if (client) {
                    wake = true;
                    notifyAll();
                }
            }
            return stopped;
        }

        ProviderCore.Snapshot poll(ProviderCore core) {
            synchronized (core) {
                synchronized (this) {
                    wake = false;
                    if (stopped(false)) return park(core);
                    if (needsPark) park(core);
                    held = null;
                }
                ProviderCore.Snapshot result = core.refresh();
                synchronized (this) {
                    // A slow source or kernel probe can span OFF, even OFF→ON.
                    if (stopped(false)) return park(core);
                    if (needsPark) {
                        wake = true;
                        return park(core);
                    }
                    return result;
                }
            }
        }

        private ProviderCore.Snapshot park(ProviderCore core) {
            if (held == null) held = core.park();
            needsPark = false;
            return held;
        }

        ProviderCore.Snapshot client(ProviderCore core) {
            // Healthy requests remain lock-free with respect to a slow AP probe.
            synchronized (this) {
                if (!stopped(true) && !needsPark) return core.snapshot();
                if (held != null) return held;
            }
            synchronized (core) {
                synchronized (this) {
                    return stopped || needsPark ? park(core) : core.snapshot();
                }
            }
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

    interface AcceptedSocket {
        FileDescriptor getFileDescriptor();
        void close() throws IOException;
    }

    interface FdCloser {
        void close(FileDescriptor fd) throws Exception;
    }

    static final FdCloser DEFAULT_FD_CLOSER = new FdCloser() {
        public void close(FileDescriptor fd) throws Exception {
            closeRawFd(fd);
        }
    };

    /**
     * Android 4.4.2 (API 19) LocalSocketImpl.accept() omits mFdCreatedInternally = true, so
     * LocalSocket.close() nulls the reference without closing the kernel FD. Capture the FD
     * before close() and explicitly close it only when close() leaves it valid.
     */
    static void closeAccepted(final LocalSocket socket) {
        if (socket == null) return;
        closeAccepted(new AcceptedSocket() {
            public FileDescriptor getFileDescriptor() { return socket.getFileDescriptor(); }
            public void close() throws IOException { socket.close(); }
        }, DEFAULT_FD_CLOSER);
    }

    static void closeAccepted(AcceptedSocket socket, FdCloser closer) {
        if (socket == null) return;
        FileDescriptor fd = null;
        try { fd = socket.getFileDescriptor(); } catch (Throwable ignored) { }
        try { socket.close(); } catch (Throwable ignored) { }
        if (fd != null && fd.valid() && closer != null) {
            try { closer.close(fd); } catch (Throwable ignored) { }
        }
    }

    private static final Method IO_UTILS_CLOSE_QUIETLY;
    private static final Object LIBCORE_OS;
    private static final Method LIBCORE_OS_CLOSE;
    private static final Method ANDROID_OS_CLOSE;

    static {
        Method ioClose = null;
        try {
            ioClose = Class.forName("libcore.io.IoUtils")
                    .getMethod("closeQuietly", FileDescriptor.class);
        } catch (Throwable ignored) { }
        IO_UTILS_CLOSE_QUIETLY = ioClose;

        Object osObj = null;
        Method osClose = null;
        try {
            Object os = Class.forName("libcore.io.Libcore").getField("os").get(null);
            if (os != null) {
                osClose = Class.forName("libcore.io.Os")
                        .getMethod("close", FileDescriptor.class);
                osObj = os;
            }
        } catch (Throwable ignored) { }
        LIBCORE_OS = osObj;
        LIBCORE_OS_CLOSE = osClose;

        Method api21Close = null;
        try {
            api21Close = Class.forName("android.system.Os")
                    .getMethod("close", FileDescriptor.class);
        } catch (Throwable ignored) { }
        ANDROID_OS_CLOSE = api21Close;
    }

    static void closeRawFd(FileDescriptor fd) {
        if (fd == null || !fd.valid()) return;
        if (IO_UTILS_CLOSE_QUIETLY != null) {
            try { IO_UTILS_CLOSE_QUIETLY.invoke(null, fd); } catch (Throwable ignored) { }
        }
        if (!fd.valid()) return;
        if (LIBCORE_OS != null && LIBCORE_OS_CLOSE != null) {
            try { LIBCORE_OS_CLOSE.invoke(LIBCORE_OS, fd); } catch (Throwable ignored) { }
        }
        if (!fd.valid()) return;
        if (ANDROID_OS_CLOSE != null) {
            try { ANDROID_OS_CLOSE.invoke(null, fd); } catch (Throwable ignored) { }
        }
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
                if (snapshot.status == ProviderCore.READY) System.exit(0);
                if (snapshot.status == ProviderCore.BUILTIN_PRESENT || snapshot.status == ProviderCore.GRT_ABSENT
                        || snapshot.status == ProviderCore.STA_MODE || snapshot.status == ProviderCore.INVALID_SOURCE
                        || snapshot.status == ProviderCore.UNSUPPORTED) System.exit(2);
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
