// SPDX-License-Identifier: GPL-3.0-or-later

// GUARD_MS 10 min, HEALTHY_MS 60 s), rewritten so that a clock this unit sets back (boot clock 2015) fails toward off.
package kr.danpung.cpc;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import kr.danpung.usbexisting.WirelessPolicy;

/**
 * The starts DiPO made with the climate patch live, one wall-clock stamp per line, in DiPO's files folder (it survives
 * DiPO restarts and reboots). Two recent starts mean the next start stays off; a CarPlay session that ran HEALTHY_MS
 * clears the file. A stamp later than now (the clock went back) counts as recent, as do equal stamps from two boots
 * at the same boot clock: both fail toward off. A damaged or unreadable file also reads as tripped. No Android calls,
 * so the host test runs it as is.
 */
final class CrashGuard {
    final File file;
    private final File lockFile;
    private long revision, admittedAt;
    private byte[] recorded;
    private long watchedRevision;
    private byte[] watched;

    CrashGuard(File file) {
        this.file = file;
        lockFile = new File(file.getPath() + ".lock");
    }

    // The same bounded bytes feed watch, admission and diagnostics. Never
    // re-open a history between checking it and recording a healthy receipt.
    private static ByteBuffer inspect(byte[] bytes, long now) throws IOException {
        byte[] result=WirelessPolicy.packet(730,(int)(now>>32),(int)now,0,bytes);
        if(result==null || result.length<8)throw new IOException();
        return ByteBuffer.wrap(result);
    }

    static boolean belowLimit(int count) {
        return WirelessPolicy.decide(731,count)==1;
    }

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

    private static final int ADMIT=1, RELEASE=2, WATCH=3, CLEAR=4;

    boolean admit(long now) { return apply(ADMIT, now); }
    boolean release(long now) { return apply(RELEASE, now); }
    boolean watch() { return apply(WATCH, 0); }
    boolean clear() { return apply(CLEAR, 0); }

    // Keep file and lease handles in the VM. Rust checks both revisions,
    // the complete observed bytes, admission times and release length.
    private boolean apply(int action, long now) {
        synchronized (CrashGuard.class) {
            byte[] claim = action == RELEASE ? recorded : action == CLEAR ? watched : new byte[0];
            if (action == ADMIT || action == RELEASE) recorded = null;
            else watched = null;
            if (claim == null) return false;
            try {
                if (action == RELEASE && (!file.isFile() || !lockFile.isFile())) return false;
                RandomAccessFile lease = lock();
                try {
                    long n = lease.length();
                    int length = n == 0 || n == 8 ? (int)n : -1;
                    long live = length == 8 ? lease.readLong() : 0;
                    RandomAccessFile history = action == RELEASE ? new RandomAccessFile(file, "rw") : null;
                    try {
                        byte[] raw = history == null ? snapshot() : read(history);
                        byte[] input = ByteBuffer.allocate(32 + raw.length + claim.length)
                                .putLong(live).putLong(action == RELEASE ? revision : watchedRevision)
                                .putLong(now).putLong(admittedAt).put(raw).put(claim).array();
                        byte[] result = WirelessPolicy.packet(732, action, length, raw.length, input);
                        if (result == null) return false;
                        ByteBuffer reply = ByteBuffer.wrap(result);
                        long next = reply.getLong();
                        if (action == WATCH) {
                            watchedRevision = next;
                            watched = raw;
                        } else {
                            lease.seek(0);
                            lease.writeLong(next);
                            if (action == CLEAR) {
                                recorded = null;
                                return file.delete() || !file.exists();
                            }
                            if (action == RELEASE) history.setLength(reply.getInt());
                            else {
                                byte[] bytes = new byte[reply.remaining()];
                                reply.get(bytes);
                                RandomAccessFile dest = new RandomAccessFile(file, "rw");
                                try { dest.write(bytes); dest.setLength(bytes.length); }
                                finally { dest.close(); }
                                recorded = bytes;
                                admittedAt = now;
                                revision = next;
                            }
                        }
                        return true;
                    } finally { if (history != null) history.close(); }
                } finally { lease.close(); }
            } catch (Exception e) { return false; }
        }
    }

    /** how many stamps still count at now, for the diagnostic line; -1 when the file reads as tripped */
    int count(long now) {
        try { return inspect(snapshot(),now).getInt(); }
        catch (Exception unreadable) { return -1; }
    }

    private byte[] snapshot() throws IOException {
        if (!file.exists()) return new byte[0];
        RandomAccessFile input = new RandomAccessFile(file, "r");
        try { return read(input); }
        finally { input.close(); }
    }

    private static byte[] read(RandomAccessFile input) throws IOException {
        long n = input.length();
        if (n > 2048) throw new IOException();
        byte[] bytes = new byte[(int)n];
        input.readFully(bytes);
        if (input.length() != n) throw new IOException();
        return bytes;
    }
}
