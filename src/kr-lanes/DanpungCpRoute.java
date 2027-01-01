package kr.danpung;

import android.os.SystemClock;
import kr.danpung.usbexisting.WirelessPolicy;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicReferenceArray;

public final class DanpungCpRoute {
    static final int MAX_ITEMS=256;
    private static final int MAX_REJECTED=16, FAILED=Integer.MIN_VALUE;
    private static final int[] unknownState=new int[50];
    // One native state per 0x5201, 0x5202 and 0x5204 message family.
    private static final int[][] samples=new int[3][248];

    private DanpungCpRoute() { }

    public static synchronized void reset() {
        java.util.Arrays.fill(unknownState,0);
        for (int[] s:samples) java.util.Arrays.fill(s,0);
    }

    /** LaneGuidanceInformation (0x5204) item group, before DiPO's own lane parse (DanpungCpLaneSet.collect). */
    public static synchronized void laneGuidance(Object group) {
        try {
            if (DanpungLog.on() && group != null) record(9, group);
        } catch (Throwable ignored) { }
    }

    /** RouteGuidanceUpdate (0x5201), the object DiPO is about to parse. */
    public static synchronized void route(Object message) {
        try {
            if (DanpungLog.on()) record(7,message);
        } catch (Throwable ignored) { }
    }

    /** RouteGuidanceManeuverUpdate (0x5202). */
    public static synchronized void maneuver(Object message) {
        try {
            if (DanpungLog.on()) record(8,message);
        } catch (Throwable ignored) { }
    }

    /** RejectedParameterByAppleDevice, in the iAP2 process. */
    public static void rejected(Object message) {
        try {
            if (DanpungIapMetric.enabled(false)) rejectedRecord(message);
        } catch (Throwable ignored) { }
    }

    // The packet API has a fixed signature for each name. One getter has
    // an int index. Always invoke the getter on this event's OEM object.
    private static final AtomicReferenceArray<Method> GETTERS = new AtomicReferenceArray<Method>(32);
    private static final Object[] NO_ARGS = new Object[0];
    // Only immutable, common indexes. Never cache the cursor or its result.
    private static final Object[][] INDEXES = new Object[32][1];
    static {
        for (int i=0;i<INDEXES.length;i++) INDEXES[i][0]=Integer.valueOf(i);
    }

    private static Method getter(Object target, String name) throws Exception {
        Class<?> type = target.getClass();
        int hash = name.hashCode();
        int slot = (hash ^ (hash >>> 3)) & (GETTERS.length() - 1);
        Method method = GETTERS.get(slot);
        if (method == null || method.getDeclaringClass() != type || !name.equals(method.getName())) {
            method = "getObjItem".equals(name) ? type.getMethod(name, Integer.TYPE) : type.getMethod(name);
            method.setAccessible(true);
            GETTERS.set(slot, method);
        }
        return method;
    }

    static Object call(Object target, String name) throws Exception {
        return getter(target, name).invoke(target, NO_ARGS);
    }

    static Object item(Object group, int position) throws Exception {
        Object[] args=position>=0 && position<INDEXES.length ? INDEXES[position] : new Object[]{Integer.valueOf(position)};
        return getter(group, "getObjItem").invoke(group,args);
    }

    static int number(Object target, String name) throws Exception {
        return ((Integer) call(target, name)).intValue();
    }

    // Immutable access policy only. OEM cursors and values stay call-local.
    private static final int WIDTH=22;
    private static volatile int[] readTable;

    private static int[] readers() {
        int[] plan=readTable;
        if (plan==null) {
            plan=new int[11*WIDTH];
            if (WirelessPolicy.evaluate(591,0,0,0,plan,0,0)!=1) return null;
            readTable=plan;
        }
        return plan;
    }

    private static int reader(int[] plan, int row, int id) {
        return plan[row*WIDTH+(id>=0 && id<WIDTH ? id : WIDTH-1)];
    }

    private static boolean accepts(int word, int tag) {
        return tag>=0 && tag<11 && (word&(1<<tag))!=0;
    }

    static boolean integerType(int type) {
        int[] plan=readers();
        return plan!=null && accepts(reader(plan,7,0),type);
    }

    /** The first value of an integer item, or FAILED. Checks the type first: the wrong getter logs in the OEM class. */
    private static int value(Object item, int type) {
        try {
            if (!integerType(type)) return FAILED;
            int[] values = (int[]) call(item, "getItemIntArray");
            if (values == null || values.length < 1) return FAILED;
            return values[0];
        } catch (Throwable ignored) {
            return FAILED;
        }
    }

