// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.cpc;

import android.os.IBinder;
import android.os.Parcel;
import java.io.File;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** API 18 호스트에서 동일한 CALL 파서, 쓰기 경계, 서비스 세대 및 응답 생성 경로를 실행한다. */
public final class DipoBinderPortTest {
    static void require(boolean value, String why) {
        if (!value) throw new AssertionError(why);
    }

    public interface MockV039 {
        int getTemperatureUnit();
        final class Stub { static final int TRANSACTION_getTemperatureUnit = 73; }
    }
    public interface MockV040 {
        int getTemperatureUnit();
        final class Stub { static final int TRANSACTION_getTemperatureUnit = 75; }
    }

    /** VR AIDL 대역: 0x0803..0x0805(METHODS 41..43)만 결속된다. abi_ok_mask의 32 이상 비트를 실제로 만든다. */
    public interface MockVr {
        void set_FLSeatHeatVRcmd_Cmd_AVN(int step);
        void set_FRSeatHeatVRcmd_Cmd_AVN(int step);
        int get_VR_SeatDrv_Option();
        final class Stub {
            static final int TRANSACTION_set_FLSeatHeatVRcmd_Cmd_AVN = 61;
            static final int TRANSACTION_set_FRSeatHeatVRcmd_Cmd_AVN = 62;
            static final int TRANSACTION_get_VR_SeatDrv_Option = 63;
        }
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

    static final class MockOem extends DipoOem {
        final Peer peer = new Peer();
        int rear, reverse, mode, speed, regulation, gear = 1;
        int reads, writes, failAt;
        boolean audio = true, sco, aa = true, foreground = true, kr, available = true;
        Thread gateThread;
        MockOem() { super(null); Arrays.fill(codes, 31); }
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
        @Override boolean sco(Object manager) { read(); return sco; }
        @Override boolean aaEnabled() { read(); return aa; }
        @Override boolean projectionForeground() { read(); return foreground; }
        @Override boolean krRegion() { return kr; }
        @Override int invoke(IBinder binder, int index, int[] args) {
            if (DcbProtocol.METHODS[index].write()) {
                require(gateThread == Thread.currentThread(), "gate와 transact의 스레드");
                writes++;
            }
            return 0;
        }
    }

    static byte[] request(int role, int id, int... args) {
        DcbProtocol.Method m = DcbProtocol.METHODS[DcbProtocol.methodIndex(id)];
        ByteBuffer b = DcbProtocol.frame(DcbProtocol.CALL, 42);
        b.putInt(123).put((byte)role).put((byte)m.service).putShort((short)id);
        b.put((byte)(m.write() ? 1 : 0)).put((byte)m.argc);
        for (int v : args) b.putInt(v);
        return b.array();
    }

    static void expect(MockOem oem, byte[] frame, boolean allowed) {
        DcbProtocol.Call call = DcbProtocol.call(frame, frame.length);
        require(call != null, "CALL");
        int writes = oem.writes;
        oem.reads = 0;
        byte[] rep = oem.execute(call);
        ByteBuffer b = ByteBuffer.wrap(rep).order(ByteOrder.LITTLE_ENDIAN);
        require(rep[5] == DcbProtocol.RET && b.getShort(6) == 41 && b.getInt(8) == 123, "RET header");
        require(b.getInt(12) == (allowed ? DcbProtocol.OK : DcbProtocol.LOCKED)
                && b.get(16) == 0, "RET 상태");
        require(oem.writes - writes == (allowed ? 1 : 0), "실제 OEM write 수");
    }

