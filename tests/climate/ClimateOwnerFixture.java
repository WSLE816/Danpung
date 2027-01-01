// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.cpc;

import kr.danpung.test.RuntimeFixture;

import java.io.*;
import java.util.*;

/**
 * SDK의 Stub! 생성자만 대체하고 각 부팅 모드를 별도 JVM에서 실제 attach 경로로 실행한다.
 * 공조 레일은 D-네이티브 단일 경로다. 킬스위치·충돌 퓨즈·DSO 미결속은 "off"(순정 CarPlay)이고 대체 Java 엔진은 없다.
 */
public final class ClimateOwnerFixture {
    public static class FakeBinder implements android.os.IBinder {
        volatile boolean alive = true;
        @Override public String getInterfaceDescriptor() { return "com.hkmc.datc.IDATCService"; }
        @Override public boolean pingBinder() { return alive; }
        @Override public boolean isBinderAlive() { return alive; }
        @Override public android.os.IInterface queryLocalInterface(String d) { return null; }
        @Override public void dump(FileDescriptor fd, String[] args) {}
        @Override public void dumpAsync(FileDescriptor fd, String[] args) {}
        @Override public boolean transact(int code, android.os.Parcel data, android.os.Parcel reply, int flags) { return alive; }
        @Override public void linkToDeath(DeathRecipient recipient, int flags) {}
        @Override public boolean unlinkToDeath(DeathRecipient recipient, int flags) { return true; }
    }

    public static void main(String[] args) throws Exception {
        // CarPlay climate (S1/S2) needs libCarPlayCore bound; this JVM stands in for a bound rail.
        if (!"1".equals(System.getenv("DANPUNG_CP33_LEGACY_CLIMATE"))) {
            DanpungClimate.projectionWidthPx = 1920;
            DanpungClimate.carplayOverride = 1;
        }
        if (args.length == 2 && args[0].equals("--only")) run(args[1]);
        else if (args.length == 1) {
            System.load(System.getProperty("test.dcarplay"));
            // Force the same GPM path as the installed bridge, including its
            // native deadline calculation before the DCL1 exchange.
            System.load(System.getProperty("test.daa"));
            if (!"1".equals(System.getenv("DANPUNG_CP33_LEGACY_CLIMATE")))
                require(kr.danpung.usbexisting.WirelessPolicy.available(), "native viewport policy");
            exercise(args[0]);
        }
        else run();
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static void source(File root, String path, String body) throws Exception {
        File dst = new File(root, path);
        dst.getParentFile().mkdirs();
        java.nio.file.Files.write(dst.toPath(), body.getBytes("UTF-8"));
    }

    static void run() throws Exception {
        run(null);
    }

    private static java.nio.channels.FileLock lockPorts(RandomAccessFile file) throws IOException {
        // Linux scopes 7130/7131 to the network namespace. Range locks share one
        // lock file; older workers and platforms without nsfs lock the whole file.
        long namespace;
        try {
            namespace = (Long) java.nio.file.Files.getAttribute(
                    java.nio.file.Paths.get("/proc/self/ns/net"), "unix:ino");
        } catch (IOException | UnsupportedOperationException | IllegalArgumentException e) {
            return file.getChannel().lock();
        }
        if (namespace <= 0 || namespace == Long.MAX_VALUE) return file.getChannel().lock();
        return file.getChannel().lock(namespace, 1, false);
    }

    /** only가 null이면 모든 부팅 모드를, 아니면 그 모드 하나만 별도 JVM에서 실행한다(cp36 선택 실행). */
    static void run(String only) throws Exception {
        File root = java.nio.file.Files.createTempDirectory("danpung-climate-owner-").toFile();
        File lock = new File(System.getProperty("java.io.tmpdir"), "danpung-climate-owner-ports.lock");
        // 7130/7131은 제품 고정 포트다. 여러 엔진의 JVM 하니스가 동시에 시작할 수 있다.
        try (RandomAccessFile file = new RandomAccessFile(lock, "rw");
             java.nio.channels.FileLock ports = lockPorts(file)) {
            runOwners(root, only);
        } finally {
            try (java.util.stream.Stream<java.nio.file.Path> paths = java.nio.file.Files.walk(root.toPath())) {
                for (java.nio.file.Path p : paths.sorted(Comparator.reverseOrder()).toArray(java.nio.file.Path[]::new))
                    java.nio.file.Files.deleteIfExists(p);
            }
        }
    }

    private static void runOwners(File root, String only) throws Exception {
        // 생성 횟수와 로컬 서버 주소를 기록하고, accept는 Android처럼 연결을 기다린다. 제거된 레거시 소켓
        // (kr.danpung.climate.v1)이 다시 열리면 시스템 속성으로 드러난다.
        source(root, "android/os/Binder.java", "package android.os; "
                + "public class Binder extends kr.danpung.cpc.ClimateOwnerFixture.FakeBinder {"
                + "public Binder(){System.setProperty(getClass().getName(),\"created\");}"
                + "protected boolean onTransact(int c,Parcel d,Parcel r,int f){return false;} }");
        source(root, "android/net/LocalServerSocket.java", "package android.net; "
                + "public class LocalServerSocket {public LocalServerSocket(String s){System.setProperty(s,\"bound\");}"
                + "public synchronized LocalSocket accept() throws java.io.IOException {"
                + "try{wait();}catch(InterruptedException e){}throw new java.io.IOException();}"
                + "public void close(){} public java.io.FileDescriptor getFileDescriptor(){return null;} }");
        String cp = System.getProperty("java.class.path");
        List<String> compile = new ArrayList<String>(Arrays.asList("-encoding", "UTF-8", "-classpath", cp, "-d",
                root.getAbsolutePath(), new File(root, "android/os/Binder.java").getPath(),
                new File(root, "android/net/LocalServerSocket.java").getPath()));
        int status = javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, null, compile.toArray(new String[0]));
        require(status == 0, "host Binder/LocalServerSocket");
        // 기설치된 호스트 Process.myPid 대역이 SDK의 예외 스텁보다 먼저 보이도록 한다.
        List<String> entries = new ArrayList<String>();
        entries.add(root.getAbsolutePath());
        String[] paths = cp.split(java.util.regex.Pattern.quote(File.pathSeparator));
        for (String path : paths) if (new File(path).isDirectory()) entries.add(new File(path).getAbsolutePath());
        for (String path : paths) if (!new File(path).isDirectory()) entries.add(new File(path).getAbsolutePath());
        String childCp = String.join(File.pathSeparator, entries);
        // 기본 실행(cp33·check.py)은 네 모드만 돈다. cp36 모드(데몬 부재·재연결)는 --only로만 고른다.
        String[] modes = only == null ? new String[] { "dcore", "off", "revoke-crash", "revoke-flag" }
                : new String[] { only };
        for (String mode : modes) {
            File dir = new File(root, mode);
            require(dir.mkdir(), "isolated process data");
            Process p = new ProcessBuilder(new File(System.getProperty("java.home"), "bin/java").getPath(),
                    "-Dtest.dcarplay=" + System.getProperty("test.dcarplay"),
                    "-Dtest.daa=" + System.getProperty("test.daa"), "-Xcheck:jni",
                    "-cp", childCp, ClimateOwnerFixture.class.getName(), mode)
                    .directory(dir).inheritIO().start();
            if (!p.waitFor(20, java.util.concurrent.TimeUnit.SECONDS)) {
                p.destroyForcibly();
                throw new AssertionError("climate owner timeout " + mode);
            }
            require(p.exitValue() == 0, "climate owner " + mode);
        }
    }

