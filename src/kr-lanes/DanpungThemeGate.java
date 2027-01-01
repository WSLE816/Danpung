package kr.danpung;

import kr.danpung.dnative.NativeFiles;
import android.os.SystemClock;
import android.os.SystemProperties;
import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import kr.danpung.dnative.DIap2Bridge;
import kr.danpung.usbexisting.WirelessPolicy;

/** The iAP2 capability is enabled only while DiPO has a reply for the requested mode. */
public final class DanpungThemeGate {
    private static final String FLAG = "/data/nemesis/danpung-control/cptheme.on";
    private static final String DIR = "/data/data/com.daudio.app.dipo/files";
    private static final int S0 = 0;
     
    static final int WHY_OK = 0, WHY_PROPERTY = 1, WHY_FLAG = 2, WHY_MARKER = 3, WHY_REPLY = 4, WHY_CONTENT = 5, WHY_READ = 6;
    static final String NOTE_PROPERTY = "sys.danpung.themegate";
    /** DiPO's libCarPlayCore binding (DCarPlayBridge): an explicit 0 is S0, the stock CarPlay layout. */
    static final String CARPLAY_PROPERTY = "sys.danpung.d.carplay";
    // Counter and publication state plus two bounded ASCII diagnostic lines.
    private static final int[] report = new int[64];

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
        int why=WHY_READ, mode=S0, pid=0;
        boolean publish=false, reveal=false;
        try {
            mode=requestedMode();
            String rail=SystemProperties.get(CARPLAY_PROPERTY,"");
            int plan=policy(611,mode,iap2Bound ? 1 : 0,"1".equals(rail) ? 1 : "0".equals(rail) ? 0 : -1);
            if (plan!=2) {
                why=WHY_PROPERTY;
                reveal=plan==1;
            } else if (!gateActive(flag,dir,mode)) why=WHY_FLAG;
            else {
                publish=true;
                int result=publisher(flag,new File(dir,"danpung-theme.ready"),
                        new File(dir,"danpung-theme.reply"),proc,mode);
                if (result>0) { pid=result; why=WHY_OK; } else why=-result;
            }
        } catch (Throwable failed) {
            why=WHY_READ;
        }
        return note(dir,flag,why==WHY_OK,why,publish,reveal,mode,proc,pid);
    }

    private static int policy(int op,int a,int b,int c) {
        return WirelessPolicy.decide(op,a,b,c);
    }

    private static int requestedMode() {
        return policy(610,"1".equals(SystemProperties.get("persist.danpung.cp.climate","")) ? 1 : 0,
                "1".equals(SystemProperties.get("persist.danpung.cp.theme","")) ? 1 : 0,0);
    }

    private static int step(File flag, File ready, File reply) {
        return policy(613,flag.isFile() ? 1 : 0,ready.isFile() ? 1 : 0,reply.isFile() ? 1 : 0);
    }

    /**
     * Publish the matching native latch before advertising the capability. Diagnostic property:
     * v1;calls;uptime ms;ok;why;first call's uptime;first call's why of this iAP2 process.
     * The native SETUP latch also requires a matching gate record. S0 leaves DiPO's files untouched.
     */
    private static synchronized boolean note(File dir,File flag,boolean ok,int why,boolean publish,
                                             boolean reveal,int mode,File proc,int pid) {
        boolean admitted=false;
        try {
            int seq=(int)WirelessPolicy.evaluate(82,why,publish ? 1 : 0,0,report,SystemClock.elapsedRealtime(),0);
            if (seq<0) return false;
            // File time is CLOCK_MONOTONIC, diagnostics use elapsedRealtime.
            int written=publish && publishGate(dir,flag,ok,why,SystemClock.uptimeMillis(),seq,mode,proc,pid) ? 1 : 0;
            int n=(int)WirelessPolicy.evaluate(83,ok ? 1 : 0,written,reveal ? 1 : 0,report,0,0);
            if (n<=0) return false;
            admitted=report[8]==1;
            String pair=new String(bytes(report,9,n),"US-ASCII");
            int boundary=pair.indexOf('\n');
            if (boundary>0) {
                try { SystemProperties.set(NOTE_PROPERTY,pair.substring(0,boundary)); }
                catch (Throwable refused) { /* independent observation */ }
            }
            // Only publish the line returned by the native formatter.
            if (DanpungIapMetric.enabled(true)) android.util.Log.i("DanpungCpLanes", pair.substring(boundary+1));
        } catch (Throwable ignored) { /* A diagnostic failure is not an announcement. */ }
        return admitted;
    }

    private static byte[] bytes(int[] words,int start,int n) {
        byte[] data=new byte[n];
        for (int i=0;i<n;i++) data[i]=(byte)(words[start+(i>>>2)]>>>((i&3)<<3));
        return data;
    }

    private static boolean gateActive(File flag, File dir, int mode) {
        if (flag==null) return true;
        try {
            int facts=("1".equals(SystemProperties.get(CARPLAY_PROPERTY,"")) ? 1 : 0)
                    | (regular(new File(flag.getParentFile(),"cpclimate.on")) ? 2 : 0)
                    | (regular(flag) ? 4 : 0)
                    | ("1".equals(SystemProperties.get("sys.danpung.cpc.guard","")) ? 8 : 0)
                    | ("1".equals(SystemProperties.get("sys.danpung.cpstd.guard","")) ? 16 : 0)
                    | ("1".equals(SystemProperties.get("sys.danpung.cptheme.guard","")) ? 32 : 0)
                    | (new File(flag.getParentFile(),"cptheme.guard").isFile() ? 64 : 0)
                    | (new File(dir,"cpstd.guard").isFile() ? 128 : 0);
            return policy(612,mode,requestedMode(),facts)==1;
        } catch (Throwable failed) { return false; }
    }

    private static boolean sameOwner(File flag,File dir,int mode,File proc,int pid,boolean ok) {
        if (!gateActive(flag,dir,mode)) return false;
        return !ok || (proc!=null && pid>0 && publisher(flag,new File(dir,"danpung-theme.ready"),
                new File(dir,"danpung-theme.reply"),proc,mode)==pid);
    }

    /** Atomic 0600 record, version 1 (S2). The retired assetless S1 version 2 is never written. */
    private static boolean publishGate(File dir,File flag,boolean ok,int why,long uptimeMs,int sequence,
                                       int mode,File proc,int pid) {
        if (dir==null) return false;
        int[] row=new int[8];
        int n=(int)WirelessPolicy.evaluate(84,ok ? 1 : 0,why,sequence,row,uptimeMs,0);
        if (n<=0) return false;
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
            if (!NativeFiles.Store.privateMode(tmp)) {
                target.delete();
                return false;
            }
            NativeFiles.Store.write(tmp,bytes(row,1,n),true);
            // A publication can outlive the DiPO process. Recheck ownership around rename.
            if (sameOwner(flag,dir,mode,proc,pid,ok) && tmp.renameTo(target)
                    && sameOwner(flag,dir,mode,proc,pid,ok)) return true;
            target.delete();
            return false;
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
        Arrays.fill(report,0);
    }

    /** Positive validated owner or the negative diagnostic reason. Never return zero. */
    private static int publisher(File flag,File ready,File reply,File proc,int mode) {
        try {
            int absent=step(flag,ready,reply);
            if (absent!=WHY_OK) return absent>0 ? -absent : -WHY_READ;
            if (!regular(flag) || !regular(ready) || !regular(reply)) return -WHY_CONTENT;
            byte[] owner=NativeFiles.recordBytes(ready,16);
            int pid=(int)WirelessPolicy.themeRecord(44,owner,mode,0);
            if (pid<=0) return -WHY_CONTENT;
            byte[] name=NativeFiles.prefix(new File(proc,pid+"/cmdline"),32);
            try {
                if (WirelessPolicy.themeRecord(870,name,mode,0)!=1) return -WHY_CONTENT;
            } finally { Arrays.fill(name,(byte)0); }
            byte[] frame=NativeFiles.recordBytes(reply,512);
            try {
                return validReply(frame,mode) && regular(flag) && regular(ready)
                        && Arrays.equals(owner,NativeFiles.recordBytes(ready,16)) ? pid : -WHY_CONTENT;
            } finally { Arrays.fill(frame,(byte)0); }
        } catch (Throwable failed) { return -WHY_READ; }
    }

    private static boolean regular(File file) throws IOException {
        return file.isFile() && file.getCanonicalFile().equals(file.getAbsoluteFile());
    }

    private static boolean validReply(byte[] bytes, int mode) {
        return WirelessPolicy.themeRecord(40, bytes, mode, 0) == 1;
    }
}
