package kr.danpung;

/**
 * Bounded, structural CarPlay input observations. This class never decides whether a
 * message, lane, frame, capability or connection is accepted. Hook callers supply
 * values they already read; no OEM method, reflection, identity or text is inspected.
 * All observations are optional and failures stay inside this class.
 */
public final class DanpungCpInput {
    private static final String TAG = "DanpungCpLanes";
    private static final int MAX_SEQUENCE = 99999999;
    private static int sequence;
    // Per synchronous laneOne call only: normalized status, lengths, valid marker.
    // No OEM object or input array is retained, and consumption removes the value.
    private static ThreadLocal<int[]> laneScratch;

    private DanpungCpInput() { }

    private static synchronized int nextSequence() {
        sequence = sequence < 1 || sequence >= MAX_SEQUENCE ? 1 : sequence + 1;
        return sequence;
    }

    /** Allocate only inside laneBegin's catch boundary, never during class initialization. */
    private static synchronized ThreadLocal<int[]> scratch(boolean create) {
        if (laneScratch == null && create) laneScratch = new ThreadLocal<int[]>();
        return laneScratch;
    }

    private static int count(int value, int maximum) {
        return value < 0 ? 0 : value > maximum ? maximum : value;
    }

    private static int optionalCount(int value, int maximum) {
        return value < 0 ? -1 : value > maximum ? maximum : value;
    }

    private static int flag(int value) {
        return value == 0 || value == 1 ? value : -1;
    }

    private static int member(int value, int first, int second) {
        return value == first || value == second ? value : -1;
    }

    static void emit(int stage, String fields) {
        if (!DanpungLog.on()) return;
        DanpungLog.i(TAG, "cpdiag v=1 seq=" + nextSequence() + " stage=" + stage + fields);
    }

    /** Stage 1/event 1: local capability construction, never phone acceptance. */
    public static void capability(int value, int ids, int limit, int slots, int result) {
        try {
            emit(1, " event=1 value=" + flag(value)
                    + " ids=" + member(ids, 0, 3)
                    + " limit=" + member(limit, 0, 64)
                    + " slots=" + flag(slots) + " result=" + flag(result));
        } catch (Throwable ignored) { }
    }

    /** Native identification/start submission is attempted; result/acceptance remain unknown. */
    public static void submit() {
        try {
            emit(1, " event=2 value=-1 ids=-1 limit=-1 slots=-1 result=-1");
        } catch (Throwable ignored) { }
    }

    /** Stage 2: 1=iAP2, 2=DiPO handler, 3=apply entry; object 3 means uninspected. */
    public static void receive(int boundary, int objectKind, int ready) {
        try {
            receiveRecord(boundary, objectKind, ready);
        } catch (Throwable ignored) { }
    }

    // Keep formatting behind the public catch boundary: D8 may hoist a string
    // constant before this body's own protected range.
    private static void receiveRecord(int boundary, int objectKind, int ready) {
        try {
            if (boundary < 1 || boundary > 3) return;
            int object = objectKind >= 0 && objectKind <= 3 ? objectKind : 3;
            int mask = ready >= -1 && ready <= 15 ? ready : -1;
            emit(2, " boundary=" + boundary + " code=122 object=" + object + " ready=" + mask);
        } catch (Throwable ignored) { }
    }

    /** Existing iAP2 notification code/object, without inspecting the supplied object. */
    public static void iapEntry(int code, Object object) {
        try {
            if (code == 122) receive(1, object == null ? 0 : 3, -1);
        } catch (Throwable ignored) { }
    }

    /** Stage 3: fixed caller-defined location/reason enums only. */
    public static void stop(int at, int reason) {
        try {
            stopRecord(at, reason);
        } catch (Throwable ignored) { }
    }

    private static void stopRecord(int at, int reason) {
        try {
            if (at < 1 || at > 8 || reason < 1 || reason > 8) return;
            emit(3, " at=" + at + " reason=" + reason);
        } catch (Throwable ignored) { }
    }

    /** Observe an already-read nullable getter result without reading it again. */
    public static void presence(int at, int reason, Object object) {
        try {
            if (object == null) stop(at, reason);
        } catch (Throwable ignored) { }
    }

    /** Stage 4: counts only; lanes=-1 denotes an absent/unread array. */
    public static void group(int items, int matches, int lanes) {
        try {
            emit(4, " items=" + count(items, 65535) + " matches=" + count(matches, 65535)
                    + " lanes=" + optionalCount(lanes, 65535));
        } catch (Throwable ignored) { }
    }

    /** Stage 5: status -1=absent, 0/1/2=known, 3=other; details stop at lane 16. */
    public static void lane(int index, int status, int angles, int highlights) {
        try {
            if (index < 0 || index >= 16) return;
            int kind = status >= -1 && status <= 2 ? status : 3;
            emit(5, " index=" + index + " status=" + kind
                    + " angles=" + optionalCount(angles, 65535)
                    + " highlights=" + optionalCount(highlights, 65535));
        } catch (Throwable ignored) { }
    }

    static void laneRaw(int index, int status, int position, int[] angles, int na, int[] highlights, int nh, boolean ok) {
        try {
            if (index < 0 || index >= 16 || !DanpungLog.on()) return;
            StringBuilder b = new StringBuilder(" index=").append(index)
                    .append(" st=").append(status < 0 ? -1 : Math.min(status, 65535))
                    .append(" pos=").append(position < 0 ? -1 : Math.min(position, 65535))
                    .append(" na=").append(count(na, 3));
            for (int i = 0; i < 3; i++) b.append(" a").append(i).append('=').append(angle(angles, na, i));
            b.append(" nh=").append(count(nh, 3));
            for (int i = 0; i < 3; i++) b.append(" h").append(i).append('=').append(angle(highlights, nh, i));
            emit(11, b.append(" ok=").append(ok ? 1 : 0).toString());
        } catch (Throwable ignored) { }
    }

