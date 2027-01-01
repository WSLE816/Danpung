package kr.danpung;

import kr.danpung.dnative.NativeFiles;
import java.io.File;
import java.io.IOException;

import android.os.SystemClock;
import android.os.SystemProperties;
import android.util.Log;
import kr.danpung.dnative.DLanesBridge;

public final class DanpungLog implements Runnable {
    static final String KEY = "persist.danpung.log";
    static final String ALIAS = "persist.danpung.lane.log";
    private static final File EPOCH = new File("/data/nemesis/danpung-control/log-generation");
    private static final File FENCE = new File("/data/nemesis/danpung-control/log-fence");
    private static final String ACK_PREFIX = "danpung-log-ack.";
    static final Object WRITER = new Object();
    private static final Object STATE = new Object();
    private static final Object LOGCAT = new Object();
    // One release store for the Android sample clock, native TTL and permissions.
    // The writer and reset paths retain only the previous file bit.
    private static volatile long window;
    private static final int[] gate = new int[4];
    private static volatile int generation;
    private static volatile boolean watched;
    private static volatile long fileGeneration;
    // The writer monitor also guards the acknowledgement scratch buffer.
    private static final int[] writes = new int[128];
    private static long logSequence;
    // DiPO uses the same sequence for ordinary CP observations and lane
    // rejection. The shared lane writer has no dependency on the DiPO DEX.
    static final int[] cpSequence = new int[1];

