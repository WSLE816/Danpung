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
        if (!on()) return;
        i("DanpungCpLanes", "cpdiag v=1 seq=" + nextCpSequence() + " stage=" + stage + fields);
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
                        cached = next;
                        at = now;
                        valid = true;
                    }
                }
            }
            if (!watched) {
                watch();
            }
            return cached;
        } catch (Throwable t) {
            return false;
        }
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

    private void barrier(File pointer) {
        try {
            if (!pointer.isFile()) return;
            String request = read(pointer).trim();
            if (request.equals(accepted)) return;
            long next = epoch(request);
            if (next <= 0) return;
            synchronized (WRITER) {
                if (next < fileGeneration) return;
                long logs;
                synchronized (LOGCAT) {
                    advance(next);
                    logs = logSequence;
                }
                fileGenerationReady = true;
                if (writeFault) return;
                // No open append FD can overlap this section. Publish the ACK
                // only after the switch and the previous write's close.
                File temp = new File(ack.getPath() + ".tmp");
                FileOutputStream out = new FileOutputStream(temp);
                try {
                    out.write((request + " " + started + " " + fileSequence + " " + logs + "\n").getBytes("US-ASCII"));
                } finally {
                    out.close();
                }
                if (temp.renameTo(ack)) accepted = request;
            }
        } catch (Throwable ignored) {
            // Retry on the next poll. The old generation remains collectable.
        }
    }

    public void run() {
        try {
            if (!openWatcher()) return;
        } catch (Throwable ignored) {
            return;
        }
        barrier(EPOCH);
        while (true) {
            barrier(FENCE);
            try {
                Thread.sleep(cached ? 25L : 50L);
            } catch (InterruptedException stopped) {
                return;
            }
        }
    }

    /** Test hook: forget the cached value. */
    static void reset() {
        valid = false;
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
