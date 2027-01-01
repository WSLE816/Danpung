// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.dnative;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.lang.reflect.Array;
import java.lang.reflect.Method;

/**
 * Pre-load file operations for one bridge. Every Platform instance has its own
 * directory and filename prefix. The VM must check load receipts even if
 * System.load killed its previous process. Never call into that DSO to
 * authorize its own load. Each bridge keeps its own monitor and worker.
 */
public abstract class NativeFiles {
    File control = new File("/data/nemesis/danpung-control");
    File proc = new File("/proc");
    File files;
    private final String prefix;
    private static final long LOAD_WINDOW_MS = 600000L, HEALTHY_MS = 5000L;
    private volatile String outstanding;
    private long started;
    private File directory;

    NativeFiles(String prefix) { this.prefix = prefix; }

    boolean isFile(File path) { return path.isFile(); }
    boolean replace(File tmp, File dst) throws IOException { return tmp.renameTo(dst); }
    long monoMs() { return System.nanoTime() / 1000000L; }

    long now() {
        long value = uptimeMillis(proc);
        return value < 0 ? monoMs() : value;
    }

    // Resolve and validate the Android data directory before loading a DSO.
    final String identify(File root, String pkg) throws IOException {
        File dir = new File(new File(root, pkg), "files");
        if (!ownFilesDir(dir)) return null;
        String boot = bootId();
        if (boot != null) files = dir;
        return boot;
    }

    final String processName() throws IOException {
        return token(new File(proc, "self/cmdline"), 0);
    }

    final String bootId() throws IOException {
        String id = token(new File(proc, "sys/kernel/random/boot_id"), '\n').trim();
        return id.matches("[A-Za-z0-9-]+") ? id : null;
    }

    final boolean off(String name) { return isFile(new File(control, name)); }

    final boolean switchedOff(String module) {
        return off("D.off") || off("D.off.safemode") || off(module);
    }

    // One pre-load protocol for the four Android entry points. A library
    // cannot check its own pre-load receipt. Each app supplies the concrete
    // loader and the meaning of its existing bind return codes 0 and 1.
    static final int FUSED=-4, BAD_ABI=-3, BAD_BIND=-2, READY=2;
    abstract int loadAbi();
    int bind(){return BAD_BIND;}
    void loading(){}

    final int load(Object io, String boot, boolean loaded, boolean observing, boolean requestBind) throws IOException {
        synchronized (io) {
            RandomAccessFile held = guardLock();
            try {
                if (!mayLoad(boot, loaded, observing)) return FUSED;
                if (loaded && !requestBind) return READY;
                writeMarker("loading", "v=1 boot=" + boot);
                try {
                    return loadMarked(loaded, requestBind);
                } finally {
                    try { clearMarker("loading"); } catch (IOException ignored) { }
                }
            } finally {
                // A completed native load must not be counted a second time.
                try { held.close(); } catch (IOException ignored) { }
            }
        }
    }

    private int loadMarked(boolean loaded, boolean requestBind) {
        if (!loaded) {
            loading();
            try { if (loadAbi() != 2) return BAD_ABI; }
            catch (Throwable failed) { return BAD_ABI; }
        }
        if (!requestBind) return READY;
        try {
            int code = bind();
            return code == 0 || code == 1 ? code : BAD_BIND;
        } catch (Throwable failed) { return BAD_BIND; }
    }

    final boolean fused(String name, String boot) {
        File fuse = new File(control, name);
        if (!fuse.exists()) return false;
        if (!isFile(fuse)) return fuse.exists();
        return crashFused(fuse, boot);
    }

    private File path(File dir, String name) throws IOException {
        if (dir == null) throw new IOException("app files not ready");
        return new File(dir, prefix + name);
    }

    final String readMarker(String name) throws IOException {
        File file = path(files, name);
        return isFile(file) ? receipt(file) : "";
    }

    final void writeMarker(String name, String value) throws IOException {
        File file = path(files, name);
        if (!replace(stage(file, value), file)) throw new IOException("rename " + name);
    }

    final void clearMarker(String name) throws IOException {
        clear(path(files, name));
    }

    final RandomAccessFile guardLock() throws IOException {
        return lock(path(files, "lock"));
    }

    // A delayed health callback may belong to a previous session. Lock and
    // compare in the original directory before removing that session's marker.
    final void clearMatchingGuard(File dir, String target) throws IOException {
        if (dir == null || target == null) return;
        RandomAccessFile guard = lock(path(dir, "lock"));
        try {
            File file = path(dir, "sess_guard");
            if (isFile(file) && target.equals(receipt(file))) clear(file);
        } finally {
            guard.close();
        }
    }

