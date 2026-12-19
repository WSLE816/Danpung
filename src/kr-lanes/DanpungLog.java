package kr.danpung;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;

import android.os.SystemClock;
import android.os.SystemProperties;
import android.util.Log;

public final class DanpungLog implements Runnable {
    static final String KEY = "persist.danpung.log";
    static final String ALIAS = "persist.danpung.lane.log";
    static final long CACHE_MS = 2000L;
    private static final File EPOCH = new File("/data/nemesis/danpung-control/log-generation");
    private static final File FENCE = new File("/data/nemesis/danpung-control/log-fence");
    private static final String ACK_PREFIX = "danpung-log-ack.";
    private static final long STALE_ACK_AGE_MS = 60_000L;
    static final Object WRITER = new Object();
    private static final Object STATE = new Object();
    private static final Object LOGCAT = new Object();
    private static volatile long at;
    private static volatile boolean cached;
    private static volatile boolean recent;
    private static volatile boolean valid;
    private static volatile int generation;
    private static volatile boolean watched;
    private static volatile long fileGeneration;
    private static long fileSequence;
    private static long logSequence;
    private static int cpSequence;

    // The common lane encoder can report a rejected CP frame without pulling
    // the DiPO input parser into GPM and the stock navigation app.
    private static synchronized int nextCpSequence() {
        cpSequence = cpSequence < 1 || cpSequence >= 99999999 ? 1 : cpSequence + 1;
        return cpSequence;
    }

    static void cpDiagnostic(int stage, String fields) {
        if (!metrics()) return;
        metric("DanpungCpLanes", "cpdiag v=1 seq=" + nextCpSequence() + " stage=" + stage + fields);
    }

    static void cpStop(int at, int reason) {
        try {
            if (at < 1 || at > 8 || reason < 1 || reason > 8) return;
            cpDiagnostic(3, " at=" + at + " reason=" + reason);
        } catch (Throwable ignored) { }
    }

    private static boolean writeFault;
    private static boolean fileGenerationReady;
    private File ack;
    private String started;
    private String accepted;

    private DanpungLog() {
    }

    /** True when Danpung diagnostics are on. Any error: false. Each off to on change is a new generation. */
    public static boolean on() {
        return enabled(false);
    }

    // For bounded numeric observations only. Never admit a log file, raw
    // packet, app string, developer trace or a log-fence ACK through here.
    static boolean metrics() {
        return enabled(true);
    }

    private static boolean enabled(boolean allowRecent) {
        try {
            long now = SystemClock.elapsedRealtime();
            if (!valid || now < at || now - at >= CACHE_MS) {
                synchronized (STATE) {
                    now = SystemClock.elapsedRealtime();
                    if (!valid || now < at || now - at >= CACHE_MS) {
                        int value = SystemProperties.getInt(KEY, -1);
                        if (value < 0) {
                            value = SystemProperties.getInt(ALIAS, 0);
                        }
                        boolean next = value == 1;
                        if (next && !cached) {
                            generation++;
                        }
                        boolean ram = false;
                        if (!next) {
                            try {
                                ram = SystemProperties.getInt("sys.danpung.recent", 0) == 1
                                        && SystemProperties.getInt("sys.danpung.accstop", 0) != 1;
                            } catch (Throwable unavailable) { /* ordinary logging remains independent */ }
                        }
                        recent = ram;
                        cached = next;
                        at = now;
                        valid = true;
                    }
                }
            }
            if (!watched) {
                watch();
            }
            return cached || (allowRecent && valid && recent);
        } catch (Throwable t) {
            return false;
        }
    }

    static boolean developer() {
        try { return on() && SystemProperties.getInt("sys.danpung.diag", 0) == 1; }
        catch (Throwable unavailable) { return false; }
    }

    /** Count of off to on changes seen by {@link #on()}; DanpungLane drops its change-only log state on a new value. */
    static int generation() {
        return generation;
    }

    static String fileName() {
        long epoch = fileGeneration;
        return epoch == 0 ? "danpung-lane.log" : "danpung-lane.log.g" + epoch;
    }

