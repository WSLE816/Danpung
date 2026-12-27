// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.dclimate;

import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.Parcelable;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.atomic.AtomicReference;

/** Binder 스레드는 고정 개수의 최신 이벤트만 교체한다. 소켓은 DCB1 작업자만 소유한다. */
final class DClimateListeners {
    // KitKat Binder 트랜잭션 버퍼의 최대 크기. 요청 가능한 유효 길이에 대해서만 할당한다.
    static final int MAX_OUT_BYTES = 1024 * 1024;
    static boolean isOutArray(int code) { return code == 0x25 || code == 0x27; }
    interface OutReply { void success(byte[] bytes); }

    static void replyOutArray(int length, OutReply reply) {
        reply.success(length >= 0 && length <= MAX_OUT_BYTES ? new byte[length] : null);
    }

    static final String[] BCM_EVENTS = {
        "onRemoteTeleHeatingStatusChanged", "onSeatHeaterStatusChanged", "onSeatVentilationStatusChanged",
        "onDrvSeatHeaterStatusChanged", "onAstSeatHeaterStatusChanged", "onRLSeatHeaterStatusChanged",
        "onRRSeatHeaterStatusChanged"
    };
    static final int[] BCM_COUNTS = {2, 4, 4, 1, 1, 1, 1};

    // DatcStatus exposes its values through methods on V039 and V040. The
    // driver's distribution is getModeDrive(), not the one-bit vent option.
    static final class StatusReader {
        private static final Object[] NO_ARGS = new Object[0];
        private final Method[] access;

        StatusReader(Class<?> type) throws NoSuchMethodException {
            String[] names = {"getMainBlowerLevel", "getModeDrive", "getOperationStatus", "getAuto",
                    "getAirconOnOff", "getIntake", "getSyncDisp", "getDriverOnly"};
            access = new Method[names.length];
            for (int i = 0; i < names.length; i++) {
                Method m = type.getMethod(names[i]);
                if (m.getReturnType() != int.class || Modifier.isStatic(m.getModifiers()))
                    throw new NoSuchMethodException(names[i]);
                access[i] = m;
            }
        }

        int[] values(Object status) throws Exception {
            int[] sample = new int[access.length];
            for (int i = 0; i < sample.length; i++) sample[i] = (Integer)access[i].invoke(status, NO_ARGS);
            return sample;
        }
    }

    // Resolve the OEM class once, lazily, so missing DATC support cannot
    // disable the other listener or the temperature callback.
    private static final class StatusParcel {
        static final Parcelable.Creator<?> CREATOR;
        static final StatusReader READER;
        static {
            Parcelable.Creator<?> creator = null;
            StatusReader reader = null;
            try {
                Class<?> type = Class.forName("com.hkmc.datc.DatcStatus");
                creator = (Parcelable.Creator<?>)type.getField("CREATOR").get(null);
                reader = new StatusReader(type);
            } catch (Exception unavailable) { /* No partial status frames. */ }
            CREATOR = creator;
            READER = reader;
        }
    }

    static class Slot {
        private static final int[] HEATING_REPLAY_MS = {2000, 5000, 12000, 25000, 60000, 120000};
        final int service;
        final AtomicReference<IBinder> owner = new AtomicReference<IBinder>();
        private final byte[][] latest;
        private final int registerCode;
        private final int unregisterCode;
        private final int[] events;
        private volatile IBinder.DeathRecipient death;
        // 서비스 관리자에서 A→B→A로 전환되더라도 살아 있는 A에는 기존 리스너가 남는다.
        // 모호한 transact 실패도 재등록하지 않도록 호출 전에 이 표에 기록한다.
        private final IdentityHashMap<IBinder, Registration> registered = new IdentityHashMap<IBinder, Registration>();
        static final class Registration { IBinder callback, token; boolean confirmed; }
        private boolean live;
        private int[] heating;
        private int heatingAttempt;
        private Slot pendingDetach;
        /** The serving thread's queue. Set once, before it starts waiting. */
        volatile Queue<byte[]> wake;

