// SPDX-License-Identifier: GPL-3.0-or-later

// GUARD_MS 10 min, HEALTHY_MS 60 s), rewritten so that a clock this unit sets back (boot clock 2015) fails toward off.
package kr.danpung.cpc;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.List;

/**
 * The starts DiPO made with the climate patch live, one wall-clock stamp per line, in DiPO's files folder (it survives
 * DiPO restarts and reboots). Two recent starts mean the next start stays off; a CarPlay session that ran HEALTHY_MS
 * clears the file. A stamp later than now (the clock went back) counts as recent, as do equal stamps from two boots
 * at the same boot clock: both fail toward off. A damaged or unreadable file also reads as tripped. No Android calls,
 * so the host test runs it as is.
 */
final class CrashGuard {
    static final int STARTS = 2;
    static final long WINDOW_MS = 10 * 60 * 1000L;
    static final long HEALTHY_MS = 60 * 1000L;
    final File file;
    private final File lockFile;
    private long revision, admittedAt;
    private String recorded;
    private int keepBytes;
    private long watchedRevision;
    private byte[] watched;

    CrashGuard(File file) {
        this.file = file;
        lockFile = new File(file.getPath() + ".lock");
    }

    /** the stamps that still count at now; null when the file exists but cannot be read as stamps */
    List<Long> recent(long now) {
        List<Long> out = new ArrayList<Long>();
        if (!file.exists()) return out;
        try {
            BufferedReader in = new BufferedReader(new FileReader(file));
            try {
                String line;
                int lines = 0;
                while ((line = in.readLine()) != null) {
                    if (++lines > 64) return null;
                    line = line.trim();
                    if (line.length() == 0) continue;
                    long t = Long.parseLong(line);
                    if (t < 0) return null;
                    if (t > now || now - t < WINDOW_MS) out.add(t);
                }
            } finally {
                in.close();
            }
        } catch (Exception e) {
            return null;
        }
        return out;
    }

    // All writers hold the same lock, including the healthy-session clear. The
    // sidecar distinguishes two writers even if they wrote the same wall time.
    private RandomAccessFile lock() throws IOException {
        RandomAccessFile f = new RandomAccessFile(lockFile, "rw");
        try {
            if (f.getChannel().tryLock() == null) throw new IOException();
            return f;
        } catch (Throwable e) {
            f.close();
            throw e;
        }
    }

    private static long generation(RandomAccessFile lock) throws IOException {
        if (lock.length() == 0) return 0;
        if (lock.length() != 8) throw new IOException();
        long value = lock.readLong();
        if (value <= 0 || value == Long.MAX_VALUE) throw new IOException();
        return value;
    }

    private static void advance(RandomAccessFile lock, long next) throws IOException {
        lock.seek(0L);
        lock.writeLong(next);
    }

    /** A fresh guard object belongs to just one service instance. */
    boolean admit(long now) {
        if (now < 0) return false;
        synchronized (CrashGuard.class) {
            recorded = null;
            try {
                RandomAccessFile lease = lock();
                try {
                    long next = generation(lease) + 1L;
                    List<Long> starts = recent(now);
                    if (starts == null || starts.size() >= STARTS) return false;
                    String prior = starts.isEmpty() ? "" : starts.get(0) + "\n";
                    String history = prior + now + "\n";
                    advance(lease, next);
                    RandomAccessFile out = new RandomAccessFile(file, "rw");
                    try {
                        out.writeBytes(history);
                        out.setLength(history.length());
                    } finally {
                        out.close();
                    }
                    // Equal stamps and clock rollback still count. Neither permits early removal.
                    if (starts.isEmpty() || starts.get(0).longValue() < now) {
                        recorded = history;
                        keepBytes = prior.length();
                        admittedAt = now;
                        revision = next;
                    }
                    return true;
                } finally {
                    lease.close();
                }
            } catch (Exception e) { return false; }
        }
    }

    /** Remove precisely this service's last admission, at most once. */
    boolean release(long now) {
        synchronized (CrashGuard.class) {
            String expected = recorded;
            recorded = null;
            if (expected == null || now < admittedAt || !file.isFile() || !lockFile.isFile()) return false;
            try {
                RandomAccessFile lease = lock();
                try {
                    if (generation(lease) != revision) return false;
                    RandomAccessFile history = new RandomAccessFile(file, "rw");
                    try {
                        if (history.length() != expected.length()) return false;
                        for (int i = 0; i < expected.length(); i++)
                            if (history.read() != expected.charAt(i)) return false;
                        advance(lease, revision + 1L);
                        history.setLength(keepBytes);
                        return true;
                    } finally {
                        history.close();
                    }
                } finally {
                    lease.close();
                }
            } catch (Exception e) { return false; }
        }
    }

    /** how many stamps still count at now, for the diagnostic line; -1 when the file reads as tripped */
    int count(long now) {
        List<Long> starts = recent(now);
        return starts == null ? -1 : starts.size();
    }

    private byte[] snapshot() throws IOException {
        if (!file.exists()) return new byte[0];
        RandomAccessFile input = new RandomAccessFile(file, "r");
        try {
            if (input.length() > 2048) throw new IOException();
            byte[] bytes = new byte[(int) input.length()];
            input.readFully(bytes);
            return bytes;
        } finally {
            input.close();
        }
    }

    /** Bind the delayed check to the history seen at session start, even when blocked. */
    boolean watch() {
        synchronized (CrashGuard.class) {
            watched = null;
            try {
                RandomAccessFile lease = lock();
                try {
                    watchedRevision = generation(lease);
                    if (recent(0L) == null) return false;
                    watched = snapshot();
                    return true;
                } finally {
                    lease.close();
                }
            } catch (Exception e) { return false; }
        }
    }

    /** A CarPlay session ran HEALTHY_MS. Invalidate any outstanding short-session receipt. */
    boolean clear() {
        synchronized (CrashGuard.class) {
            byte[] expected = watched;
            watched = null;
            if (expected == null) return false;
            try {
                RandomAccessFile lease = lock();
                try {
                    if (generation(lease) != watchedRevision || !java.util.Arrays.equals(expected, snapshot())) return false;
                    recorded = null;
                    advance(lease, watchedRevision + 1L);
                    return file.delete() || !file.exists();
                } finally {
                    lease.close();
                }
            } catch (Exception e) { return false; }
        }
    }
}
