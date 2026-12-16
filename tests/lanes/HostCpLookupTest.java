// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

/** Exercise both DiPO readers, including unrelated field layouts in the same cache slot. */
public final class HostCpLookupTest {
    private static class Base {
        private int Aa = 711;
        private Integer BB = 821;
    }
    private static final class Other extends Base {
        private int Aa = -9;
    }
    private static final class Invalid {
        private byte Aa = 3;
        private Object BB;
    }

    private static class Message {
        int groups, reads, arrays;
        boolean fail;
        int count = 1;
        int[] raw = new int[]{9};

        public Message getItemGroup() { groups++; return this; }
        public int getItemCnt() { return count; }
        public Object getObjItem() { throw new AssertionError("wrong overload"); }
        public Object getObjItem(int i) { reads++; return this; }
        public int getItemId() { return 10; }
        public int getItemParamType() { return 6; }
        public int[] getItemIntArray() {
            arrays++;
            if (fail) throw new IllegalStateException("transient");
            return raw;
        }
    }

    private static final class Different extends Message {
        public int getItemId() { return 7; }
    }

    private static void readMessage(int seed) {
        Message msg = new Message();
        Different different = new Different();
        for (int i = 0; i < 256; i++) {
            int meters = seed + i;
            msg.raw[0] = meters;
            if (DanpungCpRoute.uniqueItemInt(msg, 10, 99999999) != meters
                    || DanpungCpRoute.uniqueItemInt(different, 10, 99999999) != -1
                    || DanpungCpRoute.uniqueItemInt(different, 7, 99999999) != 9)
                throw new AssertionError("wrong method or stale packet");
        }
        if (msg.groups != 256 || msg.reads != 256 || msg.arrays != 256
                || different.groups != 512 || different.reads != 512 || different.arrays != 256)
            throw new AssertionError("getter bypassed");
        msg.count = 2;
        if (DanpungCpRoute.uniqueItemInt(msg, 10, 99999999) != -2) throw new AssertionError("duplicate");
        msg.count = 1;
        msg.fail = true;
        if (DanpungCpRoute.uniqueItemInt(msg, 10, 99999999) != -2) throw new AssertionError("getter");
        msg.fail = false;
        msg.raw = new int[]{21};
        if (DanpungCpRoute.uniqueItemInt(msg, 10, 99999999) != 21) throw new AssertionError("recovery");
    }

    private static void rejects(Method getter, Object receiver, String name, Class<?> problem) throws Exception {
        try {
            getter.invoke(null, receiver, name);
            throw new AssertionError("unexpected acceptance");
        } catch (InvocationTargetException expected) {
            if (!problem.isInstance(expected.getCause())) throw expected;
        }
    }

    private static void exercise(Class<?> reader, int seed) throws Exception {
        Method field = reader.getDeclaredMethod("field", Object.class, String.class);
        Method number = reader.getDeclaredMethod("integer", Object.class, String.class);
        field.setAccessible(true);
        number.setAccessible(true);
        Base base = new Base();
        Other shadow = new Other();
        Invalid invalid = new Invalid();
        for (int i = 0; i < 512; i++) {
            int n = i + seed;
            base.Aa = n;
            base.BB = Integer.valueOf(n + 1000);
            if (!Integer.valueOf(n).equals(number.invoke(null, base, "Aa"))
                    || !base.BB.equals(field.invoke(null, base, "BB"))
                    || !base.BB.equals(number.invoke(null, base, "BB"))
                    || !Integer.valueOf(-9).equals(number.invoke(null, shadow, "Aa")))
                throw new AssertionError("stale value, name collision or wrong declaring class");
        }
        rejects(field, shadow, "BB", NoSuchFieldException.class);
        rejects(number, invalid, "Aa", IllegalArgumentException.class);
        rejects(number, invalid, "BB", IllegalArgumentException.class);
        invalid.BB = Integer.valueOf(5);
        if (!invalid.BB.equals(number.invoke(null, invalid, "BB"))) throw new AssertionError("boxed field");
        invalid.BB = "5";
        rejects(number, invalid, "BB", IllegalArgumentException.class);
    }

    public static void main(String[] args) throws Exception {
        if ("Aa".hashCode() != "BB".hashCode()) throw new AssertionError("fixture");
        Thread[] workers = new Thread[4];
        final Throwable[] failures = new Throwable[workers.length];
        for (int i = 0; i < workers.length; i++) {
            final int slot = i;
            workers[i] = new Thread(new Runnable() {
                public void run() {
                    try {
                        exercise((slot & 1) == 0 ? DanpungCpTurn.class : DanpungCpStandard.class, slot * 10000);
                        readMessage(slot * 500);
                    } catch (Throwable failed) { failures[slot] = failed; }
                }
            });
            workers[i].start();
        }
        for (int i = 0; i < workers.length; i++) {
            workers[i].join(10000L);
            if (workers[i].isAlive()) throw new AssertionError("lookup blocked");
            if (failures[i] != null) throw new AssertionError(failures[i]);
        }
        System.out.println("DiPO field identity, live packet getters and live values passed");
    }
}
