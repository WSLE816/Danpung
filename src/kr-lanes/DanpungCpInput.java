package kr.danpung;

import kr.danpung.usbexisting.WirelessPolicy;

/**
 * Bounded, structural CarPlay input observations. This class never decides whether a
 * message, lane, frame, capability or connection is accepted. Hook callers supply
 * values they already read; no OEM method, reflection, identity or text is inspected.
 * All observations are optional and failures stay inside this class.
 */
public final class DanpungCpInput {
    // Per synchronous laneOne call only: status and lengths, or three absent values.
    // No OEM object or input array is retained, and consumption removes the value.
    private static ThreadLocal<int[]> laneScratch;

    private DanpungCpInput() { }

    /** Allocate only inside laneBegin's catch boundary, never during class initialization. */
    private static synchronized ThreadLocal<int[]> scratch(boolean create) {
        if (laneScratch == null && create) laneScratch = new ThreadLocal<int[]>();
        return laneScratch;
    }

    static void record(int stage,int... fields) {
        if(!DanpungLog.metrics())return;
        String line=WirelessPolicy.cpObservation(DanpungLog.cpSequence,stage,fields);
        if(line!=null)DanpungLog.metric("DanpungCpLanes",line);
    }

    public static void submit() {
        try { DanpungIapMetric.observe(1,2); } catch(Throwable ignored) { }
    }
    public static void receive(int boundary,int objectKind,int ready) {
        try { record(2,boundary,122,objectKind,ready); } catch(Throwable ignored) { }
    }

    /** Existing iAP2 notification code/object, without inspecting the supplied object. */
    public static void iapEntry(int code, Object object) {
        try {
            if (code == 122) DanpungIapMetric.observe(2,1,122,object == null ? 0 : 3,-1);
        } catch (Throwable ignored) { }
    }

    /** Stage 3: fixed caller-defined location/reason enums only. */
    public static void stop(int at, int reason) {
        try {
            DanpungLog.cpStop(at, reason);
        } catch (Throwable ignored) { }
    }

    /** Observe an already-read nullable getter result without reading it again. */
    public static void presence(int at, int reason, Object object) {
        try {
            if (object == null) stop(at, reason);
        } catch (Throwable ignored) { }
    }

    public static void group(int items,int matches,int lanes) {
        try { record(4,items,matches,lanes); } catch(Throwable ignored) { }
    }
    public static void lane(int index,int status,int angles,int highlights) {
        try { record(5,index,status,angles,highlights); } catch(Throwable ignored) { }
    }
    static void laneRaw(int index,int status,int position,int[] angles,int first,int na,
                        int[] highlights,int marked,int nh,boolean ok) {
        try {
            if(!DanpungLog.metrics())return;
            int[] row = {index,status,position,na,0,0,0,nh,0,0,0,ok?1:0,0,0};
            row[12] = copyAngles(angles, first, na, row, 4);
            row[13] = copyAngles(highlights, marked, nh, row, 8);
            record(11,row);
        } catch(Throwable ignored) { }
    }

    private static int copyAngles(int[] values,int first,int count,int[] row,int at) {
        if(values == null || first < 0 || first >= values.length || count <= 0) return 0;
        int n = Math.min(Math.min(count,3),values.length-first);
        System.arraycopy(values,first,row,at,n);
        return n;
    }

    public static void turnDecision(int comp,int index,int kind,int inIcon,int outIcon,int why) {
        try { record(15,comp,index,kind,inIcon,outIcon,why); } catch(Throwable ignored) { }
    }

    /** Called after the existing capability group additions completed. */
    public static void capBuilt(int effective) {
        try { DanpungIapMetric.observe(1,1,effective); } catch (Throwable ignored) { }
    }

    public static void capOff() { capBuilt(0); }

    public static void applyEntry(Object nav, Object message) {
        try {
            receive(3, message == null ? 0 : 3, nav == null ? 0 : 4);
            if (nav == null) stop(3, 3);
            else if (message == null) stop(3, 1);
        } catch (Throwable ignored) { }
    }

    /** Existing item/match counters and final getter result; only its length is read. */
    public static void groupObserved(int items, int matches, Object[] lanes) {
        try {
            group(items, matches, lanes == null ? -1 : lanes.length);
        } catch (Throwable ignored) { }
    }

    /** Reset immediately before each original laneOne call, including early returns. */
    public static void laneBegin() {
        try {
            ThreadLocal<int[]> local = scratch(true);
            local.remove();
            local.set(new int[] {-1, -1, -1});
        } catch (Throwable ignored) { }
    }

    /**
     * Capture only numeric scalars from the original laneOne locals. An unpaired
     * call cannot create a pending observation. Computing a new value before set()
     * also keeps an interrupted capture from exposing a partially updated summary.
     */
    public static void laneData(int[] angles, int[] highlights, int status) {
        try {
            ThreadLocal<int[]> local = scratch(false);
            if (local == null || local.get() == null) return;
            local.set(new int[] {status, angles==null?-1:angles.length, highlights==null?-1:highlights.length});
        } catch (Throwable ignored) { }
    }

    /** Consume once immediately after laneOne returns, using the caller's ordinal. */
    public static void laneEmit(int index) {
        try {
            ThreadLocal<int[]> local = scratch(false);
            if (local == null) return;
            int[] value = local.get();
            local.remove();
            if (value != null) lane(index, value[0], value[1], value[2]);
        } catch (Throwable ignored) { }
    }

    public static void frameBytes(byte[] bytes, int gate) {
        try {
            if(!DanpungLog.metrics())return;
            String line=kr.danpung.dnative.DLanesCodec.observation(DanpungLog.cpSequence,bytes,gate);
            if(line!=null)DanpungLog.metric("DanpungCpLanes",line);
        } catch (Throwable ignored) { }
    }
}
