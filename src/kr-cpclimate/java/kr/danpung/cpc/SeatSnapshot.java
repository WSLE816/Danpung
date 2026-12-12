// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.cpc;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.Map;

/** Bounded numeric evidence from the two VS lanes, independent of USB recording. */
final class SeatSnapshot {
    static final String FILE = "danpung-cpc.seats";
    static final int[] IIDS = {1026,1027,1030,1031,1034,1035,1038,1039,1042,1043,1046,1047,571};
    private static final int[] BITS = {15,16,18,19,20,21,17};
    private static SeatSnapshot active;
    private final File dir;
    private final int generation, mask, steps;
    // raw/level/on은 레거시 Java 판독 전용이었다. DCore 경로에서는 늘 -1이며 파일 형식(v=1)만 유지한다.
    private final int[] max = unknown(7), raw = unknown(5), level = unknown(7), on = unknown(7);
    private final int[] subscriptions = new int[2];
    private int[] sent = unknown(IIDS.length);
    private int lastIid = -1, lastWrite = -1, writes, lastLane = -1, ok = -1, sends;
    private String saved;
    private boolean rotate = true;

    private SeatSnapshot(File dir, VehicleState state) {
        this.dir = dir;
        generation = state.sessionGen;
        mask = state.themeOnly ? 0 : state.climateMask;
        steps = state.climateSteps;
        for (int i=0;i<BITS.length;i++)
            if ((mask & (1<<BITS[i]))!=0) max[i]=CpClimateCatalog.levelMaximum(steps,IIDS[i*2]);
    }

    static synchronized SeatSnapshot begin(File dir, VehicleState state) {
        active = dir == null ? null : new SeatSnapshot(dir,state);
        if (active!=null) active.save();
        return active;
    }

    private static int[] unknown(int n) {
        int[] result = new int[n];
        Arrays.fill(result,-1);
        return result;
    }

    static int index(long iid) {
        for (int i=0;i<IIDS.length;i++) if (iid==IIDS[i]) return i;
        return -1;
    }

    private static int number(Object value) {
        if (value instanceof Boolean) return (Boolean)value ? 1 : 0;
        if (value instanceof Long && (Long)value >= 0 && (Long)value <= 3) return ((Long)value).intValue();
        return -1;
    }

    synchronized void register(int lane, int bits) {
        subscriptions[lane] |= bits;
        save();
    }

    synchronized void write(long iid,Object value) {
        lastIid=(int)iid;
        lastWrite=number(value);
        if (writes<999999) writes++;
        save();
    }

    static int[] sentValues(Map<Object,Object> changed) {
        int[] values=unknown(IIDS.length);
        for(int i=0;i<IIDS.length;i++) values[i]=number(changed.get((long)IIDS[i]));
        return values;
    }

    synchronized void delivery(int lane, int[] values) {
        lastLane=lane;
        ok=lane>=0 ? 1 : 0;
        if(sends<999999) sends++;
        sent=values;
        save();
    }

    private static String csv(int... fields) {
        StringBuilder b=new StringBuilder();
        for(int v:fields) {
            if(b.length()!=0) b.append(',');
            b.append(v);
        }
        return b.toString();
    }

    // Only accept ordinary files in the application's own directory. File.exists()
    // alone would mistake a dangling symlink for an unused name on KitKat.
    private static boolean safe(File f) throws IOException {
        if (!f.getCanonicalFile().equals(f.getAbsoluteFile())) return false;
        if (f.exists()) return f.isFile();
        String[] names=f.getParentFile().list();
        return names!=null && !Arrays.asList(names).contains(f.getName());
    }

    private void save() {
        String data="v=1\ngen="+generation+"\nmask="+mask+"\nsteps="+steps
                +"\nmax="+csv(max)+"\nsub0="+subscriptions[0]+"\nsub1="+subscriptions[1]
                +"\nwrite="+csv(lastIid,lastWrite,writes)+"\nraw="+csv(raw)+"\nlevel="+csv(level)
                +"\non="+csv(on)+"\ntx="+csv(lastLane,ok,sends)+"\nsent="+csv(sent)+"\n";
        if (data.equals(saved)) return;
        synchronized (SeatSnapshot.class) {
            if (active!=this) return;
            try {
                File parent=dir.getCanonicalFile();
                if (!parent.equals(dir.getAbsoluteFile())) return;
                File to=new File(parent,FILE), previous=new File(parent,FILE+".prev"), tmp=new File(parent,FILE+".tmp");
                if (!safe(to) || !safe(tmp) || (rotate && !safe(previous))) return;
                if (tmp.exists() && !tmp.delete()) return;
                if (!tmp.createNewFile()) return;
                try {
                    if (!tmp.setReadable(false,false) || !tmp.setWritable(false,false) || !tmp.setExecutable(false,false)
                            || !tmp.setReadable(true,true) || !tmp.setWritable(true,true)) return;
                    FileOutputStream stream=new FileOutputStream(tmp);
                    try { stream.write(data.getBytes("US-ASCII")); }
                    finally { stream.close(); }
                    if (rotate && to.exists() && !to.renameTo(previous)) return;
                    if (tmp.renameTo(to)) { saved=data; rotate=false; }
                } finally {
                    tmp.delete();
                }
            } catch (IOException unavailable) {
                // A later event retries. Climate control is independent of diagnostic storage.
            } catch (SecurityException unavailable) { }
        }
    }
}
