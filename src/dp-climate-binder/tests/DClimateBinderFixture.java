// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.dclimate;

import android.os.IBinder;
import android.os.SystemClock;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Exercises the production reader, writer and safety decisions against host Binder stand-ins. */
public final class DClimateBinderFixture {
    static void require(boolean value, String why) {
        if (!value) throw new AssertionError(why);
    }
    static final class Peer implements InvocationHandler {
        int links, unlinks;
        boolean alive = true;
        IBinder.DeathRecipient death;
        final IBinder binder = (IBinder)Proxy.newProxyInstance(IBinder.class.getClassLoader(),
                new Class<?>[] {IBinder.class}, this);
        @Override public Object invoke(Object object, Method method, Object[] args) {
            if (method.getName().equals("isBinderAlive")) return Boolean.valueOf(alive);
            if (method.getName().equals("linkToDeath")) { links++; death = (IBinder.DeathRecipient)args[0]; return null; }
            if (method.getName().equals("unlinkToDeath")) { unlinks++; return Boolean.TRUE; }
            throw new AssertionError(method.getName());
        }
    }

    static final class MockOem extends DClimateOem {
        final Peer peer = new Peer();
        int rear, reverse, mode, speed, regulation, gear = 1;
        int reads, writes, failAt;
        boolean audio = true, sco, aa = true, foreground = true, kr, available = true;
        Thread gateThread;
        MockOem() { Arrays.fill(codes, 31); }
        void read() {
            gateThread = Thread.currentThread();
            if (++reads == failAt) throw new IllegalStateException("read");
        }
        @Override IBinder service(int id) { return available ? peer.binder : null; }
        @Override int readSafety(int method) {
            read();
            switch (method) {
                case 0x0501: return rear;
                case 0x0601: return reverse;
                case 0x0401: return gear;
                case 0x0402: return speed;
                case 0x0701: return regulation;
                default: throw new AssertionError(method);
            }
        }
        @Override Object audio() { read(); return audio ? this : null; }
        @Override int mode(Object manager) { read(); return mode; }
        @Override boolean sco(Object manager) { read(); return sco; }
        @Override boolean aaEnabled() { read(); return aa; }
        @Override boolean projectionForeground() { read(); return foreground; }
        @Override boolean krRegion() { return kr; }
        @Override int invoke(IBinder binder, int index, int[] args) {
            if (DClimateProtocol.METHODS[index].write()) {
                require(gateThread == Thread.currentThread(), "gate와 transact의 스레드");
                writes++;
            }
            return 0;
        }
    }

    static byte[] request(int role, int id, int... args) {
        DClimateProtocol.Method m = DClimateProtocol.METHODS[DClimateProtocol.methodIndex(id)];
        ByteBuffer b = DClimateProtocol.frame(DClimateProtocol.CALL, 42);
        b.putInt(123).put((byte)role).put((byte)m.service).putShort((short)id);
        b.put((byte)(m.write() ? 1 : 0)).put((byte)m.argc);
        for (int v : args) b.putInt(v);
        return b.array();
    }

    static void expect(MockOem oem, byte[] frame, boolean allowed) {
        DClimateProtocol.Call call = DClimateProtocol.call(frame, frame.length);
        require(call != null, "CALL");
        int writes = oem.writes;
        oem.reads = 0;
        byte[] rep = oem.execute(call);
        ByteBuffer b = ByteBuffer.wrap(rep).order(ByteOrder.LITTLE_ENDIAN);
        require(rep[5] == DClimateProtocol.RET && b.getShort(6) == 41 && b.getInt(8) == 123, "RET header");
        require(b.getInt(12) == (allowed ? DClimateProtocol.OK : DClimateProtocol.LOCKED)
                && b.get(16) == 0, "RET 상태");
        require(oem.writes - writes == (allowed ? 1 : 0), "실제 OEM write 수");
    }

    static void gate() {
        byte[] aa = request(DClimateProtocol.AA, 0x0802, 1);
        byte[] cp = request(DClimateProtocol.CP, 0x0802, 1);
        MockOem oem = new MockOem();
        expect(oem, aa, true);
        require(oem.reads == 10, "AA 동기 10개");
        for (int i = 1; i <= 10; i++) { oem.failAt = i; expect(oem, aa, false); }
        oem.failAt = 0;
        for (int role : new int[] {DClimateProtocol.AA, DClimateProtocol.CP}) {
            byte[] frame = request(role, 0x0309, 6);
            oem.rear = 1; expect(oem, frame, false); oem.rear = 0;
            oem.reverse = 1; expect(oem, frame, false); oem.reverse = 0;
            oem.audio = false; expect(oem, frame, false); oem.audio = true;
            oem.mode = 2; expect(oem, frame, false); oem.mode = 0;
            oem.sco = true; expect(oem, frame, false); oem.sco = false;
        }
        oem.aa = false; expect(oem, aa, false); expect(oem, cp, true); oem.aa = true;
        oem.foreground = false; expect(oem, aa, false); expect(oem, cp, true); oem.foreground = true;
        expect(oem, aa, true);
        oem.gear = 0; expect(oem, aa.clone(), false);
        oem.kr = true; expect(oem, aa, true);
        oem.gear = 1; oem.speed = 10; oem.kr = false; expect(oem, aa, false);
        oem.speed = 0; oem.regulation = 1; expect(oem, aa, false);
        oem.kr = true; expect(oem, aa, true);
        oem.regulation = -1; expect(oem, aa, false); oem.regulation = 0;
        oem.speed = 511; expect(oem, aa, false); oem.speed = -1; expect(oem, aa, false); oem.speed = 0;
        oem.gear = 2; expect(oem, aa, false); oem.gear = 0;
        expect(oem, request(DClimateProtocol.AA, 0x020b, 3, 3, 3, 6, 15, 15, 15, 3), true);
        expect(oem, request(DClimateProtocol.AA, 0x020b, 3, 3, 3, 15, 15, 15, 15, 3), false);
        expect(oem, request(DClimateProtocol.AA, 0x020b, 1, 3, 3, 6, 15, 15, 15, 3), false);
        expect(oem, request(DClimateProtocol.AA, 0x020b, 3, 3, 3, 6, 15, 15, 15, 0), false);
        expect(oem, request(DClimateProtocol.AA, 0x0104, 999, 0, 0), false);
        oem.available = false; expect(oem, aa, false);
    }

