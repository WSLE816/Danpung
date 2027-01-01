// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.dtbt;

import java.nio.ByteBuffer;
import java.io.IOException;
import kr.danpung.usbexisting.WirelessPolicy;

/** DTB1 전용 JNI 경계. 프레임 검사와 응답 인코딩은 Rust에서 수행한다. */
final class TbtFrame {
    static final int TBT = 1, LANE = 2, REMAIN = 3, CLU14 = 4, TRAP = 5, TURNS = 6, AA = 7;

    private TbtFrame() { }

    static int required(int kind, int bytes) {
        return WirelessPolicy.decide(710,kind,bytes,0,0,0,0);
    }

    static boolean validate(int kind, byte[] payload) {
        return accepts(kind, payload, 0);
    }

    static boolean accepts(int kind, byte[] payload, int role) {
        byte[] result = WirelessPolicy.packet(710,kind,role,0,payload);
        return result != null && result.length == 4 && ByteBuffer.wrap(result).getInt() == 1;
    }

    static ByteBuffer header(byte[] bytes, int expected) throws IOException {
        byte[] view = WirelessPolicy.packet(712,expected,0,0,bytes);
        if (view == null || view.length != 20) throw new IOException("DTB1 request");
        return ByteBuffer.wrap(view);
    }

    static byte[] reply(int kind, int status, int seq, int caps, byte[] payload) throws IOException {
        byte[] frame = WirelessPolicy.packet(713,kind | (status << 8),seq,caps,
                payload == null ? new byte[0] : payload);
        if (frame == null) throw new IOException("DTB1 response");
        return frame;
    }
}
