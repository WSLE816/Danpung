package kr.danpung.usbexisting;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/** Runs the chain's production classes on the PhoneProjection signatures extracted for this JVM. */
public final class PhoneLayoutSignatureProbe {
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
        for (String[] row : DanpungPendingSwitch.PP_V040_MEMBERS) {
            Class<?> declaring = Class.forName(row[1], false, loader);
            String name = DanpungPendingSwitch.ppName(owner, row[2]);
            int column = expected == 39 ? 2 : expected == 40 ? 3 : expected == 140 ? 5 : 6;
            if (!name.equals(row[column])) throw new AssertionError(row[2] + " -> " + name);
            Class<?> type;
            if ("M".equals(row[0])) {
                Method method = declaring.getMethod(name);
                if (Modifier.isStatic(method.getModifiers())) throw new AssertionError(name);
                type = method.getReturnType();
            } else {
                Field field = declaring.getDeclaredField(name);
                field.setAccessible(true);
                if (Modifier.isStatic(field.getModifiers())) throw new AssertionError(name);
                type = field.getType();
            }
            if (!type.getName().equals(row[4])) throw new AssertionError(type + " for " + name);
        }
        if (!resume.equals(expected == 39 ? "dg" : "dd") || !handler.equals(expected == 39 ? "lO" : "lM")) {
            throw new AssertionError("resume or handler");
        }
        service.getMethod(resume).invoke(owner);
        Field timer = service.getDeclaredField(handler);
        timer.setAccessible(true);
        timer.get(owner);
    }
}