    /** 레일은 프로세스 단방향 래치다. 같은 JVM에서 판정을 반복하는 표 시험만 처음 상태로 되돌린다. */
    static void resetRail() {
        DanpungClimate.rail = null;
        android.os.SystemProperties.set("sys.danpung.d.climate", "");
    }

    private static String railProp() {
        return android.os.SystemProperties.get("sys.danpung.d.climate", "");
    }

    private static void verifyDCarPlayBridgeDisabled(File dir) throws Exception {
        File sub = new File(dir, "dcp-check");
        File ctrl = new File(sub, "control");
        File proc = new File(sub, "proc");
        require(ctrl.mkdirs(), "dcp ctrl");
        source(proc, "sys/kernel/random/boot_id", "current\n");
        Class<?> bridge = Class.forName("kr.danpung.dnative.DCarPlayBridge");
        Class<?> platClass = Class.forName("kr.danpung.dnative.DCarPlayBridge$Platform");
        java.lang.reflect.Constructor<?> ctor = platClass.getDeclaredConstructor();
        ctor.setAccessible(true);
        Object plat = ctor.newInstance();
        java.lang.reflect.Field fCtrl = platClass.getSuperclass().getDeclaredField("control");
        java.lang.reflect.Field fProc = platClass.getSuperclass().getDeclaredField("proc");
        fCtrl.setAccessible(true);
        fProc.setAccessible(true);
        fCtrl.set(plat, ctrl);
        fProc.set(plat, proc);
        java.lang.reflect.Method disabled = bridge.getDeclaredMethod("disabled");
        disabled.setAccessible(true);
        // appDirectory() 이전(boot == null) 상태에서 5개 플래그 + dcrash.climate + dcrash.carplay 검사
        RuntimeFixture.bridge(bridge, plat);
        require(!((Boolean)disabled.invoke(null)).booleanValue(), "DCarPlayBridge clean");
        for (String name : new String[]{"D.off","D.off.safemode","DCore.off","DClimate.off","DCarPlay.off"}) {
            File f = new File(ctrl, name);
            require(f.createNewFile(), "dcp " + name);
            require(((Boolean)disabled.invoke(null)).booleanValue(), "DCarPlayBridge " + name);
            require(f.delete(), "dcp del " + name);
        }
        for (String fuseName : new String[]{"dcrash.climate", "dcrash.carplay"}) {
            for (String rec : new String[]{"current 2", "current 3", "current -1", "current", "current 0 extra", "current 0\ncurrent 2"}) {
                source(ctrl, fuseName, rec + "\n");
                require(((Boolean)disabled.invoke(null)).booleanValue(), "DCarPlayBridge " + fuseName + " " + rec);
            }
            for (String rec : new String[]{"current 0", "current 1", "current\t1", "old 2"}) {
                source(ctrl, fuseName, rec + "\n");
                require(!((Boolean)disabled.invoke(null)).booleanValue(), "DCarPlayBridge allow " + fuseName + " " + rec);
            }
            require(new File(ctrl, fuseName).delete(), "dcp del " + fuseName);
            File nonRegular = new File(ctrl, fuseName);
            require(nonRegular.mkdir(), "dcp dir " + fuseName);
            require(((Boolean)disabled.invoke(null)).booleanValue(), "DCarPlayBridge non-regular fail-closed " + fuseName);
            require(nonRegular.delete(), "dcp rmdir " + fuseName);
        }
    }

