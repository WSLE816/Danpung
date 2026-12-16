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
        ClassLoader loader = PhoneLayoutSignatureProbe.class.getClassLoader();
        Class<?> service = Class.forName(DanpungPendingSwitch.PP_SERVICE, false, loader);
        Object owner = service.getDeclaredConstructor().newInstance();
        int selected = DanpungPendingSwitch.ppLayoutOf(loader);
        Method resumeName = DanpungExistingAp.class.getDeclaredMethod("ppResumeName", Object.class);
        resumeName.setAccessible(true);
        String resume = (String)resumeName.invoke(null, owner);
        String handler = DanpungPendingSwitch.ppName(owner, "lO");
        System.out.println("expected=" + expected + " selected=" + selected + " resume=" + resume + " handler=" + handler);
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
        for (String[] row : DanpungPendingSwitch.PP_V040_MEMBERS) {
            Class<?> declaring = Class.forName(row[1], false, loader);
            String name = DanpungPendingSwitch.ppName(owner, row[2]);
            int column = expected == 39 ? 2 : expected == 40 ? 3 : expected == 140 ? 5 : 6;
            if (expected == 240) column = row[1].equals(DanpungPendingSwitch.PP_SERVICE) ? 2 : 3;
            if (!name.equals(row[column])) throw new AssertionError(row[2] + " -> " + name);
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
        boolean legacyService = expected == 39 || expected == 240;
        if (!resume.equals(legacyService ? "dg" : "dd") || !handler.equals(legacyService ? "lO" : "lM")) {
            throw new AssertionError("resume or handler");
        }
        service.getMethod(resume).invoke(owner);
        Field timer = service.getDeclaredField(handler);
        timer.setAccessible(true);
        timer.get(owner);
    }
}