    // Called only with WRITER held, after the append stream has closed.
    static void fileClosed(boolean success) {
        if (success) {
            fileSequence++;
        }
        writeFault = !success;
    }

    private static String read(File path) throws IOException {
        byte[] buffer = new byte[1024];
        FileInputStream input = new FileInputStream(path);
        try {
            int count = input.read(buffer);
            return count < 0 ? "" : new String(buffer, 0, count, "US-ASCII");
        } finally {
            input.close();
        }
    }

    private static void watch() {
        synchronized (STATE) {
            if (watched) return;
            Thread thread = new Thread(new DanpungLog(), "DanpungLogFence");
            thread.setDaemon(true);
            thread.start();
            watched = true;
        }
    }

    private boolean openWatcher() throws IOException {
        File proc = new File("/proc");
        String name = read(new File(proc, "self/cmdline"));
        int end = name.indexOf(0);
        if (end >= 0) name = name.substring(0, end);
        int colon = name.indexOf(':');
        if (colon >= 0) name = name.substring(0, colon);
        if (!"com.google.android.projection.sink".equals(name)
                && !"com.daudio.app.dipo".equals(name)
                && !"com.mnsoft.navi".equals(name)) return false;
        String stat = read(new File(proc, "self/stat"));
        int space = stat.indexOf(' ');
        int comm = stat.lastIndexOf(") ");
        if (space <= 0 || comm <= space) return false;
        String pid = stat.substring(0, space);
        if (!pidToken(pid)) return false;
        String[] fields = stat.substring(comm + 2).split(" +", 21);
        if (fields.length <= 19) return false;
        started = fields[19];
        File directory = new File("/data/data/" + name + "/files");
        if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory()) return false;
        ack = new File(directory, ACK_PREFIX + pid);
        pruneAcks(directory, proc, pid);
        return true;
    }

    private static boolean pidToken(String pid) {
        if (pid.length() == 0 || pid.charAt(0) == '0') return false;
        for (int index = 0; index < pid.length(); index++) {
            char digit = pid.charAt(index);
            if (digit < '0' || digit > '9') return false;
        }
        return true;
    }

    static void pruneAcks(File directory, File proc, String self) {
        File[] entries = directory.listFiles();
        if (entries == null) return;
        long cutoff = System.currentTimeMillis() - STALE_ACK_AGE_MS;
        for (File entry : entries) {
            String name = entry.getName();
            if (!name.startsWith(ACK_PREFIX)) continue;
            String pid = name.substring(ACK_PREFIX.length());
            if (pid.endsWith(".tmp")) pid = pid.substring(0, pid.length() - 4);
            if (!pidToken(pid) || self.equals(pid) || !entry.isFile()) continue;
            // Keep live and reused PIDs, and leave recently published files alone.
            long modified = entry.lastModified();
            if (modified > 0 && modified <= cutoff && !new File(proc, pid).exists()
                    && entry.lastModified() == modified) {
                entry.delete();
            }
        }
    }

    private static long epoch(String request) {
        String[] fields = request.split(" ", 3);
        if (fields.length != 3 || (!"always".equals(fields[2]) && !"manual".equals(fields[2]))) return 0;
        try {
            return Long.parseLong(fields[0]);
        } catch (NumberFormatException invalid) {
            return 0;
        }
    }

    /** Called with WRITER held, before the first append can race watcher startup. */
    static void prepareFile() throws IOException {
        if (fileGenerationReady) return;
        if (EPOCH.isFile()) {
            advance(epoch(read(EPOCH).trim()));
        }
        fileGenerationReady = true;
    }

    private static void advance(long next) {
        if (next <= fileGeneration) return;
        fileGeneration = next;
        synchronized (STATE) {
            generation++;
            valid = false;
        }
    }

    /** True only while an outstanding request needs a short retry. */
    private boolean barrier(File pointer) {
        try {
            if (!pointer.isFile()) return false;
            String request = read(pointer).trim();
            if (request.equals(accepted)) return false;
            long next = epoch(request);
            if (next <= 0) return false;
            synchronized (WRITER) {
                if (next < fileGeneration) return false;
                long logs;
                synchronized (LOGCAT) {
                    advance(next);
                    logs = logSequence;
                }
                fileGenerationReady = true;
                if (writeFault) return true;
                // No open append FD can overlap this section. Publish the ACK
                // only after the switch and the previous write's close.
                File temp = new File(ack.getPath() + ".tmp");
                FileOutputStream out = new FileOutputStream(temp);
                try {
                    out.write((request + " " + started + " " + fileSequence + " " + logs + "\n").getBytes("US-ASCII"));
                } finally {
                    out.close();
                }
                if (!temp.renameTo(ack)) return true;
                accepted = request;
                return false;
            }
        } catch (Throwable ignored) {
            // The old generation remains collectable.
            return true;
        }
    }

    // Android delivers the wakeup. The existing worker alone reads the marker,
    // crosses the file/logcat locks and writes the receipt. A callback between
    // the check and wait is remembered, and duplicate events cost one check.
    private static final class FenceWatch extends android.os.FileObserver {
        private boolean pending;

        FenceWatch(File dir) {
            super(dir.getPath(), MOVED_TO | CLOSE_WRITE);
        }

        @Override public synchronized void onEvent(int event, String name) {
            if ((event & (MOVED_TO | CLOSE_WRITE)) == 0 || !"log-fence".equals(name)) return;
            pending = true;
            notifyAll();
        }

        synchronized boolean await(long delay) throws InterruptedException {
            if (!pending) wait(delay);
            boolean event = pending;
            pending = false;
            return event;
        }
    }

    private static boolean parked() {
        try {
            int gate = SystemProperties.getInt(KEY, -1);
            // A logd stop or resume can fit inside the normal two-second cache.
            // Never open the gate here. The next writer must read its own value.
            if ((gate == 0 && cached) || (gate == 1 && valid && !cached)) {
                synchronized (STATE) {
                    valid = false;
                    if (gate == 0) cached = false;
                }
            }
            return gate == 0 && SystemProperties.getInt("sys.danpung.accstop", -1) == 1;
        } catch (Throwable unavailable) {
            return false;
        }
    }

    void monitor(File epochFile, File fence) {
        FenceWatch observer = null;
        try {
            observer = new FenceWatch(fence.getParentFile());
            observer.startWatching();
        } catch (Throwable unavailable) {
            observer = null;
        }
        try {
            barrier(epochFile);
            int quietTicks = 0;
            while (true) {
                // The app ACK deadline is 180ms. Even a silently dropped event
                // cannot defer a live check or the resume check by more than
                // one 80ms wait. During confirmed standby the native recorder
                // has no writers. Keep only an occasional file check there.
                boolean retry = quietTicks == 0 && barrier(fence);
                long delay = observer == null ? (cached ? 25L : 50L) : 80L;
                if (retry) delay = 25L;
                boolean signaled = false;
                if (observer == null) Thread.sleep(delay);
                else signaled = observer.await(delay);
                if (signaled || retry || !parked()) quietTicks = 0;
                else quietTicks = (quietTicks + 1) % 12;
            }
        } catch (InterruptedException stopped) {
            // Process shutdown.
        } finally {
            if (observer != null) try { observer.stopWatching(); } catch (Throwable ignored) { }
        }
    }

    public void run() {
        try {
            if (!openWatcher()) return;
        } catch (Throwable ignored) {
            return;
        }
        monitor(EPOCH, FENCE);
    }

    /** Test hook: forget the cached value. */
    static void reset() {
        valid = false;
    }

    static void metric(String tag, String message) {
        try {
            if (on()) i(tag, message);
            else if (metrics()) Log.i(tag, message);
        } catch (Throwable ignored) { }
    }

    /** logcat info line, only when logging is on. */
    public static void i(String tag, String message) {
        try {
            if (!on()) return;
            synchronized (LOGCAT) {
                if ((!valid || !cached) && !on()) return;
                Log.i(tag, message);
                logSequence++;
            }
        } catch (Throwable t) {
            // diagnostics only
        }
    }
}