    /**
     * 킬스위치·충돌 퓨즈·DSO 미결속은 모두 공조 레일 "off"(fail-closed)다. 판정 자체는 순수 함수이고,
     * DiPO의 selectRail은 단방향 래치만 유지한다(sys.danpung.d.climate는 DCore 단일 소유).
     */
    private static void flags(File dir, File boot) throws Exception {
        int savedOverride = DanpungClimate.climateOverride;
        try {
            DanpungClimate.climateOverride = 1;
            require(ClimateAuthority.enabled(dir, boot), "clean control directory");
            for (String name : new String[]{"D.off","D.off.safemode","DCore.off","DClimate.off","DCarPlay.off"}) {
                File f = new File(dir, name);
                require(f.createNewFile(), name);
                require(!ClimateAuthority.enabled(dir, boot), name);
                resetRail();
                require(ClimateAuthority.OFF.equals(DanpungClimate.selectRail(dir, boot)) && DanpungClimate.railOff()
                        && noLegacy(), name + " rail off");
                require(f.delete(), "remove " + name);
            }
            for (String fuseName : new String[]{"dcrash.climate", "dcrash.carplay"}) {
                for (String record : new String[]{"current 2", "current 3", "current -1", "current", "current 0 extra", "current 0\ncurrent 2", "current 1", "current 0", "old 2"}) {
                    source(dir, fuseName, record + "\n");
                    boolean allowed = record.equals("current 1") || record.equals("current 0") || record.equals("old 2");
                    require(ClimateAuthority.enabled(dir, boot) == allowed, fuseName + " " + record);
                    resetRail();
                    String rail = DanpungClimate.selectRail(dir, boot);
                    require(rail.equals(allowed ? ClimateAuthority.DCORE : ClimateAuthority.OFF) && noLegacy(),
                            fuseName + " rail " + record);
                }
                require(new File(dir, fuseName).delete(), "remove " + fuseName);
                File nonRegular = new File(dir, fuseName);
                require(nonRegular.mkdir(), "mkdir " + fuseName);
                require(!ClimateAuthority.enabled(dir, boot), "non-regular " + fuseName);
                require(nonRegular.delete(), "rmdir " + fuseName);
            }
            require(!ClimateAuthority.enabled(null, boot) && !ClimateAuthority.enabled(dir, null), "missing paths fail closed");
            DanpungClimate.climateOverride = 0;
            resetRail();
            require(ClimateAuthority.OFF.equals(DanpungClimate.selectRail(dir, boot)) && DanpungClimate.railOff(),
                    "DSO unbound: rail off, never legacy");
            DanpungClimate.climateOverride = 1;
            require(ClimateAuthority.OFF.equals(DanpungClimate.selectRail(dir, boot)), "one-way: a later bind keeps off");
            resetRail();
            require(ClimateAuthority.DCORE.equals(DanpungClimate.selectRail(dir, boot)) && DanpungClimate.dcoreRail(),
                    "bound DSO, no switch: dcore");
        } finally {
            DanpungClimate.climateOverride = savedOverride;
            resetRail();
        }
        verifyDCarPlayBridgeDisabled(dir);
    }

    /** 0.9.7-r2 DCC4 기준 차량(22.5 C, 송풍 3, 앞좌석 열선 0, 통풍 0) 응답 워드. 공조 판독은 DCore가 소유한다. */
    static final int[] BASE = {0, 45, 3, 0, 0, -1, -1, 1, 47, 0, 0, 0, 0, 1, 0, 0, 0, 0xfe000, 0, -1, -1, -1,
            AaClimateMap.AMBIENT_UNKNOWN, 0x3311, -1, 0};

    /** status 3 DCC4 응답: 차량 값·조작 비트 없음, 외기 미상, 좌석 사양 0. */
    static int[] unknown(int why) {
        int[] s = new int[AaClimateMap.REPLY_WORDS];
        Arrays.fill(s, -1);
        s[0] = 3;
        s[AaClimateMap.WHY] = why;
        s[7] = 0;
        s[AaClimateMap.OPERABLE] = 0;
        s[AaClimateMap.AMBIENT_HALF_C] = AaClimateMap.AMBIENT_UNKNOWN;
        s[AaClimateMap.SEAT_CAPS] = 0;
        s[AaClimateMap.STEER_MAX] = 0;
        return s;
    }

    private static final class Wire extends DCoreClimateClient.Wire {
        final java.util.concurrent.LinkedBlockingQueue<byte[]> frames = new java.util.concurrent.LinkedBlockingQueue<byte[]>();
        final java.util.concurrent.atomic.AtomicInteger opens = new java.util.concurrent.atomic.AtomicInteger();
        volatile boolean allow;
        volatile boolean unreadyHello;
        volatile boolean hello, subscribed, requested, earlyRead, pong;
        final java.util.concurrent.atomic.AtomicInteger reads = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.atomic.AtomicInteger tries = new java.util.concurrent.atomic.AtomicInteger();
        int open() {
            tries.incrementAndGet();
            return allow ? opens.incrementAndGet() : -1;
        }
        int send(int fd, byte[] f, int timeout) {
            require(f[4] == 2 && timeout > 0 && timeout <= 600, "DCL1 send/deadline");
            if (f[5] == 1) {
                require(f.length == 21 && f[8] == 2 && f[9] == 2, "HELLO CP ABI 2");
                hello = true;
                frames.add(unreadyHello ? unreadySnapshot(2, fd) : snapshot(2, fd, 321 | (5 << 22)));
            }
            if (f[5] == 0x20) subscribed = true;
            if (f[5] == 0x10) {
                requested = true;
                if (f[12] == 0) reads.incrementAndGet();
                if (earlyRead) {
                    earlyRead = false;
                    byte[] template = snapshot(2, 0, 0);
                    java.nio.ByteBuffer rep = java.nio.ByteBuffer.allocate(template.length - 4)
                            .order(java.nio.ByteOrder.LITTLE_ENDIAN);
                    rep.put(new byte[]{'D','C','L','1',2,0x11}).putShort((short)(rep.capacity()-8));
                    rep.put(f, 8, 4).putInt(0).put(template, 20, template.length - 20);
                    frames.add(rep.array());
                    frames.add(new byte[]{'D','C','L','1',2,0x30,4,0,1,0,0,0});
                }
            }
            if (f[5] == 0x31) pong = true;
            return f.length;
        }
        int recv(int fd, byte[] out, int timeout) {
            try {
                byte[] message = frames.poll(timeout, java.util.concurrent.TimeUnit.MILLISECONDS);
                if (message == null) return 0;
                if (message.length == 0) return -1;
                System.arraycopy(message, 0, out, 0, message.length);
                return message.length;
            } catch (InterruptedException end) { return -1; }
        }
        void close(int fd) {}
        static byte[] snapshot(int op, int seq, long caps) {
            java.nio.ByteBuffer f = java.nio.ByteBuffer.allocate(20 + 4 * AaClimateMap.REPLY_WORDS)
                    .order(java.nio.ByteOrder.LITTLE_ENDIAN);
            f.put(new byte[]{'D','C','L','1',2,(byte)op}).putShort((short)(f.capacity()-8));
            f.putInt(seq).putLong(caps);
            for (int word : BASE) f.putInt(word);
            return f.array();
        }
        static byte[] unreadySnapshot(int op, int seq) {
            java.nio.ByteBuffer f = java.nio.ByteBuffer.allocate(20 + 4 * AaClimateMap.REPLY_WORDS)
                    .order(java.nio.ByteOrder.LITTLE_ENDIAN);
            f.put(new byte[]{'D','C','L','1',2,(byte)op}).putShort((short)(f.capacity()-8));
            f.putInt(seq).putLong(0L);
            for (int word : unknown(AaClimateMap.WHY_CAR)) f.putInt(word);
            return f.array();
        }
    }

