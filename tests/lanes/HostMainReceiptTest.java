// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import android.os.SystemProperties;
import java.util.Random;

/** 허용하는 숫자 형식과 현재 소유자 검증을 나누어 확인한다. */
public final class HostMainReceiptTest {
    private static boolean reference(int role, String token, long now) {
        if (now < 0 || token.length() > 90) return false;
        String[] fields = token.split(";", -1);
        if (fields.length != 6) return false;
        long[] values = new long[6];
        for (int i = 0; i < fields.length; i++) {
            String word = fields[i];
            if (word.isEmpty() || word.length() > 19) return false;
            for (int j = 0; j < word.length(); j++)
                if (word.charAt(j) < '0' || word.charAt(j) > '9') return false;
            try { values[i] = Long.parseLong(word); }
            catch (NumberFormatException overflow) { return false; }
        }
        return values[0] == 1 && values[1] == role && values[2] > 0 && values[2] <= Integer.MAX_VALUE
                && values[3] > 0 && values[4] <= now && values[5] == 1;
    }

    public static void main(String[] args) {
        Random random = new Random(0x17ef);
        String[] edge = {"", "+1", "-1", " 0", "١", "0", "1", "2", "01", "00", "1000", "1001",
                "2147483647", "2147483648", "9223372036854775807", "9223372036854775808",
                "00000000000000000001", "1;2", "1;", ";", "\n"};
        int checked = 0;
        for (int i = 0; i < 12000; i++) {
            int role = 1 + i % 2;
            String[] fields = {"1", String.valueOf(role), "123", "42", "1000", "1"};
            for (int j = 0; j < 1 + i % 6; j++) fields[random.nextInt(6)] = edge[random.nextInt(edge.length)];
            String token = String.join(";", fields);
            SystemProperties.set(DanpungMainOwner.KEY, token);
            for (long now : new long[]{Long.MAX_VALUE, -1, 999, 1000, 1001}) {
                if (DanpungMainOwner.current(role, token, now) != reference(role, token, now))
                    throw new AssertionError("receipt " + i + "/" + now);
                android.os.SystemClock.T = now;
                String peer = DanpungMainOwner.peer(3 - role);
                if (!peer.equals(reference(role, token, now) ? token : "")) throw new AssertionError("peer " + i + "/" + now);
                if (DanpungMainOwner.peer(role).equals(token) && reference(role, token, now))
                    throw new AssertionError("own main " + i);
                checked++;
            }
            SystemProperties.set(DanpungMainOwner.KEY, "");
            if (DanpungMainOwner.current(role, token, Long.MAX_VALUE)) throw new AssertionError("retired " + i);
        }
        System.out.println("main receipt checks=" + checked);
    }
}