        Slot(int service) {
            this.service = service;
            latest = new byte[service == 1 ? 5 : 7][];
            String iface = service == 1 ? DClimateCarApi.DATC_LISTENER : DClimateCarApi.BCM_LISTENER;
            String required = service == 1 ? DClimateCarApi.DATC_LISTENER_PRINT : DClimateCarApi.BCM_LISTENER_PRINT;
            String register = service == 1 ? "registerDATCListener" : "registerBCMListener";
            String unregister = service == 1 ? "unregisterDATCListener" : "unregisterBCMListener";
            String listenerSig = "(L" + iface.replace('.', '/') + ";Landroid/os/IBinder;)V";
            boolean matched = required.equals(DClimateCarApi.fingerprint(iface));
            registerCode = matched ? DClimateCarApi.code(DClimateOem.INTERFACES[service], register, listenerSig) : -1;
            unregisterCode = matched ? DClimateCarApi.code(DClimateOem.INTERFACES[service], unregister, listenerSig) : -1;
            if (service == 1) {
                events = new int[] {
                    DClimateCarApi.code(iface, "onTemperatureInformation", "(FIFIFIFIFIFIFIFI)V"),
                    DClimateCarApi.code(iface, "onDatcStatus", "(Lcom/hkmc/datc/DatcStatus;)V")
                };
            } else {
                events = new int[BCM_EVENTS.length];
                for (int i = 0; i < events.length; i++) {
                    int count = BCM_COUNTS[i];
                    String sig = count == 4 ? "(IIII)V" : count == 2 ? "(II)V" : "(I)V";
                    events[i] = DClimateCarApi.code(iface, BCM_EVENTS[i], sig);
                }
            }
        }

        // Use the same verified ABI, with a separate callback Binder, token and death recipient.
        private Slot(Slot primary) {
            service = primary.service;
            latest = new byte[primary.latest.length][];
            registerCode = primary.registerCode;
            unregisterCode = primary.unregisterCode;
            events = primary.events;
        }

        Slot heatingProbe() { return new Slot(this); }

        synchronized void event(IBinder source, int kind, int[] values) {
            if (!live || owner.get() != source) return;
            latest[(kind & 255) - 1] = DClimateProtocol.event(kind, values);
            if (kind == 0x0201) {
                heating = values;
                if (wheelKnown(values[0]) && rearKnown(values[1])) heatingAttempt = HEATING_REPLAY_MS.length;
            }
            // The OEM service waits for this Binder thread. A full queue already holds a CALL,
            // and the serving thread looks at the events after it.
            Queue<byte[]> serving = wake;
            if (serving != null) serving.offer(DClimateBinderMain.WAKE);
        }

        private static boolean wheelKnown(int v) { return v >= 0 && v <= 2; }
        private static boolean rearKnown(int v) { return v == 0 || v == 1; }

        // A bulk BCM boot response fills the cache without publishing the two heating values.
        // A fresh listener gets a synchronous snapshot. Re-registering the primary is a no-op.
        void refreshHeating(long elapsed) {
            final IBinder source;
            final IBinder.DeathRecipient generation;
            final int[] before;
            synchronized (this) {
                if (service != 2 || pendingDetach != null || !listening()
                        || heatingAttempt == HEATING_REPLAY_MS.length
                        || elapsed < HEATING_REPLAY_MS[heatingAttempt]) return;
                do { heatingAttempt++; } while (heatingAttempt < HEATING_REPLAY_MS.length
                        && elapsed >= HEATING_REPLAY_MS[heatingAttempt]);
                source = owner.get();
                generation = death;
                before = heating;
            }
            Slot probe = heatingProbe();
            int[] pair;
            try {
                probe.attach(source);
                synchronized (probe) {
                    pair = probe.listening() ? probe.heating : null;
                }
            } finally {
                // An ambiguous register can have succeeded. Keep its identity for shutdown cleanup.
                if (!probe.detachAll()) pendingDetach = probe;
            }
            if (pair == null || pendingDetach != null || !source.isBinderAlive()) return;
            synchronized (this) {
                if (!live || owner.get() != source || death != generation || heating != before) return;
                int wheel = before == null ? -1 : before[0];
                int rear = before == null ? -1 : before[1];
                boolean fillWheel = !wheelKnown(wheel) && wheelKnown(pair[0]);
                boolean fillRear = !rearKnown(rear) && rearKnown(pair[1]);
                if (fillWheel || fillRear) event(source, 0x0201,
                        new int[] {fillWheel ? pair[0] : wheel, fillRear ? pair[1] : rear});
            }
        }

