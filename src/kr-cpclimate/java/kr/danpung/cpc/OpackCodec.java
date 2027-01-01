// SPDX-License-Identifier: GPL-3.0-or-later
// From CarPlay Ultra-Lite 1.0.0 (cp-climate contributors, GPL-3.0-or-later) mod/src/ioniq6/cpclimate/OpackCodec.java,
// modified 2026-11-11 for Danpung (package kr.danpung.cpc; climate only). Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI).
package kr.danpung.cpc;

import java.util.ArrayList;
import java.util.Arrays;
import kr.danpung.dnative.DCarPlayBridge;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * OPACK to and from plain Java values: null, Boolean, Long, Double, String, byte[] (data),
 * Uuid, List, Map (in order), and Raw (bytes already OPACK, written as they are). Writes as
 * LIVI opack.rs does (no back-references, so Raw pieces can be put anywhere).
 * Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI).
 */
final class OpackCodec {
    static final int MAX_DEPTH = 64;
    static final int MAX_VISITS = 32768;
    static final int MAX_OUTPUT_BYTES = 2 * 1024 * 1024;
    private static final java.nio.charset.Charset UTF8 = java.nio.charset.Charset.forName("UTF-8");

    static final class Uuid {
        final byte[] b;

        Uuid(byte[] b) {
            this.b = b;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Uuid && java.util.Arrays.equals(b, ((Uuid) o).b);
        }

        @Override
        public int hashCode() {
            return java.util.Arrays.hashCode(b);
        }
    }

    /** Owned immutable OPACK, such as the filtered accessory catalogue. */
    static final class Raw {
        final byte[] b;

        Raw(byte[] b) {
            this.b = b;
        }
    }

    // Preorder object adapter. Rust validates lengths, references, counts,
    // the expansion budget and trailing bytes before any container is built.
    private static final int NIL = 0, YES = 1, NO = 2, INTEGER = 3, DECIMAL = 4, UUID = 5,
            TEXT = 6, DATA = 7, ARRAY = 8, MAP = 9, REF = 10, RAW = 11;
    // Scalar equality stays with the JVM (Integer and Long are distinct).
    // Structural comparison, raw bytes and ordered entries belong to Rust.
    private Map<Object, Integer> labels;
    private int wordLimit = MAX_VISITS * 3;
    private int byteLimit = MAX_OUTPUT_BYTES;
    private int[] nodes;
    private int at;
    private final byte[] packet;
    private final Object[] objects;
    // Two transfer words followed by complete triples. The backing arrays
    // stay local to this synchronous call, including when there is spare space.
    private static final int HEADER = 2;
    private static final byte[] EMPTY = new byte[0];
    private byte[] pool = EMPTY;
    private int used;

    private OpackCodec(int[] nodes, byte[] packet) {
        this.nodes = nodes;
        this.packet = packet;
        objects = packet == null ? null : new Object[nodes.length / 3];
    }

    static Object decode(byte[] packet) { return decode(packet, null); }

    static Object decode(byte[] packet, int[] envelope) {
        if (packet == null) throw new IllegalArgumentException("null");
        if (envelope == null && packet.length > MAX_OUTPUT_BYTES) throw new IllegalArgumentException("opack output budget exceeded");
        int[] nodes = DCarPlayBridge.opackDecode(packet, envelope);
        if (nodes != null && nodes.length == 1) {
            if (nodes[0] == -2) throw new IllegalArgumentException("opack visit budget exceeded");
            if (nodes[0] == -3) throw new IllegalArgumentException("opack output budget exceeded");
            if (nodes[0] == -4) throw new IllegalArgumentException("deep");
        }
        if (nodes == null || nodes.length == 0 || nodes.length % 3 != 0)
            throw new IllegalArgumentException("invalid OPACK");
        return new OpackCodec(nodes, packet).read();
    }

    private Object read() {
        int slot = at / 3, type = nodes[at++], a = nodes[at++], b = nodes[at++];
        long number = ((long) b << 32) | (a & 0xffffffffL);
        switch (type) {
            case NIL: return null;
            case YES: return Boolean.TRUE;
            case NO: return Boolean.FALSE;
            case INTEGER: return objects[slot] = Long.valueOf(number);
            case DECIMAL: return objects[slot] = Double.valueOf(Double.longBitsToDouble(number));
            case UUID: return objects[slot] = new Uuid(Arrays.copyOfRange(packet, a, a + b));
            case TEXT: return objects[slot] = new String(packet, a, b, UTF8);
            case DATA: return objects[slot] = Arrays.copyOfRange(packet, a, a + b);
            case REF: return objects[a];
            case ARRAY:
                List<Object> items = new ArrayList<Object>(a);
                for (int i = 0; i < a; i++) items.add(read());
                return items;
            case MAP:
                Map<Object, Object> map = new LinkedHashMap<Object, Object>();
                for (int i = 0; i < a; i++) map.put(read(), read());
                return map;
            default: throw new IllegalArgumentException("unknown OPACK value");
        }
    }

    static byte[] encode(Object value) { return encode(value, false); }

    static byte[] encode(Object value, boolean plugin) {
        OpackCodec adapter = new OpackCodec(new int[HEADER + 48], null);
        adapter.add(value, 1);
        if (plugin) adapter.nodes[HEADER] |= 1 << 8;
        return adapter.finish();
    }