    private static int angle(int[] values, int n, int i) {
        if (values == null || i >= n || i >= values.length) return 32767;
        int v = values[i];
        return v < -32768 ? -32768 : v > 32766 ? 32766 : v;
    }

    public static void frame(int lanes, int directions, int recommended, int gate) {
        try {
            emit(6, " lanes=" + count(lanes, 16) + " directions=" + count(directions, 48)
                    + " recommended=" + count(recommended, 48) + " gate=" + flag(gate));
        } catch (Throwable ignored) { }
    }

    /** Stage 15: transition-only CP turn gate decision (kind 0..5, why 0..4). */
    public static void turnDecision(int comp, int index, int kind, int inIcon, int outIcon, int why) {
        try {
            turnDecisionRecord(comp, index, kind, inIcon, outIcon, why);
        } catch (Throwable ignored) { }
    }

    private static void turnDecisionRecord(int comp, int index, int kind, int inIcon, int outIcon, int why) {
        try {
            if (!DanpungLog.on()) return;
            emit(15, " comp=" + optionalCount(comp, 65535)
                    + " index=" + optionalCount(index, 65535)
                    + " kind=" + count(kind, 5)
                    + " in=" + optionalCount(inIcon, 65535)
                    + " out=" + count(outIcon, 65535)
                    + " why=" + count(why, 4));
        } catch (Throwable ignored) { }
    }

    /** Called after the existing capability group additions completed. */
    public static void capBuilt(int effective) {
        try {
            if (effective == 0) capability(0, 0, 0, 0, 1);
            else capability(1, 3, 64, 1, 1);
        } catch (Throwable ignored) { }
    }

    /** The existing property branch selected no lane capability additions. */
    public static void capOff() {
        try {
            capability(0, 0, 0, 0, 1);
        } catch (Throwable ignored) { }
    }

    /** Presence only: ready bit 2 (value 4) is sNavi. No object type/getter is read. */
    public static void applyEntry(Object nav, Object message) {
        try {
            receive(3, message == null ? 0 : 3, nav == null ? 0 : 4);
            if (nav == null) stop(3, 3);
            else if (message == null) stop(3, 1);
        } catch (Throwable ignored) { }
    }

    /** One already-matched group-array getter result; never reads array members. */
    public static void groupArray(int items, Object[] lanes) {
        try {
            group(items, 1, lanes == null ? -1 : lanes.length);
        } catch (Throwable ignored) { }
    }

    /** Existing item/match counters and final getter result; only its length is read. */
    public static void groupObserved(int items, int matches, Object[] lanes) {
        try {
            group(items, matches, lanes == null ? -1 : lanes.length);
        } catch (Throwable ignored) { }
    }

    /** Existing getter results only; no angle/highlight value is inspected or retained. */
    public static void laneObserved(int index, int[] angles, int[] highlights, int status) {
        try {
            lane(index, status, angles == null ? -1 : angles.length,
                    highlights == null ? -1 : highlights.length);
        } catch (Throwable ignored) { }
    }

    /** Reset immediately before each original laneOne call, including early returns. */
    public static void laneBegin() {
        try {
            ThreadLocal<int[]> local = scratch(true);
            local.remove();
            local.set(new int[] {-1, -1, -1, 0});
        } catch (Throwable ignored) { }
    }

    /**
     * Capture only normalized scalars from the original laneOne locals. An unpaired
     * call cannot create a pending observation. Computing a new value before set()
     * also keeps an interrupted capture from exposing a partially updated summary.
     */
    public static void laneData(int[] angles, int[] highlights, int status) {
        try {
            ThreadLocal<int[]> local = scratch(false);
            if (local == null || local.get() == null) return;
            int kind = status >= -1 && status <= 2 ? status : 3;
            int angleCount = angles == null ? -1 : count(angles.length, 65535);
            int highlightCount = highlights == null ? -1 : count(highlights.length, 65535);
            local.set(new int[] {kind, angleCount, highlightCount, 1});
        } catch (Throwable ignored) { }
    }

    /** Consume once immediately after laneOne returns, using the caller's ordinal. */
    public static void laneEmit(int index) {
        try {
            ThreadLocal<int[]> local = scratch(false);
            if (local == null) return;
            int[] value = local.get();
            local.remove();
            if (value == null) return;
            if (value.length == 4 && value[3] == 1) lane(index, value[0], value[1], value[2]);
            else lane(index, -1, -1, -1);
        } catch (Throwable ignored) { }
    }

    public static void frameBytes(byte[] bytes, int gate) {
        try {
            if (bytes == null || bytes.length < 19 || (bytes[0] & 255) != 241) {
                stop(8, 8);
                return;
            }
            int lanes = bytes[1] & 255;
            if (lanes > 16 || bytes.length < 19 + lanes * 3) {
                stop(8, 8);
                return;
            }
            int directions = 0;
            int recommended = 0;
            for (int i = 0; i < lanes; i++) {
                int colors = bytes[3 + i] & 255;
                for (int j = 0; j < 3; j++) {
                    int code = bytes[19 + i * 3 + j] & 255;
                    if (code == 0) continue;
                    
                    if (!DanpungPhoneFrame.known(code)) {
                        stop(8, 8);
                        return;
                    }
                    directions++;
                    int color = (colors >>> (2 * j)) & 3;
                    if (color == 2) recommended++;
                }
            }
            frame(lanes, directions, recommended, gate);
        } catch (Throwable ignored) { }
    }
}
