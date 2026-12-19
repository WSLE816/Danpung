package kr.danpung;

import android.os.SystemClock;
import android.os.SystemProperties;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Arrays;
import kr.danpung.dnative.DIap2Bridge;

/** The iAP2 capability is enabled only while DiPO has a reply for the requested mode. */
public final class DanpungThemeGate {
    private static final String FLAG = "/data/nemesis/danpung-control/cptheme.on";
    private static final String DIR = "/data/data/com.daudio.app.dipo/files";
    private static final String PROCESS = "com.daudio.app.dipo";
    private static final int S0 = 0, S2 = 2;
     
    static final int WHY_OK = 0, WHY_PROPERTY = 1, WHY_FLAG = 2, WHY_MARKER = 3, WHY_REPLY = 4, WHY_CONTENT = 5, WHY_READ = 6;
    static final String NOTE_PROPERTY = "sys.danpung.themegate";
    /** DiPO's libCarPlayCore binding (DCarPlayBridge): an explicit 0 is S0, the stock CarPlay layout. */
    static final String CARPLAY_PROPERTY = "sys.danpung.d.carplay";
    static final int NOTE_MAX = 99999999;
    private static int notes, noteSequence, gateSequence, firstUp = -1, firstWhy = -1;
    /** whether this process has written the property: a refusal by the setting alone does not start it */
    private static boolean noted;

    private DanpungThemeGate() { }

    public static boolean supported() {
        boolean iap2Bound = false;
        try {
            DIap2Bridge.sessionStart();
            iap2Bound = DIap2Bridge.available();
        } catch (Throwable ignored) { }
        return supported(new File(FLAG), new File(DIR), new File("/proc"), iap2Bound);
    }

    static boolean supported(File flag, File dir, File proc) {
        return supported(flag, dir, proc, true);
    }

    static boolean supported(File flag, File dir, File proc, boolean iap2Bound) {
        int why = WHY_READ;
        int mode = S0;
        boolean publish = false;
        boolean reveal = false;
        try {
            mode = requestedMode();
            if (mode == S0 || !iap2Bound || !"1".equals(SystemProperties.get(CARPLAY_PROPERTY, ""))) {
                why = WHY_PROPERTY;
                reveal = mode != S0 && !"0".equals(SystemProperties.get(CARPLAY_PROPERTY, ""));
            } else if (!gateActive(flag, dir, mode)) {
                why = WHY_FLAG;
            } else {
                publish = true;
                why = reason(flag, new File(dir, "danpung-theme.ready"),
                        new File(dir, "danpung-theme.reply"), proc, mode);
            }
        } catch (Throwable ignored) {
            why = WHY_READ;
            publish = false;
            reveal = false;
        }
        boolean ok = why == WHY_OK;
        return note(dir, flag, ok, why, publish, reveal, mode);
    }

    /**
     * 0.9.7-r4: only S2 (theme asset) answers CarPlayStartSession (0x4301). S1 (assetless VSP, developer
     * mode only) keeps the stock four wireless rows, so it never announces the capability or writes a gate.
     */
    private static int requestedMode() {
        if (!"1".equals(SystemProperties.get("persist.danpung.cp.climate", ""))) return S0;
        return "1".equals(SystemProperties.get("persist.danpung.cp.theme", "")) ? S2 : S0;
    }

    /**
     * 0 when the four-argument gate below admits, else why not. The decision is that gate's alone; this only names it.
     * A read that throws (a stale marker whose process is gone, a file DiPO withdrew between the look and the read) is
     * a refusal with reason 6, not the last step's "all three files are there".
     */
    static int reason(File flag, File ready, File reply, File proc) {
        return reason(flag, ready, reply, proc, S2);
    }

    private static int reason(File flag, File ready, File reply, File proc, int mode) {
        try {
            int why = step(flag, ready, reply);
            return supported(flag, ready, reply, proc, mode) ? WHY_OK : why == WHY_OK ? WHY_CONTENT : why;
        } catch (Throwable failed) {
            return WHY_READ;
        }
    }

    /** Which of the three files is missing, in the order the gate asks; 0 when all are there. Diagnostics only. */
    static int step(File flag, File ready, File reply) {
        return !flag.isFile() ? WHY_FLAG : !ready.isFile() ? WHY_MARKER : !reply.isFile() ? WHY_REPLY : WHY_OK;
    }

    static void note(boolean ok, int why) {
        note(new File(DIR), null, ok, why, why != WHY_PROPERTY && why != WHY_FLAG, false, S2);
    }

    static void note(File dir, boolean ok, int why) {
        note(dir, null, ok, why, why != WHY_PROPERTY && why != WHY_FLAG, false, S2);
    }

