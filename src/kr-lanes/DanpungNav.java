package kr.danpung;

import kr.danpung.dnative.DAaBridge;
import kr.danpung.dnative.DLanesBridge;
import java.nio.IntBuffer;
import java.nio.charset.Charset;
import java.util.WeakHashMap;
import java.util.Arrays;

public final class DanpungNav {
    public static final int STATE_KIND = 0x8006;
    public static final int POSITION_KIND = 0x8007;
    public static final int BEGIN = 0x70, CHUNK = 0x71, COMMIT = 0x72, END = 0x73, INVALID = 0x74;
    public static final int NOT_EVENT = 0, CONTROL = 1, STATE = 2, POSITION = 3, REJECTED = -1;
    public static final int MAX_BYTES = 16384, CHUNK_BYTES = 256, MAX_RECEIVERS = 8;
    public static final int MAX_STEPS = 64, MAX_LANES = 16, MAX_DIRECTIONS = 16;
    public static final int MAX_DESTINATIONS = 16, MAX_ROAD_NAMES = 16, MAX_STRING_BYTES = 4096;
    public static final int MAX_FIELDS = 8192;
    public static final long ASSEMBLY_MS = 2000L, SCOPE_MS = 2000L, FRESH_MS = 15000L;
    /** Longest silence a live session's valid main stays on the cluster, without DanpungStandard.stood. See DanpungNavBridge.expire. */
    public static final long HOLD_MS = 600000L;

    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final WeakHashMap<Object, Stream> STREAMS = new WeakHashMap<Object, Stream>();
    private static long nextEpoch = 1;
    private static long nextDiagnosticSequence = 1;

    public static final int DIAG_COMPLETE = 1, DIAG_MALFORMED = 2, DIAG_LIMIT = 3, DIAG_UNAVAILABLE = 4;
    public static final int DIAG_ROOT = 0, DIAG_STEP = 1, DIAG_LANE = 2, DIAG_DIRECTION = 3;
    public static final int MAX_DIAGNOSTIC_FIELDS = 4096, MAX_DIAGNOSTIC_UNKNOWN = 32;

    /**
     * Structural observations only: no payload, decoded text, value, CRC, hash or receiver identity.
     * COMPLETE describes the inspected lane path and opaque-field envelopes, not semantic validity.
     * Counts in an incomplete scan are a prefix and must never be interpreted as proof of absence.
     */
    public static final class Diagnostics {
        // Private, immutable copy from libDAA: header, one count per observed
        // step, then (level, field, wire, count) for each distinct unknown.
        private static final int HEADER = 12;
        private static final int[] UNAVAILABLE = {DIAG_UNAVAILABLE, -1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0};
        private final int[] counts;
        public final long sequence;
        final int ticket;
        public final int kind, length, parseStatus;
        private Diagnostics(long seq, int ticket, int k, int len, int parsed, int[] scan) {
            if (scan == null || scan.length < HEADER || scan[0] < DIAG_COMPLETE || scan[0] > DIAG_LIMIT
                    || scan[10] < 0 || scan[10] > MAX_STEPS || scan[11] < 0 || scan[11] > MAX_DIAGNOSTIC_UNKNOWN
                    || scan.length != HEADER + scan[10] + 4 * scan[11]) scan = UNAVAILABLE;
            sequence = seq; this.ticket = ticket; kind = k; length = len; parseStatus = parsed; counts = scan;
        }
        int size() { return counts.length; }
        void copySession(int[] frame) {
            frame[2]=counts[3]; frame[3]=counts[5]; frame[4]=counts[10];
            System.arraycopy(counts,HEADER,frame,64,counts[10]);
        }
        int copyCounts(int[] frame) {
            System.arraycopy(counts, 0, frame, 8, counts.length);
            return 8 + counts.length;
        }
    }

    private DanpungNav() { }

    private static IntBuffer view(int[] words, int offset, int length) {
        return IntBuffer.wrap(words, offset, length).slice().asReadOnlyBuffer();
    }

