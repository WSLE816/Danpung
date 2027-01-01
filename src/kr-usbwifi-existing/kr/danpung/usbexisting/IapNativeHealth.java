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
    private static final int[] STATE=new int[2];
    private static long step(int event){return WirelessPolicy.evaluate(865,event,0,0,STATE,0,0);}

    static String generation() {
        try {
            String value=(String)Class.forName("android.os.SystemProperties")
                    .getMethod("get",String.class).invoke(null,"sys.danpung.native.gen");
            if(value!=null)return value;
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
            byte[] recordBytes=WirelessPolicy.packet(865,code,0,0,generation.getBytes("US-ASCII"));
            if(recordBytes==null)return false;
            File parent = dir.getCanonicalFile();
            File tmp = new File(parent, PREFIX + "tmp");
            File record = new File(parent, PREFIX + suffix);
            if (!tmp.getCanonicalFile().equals(tmp.getAbsoluteFile()) ||
                    !record.getCanonicalFile().equals(record.getAbsoluteFile())) return false;
            FileOutputStream out = new FileOutputStream(tmp);
            try {
                out.write(recordBytes);
                if ("fault".equals(suffix)) out.getFD().sync();
            } finally { out.close(); }
            return tmp.renameTo(record);
        } catch (IOException | SecurityException e) {
            return false;
        }
    }

    /* The journal has its own lock. Concurrent handoffs share one outstanding marker. */
    static synchronized void begin(File dir, String gen) {
        if(step(1)!=1)return;
        try {
            if (dir != null) {
                File pending = new File(dir, PREFIX + "pending");
                if (pending.isFile() && !pending.renameTo(new File(dir, PREFIX + "interrupted"))) {
                    step(4);
                    Log.w("DanpungNative","iap2 previous handoff unresolved");
                    return;
                }
                if(write(dir,"pending",1,gen))return;
            }
        } catch (SecurityException unavailable) { }
        step(4);
        Log.w("DanpungNative","iap2 journal unavailable");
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

    static synchronized void abandon() { step(3); }

    static synchronized void end(File dir, int reason, String gen) {
        if(step(reason==0||fault(dir,reason,gen)?2:3)!=2||dir==null)return;
        try {
            File pending = new File(dir, PREFIX + "pending");
            if (pending.exists() && !pending.delete()) Log.w("DanpungNative", "iap2 journal unavailable");
        } catch (SecurityException unavailable) { Log.w("DanpungNative", "iap2 journal unavailable"); }
    }
}