    final long[] counter(String name, String boot) throws IOException {
        return record(readMarker(name), boot);
    }

    // Called with the process lock. A zero time is the per-boot latch.
    private boolean tripped(String boot, long[] guard, boolean observing) throws IOException {
        if (guard[0] < 2) return false;
        if (guard[1] == 0) return true;
        if (observing) return false;
        writeMarker("sess_guard", boot + " " + guard[0] + " 0");
        return true;
    }

    final boolean mayLoad(String boot, boolean loaded, boolean observing) throws IOException {
        if (("v=1 boot=" + boot).equals(readMarker("loading"))
                || tripped(boot, counter("sess_guard",boot), observing)) return false;
        long[] starts=counter("starts",boot);
        if (starts[1]>2 || loaded) return starts[1]<=2;
        long current=now();
        if (starts[1]==0 || current<starts[0] || current-starts[0]>=LOAD_WINDOW_MS) {
            starts[0]=current;
            starts[1]=0;
        }
        writeMarker("starts",boot+" "+starts[0]+" "+(++starts[1]));
        return starts[1]<=2;
    }

    final boolean armSession(String boot,Object io) throws IOException {
        synchronized (io) {
            RandomAccessFile held=guardLock();
            try {
                long[] prior=counter("sess_guard",boot);
                if (tripped(boot,prior,false)) return false;
                String stamp=boot+" "+(prior[0]+1)+" "+Math.max(1L,now());
                writeMarker("sess_guard",stamp);
                directory=files;
                started=monoMs();
                outstanding=stamp;
                return true;
            } finally { held.close(); }
        }
    }

    final boolean armed() { return outstanding!=null; }
    final void abandon() { outstanding=null; }

    private long remaining() {
        return HEALTHY_MS-Math.max(0L,monoMs()-started);
    }

    // The caller holds its bridge monitor. A wakeup always takes a new
    // snapshot, even when a replacement wrote identical bytes in the same ms.
    // Only Android thread/monitor ownership is shared here. The caller owns
    // a distinct slot for each DSO, including when two share a process.
    static final class Health implements Runnable {
        private final Object monitor, io;
        private Thread thread;
        private NativeFiles owner;

        Health(Object monitor, Object io) {
            this.monitor = monitor;
            this.io = io;
        }

        void watch(NativeFiles files, String name) {
            owner = files;
            if (thread == null) {
                Thread worker = new Thread(this, name);
                worker.setDaemon(true);
                worker.start();
                thread = worker;
            }
            monitor.notifyAll();
        }

        @Override public void run() {
            for (;;) {
                NativeFiles current;
                String ticket;
                synchronized (monitor) {
                    current = owner;
                    ticket = current.awaitHealth(monitor);
                }
                if (ticket != null) current.checkHealth(monitor, io, ticket);
            }
        }
    }

    static boolean recent(long now, long previous) {
        return now >= previous && now - previous < 1000L;
    }

    final String awaitHealth(Object monitor) {
        try {
            String ticket=outstanding;
            if (ticket==null) monitor.wait();
            else {
                long left=remaining();
                if (left<=0) return ticket;
                monitor.wait(left);
            }
        } catch (InterruptedException wake) {
        } catch (Throwable failure) {
            try { monitor.wait(1000L); } catch (InterruptedException wake) { }
        }
        return null;
    }

    private void retire(Object io,String ticket) throws IOException {
        synchronized (io) {
            // Compare identities locally, bytes under the process file lock.
            if (ticket==null || ticket!=outstanding) return;
            clearMatchingGuard(directory,ticket);
            if (outstanding==ticket) outstanding=null;
        }
    }

    final void confirm(Object io) throws IOException {
        String ticket=outstanding;
        if (ticket!=null && remaining()<=0) retire(io,ticket);
    }

    final void endSession(Object io) {
        try { retire(io,outstanding); } catch (Throwable ignored) { }
        finally { abandon(); }
    }

    // Do not take the bridge monitor inside a separate file lock.
    final void checkHealth(Object monitor,Object io,String ticket) {
        try { retire(io,ticket); }
        catch (Throwable unavailable) {
            synchronized (monitor) {
                if (ticket==outstanding) try { monitor.wait(1000L); } catch (InterruptedException wake) { }
            }
        }
    }

