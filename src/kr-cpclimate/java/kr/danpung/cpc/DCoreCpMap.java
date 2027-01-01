// SPDX-License-Identifier: GPL-3.0-or-later
// Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI).
package kr.danpung.cpc;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import static kr.danpung.dnative.DCarPlayBridge.vehicle;

/** DCC4의 정규화된 관측값·연산과 CarPlay CAF의 속성 사이를 변환한다. */
final class DCoreCpMap {
    private DCoreCpMap() {}
    static final int HVAC_KNOWN_BIT = 1 << 28, HVAC_ON_BIT = 1 << 29;
    static final int AUTO_OP = 12;
    static final int SLOTS = 40;
    private static final int WORDS = AaClimateMap.REPLY_WORDS;
    private static final int READ = 1, GOALS = 132, COMMANDS = 3;
    private static final int BOOL = 1, LONG = 2, DOUBLE = 3;

    static Map<Long,Object> readings(int[] words, int caps) {
        Map<Long,Object> values = new LinkedHashMap<Long,Object>(48);
        if (words == null || words.length != WORDS) return values;
        int[] table = new int[SLOTS * 4];
        System.arraycopy(words, 0, table, 0, WORDS);
        int count = vehicle(READ, caps, 0, 0, table, 0, 0);
        for (int i = 0; i < count * 4; i += 4) {
            int value = table[i+2];
            long id = table[i];
            switch (table[i+1]) {
                case BOOL: values.put(id, value != 0); break;
                case LONG: values.put(id, (long)value); break;
                case DOUBLE: values.put(id, value / 2.0); break;
                default: throw new IllegalStateException("climate type");
            }
        }
        return values;
    }

    static int type(Object v) {
        return v instanceof Boolean ? BOOL : v instanceof Long ? LONG :
                v instanceof Double ? DOUBLE : v == null ? 0 : 4;
    }

    static long raw(Object v) {
        if (v instanceof Long) return (Long)v;
        if (v instanceof Double) return Double.doubleToRawLongBits((Double)v);
        return Boolean.TRUE.equals(v) ? 1 : 0;
    }

    /** Preserve absent/null, the VM number class, and all 64 bits up to the native planner. */
    static void capture(Map<?,?> values, Object key, int[] out, int at) {
        Object v = values.get(key);
        if (v == null && !values.containsKey(key)) return;
        long bits = v instanceof Integer ? ((Integer)v).longValue() : raw(v);
        out[at] = v instanceof Integer ? 5 : v == null ? 6 : type(v);
        out[at+1] = (int)(bits >>> 32);
        out[at+2] = (int)bits;
    }

    static int writePlan(int facts, int count, int steps, long iid, Object v) {
        return vehicle(135, facts | type(v) << 8, count, steps, null, iid, raw(v));
    }

    static boolean driverOnlyOperable(int[] words) {
        return vehicle(6, 0, 0, 0, words, 0, 0) == 1;
    }

    static boolean canWrite(int[] w, int caps, long iid, Object value) {
        return iid == (int)iid && vehicle(4, caps, (int)iid, type(value), w, raw(value), 0) == 1;
    }

    static boolean inRange(int range, Object value) {
        return vehicle(11, range, type(value), 0, null, raw(value), 0) == 1;
    }

    // Only climate service IIDs cross the boundary. Preserve map order, exact
    // Double/Long bits, and null versus an unrelated type. Never copy strings.
    private static int encode(int[] rows, int offset, Map<Long,Object> map) {
        int start = offset;
        for (Map.Entry<Long,Object> entry : map.entrySet()) {
            long id = entry.getKey();
            if (vehicle(87,0,0,0,null,id,0)<=0) continue;
            if (offset>rows.length-4) return -1;
            Object v = entry.getValue();
            long bits = raw(v);
            rows[offset++] = (int)id;
            rows[offset++] = type(v);
            rows[offset++] = (int)(bits >>> 32);
            rows[offset++] = (int)bits;
        }
        return (offset - start) / 4;
    }

    static int[] table(Map<Long,Object> written, Map<Long,Object> now) {
        int size = vehicle(131, written.size(), now.size(), 0, null, 0, 0);
        return size > 0 ? new int[size] : null;
    }

    static int plan(int[] rows, int[] words, Map<Long,Object> written, Map<Long,Object> now,
                    int steps, int mode) {
        if (rows == null) return -1;
        if (words != null) {
            if (words.length != WORDS) return -1;
            System.arraycopy(words, 0, rows, 0, WORDS);
        }
        int changed = encode(rows, WORDS, written);
        if (changed<0) return -1;
        int current = encode(rows, WORDS + 4 * changed, now);
        if (current<0) return -1;
        return vehicle(words == null ? COMMANDS : GOALS, steps, mode, changed, rows, current, 0);
    }

    // Header and ordered DCL1 rows come from a single native plan.
    static int[] goals(Map<Long,Object> written, Map<Long,Object> now, int steps, int[] words) {
        if (words == null) return null;
        int[] rows = table(written, now);
        int count = plan(rows, words, written, now, steps, 0);
        return count > 0 ? Arrays.copyOf(rows, 2 + 4 * count) : null;
    }
}
