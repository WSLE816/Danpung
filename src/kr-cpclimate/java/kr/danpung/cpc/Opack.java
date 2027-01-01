// SPDX-License-Identifier: GPL-3.0-or-later
// From CarPlay Ultra-Lite 1.0.0 (cp-climate contributors, GPL-3.0-or-later) mod/src/ioniq6/cpclimate/Opack.java,
// modified 2026-11-11 for Danpung (package kr.danpung.cpc; climate only). Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI).
package kr.danpung.cpc;

/** Only Dalvik decimal spelling needs a VM call. All other text is UTF-8. */
final class Opack {
    static String show(Object value) { return text(OpackCodec.describe(value, false)); }

    static String text(byte[] stream) {
        if (stream == null || stream.length > OpackCodec.MAX_OUTPUT_BYTES) return null;
        java.nio.charset.Charset utf8 = java.nio.charset.Charset.forName("UTF-8");
        StringBuilder out = null;
        int start = 0;
        for (int at = 0; at < stream.length; at++) {
            if (stream[at] != -1) continue;
            if (stream.length - at < 10 || stream[at+1] != 4) return null;
            if (out == null) out = new StringBuilder();
            out.append(new String(stream, start, at - start, utf8));
            out.append(java.nio.ByteBuffer.wrap(stream, at + 2, 8).order(java.nio.ByteOrder.LITTLE_ENDIAN).getDouble());
            if (out.length() > OpackCodec.MAX_OUTPUT_BYTES) return null;
            at += 9;
            start = at + 1;
        }
        if (out == null) return new String(stream, utf8);
        out.append(new String(stream, start, stream.length - start, utf8));
        if (out.length() > OpackCodec.MAX_OUTPUT_BYTES) return null;
        return out.toString();
    }
}