    /** True if any item in getItemGroup() carries targetId (even if malformed). Never throws. */
    static boolean hasItem(Object message, int targetId) {
        if (message == null) return false;
        try {
            Object group = call(message, "getItemGroup");
            if (group == null) return false;
            int count = number(group, "getItemCnt");
            if (count <= 0 || count > MAX_ITEMS) return false;
            for (int i = 0; i < count; i++) {
                Object entry = item(group, i);
                if (entry != null && number(entry, "getItemId") == targetId) return true;
            }
            return false;
        } catch (Throwable ignored) {
            return false;
        }
    }

    // Null result is an invalid envelope. An absent slot in a valid envelope
    // is a real omission. OEM getObjItem may return the same mutable cursor.
    static int[][] selectors(Object message, int target) {
        int[][] result = new int[2][];
        if (message == null) return null;
        try {
            Object group=call(message,"getItemGroup");
            int n=number(group,"getItemCnt"), seen=0;
            if (n<=0 || n>MAX_ITEMS) return null;
            int[] plan=readers();
            if (plan==null) return null;
            for (int i=0;i<n;i++) {
                Object entry=item(group,i);
                if (entry==null) continue;
                int id=number(entry,"getItemId");
                if (id!=0 && id!=target) continue;
                int kind=number(entry,"getItemParamType");
                if (!accepts(reader(plan,6,id),kind)) return null;
                int[] values=(int[])call(entry,"getItemIntArray");
                if (values==null || values.length>MAX_ITEMS) return null;
                int[] captured=values.clone();
                int slot=(int)WirelessPolicy.evaluate(590,id,kind,target,captured,seen,1);
                if (slot<0 || slot>=result.length) return null;
                seen|=1<<slot;
                result[slot]=captured;
            }
            return result;
        } catch (Throwable unreadable) { return null; }
    }

    static int[] itemInts(Object message, int targetId) {
        int[][] selection=selectors(message,targetId);
        return selection==null ? null : selection[targetId==0?0:1];
    }

    // All scalar ranges, duplicate handling and per-field validity are native.
    // The VM keeps the sole text value to compare with the current stock field.
    static String fields(Object message,int mode,int target,int[] out) {
        String text=null;
        if (message==null) return null;
        try {
            Object group=call(message,"getItemGroup");
            int n=number(group,"getItemCnt");
            if (n<=0 || n>MAX_ITEMS) return null;
            int[] plan=readers();
            if (plan==null) { java.util.Arrays.fill(out,0,3,-2); return null; }
            for (int i=0;i<n;i++) {
                Object entry=item(group,i);
                if (entry==null) continue;
                int id=number(entry,"getItemId");
                if (mode==0 && id!=target) continue;
                int reader=reader(plan,mode,id);
                if (reader==0) continue;
                int type=-1, length=-1, value=0;
                try {
                    if (reader>0) type=number(entry,"getItemParamType");
                    if (accepts(reader,type)) {
                        if ((reader&2048)==0) {
                            int[] array=(int[])call(entry,"getItemIntArray");
                            length=array.length;
                            if (length==1) value=array[0];
                        } else {
                            String[] array=(String[])call(entry,"getItemStringArray");
                            length=array.length;
                            if (length==1) text=array[0];
                        }
                    }
                } catch (Throwable malformed) { length=-1; }
                if (WirelessPolicy.evaluate(592,mode,id,type,out,value,length)!=1) {
                    java.util.Arrays.fill(out,0,3,-2);
                    return null;
                }
            }
        } catch (Throwable truncated) {
            if (WirelessPolicy.evaluate(592,4,0,0,out,0,0)!=1) java.util.Arrays.fill(out,0,3,-2);
        }
        return (out[3]&4)==0?text:null;
    }

    static int uniqueItemInt(Object message, int targetId, int maximum) {
        if (maximum<0 || message==null) return -1;
        int[] out={-1,-1,-1,0,maximum};
        fields(message,0,targetId,out);
        return out[0];
    }

    static final int CONSISTENT = 1, COARSE = 2, ROUNDED = 4, OVER = 8, INVALID = 16;