    /** Read bounded binary records or the first /proc field before System.load.
     * Procfs entries can have length zero even when a read returns data. */
    private static byte[] read(File path, int limit, int delimiter) throws IOException {
        if (limit < 1 || limit > 8192) throw new IOException("read limit");
        byte[] bytes = new byte[limit];
        FileInputStream in = new FileInputStream(path);
        int used = 0;
        try {
            scan: while (used < limit) {
                int n = in.read(bytes, used, limit - used);
                if (n < 0) break;
                if (n == 0) throw new IOException("empty read");
                if (delimiter < 0) used += n;
                else for (int end = used + n; used < end; used++) {
                    if (bytes[used] == delimiter) break scan;
                }
            }
        } finally { in.close(); }
        if (used == limit) return bytes;
        byte[] copy = java.util.Arrays.copyOf(bytes, used);
        java.util.Arrays.fill(bytes, (byte)0);
        return copy;
    }

    public static byte[] prefix(File path, int limit) throws IOException {
        return read(path, limit, -1);
    }

    public static byte[] recordBytes(File path, int limit) throws IOException {
        if (limit < 0 || limit >= 8192) throw new IOException("record limit");
        byte[] body = prefix(path, limit + 1);
        if (body.length <= limit) return body;
        java.util.Arrays.fill(body, (byte)0);
        throw new IOException("record too long");
    }

    static String token(File path, int delimiter) throws IOException {
        byte[] body = read(path, 257, delimiter);
        if (body.length > 256) throw new IOException("record too long");
        return new String(body, "US-ASCII");
    }

    static long uptimeMillis(File proc) {
        try {
            double seconds = Double.parseDouble(token(new File(proc, "uptime"), ' '));
            if (seconds >= 0 && seconds < Long.MAX_VALUE / 1000L) return (long) (seconds * 1000);
        } catch (Exception unavailable) { }
        return -1L;
    }

    static String receipt(File file) throws IOException {
        try {
            return token(file, '\n');
        } catch (FileNotFoundException lost) {
            if (!file.exists()) return "";
            throw lost;
        }
    }

    /** File-descriptor operations common to the app-side bridges. The caller
     * owns its session lock, record format, durability and backup schedule. */
    public static final class Store {
        private Store() { }
        public static void write(File file, byte[] bytes, boolean durable) throws IOException {
            stream(file, bytes, bytes.length, false, durable);
        }

        public static void stream(File file, byte[] bytes, int n, boolean append, boolean durable) throws IOException {
            FileOutputStream out = new FileOutputStream(file, append);
            try {
                out.write(bytes, 0, n);
                if (durable) out.getFD().sync();
            } finally { out.close(); }
        }

        // A dangling link looks absent to File.exists on KitKat.
        private static boolean regular(File dir, File file) throws IOException {
            if (!dir.equals(file.getParentFile()) || !file.getCanonicalFile().equals(file.getAbsoluteFile())) return false;
            if (file.exists()) return file.isFile();
            String[] names = dir.list();
            return names != null && !java.util.Arrays.asList(names).contains(file.getName());
        }

        public static boolean publish(File dir, String name, String staging, String backup,
                                      byte[] bytes, int n, boolean durable) throws IOException {
            if (n < 0 || n > bytes.length || !dir.isDirectory()
                    || !dir.getCanonicalFile().equals(dir.getAbsoluteFile())) return false;
            File target = new File(dir, name), tmp = new File(dir, staging);
            File prev = backup == null ? null : new File(dir, backup);
            if (target.equals(tmp) || target.equals(prev) || tmp.equals(prev)
                    || !regular(dir, target) || !regular(dir, tmp)
                    || prev != null && !regular(dir, prev)) return false;
            if (tmp.exists() && !tmp.delete() || !tmp.createNewFile()) return false;
            boolean rotated = false, published = false;
            try {
                if (!privateMode(tmp)) return false;
                stream(tmp, bytes, n, false, durable);
                if (prev != null && target.exists()) {
                    if (!move(target, prev)) return false;
                    rotated = true;
                }
                published = move(tmp, target);
                return published;
            } finally {
                if (!published) {
                    tmp.delete();
                    if (rotated && !target.exists()) move(prev, target);
                }
            }
        }

        public static boolean privateMode(File f) {
            boolean cleared = f.setReadable(false, false) && f.setWritable(false, false) && f.setExecutable(false, false);
            boolean owner = f.setReadable(true, true) && f.setWritable(true, true);
            return File.separatorChar == '/' ? (cleared && owner) : owner;
        }

