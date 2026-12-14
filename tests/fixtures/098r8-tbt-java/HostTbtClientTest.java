// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import android.net.LocalSocket;
import java.io.File;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Pre-migration contract for comparing the Java and Rust TBT transports. */
public final class HostTbtClientTest {
    private static File dir;
    private static Field active, retry;
    private static byte[] request;

    private static void check(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
    }

    private static void settled() throws Exception {
        long end = System.nanoTime() + 1500000000L;
        for (;;) {
            synchronized (DanpungTbtClient.class) {
                if (active.get(null) == null) return;
            }
            if (System.nanoTime() >= end) throw new AssertionError("worker did not retire");
            Thread.sleep(1);
        }
    }

    private static void reset(int ack) throws Exception {
        settled();
        retry.setLong(null, 0L);
        LocalSocket.reset(ack);
    }

    private static int send() {
        return DanpungTbtClient.exchange(dir, request, System.nanoTime());
    }

    private static void checkResult(int expected, int count) throws Exception {
        int result = send();
        settled();
        check(result == expected, "status " + result + " expected " + expected);
        check(LocalSocket.writes == count, "write count");
        check(LocalSocket.closes == LocalSocket.connects, "closed descriptors");
    }

    public static void main(String[] args) throws Exception {
        dir = new File(args[0]);
        active = DanpungTbtClient.class.getDeclaredField("active");
        retry = DanpungTbtClient.class.getDeclaredField("retryAfter");
        active.setAccessible(true);
        retry.setAccessible(true);
        request = DanpungTbtClient.encode(13, 65535, 292.5f, -0.0f, -3, 15, 1, 40, -1);
        ByteBuffer bytes = ByteBuffer.wrap(request).order(ByteOrder.LITTLE_ENDIAN);
        check(request.length == 40, "frame size");
        for (int field : new int[]{0x31505444, 13, 65535, 0x43924000, 0x80000000, -3, 15, 1, 40, -1}) {
            check(bytes.getInt() == field, "wire order and float bits");
        }
        check(DanpungTbtClient.submit(null, 0, 0, 0f, 0f, 0, 0, 0, 0, 0) == 1, "null guard");
        reset(0);
        checkResult(1, 0);
        check(LocalSocket.connects == 0, "disabled");
        File dev = new File(dir, "dev.mode");
        check(dev.createNewFile(), "private marker");
        for (String name : new String[]{"D.off", "D.off.safemode", "DCore.off", "DTbt.off"}) {
            reset(0);
            File off = new File(dir, name);
            check(off.createNewFile(), "fixture fuse");
            checkResult(1, 0);
            check(LocalSocket.connects == 0 && off.delete(), "fuse");
        }
        for (int uid : new int[]{-1, 1000}) {
            reset(0);
            LocalSocket.uid = uid;
            checkResult(1, 0);
        }
        for (byte[] invalid : new byte[][]{{}, {'D','T','R'}, {'D','T','R','2'}}) {
            reset(0);
            LocalSocket.ready = invalid;
            checkResult(1, 0);
        }
        for (int ack : new int[]{0, 1, 2, 3, 99, -1}) {
            reset(ack);
            int expected = ack == 0 ? 0 : ack == 1 || ack == 2 ? 1 : -1;
            checkResult(expected, 1);
            check(LocalSocket.timeout > 0 && LocalSocket.timeout <= 75, "socket deadline");
            check(java.util.Arrays.equals(LocalSocket.request.toByteArray(), request), "complete request");
            if (expected == -1) {
                check(send() == 1 && LocalSocket.connects == 1, "unknown response cooldown");
            }
        }
        reset(0);
        LocalSocket.stalls = 5;
        checkResult(-1, 1);
        for (int phase : new int[]{1, 2, 3, 4}) {
            reset(0);
            LocalSocket.stalls = phase;
            long before = System.nanoTime();
            int result = send();
            check(System.nanoTime() - before < 650000000L, "caller did not escape blocked I/O");
            check(result == (phase < 3 ? 1 : -1), "deadline result, phase " + phase);
            settled();
            check(LocalSocket.reached.getCount() == 0 && LocalSocket.closes == 1, "watchdog close");
            check(LocalSocket.writes == (phase < 3 ? 0 : 1), "late submit race");
        }
        for (final int phase : new int[]{2, 4}) {
            reset(0);
            LocalSocket.stalls = phase;
            final AtomicInteger status = new AtomicInteger(42);
            Thread caller = new Thread() {
                public void run() {
                    int result = send();
                    if (isInterrupted()) status.set(result);
                }
            };
            caller.start();
            check(LocalSocket.reached.await(1000, TimeUnit.MILLISECONDS), "worker phase");
            check(send() == 1 && LocalSocket.connects == 1, "no duplicate worker");
            caller.interrupt();
            caller.join(1000);
            check(status.get() == (phase == 2 ? 1 : -1), "interruption outcome");
            settled();
        }
        reset(0);
        LocalSocket.stalls = 2;
        final AtomicInteger result = new AtomicInteger(42);
        Thread sender = new Thread() { public void run() { result.set(send()); } };
        sender.start();
        check(LocalSocket.reached.await(1000, TimeUnit.MILLISECONDS), "ready");
        check(dev.delete(), "withdraw marker");
        LocalSocket.unblock.countDown();
        sender.join(1000);
        settled();
        check(result.get() == 1 && LocalSocket.writes == 0, "marker withdrawn before submission");
        System.out.println("primary TBT host contract passed");
    }
}
