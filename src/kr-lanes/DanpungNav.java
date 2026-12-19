package kr.danpung;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.WeakHashMap;
import java.util.zip.CRC32;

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
    /** Longest silence a live session's valid main stays on the cluster. See DanpungNavBridge.expire. */
    public static final long HOLD_MS = 600000L;
     
    public static final int MOVE_KMH = 10, MOVE_BEATS = 2;
    public static final long QUIET_MS = 5000L;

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
        public final long sequence;
        public final int kind, length, scanStatus, parseStatus, failureLevel;
        public final int wireFields, stepFields, unknownFields, destinationFields;
        public final boolean unknownOverflow;
        public final List<StepShape> steps;
        public final List<FieldShape> unknown;
        private Diagnostics(long seq, int k, int len, int scan, int parsed, int level,
                            int fields, int stepCount, int unknownCount, int destinationCount, boolean overflow,
                            List<StepShape> s, List<FieldShape> u) {
            sequence = seq; kind = k; length = len; scanStatus = scan; parseStatus = parsed;
            failureLevel = level; wireFields = fields; stepFields = stepCount;
            unknownFields = unknownCount; destinationFields = destinationCount;
            unknownOverflow = overflow; steps = s; unknown = u;
        }
        private Diagnostics parsed(int status) {
            return new Diagnostics(sequence, kind, length, scanStatus, status, failureLevel,
                    wireFields, stepFields, unknownFields, destinationFields, unknownOverflow, steps, unknown);
        }
    }

    public static final class StepShape {
        public final int laneFields;
        public final List<LaneShape> lanes;
        private StepShape(int count, List<LaneShape> values) { laneFields = count; lanes = frozen(values); }
    }
    public static final class LaneShape {
        public final int directionFields;
        public final List<DirectionShape> directions;
        private LaneShape(int count, List<DirectionShape> values) { directionFields = count; directions = frozen(values); }
    }
    public static final class DirectionShape {
        public final int shapeFields, recommendationFields;
        private DirectionShape(int shapes, int recommendations) {
            shapeFields = shapes; recommendationFields = recommendations;
        }
    }
    public static final class FieldShape {
        public final int level, number, wire, count;
        private FieldShape(int l, int n, int w, int c) { level = l; number = n; wire = w; count = c; }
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
        private void key(StringBuilder b) {
            b.append(hasType).append(':').append(type).append(':').append(hasExitNumber).append(':')
                    .append(exitNumber).append(':').append(hasAngle).append(':').append(angle).append(';');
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
        private void key(StringBuilder b) {
            b.append(hasShape).append(':').append(shape).append(':').append(hasRecommendation).append(':')
                    .append(recommended).append(';');
        }
    }

    public static final class Lane {
        public final List<Direction> directions;
         
        public final boolean overflow;
        private Lane(List<Direction> d, boolean o) { directions = frozen(d); overflow = o; }
        private void key(StringBuilder b) {
            if (overflow) b.append('O');
            b.append(directions.size()).append('[');
            for (Direction d : directions) d.key(b);
            b.append(']');
        }
    }

    public static final class Step {
        public final Maneuver maneuver;
        public final String instruction;
        public final List<Lane> lanes;
        public final List<String> roadNames;
         
        public final boolean laneOverflow;
        /** SHA-256 of known semantic fields, for provenance only; equality also checks full content. */
        public final String signature;
        private final String semanticKey;
        private Step(Maneuver m, String i, List<Lane> l, List<String> r, boolean overflow) {
            maneuver = m; instruction = i; roadNames = frozen(r); laneOverflow = overflow;
            lanes = overflow ? Collections.<Lane>emptyList() : frozen(l);
            StringBuilder b = new StringBuilder();
            b.append(m == null ? '0' : '1');
            if (m != null) m.key(b);
            stringKey(b, i);
            if (overflow) b.append('O');
            b.append(lanes.size()).append('[');
            for (Lane lane : lanes) lane.key(b);
            b.append(']').append(roadNames.size()).append('[');
            for (String road : roadNames) stringKey(b, road);
            b.append(']');
            semanticKey = b.toString();
            signature = digest(semanticKey.getBytes(UTF8));
        }
        public int type() { return maneuver == null || !maneuver.hasType ? 0 : maneuver.type; }
        public boolean same(Step other) { return other != null && semanticKey.equals(other.semanticKey); }
    }

    public static final class Charging {
        public final int connectorCount, availableCount, maxPowerKw;
        private Charging(int c, int a, int p) { connectorCount = c; availableCount = a; maxPowerKw = p; }
        private void key(StringBuilder b) { b.append(connectorCount).append(':').append(availableCount)
                .append(':').append(maxPowerKw).append(';'); }
    }

    public static final class Destination {
        public final String address;
        public final Charging charging;
        private Destination(String a, Charging c) { address = a; charging = c; }
        private void key(StringBuilder b) {
            stringKey(b, address); b.append(charging == null ? '0' : '1');
            if (charging != null) charging.key(b);
        }
    }

    /** Raw meters take precedence over the rounded display string, independently of display unit. */
    public static final class Distance {
        public final int rawMeters, unit, meters;
        public final boolean hasRawMeters, hasUnit, derivedFromDisplay;
        public final String displayText;
        private Distance(int r, String d, int u, boolean hr, boolean hu) {
            rawMeters = r; displayText = d; unit = u; hasRawMeters = hr; hasUnit = hu;
            int decoded = hr ? (r >= 0 ? r : -1) : displayMeters(d, hu ? u : 0);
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
        private Snapshot(Stream s, long now) {
            routeEpoch = s.epoch; stateGeneration = s.generation; stepGeneration = s.stepGeneration;
            stateAt = s.stateAt; positionAt = s.positionAt; contentId = s.state.contentId;
            steps = s.state.steps; destinations = s.state.destinations; position = s.position;
            fresh = ageOk(now, s.lastAt, FRESH_MS);
            positionFresh = fresh && position != null && ageOk(now, positionAt, FRESH_MS);
            currentDistance = positionFresh && !steps.isEmpty() && position.distance != null ? position.distance.meters : -1;
        }
        public int currentIndex() { return fresh && !steps.isEmpty() ? 0 : -1; }
        /** Prefer a meaningful non-straight step; only use straight if no such step is present. */
        public int primaryIndex() {
            if (!fresh) return -1;
            int straight = -1;
            for (int i = 0; i < steps.size(); i++) {
                int type = steps.get(i).type();
                if (type == 36) { if (straight < 0) straight = i; }
                else if (meaningful(type)) return i;
            }
            return straight;
        }
        /** Candidate only. The renderer must retain this index and may not borrow step 0's distance. */
        public int laneIndex() {
            if (!fresh) return -1;
            for (int i = 0; i < steps.size(); i++) {
                Step step = steps.get(i);
                if (!step.lanes.isEmpty() || step.laneOverflow) return i;
            }
            return -1;
        }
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
        final String contentId, semanticKey;
        StateData(List<Step> s, List<Destination> d, byte[] raw) {
            steps = frozen(s); destinations = frozen(d); contentId = digest(raw);
            StringBuilder b = new StringBuilder();
            b.append(s.size()).append('[');
            for (Step step : s) stringKey(b, step.semanticKey);
            b.append(']').append(d.size()).append('[');
            for (Destination destination : d) destination.key(b);
            semanticKey = b.append(']').toString();
        }
    }

    private static final class Assembly {
        final int kind, length, crc;
        final long at;
        final byte[] bytes;
        int used;
        Assembly(int k, int l, int c, long t) { kind = k; length = l; crc = c; at = t; bytes = new byte[l]; }
    }

    private static final class Stream {
        Assembly assembly;
        StateData state;
        PositionData position;
        long epoch, generation, stepGeneration, stateAt, positionAt, lastAt;
        int commitKind, commitLength, commitCrc;
        long commitAt;
        boolean committed, canArm, suppress;
        boolean held;
        Diagnostics diagnostics;
    }

    public static boolean isEvent(int event) { return event >= BEGIN && event <= INVALID; }

    /**
     * Consume one transport callback. The return value is for the integration hook, not the native
     * receiver: every recognized transport event must be hidden from OEM maneuver processing.
     */
    public static int accept(Object receiver, String text, int side, int event,
                             int angle, int number, long now) {
        return accept(receiver, text, side, event, angle, number, now, false);
    }

    static synchronized int accept(Object receiver, String text, int side, int event,
                                    int angle, int number, long now, boolean inTunnel) {
        if (!isEvent(event)) return NOT_EVENT;
        if (receiver == null || now < 0) return REJECTED;
        Stream s = STREAMS.get(receiver);
        if (s == null) {
            if (event != BEGIN || STREAMS.size() >= MAX_RECEIVERS) return REJECTED;
            s = new Stream();
            STREAMS.put(receiver, s);
        }
        try {
            if (!kind(side)) return reject(s);
            if (event == INVALID) return reject(s);
            if (event == END) {
                if (s.assembly != null) return reject(s);
                // A mismatched END cannot leave any previous suppression scope open.
                boolean match = s.committed && side == s.commitKind && angle == s.commitLength && number == s.commitCrc;
                boolean invalidEnd = !s.committed && number == 0;
                if (!match && !invalidEnd) return reject(s);
                s.suppress = false; s.canArm = false; s.committed = false;
                return CONTROL;
            }
            if (event == BEGIN) {
                s.diagnostics = null;
                // hold() may have kept a message that then never finished; under a hold that is not an overlap.
                if (s.held && s.assembly != null && !ageOk(now, s.assembly.at, ASSEMBLY_MS)) s.assembly = null;
                if (s.assembly != null || s.committed) return reject(s); // overlapping or missing END
                if (angle < 0 || angle > MAX_BYTES || !empty(text)) return reject(s);
                s.assembly = new Assembly(side, angle, number, now);
                s.suppress = false;
                return CONTROL;
            }
            Assembly a = s.assembly;
            if (a == null || side != a.kind || number != a.crc || !ageOk(now, a.at, ASSEMBLY_MS)) return reject(s);
            if (event == CHUNK) {
                if (angle != a.used || text == null || text.length() == 0 || (text.length() & 1) != 0
                        || text.length() > CHUNK_BYTES * 2 || text.length() / 2 > a.length - a.used) return reject(s);
                for (int i = 0; i < text.length(); i += 2) {
                    int high = unhex(text.charAt(i)), low = unhex(text.charAt(i + 1));
                    if (high < 0 || low < 0) return reject(s);
                    a.bytes[a.used++] = (byte) ((high << 4) | low);
                }
                return CONTROL;
            }
            if (event != COMMIT || angle != a.length || a.used != a.length || !empty(text)) return reject(s);
            CRC32 crc = new CRC32();
            crc.update(a.bytes);
            if ((int) crc.getValue() != a.crc) return reject(s);
            // Diagnostic limits/failures are isolated from the original acceptance decision.
            Diagnostics diagnostic = inspectSafely(a.kind, a.bytes);
            int accepted;
            try {
                accepted = apply(s, a.kind, a.bytes, now, inTunnel);
            } catch (Throwable invalid) {
                reject(s);
                s.diagnostics = parsedSafely(diagnostic, REJECTED);
                return REJECTED;
            }
            s.diagnostics = parsedSafely(diagnostic, accepted);
            s.assembly = null;
            s.commitKind = a.kind; s.commitLength = a.length; s.commitCrc = a.crc; s.commitAt = now;
            s.committed = true;
            s.canArm = accepted > 0 && s.state != null;
            s.suppress = false;
            return accepted;
        } catch (Throwable ignored) {
            return reject(s);
        }
    }

    /** Called only after the integration layer has handled this complete rich update successfully. */
    public static synchronized boolean armSuppression(Object receiver, long now) {
        Stream s = STREAMS.get(receiver);
        if (s == null || !s.committed || !s.canArm || s.assembly != null || s.state == null
                || !ageOk(now, s.commitAt, SCOPE_MS)) return false;
        s.suppress = true;
        return true;
    }

    public static synchronized boolean suppressLegacy(Object receiver, long now) {
        Stream s = STREAMS.get(receiver);
        if (s == null || !s.suppress) return false;
        if (!ageOk(now, s.commitAt, SCOPE_MS)) {
            s.suppress = false; s.canArm = false;
            return false;
        }
        return true;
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
        s.held = true;
        if (s.assembly != null && ageOk(now, s.assembly.at, ASSEMBLY_MS)) return;
        // EV_LANES and the heartbeat can both run between COMMIT and END.
        // The matching END still needs the CRC and suppression scope.
        if (s.committed && ageOk(now, s.commitAt, SCOPE_MS)) return;
        s.assembly = null; s.suppress = false; s.canArm = false; s.committed = false;
    }

    public static synchronized boolean assembling(Object receiver, long now) {
        Stream s = STREAMS.get(receiver);
        return s != null && s.assembly != null && ageOk(now, s.assembly.at, ASSEMBLY_MS);
    }

    /** An explicit guidance end/disconnect is a hard boundary, even if the next route looks identical. */
    public static synchronized void end(Object receiver) { STREAMS.remove(receiver); }
    public static synchronized void endAll() { STREAMS.clear(); }

    private static int reject(Stream s) {
        s.assembly = null; s.state = null; s.position = null;
        s.suppress = false; s.canArm = false; s.committed = false; s.held = false;
        s.diagnostics = null;
        return REJECTED;
    }

    private static Diagnostics parsedSafely(Diagnostics diagnostic, int status) {
        try { return diagnostic == null ? null : diagnostic.parsed(status); }
        catch (Throwable ignored) { return null; }
    }

    /** Separate walker: does not reuse semantic Reader, construct strings, or retain bytes. */
    private static Diagnostics inspectSafely(int kind, byte[] bytes) {
        try {
            long sequence = nextDiagnosticSequence++;
            if (nextDiagnosticSequence <= 0) nextDiagnosticSequence = 1;
            ShapeScan scan = new ShapeScan();
            int status = DIAG_COMPLETE, level = -1;
            try {
                scan.root(new ShapeReader(bytes, 0, bytes.length, scan, DIAG_ROOT), kind);
            } catch (ShapeFailure failure) {
                status = failure.status; level = failure.level;
            } catch (Throwable unavailable) {
                status = DIAG_UNAVAILABLE;
            }
            return scan.freeze(sequence, kind, bytes.length, status, level);
        } catch (Throwable unavailable) { return null; }
    }

    private static final class StepCount {
        int laneFields;
        final List<LaneCount> lanes = new ArrayList<LaneCount>();
    }
    private static final class LaneCount {
        int directionFields;
        final List<DirectionCount> directions = new ArrayList<DirectionCount>();
    }
    private static final class DirectionCount { int shapes, recommendations; }
    private static final class FieldCount {
        final int level, number, wire;
        int count = 1;
        FieldCount(int l, int n, int w) { level = l; number = n; wire = w; }
    }
    private static final class ShapeFailure extends Exception {
        private static final long serialVersionUID = 1L;
        final int status, level;
        ShapeFailure(int s, int l) { status = s; level = l; }
    }

    private static final class ShapeScan {
        int fields, stepFields, unknownFields, destinationFields;
        boolean unknownOverflow;
        final List<StepCount> steps = new ArrayList<StepCount>();
        final List<FieldCount> unknown = new ArrayList<FieldCount>();
        void unknown(int level, int number, int wire) {
            unknownFields++;
            for (FieldCount field : unknown) {
                if (field.level == level && field.number == number && field.wire == wire) {
                    field.count++; return;
                }
            }
            if (unknown.size() >= MAX_DIAGNOSTIC_UNKNOWN) unknownOverflow = true;
            else unknown.add(new FieldCount(level, number, wire));
        }
        void root(ShapeReader r, int kind) throws ShapeFailure {
            while (r.more()) {
                int tag = r.tag(), field = tag >>> 3;
                if (kind == STATE_KIND && field == 1) {
                    stepFields++;
                    r.bound(steps.size(), MAX_STEPS);
                    StepCount step = new StepCount(); steps.add(step);
                    step(r.message(tag, DIAG_STEP), step);
                } else {
                    boolean known = kind == STATE_KIND ? field == 2 : field >= 1 && field <= 3;
                    if (known) r.wire(tag, 2);
                    else unknown(DIAG_ROOT, field, tag & 7);
                    // Field 2 is the destination list in both messages. 0x8007 has it where 0x8006 may not.
                    if (known && field == 2) destinationFields++;
                    r.skip(tag);
                }
            }
        }
        void step(ShapeReader r, StepCount step) throws ShapeFailure {
            while (r.more()) {
                int tag = r.tag(), field = tag >>> 3;
                if (field == 3) {
                    step.laneFields++;
                    r.bound(step.lanes.size(), MAX_LANES);
                    LaneCount lane = new LaneCount(); step.lanes.add(lane);
                    lane(r.message(tag, DIAG_LANE), lane);
                } else {
                    if (field == 1 || field == 2 || field == 4) r.wire(tag, 2);
                    else unknown(DIAG_STEP, field, tag & 7);
                    r.skip(tag);
                }
            }
        }
        void lane(ShapeReader r, LaneCount lane) throws ShapeFailure {
            while (r.more()) {
                int tag = r.tag(), field = tag >>> 3;
                if (field == 1) {
                    lane.directionFields++;
                    r.bound(lane.directions.size(), MAX_DIRECTIONS);
                    DirectionCount direction = new DirectionCount(); lane.directions.add(direction);
                    direction(r.message(tag, DIAG_DIRECTION), direction);
                } else {
                    unknown(DIAG_LANE, field, tag & 7); r.skip(tag);
                }
            }
        }
        void direction(ShapeReader r, DirectionCount direction) throws ShapeFailure {
            while (r.more()) {
                int tag = r.tag(), field = tag >>> 3;
                if (field == 1) { direction.shapes++; r.wire(tag, 0); }
                else if (field == 2) { direction.recommendations++; r.wire(tag, 0); }
                else unknown(DIAG_DIRECTION, field, tag & 7);
                r.skip(tag);
            }
        }
        Diagnostics freeze(long sequence, int kind, int length, int status, int level) {
            List<StepShape> stepShapes = new ArrayList<StepShape>();
            for (StepCount step : steps) {
                List<LaneShape> lanes = new ArrayList<LaneShape>();
                for (LaneCount lane : step.lanes) {
                    List<DirectionShape> directions = new ArrayList<DirectionShape>();
                    for (DirectionCount direction : lane.directions)
                        directions.add(new DirectionShape(direction.shapes, direction.recommendations));
                    lanes.add(new LaneShape(lane.directionFields, directions));
                }
                stepShapes.add(new StepShape(step.laneFields, lanes));
            }
            List<FieldShape> fields = new ArrayList<FieldShape>();
            for (FieldCount field : unknown)
                fields.add(new FieldShape(field.level, field.number, field.wire, field.count));
            return new Diagnostics(sequence, kind, length, status, CONTROL, level,
                    this.fields, stepFields, unknownFields, destinationFields, unknownOverflow,
                    frozen(stepShapes), frozen(fields));
        }
    }

    private static final class ShapeReader {
        private final byte[] bytes;
        private final int end, level;
        private final ShapeScan scan;
        private int at;
        ShapeReader(byte[] b, int a, int e, ShapeScan s, int l) {
            bytes = b; at = a; end = e; scan = s; level = l;
        }
        boolean more() { return at < end; }
        void bad() throws ShapeFailure { throw new ShapeFailure(DIAG_MALFORMED, level); }
        void bound(int count, int maximum) throws ShapeFailure {
            if (count >= maximum) throw new ShapeFailure(DIAG_LIMIT, level);
        }
        long varint() throws ShapeFailure {
            long value = 0;
            for (int n = 0; n < 10; n++) {
                if (at >= end) bad();
                int next = bytes[at++] & 255;
                if (n == 9 && next > 1) bad();
                value |= ((long) (next & 127)) << (7 * n);
                if (next < 128) return value;
            }
            bad(); return 0;
        }
        int tag() throws ShapeFailure {
            bound(scan.fields, MAX_DIAGNOSTIC_FIELDS);
            long value = varint();
            if (value <= 0 || value > 0xffffffffL || (value >>> 3) == 0) bad();
            int wire = (int) value & 7;
            if (wire != 0 && wire != 1 && wire != 2 && wire != 5) bad();
            scan.fields++;
            return (int) value;
        }
        void wire(int tag, int expected) throws ShapeFailure { if ((tag & 7) != expected) bad(); }
        int length() throws ShapeFailure {
            long length = varint();
            if (length < 0 || length > end - at) bad();
            return (int) length;
        }
        ShapeReader message(int tag, int childLevel) throws ShapeFailure {
            wire(tag, 2);
            int length = length(), begin = at;
            at += length;
            return new ShapeReader(bytes, begin, at, scan, childLevel);
        }
        void skip(int tag) throws ShapeFailure {
            int wire = tag & 7;
            if (wire == 0) { varint(); return; }
            int length = wire == 1 ? 8 : wire == 5 ? 4 : length();
            if (length > end - at) bad();
            at += length;
        }
    }

    private static int apply(Stream s, int wireKind, byte[] bytes, long now, boolean inTunnel) throws BadFrame {
        // Only the bridge which owns this exact, still displayed manoeuvre
        // may accept a position after a prolonged tunnel stop.
        long maxAge = !s.held ? FRESH_MS : inTunnel ? Long.MAX_VALUE : HOLD_MS;
        if (wireKind == STATE_KIND) {
            StateData next = state(new Reader(bytes), bytes);
            s.held = false;
            if (s.state == null || !ageOk(now, s.lastAt, maxAge)) {
                s.epoch = nextEpoch++;
                s.generation = 1; s.stepGeneration = 1; s.position = null; s.positionAt = 0;
            } else if (!s.state.semanticKey.equals(next.semanticKey)) {
                s.generation++;
                // There is no wire step ID. Even an unchanged first tuple can be the next of two
                // identical steps after the list advances. Only an entire semantic S repeat proves
                // that retaining the previous current-step estimate is unambiguous.
                s.stepGeneration++;
                s.position = null; s.positionAt = 0;
            }
            s.state = next; s.stateAt = now; s.lastAt = now;
            return STATE;
        }
        PositionData next = position(new Reader(bytes));
        s.held = false;
        if (s.state == null || !ageOk(now, s.lastAt, maxAge)) {
            // A position has no step identity. Never apply it to an expired or future state.
            s.state = null; s.position = null; s.positionAt = 0;
            return POSITION;
        }
        s.position = next; s.positionAt = now; s.lastAt = now;
        return POSITION;
    }

    private static boolean kind(int value) { return value == STATE_KIND || value == POSITION_KIND; }
    private static boolean empty(String value) { return value == null || value.length() == 0; }
    private static boolean ageOk(long now, long at, long max) { return now >= at && now - at <= max; }
    private static int unhex(char c) {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'f') return c - 'a' + 10;
        if (c >= 'A' && c <= 'F') return c - 'A' + 10;
        return -1;
    }
    private static boolean meaningful(int type) {
        return (type >= 3 && type <= 29) || (type >= 32 && type <= 50 && type != 36);
    }
    private static <T> List<T> frozen(List<T> values) {
        return Collections.unmodifiableList(new ArrayList<T>(values));
    }
    private static void stringKey(StringBuilder b, String text) {
        if (text == null) b.append("-1:");
        else b.append(text.length()).append(':').append(text);
        b.append(';');
    }
    private static String digest(byte[] bytes) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder out = new StringBuilder(hash.length * 2);
            for (byte value : hash) {
                int v = value & 255;
                out.append(Character.forDigit(v >>> 4, 16)).append(Character.forDigit(v & 15, 16));
            }
            return out.toString();
        } catch (Exception impossible) {
            throw new IllegalStateException("SHA-256 unavailable");
        }
    }

    private static int displayMeters(String text, int unit) {
        if (text == null || text.length() == 0 || text.length() > 24 || unit < 1 || unit > 7) return -1;
        boolean dot = false, digit = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c >= '0' && c <= '9') digit = true;
            else if (c == '.' && !dot) dot = true;
            else return -1;
        }
        if (!digit) return -1;
        try {
            double value = Double.parseDouble(text);
            double factor = unit == 2 || unit == 3 ? 1000.0 : unit == 4 || unit == 5 ? 1609.344
                    : unit == 6 ? 0.3048 : unit == 7 ? 0.9144 : 1.0;
            double meters = value * factor;
            if (!(meters >= 0.0) || meters > Integer.MAX_VALUE) return -1;
            return (int) Math.round(meters);
        } catch (NumberFormatException ignored) { return -1; }
    }

    private static StateData state(Reader r, byte[] raw) throws BadFrame {
        List<Step> steps = new ArrayList<Step>();
        List<Destination> destinations = new ArrayList<Destination>();
        boolean known = raw.length == 0; // an explicit empty state clears old steps
        while (r.more()) {
            int tag = r.tag();
            switch (tag >>> 3) {
                case 1: r.wire(tag, 2); limit(steps.size(), MAX_STEPS); steps.add(step(r.message())); known = true; break;
                case 2: r.wire(tag, 2); limit(destinations.size(), MAX_DESTINATIONS);
                    destinations.add(destination(r.message())); known = true; break;
                default: r.skip(tag);
            }
        }
        if (!known) throw new BadFrame();
        return new StateData(steps, destinations, raw);
    }

    private static Step step(Reader r) throws BadFrame {
        Maneuver maneuver = null; String instruction = null;
        List<Lane> lanes = new ArrayList<Lane>(); List<String> roads = new ArrayList<String>();
        int seen = 0;
        boolean overflow = false;
        while (r.more()) {
            int tag = r.tag(), field = tag >>> 3;
            if (field >= 1 && field <= 4 && field != 3) { seen = once(seen, field); r.wire(tag, 2); }
            switch (field) {
                case 1: maneuver = maneuver(r.message()); break;
                case 2: instruction = text(r.message()); break;
                case 3:
                    r.wire(tag, 2);
                    
                    // lane fields are wire-checked and skipped, the maneuver and the STATE are kept.
                    if (overflow || lanes.size() >= MAX_LANES) { overflow = true; r.skip(tag); break; }
                    Lane lane = lane(r.message());
                    if (lane.overflow) overflow = true;
                    else lanes.add(lane);
                    break;
                case 4: roads = roads(r.message()); break;
                default: r.skip(tag);
            }
        }
        return new Step(maneuver, instruction, lanes, roads, overflow);
    }

    private static Maneuver maneuver(Reader r) throws BadFrame {
        int type = 0, exit = -1, angle = -1, seen = 0;
        while (r.more()) {
            int tag = r.tag(), field = tag >>> 3;
            if (field >= 1 && field <= 3) { seen = once(seen, field); r.wire(tag, 0); }
            switch (field) {
                case 1: type = r.nonnegativeInt(); break;
                case 2: exit = r.int32(); break;
                case 3: angle = r.int32(); break;
                default: r.skip(tag);
            }
        }
        return new Maneuver(type, exit, angle, (seen & 2) != 0, (seen & 4) != 0, (seen & 8) != 0);
    }

    private static String text(Reader r) throws BadFrame {
        String value = null; int seen = 0;
        while (r.more()) {
            int tag = r.tag();
            if ((tag >>> 3) == 1) { seen = once(seen, 1); r.wire(tag, 2); value = r.string(); }
            else r.skip(tag);
        }
        return value;
    }

    private static List<String> roads(Reader r) throws BadFrame {
        List<String> roads = new ArrayList<String>();
        while (r.more()) {
            int tag = r.tag();
            if ((tag >>> 3) == 1) { r.wire(tag, 2); limit(roads.size(), MAX_ROAD_NAMES); roads.add(r.string()); }
            else r.skip(tag);
        }
        return roads;
    }

    private static Lane lane(Reader r) throws BadFrame {
        List<Direction> directions = new ArrayList<Direction>();
        boolean overflow = false;
        while (r.more()) {
            int tag = r.tag();
            if ((tag >>> 3) == 1) {
                r.wire(tag, 2);
                
                if (overflow || directions.size() >= MAX_DIRECTIONS) { overflow = true; r.skip(tag); }
                else directions.add(direction(r.message()));
            }
            else r.skip(tag);
        }
        if (overflow) directions.clear();
        return new Lane(directions, overflow);
    }

    private static Direction direction(Reader r) throws BadFrame {
        int shape = 0, seen = 0; boolean recommended = false;
        while (r.more()) {
            int tag = r.tag(), field = tag >>> 3;
            if (field == 1 || field == 2) { seen = once(seen, field); r.wire(tag, 0); }
            switch (field) {
                case 1: shape = r.nonnegativeInt(); break;
                case 2: int value = r.nonnegativeInt(); if (value > 1) throw new BadFrame(); recommended = value == 1; break;
                default: r.skip(tag);
            }
        }
        return new Direction(shape, recommended, (seen & 2) != 0, (seen & 4) != 0);
    }

    private static Destination destination(Reader r) throws BadFrame {
        String address = null; Charging charging = null; int seen = 0;
        while (r.more()) {
            int tag = r.tag(), field = tag >>> 3;
            if (field == 1 || field == 2) { seen = once(seen, field); r.wire(tag, 2); }
            switch (field) {
                case 1: address = r.string(); break;
                case 2: charging = charging(r.message()); break;
                default: r.skip(tag);
            }
        }
        return new Destination(address, charging);
    }

    private static Charging charging(Reader r) throws BadFrame {
        int connectors = -1, available = -1, power = -1, seen = 0;
        while (r.more()) {
            int tag = r.tag(), field = tag >>> 3;
            if (field >= 1 && field <= 3) { seen = once(seen, field); r.wire(tag, 0); }
            switch (field) {
                case 1: connectors = r.nonnegativeInt(); break;
                case 2: available = r.nonnegativeInt(); break;
                case 3: power = r.nonnegativeInt(); break;
                default: r.skip(tag);
            }
        }
        return new Charging(connectors, available, power);
    }

    private static PositionData position(Reader r) throws BadFrame {
        Distance distance = null; long seconds = -1; String road = null; int seen = 0;
        List<DestinationEstimate> destinations = new ArrayList<DestinationEstimate>();
        boolean known = false;
        while (r.more()) {
            int tag = r.tag(), field = tag >>> 3;
            if (field == 1 || field == 3) { seen = once(seen, field); r.wire(tag, 2); }
            switch (field) {
                case 1:
                    Reader sd = r.message(); int ds = 0;
                    while (sd.more()) {
                        int t = sd.tag(), f = t >>> 3;
                        if (f == 1 || f == 2) ds = once(ds, f);
                        if (f == 1) { sd.wire(t, 2); distance = distance(sd.message()); }
                        else if (f == 2) { sd.wire(t, 0); seconds = sd.time(); }
                        else sd.skip(t);
                    }
                    known = true; break;
                case 2: r.wire(tag, 2); limit(destinations.size(), MAX_DESTINATIONS);
                    destinations.add(destinationEstimate(r.message())); known = true; break;
                case 3: road = text(r.message()); known = true; break;
                default: r.skip(tag);
            }
        }
        if (!known) throw new BadFrame();
        return new PositionData(distance, seconds, destinations, road);
    }

    private static Distance distance(Reader r) throws BadFrame {
        int meters = -1, unit = 0, seen = 0; String text = null;
        while (r.more()) {
            int tag = r.tag(), field = tag >>> 3;
            if (field >= 1 && field <= 3) seen = once(seen, field);
            switch (field) {
                case 1: r.wire(tag, 0); meters = r.int32(); if (meters < -1) throw new BadFrame(); break;
                case 2: r.wire(tag, 2); text = r.string(); break;
                case 3: r.wire(tag, 0); unit = r.nonnegativeInt(); break;
                default: r.skip(tag);
            }
        }
        return new Distance(meters, text, unit, (seen & 2) != 0, (seen & 8) != 0);
    }

    private static DestinationEstimate destinationEstimate(Reader r) throws BadFrame {
        Distance distance = null; String arrival = null; long seconds = -1; int seen = 0;
        while (r.more()) {
            int tag = r.tag(), field = tag >>> 3;
            if (field >= 1 && field <= 3) seen = once(seen, field);
            switch (field) {
                case 1: r.wire(tag, 2); distance = distance(r.message()); break;
                case 2: r.wire(tag, 2); arrival = r.string(); break;
                case 3: r.wire(tag, 0); seconds = r.time(); break;
                default: r.skip(tag);
            }
        }
        return new DestinationEstimate(distance, arrival, seconds);
    }

    private static int once(int seen, int field) throws BadFrame {
        int bit = 1 << field;
        if ((seen & bit) != 0) throw new BadFrame();
        return seen | bit;
    }
    private static void limit(int size, int max) throws BadFrame { if (size >= max) throw new BadFrame(); }
    private static final class BadFrame extends Exception { private static final long serialVersionUID = 1L; }
    private static final class Budget { int fields; }

    /** Bounds-checked protobuf wire reader: types 0/1/2/5; groups and invalid tags fail. */
    private static final class Reader {
        final byte[] bytes;
        final int end;
        final Budget budget;
        int at;
        Reader(byte[] b) throws BadFrame {
            if (b == null || b.length > MAX_BYTES) throw new BadFrame();
            bytes = b; end = b.length; budget = new Budget();
        }
        Reader(byte[] b, int a, int e, Budget shared) { bytes = b; at = a; end = e; budget = shared; }
        boolean more() { return at < end; }
        long varint() throws BadFrame {
            long value = 0;
            for (int i = 0; i < 10; i++) {
                if (at >= end) throw new BadFrame();
                int b = bytes[at++] & 255;
                if (i == 9 && b > 1) throw new BadFrame();
                value |= (long) (b & 127) << (i * 7);
                if ((b & 128) == 0) return value;
            }
            throw new BadFrame();
        }
        int tag() throws BadFrame {
            if (++budget.fields > MAX_FIELDS) throw new BadFrame();
            long v = varint();
            if (v <= 0 || v > 0xffffffffL || (v >>> 3) == 0 || (v & 7) == 3 || (v & 7) == 4
                    || (v & 7) == 6 || (v & 7) == 7) throw new BadFrame();
            return (int) v;
        }
        void wire(int tag, int expected) throws BadFrame { if ((tag & 7) != expected) throw new BadFrame(); }
        int int32() throws BadFrame {
            long v = varint();
            if ((v >= 0 && v <= 0xffffffffL) || v == (long) (int) v) return (int) v;
            throw new BadFrame();
        }
        int nonnegativeInt() throws BadFrame { int v = int32(); if (v < 0) throw new BadFrame(); return v; }
        long time() throws BadFrame { long v = varint(); if (v < -1) throw new BadFrame(); return v; }
        int length() throws BadFrame {
            long size = varint();
            if (size < 0 || size > end - at) throw new BadFrame();
            return (int) size;
        }
        Reader message() throws BadFrame {
            int size = length(), begin = at;
            at += size;
            return new Reader(bytes, begin, at, budget);
        }
        String string() throws BadFrame {
            int size = length();
            if (size > MAX_STRING_BYTES) throw new BadFrame();
            try {
                String value = UTF8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes, at, size)).toString();
                at += size;
                return value;
            } catch (CharacterCodingException invalid) { throw new BadFrame(); }
        }
        void skip(int tag) throws BadFrame {
            int wire = tag & 7;
            if (wire == 0) { varint(); return; }
            int size;
            if (wire == 1) size = 8;
            else if (wire == 5) size = 4;
            else if (wire == 2) size = length();
            else throw new BadFrame();
            if (size > end - at) throw new BadFrame();
            at += size;
        }
    }
}