        synchronized byte[][] snapshot() { return latest.clone(); }

        synchronized boolean listening() {
            Registration registration = registered.get(owner.get());
            return live && registration != null && registration.confirmed;
        }

        synchronized void died(IBinder source, IBinder.DeathRecipient recipient) {
            if (owner.get() == source && death == recipient) {
                live = false;
                heating = null;
                Arrays.fill(latest, null);
            }
        }

        // DCB1 작업자 1개만 호출한다. 등록 transact 중 동기 리스너가 진입할 수 있어 락 밖에서 등록한다.
        boolean attach(final IBinder next) {
            IBinder old = owner.get();
            synchronized (this) {
                if (registered.size() > 1 || old != next) {
                    Iterator<IBinder> i = registered.keySet().iterator();
                    while (i.hasNext()) if (!i.next().isBinderAlive()) i.remove();
                }
            }
            if (next == old || next == null && old.isBinderAlive()) return false;
            IBinder.DeathRecipient oldDeath;
            synchronized (this) {
                oldDeath = death;
                death = null;
                owner.set(next);
                live = next != null;
                heating = null;
                heatingAttempt = 0;
                Arrays.fill(latest, null);
            }
            if (old != null && oldDeath != null) {
                try { old.unlinkToDeath(oldDeath, 0); } catch (RuntimeException gone) {}
            }
            if (next == null) return true;
            IBinder.DeathRecipient nextDeath = new IBinder.DeathRecipient() {
                @Override public void binderDied() { died(next, this); }
            };
            death = nextDeath;
            try {
                next.linkToDeath(nextDeath, 0);
                Registration registration = null;
                synchronized (this) {
                    if (!registered.containsKey(next)) {
                        registration = new Registration();
                        registered.put(next, registration);
                    }
                }
                if (registration != null) register(next, registration);
            } catch (Throwable unavailable) {
                // 등록 전송 뒤 원격 예외가 발생하면 적용 여부가 모호하다. 동일 IBinder에 재전송하지 않는다.
                // The caller reports how many registrations were acknowledged.
            }
            return true;
        }

        boolean detachAll() {
            IBinder old;
            IBinder.DeathRecipient oldDeath;
            List<IBinder> binders;
            synchronized (this) {
                old = owner.getAndSet(null);
                live = false;
                heating = null;
                Arrays.fill(latest, null);
                oldDeath = death;
                death = null;
                binders = new ArrayList<IBinder>(registered.keySet());
            }
            if (old != null && oldDeath != null) {
                try { old.unlinkToDeath(oldDeath, 0); } catch (Throwable gone) {}
            }
            // 레일이 닫혀 끝나는 DCB1 작업자 하나만 이 표를 정리한다.
            for (IBinder binder : binders) {
                try {
                    if (binder.isBinderAlive()) unregister(binder, registered.get(binder));
                    registered.remove(binder);
                } catch (Throwable unavailable) {
                    // Keep this entry so shutdown can retry the same callback and token.
                }
            }
            if (pendingDetach != null && pendingDetach.detachAll()) pendingDetach = null;
            return registered.isEmpty() && pendingDetach == null;
        }

