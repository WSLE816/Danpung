// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import kr.danpung.test.RuntimeFixture;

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

    private static void continuity() {
        // A repeated output is not a handover. Keep leading zeros, the
        // unsigned low half and the monotonic timestamp in the comparison.
        android.os.SystemClock.T = Long.MAX_VALUE;
        String prev = "1;2;000012;6442450943;4294967300;1";
        String next = "1;2;000012;6442450944;4294967300;1";
        if (!DanpungMainOwner.continuedCp(prev, next)) throw new AssertionError("low word sign");
        String[] invalid = {
            null, "", prev, "1;2;000012;6442450945;4294967299;1",
            "1;2;12;6442450944;4294967300;1", "1;2;000012;8589934592;4294967300;1",
            "1;1;000012;6442450944;4294967300;1", "1;2;000012;6442450944;4294967300;0",
            "1;2;000012;6442450944;4294967300;1;", next + '\u0661',
            "1;2;000012;6442450944;9223372036854775808;1"
        };
        for (String bad : invalid) {
            if (DanpungMainOwner.continuedCp(prev, bad)) throw new AssertionError("bad next: " + bad);
        }
        String a = "0000000000000000001;0000000000000000002;0000000000000000012;4294967296;00000000000000001;1";
        String b = a.replace("4294967296", "8589934591");
        if (a.length()!=90 || !DanpungMainOwner.continuedCp(a, b)
                || DanpungMainOwner.continuedCp(a, b+"0") || DanpungMainOwner.continuedCp("0"+a,b)
                || DanpungMainOwner.continuedCp("1;2;12;1;0;1", "1;2;12;2;0;1"))
            throw new AssertionError("90+90 and legacy");
        android.os.SystemClock.T = 4294967299L;
        if (DanpungMainOwner.continuedCp(prev, next)) throw new AssertionError("future pair");
    }

    private static void snapshots() throws InterruptedException {
        android.os.SystemClock.T = 100;
        String live = "1;1;005;4294967297;100;1";
        SystemProperties.set(DanpungMainOwner.KEY, live);
        DanpungStandard.stood = 5000;
        if (!DanpungMainOwner.held(1, live, 605100) || DanpungMainOwner.held(1, live, 605101)
                || DanpungMainOwner.held(2, live, 105) || DanpungMainOwner.held(1, live, 99))
            throw new AssertionError("focus lifetime");
        DanpungStandard.stood = 0;
        int[] saved = new int[9];
        DanpungMainOwner.sample(live, 100, saved);
        if (!"1;1;005;".equals(DanpungMainOwner.writer(100))
                || !java.util.Arrays.equals(saved, new int[]{0,0,0,5,3,1,1,0,100}))
            throw new AssertionError("writer stamp");
        final Thread[] readers = new Thread[4];
        final Throwable[] failures = new Throwable[readers.length];
        for (int thread=0; thread<readers.length; thread++) {
            final int t = thread;
            readers[t] = new Thread(new Runnable() {
                public void run() {
                    String before = "1;2;00"+(100+t)+";4294967297;100;1";
                    String after = before.replace(";4294967297;", ";4294967298;");
                    String hint = "1;100;1;"+(t+1)+";99;1;2;3;4;5;6;7";
                    try {
                        for (int i=0; i<4096; i++) {
                            int[] result = DanpungGuide.phones(hint, null, 100);
                            if (!DanpungMainOwner.continuedCp(before, after)
                                    || DanpungMainOwner.continuedCp(after, before)
                                    || DanpungMainOwner.continuedCp(before, null)
                                    || result[9] != 1 || result[10] != t+1)
                                throw new AssertionError("receipt row reused after delivery");
                        }
                    } catch (Throwable wrong) { failures[t] = wrong; }
                }
            });
            readers[t].start();
        }
        for (Thread thread : readers) thread.join();
        for (Throwable failure : failures) if (failure != null) throw new AssertionError(failure);
    }

    public static final class Display {
        public void updateRemainDis(int distance, int unit, int tenth, int flags) { }
    }

    // The publisher yields to a newer peer, then a real lane write
    // reclaims the strip inside the release callback at the same clock.
    private static void reentrantGuide(final DanpungGuide.Pub local, String peer) {
        local.reset();
        final Display old = new Display(), fresh = new Display();
        SystemProperties.S.clear();
        boolean paused = DanpungGuide.noHandler;
        DanpungGuide.noHandler = true;
        try {
            android.os.SystemClock.T = 4294967295L;
            DanpungGuide.recordLaneOutput(local, old, 2);
            android.os.SystemClock.T++;
            SystemProperties.set(peer, "1;4294967296;1;1;4294967296;17;18;2;3;18;0;7");
            SystemProperties.afterGuide = new Runnable() {
                public void run() {
                    DanpungGuide.recordLaneOutput(local, fresh, 4);
                    DanpungGuide.tbt(local, fresh, 65, 81, 0);
                }
            };
            DanpungGuide.tbt(local, old, 33, 222, 0);
            if (SystemProperties.afterGuide != null || local.cluster != fresh || local.lanes() != 4
                    || local.wire[3] != 81 || local.wire[14] != 65 || local.superseded())
                throw new AssertionError(local.role + " release overwrote new guide, distance=" + local.wire[3]
                        + " type=" + local.wire[14] + " lanes=" + local.lanes());
        } finally {
            SystemProperties.afterGuide = null;
            DanpungGuide.noHandler = paused;
            SystemProperties.S.clear();
            local.reset();
        }
    }

    // The first set() verifies its property by reading it back. A later
    // publication from the callback has its own valid acknowledgment.
    private static void reentrantPublish(final DanpungGuide.Pub local) {
        local.reset();
        SystemProperties.S.clear();
        final Display sink = new Display();
        boolean paused = DanpungGuide.noHandler;
        DanpungGuide.noHandler = true;
        try {
            android.os.SystemClock.T = 123456L;
            SystemProperties.afterGuide = new Runnable() {
                public void run() {
                    DanpungGuide.recordLaneOutput(local, sink, 3);
                }
            };
            DanpungGuide.recordLaneOutput(local, sink, 1);
            String newer = SystemProperties.get(local.key, "");
            if (SystemProperties.afterGuide != null || !newer.startsWith("1;123456;1;3;"))
                throw new AssertionError("missing nested publication " + newer);
            android.os.SystemClock.T += 250;
            DanpungGuide.recordLaneOutput(local, sink, 2);
            String next = SystemProperties.get(local.key, "");
            if (!next.startsWith("1;123706;1;2;"))
                throw new AssertionError(local.role + " wrong publisher denied a fresh update " + next);
        } finally {
            SystemProperties.afterGuide = null;
            DanpungGuide.noHandler = paused;
            SystemProperties.S.clear();
            local.reset();
        }
    }

    public static void main(String[] args) throws InterruptedException {
        reentrantPublish(DanpungGuide.AA);
        reentrantPublish(DanpungGuide.CP);
        reentrantGuide(DanpungGuide.CP, DanpungGuide.KEY_AA);
        reentrantGuide(DanpungGuide.AA, DanpungGuide.KEY_CP);
        continuity();
        snapshots();
        RuntimeFixture.resetMain();
        android.os.SystemClock.T = 0x100000000L;
        DanpungMainOwner.sent(2);
        String first = DanpungMainOwner.activeToken(2);
        if (!"1;2;4242;4294967296;4294967296;1".equals(first)) throw new AssertionError(first);
        DanpungMainOwner.sent(2);
        String second = DanpungMainOwner.activeToken(2);
        if (!DanpungMainOwner.continuedCp(first, second)) throw new AssertionError("same interval");
        DanpungMainOwner.newCpSession();
        DanpungMainOwner.sent(2);
        String third = DanpungMainOwner.activeToken(2);
        if (!"1;2;4242;8589934592;4294967296;1".equals(third)
                || DanpungMainOwner.continuedCp(second, third)) throw new AssertionError("reconnect");
        android.os.SystemClock.T--;
        if (DanpungMainOwner.ownsActive(2)) throw new AssertionError("future");
        android.os.SystemClock.T++;
        DanpungMainOwner.cleared(2);
        if (!DanpungMainOwner.ownsClear(2) || DanpungMainOwner.ownsActive(2)) throw new AssertionError("cleared");
        RuntimeFixture.resetMain();
        // An acknowledgment of an older main write must not invalidate
        // the new local clear/write that completed inside the property call.
        for (final int role : new int[]{1, 2}) {
            SystemProperties.afterMain = new Runnable() {
                public void run() { DanpungMainOwner.cleared(role); }
            };
            DanpungMainOwner.sent(role);
            if (!DanpungMainOwner.ownsClear(role)) throw new AssertionError("new clear displaced " + role);
            SystemProperties.afterMain = new Runnable() {
                public void run() { DanpungMainOwner.sent(role); }
            };
            DanpungMainOwner.cleared(role);
            if (!DanpungMainOwner.ownsActive(role)) throw new AssertionError("new write displaced " + role);
        }
        RuntimeFixture.resetMain();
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
