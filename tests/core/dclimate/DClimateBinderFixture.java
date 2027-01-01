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

/** Host fixture only. CP33 loads the bridge itself from the installation ZIP. */
public final class DClimateBinderFixture {
    public static class Panel {
        private final int mMainBlowerLevel = 5;
        public int getMainBlowerLevel() { return mMainBlowerLevel; }
        public int getVentMode() { return 1; }
        public int getModeDrive() { return 3; }
        public int getOperationStatus() { return 2; }
        public int getAuto() { return 0; }
        public int getAirconOnOff() { return 1; }
        public int getIntake() { return 2; }
        public int getSyncDisp() { return 1; }
        public int getDriverOnly() { return 0; }
    }

    private static void panelStatus() throws Exception {
        DClimateListeners.StatusReader reader = new DClimateListeners.StatusReader(Panel.class);
        int[] expected = {5, 3, 2, 0, 1, 2, 1, 0};
        require(Arrays.equals(reader.values(new Panel()), expected), "DATC public accessors and driver mode");
        try {
            new DClimateListeners.StatusReader(Object.class);
            throw new AssertionError("incomplete DATC getter set");
        } catch (NoSuchMethodException expectedFailure) { }
    }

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
        boolean cameraAfterMode;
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
        @Override boolean sco(Object manager) { read(); if (cameraAfterMode) rear=1; return sco; }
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
        ByteBuffer b = java.nio.ByteBuffer.allocate(50).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                .put(new byte[]{'D','C','B','1',2,0x40,42,0});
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
        require(oem.reads == 12, "AA 동기 조회 10개와 쓰기 직전 재검사 2개");
        for (int i = 1; i <= 12; i++) { oem.failAt = i; expect(oem, aa, false); }
        oem.failAt = 0;
        for (int i=1; i<=7; i++) { oem.failAt=i; expect(oem, cp, false); }
        oem.failAt=0;
        for (int role : new int[] {DClimateProtocol.AA, DClimateProtocol.CP}) {
            byte[] frame = request(role, 0x0309, 6);
            oem.cameraAfterMode = true; expect(oem, frame, false);
            oem.cameraAfterMode = false; oem.rear = 0;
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
        for(int role:new int[]{DClimateProtocol.AA,DClimateProtocol.CP}) {
            expect(oem, request(role,0x0104,999,0,0), false);
            expect(oem, request(role,0x0105,65536+24,0), false);
            expect(oem, request(role,0x020a,-1,-1,-1,-1), false);
            expect(oem, request(role,0x020b,3,3,3,15,15,15,15,3), false);
            expect(oem, request(role,0x020b,0,3,3,6,15,15,15,3), false);
            expect(oem, request(role,0x0104,9,1,0), true);
            expect(oem, request(role,0x0105,24,1), true);
            expect(oem, request(role,0x020b,3,3,3,6,15,15,15,3), true);
        }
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

    private static void unconfirmedEvents() {
        final Peer peer = new Peer();
        final int[] counts = new int[2];
        for (final boolean complete : new boolean[]{false, true}) {
            DClimateListeners.Slot slot = new DClimateListeners.Slot(2) {
                @Override void register(IBinder binder, Registration registration) {
                    counts[0]++;
                    // The service may call back synchronously before registration returns.
                    event(binder, 0x0201, new int[]{1, 2});
                    if (!complete) throw new IllegalStateException("ambiguous registration");
                    registration.confirmed = true;
                }
                @Override void unregister(IBinder binder, Registration registration) { counts[1]++; }
            };
            require(slot.attach(peer.binder), "new service");
            require(slot.listening() == complete, "registration acknowledgment");
            require((slot.snapshot()[0] != null) == complete, "no event before a confirmed registration");
            slot.event(peer.binder, 0x0201, new int[]{2, 0});
            require((slot.snapshot()[0] != null) == complete, "unconfirmed peer remains silent");
            require(!slot.attach(peer.binder), "no duplicate registration of the same peer");
            require(slot.detachAll(), "release the exact attempted listener");
        }
        require(counts[0] == 2 && counts[1] == 2, "both callbacks retired exactly once");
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

    private static class HeatingSlot extends DClimateListeners.Slot {
        int primary, probes, released, wheel = 2, rear = 0;
        boolean failRegister, failRelease;
        Runnable during;
        HeatingSlot() { super(2); }
        @Override void register(IBinder binder, Registration registration) {
            primary++;
            registration.confirmed = true;
            event(binder, 0x0201, new int[] {-1, -1});
        }
        @Override void unregister(IBinder binder, Registration registration) {}
        @Override DClimateListeners.Slot heatingProbe() {
            return new DClimateListeners.Slot(2) {
                @Override void register(IBinder binder, Registration registration) {
                    probes++;
                    event(binder, 0x0202, new int[] {1, 2, 3, 4});
                    event(binder, 0x0201, new int[] {wheel, rear});
                    if (during != null) during.run();
                    if (failRegister) throw new IllegalStateException("ambiguous registration");
                    registration.confirmed = true;
                }
                @Override void unregister(IBinder binder, Registration registration) {
                    if (failRelease) throw new IllegalStateException("unregister failed");
                    released++;
                }
            };
        }
    }

    private static void heatingEquals(HeatingSlot slot, int wheel, int rear, String why) {
        require(Arrays.equals(slot.snapshot()[0], DClimateProtocol.event(0x0201, new int[] {wheel, rear})), why);
    }

    private static void heatingBoundaries() {
        final Peer peer = new Peer();
        final HeatingSlot slot = new HeatingSlot();
        slot.attach(peer.binder);
        slot.wheel = 255;
        slot.rear = 255;
        for (int t : new int[] {2000, 5000, 12000, 25000, 60000, 120000}) {
            int before = slot.probes;
            slot.refreshHeating(t - 1);
            require(slot.probes == before, "early probe");
            slot.refreshHeating(t);
            slot.refreshHeating(t);
            require(slot.probes == before + 1 && slot.released == slot.probes, "bounded independent probes");
        }
        slot.refreshHeating(Long.MAX_VALUE);
        require(slot.probes == 6, "retry budget");
        heatingEquals(slot, -1, -1, "unknown must not become off");
        slot.event(peer.binder, 0x0201, new int[] {0, 1});
        heatingEquals(slot, 0, 1, "primary still live after retries");
        slot.detachAll();

        HeatingSlot known = new HeatingSlot();
        known.attach(peer.binder);
        known.event(peer.binder, 0x0201, new int[] {0, 0});
        known.refreshHeating(2000);
        require(known.probes == 0, "initial OFF/OFF is valid");
        known.detachAll();

        HeatingSlot partial = new HeatingSlot();
        partial.attach(peer.binder);
        partial.wheel = 1;
        partial.rear = 3;
        partial.refreshHeating(2000);
        heatingEquals(partial, 1, -1, "only verified wheel filled");
        partial.wheel = 2;
        partial.rear = 1;
        partial.refreshHeating(5000);
        partial.refreshHeating(12000);
        require(partial.probes == 2, "stop after both observations");
        heatingEquals(partial, 1, 1, "do not overwrite valid wheel");
        partial.detachAll();

        HeatingSlot late = new HeatingSlot();
        late.attach(peer.binder);
        late.wheel = 255;
        late.rear = -1;
        late.refreshHeating(25000);
        late.refreshHeating(59999);
        require(late.probes == 1, "skip missed deadlines without catch-up burst");
        late.event(peer.binder, 0x0201, new int[] {2, 0});
        late.event(peer.binder, 0x0201, new int[] {255, 255});
        late.refreshHeating(120000);
        require(late.probes == 1, "live observation closes startup replay for this listener");
        heatingEquals(late, 255, 255, "unknown later event belongs to primary");
        late.detachAll();

        final HeatingSlot racing = new HeatingSlot();
        racing.attach(peer.binder);
        racing.during = new Runnable() {
            @Override public void run() { racing.event(peer.binder, 0x0201, new int[] {1, 1}); }
        };
        racing.refreshHeating(2000);
        heatingEquals(racing, 1, 1, "live callback supersedes replay");
        racing.detachAll();

        final HeatingSlot dead = new HeatingSlot();
        dead.attach(peer.binder);
        final IBinder.DeathRecipient primaryDeath = peer.death;
        dead.during = new Runnable() {
            @Override public void run() { primaryDeath.binderDied(); }
        };
        dead.refreshHeating(2000);
        require(dead.snapshot()[0] == null && dead.released == 1, "death during replay");
        dead.detachAll();

        final HeatingSlot switched = new HeatingSlot();
        final Peer other = new Peer();
        switched.attach(peer.binder);
        switched.during = new Runnable() {
            @Override public void run() { switched.attach(other.binder); }
        };
        switched.refreshHeating(2000);
        heatingEquals(switched, -1, -1, "different service cannot inherit the snapshot");
        switched.detachAll();

        HeatingSlot failed = new HeatingSlot();
        failed.attach(peer.binder);
        failed.failRegister = true;
        failed.refreshHeating(2000);
        require(failed.released == 1, "ambiguous registration detached");
        heatingEquals(failed, -1, -1, "unconfirmed registration");
        failed.failRegister = false;
        failed.failRelease = true;
        failed.refreshHeating(5000);
        failed.refreshHeating(12000);
        require(failed.probes == 2 && failed.released == 1, "no stacked listener");
        heatingEquals(failed, -1, -1, "unconfirmed cleanup");
        failed.failRelease = false;
        require(failed.detachAll() && failed.released == 2, "shutdown retries original callback");
        require(peer.links == peer.unlinks && other.links == other.unlinks, "every death recipient detached");
    }

    private static void coldBcmCache() throws Exception {
        final MockOem oem = new MockOem();
        final HeatingSlot slot = new HeatingSlot();
        final DClimateBinderMain main = new DClimateBinderMain(oem, new DClimateListeners.Slot[] {slot},
                SystemClock.elapsedRealtime() - 2000);
        final PipedInputStream input = new PipedInputStream();
        PipedOutputStream parent = new PipedOutputStream(input);
        final CountDownLatch recovered = new CountDownLatch(1);
        final ByteArrayOutputStream out = new ByteArrayOutputStream() {
            @Override public synchronized void write(byte[] b, int off, int n) {
                super.write(b, off, n);
                if (Arrays.equals(b, DClimateProtocol.event(0x0201, new int[] {2, 0}))) recovered.countDown();
            }
        };
        final Throwable[] problem = new Throwable[1];
        Thread worker = new Thread() {
            @Override public void run() {
                try { main.serve(input, out); }
                catch (Throwable failed) { problem[0] = failed; }
            }
        };
        worker.start();
        try {
            require(recovered.await(4, TimeUnit.SECONDS), "BCM initial -1/-1 followed by cached 2/0 without button");
        } finally {
            parent.close();
            worker.join(2000);
            input.close();
        }
        require(!worker.isAlive() && problem[0] == null && oem.writes == 0, "read-only recovery");
        require(slot.primary == 1 && slot.probes == 1 && slot.released == 1 && slot.snapshot()[1] == null,
                "primary retained, only heating replayed");
        require(slot.detachAll() && oem.peer.links == 2 && oem.peer.unlinks == 2, "release both listener identities");
    }

    public static void main(String[] args) throws Exception {
        panelStatus();
        gate();
        framing();
        unconfirmedEvents();
        idleListener();
        coldBcmCache();
        heatingBoundaries();
        System.out.println("DClimateBinderFixture OK");
    }
}