    /** Immutable view in the order received. Tokens are materialized only for the selected step. */
    public static final class Snapshot {
        public final long routeEpoch, stateGeneration, stepGeneration, stateAt, positionAt;
        public final int stepCount, destinationCount;
        private final int[] position;
        public final boolean fresh, positionFresh;
        final boolean nativeMain;
        public final int currentDistance;
        private final int current, primary, lane;
        private final long seconds;
        final StateData state;
        private Snapshot(Stream s, long now) {
            state = s.state;
            routeEpoch = s.value(15); stateGeneration = s.value(17); stepGeneration = s.value(19);
            stateAt = s.value(21); positionAt = s.value(23);
            stepCount = state.size; destinationCount = state.key-8-state.stops; position = s.position;
            int[] v = s.wire;
            v[31] = stepCount; v[32] = state.words[0]; v[33] = state.words[1];
            v[34] = positionMeters();
            v[35] = position == null ? 0 : 1;
            int status = DAaBridge.projection(SNAPSHOT, v, null, now, stepCount == 0 ? 0 : type(0));
            if (status < 0) Arrays.fill(v, 31, 36, -1);
            fresh = status > 0; positionFresh = status == 3;
            current = v[31]; primary = v[32]; lane = v[33]; currentDistance = v[34];
            nativeMain = fresh && (v[35] & 2) != 0;
            seconds = positionFresh && (v[35] & 1) != 0 ? seconds(5) : -1;
        }
        // Rust returns one immutable, numeric position image. Time, distance
        // to this turn and distance to each stop have disjoint cells.
        // Absolute word and byte offsets come from nav_shadow::identity.
        // No raw AA packet, per-step object or eagerly decoded road list survives delivery.
        private int row(int i) {
            if (i<0 || i>=stepCount) throw new IndexOutOfBoundsException();
            return state.directory+12*i;
        }
        int detail(int i, int slot) { return state.words[state.words[row(i)]+slot]; }
        public int type(int i) { return detail(i,2); }
        int hint(int i) { return state.words[row(i)+10]; }
        int reason(int i) { return state.words[row(i)+6]; }
        int laneCount(int i) { return state.words[row(i)+4]; }
        int roadCount(int i) { return detail(i,7); }
        int laneSpan(int i) { return state.words[row(i)+11]; }
        byte[] laneFrame(int i) {
            return DLanesBridge.aaFrame(state.words, type(i), state.directory + 12*stepCount, state.stops, laneSpan(i));
        }
        void trace(int[] out,int at) {
            for(int i=0;i<stepCount;i++)System.arraycopy(state.words,row(i)+4,out,at+6*i,6);
        }
        String label(int step, int name) {
            int p=row(step), n=roadCount(step);
            if(name< -1 || name>=n)throw new IndexOutOfBoundsException();
            int span=name<0?detail(step,5):state.words[state.words[p+1]-n+name];
            return state.label(state.key+state.words[p+2]+9,span);
        }
        boolean containsRoad(String name) {
            if(name!=null)for(int i=0;i<roadCount(0);i++)if(name.equals(label(0,i)))return true;
            return false;
        }
        String destination(int i) {
            if(i<0 || i>=destinationCount)throw new IndexOutOfBoundsException();
            int last=stepCount==0?0:row(stepCount-1);
            int pos=stepCount==0?0:state.words[last+2]+state.words[last+3];
            return state.label(state.key+pos+1,state.words[state.stop(i)+1]);
        }
        IntBuffer signature(int i) { return view(state.words,state.key+state.words[row(i)+2],8); }
        IntBuffer laneFields(int i) {
            int p=row(i), end=state.words[p+1]-roadCount(i), start=laneCount(i)==0?end:state.words[p]+14;
            return view(state.words,start,end-start);
        }
        public IntBuffer contentId() { return view(state.words, state.key-8, 8); }
        public boolean hasCharging(int stop) {
            return stop >= 0 && stop < destinationCount && state.words[state.stop(stop)+2] != 0;
        }
        /** Original provider values. No unit or charger type is implied. */
        public int charging(int stop, int field) {
            return field < 1 || field > 3 || !hasCharging(stop) ? -1 : state.words[state.stop(stop)+2+field];
        }
        boolean hasPosition() { return position != null; }
        boolean hasDistance() { return position != null && (position[0]&1)!=0; }
        boolean measured() { return position != null && (position[0]&2)!=0; }
        public boolean derivedFromDisplay() { return position != null && (position[0]&8)!=0; }
        int positionMeters() { return position == null ? -1 : position[4]; }
        int rawTotal() { return position == null ? -1 : position[2]; }
        int arrivalTotal() { return position == null ? -1 : position[7]; }
        public int estimateCount() { return position == null ? -1 : (position.length-8)/3; }
        public int destinationMeters(int i) {
            return i<0 || i>=estimateCount() ? -1 : position[8+3*i];
        }
        public long destinationSeconds(int i) {
            return i<0 || i>=estimateCount() ? -1 : seconds(9+3*i);
        }
        private long seconds(int at) {
            return (position[at]&0xffffffffL) | ((long)position[at+1]<<32);
        }
        /** The phone sent the same complete state for both. */
        IntBuffer stateKey() { return state.identity.asReadOnlyBuffer(); }
        int matchingSlot(IntBuffer[] keys) {
            for (int i = 1; i < keys.length; ++i)
                if (state.identity.equals(keys[i])) return i;
            return 0;
        }
        boolean sameState(Snapshot other) { return other != null && state.identity.equals(other.state.identity); }
        public int currentIndex() { return current; }
        public int primaryIndex() { return primary; }
        public int laneIndex() { return lane; }
        public int distanceForStep(int index) { return index == current ? currentDistance : -1; }
        public long timeForStep(int index) { return index == current ? seconds : -1; }
    }