        void register(IBinder next, Registration registration) throws Exception {
            if (registerCode <= 0 || unregisterCode <= 0) return;
            registration.callback = new Callback(this, next);
            registration.token = new Binder();
            Parcel data = Parcel.obtain(), reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DClimateOem.INTERFACES[service]);
                data.writeStrongBinder(registration.callback);
                data.writeStrongBinder(registration.token);
                if (!next.transact(registerCode, data, reply, 0)) throw new IllegalStateException("register");
                reply.readException();
                registration.confirmed = true;
            } finally {
                data.recycle();
                reply.recycle();
            }
        }

        void unregister(IBinder binder, Registration registration) throws Exception {
            if (unregisterCode <= 0 || binder == null || registration == null
                    || registration.callback == null || registration.token == null) return;
            Parcel data = Parcel.obtain(), reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DClimateOem.INTERFACES[service]);
                data.writeStrongBinder(registration.callback);
                data.writeStrongBinder(registration.token);
                if (!binder.transact(unregisterCode, data, reply, 0)) throw new IllegalStateException("unregister");
                reply.readException();
            } finally {
                data.recycle();
                reply.recycle();
            }
        }
    }

    static final class Callback extends Binder {
        final Slot slot;
        final IBinder source;
        final String iface;
        Callback(Slot slot, IBinder source) {
            this.slot = slot;
            this.source = source;
            iface = slot.service == 1 ? DClimateCarApi.DATC_LISTENER : DClimateCarApi.BCM_LISTENER;
            // Keep Binder's local descriptor in sync with INTERFACE_TRANSACTION.
            // No local IInterface implementation is exposed to callers.
            attachInterface(null, iface);
        }

        @Override protected boolean onTransact(int code, Parcel data, final Parcel reply, int flags) {
            if (code == INTERFACE_TRANSACTION) {
                if (reply != null) reply.writeString(iface);
                return true;
            }
            if (code < FIRST_CALL_TRANSACTION || code > (slot.service == 1 ? 7 : 55)) return false;
            if (slot.service == 2 && isOutArray(code)) {
                int length = -1;
                try {
                    data.enforceInterface(iface);
                    if (data.dataAvail() >= 4) length = data.readInt();
                } catch (RuntimeException invalid) { /* 잘못된 요청은 null 배열로 답한다. */ }
                if (reply != null) replyOutArray(length, new OutReply() {
                    @Override public void success(byte[] bytes) {
                        reply.writeNoException();
                        reply.writeByteArray(bytes);
                    }
                });
                return true;
            }
            try {
                data.enforceInterface(iface);
                if (slot.service == 1) datc(code, data);
                else bcm(code, data);
            } catch (Throwable unreadable) {
                // OEM Binder 스레드에서 항상 동기 응답한다. 해석하지 못한 이벤트는 게시하지 않는다.
            }
            if (reply != null) reply.writeNoException();
            return true;
        }

        void datc(int code, Parcel data) throws Exception {
            if (code == slot.events[0]) {
                // float와 int 모두 한 워드다. 온도의 IEEE 754 비트를 그대로 유지한다.
                if (data.dataAvail() < 32) return;
                slot.event(source, 0x0101, words(data, 8));
                if (data.dataAvail() >= 16) slot.event(source, 0x0102, words(data, 4));
            } else if (code == slot.events[1] && data.dataAvail() >= 4 && data.readInt() == 1
                    && StatusParcel.READER != null && StatusParcel.CREATOR != null) {
                Object status = StatusParcel.CREATOR.createFromParcel(data);
                if (status == null) return;
                int[] sample = StatusParcel.READER.values(status);
                synchronized (slot) {
                    slot.event(source, 0x0103, new int[] {sample[0]});
                    slot.event(source, 0x0104, new int[] {sample[1]});
                    slot.event(source, 0x0105, Arrays.copyOfRange(sample, 2, 8));
                }
            }
        }

        void bcm(int code, Parcel data) {
            for (int i = 0; i < slot.events.length; i++) {
                if (code == slot.events[i]) {
                    if (data.dataAvail() >= 4 * BCM_COUNTS[i])
                        slot.event(source, 0x0201 + i, words(data, BCM_COUNTS[i]));
                    return;
                }
            }
        }

        int[] words(Parcel data, int count) {
            int[] values = new int[count];
            for (int i = 0; i < count; i++) values[i] = data.readInt();
            return values;
        }
    }

    private DClimateListeners() {}
}
