// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.dclimate;

import android.os.IBinder;
import android.os.SystemClock;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * TD-070. OEM 알림은 브리지의 대기 시간이 끝나기를 기다리지 않고 DCore로 나간다.
 * 대기 시간을 한 시간으로 두므로 깨우지 않으면 프레임이 나오지 않는다. 30초는 멈춤만 막는다.
 */
public final class BinderWakeTest {
    private static final int HOUR_MS = 3600000;

    static void require(boolean value, String why) {
        if (!value) throw new AssertionError(why);
    }

    static final class Car extends DClimateOem {
        final IBinder binder = (IBinder)Proxy.newProxyInstance(IBinder.class.getClassLoader(),
                new Class<?>[] {IBinder.class}, new InvocationHandler() {
            @Override public Object invoke(Object self, Method method, Object[] args) {
                return method.getReturnType() == boolean.class ? Boolean.TRUE : null;
            }
        });
        Car() { Arrays.fill(codes, 31); }
        @Override IBinder service(int id) { return binder; }
        @Override int invoke(IBinder target, int index, int[] args) { return 7; }
    }

    static final class Listener extends DClimateListeners.Slot {
        Listener(int service) { super(service); }
        @Override void register(IBinder next, Registration registration) { registration.confirmed = true; }
        @Override void unregister(IBinder binder, Registration registration) {}
    }

    /** 브리지가 DCore로 쓴 프레임을 순서대로 꺼낸다. */
    static final class Wire extends OutputStream {
        final LinkedBlockingQueue<byte[]> frames = new LinkedBlockingQueue<byte[]>();
        @Override public void write(int one) { throw new AssertionError("partial frame"); }
        @Override public void write(byte[] frame) { frames.add(frame); }
        void expect(byte[] frame, String why) throws Exception {
            byte[] next = frames.poll(30, TimeUnit.SECONDS);
            require(next != null, why + ": nothing left the bridge");
            require(Arrays.equals(next, frame), why);
        }
    }

    private static byte[] fan(int level) { return DClimateProtocol.event(0x0103, new int[] {level}); }

    private static byte[] read() {
        java.nio.ByteBuffer call = java.nio.ByteBuffer.allocate(50).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                .put(new byte[]{'D','C','B','1',2,0x40,42,0});
        call.putInt(5).put((byte)DClimateProtocol.CP).put((byte)1).putShort((short)0x0102).put((byte)0).put((byte)0);
        return call.array();
    }

    public static void main(String[] args) throws Exception {
        final Car car = new Car();
        final Listener datc = new Listener(1), bcm = new Listener(2);
        final Wire wire = new Wire();
        final PipedInputStream input = new PipedInputStream();
        PipedOutputStream dcore = new PipedOutputStream(input);
        final Throwable[] problem = new Throwable[1];
        SystemClock.testElapsed = 1000;
        Thread serving = new Thread("bridge") {
            @Override public void run() {
                try {
                    new DClimateBinderMain(car, new DClimateListeners.Slot[] {datc, bcm}, 1000)
                            .serve(input, wire, HOUR_MS);
                } catch (Throwable failed) { problem[0] = failed; }
            }
        };
        serving.setDaemon(true);
        serving.start();
        wire.expect(DClimateProtocol.hello(car.abi, 255), "HELLO");

        datc.event(car.binder, 0x0103, new int[] {4});
        wire.expect(fan(4), "callback while idle");

        // 노브를 돌리는 동안에는 정한 간격마다 마지막 값만 보낸다.
        for (int level = 5; level <= 8; level++) datc.event(car.binder, 0x0103, new int[] {level});
        dcore.write(read());
        dcore.flush();
        byte[] answer = wire.frames.poll(30, TimeUnit.SECONDS);
        require(answer != null && answer[5] == DClimateProtocol.RET, "a CALL does not wait for the gap");
        require(wire.frames.isEmpty(), "events inside the gap stay in the bridge");
        SystemClock.testElapsed += 40L;
        wire.expect(fan(8), "newest value after the gap");

        SystemClock.testElapsed += 40L;
        bcm.event(car.binder, 0x0201, new int[] {2, 0});
        wire.expect(DClimateProtocol.event(0x0201, new int[] {2, 0}), "steering heat has only a callback");
        require(wire.frames.isEmpty(), "every value leaves once");

        dcore.close();
        serving.join(30000);
        require(!serving.isAlive() && problem[0] == null, "bridge end: " + problem[0]);
        datc.event(car.binder, 0x0103, new int[] {1});
        datc.event(car.binder, 0x0103, new int[] {2});
        require(datc.detachAll() && bcm.detachAll(), "an OEM thread never blocks on a bridge that has ended");
        System.out.println("BinderWakeTest OK");
    }
}