    static byte[] reply(int kind, Object ticket, Object values, Object errors) {
        OpackCodec adapter = new OpackCodec(new int[HEADER + 48], null);
        adapter.node(13 | (1 << 8), kind, 0);
        adapter.add(ticket, 2);
        adapter.add(values, 2);
        adapter.add(errors, 2);
        return adapter.finish();
    }

    private int[] transfer() {
        nodes[0] = 0x44500000 | at;
        nodes[1] = used;
        return nodes;
    }

    private byte[] finish() {
        byte[] result = DCarPlayBridge.opackEncode(transfer(), pool);
        if (result == null) throw new IllegalArgumentException("invalid OPACK value or opack output budget exceeded");
        return result;
    }

    private void node(int type, int a, int b) {
        if (at == wordLimit) throw new IllegalArgumentException("opack visit budget exceeded");
        if (at + HEADER == nodes.length)
            nodes = Arrays.copyOf(nodes, HEADER + Math.min(at * 2, wordLimit));
        nodes[HEADER + at++] = type;
        nodes[HEADER + at++] = a;
        nodes[HEADER + at++] = b;
    }

    private void bytes(int type, byte[] data) {
        if (data == null || data.length > byteLimit - used)
            throw new IllegalArgumentException("opack output budget exceeded");
        node(type, used, data.length);
        int end = used + data.length;
        // Use the immutable catalogue directly for a numeric ticket. The next
        // nonempty span always grows the array before writing into it.
        if (used == 0 && type == RAW) {
            pool = data;
            used = end;
            return;
        }
        if (end > pool.length)
            pool = Arrays.copyOf(pool, Math.min(byteLimit, Math.max(end, Math.max(32, pool.length * 2))));
        System.arraycopy(data, 0, pool, used, data.length);
        used = end;
    }

    private void add(Object v, int depth) {
        // Bound even a cyclic object graph before calling native code.
        if (depth > MAX_DEPTH) throw new IllegalArgumentException("deep");
        if (labels != null && !(v instanceof Map || v instanceof List || v instanceof byte[])) {
            Integer label = labels.get(v);
            if (label == null) {
                label = labels.size();
                labels.put(v, label);
            }
            node(12, label, 0);
        } else if (v == null) node(NIL, 0, 0);
        else if (v instanceof Boolean) node((Boolean) v ? YES : NO, 0, 0);
        else if (v instanceof Integer || v instanceof Long) {
            long n = ((Number) v).longValue();
            node(INTEGER, (int) n, (int) (n >>> 32));
        } else if (v instanceof Double || v instanceof Float) {
            long n = Double.doubleToLongBits(((Number) v).doubleValue());
            node(DECIMAL, (int) n, (int) (n >>> 32));
        } else if (v instanceof String) {
            if (((String) v).length() > MAX_OUTPUT_BYTES - used)
                throw new IllegalArgumentException("opack output budget exceeded");
            bytes(TEXT, ((String) v).getBytes(UTF8));
        } else if (v instanceof byte[]) bytes(DATA, (byte[]) v);
        else if (v instanceof Uuid) bytes(UUID, ((Uuid) v).b);
        else if (v instanceof Raw) bytes(RAW, ((Raw) v).b);
        else if (v instanceof List) {
            List<?> items = (List<?>) v;
            node(ARRAY, items.size(), 0);
            for (Object item : items) add(item, depth + 1);
        } else if (v instanceof Map) {
            Map<?, ?> map = (Map<?, ?>) v;
            node(MAP, map.size(), 0);
            for (Map.Entry<?, ?> e : map.entrySet()) {
                add(e.getKey(), depth + 1);
                add(e.getValue(), depth + 1);
            }
        } else throw new IllegalArgumentException("can't write " + v.getClass().getName());
    }

    private byte[] view(int mode) {
        return DCarPlayBridge.opackView(mode, transfer(), pool);
    }

    static boolean same(Object a, Object b) {
        if (a == b) return true;
        if (!(a instanceof Map || a instanceof List || a instanceof byte[])) return a != null && a.equals(b);
        try {
            OpackCodec adapter = new OpackCodec(new int[HEADER + 48], null);
            adapter.labels = new java.util.HashMap<Object, Integer>();
            adapter.add(a, 1);
            int split = adapter.at;
            // Each operand has its own budget. The right operand cannot
            // exceed the left in an equal pair, even for large byte strings.
            adapter.wordLimit = split * 2;
            adapter.byteLimit = adapter.used * 2;
            adapter.add(b, 1);
            byte[] answer = adapter.view(split);
            return answer != null && answer.length == 1 && answer[0] == 1;
        } catch (IllegalArgumentException invalid) { return false; }
    }

    static byte[] describe(Object value, boolean summary) {
        try {
            OpackCodec adapter = new OpackCodec(new int[HEADER + 48], null);
            adapter.add(value, 1);
            return adapter.view(summary ? -1 : 0);
        } catch (IllegalArgumentException invalid) { return null; }
    }

    static Long asLong(Object v) {
        return v instanceof Long ? (Long) v : v instanceof Integer ? Long.valueOf((Integer) v) : null;
    }
}