    private static final class Fragmented extends ByteArrayInputStream {
        Fragmented(byte[] bytes) { super(bytes); }
        @Override public synchronized int read(byte[] target, int offset, int length) {
            return super.read(target, offset, Math.min(length, 1));
        }
    }

    private static DClimateBinderMain bridge(MockOem oem, DClimateListeners.Slot... slots) {
        return new DClimateBinderMain(oem, slots, SystemClock.elapsedRealtime());
    }

    private static void framing() throws Exception {
        MockOem oem = new MockOem();
        byte[] aa = request(DClimateProtocol.AA, 0x0309, 6);
        byte[] cp = request(DClimateProtocol.CP, 0x0802, 1);
        byte[] both = Arrays.copyOf(aa, aa.length + cp.length);
        System.arraycopy(cp, 0, both, aa.length, cp.length);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        bridge(oem).serve(new Fragmented(both), out);
        byte[] expected = DClimateProtocol.result(123, DClimateProtocol.OK, 0, 0);
        byte[] bytes = out.toByteArray();
        int helloSize = 24;
        require(Arrays.equals(Arrays.copyOfRange(bytes, 0, helloSize), DClimateProtocol.hello(oem.abi, 255)), "HELLO");
        require(Arrays.equals(Arrays.copyOfRange(bytes, helloSize, helloSize + expected.length), expected), "AA RET");
        require(Arrays.equals(Arrays.copyOfRange(bytes, helloSize + expected.length, bytes.length), expected), "CP RET");
        require(oem.writes == 2, "fragmented pair of CALLs");
        for (int length = 1; length < aa.length; length++) {
            try {
                DClimateBinderMain.readCall(new DataInputStream(new Fragmented(Arrays.copyOf(aa, length))));
                throw new AssertionError("accepted partial frame of length " + length);
            } catch (java.io.EOFException expectedEof) {}
        }
        for (int index : new int[] {0, 1, 2, 3, 4, 5, 6, 7, 12, 13, 14, 15, 16, 17}) {
            byte[] bad = aa.clone();
            bad[index] = (byte)255;
            out.reset();
            try {
                bridge(oem).serve(new Fragmented(bad), out);
                throw new AssertionError("accepted invalid frame byte " + index);
            } catch (IOException expectedInvalid) {}
            require(out.size() == helloSize && oem.writes == 2, "invalid CALL dispatched");
        }
    }

    private static void idleListener() throws Exception {
        final MockOem oem = new MockOem();
        final int[] registrations = new int[2];
        final DClimateListeners.Slot slot = new DClimateListeners.Slot(2) {
            @Override void register(IBinder binder, Registration registration) {
                registrations[0]++;
                registration.confirmed = true;
            }
            @Override void unregister(IBinder binder, Registration registration) { registrations[1]++; }
        };
        final CountDownLatch hello = new CountDownLatch(1), event = new CountDownLatch(1);
        final ByteArrayOutputStream output = new ByteArrayOutputStream() {
            @Override public synchronized void write(byte[] b, int off, int n) {
                super.write(b, off, n);
                if (b[off + 5] == DClimateProtocol.HELLO) hello.countDown();
                if (b[off + 5] == DClimateProtocol.LSN) event.countDown();
            }
        };
        final PipedInputStream input = new PipedInputStream();
        PipedOutputStream parent = new PipedOutputStream(input);
        final Throwable[] problem = new Throwable[1];
        Thread worker = new Thread() {
            @Override public void run() {
                try { bridge(oem, slot).serve(input, output); }
                catch (Throwable failed) { problem[0] = failed; }
            }
        };
        worker.start();
        try {
            require(hello.await(2, TimeUnit.SECONDS), "HELLO without calls");
            int[] values = {3, 0};
            slot.event(oem.peer.binder, 0x0201, values);
            require(event.await(2, TimeUnit.SECONDS), "idle listener snapshot");
            byte[] bytes = output.toByteArray();
            require(Arrays.equals(DClimateProtocol.event(0x0201, values),
                    Arrays.copyOfRange(bytes, 24, bytes.length)), "listener wire");
            oem.peer.death.binderDied();
            slot.event(oem.peer.binder, 0x0201, values);
            require(slot.snapshot()[0] == null, "dead service callback");
        } finally {
            parent.close();
            worker.join(2000);
            input.close();
        }
        require(!worker.isAlive() && problem[0] == null, "EOF while idle");
        require(slot.detachAll() && registrations[0] == 1 && registrations[1] == 1
                && oem.peer.links == 1 && oem.peer.unlinks == 1, "listener lifecycle");
    }

    public static void main(String[] args) throws Exception {
        gate();
        framing();
        idleListener();
        System.out.println("DClimateBinderFixture OK");
    }
}