    /**
     * Publish the matching native latch before advertising the capability. Diagnostic property:
     * v1;calls;uptime ms;ok;why;first call's uptime;first call's why of this iAP2 process.
     * The native SETUP latch also requires a matching gate record. S0 leaves DiPO's files untouched.
     */
    private static synchronized boolean note(File dir, File flag, boolean ok, int why, boolean publish, boolean reveal, int mode) {
        boolean admitted = false;
        try {
            long now = SystemClock.elapsedRealtime();
            int up = now < 0 ? 0 : now > NOTE_MAX ? NOTE_MAX : (int) now;
            if (notes < 9999) notes++;
            if (firstUp < 0) {
                firstUp = up;
                firstWhy = why;
            }
            if (noteSequence >= NOTE_MAX) noteSequence = 0;
            noteSequence++;
            int written = 0;
            if (publish) {
                if (gateSequence >= 9999999) gateSequence = 0;
                gateSequence++;
                // uptimeMillis and the DiPO native reader CLOCK_MONOTONIC both exclude deep sleep.
                // Publish even when diagnostic logging is off; only wr=0|1 is diagnostic.
                written = publishGate(dir, flag, ok, why, SystemClock.uptimeMillis(), gateSequence, mode) ? 1 : 0;
                if (ok && written == 0) {
                    ok = false;
                    why = WHY_READ;
                }
            }
            admitted = ok && written == 1;
            String value = "v1;" + notes + ";" + up + ";" + (ok ? 1 : 0) + ";" + why + ";" + firstUp + ";" + firstWhy;
            if (noted || why != WHY_PROPERTY || reveal) {
                noted = true;
                try {
                    SystemProperties.set(NOTE_PROPERTY, value);
                } catch (Throwable refused) {
                    // a refused write changes nothing else
                }
            }
            DanpungLog.metric("DanpungCpLanes", "themegate v=2 seq=" + noteSequence + " up=" + up + " ok=" + (ok ? 1 : 0) + " why=" + why
                    + " n=" + notes + " up0=" + firstUp + " why0=" + firstWhy + " wr=" + written);
        } catch (Throwable ignored) {
            // diagnostics never affect the feature announcement
        }
        return admitted;
    }

    private static boolean gateActive(File flag, File dir, int mode) {
        if (flag == null) return true;
        try {
            if (mode == S0 || requestedMode() != mode || !"1".equals(SystemProperties.get(CARPLAY_PROPERTY, ""))
                    || !regular(new File(flag.getParentFile(), "cpclimate.on"))
                    || (mode == S2 ? !regular(flag) : flag.exists())
                    || "1".equals(SystemProperties.get("sys.danpung.cpc.guard", ""))
                    || "1".equals(SystemProperties.get("sys.danpung.cpstd.guard", ""))) return false;
            if (mode == S2 && ("1".equals(SystemProperties.get("sys.danpung.cptheme.guard", ""))
                    || new File(flag.getParentFile(), "cptheme.guard").isFile())) return false;
            return !new File(dir, "cpstd.guard").isFile();
        } catch (Throwable failed) {
            return false;
        }
    }

    static boolean publishGate(File dir, boolean ok, int why, long uptimeMs, int sequence) {
        return publishGate(dir, null, ok, why, uptimeMs, sequence);
    }

    static boolean publishGate(File dir, File flag, boolean ok, int why, long uptimeMs, int sequence) {
        return publishGate(dir, flag, ok, why, uptimeMs, sequence, S2);
    }

    /** Atomic 0600 record, version 1 (S2). The retired assetless S1 version 2 is never written. */
    private static boolean publishGate(File dir, File flag, boolean ok, int why, long uptimeMs, int sequence, int mode) {
        if (dir == null || uptimeMs < 0 || uptimeMs / 1000L > 9999999L || why < 0 || why > 6 || sequence <= 0 || sequence > 9999999) return false;
        if (ok != (why == WHY_OK)) return false;
        File tmp = new File(dir, "danpung-theme.gate.tmp");
        File target = new File(dir, "danpung-theme.gate");
        boolean owned = false;
        boolean targetRegularChecked = false;
        try {
            if (!gateActive(flag, dir, mode)) return false;
            if (!dir.isDirectory() || !dir.getCanonicalFile().equals(dir.getAbsoluteFile())
                    || !target.getCanonicalFile().equals(target.getAbsoluteFile())
                    || !tmp.getCanonicalFile().equals(tmp.getAbsoluteFile())) return false;
            if (target.exists() && !target.isFile()) return false;
            targetRegularChecked = true;
            if (tmp.exists() && (!tmp.isFile() || !tmp.delete())) {
                target.delete();
                return false;
            }
            if (!tmp.createNewFile()) {
                target.delete();
                return false;
            }
            owned = true;
            if (!tmp.setReadable(false, false) || !tmp.setWritable(false, false) || !tmp.setExecutable(false, false)
                    || !tmp.setReadable(true, true) || !tmp.setWritable(true, true)) {
                target.delete();
                return false;
            }
            FileOutputStream output = new FileOutputStream(tmp);
            try {
                String row = "1 " + (ok ? 1 : 0) + " " + why + " " + (uptimeMs / 1000L) + " " + sequence + "\n";
                output.write(row.getBytes("US-ASCII"));
                output.getFD().sync();
            } finally {
                output.close();
            }
            if (!gateActive(flag, dir, mode)) return false;
            if (!tmp.renameTo(target)) {
                target.delete();
                return false;
            }
            return gateActive(flag, dir, mode);
        } catch (IOException e) {
            if (targetRegularChecked) target.delete();
            return false;
        } catch (SecurityException e) {
            if (targetRegularChecked) target.delete();
            return false;
        } finally {
            if (owned) tmp.delete();
        }
    }

