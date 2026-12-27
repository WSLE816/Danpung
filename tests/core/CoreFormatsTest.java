package kr.danpung.cpc;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

/** 차량 없이 테마·공조 직렬화와 인증 실패 처리를 확인한다. */
public final class CoreFormatsTest {
    static void verify(boolean value, String name) {
        if (!value) throw new AssertionError(name);
    }

    public static void main(String[] args) {
        System.load(args[0]);
        Map<String, Object> value = new LinkedHashMap<String, Object>();
        value.put("표시", Arrays.asList("왼쪽", "오른쪽"));
        value.put("켜짐", Boolean.TRUE);
        verify(value.equals(Bplist.decode(Bplist.encode(value))), "테마 속성 목록 왕복");
        verify(value.equals(OpackCodec.decode(OpackCodec.encode(value))), "공조 OPACK 왕복");

        byte[] plain = {0, 1, 2, 3, 4};
        byte[] aad = {5, 6};
        int[] key = new int[8];
        int[] nonce = ChaChaPoly.nonce(1);
        byte[] cipher = ChaChaPoly.seal(key, nonce, plain, 0, plain.length, aad);
        byte[] decoded = ChaChaPoly.open(key, nonce, cipher, 0, plain.length, aad, 0, aad.length);
        verify(Arrays.equals(plain, decoded), "암호문 왕복");
        cipher[0] ^= 1;
        verify(ChaChaPoly.open(key, nonce, cipher, 0, plain.length, aad, 0, aad.length) == null, "변경된 암호문 거부");
        System.out.println("직렬화 및 인증 4/4");
    }
}
