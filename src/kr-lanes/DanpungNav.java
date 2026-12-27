package kr.danpung;

import kr.danpung.dnative.DAaBridge;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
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
        public final int kind, length, scanStatus, parseStatus, failureLevel;
        public final int wireFields, stepFields, unknownFields, destinationFields;
        public final boolean unknownOverflow;
        final int directions, shapes, recommendations, stepCount, tagCount;

        private Diagnostics(long seq, int k, int len, int parsed, int[] scan) {
            if (scan == null || scan.length < HEADER || scan[0] < DIAG_COMPLETE || scan[0] > DIAG_LIMIT
                    || scan[10] < 0 || scan[10] > MAX_STEPS || scan[11] < 0 || scan[11] > MAX_DIAGNOSTIC_UNKNOWN
                    || scan.length != HEADER + scan[10] + 4 * scan[11]) scan = UNAVAILABLE;
            sequence = seq; kind = k; length = len; parseStatus = parsed; counts = scan;
            scanStatus = scan[0]; failureLevel = scan[1]; wireFields = scan[2]; stepFields = scan[3];
            unknownFields = scan[4]; destinationFields = scan[5]; unknownOverflow = scan[6] != 0;
            directions = scan[7]; shapes = scan[8]; recommendations = scan[9];
            stepCount = scan[10]; tagCount = scan[11];
        }
        int laneFields(int step) { return counts[HEADER + step]; }
        int tagLevel(int i) { return counts[HEADER + stepCount + 4 * i]; }
        int tagNumber(int i) { return counts[HEADER + stepCount + 4 * i + 1]; }
        int tagWire(int i) { return counts[HEADER + stepCount + 4 * i + 2]; }
        int tagRepeats(int i) { return counts[HEADER + stepCount + 4 * i + 3]; }
    }

    private DanpungNav() { }

    /** Native AA maneuver enum, kept verbatim. It is not GPM's legacy NextTurnEnum. */
    public static final class Maneuver {
        public final int type, exitNumber, angle;
        public final boolean hasType, hasExitNumber, hasAngle;
        private Maneuver(int t, int e, int a, boolean ht, boolean he, boolean ha) {
            type = t; exitNumber = e; angle = a;
            hasType = ht; hasExitNumber = he; hasAngle = ha;
        }
    }

    /** Native AA shape: 0 unknown, 1 straight, 2/3 slight L/R, 4/5 L/R, 6/7 sharp L/R, 8/9 U L/R. */
    public static final class Direction {
        public final int shape;
        public final boolean recommended, hasShape, hasRecommendation;
        private Direction(int s, boolean r, boolean hs, boolean hr) {
            shape = s; recommended = r; hasShape = hs; hasRecommendation = hr;
        }
        public boolean known() { return hasShape && shape >= 1 && shape <= 9; }
    }

    public static final class Lane {
        public final List<Direction> directions;
         
        public final boolean overflow;
        private Lane(List<Direction> d, boolean o) { directions = frozen(d); overflow = o; }
    }

    public static final class Step {
        public final Maneuver maneuver;
        public final String instruction;
        public final List<Lane> lanes;
        public final List<String> roadNames;
         
        public final boolean laneOverflow;
        /** SHA-256 of known semantic fields, for provenance only; equality also checks full content. */
        public final String signature;
        private final java.nio.IntBuffer semanticKey;
        final int marked, unsupported, shapes, directions, reason, hint;
        private final byte[] rows;
        byte[] rows() { return rows == null ? null : rows.clone(); }
        private Step(Maneuver m, String i, List<Lane> l, List<String> r, boolean overflow,
                     int[] words, int facts, byte[] tokens, int[] identity, int start, int length) {
            marked = facts < 0 ? 0 : words[facts];
            unsupported = facts < 0 ? 0 : words[facts + 1];
            shapes = facts < 0 ? 0 : words[facts + 2];
            directions = facts < 0 ? 0 : words[facts + 3];
            reason = facts < 0 ? (overflow ? 5 : 0) : words[facts + 4];
            hint = facts < 0 ? 0 : words[facts + 5];
            rows = tokens;
            maneuver = m; instruction = i; roadNames = frozen(r); laneOverflow = overflow;
            lanes = overflow ? Collections.<Lane>emptyList() : frozen(l);
            signature = new String(identity, start, 64);
            semanticKey = java.nio.IntBuffer.wrap(identity, start + 64, length - 64);
        }
        public int type() { return maneuver == null || !maneuver.hasType ? 0 : maneuver.type; }
        public boolean same(Step other) { return other != null && semanticKey.equals(other.semanticKey); }
    }

    public static final class Charging {
        public final int connectorCount, availableCount, maxPowerKw;
        private Charging(int c, int a, int p) { connectorCount = c; availableCount = a; maxPowerKw = p; }
    }

    public static final class Destination {
        public final String address;
        public final Charging charging;
        private Destination(String a, Charging c) { address = a; charging = c; }
    }

    /** Raw meters take precedence over the rounded display string, independently of display unit. */
    public static final class Distance {
        public final int rawMeters, unit, meters;
        public final boolean hasRawMeters, hasUnit, derivedFromDisplay;
        public final String displayText;
        private Distance(int r, String d, int u, boolean hr, boolean hu, int decoded) {
            rawMeters = r; displayText = d; unit = u; hasRawMeters = hr; hasUnit = hu;
            meters = decoded;
            derivedFromDisplay = !hr && decoded >= 0;
        }
    }

    public static final class DestinationEstimate {
        public final Distance distance;
        public final String arrivalText;
        public final long seconds;
        private DestinationEstimate(Distance d, String a, long s) { distance = d; arrivalText = a; seconds = s; }
    }

    public static final class PositionData {
        public final Distance distance;
        public final long seconds;
        public final List<DestinationEstimate> destinationEstimates;
        public final String currentRoad;
        private PositionData(Distance d, long s, List<DestinationEstimate> e, String r) {
            distance = d; seconds = s; destinationEstimates = frozen(e); currentRoad = r;
        }
    }

    /** Immutable view. Role indices always refer to the original ordered steps list. */
    public static final class Snapshot {
        public final long routeEpoch, stateGeneration, stepGeneration, stateAt, positionAt;
        public final String contentId;
        public final List<Step> steps;
        public final List<Destination> destinations;
        public final PositionData position;
        public final boolean fresh, positionFresh;
        public final int currentDistance;
        final StateData state;
        private Snapshot(Stream s, long now) {
            state = s.state;
            routeEpoch = s.value(15); stateGeneration = s.value(17); stepGeneration = s.value(19);
            stateAt = s.value(21); positionAt = s.value(23); contentId = state.contentId;
            steps = state.steps; destinations = state.destinations; position = s.position;
            int status = s.control(SNAPSHOT, now);
            fresh = status > 0;
            positionFresh = status == 3;
            currentDistance = positionFresh && !steps.isEmpty() && position.distance != null ? position.distance.meters : -1;
        }
        /** The phone sent the same complete state for both. */
        boolean sameState(Snapshot other) { return other != null && Arrays.equals(state.identity, other.state.identity); }
        public int currentIndex() { return fresh && !steps.isEmpty() ? 0 : -1; }
        /** Prefer a meaningful non-straight step; only use straight if no such step is present. */
        public int primaryIndex() { return fresh ? state.primary : -1; }
        public int laneIndex() { return fresh ? state.lane : -1; }
        public int distanceForStep(int index) {
            return index == 0 && !steps.isEmpty() ? currentDistance : -1;
        }
        public long timeForStep(int index) {
            return index == 0 && !steps.isEmpty() && positionFresh ? position.seconds : -1;
        }
    }

    private static final class StateData {
        final List<Step> steps;
        final List<Destination> destinations;
        final String contentId, endpoint;
        final int[] identity;
        final int primary, lane;
        StateData(List<Step> s, List<Destination> d, byte[] raw, int[] words, int[] key) {
            primary = words[0]; lane = words[1]; identity = key;
            endpoint = text(raw, words[words.length - 2]);
            steps = frozen(s); destinations = frozen(d); contentId = digest(raw);
        }
    }

    private static final int ARM = 0x75, SUPPRESS = 0x76, HOLD = 0x77, ASSEMBLING = 0x78,
            APPLY = 0x79, DIGEST = 0x7a, SNAPSHOT = 0x7b, KEEP = 0x7c;
    private static final int NEW_EPOCH = 1, NEXT_STEP = 2, SAME_STEP = 3, FIX = 4, LOST = 5;
    private static final Charset ASCII = Charset.forName("US-ASCII");

    private static final class Stream {
        // The Java receiver owns the bytes and the references. The fixed
        // envelope state is kept under the same monitor for each receiver.
        final int[] wire = new int[31];
        byte[] body;
        StateData state;
        PositionData position;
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
                if (!Arrays.equals(state.identity, next.identity)) wire[4] |= 8;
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
            // Bound the allocation before encoding. Rust checks each ASCII
            // digit and the whole byte range before returning a destination.
            byte[] body = event == COMMIT ? s.body : event == CHUNK && text != null
                    && text.length() <= CHUNK_BYTES * 2 ? text.getBytes(ASCII) : null;
            if (DAaBridge.projection(event, wire, body, now, 0) != 1) return reject(s);
            if (event == BEGIN) {
                s.diagnostics = null;
                s.body = new byte[angle];
            } else if (event == CHUNK) {
                System.arraycopy(body, 0, s.body, wire[0], wire[1]);
            } else if (event == COMMIT) {
                int accepted;
                try { accepted = apply(s, side, body, now, kept); }
                catch (Throwable invalid) { accepted = reject(s); }
                s.diagnostics = inspectSafely(side, body, accepted, counter);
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

    private static Diagnostics inspectSafely(int kind, byte[] bytes, int parsed, ShapeCounter counter) {
        try {
            long sequence = nextDiagnosticSequence++;
            if (nextDiagnosticSequence <= 0) nextDiagnosticSequence = 1;
            int[] counts = counter == null ? null : counter.scan(kind, bytes);
            return new Diagnostics(sequence, kind, bytes.length, parsed, counts);
        } catch (Throwable unavailable) {
            return null;
        }
    }

    private static int apply(Stream s, int wireKind, byte[] bytes, long now, boolean kept) {
        int[] decoded = DAaBridge.nativeNavigation(wireKind, bytes);
        if (decoded == null) throw new IllegalArgumentException();
        if (wireKind == STATE_KIND) {
            StateData next = state(decoded, bytes);
            int action = s.update(now, kept, next);
            if (action == NEW_EPOCH) nextEpoch++;
            else if (action != NEXT_STEP && action != SAME_STEP) return reject(s);
            if (action != SAME_STEP) s.position = null;
            s.state = next; s.renamed = null;
            return STATE;
        }
        PositionData next = position(decoded, bytes);
        if (s.renamed != null) {
            s.state = s.renamed; s.renamed = null;
        }
        int action = s.update(now, kept, null);
        if (action == LOST) {
            s.state = null; s.position = null;
        } else if (action == FIX) {
            s.position = next;
        } else return reject(s);
        return POSITION;
    }

    private static <T> List<T> frozen(List<T> values) {
        return Collections.unmodifiableList(new ArrayList<T>(values));
    }
    private static String digest(byte[] bytes) {
        int[] codes = new int[64];
        if (DAaBridge.projection(DIGEST, codes, bytes, 0, 0) != 1) throw new IllegalStateException();
        return new String(codes, 0, codes.length);
    }

    // libDAA has consumed the whole protobuf and checked each UTF-8 span.
    // These adapters materialize the immutable objects still used by GPM.
    private static String text(byte[] bytes, int span) {
        return span < 0 ? null : new String(bytes, span >>> 16, span & 65535, UTF8);
    }

    private static StateData state(int[] words, byte[] bytes) {
        List<Step> steps = new ArrayList<Step>();
        List<Destination> destinations = new ArrayList<Destination>();
        int end = words[words.length - 1], key = 0;
        int[] identity = Arrays.copyOfRange(words, end, words.length - 2);
        int at = 2;
        while (at < end) {
            if (words[at] == 2) {
                Charging c = words[at + 2] == 0 ? null : new Charging(words[at + 3], words[at + 4], words[at + 5]);
                destinations.add(new Destination(text(bytes, words[at + 1]), c));
                at += 6;
                continue;
            }
            if (words[at] != 1) throw new IllegalArgumentException();
            int flags = words[at + 1];
            Maneuver move = flags == 0 ? null : new Maneuver(words[at + 2], words[at + 3], words[at + 4],
                    (flags & 2) != 0, (flags & 4) != 0, (flags & 8) != 0);
            String label = text(bytes, words[at + 5]);
            int count = words[at + 6], names = words[at + 7];
            at += 8;
            int facts = count > 0 ? at : -1, cursor = 0;
            byte[] tokens = null;
            if (count > 0) {
                tokens = new byte[count + words[at + 3]];
                at += 6;
            }
            List<Lane> lanes = new ArrayList<Lane>();
            for (int i = 0; i < count; i++) {
                List<Direction> dirs = new ArrayList<Direction>();
                int size = words[at++];
                tokens[cursor++] = (byte)size;
                for (int j = 0; j < size; j++) {
                    int shape = words[at++], seen = words[at++];
                    tokens[cursor++] = (byte)(seen >>> 8);
                    dirs.add(new Direction(shape, (seen & 1) != 0, (seen & 2) != 0, (seen & 4) != 0));
                }
                lanes.add(new Lane(dirs, false));
            }
            List<String> roads = new ArrayList<String>();
            for (int j = 0; j < names; j++) roads.add(text(bytes, words[at++]));
            int length = 65 + (identity[key + 64] + 3) / 4;
            steps.add(new Step(move, label, lanes, roads, count < 0, words, facts, tokens, identity, key, length));
            key += length;
        }
        return new StateData(steps, destinations, bytes, words, identity);
    }

    private static Distance distance(int[] words, int at, byte[] bytes) {
        int flags = words[at];
        return flags == 0 ? null : new Distance(words[at + 1], text(bytes, words[at + 2]), words[at + 3],
                (flags & 2) != 0, (flags & 4) != 0, words[at + 4]);
    }

    private static long seconds(int[] words, int at) {
        return (words[at + 5] & 0xffffffffL) | ((long) words[at + 6] << 32);
    }

    private static PositionData position(int[] words, byte[] bytes) {
        List<DestinationEstimate> destinations = new ArrayList<DestinationEstimate>();
        for (int at = 8; at < words.length; at += 8)
            destinations.add(new DestinationEstimate(distance(words, at, bytes), text(bytes, words[at + 7]), seconds(words, at)));
        return new PositionData(distance(words, 0, bytes), seconds(words, 0), destinations, text(bytes, words[7]));
    }
}
