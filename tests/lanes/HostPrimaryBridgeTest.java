// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.dnative;

import kr.danpung.test.RuntimeFixture;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/** Exercise the shipping guards without loading a native library. */
public final class HostPrimaryBridgeTest {
    static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    static void field(Class<?> cls, String name, Object value) throws Exception {
        Field f = cls.getDeclaredField(name);
        f.setAccessible(true);
        check(Modifier.isVolatile(f.getModifiers()), "unpublished flag " + name);
        f.set(null, value);
    }

    /** Return an uncertain disposition at the exact JNI commit boundary. */
    public static final class Ack extends DAaBridge.Platform {
        public final java.util.ArrayList<Integer> sent = new java.util.ArrayList<Integer>();
        final int symbol, status;
        public boolean consumed;

        public Ack(int type, int status) throws Exception {
            this.symbol = type;
            this.status = status;
            RuntimeFixture.bridge(DAaBridge.class, this);
            for (String flag : new String[]{"loaded", "bound", "active"}) field(DAaBridge.class, flag, true);
        }
        @Override int primary(int type, int side, int direction, int distance, int a5, int a6, int unit, int bar, int error) {
            if (type == symbol) {
                sent.add(Math.round(Float.intBitsToFloat(distance)));
                if (!consumed) { consumed = true; return status; }
            }
            return 1;
        }
        public void reset() { RuntimeFixture.bridge(DAaBridge.class, new DAaBridge.Platform()); }
    }

    static void exercise(Class<?> cls, File control, boolean cp) throws Exception {
        DAaBridge.Platform aa = new DAaBridge.Platform();
        DCarPlayBridge.Platform car = new DCarPlayBridge.Platform();
        aa.control = control;
        car.control = control;
        RuntimeFixture.bridge(DAaBridge.class, aa);
        RuntimeFixture.bridge(DCarPlayBridge.class, car);
        String name = cls.getSimpleName();
        Method guard = cls.getDeclaredMethod("canSubmitPrimaryTbt");
        guard.setAccessible(true);
        check(!Modifier.isSynchronized(guard.getModifiers()), name + " waits on the session monitor");
        Method submit = cls.getMethod("submitTbt", Object.class, int.class, int.class, float.class,
                float.class, int.class, int.class, int.class, int.class, int.class);
        check(!Modifier.isSynchronized(submit.getModifiers()), name + " I/O under the class monitor");
        Method nativeEntry = cls.getDeclaredMethod("nativePrimaryTbt", int.class, int.class, int.class,
                int.class, int.class, int.class, int.class, int.class, int.class);
        check(Modifier.isStatic(nativeEntry.getModifiers()) && Modifier.isNative(nativeEntry.getModifiers())
                && nativeEntry.getReturnType() == int.class, name + " JNI shape");
        check(!((Boolean) guard.invoke(null)), name + " unbound");
        check((cp ? DCarPlayBridge.clearTbt(null) : DAaBridge.clearTbt(null)) == 1, name + " null cluster");
        field(cls, "loaded", true);
        field(cls, "bound", true);
        if (cp) field(cls, "state", "on");
        else field(cls, "active", true);
        check((Boolean) guard.invoke(null), name + " normal mode");
        File dev = new File(control, "dev.mode");
        check(dev.mkdir() && (Boolean) guard.invoke(null) && dev.delete(), name + " independent of dev marker");
        check(dev.createNewFile() && (Boolean) guard.invoke(null), name + " enabled");
        // Module fuses are enforced twice by the shared Rust sender. The ARM guest
        // verifies each flag with no development marker and an actual socket.
        if (!cp) check(DAaBridge.turnCorrection(0xa1, 0, 0) == 0, "missing JNI keeps stock turn");
        Object owner = new Object();
        check((cp ? DCarPlayBridge.clearTbt(owner) : DAaBridge.clearTbt(owner)) == 1,
                name + " missing JNI method must keep original sender");
        Thread.currentThread().interrupt();
        check(!((Boolean) guard.invoke(null)), name + " cancelled before commit");
        check(Thread.interrupted(), name + " caller interruption flag");
        field(cls, "broken", true);
        check(!((Boolean) guard.invoke(null)), name + " broken bridge");
        field(cls, "broken", false);
        field(cls, "bound", false);
        check(!((Boolean) guard.invoke(null)), name + " unbound again");
        check(dev.delete(), name + " fixture cleanup");
    }

    public static void main(String[] args) throws Exception {
        exercise(DAaBridge.class, new File(args[0]), false);
        exercise(DCarPlayBridge.class, new File(args[0]), true);
        System.out.println("AA / CP TBT sender guards passed");
    }
}