    static void gate() {
        byte[] aa = request(DcbProtocol.AA, 0x0802, 1);
        byte[] cp = request(DcbProtocol.CP, 0x0802, 1);
        MockOem oem = new MockOem();
        expect(oem, aa, true);
        require(oem.reads == 10, "AA 동기 10개");
        for (int i = 1; i <= 10; i++) { oem.failAt = i; expect(oem, aa, false); }
        oem.failAt = 0;
        for (int role : new int[] {DcbProtocol.AA, DcbProtocol.CP}) {
            byte[] frame = request(role, 0x0309, 6);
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
        expect(oem, request(DcbProtocol.AA, 0x020b, 3, 3, 3, 6, 15, 15, 15, 3), true);
        expect(oem, request(DcbProtocol.AA, 0x020b, 3, 3, 3, 15, 15, 15, 15, 3), false);
        expect(oem, request(DcbProtocol.AA, 0x020b, 1, 3, 3, 6, 15, 15, 15, 3), false);
        expect(oem, request(DcbProtocol.AA, 0x020b, 3, 3, 3, 6, 15, 15, 15, 0), false);
        expect(oem, request(DcbProtocol.AA, 0x0104, 999, 0, 0), false);
        oem.available = false; expect(oem, aa, false);
    }

    static void listeners() {
        for (int service = 1; service <= 2; service++) {
            final int[] registered = {0};
            DipoListeners.Slot slot = new DipoListeners.Slot(service) {
                @Override void register(IBinder next, Registration registration) { registered[0]++; }
            };
            Peer first = new Peer(), second = new Peer();
            int kind = (service << 8) + 1;
            require(slot.attach(first.binder), "최초 등록");
            slot.event(first.binder, kind, new int[service == 1 ? 8 : 2]);
            byte[] cached = slot.snapshot()[0];
            for (int i = 0; i < 16; i++) {
                require(!slot.attach(first.binder) && slot.snapshot()[0] == cached, "재접속 시 스냅샷 보존");
            }
            require(registered[0] == 1 && first.links == 1, "같은 IBinder 중복 등록 0");
            IBinder.DeathRecipient oldDeath = first.death;
            require(slot.attach(second.binder), "살아 있는 서비스 교체");
            slot.event(first.binder, kind, new int[service == 1 ? 8 : 2]);
            require(slot.snapshot()[0] == null, "비활성 Binder의 콜백 무시");
            require(slot.attach(first.binder), "A→B→A");
            oldDeath.binderDied();
            slot.event(first.binder, kind, new int[service == 1 ? 8 : 2]);
            require(slot.snapshot()[0] != null && registered[0] == 2, "원래 Binder 등록 재사용");
            first.alive = false;
            first.death.binderDied();
            require(slot.snapshot()[0] == null, "사망한 서비스 스냅샷 폐기");
            require(slot.attach(second.binder), "교체 등록");
            first.death.binderDied();
            slot.event(first.binder, kind, new int[service == 1 ? 8 : 2]);
            require(slot.snapshot()[0] == null, "이전 서비스의 지연 이벤트 거부");
            require(registered[0] == 2 && first.unlinks == 2 && second.links == 2, "서비스별 등록 1회");

            // detachAll(): 소유자/스냅샷 초기화, death unlink, 살아 있는 모든 등록 Binder에 unregister 1회
            final List<IBinder> unregistered = new ArrayList<IBinder>();
            DipoListeners.Slot detachSlot = new DipoListeners.Slot(service) {
                @Override void register(IBinder next, Registration registration) {
                    registration.callback = next;
                    registration.token = next;
                }
                @Override void unregister(IBinder binder, Registration registration) {
                    require(registration.callback == binder && registration.token == binder, "unregister 등록 쌍");
                    unregistered.add(binder);
                }
            };
            Peer liveA = new Peer(), liveB = new Peer(), deadC = new Peer();
            require(detachSlot.attach(liveA.binder), "detach liveA");
            require(detachSlot.attach(deadC.binder), "detach deadC");
            deadC.alive = false;
            require(detachSlot.attach(liveB.binder), "detach liveB");
            detachSlot.event(liveB.binder, kind, new int[service == 1 ? 8 : 2]);
            require(detachSlot.snapshot()[0] != null, "detach 전 스냅샷 존재");
            int unlinksBefore = liveB.unlinks;
            detachSlot.detachAll();
            require(detachSlot.owner.get() == null, "detach 후 owner null");
            require(detachSlot.snapshot()[0] == null, "detach 후 스냅샷 초기화");
            detachSlot.event(liveB.binder, kind, new int[service == 1 ? 8 : 2]);
            require(detachSlot.snapshot()[0] == null, "detach 후 지연 이벤트 차단");
            require(liveB.unlinks == unlinksBefore + 1, "detach 후 unlinkToDeath");
            boolean sawA = false, sawB = false, sawC = false;
            for (IBinder b : unregistered) {
                if (b == liveA.binder) sawA = true;
                if (b == liveB.binder) sawB = true;
                if (b == deadC.binder) sawC = true;
            }
            require(unregistered.size() == 2 && sawA && sawB && !sawC,
                    "살아 있는 등록 Binder 전체 unregister");
            detachSlot.detachAll();
            require(unregistered.size() == 2, "detachAll 멱등성");
        }
        for (int code : new int[] {0x25, 0x27}) {
            require(DipoListeners.isOutArray(code), "OEM out 배열 코드");
            for (final int length : new int[] {0, 1, 256, DipoListeners.MAX_OUT_BYTES, -1, DipoListeners.MAX_OUT_BYTES + 1}) {
                final int[] replies = {0};
                final Thread caller = Thread.currentThread();
                DipoListeners.replyOutArray(length, new DipoListeners.OutReply() {
                    @Override public void success(byte[] bytes) {
                        require(caller == Thread.currentThread(), "Binder 스레드 동기 응답");
                        require(length < 0 || length > DipoListeners.MAX_OUT_BYTES
                                ? bytes == null : bytes != null && bytes.length == length, "out 배열 길이");
                        replies[0]++;
                    }
                });
                require(replies[0] == 1, "단일 응답");
            }
        }
    }

    static void reconnect() throws Exception {
        final MockOem oem = new MockOem();
        final int[] registrations = {0, 0};
        DipoListeners.Slot[] slots = new DipoListeners.Slot[2];
        for (int s = 0; s < slots.length; s++) {
            slots[s] = new DipoListeners.Slot(s + 1) {
                @Override void register(IBinder peer, Registration registration) {
                    registrations[service - 1]++;
                    event(peer, (service << 8) + 1, new int[service == 1 ? 8 : 2]);
                }
            };
        }
        final List<byte[]> sent = new ArrayList<byte[]>();
        final byte[] call = request(DcbProtocol.AA, 0x0802, 1);
        // 전송과 권한 판정은 하위 클래스로 바꾼다. dcore 레일 판정이 없는 호스트에서는 authorized()를 고정한다.
        DipoBinderPort port = new DipoBinderPort(oem, slots) {
            int connections;
            boolean received;
            @Override int open() {
                received = false;
                return ++connections;
            }
            @Override int send(int fd, byte[] frame, int timeout) {
                sent.add(frame);
                return frame.length;
            }
            @Override int recv(int fd, byte[] buffer, int timeout) {
                if (received) return -1;
                received = true;
                System.arraycopy(call, 0, buffer, 0, call.length);
                return call.length;
            }
            @Override void close(int fd) {
                // 익명 하위 클래스 안의 oem은 DipoBinderPort.oem 필드다. 같은 MockOem 객체를 가리킨다.
                if (fd == 1) ((MockOem)this.oem).gear = 0; // 새 DCB1 연결 전 P → D. 현재 지역은 비-KR.
                else Thread.currentThread().interrupt();
            }
            @Override boolean authorized() { return true; }
            @Override void revoked() { throw new AssertionError("권한이 유지되는 동안 회수 콜백"); }
        };
        port.start();
        port.join(5000);
        if (port.isAlive()) port.interrupt();
        require(!port.isAlive() && sent.size() == 8, "두 개의 완전한 DCB1 연결");
        require(Arrays.equals(registrations, new int[] {1, 1}), "데몬 교체에서 리스너 중복 0");
        for (int i = 0; i < sent.size(); i += 4) {
            require(sent.get(i).length == 24, "실제 전송 HELLO 24바이트");
            require(sent.get(i)[5] == DcbProtocol.HELLO && sent.get(i + 1)[5] == DcbProtocol.LSN
                    && sent.get(i + 2)[5] == DcbProtocol.LSN && sent.get(i + 3)[5] == DcbProtocol.RET,
                    "HELLO 직후 캐시 이벤트 재생");
            int status = ByteBuffer.wrap(sent.get(i + 3)).order(ByteOrder.LITTLE_ENDIAN).getInt(12);
            require(i == 0 ? status == DcbProtocol.OK : status == DcbProtocol.LOCKED, "재접속 후 stale P단 거부");
        }
        require(Arrays.equals(sent.get(1), sent.get(5)) && Arrays.equals(sent.get(2), sent.get(6))
                && oem.writes == 1, "같은 스냅샷 재생 및 쓰기 횟수");
    }

    static void revocation() throws Exception {
        final MockOem oem = new MockOem();
        final int[] registered = {0, 0};
        final int[] unregistered = {0, 0};
        DipoListeners.Slot[] slots = new DipoListeners.Slot[2];
        for (int s = 0; s < slots.length; s++) {
            slots[s] = new DipoListeners.Slot(s + 1) {
                @Override void register(IBinder peer, Registration registration) {
                    registered[service - 1]++;
                    registration.callback = peer;
                    registration.token = peer;
                }
                @Override void unregister(IBinder binder, Registration registration) {
                    unregistered[service - 1]++;
                }
            };
        }
        final java.util.concurrent.atomic.AtomicBoolean authorized = new java.util.concurrent.atomic.AtomicBoolean(true);
        final java.util.concurrent.atomic.AtomicInteger opens = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.atomic.AtomicInteger closes = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.atomic.AtomicInteger revokedCalls = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.CountDownLatch connected = new java.util.concurrent.CountDownLatch(1);
        DipoBinderPort port = new DipoBinderPort(oem, slots) {
            @Override int open() { return opens.incrementAndGet(); }
            @Override int send(int fd, byte[] frame, int timeout) {
                if (frame[5] == DcbProtocol.HELLO) connected.countDown();
                return frame.length;
            }
            @Override int recv(int fd, byte[] buffer, int timeout) {
                try { Thread.sleep(20); } catch (InterruptedException stop) { return -1; }
                return 0;
            }
            @Override void close(int fd) {
                require(Thread.currentThread() instanceof DipoBinderPort, "다른 스레드에서 DCB1 FD를 닫음");
                closes.incrementAndGet();
            }
            @Override boolean authorized() { return authorized.get(); }
            @Override void revoked() { revokedCalls.incrementAndGet(); }
        };
        port.start();
        require(connected.await(3, java.util.concurrent.TimeUnit.SECONDS), "DCB1 연결");
        require(Arrays.equals(registered, new int[] {1, 1}), "DATC/BCM 등록 완료");
        authorized.set(false);
        port.join(3500);
        require(!port.isAlive(), "권한 회수 후 DipoBinderPort 자동 종료");
        require(revokedCalls.get() == 1 && closes.get() == opens.get() && opens.get() >= 1, "소켓 닫기 및 회수 콜백");
        // 레일이 닫히면 끝나는 포트 스레드가 OEM 리스너를 직접 해제한다(호출자 정리 없음, 대체 경로 없음).
        require(Arrays.equals(unregistered, new int[] {1, 1}), "회수된 포트가 DATC/BCM 리스너를 스스로 해제");
        require(slots[0].owner.get() == null && slots[1].owner.get() == null, "회수 후 슬롯 소유자 없음");
        require(port.detachListeners() && Arrays.equals(unregistered, new int[] {1, 1}), "해제 멱등성");

        // 시작 전 포트의 stopAndDetach()는 호출 스레드에서 한 번 해제하고, 시작된 적 없는 스레드는 남기지 않는다.
        final int[] idleUnregistered = {0};
        DipoListeners.Slot idle = new DipoListeners.Slot(1) {
            @Override void register(IBinder peer, Registration registration) {
                registration.callback = peer;
                registration.token = peer;
            }
            @Override void unregister(IBinder binder, Registration registration) { idleUnregistered[0]++; }
        };
        require(idle.attach(new Peer().binder), "시작 전 포트 리스너");
        DipoBinderPort unstarted = new DipoBinderPort(oem, new DipoListeners.Slot[] {idle}) {
            @Override boolean authorized() { return true; }
        };
        unstarted.stopAndDetach();
        require(!unstarted.isAlive() && idleUnregistered[0] == 1 && idle.owner.get() == null,
                "시작 전 포트의 stopAndDetach는 즉시 해제");
    }

    static int[] unknown() {
        // DCC4 status 3 프레임(AaClimateMap.unknown이 제거되어 시험이 같은 값을 만든다).
        int[] s = new int[AaClimateMap.REPLY_WORDS];
        Arrays.fill(s, -1);
        s[0] = 3;
        s[7] = 0;
        s[AaClimateMap.OPERABLE] = 0;
        s[AaClimateMap.AMBIENT_HALF_C] = AaClimateMap.AMBIENT_UNKNOWN;
        s[AaClimateMap.SEAT_CAPS] = 0;
        s[AaClimateMap.STEER_MAX] = 0;
        return s;
    }

    static void cpOffFiveCharacteristics() {
        require(DCoreCpMap.HVAC_KNOWN_BIT == (1 << 28) && DCoreCpMap.HVAC_ON_BIT == (1 << 29), "OPERABLE 상위 비트 계약");
        // ON=2, DRIVER_ONLY=0, fan=0 -> 5개 전원 특성(514, 519, 564, 533, 567) 모두 FALSE
        int[] off = unknown();
        off[0] = 0;
        off[2] = 0;
        off[AaClimateMap.DRIVER_ONLY] = 0;
        off[AaClimateMap.OPERABLE] = DCoreCpMap.HVAC_KNOWN_BIT;
        java.util.Map<Long, Object> offMap = DCoreCpMap.readings(off, 0);
        for (long iid : new long[] {ClimateMap.HVAC_ON, ClimateMap.DRIVER_ON, ClimateMap.DRIVER_ZONE_ON,
                ClimateMap.PASSENGER_ON, ClimateMap.PASSENGER_ZONE_ON}) {
            require(Boolean.FALSE.equals(offMap.get(iid)), "HVAC OFF 5특성 false: " + iid);
        }
        require(Boolean.FALSE.equals(offMap.get(ClimateMap.FAN_ON))
                && Long.valueOf(0L).equals(offMap.get(ClimateMap.FAN_LEVEL)), "HVAC OFF 송풍 0");

        // ON=2, fan=-1(송풍 미판독)에서도 5개 전원 특성 모두 FALSE
        off[2] = -1;
        java.util.Map<Long, Object> offNoFan = DCoreCpMap.readings(off, 0);
        for (long iid : new long[] {ClimateMap.HVAC_ON, ClimateMap.DRIVER_ON, ClimateMap.DRIVER_ZONE_ON,
                ClimateMap.PASSENGER_ON, ClimateMap.PASSENGER_ZONE_ON}) {
            require(Boolean.FALSE.equals(offNoFan.get(iid)), "HVAC OFF(fan=-1) 5특성 false: " + iid);
        }
        require(!offNoFan.containsKey(ClimateMap.FAN_ON) && !offNoFan.containsKey(ClimateMap.FAN_LEVEL), "fan=-1 송풍 생략");

        // ON=1, DRIVER_ONLY=0 -> 5개 모두 TRUE
        int[] onDual = unknown();
        onDual[0] = 0;
        onDual[2] = 4;
        onDual[AaClimateMap.DRIVER_ONLY] = 0;
        onDual[AaClimateMap.OPERABLE] = DCoreCpMap.HVAC_KNOWN_BIT | DCoreCpMap.HVAC_ON_BIT;
        java.util.Map<Long, Object> onDualMap = DCoreCpMap.readings(onDual, 0);
        for (long iid : new long[] {ClimateMap.HVAC_ON, ClimateMap.DRIVER_ON, ClimateMap.DRIVER_ZONE_ON,
                ClimateMap.PASSENGER_ON, ClimateMap.PASSENGER_ZONE_ON}) {
            require(Boolean.TRUE.equals(onDualMap.get(iid)), "HVAC ON(dual) 5특성 true: " + iid);
        }

        // ON=1, DRIVER_ONLY=1, fan=0 -> 운전석 TRUE, 조수석 FALSE
        int[] onDriverOnly = unknown();
        onDriverOnly[0] = 0;
        onDriverOnly[2] = 0;
        onDriverOnly[AaClimateMap.DRIVER_ONLY] = 1;
        onDriverOnly[AaClimateMap.OPERABLE] = DCoreCpMap.HVAC_KNOWN_BIT | DCoreCpMap.HVAC_ON_BIT;
        java.util.Map<Long, Object> doMap = DCoreCpMap.readings(onDriverOnly, 0);
        require(Boolean.TRUE.equals(doMap.get(ClimateMap.HVAC_ON))
                && Boolean.TRUE.equals(doMap.get(ClimateMap.DRIVER_ON))
                && Boolean.TRUE.equals(doMap.get(ClimateMap.DRIVER_ZONE_ON))
                && Boolean.FALSE.equals(doMap.get(ClimateMap.PASSENGER_ON))
                && Boolean.FALSE.equals(doMap.get(ClimateMap.PASSENGER_ZONE_ON)), "HVAC ON + DRIVER_ONLY=1");

        // ON=1, 싱글존(DRIVER_ONLY=-1) -> 운전석 TRUE, 조수석 미기록
        onDriverOnly[AaClimateMap.DRIVER_ONLY] = -1;
        java.util.Map<Long, Object> singleMap = DCoreCpMap.readings(onDriverOnly, 0);
        require(Boolean.TRUE.equals(singleMap.get(ClimateMap.HVAC_ON))
                && !singleMap.containsKey(ClimateMap.PASSENGER_ON)
                && !singleMap.containsKey(ClimateMap.PASSENGER_ZONE_ON), "HVAC ON 싱글존");

        // HVAC_KNOWN_BIT 미설정 / 음수 OPERABLE(-1) -> 기존 폴백 유지
        int[] legacy = unknown();
        legacy[0] = 0;
        legacy[2] = 0;
        legacy[AaClimateMap.DRIVER_ONLY] = 0;
        legacy[AaClimateMap.OPERABLE] = -1;
        java.util.Map<Long, Object> legacyMap = DCoreCpMap.readings(legacy, 0);
        require(!legacyMap.containsKey(ClimateMap.HVAC_ON) && !legacyMap.containsKey(ClimateMap.PASSENGER_ON),
                "음수 OPERABLE(-1) 폴백 유지");
    }

    static void wire() {
        require(DcbProtocol.METHODS.length == 46, "동결 메서드 수(DCB1 v2, B-CAN 시트 프로필·VR 상태 포함 46개)");
        for (int i = 1; i < DcbProtocol.METHODS.length; i++)
            require(DcbProtocol.METHODS[i - 1].id < DcbProtocol.METHODS[i].id, "MethodId 엄격 오름차순 " + i);
        require(DcbProtocol.METHODS.length <= 64, "abi_ok_mask u64 한도");
        for (int id : new int[] {0x0202, 0x0203, 0x0204, 0x0205, 0x0206, 0x0207, 0x0208, 0x0209, 0x020a, 0x020b,
                0x0803, 0x0804, 0x0805, 0x0806})
            require(DcbProtocol.methodIndex(id) >= 0, "추가 메서드 " + Integer.toHexString(id));
        require(DcbProtocol.METHODS[DcbProtocol.methodIndex(0x020a)].argc == 4
                && DcbProtocol.METHODS[DcbProtocol.methodIndex(0x020a)].write()
                && DcbProtocol.METHODS[DcbProtocol.methodIndex(0x020b)].argc == 8
                && DcbProtocol.METHODS[DcbProtocol.methodIndex(0x020b)].write()
                && DcbProtocol.methodIndex(0x020b) == 22
                && DcbProtocol.METHODS[DcbProtocol.methodIndex(0x0803)].write()
                && DcbProtocol.METHODS[DcbProtocol.methodIndex(0x0804)].write()
                && !DcbProtocol.METHODS[DcbProtocol.methodIndex(0x0805)].write()
                && !DcbProtocol.METHODS[DcbProtocol.methodIndex(0x0806)].write()
                && DcbProtocol.METHODS[DcbProtocol.methodIndex(0x0806)].argc == 1
                && DcbProtocol.methodIndex(0x0805) == 44
                && DcbProtocol.methodIndex(0x0806) == 45, "B-CAN 시트 메서드 형식과 비트 22/44/45");
        // HELLO: 8바이트 머리 + u64 abi_ok_mask + u64 service_caps = 24바이트. 32 이상 비트가 잘리지 않는다.
        long abi = (1L << 45) | (1L << 44) | (1L << 32) | (1L << 31) | 1L, services = (1L << 40) | 0xffL;
        byte[] hello = DcbProtocol.hello(abi, services);
        ByteBuffer h = ByteBuffer.wrap(hello).order(ByteOrder.LITTLE_ENDIAN);
        require(hello.length == 24 && hello[0] == 'D' && hello[3] == '1' && hello[4] == 2
                && hello[5] == DcbProtocol.HELLO && h.getShort(6) == 16
                && h.getLong(8) == abi && h.getLong(16) == services, "HELLO 24바이트·u64 마스크 보존");
        require(new MockOem().abi == 0L, "호스트에는 OEM AIDL이 없어 abi 마스크가 0");
        String vr = DipoOem.INTERFACES[8];
        try {
            DipoOem.INTERFACES[8] = MockVr.class.getName();
            DipoOem bound = new DipoOem(null);
            require(bound.abi == ((1L << 42) | (1L << 43) | (1L << 44))
                    && bound.codes[42] == 61 && bound.codes[43] == 62 && bound.codes[44] == 63,
                    "DipoOem abi는 u64: VR 시트 메서드 비트 42..44 보존");
            byte[] sent = DcbProtocol.hello(bound.abi, 0);
            require(ByteBuffer.wrap(sent).order(ByteOrder.LITTLE_ENDIAN).getLong(8) == bound.abi, "HELLO가 abi 상위 비트 운반");
        } finally {
            DipoOem.INTERFACES[8] = vr;
        }
        // B-CAN 앞좌석 VR 단수, 4좌석 요청, 8인자 프로필 명령은 0x0309..0x030c와 같은 좌석 op 비트를 요구한다.
        for (int seat = 0; seat < 2; seat++) {
            require(DipoOem.ops(0x0803 + seat, new int[] {2}) == DipoOem.ops(0x0309 + seat, new int[] {2})
                    && DipoOem.ops(0x0803 + seat, new int[] {2}) != 0, "VR 좌석 명령 op " + seat);
        }
        long all = 0;
        for (int seat = 0; seat < 4; seat++) {
            int[] args = {-1, -1, -1, -1};
            args[seat] = 1;
            long one = DipoOem.ops(0x020a, args);
            require(one == DipoOem.ops(0x0309 + seat, new int[] {1}), "4좌석 요청의 좌석 " + seat);
            int[] prof = {3, 3, 3, 15, 15, 15, 15, 3};
            prof[3 + seat] = 7;
            require(DipoOem.ops(0x020b, prof) == one, "8인자 프로필 요청의 좌석 " + seat);
            all |= one;
        }
        require(DipoOem.ops(0x020a, new int[] {-1, -1, -1, -1}) == 0, "바꾸지 않는 4좌석 요청은 op 0(AA 거부)");
        require(DipoOem.ops(0x020a, new int[] {0, 1, 2, 3}) == all, "4좌석 요청은 바꾸는 좌석 op의 합집합");
        require(DipoOem.ops(0x020a, new int[] {3, -1, -1, 0}) == (DipoOem.ops(0x0309, new int[] {3})
                | DipoOem.ops(0x030c, new int[] {0})), "일부 좌석만 바꾸는 요청");
        require(DipoOem.ops(0x020b, new int[] {3, 3, 3, 15, 15, 15, 15, 3}) == 0, "0xF 전체 유지 프로필 요청은 op 0(AA 거부)");
        require(DipoOem.ops(0x020b, new int[] {3, 3, 3, -1, -1, -1, -1, 3}) == 0, "-1 전체 유지 프로필 요청은 op 0(AA 거부)");
        require(DipoOem.ops(0x020b, new int[] {3, 3, 3, 6, 7, 8, 2, 3}) == all, "8인자 프로필 4좌석 합집합");
        require(DipoOem.ops(0x020b, new int[] {3, 3, 3, 15, 7, 15, 2, 3}) == (DipoOem.ops(0x030a, new int[] {7})
                | DipoOem.ops(0x030c, new int[] {2})), "8인자 프로필 일부 좌석 요청");
        require(CarApi.code(MockV039.class.getName(), "getTemperatureUnit", "()I") == 73
                && CarApi.code(MockV040.class.getName(), "getTemperatureUnit", "()I") == 75
                && CarApi.code(MockV040.class.getName(), "getTemperatureUnit", "()Z") < 0, "동적 시그니처 확인");
        long mask = 0;
        for (DcbProtocol.Method m : DcbProtocol.METHODS) {
            byte[] wire = request(DcbProtocol.AA, m.id, new int[m.argc]);
            require(DcbProtocol.call(wire, wire.length).index == DcbProtocol.methodIndex(m.id), "46개 CALL 복원");
            for (int offset : new int[] {0, 4, 5, 6, 12, 13, 15, 16, 17}) {
                byte[] invalid = wire.clone();
                invalid[offset] = (byte)0xff;
                require(DcbProtocol.call(invalid, wire.length) == null, "무효 CALL 차단");
            }
            require(DcbProtocol.call(wire, wire.length - 1) == null, "절단된 CALL 차단");
            if (m.write()) {
                for (int selector = 0; selector < 40; selector++) {
                    int[] args = new int[m.argc];
                    args[0] = selector;
                    mask |= DipoOem.ops(m.id, args);
                }
            }
        }
        require(mask == AaClimateMap.MOVING_OPS, "op 1..32 전부 대응");
    }

    // SDK의 Parcel/Binder는 JVM에서 Stub!을 던진다. 별도 JVM에서 두 프레임워크 타입만
    // 메모리 대역으로 바꾸고 실제 Callback.onTransact의 코드 분기와 응답 순서를 확인한다.
    static void parcelFixture() throws Exception {
        Path root = Files.createTempDirectory("danpung-parcel-");
        Path binder = root.resolve("Binder.java"), parcel = root.resolve("Parcel.java");
        try {
            Files.write(binder, ("package android.os; public abstract class Binder implements IBinder {"
                    + "protected boolean onTransact(int code,Parcel data,Parcel reply,int flags){return false;}}")
                    .getBytes("UTF-8"));
            Files.write(parcel, ("package android.os; public final class Parcel {"
                    + "java.util.List<Object> words=new java.util.ArrayList<Object>(); int cursor;"
                    + "public static Parcel obtain(){return new Parcel();} public void recycle(){}"
                    + "public void setDataPosition(int n){if(n!=0)throw new AssertionError();cursor=0;}"
                    + "public int dataAvail(){return (words.size()-cursor)*4;}"
                    + "public void writeInterfaceToken(String s){words.add(s);}"
                    + "public void enforceInterface(String s){if(!s.equals(words.get(cursor++)))throw new SecurityException();}"
                    + "public void writeInt(int i){words.add(i);} public int readInt(){return (Integer)words.get(cursor++);}"
                    + "public void writeNoException(){writeInt(0);} public void readException(){if(readInt()!=0)throw new AssertionError();}"
                    + "public void writeByteArray(byte[] b){words.add(b);} public byte[] createByteArray(){return (byte[])words.get(cursor++);}"
                    + "public void writeStrongBinder(IBinder b){words.add(b);} public IBinder readStrongBinder(){return (IBinder)words.get(cursor++);}}")
                    .getBytes("UTF-8"));
            String cp = System.getProperty("java.class.path");
            int javac = javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, null,
                    "-encoding", "UTF-8", "-classpath", cp, "-d", root.toString(), binder.toString(), parcel.toString());
            require(javac == 0, "Binder/Parcel 대역 컴파일");
            String java = new File(System.getProperty("java.home"), "bin/java").getPath();
            Process child = new ProcessBuilder(java, "-cp", root + File.pathSeparator + cp,
                    DipoBinderPortTest.class.getName(), "callback").inheritIO().start();
            require(child.waitFor() == 0, "실제 onTransact 역직렬화 및 응답");
        } finally {
            Files.deleteIfExists(root.resolve("android/os/Binder.class"));
            Files.deleteIfExists(root.resolve("android/os/Parcel.class"));
            Files.deleteIfExists(root.resolve("android/os"));
            Files.deleteIfExists(root.resolve("android"));
            Files.deleteIfExists(parcel);
            Files.deleteIfExists(binder);
            Files.deleteIfExists(root);
        }
    }