    private static final class GpmHarness {
        final Object platform;
        final java.lang.reflect.Field checksField;
        GpmHarness(File dir) throws Exception {
            File root = new File(dir, "gpm");
            File ctrl = new File(root, "control");
            File files = new File(root, "data/com.google.android.projection.sink/files");
            File proc = new File(root, "proc");
            require(ctrl.mkdirs() && files.mkdirs(), "gpm dirs");
            source(proc, "self/cmdline", "com.google.android.projection.sink\0");
            source(proc, "sys/kernel/random/boot_id", "current\n");
            source(proc, "uptime", "2.500 10.000\n");
            // 호스트 DAaBridge에 메모리 대역 Platform 주입 (VFS 접근 0회 및 sys.danpung.d.climate=off 즉시 차단 검증)
            Class<?> bridge = Class.forName("kr.danpung.dnative.DAaBridge");
            Class<?> platClass = Class.forName("kr.danpung.dnative.DAaBridge$Platform");
            // 서브클래스를 직접 컴파일하지 않고 HostDAaTest와 동일 패키지가 아니므로 리플렉션으로 필드 구성 불가 시
            // onAutoReceiverLoaded + active/bound/loaded/boot 상태를 직접 초기화한다.
            java.lang.reflect.Constructor<?> ctor = platClass.getDeclaredConstructor();
            ctor.setAccessible(true);
            platform = ctor.newInstance();
            for (Object[] kv : new Object[][] { {"control", ctrl}, {"files", files}, {"proc", proc} }) {
                java.lang.reflect.Field f = platClass.getSuperclass().getDeclaredField((String)kv[0]);
                f.setAccessible(true);
                f.set(platform, kv[1]);
            }
            RuntimeFixture.bridge(bridge, platform);
            setField(bridge, "receiverLoaded", Boolean.TRUE);
            setField(bridge, "loaded", Boolean.TRUE);
            setField(bridge, "bound", Boolean.TRUE);
            setField(bridge, "checked", Boolean.TRUE);
            setField(bridge, "active", Boolean.TRUE);
            setField(bridge, "climateOff", Boolean.FALSE);
            setField(bridge, "boot", "current");
            setField(bridge, "lastCheck", Long.valueOf(System.nanoTime() / 1000000L));
            checksField = null;
        }
        private static void setField(Class<?> cls, String name, Object value) throws Exception {
            java.lang.reflect.Field f = cls.getDeclaredField(name);
            f.setAccessible(true);
            f.set(null, value);
        }
        int[] tryExchange() throws Exception {
            Class<?> bridge = Class.forName("kr.danpung.dnative.DAaBridge");
            return (int[])bridge.getMethod("tryClimateExchange", Integer.TYPE, Integer.TYPE, Integer.TYPE)
                    .invoke(null, Integer.valueOf(0), Integer.valueOf(-1), Integer.valueOf(350));
        }
    }

    private static void await(java.util.concurrent.Callable<Boolean> check, String name) throws Exception {
        await(check, name, 5000L);
    }

    private static void await(java.util.concurrent.Callable<Boolean> check, String name, long ms) throws Exception {
        long until = System.nanoTime() + ms * 1000000L;
        while (!check.call() && System.nanoTime() < until) Thread.sleep(10);
        require(check.call(), name);
    }

    private static boolean content(File file, String expected) throws IOException {
        return file.isFile() && new String(java.nio.file.Files.readAllBytes(file.toPath()), "US-ASCII").equals(expected);
    }

    private static void climateRequested(File flag) throws IOException {
        android.os.SystemProperties.VALUES.put("persist.danpung.aa.climate", "1");
        android.os.SystemProperties.VALUES.put(DanpungClimate.PROP_ON, "1");
        require(flag.isFile() || flag.createNewFile(), "climate flag");
    }

    /** attach가 만든 실제 DCL1 작업자를 멈추고 같은 레일 상태에서 계측 가능한 작업자로 바꾼다. */
    private static DCoreClimateClient replaceClient(Wire wire) throws Exception {
        DCoreClimateClient original = DanpungClimate.dcore;
        require(original != null, "dcore worker after attach");
        original.shutdown();
        original.join(2000);
        DCoreClimateClient peer = new DCoreClimateClient(DanpungClimate.state, wire);
        synchronized (DanpungClimate.class) {
            DanpungClimate.dcore = peer;
            peer.lanes = DanpungClimate.lanes;
        }
        return peer;
    }

    private static boolean noLegacy() {
        // 0.9.7-r3: LocalSocket 서버와 Java 공조 엔진이 없다. 레일 속성은 dcore/off만 쓴다.
        return System.getProperty("kr.danpung.climate.v1") == null
                && !"legacy".equals(android.os.SystemProperties.get("sys.danpung.d.climate", ""));
    }

