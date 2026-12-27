// SPDX-License-Identifier: GPL-3.0-or-later
// From CarPlay Ultra-Lite 1.0.0 (cp-climate contributors, GPL-3.0-or-later) mod/src/ioniq6/cpclimate/Opack.java,
// modified 2026-11-11 for Danpung (package kr.danpung.cpc; climate only). Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI).
package kr.danpung.cpc;

import java.util.List;
import java.util.Map;

/** Diagnostic formatting of the Java view already materialized by libDCarPlay.
 * A data field can contain nested OPACK, including pluginData. Share the
 * depth and output bounds across those fields and the surrounding message. */
final class Opack {
    private final StringBuilder line = new StringBuilder();
    private int remaining = OpackCodec.MAX_OUTPUT_BYTES;
    private int visits = OpackCodec.MAX_VISITS;

    static String show(Object value) {
        try {
            Opack out = new Opack();
            out.append(value, 1);
            return out.line.toString();
        } catch (IllegalArgumentException invalid) { return null; }
    }

    private void append(Object v, int depth) {
        if (--visits < 0 || depth > OpackCodec.MAX_DEPTH || line.length() > OpackCodec.MAX_OUTPUT_BYTES)
            throw new IllegalArgumentException();
        if (v instanceof String) line.append('"').append(v).append('"');
        else if (v instanceof OpackCodec.Uuid) hex(((OpackCodec.Uuid) v).b, "uuid:");
        else if (v instanceof byte[] || v instanceof OpackCodec.Raw) {
            byte[] data = v instanceof byte[] ? (byte[]) v : ((OpackCodec.Raw) v).b;
            remaining -= data.length;
            if (remaining < 0) throw new IllegalArgumentException();
            Object inner = null;
            boolean decoded = false;
            try {
                if (data.length != 0) { inner = OpackCodec.decode(data); decoded = true; }
            } catch (IllegalArgumentException opaque) { }
            if (decoded) {
                if (v instanceof byte[]) line.append("opack");
                append(inner, depth + 1);
            } else {
                line.append('<').append(data.length).append(" bytes");
                if (data.length <= 16) hex(data, " ");
                line.append('>');
            }
        } else if (v instanceof List || v instanceof Map) {
            boolean map = v instanceof Map;
            line.append(map ? '{' : '[');
            boolean comma = false;
            for (Object item : map ? ((Map<?, ?>) v).entrySet() : (List<?>) v) {
                if (comma) line.append(", ");
                if (map) {
                    Map.Entry<?, ?> e = (Map.Entry<?, ?>) item;
                    append(e.getKey(), depth + 1);
                    line.append(": ");
                    item = e.getValue();
                }
                append(item, depth + 1);
                comma = true;
            }
            line.append(map ? '}' : ']');
        } else line.append(v);
        if (line.length() > OpackCodec.MAX_OUTPUT_BYTES) throw new IllegalArgumentException();
    }

    private void hex(byte[] bytes, String prefix) {
        line.append(prefix);
        for (byte b : bytes) line.append(Character.forDigit((b >>> 4) & 15, 16)).append(Character.forDigit(b & 15, 16));
    }
}
