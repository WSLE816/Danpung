package kr.danpung;

import kr.danpung.dnative.DLanesCodec;

/** 공통 차선 입력을 고정 JNI 워드로 옮긴다. */
final class DanpungPhoneFrame {
    private DanpungPhoneFrame() { }

    static int summary(byte[] frame) { return DLanesCodec.summary(frame); }

    static int legacy(String text, byte[] out) {
        byte[] ascii = new byte[text.length()];
        for (int i = 0; i < ascii.length; i++) {
            char c = text.charAt(i);
            ascii[i] = c <= 127 ? (byte)c : -1;
        }
        return DLanesCodec.legacy(ascii, out);
    }
}