    /** CP36 ①: 연결된 세션이 끊겨도 강등 없이 재시도하고, 데몬이 돌아오면 같은 작업자로 다시 연결한다. */
    private static void exerciseReconnect(File dir, File boot) throws Exception {
        DanpungClimate.climateOverride = 1;
        android.content.Context context = new android.content.Context();
        DanpungClimate.projectionWidthPx = 1920;
        DanpungClimate.attach(context, dir, boot);
        require(DanpungClimate.dcoreRail(), "reconnect: dcore rail");
        Wire wire = new Wire();
        wire.allow = true;
        DCoreClimateClient peer = replaceClient(wire);
        peer.start();
        try {
            await(() -> wire.hello && wire.subscribed, "reconnect: subscribed");
            wire.allow = false;
            final int before = wire.tries.get();
            wire.frames.add(new byte[0]);
            long started = System.nanoTime();
            // 이전 레거시 강등 유예(연결 이력 있음 30 s, 없음 5 s·6회)를 넘는 재시도에도 레일은 dcore로 남는다.
            await(() -> wire.tries.get() >= before + 6, "reconnect: retries after a lost session", 12000L);
            while (System.nanoTime() - started < 5500000000L) Thread.sleep(25);
            String observed = "owner=" + DanpungClimate.rail + " opens=" + wire.opens.get() + " attempts=" + wire.tries.get();
            System.out.println("cp36 production reconnect " + observed);
            require(DanpungClimate.dcoreRail() && peer.isAlive()
                    && DanpungClimate.dcore == peer && wire.opens.get() == 1 && noLegacy(), observed);
            wire.allow = true;
            await(() -> wire.opens.get() > 1, "reconnect: daemon back, same worker reconnects");
            require(DanpungClimate.dcore == peer && DanpungClimate.dcoreRail(), "reconnect: no rail change");
        } finally {
            peer.shutdown();
            peer.join(2000);
            DanpungClimate.detach();
        }
    }

    /**
     * CP36 ②: dp-climate에 끝내 닿지 못해도 강등하지 않는다. 레일은 dcore, 작업자는 재시도하고 준비 표식·caps는
     * 없다(순정 CarPlay). 데몬이 나타나면 같은 작업자가 표식을 게시한다.
     */
    private static void exerciseUnreachable(File dir, File boot) throws Exception {
        DanpungClimate.climateOverride = 1;
        android.content.Context context = new android.content.Context();
        File flag = new File(dir, "enabled"), ready = new File(dir, DanpungClimate.READY);
        File caps = new File(dir, CpClimateCatalog.CAPS);
        climateRequested(flag);
        DanpungClimate.projectionWidthPx = 1920;
        DanpungClimate.attach(context, dir, boot);
        require(DanpungClimate.dcoreRail(), "unreachable: dcore rail");
        Wire wire = new Wire();
        DCoreClimateClient peer = replaceClient(wire);
        peer.start();
        try {
            DanpungClimate.evaluate("unreachable-setup", flag, flag);
            await(() -> DanpungClimate.allListening(DanpungClimate.lanes) && DanpungClimate.up, "unreachable: lanes");
            long started = System.nanoTime();
            await(() -> wire.tries.get() >= 7, "unreachable: retries", 12000L);
            while (System.nanoTime() - started < 5500000000L) Thread.sleep(25);
            String observed = "owner=" + DanpungClimate.rail + " opens=" + wire.opens.get() + " attempts=" + wire.tries.get()
                    + " ready=" + ready.exists() + " caps=" + caps.exists();
            System.out.println("cp36 production unreachable " + observed);
            require(DanpungClimate.dcoreRail() && peer.isAlive()
                    && DanpungClimate.dcore == peer
                    && wire.opens.get() == 0 && !ready.exists() && !caps.exists() && noLegacy(), observed);
            require(peer.capabilities() == -1 && DanpungClimate.readyCapsMask() == -1, "unreachable: no caps, no DCP2 mask");
            wire.allow = true;
            String pid = Integer.toString(android.os.Process.myPid());
            await(() -> content(ready, pid + "\n") && content(caps, "1 " + pid + " 321 5\n"),
                    "unreachable: late daemon publishes ready/caps from the same worker");
            require(DanpungClimate.dcore == peer && DanpungClimate.dcoreRail(), "unreachable: no rail change");
        } finally {
            peer.shutdown();
            peer.join(2000);
            DanpungClimate.detach();
        }
    }

    /** CP36 ③: 데몬 부재 중 서비스 재생성·재attach는 같은 레일·작업자를 유지하고, GPM은 레일을 닫지 않는다. */
    private static void exerciseUnreachableReattach(File dir, File boot) throws Exception {
        DanpungClimate.climateOverride = 1;
        android.content.Context context = new android.content.Context();
        File flag = new File(dir, "enabled"), ready = new File(dir, DanpungClimate.READY);
        climateRequested(flag);
        DanpungClimate.projectionWidthPx = 1920;
        DanpungClimate.attach(context, dir, boot);
        Wire wire = new Wire();
        DCoreClimateClient peer = replaceClient(wire);
        peer.start();
        try {
            DanpungClimate.evaluate("reattach-setup", flag, flag);
            await(() -> wire.tries.get() >= 3, "reattach: retries");
            DanpungClimate.detach();
            DanpungClimate.projectionWidthPx = 1920;
            DanpungClimate.attach(context, dir, boot);
            DanpungClimate.evaluate("reattach", flag, flag);
            await(() -> wire.tries.get() >= 6, "reattach: retries after service recreation");
            require(DanpungClimate.dcoreRail() && DanpungClimate.dcore == peer
                    && peer.isAlive() && !ready.exists() && noLegacy(),
                    "reattach: same rail and worker, no ready marker");
            // GPM은 레일이 열려 있으면 DCL1 시도를 계속한다. 무응답은 null(레일 폐쇄)이 아니라 status 3이다.
            GpmHarness gpm = new GpmHarness(dir);
            require(kr.danpung.dnative.DAaBridge.projection(214,new int[0],null,350,0)==350
                    && kr.danpung.dnative.DAaBridge.projection(214,new int[0],null,601,0)==600,
                    "reattach: native GPM request budgets");
            int[] reply = gpm.tryExchange();
            require(reply != null && reply.length == AaClimateMap.REPLY_WORDS && reply[0] == 3,
                    "reattach: GPM keeps the rail and reports no answer");
        } finally {
            peer.shutdown();
            peer.join(2000);
            DanpungClimate.detach();
        }
    }

