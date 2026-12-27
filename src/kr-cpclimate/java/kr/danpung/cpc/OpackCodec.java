// SPDX-License-Identifier: GPL-3.0-or-later
// From CarPlay Ultra-Lite 1.0.0 (cp-climate contributors, GPL-3.0-or-later) mod/src/ioniq6/cpclimate/OpackCodec.java,
// modified 2026-11-11 for Danpung (package kr.danpung.cpc; climate only). Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI).
package kr.danpung.cpc;

import java.io.ByteArrayOutputStream;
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

    /** a value already in OPACK */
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
    private int[] nodes;
    private int at;
    private final byte[] packet;
    private final Object[] objects;
    private final ByteArrayOutputStream pool;

    private OpackCodec(int[] nodes, byte[] packet) {
        this.nodes = nodes;
        this.packet = packet;
        objects = packet == null ? null : new Object[nodes.length / 3];
        pool = packet == null ? new ByteArrayOutputStream() : null;
    }

    static Object decode(byte[] packet) {
        if (packet == null) throw new IllegalArgumentException("null");
        if (packet.length > MAX_OUTPUT_BYTES) throw new IllegalArgumentException("opack output budget exceeded");
        int[] nodes = DCarPlayBridge.opackDecode(packet);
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

    static byte[] encode(Object value) {
        OpackCodec adapter = new OpackCodec(new int[96], null);
        adapter.add(value, 1);
        byte[] result = DCarPlayBridge.opackEncode(Arrays.copyOf(adapter.nodes, adapter.at), adapter.pool.toByteArray());
        if (result == null) throw new IllegalArgumentException("invalid OPACK value or opack output budget exceeded");
        return result;
    }

    private void node(int type, int a, int b) {
        if (at == MAX_VISITS * 3) throw new IllegalArgumentException("opack visit budget exceeded");
        if (at == nodes.length) nodes = Arrays.copyOf(nodes, Math.min(nodes.length * 2, MAX_VISITS * 3));
        nodes[at++] = type;
        nodes[at++] = a;
        nodes[at++] = b;
    }

    private void bytes(int type, byte[] data) {
        if (data == null || data.length > MAX_OUTPUT_BYTES - pool.size())
            throw new IllegalArgumentException("opack output budget exceeded");
        node(type, pool.size(), data.length);
        pool.write(data, 0, data.length);
    }

    private void add(Object v, int depth) {
        // Bound even a cyclic object graph before calling native code.
        if (depth > MAX_DEPTH) throw new IllegalArgumentException("deep");
        if (v == null) node(NIL, 0, 0);
        else if (v instanceof Boolean) node((Boolean) v ? YES : NO, 0, 0);
        else if (v instanceof Integer || v instanceof Long) {
            long n = ((Number) v).longValue();
            node(INTEGER, (int) n, (int) (n >>> 32));
        } else if (v instanceof Double || v instanceof Float) {
            long n = Double.doubleToLongBits(((Number) v).doubleValue());
            node(DECIMAL, (int) n, (int) (n >>> 32));
        } else if (v instanceof String) {
            if (((String) v).length() > MAX_OUTPUT_BYTES - pool.size())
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

    static Long asLong(Object v) {
        return v instanceof Long ? (Long) v : v instanceof Integer ? Long.valueOf((Integer) v) : null;
    }
}