    static long decimal(String raw) {
        if (raw == null) return -1;
        String text = raw.trim();
        if (text.length() > 16) return -1;
        int[] units = new int[text.length()];
        for (int i = 0; i < units.length; i++) units[i] = text.charAt(i);
        return WirelessPolicy.evaluate(1, 0, 0, 0, units, 0, 0);
    }

    static long freshDisplayDecimal(Object message, Object expectedStr) {
        String raw=fields(message,3,0,new int[]{-1,-1,-1,0,0});
        return raw!=null && (expectedStr==null || raw.equals(expectedStr)) ? decimal(raw) : -1;
    }

    static boolean hasFreshDisplayDistance(Object message, Object expectedStr) {
        return freshDisplayDecimal(message, expectedStr) >= 0;
    }

    private static boolean displayPair(Object message,Object expected,int unit,int exact,int check) {
        int[] out={-1,-1,-1,0,0};
        String raw=fields(message,5,0,out);
        return raw!=null && (expected==null || raw.equals(expected))
                && WirelessPolicy.decide(593,out[2],unit,exact,check,decimal(raw),0)==1;
    }

    static int displayFacts(int exact, long packed, int unit) {
        int facts = (int) WirelessPolicy.evaluate(5, exact, unit, 0, null, packed, 0);
        return facts >= 0 && facts <= 15 ? facts : OVER | INVALID;
    }

    static boolean isConsistentValueAndUnit(int exact, String raw, int unit) {
        return (displayFacts(exact, decimal(raw), unit) & CONSISTENT) != 0;
    }

    /** Require fresh, unique items 11 and 12 and consistency with item 10. */
    static boolean hasConsistentDisplay(Object message, int exact, Object expectedStr, int expectedUnit) {
        return exact>=0 && displayPair(message,expectedStr,expectedUnit,exact,1);
    }

    /** 0x5201 explicit item 1 == 2 (RouteGuidanceState.Arrived, param type 8, single element). */
    static boolean hasExplicitArrivedState(Object message) {
        return uniqueItemInt(message, 1, 2) == 2;
    }

    // 0x5201 route and lane claims, 0x5202 link and optional instruction.
    // Query the tag before touching any OEM getter. A wrong getter logs on
    // the device even if its result is discarded.
    private static final int ROUTE = 10, DETAIL = 12, DISPATCH = 16;
    private static int scan(Object message, int mode, int component, boolean allow, String[] name, int[][] targets) {
        try {
            Object group = call(message, "getItemGroup");
            int n = number(group, "getItemCnt");
            if (n <= 0 || n > MAX_ITEMS) return -1;
            int[] plan=readers();
            if (plan==null) return -1;
            int row=mode==ROUTE ? 8 : mode==DETAIL ? 9 : 10;
            long state = 0;
            for (int i = 0; i < n; i++) {
                Object e = item(group, i);
                if (mode == DETAIL && e == null) continue;
                int id = number(e, "getItemId"), type = number(e, "getItemParamType");
                int word = reader(plan,row,id);
                int getter = accepts(word,type) ? (word>>>12)&15 : word>>16;
                if (getter < 0) return -1;
                if (getter == 0) continue;
                int[] ints = null;
                int count = -1;
                if (getter == 1 || getter == 4) {
                    try { ints = (int[]) call(e, "getItemIntArray"); }
                    catch (Exception invalid) { if (getter == 1 && mode != DETAIL) return -1; }
                    if (ints != null) count = ints.length;
                    // getObjItem may reuse its cursor and backing array. Keep
                    // the exact component IDs submitted to Rust on this pass.
                    if (targets != null && id == 0) {
                        if (count <= 0 || count > MAX_ITEMS) return -1;
                        targets[0] = ints = ints.clone();
                    }
                } else if (getter == 2) {
                    String[] texts = (String[]) call(e, "getItemStringArray");
                    if (texts != null && texts.length != 0 && texts[0] != null) {
                        count = texts.length;
                        if (name != null) name[0] = texts[0];
                    }
                } else if (getter == 3) {
                    long[] values = (long[]) call(e, "getItemLongArray");
                    if (values != null) count = values.length;
                }
                state = WirelessPolicy.evaluate(mode, id, type, component, ints, state, count);
                if (state < 0) return -1;
            }
            return (int) WirelessPolicy.evaluate(13, mode, allow ? 1 : 0, 0, null, state, 0);
        } catch (Throwable unavailable) { return -1; }
    }

    static int maneuverItems(Object message, String[] instruction) {
        return scan(message, DETAIL, -1, false, instruction, null);
    }