    /** CP36 ④: 부팅 직후 데몬 부재 → 늦은 기동 → 세션 단절(표식 철회) → 재연결(표식 재게시). 모두 dcore. */
    private static void exerciseLateDaemon(File dir, File boot) throws Exception {
        DanpungClimate.climateOverride = 1;
        android.os.SystemProperties.VALUES.remove("sys.boot_completed");
        android.content.Context context = new android.content.Context();
        File flag = new File(dir, "enabled"), ready = new File(dir, DanpungClimate.READY);
        File caps = new File(dir, CpClimateCatalog.CAPS);
        climateRequested(flag);
        DanpungClimate.projectionWidthPx = 1920;
        DanpungClimate.attach(context, dir, boot);
        Wire wire = new Wire();
        DCoreClimateClient peer = replaceClient(wire);
        peer.start();
        String pid = Integer.toString(android.os.Process.myPid());
        try {
            DanpungClimate.evaluate("late-setup", flag, flag);
            await(() -> wire.tries.get() >= 3, "late: socket retries before the daemon starts");
            require(!ready.exists() && DanpungClimate.dcoreRail() && peer.isAlive(), "late: no ready before HelloOk");
            android.os.SystemProperties.VALUES.put("sys.boot_completed", "1");
            final int booted = wire.tries.get();
            await(() -> wire.tries.get() >= booted + 2, "late: misses after boot_completed");
            require(DanpungClimate.dcoreRail() && peer.isAlive() && !ready.exists(), "late: boot completion changes nothing");
            wire.allow = true;
            await(() -> wire.hello && wire.subscribed && content(ready, pid + "\n"), "late: daemon answered");
            wire.allow = false;
            wire.frames.add(new byte[0]);
            await(() -> !ready.exists() && !caps.exists(), "late: lost session withdraws ready/caps");
            final int before = wire.tries.get();
            await(() -> wire.tries.get() >= before + 4, "late: reconnect attempts after a lost session");
            require(DanpungClimate.dcoreRail() && peer.isAlive()
                    && DanpungClimate.dcore == peer && noLegacy(), "late: a lost session is not demoted");
            final int opened = wire.opens.get();
            wire.allow = true;
            await(() -> wire.opens.get() > opened && content(ready, pid + "\n"), "late: reconnect republishes ready");
        } finally {
            peer.shutdown();
            peer.join(2000);
            DanpungClimate.detach();
        }
    }

    /**
     * 실행 중 충돌 퓨즈·킬스위치: dcore → off 단방향. 준비 표식을 먼저 철회하고 DiPO의 DCL1 작업자를 멈춘다
     * (DCB1 OEM Binder 포트는 0.9.7-r6부터 독립 DClimateBinder 프로세스가 소유한다). 대체 Java 엔진·LocalSocket은 없다.
     */
    private static void exerciseRevoke(File dir, File boot, boolean useCrashFuse) throws Exception {
        DanpungClimate.climateOverride = 1;
        android.content.Context context = new android.content.Context();
        android.os.SystemProperties.VALUES.put("persist.danpung.cp.theme", "1");
        File flag = new File(dir, "enabled");
        File ready = new File(dir, DanpungClimate.READY);
        File caps = new File(dir, CpClimateCatalog.CAPS);
        climateRequested(flag);

        DanpungClimate.projectionWidthPx = 1920;
        DanpungClimate.attach(context, dir, boot);
        require(DanpungClimate.dcoreRail(), "revoke start dcore");

        Wire wire = new Wire();
        wire.allow = true;
        DCoreClimateClient peer = replaceClient(wire);
        peer.start();

        DanpungClimate.evaluate("revoke-setup", flag, flag);
        await(() -> DanpungClimate.allListening(DanpungClimate.lanes) && DanpungClimate.up, "revoke lanes");
        String pid = Integer.toString(android.os.Process.myPid());
        await(() -> content(ready, pid + "\n") && content(caps, "1 " + pid + " 321 5\n"), "revoke pre-ready");
        require(noLegacy(), "no legacy resource before revocation");

        // GPM DAaBridge가 스로틀 창 안에서 동작 중임을 준비한다.
        GpmHarness gpm = new GpmHarness(dir);

        if (useCrashFuse) {
            source(dir, "dcrash.climate", "current 2\n");
            // 수동 호출 없이 DCoreClimateClient 런타임 루프가 레일을 닫아야 한다.
        } else {
            require(new File(dir, "DClimate.off").createNewFile(), "DClimate.off");
            // 동시 다중 트리거에서도 교착·중복 정리 0건
            final java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
            Thread[] racers = new Thread[4];
            for (int i = 0; i < racers.length; i++) {
                final int idx = i;
                racers[i] = new Thread(new Runnable() {
                    public void run() {
                        try { go.await(); } catch (InterruptedException ignored) {}
                        if ((idx & 1) == 0) DanpungClimate.evaluate("race-" + idx, flag, flag);
                        else DanpungClimate.revoke();
                    }
                });
                racers[i].start();
            }
            go.countDown();
            for (Thread t : racers) t.join(5000);
        }

        await(() -> DanpungClimate.railOff()
                && DanpungClimate.dcore == null
                && !ready.exists() && !caps.exists(), "runtime revocation completed (fail-closed)");
        await(() -> !peer.isAlive(), "dcore client worker stopped");
        require(DanpungClimate.readyCapsMask() == -1 && !DanpungClimate.controlsOn(flag) && noLegacy(),
                "no ready/caps, no CP climate, no legacy engine after revocation");

        // DCore가 킬스위치/퓨즈에 맞춰 sys.danpung.d.climate=off를 설정하면 GPM은 1초 스로틀 창 안에서도 즉시 null 반환
        android.os.SystemProperties.set("sys.danpung.d.climate", "off");
        require(gpm.tryExchange() == null, "GPM immediate fail-closed on sys.danpung.d.climate=off");

        // 역방향 전이 불가: 퓨즈/플래그 제거 후 재attach 해도 off 유지, 새 작업자 없음
        if (useCrashFuse) require(new File(dir, "dcrash.climate").delete(), "del dcrash");
        else require(new File(dir, "DClimate.off").delete(), "del DClimate.off");
        DanpungClimate.projectionWidthPx = 1920;
        DanpungClimate.attach(context, dir, boot);
        DanpungClimate.evaluate("after-revoke", flag, flag);
        require(DanpungClimate.railOff() && DanpungClimate.dcore == null && !ready.exists(),
                "one-way latch: re-attach stays off");
        DanpungClimate.detach();
    }