    private static final class StateData {
        final String endpoint;
        final IntBuffer identity;
        final int[] words;
        final int directory, size, key, stops;
        int stop(int i) { return words[stops+i]; }
        StateData(int[] w, byte[] raw) {
            words = w;
            int end=w.length;
            size=w[end-5]; directory=w[end-3]; key=w[end-1]; stops=key-8-w[end-4];
            identity = view(w, key, end-3-key);
            endpoint = text(raw,w[end-2]);
        }
        byte[] bytes(int offset,int n) {
            byte[] data=new byte[n];
            for(int i=0;i<n;i++,offset++)data[i]=(byte)(words[offset>>>2]>>>((offset&3)*8));
            return data;
        }
        String label(int base,int span) {
            return span<0 ? null : new String(bytes(4*base+(span>>>16),span&65535),UTF8);
        }
    }

    private static final int ARM = 0x75, SUPPRESS = 0x76, HOLD = 0x77, ASSEMBLING = 0x78,
            APPLY = 0x79, SNAPSHOT = 0x7b, KEEP = 0x7c;
    private static final int NEW_EPOCH = 1, NEXT_STEP = 2, SAME_STEP = 3, FIX = 4, LOST = 5;

    private static final class Stream {
        // The Java receiver owns the bytes and the references. The fixed
        // envelope state is kept under the same monitor for each receiver.
        // Transport, wire, route, then a private response shared by snapshots and diagnostics.
        final int[] wire = new int[36];
        byte[] body;
        StateData state;
        int[] position;
        StateData renamed;
        long value(int i) { return (wire[i] & 0xffffffffL) | ((long)wire[i + 1] << 32); }
        Diagnostics diagnostics;

        int control(int op, long now) {
            wire[4] = state != null ? 1 : 0;
            return DAaBridge.projection(op, wire, null, now, 0);
        }

        int update(long now, boolean kept, StateData next) {
            wire[4] = (state != null ? 1 : 0) | (kept ? 2 : 0);
            if (next != null && state != null) {
                if (state.endpoint != null && next.endpoint != null && !state.endpoint.equals(next.endpoint)) wire[4] |= 4;
                if (!state.identity.equals(next.identity)) wire[4] |= 8;
            }
            return DAaBridge.projection(APPLY, wire, null, now, nextEpoch);
        }
    }

    /** Optional independent diagnostic counter. */
    interface ShapeCounter {
        int[] scan(int kind, byte[] bytes);
    }

    public static boolean isEvent(int event) { return event >= BEGIN && event <= INVALID; }

    /**
     * Consume one transport callback. The return value is for the integration hook, not the native
     * receiver: every recognized transport event must be hidden from OEM maneuver processing.
     */
    public static int accept(Object receiver, String text, int side, int event,
                             int angle, int number, long now) {
        return accept(receiver, text, side, event, angle, number, now, false, null);
    }

    static synchronized int accept(Object receiver, String text, int side, int event,
                                    int angle, int number, long now, boolean kept, ShapeCounter counter) {
        if (!isEvent(event)) return NOT_EVENT;
        if (receiver == null || now < 0) return REJECTED;
        Stream s = STREAMS.get(receiver);
        if (s == null) {
            if (event != BEGIN || STREAMS.size() >= MAX_RECEIVERS) return REJECTED;
            s = new Stream();
            STREAMS.put(receiver, s);
        }
        try {
            int[] wire = s.wire;
            wire[0] = side;
            wire[1] = angle;
            wire[2] = number;
            wire[3] = text == null ? 0 : text.length();
            if (event == CHUNK)
                return DAaBridge.nativeRouteChunk(wire, s.body, text, now) == 1 ? CONTROL : reject(s);
            byte[] body = event == COMMIT ? s.body : null;
            if (DAaBridge.projection(event, wire, body, now, nextDiagnosticSequence) != 1) return reject(s);
            if (event == BEGIN) {
                s.diagnostics = null;
                s.body = new byte[angle];
            } else if (event == COMMIT) {
                long sequence = nextDiagnosticSequence;
                nextDiagnosticSequence = s.value(31);
                int ticket = wire[33];
                int accepted;
                try { accepted = apply(s, side, body, now, kept); }
                catch (Throwable invalid) { accepted = reject(s); }
                s.diagnostics = inspectSafely(sequence, ticket, side, body, accepted, counter);
                s.body = null;
                return accepted;
            }
            return CONTROL;
        } catch (Throwable ignored) { return reject(s); }
    }