    static int dispatchSignal(Object message, int component, boolean allowUnaddressed, int[][] targets) {
        return scan(message, DISPATCH, component, allowUnaddressed, null, targets);
    }

    public static int routeSignal(Object message, int component) {
        return routeSignal(message, component, false);
    }

    public static int routeSignal(Object message, int component, boolean allowUnaddressed) {
        return scan(message, ROUTE, component, allowUnaddressed, null, null);
    }

    private static int bounded(int value, int maximum) {
        return WirelessPolicy.bounded(value, 0, maximum);
    }

    // One traversal of the OEM group. Neither text nor byte contents are copied.
    private static void record(int stage, Object message) {
        int kind=stage-7;
        int[] s=samples[kind];
        int flags=1, items=0, used=0;
        try {
            Object group=stage==9 ? message : message==null?null:call(message,"getItemGroup");
            if (group==null) flags|=4;
            else {
                items=number(group,"getItemCnt");
                int n=bounded(items,MAX_ITEMS);
                for (int i=0;i<n;i++) {
                    Object entry=item(group,i);
                    if (entry==null) continue;
                    int id=number(entry,"getItemId");
                    int action=WirelessPolicy.decide(680,20+kind,id,unknownState[0],0,0,0);
                    if (action<0) return;
                    int type=action==0 ? -1 : number(entry,"getItemParamType");
                    if (action==3) traceUnknownField(kind,id,type,entry);
                    int at=128+3*used;
                    s[at]=id; s[at+1]=type; s[at+2]=action==2?value(entry,type):FAILED;
                    if (++used==40) {
                        if (WirelessPolicy.evaluate(359,kind,used,flags,s,items,0)<0) return;
                        flags=used=0;
                    }
                }
            }
        } catch(Throwable unavailable) { flags|=4; }
        int action=(int)WirelessPolicy.evaluate(359,kind,used,flags|2,s,items,SystemClock.elapsedRealtime());
        if (action<=0) return;
        if ((action&4)!=0) DanpungCpInput.record(12,s);
        if ((action&2)!=0) DanpungCpInput.record(18,1,1);
        if ((action&1)!=0) DanpungCpInput.record(stage,s);
    }

    /** Stage 13: once per (message, id) and again when its first integer value changes, MAX_UNKNOWN lines per session. */
    private static void traceUnknownField(int kind, int id, int type, Object entry) {
        int count = -1, length = -1, value = -1, ok = 0;
        try { count = bounded(number(entry, "getItemObjCount"), 65535); } catch (Throwable ignored) { }
        try {
            if (integerType(type)) {
                int[] values = (int[]) call(entry, "getItemIntArray");
                if (values != null && values.length > 0) { value = values[0]; ok = 1; }
            } else if (type == 11) {
                byte[] bytes = (byte[]) call(entry, "getItemByteArray"); // the length only, never a byte of it
                length = bytes == null ? -1 : bounded(bytes.length, 65535);
            }
        } catch (Throwable ignored) { }
        if(WirelessPolicy.evaluate(58,kind,id,value,unknownState,0,0)==1)
            DanpungCpInput.record(13,kind==2?4:kind+1,id,type,count,length,value,ok);
    }

    private static void rejectedRecord(Object message) throws Exception {
        Object group = message == null ? null : call(message, "getItemGroup");
        int count = group == null ? 0 : bounded(number(group, "getItemCnt"), MAX_ITEMS);
        int[] row = new int[1 + MAX_REJECTED*3];
        int used = 0;
        for (int i = 0; i < count; i++) {
            Object entry = item(group, i);
            int id = entry == null ? -1 : number(entry, "getItemId");
            int[] values = null;
            try {
                if (entry != null && integerType(number(entry, "getItemParamType"))) values = (int[]) call(entry, "getItemIntArray");
            } catch (Throwable ignored) { }
            int size = values == null ? 0 : values.length;
            if (size > 0 && used < MAX_REJECTED)
                System.arraycopy(values,0,row,1+2*MAX_REJECTED,Math.min(MAX_REJECTED-used,size));
            used = (int) WirelessPolicy.evaluate(59, id, size, 0, row, 0, 0);
            if (used < 0) return;
        }
        if (used == 0) DanpungIapMetric.observe(9,0,0,-1,-1);
        for (int i = 0; i < used; i++)
            DanpungIapMetric.observe(9,i,row[0],row[1+2*i],row[2+2*i]);
    }
}