    /** 킬스위치·퓨즈 없는 부팅에서 libDCarPlay.so의 공조 레일이 결속되지 않으면 off: 작업자·표식·대체 경로가 없다. */
    private static void exerciseOff(File dir, File boot) throws Exception {
        DanpungClimate.climateOverride = 0;
        android.content.Context context = new android.content.Context();
        File flag = new File(dir, "enabled"), ready = new File(dir, DanpungClimate.READY);
        File caps = new File(dir, CpClimateCatalog.CAPS);
        climateRequested(flag);
        android.os.SystemProperties.VALUES.put("persist.danpung.cp.theme", "1");
        DanpungClimate.projectionWidthPx = 1920;
        DanpungClimate.attach(context, dir, boot);
        require(DanpungClimate.railOff(), "unbound DSO: rail off");
        require(DanpungClimate.dcore == null, "no DCL1 worker on an off rail");
        DanpungClimate.evaluate("fixture-off", flag, flag);
        require(!DanpungClimate.controlsOn(flag) && DanpungClimate.lanes == null && !ready.exists() && !caps.exists()
                && DanpungClimate.readyCapsMask() == -1, "cp_climate=on with the rail off stays stock CarPlay");
        // DSO가 나중에 결속돼도 같은 프로세스에서는 off를 유지한다(단방향).
        DanpungClimate.climateOverride = 1;
        DanpungClimate.projectionWidthPx = 1920;
        DanpungClimate.attach(context, dir, boot);
        DanpungClimate.evaluate("fixture-off-again", flag, flag);
        require(DanpungClimate.railOff() && DanpungClimate.dcore == null && !ready.exists(),
                "one-way: a later bind keeps off");
        android.os.SystemProperties.set("sys.danpung.d.climate", "off");
        GpmHarness gpm = new GpmHarness(dir);
        require(gpm.tryExchange() == null, "GPM sees off rail immediately");
        require(noLegacy(), "no legacy socket or engine");
        DanpungClimate.detach();
    }