    public static synchronized boolean armSuppression(Object receiver, long now) {
        Stream s = STREAMS.get(receiver);
        return s != null && s.control(ARM, now) == 1;
    }

    public static synchronized boolean suppressLegacy(Object receiver, long now) {
        Stream s = STREAMS.get(receiver);
        return s != null && s.control(SUPPRESS, now) == 1;
    }

    public static synchronized Snapshot snapshot(Object receiver, long now) {
        Stream s = STREAMS.get(receiver);
        return s == null || s.state == null ? null : new Snapshot(s, now);
    }

    /** Latest integrity-checked COMMIT, including a semantic rejection; cleared by BEGIN or end. */
    public static synchronized Diagnostics diagnostics(Object receiver) {
        Stream s = STREAMS.get(receiver);
        return s == null ? null : s.diagnostics;
    }

    /**
     * Silence is not a route boundary while the bridge holds the main: the next message continues
     * this route at any age up to HOLD_MS. Snapshots stay not fresh until it arrives. A message cut
     * off by the silence cannot complete, so its transport state is dropped here. The first hold beat
     * runs on the main looper and can land between the callbacks of a message that is still arriving:
     * one inside ASSEMBLY_MS stays, or its next CHUNK would be rejected and blank the main.
     */
    public static synchronized void hold(Object receiver, long now) {
        Stream s = STREAMS.get(receiver);
        if (s == null) return;
        if (s.control(HOLD, now) != 1) s.body = null;
    }

    public static synchronized boolean assembling(Object receiver, long now) {
        Stream s = STREAMS.get(receiver);
        return s != null && s.control(ASSEMBLING, now) == 1;
    }

    /** An explicit guidance end/disconnect is a hard boundary, even if the next route looks identical. */
    public static synchronized void end(Object receiver) { STREAMS.remove(receiver); }
    public static synchronized void endAll() { STREAMS.clear(); }

    /** Show the confirmed turn in place of the current NAME_CHANGE until the next message is examined. */
    static synchronized boolean keepTurn(Object receiver, Snapshot turn) {
        Stream s = STREAMS.get(receiver);
        if (s == null || s.state == null ||
                DAaBridge.projection(KEEP, s.wire, null, turn.stepGeneration, turn.routeEpoch) != 1) return false;
        s.renamed = s.state;
        s.state = turn.state;
        return true;
    }

    private static int reject(Stream s) {
        Arrays.fill(s.wire, 0);
        s.body = null; s.state = null; s.position = null; s.renamed = null;
        s.diagnostics = null;
        return REJECTED;
    }

    private static Diagnostics inspectSafely(long sequence, int ticket, int kind, byte[] bytes,
                                               int parsed, ShapeCounter counter) {
        try {
            int[] counts = counter == null ? null : counter.scan(kind, bytes);
            return new Diagnostics(sequence, ticket, kind, bytes.length, parsed, counts);
        } catch (Throwable unavailable) {
            return null;
        }
    }

    private static int apply(Stream s, int wireKind, byte[] bytes, long now, boolean kept) {
        int[] decoded = DAaBridge.nativeNavigationImage(wireKind, bytes);
        if (decoded == null) throw new IllegalArgumentException();
        if (wireKind == STATE_KIND) {
            StateData next = new StateData(decoded, bytes);
            int action = s.update(now, kept, next);
            if (action == NEW_EPOCH) nextEpoch++;
            else if (action != NEXT_STEP && action != SAME_STEP) return reject(s);
            if (action != SAME_STEP) s.position = null;
            s.state = next; s.renamed = null;
            return STATE;
        }
        if (decoded.length<8 || (decoded.length-8)%3!=0) return reject(s);
        if (s.renamed != null) {
            s.state = s.renamed; s.renamed = null;
        }
        int action = s.update(now, kept, null);
        if (action == LOST) {
            s.state = null; s.position = null;
        } else if (action == FIX) {
            s.position = decoded;
        } else return reject(s);
        return POSITION;
    }

    // libDAA has consumed the whole protobuf and checked each UTF-8 span.
    // These adapters materialize the immutable objects still used by GPM.
    private static String text(byte[] bytes, int span) {
        return span < 0 ? null : new String(bytes, span >>> 16, span & 65535, UTF8);
    }
}