    /** Test hook: forget the calls counted so far. */
    static synchronized void resetNotes() {
        notes = noteSequence = gateSequence = 0;
        firstUp = firstWhy = -1;
        noted = false;
    }

    static boolean supported(File flag, File ready, File reply, File proc) throws IOException {
        return supported(flag, ready, reply, proc, S2);
    }

    private static boolean supported(File flag, File ready, File reply, File proc, int mode) throws IOException {
        if (!regular(flag) || !regular(ready) || !regular(reply)) return false;
        byte[] owner = read(ready, 16);
        int pid = 0;
        if (owner.length < 2 || owner.length > 8 || owner[0] == '0' || owner[owner.length - 1] != '\n') return false;
        for (int i = 0; i < owner.length - 1; i++) {
            if (owner[i] < '0' || owner[i] > '9') return false;
            pid = pid * 10 + owner[i] - '0';
        }
        if (pid <= 0) return false;
        byte[] name = processName(new File(proc, pid + "/cmdline"));
        if (name == null) return false;
        for (int i = 0; i < PROCESS.length(); i++) {
            if (name[i] != PROCESS.charAt(i)) return false;
        }
        if (name[PROCESS.length()] != 0) return false;
        byte[] frame = read(reply, 512);
        try {
            return validReply(frame, mode) && flag.isFile() && Arrays.equals(owner, read(ready, 16));
        } finally {
            Arrays.fill(frame, (byte) 0);
        }
    }

    private static boolean regular(File file) throws IOException {
        return file.isFile() && file.getCanonicalFile().equals(file.getAbsoluteFile());
    }

    private static byte[] processName(File file) throws IOException {
        byte[] name = new byte[PROCESS.length() + 1];
        FileInputStream input = new FileInputStream(file);
        try {
            int offset = 0;
            while (offset < name.length) {
                int count = input.read(name, offset, name.length - offset);
                if (count < 0) return null;
                offset += count;
            }
            return name;
        } finally {
            input.close();
        }
    }

    private static byte[] read(File file, int limit) throws IOException {
        FileInputStream input = new FileInputStream(file);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try {
            byte[] buffer = new byte[limit + 1];
            int count;
            while ((count = input.read(buffer, 0, Math.min(buffer.length, limit + 1 - output.size()))) > 0) {
                output.write(buffer, 0, count);
                if (output.size() > limit) throw new IOException("theme gate input exceeds its bound");
            }
            Arrays.fill(buffer, (byte) 0);
            return output.toByteArray();
        } finally {
            input.close();
        }
    }

    static boolean validReply(byte[] bytes) {
        return validReply(bytes, S2);
    }

    private static boolean validReply(byte[] bytes, int mode) {
        if (bytes.length < 6 || bytes.length > 512 || bytes[0] != 0x40 || bytes[1] != 0x40
                || u16(bytes, 2) != bytes.length || u16(bytes, 4) != 0x4301) return false;
        int position = 6;
        int fields = 0;
        while (position < bytes.length) {
            if (bytes.length - position < 4) return false;
            int size = u16(bytes, position);
            int id = u16(bytes, position + 2);
            if (size < 4 || size > bytes.length - position || id < 1 || id > 7) return false;
            int value = position + 4;
            if ((id == 1 || id == 7) && !validNested(bytes, value, position + size)) return false;
            if (id == 6 && (size != 9 || bytes[value] != '1' || bytes[value + 1] != '9'
                    || bytes[value + 2] != '.' || bytes[value + 3] != '0' || bytes[value + 4] != 0)) return false;
            int bit = 1 << id;
            if ((fields & bit) != 0) return false;
            fields |= bit;
            position += size;
        }
        return mode == S2 && fields == 0xfe;
    }

    private static boolean validNested(byte[] bytes, int pos, int end) {
        while (pos < end) {
            if (end - pos < 4) return false;
            int length = u16(bytes, pos);
            if (length < 4 || length > end - pos) return false;
            pos += length;
        }
        return true;
    }

    private static int u16(byte[] bytes, int offset) {
        return ((bytes[offset] & 0xff) << 8) | (bytes[offset + 1] & 0xff);
    }
}