    static void exercise(String name) throws Exception {
        File dir = new File(".").getCanonicalFile(), boot = new File(dir, "boot_id");
        source(dir,"boot_id","current\n");
        flags(dir, boot);
        if ("off".equals(name)) { exerciseOff(dir, boot); return; }
        if ("revoke-crash".equals(name)) { exerciseRevoke(dir, boot, true); return; }
        if ("revoke-flag".equals(name)) { exerciseRevoke(dir, boot, false); return; }
        if ("production-reconnect".equals(name)) { exerciseReconnect(dir, boot); return; }
        if ("production-unreachable".equals(name)) { exerciseUnreachable(dir, boot); return; }
        if ("dcore-late".equals(name)) { exerciseLateDaemon(dir, boot); return; }
        if ("unreachable-reattach".equals(name)) { exerciseUnreachableReattach(dir, boot); return; }
        require("dcore".equals(name), "unknown mode " + name);
        int fixturePid = android.os.Process.myPid();
        byte[] exactCaps = CpClimateCatalog.record(fixturePid, 321 | (5 << 22));
        byte[] exactReady = CpClimateCatalog.record(fixturePid, -1);
        require(Arrays.equals(exactCaps, ("1 "+fixturePid+" 321 5\n").getBytes("US-ASCII"))
                && Arrays.equals(exactReady, (fixturePid+"\n").getBytes("US-ASCII")),
                "native numeric readiness records");
        File fixture = new File(dir, "test-equipment");
        require(CpClimateCatalog.publish(dir, fixture.getName(), exactCaps)
                && CpClimateCatalog.matches(dir, fixture.getName(), exactCaps)
                && fixture.delete(), "atomic app-private equipment file");
        DanpungClimate.climateOverride = 1;
        android.content.Context context = new android.content.Context();
        android.os.SystemProperties.VALUES.put("persist.danpung.aa.climate", "1");
        DanpungClimate.projectionWidthPx = 1920;
        DanpungClimate.attach(context, dir, boot);
        DCoreClimateClient client = DanpungClimate.dcore;
        require(DanpungClimate.dcoreRail(), "dcore rail");
        DanpungClimate.projectionWidthPx = 1920;
        DanpungClimate.attach(context, dir, boot);
        require(client != null && client.isAlive() && client == DanpungClimate.dcore, "worker uniqueness");
        client.shutdown();
        client.join(2000);
        require(!client.isAlive(), "worker shutdown");
        Wire wire = new Wire();
        wire.unreadyHello = true;
        DCoreClimateClient peer = new DCoreClimateClient(DanpungClimate.state, wire);
        DanpungClimate.dcore = peer;
        peer.start();
        File flag = new File(dir,"enabled"), ready = new File(dir, DanpungClimate.READY);
        File caps = new File(dir,CpClimateCatalog.CAPS);
        require(flag.createNewFile(), "cp flag");
        android.os.SystemProperties.VALUES.put(DanpungClimate.PROP_ON,"1");
        android.os.SystemProperties.VALUES.put("persist.danpung.cp.theme","1");
        try {
            DanpungClimate.evaluate("fixture", flag, flag);
            await(() -> DanpungClimate.allListening(DanpungClimate.lanes), "7130/7131");
            require(!ready.exists() && !caps.exists(), "ready before HelloOk");
            wire.allow = true;
            String pid = Integer.toString(android.os.Process.myPid());
            // 미준비 HelloOk(status=3, caps=0): ready/caps 미게시, capabilities() == -1
            await(() -> wire.hello && wire.subscribed, "unready HelloOk handshake");
            Thread.sleep(60);
            require(peer.capabilities() == -1 && !ready.exists() && !caps.exists(),
                    "unready HelloOk must not publish ready/caps");
            wire.earlyRead = true;
            await(() -> wire.pong, "유효 READ Rep 처리 뒤 PONG 수신");
            require(peer.capabilities() == -1 && !ready.exists() && !caps.exists(),
                    "장비 마스크 없는 READ Rep가 미준비 HelloOk의 0을 게시함");
            // 첫 유효 ANSWERED Evt에서 ready/caps 게시
            wire.frames.add(Wire.snapshot(0x21, 1, 321 | (5 << 22)));
            await(() -> peer.capabilities() == (321 | (5 << 22))
                    && content(ready, pid+"\n") && content(caps, "1 "+pid+" 321 5\n"), "first ANSWERED evt caps + ready");
            require(DanpungClimate.readyCapsMask() == (321 | (5 << 22)), "DCP2 caps mask follows the published caps");
            int firstMask = 321 | (5 << 22);
            File temporary = new File(dir, DanpungClimate.READY + ".tmp");
            synchronized (DanpungClimate.class) {
                require(ready.delete() && temporary.mkdir(), "simulate a failed ready replacement");
                require(!DanpungClimate.publishCapabilities(peer, firstMask, firstMask)
                        && DanpungClimate.readyCapsMask() == -1 && !ready.isFile(),
                        "lost readiness must not be acknowledged or remain visible");
                if (temporary.isDirectory()) require(temporary.delete(), "release staging path");
                require(DanpungClimate.publishCapabilities(peer, firstMask, firstMask)
                        && content(ready, pid+"\n") && content(caps, "1 "+pid+" 321 5\n"),
                        "retry readiness with the same capability event");
                source(dir, DanpungClimate.READY, "9" + pid.substring(1) + "\n");
                source(dir, CpClimateCatalog.CAPS, "1 "+pid+" 123 5\n");
                require(DanpungClimate.publishCapabilities(peer, firstMask, firstMask)
                        && content(ready, pid+"\n") && content(caps, "1 "+pid+" 321 5\n"),
                        "repair same-length stale process and equipment records");
            }
            // DCB1 유실 등 status=3 Evt 수신 시 즉시 철회
            wire.frames.add(Wire.unreadySnapshot(0x21, 2));
            await(() -> peer.capabilities() == -1 && !ready.exists() && !caps.exists(),
                    "status=3 evt withdraws ready/caps");
            // 정상 Evt 재수신 시 재게시
            wire.frames.add(Wire.snapshot(0x21, 3, 678 | (3 << 22)));
            await(() -> content(ready, pid+"\n") && content(caps, "1 "+pid+" 678 3\n"), "event caps after recovery");
            int idleReads = wire.reads.get();
            Thread.sleep(1150);
            require(wire.reads.get() == idleReads && !peer.stateFresh() && ready.exists()
                    && peer.connectedCaps() == (678 | (3 << 22)),
                    "idle subscription retains capability without refreshing expired state");
            wire.unreadyHello = false;
            android.os.SystemProperties.VALUES.put("sys.danpung.accstop","1");
            await(() -> !ready.exists() && peer.connectedCaps() < 0, "power off clears readiness");
            require(wire.reads.get() == idleReads && !peer.stateFresh(), "parked worker requested a snapshot");
            android.os.SystemProperties.VALUES.remove("sys.danpung.accstop");
            await(() -> ready.exists() && content(caps, "1 "+pid+" 321 5\n"), "wake revalidates capability");
            int beforeSession = wire.opens.get();
            VehicleState session = DanpungClimate.lanes[0].openSession();
            int generation = VsChannel.sessionGen;
            wire.allow = false;
            // 연결을 끊는 프레임도 보내지 않는다. 미응답 REQ가 자체 마감으로 종료되어야 한다.
            await(() -> wire.requested && !caps.exists() && !ready.exists(), "silent daemon request timeout");
            require(DanpungClimate.state[0] == session && VsChannel.sessionGen == generation
                    && DanpungClimate.allListening(DanpungClimate.lanes), "CP session lost on DCore disconnect");
            wire.allow = true;
            await(() -> wire.opens.get() > beforeSession && content(caps, "1 "+pid+" 321 5\n"), "reconnect replay");
            require(wire.hello && wire.subscribed && DanpungClimate.dcoreRail() && noLegacy(),
                    "legacy resource allocated in native mode");
            DanpungClimate.detach();
            final int parkedTries = wire.tries.get();
            Thread.sleep(800);
            require(wire.tries.get() == parkedTries && peer.isAlive() && peer.connectedCaps() == -1,
                    "detached worker should park and stop reconnecting");
            DanpungClimate.projectionWidthPx = 1920;
            DanpungClimate.attach(context, dir, boot);
            require(peer == DanpungClimate.dcore,
                    "service recreation changed process owner");
            await(() -> wire.tries.get() > parkedTries, "same owner reopens the socket on attach");
        } finally {
            peer.shutdown();
            peer.join(2000);
            DanpungClimate.detach();
        }
    }
}
