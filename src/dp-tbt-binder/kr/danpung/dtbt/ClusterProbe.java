// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.dtbt;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/** 순정 래퍼와 서비스 인터페이스의 짝을 확인한다. OEM 클래스는 초기화하지 않는다. */
final class ClusterProbe {
    private static final String SERVICE = "com.hkmc.micom.cluster";
    private static final String INTERFACE = "com.hkmc.cluster.IClusterService";
    private static final String WRAPPER = "com.hkmc.cluster.NavigationCluster";
    static final String[] TRAP_FIELDS = {
        "fixedSpeed", "mobileSpeed", "overSpeedAlarm", "redlineSpeed", "nonSpeed",
        "warningZone", "curveWarning", "mergeWarning", "tollGateCurrency", "tollGate", "displayTG",
        "barGraphLevel", "speedLimit", "busSpeed", "speedLimitType", "speedLimitUnit", "speedInfoType",
        "warningZone2", "warningZone3", "warningZone4", "displayCountry", "cameraSafetyAlert"
    };

    private final Object binder;
    private final Method isAlive;
    private final int mask;
    private final Class<?> api;
    private final Class<?> service;
    private static final Class<?>[] TURN_ARGS = {int.class, int.class, float.class, float.class,
            int.class, int.class, int.class, int.class, int.class};

    private ClusterProbe(Object binder, Method isAlive, int mask, Class<?> api, Class<?> service) {
        this.binder = binder;
        this.isAlive = isAlive;
        this.mask = mask;
        this.api = api;
        this.service = service;
    }

    private static Class<?> load(String name) throws ClassNotFoundException {
        return Class.forName(name, false, ClusterProbe.class.getClassLoader());
    }

    static ClusterProbe discover() {
        try {
            Object handle = load("android.os.ServiceManager").getMethod("checkService", String.class)
                    .invoke(null, SERVICE);
            Class<?> api = load("android.os.IBinder");
            return check(handle, api, load(WRAPPER), load(INTERFACE), load("android.content.Context"));
        } catch (Exception unavailable) {
            return absent();
        } catch (LinkageError unavailable) {
            return absent();
        }
    }

    private static ClusterProbe absent() {
        return new ClusterProbe(null, null, 0, null, null);
    }

    static ClusterProbe check(Object handle, Class<?> api, Class<?> wrapper, Class<?> service, Class<?> context) {
        try {
            if (!api.isInstance(handle)
                    || !Boolean.TRUE.equals(api.getMethod("pingBinder").invoke(handle))
                    || !INTERFACE.equals(api.getMethod("getInterfaceDescriptor").invoke(handle)))
                return absent();
            wrapper.getConstructor(context);
            int caps = pair(wrapper, service, TbtFrame.TBT, "updateTBTInfo", "updateNavigationTBTInfo", TURN_ARGS)
                    | pair(wrapper, service, TbtFrame.LANE, "updateLaneInfo", "updateNavigationLaneInfo", byte[].class)
                    | pair(wrapper, service, TbtFrame.REMAIN, "updateRemainDis", "updateNavigationRemainDis",
                            int.class, int.class, int.class, int.class)
                    | pair(wrapper, service, TbtFrame.CLU14, "updateCluDataNew_14", "updateNavigationCluDataNew_14",
                            int.class, int.class, int.class, int.class, int.class)
                    | trap(wrapper, service)
                    | pair(wrapper, service, TbtFrame.TURNS, "updateTPTurnListNew", "updateTPTurnListNew", byte[].class);
            return new ClusterProbe(handle, api.getMethod("isBinderAlive"), caps, api, service);
        } catch (Exception unavailable) {
            return absent();
        } catch (LinkageError unavailable) {
            return absent();
        }
    }

    private static int pair(Class<?> wrapper, Class<?> service, int kind, String entry, String target,
                            Class<?>... params) {
        try {
            Method local = wrapper.getMethod(entry, params);
            Method remote = service.getMethod(target, params);
            return !Modifier.isStatic(local.getModifiers()) && !Modifier.isStatic(remote.getModifiers())
                    && local.getReturnType() == void.class && remote.getReturnType() == void.class
                    ? 1 << (kind - 1) : 0;
        } catch (Exception unavailable) {
            return 0;
        } catch (LinkageError unavailable) {
            return 0;
        }
    }

    private static int trap(Class<?> wrapper, Class<?> service) {
        try {
            Class<?> type = load(wrapper.getName() + "$NaviTbtTrapInfo");
            type.getConstructor();
            for (String name : TRAP_FIELDS) {
                Field field = type.getField(name);
                if (field.getType() != int.class || Modifier.isStatic(field.getModifiers())
                        || Modifier.isFinal(field.getModifiers())) return 0;
            }
            return pair(wrapper, service, TbtFrame.TRAP, "updateTBTTrapInfoNew", "updateNavigationTBTTrapInfoNew", type);
        } catch (Exception unavailable) {
            return 0;
        } catch (LinkageError unavailable) {
            return 0;
        }
    }

    int capabilities() { return alive() ? mask : 0; }

    // 기본 모드에서는 Stub을 초기화하거나 프록시를 만들지 않는다.
    PrimaryOutput bindPrimary() {
        if (capabilities() != DTbtBinderMain.ALL) return null;
        try {
            Method connect = load(service.getName() + "$Stub").getMethod("asInterface", api);
            if (!Modifier.isStatic(connect.getModifiers()) || connect.getReturnType() != service) return null;
            Object proxy = connect.invoke(null, binder);
            if (!service.isInstance(proxy) || service.getMethod("asBinder").invoke(proxy) != binder)
                return null;
            Method update = service.getMethod("updateNavigationTBTInfo", TURN_ARGS);
            return alive() ? new PrimaryOutput(proxy, update) : null;
        } catch (Exception unavailable) {
            return null;
        } catch (LinkageError unavailable) {
            return null;
        }
    }

    boolean alive() {
        try {
            return binder != null && Boolean.TRUE.equals(isAlive.invoke(binder));
        } catch (Exception dead) {
            return false;
        }
    }
}