    static void cpStop(int at, int reason) {
        try {
            if (!metrics()) return;
            int[] row=new int[128];
            row[1]=at;
            row[2]=reason;
            String line;
            synchronized(cpSequence) {
                line=DLanesBridge.line(193,row,cpSequence[0],0);
                if(line==null)return;
                cpSequence[0]=row[0];
            }
            metric("DanpungCpLanes",line);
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

    private static int sample(int op, long now) {
        gate[0] = SystemProperties.getInt(KEY,-1);
        gate[1] = gate[0]<0 ? SystemProperties.getInt(ALIAS,0) : 0;
        gate[2] = SystemProperties.getInt("sys.danpung.recent",0);
        gate[3] = SystemProperties.getInt("sys.danpung.accstop",-1);
        return DLanesBridge.guidance(op,gate,now,window);
    }

    private static int cached(long now) {
        long value=window, age=now-(value>>>16);
        return age>=0 && age<((value>>>3)&8191) ? (int)value&3 : -1;
    }

    private static boolean enabled(boolean allowRecent) {
        try {
            int level=cached(SystemClock.elapsedRealtime());
            if (level<0) synchronized (STATE) {
                long now=SystemClock.elapsedRealtime();
                level=cached(now);
                if (level<0) {
                    level=sample(170,now);
                    if (level<=0) { window=0; return false; }
                    if ((level&4)!=0) generation++;
                    window=(now<<16)|level;
                }
            }
            if (!watched) watch();
            return (level & (allowRecent?3:1))!=0;
        } catch (Throwable unavailable) { return false; }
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
        String name = DLanesBridge.line(165,new int[128],fileGeneration,0);
        if (name == null) throw new IllegalStateException("log generation");
        return name;
    }

    static void fileClosed(boolean success) {
        writeFault = DLanesBridge.guidance(166,writes,success ? 1 : 0,0) != 1;
    }

    private static String read(File path) throws IOException {
        return new String(NativeFiles.recordBytes(path,1024),"US-ASCII");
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
        String[] writer=DLanesBridge.writer(NativeFiles.prefix(new File(proc,"self/cmdline"),128),
                NativeFiles.prefix(new File(proc,"self/stat"),1024));
        if(writer==null)return false;
        String name=writer[0],pid=writer[1];
        started=writer[2];
        File directory = new File("/data/data/" + name + "/files");
        if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory()) return false;
        ack = new File(directory, ACK_PREFIX + pid);
        pruneAcks(directory, proc, pid);
        return true;
    }

    private static boolean processToken(String pid, long modified, long now) {
        int[] units = DLanesBridge.property(pid,0);
        return units != null && DLanesBridge.guidance(167,units,modified,now) == 1;
    }

    static void pruneAcks(File directory, File proc, String self) {
        File[] entries = directory.listFiles();
        if (entries == null) return;
        long now = System.currentTimeMillis();
        for (File entry : entries) {
            String name = entry.getName();
            if (!name.startsWith(ACK_PREFIX)) continue;
            String pid = name.substring(ACK_PREFIX.length());
            if (pid.endsWith(".tmp")) pid = pid.substring(0, pid.length() - 4);
            if (self.equals(pid) || !entry.isFile()) continue;
            // Keep live and reused PIDs, and leave recently published files alone.
            long modified = entry.lastModified();
            if (now > 0 && processToken(pid,modified,now) && !new File(proc, pid).exists()
                    && entry.lastModified() == modified) {
                entry.delete();
            }
        }
    }

    private static long readEpoch(String request) {
        int[] data = DLanesBridge.property(request,2);
        if (data == null || DLanesBridge.guidance(168,data,0,0) != 1) return 0;
        return ((long)data[1] << 32) | (data[0] & 0xffffffffL);
    }

    static void prepareFile() throws IOException {
        if (fileGenerationReady) return;
        if (EPOCH.isFile()) {
            advance(readEpoch(read(EPOCH).trim()));
        }
        fileGenerationReady = true;
    }

    private static void advance(long next) {
        if (next <= fileGeneration) return;
        fileGeneration = next;
        synchronized (STATE) {
            generation++;
            window &= 1;
        }
    }

    /** True only while an outstanding request needs a short retry. */
    private boolean barrier(File pointer) {
        try {
            if (!pointer.isFile()) return false;
            String request = read(pointer).trim();
            if (request.equals(accepted)) return false;
            long next = readEpoch(request);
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
                String counters = DLanesBridge.line(165,writes,logs,1);
                if (counters == null) return true;
                // No open append FD can overlap this section. Publish the ACK
                // only after the switch and the previous write's close.
                File temp = new File(ack.getPath() + ".tmp");
                NativeFiles.Store.write(temp,(request + " " + started + counters).getBytes("US-ASCII"),false);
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
        synchronized (STATE) {
            try {
                int action=sample(171,0);
                if (action<0) { window=0; return false; }
                if ((action&2)!=0) window=0;
                return (action&1)!=0;
            } catch (Throwable unavailable) { window=0; return false; }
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
            int[] flags = {0, observer == null ? 0 : 1, 0};
            while (true) {
                // The app ACK deadline is 180ms. Even a silently dropped event
                // cannot defer a live check or the resume check by more than
                // one 80ms wait. During confirmed standby the native recorder
                // has no writers. Keep only an occasional file check there.
                boolean retry = quietTicks == 0 && barrier(fence);
                flags[0] = retry ? 1 : 0;
                flags[2] = (int)window & 1;
                int delay = DLanesBridge.guidance(169,flags,0,0);
                if (delay <= 0) return;
                boolean signaled = false;
                if (observer == null) Thread.sleep(delay);
                else signaled = observer.await(delay);
                quietTicks = DLanesBridge.guidance(172,flags,quietTicks,!signaled && !retry && parked() ? 1 : 0);
                if (quietTicks < 0) return;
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
        synchronized (STATE) { window &= 1; }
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
                if (!on()) return;
                Log.i(tag, message);
                logSequence++;
            }
        } catch (Throwable t) {
            // diagnostics only
        }
    }

    /** Called only from each diagnostic writer, under its own IO lock. */
    static File privateFolder(String root) throws IOException {
        File app = new File(root);
        if (!app.isDirectory() || !app.getCanonicalFile().equals(app.getAbsoluteFile())) return null;
        File dir = new File(app, "files");
        if (!dir.exists() && dir.mkdir()) {
            boolean privateMode = NativeFiles.Store.privateMode(dir);
            boolean searchable = dir.setExecutable(true, true);
            if (File.separatorChar == '/' && !(privateMode && searchable)) return null;
        }
        return dir.isDirectory() && dir.getCanonicalFile().equals(dir.getAbsoluteFile()) ? dir : null;
    }

    static boolean snapshot(File dir, String name, String staging, String backup, String payload,
                            boolean durable) throws IOException {
        byte[] bytes = payload.getBytes("US-ASCII");
        return NativeFiles.Store.publish(dir, name, staging, backup, bytes, bytes.length, durable);
    }
}
