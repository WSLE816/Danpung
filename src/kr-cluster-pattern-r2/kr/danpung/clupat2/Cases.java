// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.clupat2;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.util.ArrayList;
import kr.danpung.usbexisting.WirelessPolicy;

/** Only the resource in the pinned JAR can be sent to the native selector. */
final class Cases {
    private Cases() { }
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final byte[] TABLE;
    static {
        InputStream raw = Cases.class.getResourceAsStream("cases.bin");
        if (raw == null) throw new IllegalStateException("missing pattern table");
        try {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] block = new byte[1024];
            for (int n; (n = raw.read(block)) > 0;) {
                if (buf.size() + n > 8192) throw new IOException("pattern size");
                buf.write(block, 0, n);
            }
            TABLE = buf.toByteArray();
        } catch (IOException bad) {
            throw new ExceptionInInitializerError(bad);
        } finally { try { raw.close(); } catch (IOException ignored) { } }
    }

    static int parseTypes(String csv) {
        byte[] mask = WirelessPolicy.packet(700, 0, 0, 0, csv.getBytes(UTF8));
        return mask == null ? -1 : mask[0];
    }

    static String typeNames(int mask) {
        return new String(WirelessPolicy.packet(704, mask, 0, 0, new byte[0]), UTF8);
    }

    static String listText() { return new String(WirelessPolicy.packet(706,0,0,0,TABLE),UTF8); }
    static byte[] list() { return WirelessPolicy.packet(701, 0, 0, 0, TABLE); }
    static Main.Call[] step(char id, int index) { return calls(WirelessPolicy.packet(702, id, index, 0, TABLE)); }
    static Main.Call[] clearSequence(int mask) { return calls(WirelessPolicy.packet(703, mask, 0, 0, TABLE)); }

    private static Main.Call[] calls(byte[] frames) {
        if (frames == null || frames.length == 0) return null;
        ByteBuffer in = ByteBuffer.wrap(frames);
        ArrayList<Main.Call> calls = new ArrayList<Main.Call>();
        while (in.hasRemaining()) {
            int kind = in.get(), n = in.get();
            if (kind == Main.LANE) {
                byte[] lane = new byte[81];
                in.get(lane);
                calls.add(new Main.Call(kind, lane, null, 0, 0));
            } else {
                int[] args = new int[n];
                for (int i=0; i<n; i++) args[i] = in.getInt();
                calls.add(kind == Main.TBT ? new Main.Call(kind, null, args, in.getFloat(), in.getFloat())
                        : new Main.Call(kind, null, args, 0, 0));
            }
        }
        return calls.toArray(new Main.Call[calls.size()]);
    }
}