    static void callback() {
        DipoListeners.Slot slot = new DipoListeners.Slot(2);
        Peer peer = new Peer();
        DipoListeners.Callback callback = new DipoListeners.Callback(slot, peer.binder);
        for (int code : new int[] {0x25, 0x27}) {
            for (int n : new int[] {0, 1, 32, 1024, DipoListeners.MAX_OUT_BYTES}) {
                Parcel data = Parcel.obtain(), reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(CarApi.BCM_LISTENER);
                    data.writeInt(n);
                    data.setDataPosition(0);
                    require(callback.onTransact(code, data, reply, 0), "동기 Binder 응답");
                    reply.setDataPosition(0);
                    reply.readException();
                    require(reply.createByteArray().length == n && reply.dataAvail() == 0, "Proxy가 읽는 out 배열");
                    for (byte[] e : slot.snapshot()) require(e == null, "out 배열의 DCB1 이벤트 0건");
                } finally { data.recycle(); reply.recycle(); }
            }
        }
        // 실제 Slot.unregister() wire Parcel 검증: interface token + callback + token (2 StrongBinder 인자)
        for (int service = 1; service <= 2; service++) {
            final int expectedCode = service == 1 ? 101 : 202;
            final String expectedIface = DipoOem.INTERFACES[service];
            final int[] calls = {0};
            final Peer cbPeer = new Peer(), tokPeer = new Peer();
            IBinder remote = (IBinder)Proxy.newProxyInstance(IBinder.class.getClassLoader(),
                    new Class<?>[] {IBinder.class}, new InvocationHandler() {
                        @Override public Object invoke(Object o, Method m, Object[] a) {
                            if ("isBinderAlive".equals(m.getName())) return Boolean.TRUE;
                            if ("transact".equals(m.getName())) {
                                calls[0]++;
                                require(((Integer)a[0]).intValue() == expectedCode, "unregister tx code");
                                Parcel d = (Parcel)a[1], r = (Parcel)a[2];
                                d.setDataPosition(0);
                                d.enforceInterface(expectedIface);
                                require(d.readStrongBinder() == cbPeer.binder, "unregister arg0 callback");
                                require(d.readStrongBinder() == tokPeer.binder, "unregister arg1 token");
                                require(d.dataAvail() == 0, "unregister 정확히 2인자");
                                r.writeNoException();
                                return Boolean.TRUE;
                            }
                            throw new AssertionError(m.getName());
                        }
                    });
            DipoListeners.Slot uSlot = new DipoListeners.Slot(service);
            try {
                java.lang.reflect.Field f = DipoListeners.Slot.class.getDeclaredField("unregisterCode");
                f.setAccessible(true);
                f.setInt(uSlot, expectedCode);
                DipoListeners.Slot.Registration reg = new DipoListeners.Slot.Registration();
                reg.callback = cbPeer.binder;
                reg.token = tokPeer.binder;
                uSlot.unregister(remote, reg);
            } catch (Exception e) {
                throw new AssertionError(e);
            }
            require(calls[0] == 1, "unregister transact 1회");
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 1 && "callback".equals(args[0])) { callback(); return; }
        wire();
        gate();
        listeners();
        reconnect();
        revocation();
        cpOffFiveCharacteristics();
        parcelFixture();
        System.out.println("DCB1 46 methods, 24-byte HELLO, role gates, 10 fresh reads, listener lifecycle/unregister, self-detaching revocation, CP OFF 5-char, synchronous out arrays passed");
    }
}
