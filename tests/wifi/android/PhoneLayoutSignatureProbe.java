package kr.danpung.usbexisting;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/** Runs the chain's production classes on the PhoneProjection signatures extracted for this JVM. */
public final class PhoneLayoutSignatureProbe {
    private static void rejectGetter(String helper, String method, Object value) throws Exception {
        Class<?> cls = Class.forName(DanpungPendingSwitch.class.getName() + "$" + helper);
        java.lang.reflect.Constructor<?> ctor = cls.getDeclaredConstructor();
        ctor.setAccessible(true);
        Method read = cls.getDeclaredMethod(method, Object.class);
        read.setAccessible(true);
        try {
            read.invoke(ctor.newInstance(), value);
            throw new AssertionError("accepted invalid getter in " + method);
        } catch (InvocationTargetException rejected) {
            if (!(rejected.getCause() instanceof NoSuchMethodException)) throw rejected;
        }
    }

    public static void main(String[] args) throws Exception {
        int expected = Integer.parseInt(args[0]);
        // Separate class loaders for every shape. Exercise a complete mapping
        // with new names and a current/requested swap, without global rewriting.
        boolean bound = args.length == 2 && "bound".equals(args[1]);
        boolean legacyService = expected == 39 || expected == 240;
        if (bound) {
            String[] resolved = { "resumeNow", "btRef", "parentRef", "records", "timer",
                    legacyService ? "lQ" : "lO", legacyService ? "lP" : "lN", "wire", "jR", "now", "jP" };
            int i = 0;
            for (String[] row : DanpungPendingSwitch.PP_V040_MEMBERS) {
                if (row.length != 9 || !row[8].startsWith("@")) throw new AssertionError(row[2]);
                row[8] = resolved[i++];
            }
            if (i != 11) throw new AssertionError("expected eleven roles");
            expected = 255;
        }
        ClassLoader loader = PhoneLayoutSignatureProbe.class.getClassLoader();
        Class<?> service = Class.forName(DanpungPendingSwitch.PP_SERVICE, false, loader);
        Object owner = service.getDeclaredConstructor().newInstance();
        int selected = DanpungPendingSwitch.ppLayoutOf(loader);
        Method resumeName = DanpungExistingAp.class.getDeclaredMethod("ppResumeName", Object.class);
        resumeName.setAccessible(true);
        String resume = (String)resumeName.invoke(null, owner);
        boolean rejected = args.length == 2 && !bound;
        if (rejected && resume != null) throw new AssertionError("unsafe resume");
        String handler = rejected ? null : DanpungPendingSwitch.ppName(owner, "lO");
        int proof = DanpungPendingSwitch.ppEvidence(loader, selected);
        int expectedProof = bound ? 5 : args.length == 1 ? 1 : "ambiguous".equals(args[1]) ? 2 : 3;
        Field observation = DanpungPendingSwitch.class.getDeclaredField("ppObservation");
        observation.setAccessible(true);
        if (proof != expectedProof || observation.getInt(null) != (expected | expectedProof << 8))
            throw new AssertionError("PhoneProjection observation " + proof + " expected " + expectedProof);
        System.out.println("expected=" + expected + " selected=" + selected + " resume=" + resume + " handler=" + handler + " proof=" + proof);
        if (selected != expected || DanpungPendingSwitch.ppLayout(owner) != expected) {
            throw new AssertionError("PhoneProjection firmware layout");
        }
        Class<?> status = Class.forName(DanpungPendingSwitch.PP_STATUS, false, loader);
        Object info = status.getDeclaredConstructor().newInstance();
        if (args.length == 2 && args[1].equals("reject-getter")) {
            service.getDeclaredField("lP").set(owner, info);
            rejectGetter("ReflectRuntime", "currentStatus", owner);
            rejectGetter("ReflectProbe", "wirelessCpActive", info);
            if (status.getField("mutations").getInt(null) != 0) throw new AssertionError("status changed");
            return;
        }
        if (rejected) return;
        if (bound) {
            String[] fields = { "mTransferType", "mPPType", "mDeviceStatus", "mReadyStatus" };
            for (int i = 0; i < fields.length; i++) {
                Field f = status.getDeclaredField(fields[i]);
                f.setAccessible(true);
                f.setInt(info, 40+i);
                if (DanpungPendingSwitch.statusValue(info, 7+i) != 40+i) throw new AssertionError("value");
                f.setInt(info, -100-i);
                if (DanpungPendingSwitch.statusValue(info, 7+i) != -100-i) throw new AssertionError("stale");
            }
            if (status.getField("calls").getInt(null) != 0) throw new AssertionError("getter invoked");
            service.getDeclaredField(legacyService ? "lQ" : "lO").set(owner, info);
            if (DanpungPendingSwitch.member(owner, 5) != info || DanpungPendingSwitch.member(owner, 6) != null)
                throw new AssertionError("swapped device assignment");
            try {
                DanpungPendingSwitch.statusValue(owner, 7);
                throw new AssertionError("wrong owner");
            } catch (IllegalArgumentException ok) { }
        }
        for (String[] row : DanpungPendingSwitch.PP_V040_MEMBERS) {
            Class<?> declaring = Class.forName(row[1], false, loader);
            String name = DanpungPendingSwitch.ppName(owner, row[2]);
            int column = expected == 39 ? 2 : expected == 40 ? 3 : expected == 140 ? 5 : 6;
            if (expected == 240) column = row[1].equals(DanpungPendingSwitch.PP_SERVICE) ? 2 : 3;
            if (bound) column = 8;
            if (bound && declaring == status) {
                String role = row[2];
                int value = "jN".equals(role) ? 7 : "iU".equals(role) ? 11 : "jO".equals(role) ? 13 : 17;
                if (DanpungPendingSwitch.ppInt(info, name) != value) throw new AssertionError("wrong field " + role);
            } else if (!name.equals(row[column])) throw new AssertionError(row[2] + " -> " + name);
            Class<?> type;
            if ("M".equals(row[0])) {
                Method method = declaring.getMethod(name);
                if (Modifier.isStatic(method.getModifiers())) throw new AssertionError(name);
                type = method.getReturnType();
                if (declaring == status) DanpungPendingSwitch.ppInt(info, name);
            } else {
                Field field = declaring.getDeclaredField(name);
                field.setAccessible(true);
                if (Modifier.isStatic(field.getModifiers())) throw new AssertionError(name);
                type = field.getType();
            }
            if (!type.getName().equals(row[4])) throw new AssertionError(type + " for " + name);
        }
        if (!resume.equals(bound ? "resumeNow" : legacyService ? "dg" : "dd")
                || !handler.equals(bound ? "timer" : legacyService ? "lO" : "lM")) {
            throw new AssertionError("resume or handler");
        }
        service.getMethod(resume).invoke(owner);
        Field timer = service.getDeclaredField(handler);
        timer.setAccessible(true);
        timer.get(owner);
    }
}
