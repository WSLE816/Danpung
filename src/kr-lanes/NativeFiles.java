// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.dnative;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;

/**
 * Pre-load file operations for one bridge. Every Platform instance has its own
 * directory and filename prefix. Module policy, lock order, boot token,
 * replacement hook and all session state stay with the caller.
 */
abstract class NativeFiles {
    File control = new File("/data/nemesis/danpung-control");
    File proc = new File("/proc");
    File files;
    private final String prefix;

    NativeFiles(String prefix) { this.prefix = prefix; }

    boolean isFile(File path) { return path.isFile(); }
    boolean replace(File tmp, File dst) throws IOException { return tmp.renameTo(dst); }
    long monoMs() { return System.nanoTime() / 1000000L; }

    long now() {
        long value = uptimeMillis(proc);
        return value < 0 ? monoMs() : value;
    }

    final String processName() throws IOException {
        return token(new File(proc, "self/cmdline"), 0);
    }

    final String bootId() throws IOException {
        String id = token(new File(proc, "sys/kernel/random/boot_id"), '\n').trim();
        return id.matches("[A-Za-z0-9-]+") ? id : null;
    }

    final boolean off(String name) { return isFile(new File(control, name)); }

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

    // Read cmdline up to its first NUL and receipts up to the first newline.
    // Never allocate or wait in proportion to an untrusted file length.
    static String token(File path, int delimiter) throws IOException {
        FileInputStream in = new FileInputStream(path);
        try {
            byte[] bytes = new byte[257];
            int used = 0;
            while (used < bytes.length) {
                int n = in.read(bytes, used, bytes.length - used);
                if (n < 0) return new String(bytes, 0, used, "US-ASCII");
                if (n == 0) throw new IOException("empty read");
                int end = used + n;
                for (int i = used; i < end; i++)
                    if (bytes[i] == delimiter) return new String(bytes, 0, i, "US-ASCII");
                used = end;
            }
            throw new IOException("record too long");
        } finally {
            in.close();
        }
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

    static File stage(File target, String record) throws IOException {
        File tmp = new File(target.getParentFile(), target.getName() + ".tmp");
        FileOutputStream out = new FileOutputStream(tmp);
        try {
            out.write((record + "\n").getBytes("US-ASCII"));
        } finally {
            out.close();
        }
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

    private static String readCrashRecord(File fuse) throws IOException {
        byte[] bytes = new byte[128];
        FileInputStream in = new FileInputStream(fuse);
        try {
            int n = 0, count;
            while (n < bytes.length && (count = in.read(bytes, n, bytes.length - n)) > 0) n = n + count;
            if (n == bytes.length) throw new IOException("fuse record too long");
            return new String(bytes, 0, n, "US-ASCII").trim();
        } finally {
            in.close();
        }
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
