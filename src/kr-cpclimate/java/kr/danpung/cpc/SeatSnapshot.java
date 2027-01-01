// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.cpc;

import java.io.File;
import kr.danpung.dnative.NativeFiles;
import java.io.IOException;
import java.util.Arrays;
import java.util.Map;
import kr.danpung.dnative.DCarPlayBridge;

/** Bounded numeric evidence from the two VS lanes, independent of USB recording. */
final class SeatSnapshot {
    static final String FILE = "danpung-cpc.seats";
    private static SeatSnapshot active;
    private final File dir;
    private final int[] row = new int[37];
    private byte[] saved;

    private SeatSnapshot(File dir, VehicleState state) {
        this.dir=dir;
        row[0]=state.sessionGen;
        row[1]=state.climateMask;
        row[2]=state.climateSteps;
    }

    static synchronized SeatSnapshot begin(File dir, VehicleState state) {
        active = dir == null ? null : new SeatSnapshot(dir,state);
        if (active!=null) active.sample(0,state.themeOnly ? 1 : 0,0,0,0);
        return active;
    }

    static int index(long iid) {
        return DCarPlayBridge.vehicle(83,0,0,0,null,iid,0);
    }

    synchronized void register(int lane, int bits) {
        sample(1,lane,bits,0,0);
    }

    synchronized void write(long iid,Object value) {
        sample(2,0,DCoreCpMap.type(value),iid,DCoreCpMap.raw(value));
    }

    // The native response overwrites the first 14 words with 13 readings
    // and a retry mask. Only a confirmed delivery updates the saved frame.
    static String report(Map<?,?> changed, int[] row) {
        int at = 0;
        for (Object key : changed.keySet()) {
            Long iid = OpackCodec.asLong(key);
            if (iid == null || index(iid) < 0) continue;
            if (at > row.length - 4) return null;
            row[at] = iid.intValue();
            DCoreCpMap.capture(changed, key, row, at+1);
            at += 4;
        }
        return at == 0 ? null : DCarPlayBridge.vehicleReport(9, row);
    }

    synchronized void delivery(int lane, int[] values) {
        if (values==null || values.length!=13) return;
        System.arraycopy(values,0,row,24,values.length);
        sample(3,lane,0,0,0);
    }

    private void sample(int event,int lane,int value,long iid,long raw) {
        if (DCarPlayBridge.vehicle(99,event,lane,value,row,iid,raw)!=1) return;
        byte[] data=new byte[384];
        int n=DCarPlayBridge.vehicleFrame(5,data,0,data.length,row,0);
        if (n<=0 || Arrays.equals(data,saved)) return;
        synchronized (SeatSnapshot.class) {
            if (active==this && publish(dir,FILE,FILE+".tmp",saved==null,data,n)) saved=data;
        }
    }

    /** Caller holds the lock for this file. */
    static boolean publish(File dir,String name,String temp,boolean rotate,byte[] data,int n) {
        if (n<=0) return false;
        try {
            return NativeFiles.Store.publish(dir,name,temp,rotate?name+".prev":null,data,n,false);
        } catch (IOException | SecurityException unavailable) { return false; }
    }
}