        private static boolean move(File src, File dst) {
            if (File.separatorChar == '/') {
                return src.renameTo(dst);
            }
            try {
                Class<?> pathCls = Class.forName("java.nio.file.Path");
                Class<?> copyOptCls = Class.forName("java.nio.file.CopyOption");
                Class<?> stdOptCls = Class.forName("java.nio.file.StandardCopyOption");
                Method toPath = File.class.getMethod("toPath");
                Method valueOf = Enum.class.getMethod("valueOf", Class.class, String.class);
                Object opts = Array.newInstance(copyOptCls, 2);
                Array.set(opts, 0, valueOf.invoke(null, stdOptCls, "REPLACE_EXISTING"));
                Array.set(opts, 1, valueOf.invoke(null, stdOptCls, "ATOMIC_MOVE"));
                Method move = Class.forName("java.nio.file.Files").getMethod("move", pathCls, pathCls, opts.getClass());
                move.invoke(null, toPath.invoke(src), toPath.invoke(dst), opts);
                return true;
            } catch (Throwable fallback) {
                // Never sacrifice a prior diagnosis to emulate replacement.
                return !dst.exists() && src.renameTo(dst);
            }
        }
    }

    static File stage(File target, String record) throws IOException {
        File tmp = new File(target.getParentFile(), target.getName() + ".tmp");
        Store.write(tmp, (record + "\n").getBytes("US-ASCII"), false);
        return tmp;
    }

    static void clear(File file) throws IOException {
        if (file.exists() && !file.delete() && file.exists()) throw new IOException("unlink " + file.getName());
    }

    // The caller serialises its own threads and closes the descriptor to release the process lock.
    static RandomAccessFile lock(File file) throws IOException {
        RandomAccessFile held = new RandomAccessFile(file, "rw");
        try {
            held.getChannel().lock();
            return held;
        } catch (Throwable failure) {
            held.close();
            throw failure;
        }
    }

    static long[] record(String raw, String boot) throws IOException {
        String[] fields = raw.split(" ");
        if (fields.length == 0 || boot == null) throw new IOException("missing boot token");
        if (!boot.equals(fields[0])) return new long[] {0, 0};
        if (fields.length != 3) throw new IOException("bad counter record");
        long a = Long.parseLong(fields[1]), b = Long.parseLong(fields[2]);
        if (a < 0 || b < 0) throw new IOException("negative counter");
        return new long[] {a, b};
    }

    // KitKat may initially have only the application's parent directory. Create
    // one files/ leaf after the bridge has verified its process and package.
    static boolean ownFilesDir(File dir) {
        try {
            File parent = dir.getAbsoluteFile().getParentFile();
            if (parent == null || !parent.isDirectory() || !realEntry(parent)) return false;
            if (!dir.exists() && dir.mkdir()) {
                // 다른 프로세스가 먼저 만든 디렉터리는 건드리지 않는다. 권한 실패여도 아래 검증으로 판정한다.
                dir.setReadable(false, false);
                dir.setWritable(false, false);
                dir.setExecutable(false, false);
                dir.setReadable(true, true);
                dir.setWritable(true, true);
                dir.setExecutable(true, true);
            }
            return dir.isDirectory() && dir.canWrite() && realEntry(dir);
        } catch (Throwable refused) {
            return false;
        }
    }

    private static boolean realEntry(File path) throws IOException {
        File absolute = path.getAbsoluteFile();
        File up = absolute.getParentFile();
        return up != null && absolute.getCanonicalFile().equals(new File(up.getCanonicalFile(), absolute.getName()));
    }

    static String readCrashRecord(File fuse) throws IOException {
        return new String(recordBytes(fuse,127),"US-ASCII").trim();
    }

    // Called only after the bridge has checked the control path and file type.
    static boolean crashFused(File fuse, String boot) {
        String raw;
        try {
            raw = readCrashRecord(fuse);
        } catch (FileNotFoundException gone) {
            return fuse.exists();
        } catch (Throwable malformed) {
            return true;
        }
        if (raw.indexOf('\n') >= 0 || raw.indexOf('\r') >= 0) return true;
        String[] fields = raw.split("[ \\t]+");
        if (fields.length != 2) return true;
        if (boot == null || boot.length() == 0) return true;
        return boot.equals(fields[0]) && !"0".equals(fields[1]) && !"1".equals(fields[1]);
    }
}
