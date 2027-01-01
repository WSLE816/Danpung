// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

/** Exercise the shared DiPO reader, including unrelated field layouts in the same cache slot. */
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

    // Simulates an OEM cursor which mutates the same item and backing array on every read.
    private static final class Cursor extends Message {
        int[] ids = {10, 7, 11, 12};
        int index, step = 9, total = 12, truncate = -1;
        String text = "9.0";
        public int getItemCnt() { return ids.length; }
        public Object getObjItem(int i) {
            if (i == truncate) throw new IllegalStateException("incomplete group");
            reads++;
            index = i;
            raw[0] = ids[i] == 10 ? step : ids[i] == 7 ? total : 2;
            return this;
        }
        public int getItemId() { return ids[index]; }
        public int getItemParamType() { return ids[index] == 12 ? 8 : ids[index] == 11 ? 10 : 6; }
        public String[] getItemStringArray() { return new String[]{text}; }
    }

    private static final class Alternating {
        int reads;
        public Message getItemGroup() {
            Cursor cursor=new Cursor();
            cursor.ids=new int[]{(++reads & 1)==1?12:11};
            return cursor;
        }
    }
    private static void readDistances() {
        Alternating split=new Alternating();
        if (CpRouteProbe.hasFreshDisplayPair(split,"9.0",2) || split.reads!=1)
            throw new AssertionError("assembled display unit and digits from separate messages "+split.reads);
        split.reads=0;
        if (DanpungCpRoute.hasConsistentDisplay(split,9,"9.0",2) || split.reads!=1)
            throw new AssertionError("assembled exact distance from separate messages");
        Cursor msg = new Cursor();
        DanpungCpTurn.DistanceItems pair = new DanpungCpTurn.DistanceItems(msg, false);
        if (msg.groups != 1 || msg.reads != 4 || msg.arrays != 2 || pair.step != 9 || pair.total != -1
                || !pair.hasDisplay || pair.digits("9.0", 2) != DanpungCpRoute.decimal("9.0")
                || pair.digits("9", 2) != -1 || pair.digits("9.0", 1) != -1)
            throw new AssertionError("display lookup count or identity");
        msg.step = 7;
        msg.text = "7";
        DanpungCpTurn.DistanceItems arrival = new DanpungCpTurn.DistanceItems(msg, true);
        if (msg.groups != 2 || msg.reads != 8 || msg.arrays != 4 || arrival.step != 7 || arrival.total != 12
                || arrival.hasDisplay || pair.step != 9 || pair.digits(null, 2) != DanpungCpRoute.decimal("9.0"))
            throw new AssertionError("shared or stale distance");
        msg.total = 61;
        msg.ids = new int[]{11, 12, 7, 10, 11};
        pair = new DanpungCpTurn.DistanceItems(msg, false);
        arrival = new DanpungCpTurn.DistanceItems(msg, true);
        if (pair.digits(null, 2) != -1 || !pair.hasDisplay || pair.step != 7
                || arrival.step != 7 || arrival.total != -2)
            throw new AssertionError("invalid sibling");
        msg.ids = new int[]{10, 12, 11, 10, 12};
        pair = new DanpungCpTurn.DistanceItems(msg, false);
        if (pair.step != -2 || pair.unit != -2 || pair.digits("7", 2) != -1)
            throw new AssertionError("duplicate scalar");
        msg.truncate = 3;
        pair = new DanpungCpTurn.DistanceItems(msg, false);
        if (pair.step != -2 || pair.unit != -2 || pair.digits("7", 2) != -1)
            throw new AssertionError("unproven unique item");
        msg.ids = new int[257];
        int reads = msg.reads;
        if (new DanpungCpTurn.DistanceItems(msg, true).step != -1 || msg.reads != reads)
            throw new AssertionError("out-of-bounds group");
    }

    // Java shifts mask the high bits of the distance. Unknown tags must
    // never wrap to a permitted tag, and skipped IDs must not alias a slot.
    private static final class TagCursor extends Message {
        int id=10, type=6, index;
        public int getItemId() { return index+1==count ? id : 32+10; }
        public Object getObjItem(int i) { reads++; index=i; return this; }
        public int getItemParamType() { return type; }
    }

    private static void unknownTags() {
        TagCursor msg=new TagCursor();
        msg.count=256;
        for (int bad : new int[]{38,-26,10,11,1024+2,Integer.MIN_VALUE,Integer.MAX_VALUE}) {
            msg.type=bad;
            if (DanpungCpRoute.uniqueItemInt(msg,10,60)!=-2 || msg.arrays!=0)
                throw new AssertionError("wrong union reader "+bad);
        }
        msg.type=2;
        if (DanpungCpRoute.uniqueItemInt(msg,10,60)!=9 || msg.arrays!=1
                || msg.reads!=256*8) throw new AssertionError("wrong cursor index");
        msg.count=1;
        msg.id=Integer.MAX_VALUE;
        if (DanpungCpRoute.uniqueItemInt(msg,msg.id,60)!=9 || msg.arrays!=2)
            throw new AssertionError("unknown scalar contract");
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

    private static void exercise(int seed) throws Exception {
        Class<?> reader = DanpungCpStandard.class;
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
                        exercise(slot * 10000);
                        unknownTags();
                        readMessage(slot * 500);
                        readDistances();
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
