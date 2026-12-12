package kr.danpung.usbexisting;

import android.content.Context;
import android.util.Log;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;

/** App-private, fixed-size diagnostic for the external AP JNI handoff. No network data enters this API. */
final class IapNativeHealth {
    private static final String PREFIX = "danpung-iap-native.";
    static final int REJECTED = 1, MISSING_BINDING = 2, ADAPTER_FAILURE = 3;
    private static int active;
    private static boolean keepPending;

    static String generation() {
        try {
            String value=(String)Class.forName("android.os.SystemProperties")
                    .getMethod("get",String.class).invoke(null,"sys.danpung.native.gen");
            if(value != null && value.matches("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}")) return value;
        } catch (Exception unavailable) { }
        return "unknown";
    }

    static File directory(Object owner) {
        try {
            return owner instanceof Context ? ((Context)owner).getFilesDir() : null;
        } catch (RuntimeException unavailable) { return null; }
    }

    private static synchronized boolean write(File dir, String suffix, int code, String generation) {
        if (dir == null) return false;
        try {
            File parent = dir.getCanonicalFile();
            File tmp = new File(parent, PREFIX + "tmp");
            File record = new File(parent, PREFIX + suffix);
            if (!tmp.getCanonicalFile().equals(tmp.getAbsoluteFile()) ||
                    !record.getCanonicalFile().equals(record.getAbsoluteFile())) return false;
            FileOutputStream out = new FileOutputStream(tmp);
            try {
                out.write(("v2 " + generation + " " + code + "\n").getBytes("US-ASCII"));
                if ("fault".equals(suffix)) out.getFD().sync();
            } finally { out.close(); }
            return tmp.renameTo(record);
        } catch (IOException e) {
            return false;
        } catch (SecurityException e) {
            return false;
        }
    }

    /* The journal has its own lock. Concurrent handoffs share one outstanding marker. */
    static synchronized void begin(File dir, String gen) {
        if (++active > 1) return;
        keepPending=false;
        try {
            if (dir != null) {
                File pending = new File(dir, PREFIX + "pending");
                if (pending.isFile() && !pending.renameTo(new File(dir, PREFIX + "interrupted")))
                    Log.w("DanpungNative", "iap2 previous handoff unresolved");
            }
        } catch (SecurityException unavailable) { Log.w("DanpungNative", "iap2 journal unavailable"); }
        if (!write(dir, "pending", 1, gen)) Log.w("DanpungNative", "iap2 journal unavailable");
    }

    static int classify(Throwable error) {
        Throwable cause = error instanceof java.lang.reflect.InvocationTargetException ? error.getCause() : error;
        if (cause instanceof LinkageError || cause instanceof NoSuchMethodException ||
                cause instanceof ClassNotFoundException) return MISSING_BINDING;
        return ADAPTER_FAILURE;
    }

    static boolean fault(File dir, int reason, String gen) {
        if (write(dir, "fault", reason, gen)) return true;
        Log.w("DanpungNative", "iap2 journal unavailable");
        return false;
    }

    static synchronized void abandon() {
        if (active > 0) --active;
        keepPending=true;
    }

    static synchronized void end(File dir, int reason, String gen) {
        if (reason != 0 && !fault(dir, reason, gen)) keepPending=true;
        if (active > 0) --active;
        if (dir == null || active != 0 || keepPending) return;
        try {
            File pending = new File(dir, PREFIX + "pending");
            if (pending.exists() && !pending.delete()) Log.w("DanpungNative", "iap2 journal unavailable");
        } catch (SecurityException unavailable) { Log.w("DanpungNative", "iap2 journal unavailable"); }
    }
}
