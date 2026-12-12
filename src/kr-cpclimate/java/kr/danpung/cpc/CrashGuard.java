// SPDX-License-Identifier: GPL-3.0-or-later

// GUARD_MS 10 min, HEALTHY_MS 60 s), rewritten so that a clock this unit sets back (boot clock 2015) fails toward off.
package kr.danpung.cpc;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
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
    static final int KEEP = 8;

    final File file;

    CrashGuard(File file) {
        this.file = file;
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

    /** true when this start may turn the climate on; it is then recorded. False when tripped or not recordable. */
    boolean admit(long now) {
        List<Long> starts = recent(now);
        if (starts == null || starts.size() >= STARTS) return false;
        starts.add(now);
        while (starts.size() > KEEP) starts.remove(0);
        try {
            FileWriter w = new FileWriter(file);
            try {
                for (Long t : starts) w.write(t + "\n");
            } finally {
                w.close();
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** how many stamps still count at now, for the diagnostic line; -1 when the file reads as tripped */
    int count(long now) {
        List<Long> starts = recent(now);
        return starts == null ? -1 : starts.size();
    }

    boolean admitFresh(long now) {
        try {
            FileWriter w = new FileWriter(file);
            try {
                w.write(now + "\n");
            } finally {
                w.close();
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** a CarPlay session ran HEALTHY_MS: the earlier starts no longer count */
    boolean clear() {
        return file.delete() || !file.exists();
    }
}
