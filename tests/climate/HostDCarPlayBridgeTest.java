// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.dnative;

import kr.danpung.test.RuntimeFixture;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** DCarPlayBridge: 25개 JNI 선언, CarPlay/공조 레일 분리, <clinit> 바인딩 퓨즈, sys.danpung.d.carplay 게시, 키·정책·스트림·uiSync 경계. */
public final class HostDCarPlayBridgeTest {
    private static int assertions;

    private static void check(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
        assertions++;
    }

    private static void put(File f, String s) throws IOException {
        Files.createDirectories(f.toPath().getParent());
        Files.write(f.toPath(), s.getBytes(StandardCharsets.US_ASCII));
    }

    private static String text(File f) throws IOException {
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.US_ASCII);
    }

    public interface StreamEngine {
        int cipherInit(int slot, byte[] keys64);
        int cipherSeal(int slot, byte[] plain, int plainOff, int plainLen, byte[] out, int outOff);
        int cipherOpen(int slot, byte[] sealed, int sealedOff, int sealedLen, byte[] out, int outOff);
        int uiSyncStep(int op, byte[] in, int inOff, int inLen, byte[] out);
    }

    private static volatile StreamEngine stream;

    public static void installStreams(StreamEngine mock) {
        stream = mock;
        if (mock == null) {
            RuntimeFixture.bridge(DCarPlayBridge.class, new DCarPlayBridge.Platform());
            return;
        }
        try {
            new Device(fresh("streams"));
            DCarPlayBridge.onCarPlayAndroidLoaded();
            if (!DCarPlayBridge.carplayAvailable()) throw new AssertionError("stream test rail");
        } catch (IOException error) { throw new AssertionError(error); }
    }

    static class Device extends DCarPlayBridge.Platform {
        final File files;
        int loads, binds, unbinds, syncs, takes, bindResult = DCarPlayBridge.BIND_OK, takeResult = 64;
        int cipherInits, cipherSeals, cipherOpens, uiSyncs;
        int lastSlot = -1, lastPlainOff = -1, lastPlainLen = -1, lastOutOff = -1;
        int lastSealedOff = -1, lastSealedLen = -1, lastUiOp = -1, lastUiInOff = -1, lastUiInLen = -1;
        byte[] lastInitKey;
        boolean streamThrowsLinkage;
        int streamLayout = -1;
        long mono = 1000L;
        boolean present = true, loadThrows, bindThrows, isFileThrows;
        int abi = 2;
        final List<String> props = new ArrayList<String>();
        byte[] lastFrame;

        Device(File root) throws IOException {
            control = new File(root, "control");
            data = new File(root, "data");
            proc = new File(root, "proc");
            files = new File(data, "com.daudio.app.dipo/files");
            Files.createDirectories(files.toPath());
            Files.createDirectories(control.toPath());
            put(new File(proc, "self/cmdline"), "com.daudio.app.dipo\0");
            put(new File(proc, "sys/kernel/random/boot_id"), "boot-a\n");
            put(new File(proc, "uptime"), "12.500 1.0\n");
            RuntimeFixture.bridge(DCarPlayBridge.class, this);
        }

        File receipt(String name) { return new File(files, name); }

        void markerHeld(String stage) {
            try {
                check(text(receipt("d_carplay.loading")).equals("v=1 boot=boot-a\n"), "loading marker held during " + stage);
            } catch (IOException e) {
                throw new AssertionError(stage, e);
            }
        }

        @Override boolean libraryPresent() { return present; }
        @Override boolean isFile(File path) {
            if (isFileThrows) throw new RuntimeException("synthetic vfs failure");
            return path.isFile();
        }
        @Override int loadAbi() {
            loads++;
            markerHeld("System.load");
            if (loadThrows) throw new UnsatisfiedLinkError("synthetic");
            return abi;
        }
        @Override int bind() {
            binds++;
            markerHeld("nativeBindCarPlayCore");
            if (bindThrows) throw new UnsatisfiedLinkError("synthetic");
            return unbinds == 0 ? bindResult : -2;
        }
        @Override void unbind() { unbinds++; }
        @Override int sync(byte[] frame) { syncs++; lastFrame = frame.clone(); return 0; }
        @Override int take(int lane, byte[] out64) {
            takes++;
            if (lane == 4 || lane == 5) {
                if (streamLayout < 0 || takeResult != 64) return streamLayout < 0 ? -1 : 0;
                Arrays.fill(out64, 0, 64, (byte) (0x40 + lane - 4));
                return streamLayout + 1;
            }
            Arrays.fill(out64, (byte) (0x40 + lane));
            return takeResult;
        }
        @Override int cipherInit(int slot, byte[] keys64) {
            StreamEngine mock = stream;
            if (mock != null) return mock.cipherInit(slot, keys64);
            if (streamThrowsLinkage) throw new UnsatisfiedLinkError("synthetic stream linkage");
            cipherInits++;
            lastSlot = slot;
            lastInitKey = keys64 == null ? null : keys64.clone();
            return 100 + slot;
        }
        @Override int cipherSeal(int slot, byte[] plain, int plainOff, int plainLen, byte[] out, int outOff) {
            StreamEngine mock = stream;
            if (mock != null) return mock.cipherSeal(slot, plain, plainOff, plainLen, out, outOff);
            if (streamThrowsLinkage) throw new UnsatisfiedLinkError("synthetic stream linkage");
            cipherSeals++;
            lastSlot = slot;
            lastPlainOff = plainOff;
            lastPlainLen = plainLen;
            lastOutOff = outOff;
            return plainLen + 18;
        }
        @Override int cipherOpen(int slot, byte[] sealed, int sealedOff, int sealedLen, byte[] out, int outOff) {
            StreamEngine mock = stream;
            if (mock != null) return mock.cipherOpen(slot, sealed, sealedOff, sealedLen, out, outOff);
            if (streamThrowsLinkage) throw new UnsatisfiedLinkError("synthetic stream linkage");
            cipherOpens++;
            lastSlot = slot;
            lastSealedOff = sealedOff;
            lastSealedLen = sealedLen;
            lastOutOff = outOff;
            return sealedLen - 18;
        }
        @Override int uiSync(int op, byte[] in, int inOff, int inLen, byte[] out) {
            StreamEngine mock = stream;
            if (mock != null) return mock.uiSyncStep(op, in, inOff, inLen, out);
            if (streamThrowsLinkage) throw new UnsatisfiedLinkError("synthetic stream linkage");
            uiSyncs++;
            lastUiOp = op;
            lastUiInOff = inOff;
            lastUiInLen = inLen;
            return op == 0 ? 0 : 8;
        }
        boolean rejectPublication;
        String actual="";
        @Override String publishedCarPlay(){return actual;}
        @Override void publishCarPlay(String value) {
            if(rejectPublication)return;
            actual=value;
            props.add("sys.danpung.d.carplay=" + value);
        }
        @Override boolean replace(File tmp, File dst) throws IOException {
            Files.move(tmp.toPath(), dst.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            return true;
        }
        @Override long monoMs() { return mono; }
        @Override long now() { return 12500L; }

        String lastProp() { return props.isEmpty() ? "" : props.get(props.size() - 1); }
        void tick() { mono += 1500L; }
    }

    /** One-shot in-memory KeyRing test fixture for end-to-end VsChannel/ThemeChannels host tests. */
    public static final class KeyRingHandle implements AutoCloseable {
        private final byte[][] initialKeys = new byte[4][];
        private final byte[][] liveSlots = new byte[4][];
        private final int[] takeCounts = new int[4];
        private final int packedLayout;
        public volatile int demoGrant, nativeSession;
        public volatile boolean legacyVs;

        KeyRingHandle(File root, int packedLayout) throws IOException {
            this.packedLayout = packedLayout;
            for (int lane : new int[] { 0, 1, 3 }) {
                byte[] k = new byte[64];
                for (int i = 0; i < 64; i++) k[i] = (byte) ((lane + 1) * 37 + i * 3);
                initialKeys[lane] = k;
                liveSlots[lane] = k.clone();
            }
            Device dev = new Device(root) {
                @Override
                int take(int selector, byte[] out64) {
                    synchronized (KeyRingHandle.this) {
                        int lane = selector >= 4 ? selector - 4 : selector;
                        if (lane < 0 || lane >= 4 || liveSlots[lane] == null) {
                            return selector >= 4 ? 0 : -1;
                        }
                        if ((selector == 4 || selector == 5) && out64.length >= 68) {
                            if (legacyVs) return -1;
                            if (out64.length == 72) {
                                for (int i = 0; i < 4; ++i) out64[68 + i] = (byte) (nativeSession >>> (24 - i * 8));
                            }
                            int stamp = demoGrant;
                            for (int i = 0; i < 4; ++i) out64[64 + i] = (byte) (stamp >>> (24 - i * 8));
                        }
                        System.arraycopy(liveSlots[lane], 0, out64, 0, 64);
                        Arrays.fill(liveSlots[lane], (byte) 0);
                        liveSlots[lane] = null; // one-shot wipe on consumption
                        takeCounts[lane]++;
                        return selector >= 4 ? (KeyRingHandle.this.packedLayout + 1) : 64;
                    }
                }
            };
            DCarPlayBridge.onCarPlayAndroidLoaded();
            if (!DCarPlayBridge.carplayAvailable()) {
                throw new AssertionError("KeyRingHandle failed to bind CarPlay rail: " + dev.lastProp());
            }
        }

        public synchronized int takes(int lane) {
            return takeCounts[lane];
        }

        public synchronized byte[] laneKey(int lane) {
            return initialKeys[lane].clone();
        }

        public synchronized void supply(int lane, byte[] next) {
            if (next.length != 64 || liveSlots[lane] != null) throw new AssertionError("occupied slot");
            liveSlots[lane] = next.clone();
        }

        public synchronized void rearmLane(int lane) {
            liveSlots[lane] = initialKeys[lane].clone();
        }

        @Override
        public void close() {
            RuntimeFixture.bridge(DCarPlayBridge.class, new DCarPlayBridge.Platform());
        }
    }

    public static KeyRingHandle installKeyRingForTest(File root, int packedLayout) throws IOException {
        return new KeyRingHandle(root, packedLayout);
    }

    static void nativeDeclarations() {
        Map<String, String> want = new LinkedHashMap<String, String>();
        want.put("nativeAbiVersion", "()I");
        want.put("nativeOpen", "(I)I");
        want.put("nativeSend", "(II[BI)I");
        want.put("nativeRecv", "(II[BI)I");
        want.put("nativeClose", "(I)V");
        want.put("nativeBindCarPlayCore", "()I");
        want.put("nativeUnbindCarPlayCore", "()V");
        want.put("nativeDisplayFlags", "()I");
        want.put("nativeProjectionWidth", "(IIII)I");
        want.put("nativePanelEvent", "(II)I");
        want.put("nativeDemoArchive", "(I[B)I");
        want.put("nativeClimateLayout", "([BII)I");
        want.put("nativeOpackDecode", "([B[I)[I");
        want.put("nativeOpackEncode", "([I[B)[B");
        want.put("nativeVehicle", "(IIII[IJJ)I");
        want.put("nativeClimateFrame", "(I[I[BJ)I");
        want.put("nativeVehicleFrame", "(I[BII[IJ)I");
        want.put("nativeOpackView", "(I[I[B)[B");
        want.put("nativeSyncCarPlayPolicy", "([B)I");
        want.put("nativeTakeStreamKey", "(I[B)I");
        want.put("nativeStreamCipherInit", "(I[B)I");
        want.put("nativeStreamSeal", "(I[BII[BI)I");
        want.put("nativeStreamOpen", "(I[BII[BI)I");
        want.put("nativeUiSyncStep", "(I[BII[B)I");
        want.put("nativePrimaryTbt", "(IIIIIIIII)I");
        Map<String, String> got = new LinkedHashMap<String, String>();
        for (Method m : DCarPlayBridge.class.getDeclaredMethods()) {
            if (!Modifier.isNative(m.getModifiers())) continue;
            check(Modifier.isPrivate(m.getModifiers()) && Modifier.isStatic(m.getModifiers()), "private static " + m.getName());
            got.put(m.getName(), descriptor(m));
        }
        check(got.size() == 25 && got.equals(want), "exactly the 25 DCarPlayBridge ACC_NATIVE rows: " + got);
        check(DCarPlayBridge.PROP_CARPLAY.length() == 21 && DCarPlayBridge.PROP_CARPLAY.length() <= 31,
                "sys.danpung.d.carplay is 21 characters");
    }

    static String descriptor(Method m) {
        StringBuilder b = new StringBuilder("(");
        for (Class<?> c : m.getParameterTypes()) b.append(type(c));
        return b.append(')').append(type(m.getReturnType())).toString();
    }

    static String type(Class<?> c) {
        if (c == int.class) return "I";
        if (c == long.class) return "J";
        if (c == void.class) return "V";
        if (c == boolean.class) return "Z";
        if (c == byte[].class) return "[B";
        if (c == int[].class) return "[I";
        throw new AssertionError("unexpected JNI type " + c);
    }

    static File fresh(String name) throws IOException {
        File root = Files.createTempDirectory("dcp-" + name).toFile();
        root.deleteOnExit();
        return root;
    }

    static void missingPublication() throws IOException {
        Device d=new Device(fresh("lost-property"));
        d.rejectPublication=true;
        DCarPlayBridge.onCarPlayAndroidLoaded();
        check(d.actual.isEmpty()&&d.binds==1,"first publish denied");
        d.rejectPublication=false;
        d.tick();
        boolean live=DCarPlayBridge.carplayAvailable()&&"1".equals(d.actual);
        d.actual="";
        d.tick();
        boolean repaired=DCarPlayBridge.carplayAvailable()&&"1".equals(d.actual);
        d.actual="1";
        d.rejectPublication=true;
        put(new File(d.control,"DCarPlay.off"),"");
        d.tick();
        boolean retired=!DCarPlayBridge.carplayAvailable();
        d.rejectPublication=false;
        d.tick();
        boolean cleared=!DCarPlayBridge.carplayAvailable()&&"0".equals(d.actual);
        check(live && repaired && retired && cleared && d.loads==1 && d.binds==1 && d.unbinds==1,
                "lost published state: bind="+live+" erased="+repaired+" unbound="+retired+" cleared="+cleared);
    }

    static void cleanBindAndRails() throws IOException {
        Device d = new Device(fresh("clean"));
        check(!DCarPlayBridge.displayBound() && DCarPlayBridge.projectionWidth(1920, 195, 292, 195) == 1920
                && DCarPlayBridge.displayFlags() == 0 && d.loads == 0 && d.binds == 0,
                "a display query before initialization must not load or bind");
        DCarPlayBridge.onCarPlayAndroidLoaded();
        check(d.loads == 1 && d.binds == 1, "one load, one bind in <clinit>");
        check(!d.receipt("d_carplay.loading").exists(), "loading marker cleared after bind returns");
        check(text(d.receipt("d_carplay.starts")).equals("boot-a 12500 1\n"), "one start counted");
        check(d.props.equals(Arrays.asList("sys.danpung.d.carplay=1")), "bound publishes 1 once: " + d.props);
        check(DCarPlayBridge.carplayAvailable(), "CarPlay rail on");
        check(DCarPlayBridge.displayBound() && DCarPlayBridge.projectionWidth(1920, 195, 292, 195) == 1920
                && DCarPlayBridge.displayFlags() == 0, "missing display JNI keeps the OEM width and defaults");
        check(DCarPlayBridge.climateAvailable(), "climate rail on");
        check(d.loads == 1, "climate rail reuses the loaded DSO");

        // Climate switches leave the CarPlay hooks alone (DAaBridge symmetry).
        for (String name : new String[] {"DClimate.off", "DCore.off"}) {
            File f = new File(d.control, name);
            put(f, "");
            d.tick();
            check(!DCarPlayBridge.climateAvailable(), name + " stops the climate rail");
            check(DCarPlayBridge.carplayAvailable(), name + " keeps the CarPlay rail");
            check(d.unbinds == 0 && d.lastProp().endsWith("=1"), name + " keeps d.carplay=1");
            check(f.delete(), "remove " + name);
        }
        put(new File(d.control, "dcrash.climate"), "boot-a 2\n");
        d.tick();
        check(!DCarPlayBridge.climateAvailable() && DCarPlayBridge.carplayAvailable(), "dcrash.climate is climate-only");
        check(new File(d.control, "dcrash.climate").delete(), "remove dcrash.climate");
        d.tick();
        check(DCarPlayBridge.climateAvailable(), "climate rail back");
        check(DCarPlayBridge.carplayAvailable(), "CarPlay rail rechecked at this instant");

        // Runtime DCarPlay.off: unbind and publish 0 at the next check, climate rail off as well.
        put(new File(d.control, "DCarPlay.off"), "");
        check(DCarPlayBridge.carplayAvailable(), "hot path keeps the cached answer inside the recheck window");
        d.tick();
        check(!DCarPlayBridge.carplayAvailable(), "DCarPlay.off stops the CarPlay rail");
        check(!DCarPlayBridge.displayBound() && DCarPlayBridge.projectionWidth(1920, 195, 292, 195) == 1920,
                "disabled CarPlay skips LCD refresh and split override");
        check(d.unbinds == 1 && d.lastProp().equals("sys.danpung.d.carplay=0"), "unbind publishes 0");
        check(!DCarPlayBridge.climateAvailable(), "DCarPlay.off stops the climate rail");
        check(DCarPlayBridge.syncCarPlayPolicy(new byte[24]) == -1, "no policy without a binding");
        byte[] key = new byte[64];
        check(DCarPlayBridge.takeStreamKey(0, key) == -1 && d.takes == 0, "no key without a binding");

        // The ARM table is single-use: after unbind the next bind returns -2.
        check(new File(d.control, "DCarPlay.off").delete(), "remove DCarPlay.off");
        d.tick();
        check(!DCarPlayBridge.carplayAvailable() && d.binds == 2 && d.loads == 1, "unbound native table refuses rebinding");
        check(text(d.receipt("d_carplay.starts")).equals("boot-a 12500 1\n"), "refused rebind keeps the start count");
        d.tick();
        check(!DCarPlayBridge.carplayAvailable() && d.binds == 2 && d.lastProp().equals("sys.danpung.d.carplay=0"),
                "terminal bind result keeps the fallback property");
    }

    static void keysAndPolicyBounds() throws IOException {
        Device d = new Device(fresh("keys"));
        DCarPlayBridge.onCarPlayAndroidLoaded();
        for (int lane : new int[] {0, 1, 3}) {
            byte[] key = new byte[64];
            check(DCarPlayBridge.takeStreamKey(lane, key) == 64 && key[0] == (byte) (0x40 + lane), "lane " + lane + " key");
        }
        check(DCarPlayBridge.takeStreamKey(2, new byte[64]) == -1, "lane 2 has no key");
        check(DCarPlayBridge.takeStreamKey(0, new byte[63]) == -1 && DCarPlayBridge.takeStreamKey(0, null) == -1,
                "64-byte buffer only");
        d.takeResult = 0;
        check(DCarPlayBridge.takeStreamKey(0, new byte[64]) == -1, "empty slot is -1");
        check(DCarPlayBridge.syncCarPlayPolicy(new byte[23]) == -1 && DCarPlayBridge.syncCarPlayPolicy(new byte[513]) == -1
                && DCarPlayBridge.syncCarPlayPolicy(null) == -1, "frame length bounds");
        check(DCarPlayBridge.syncCarPlayPolicy(new byte[512]) == 0 && d.syncs == 1, "512-byte frame accepted");
    }

    static void streamAndUiSyncContract() throws IOException {
        stream = null;
        try {
            // 1. Fail-closed -1 while unbound
            Device unbound = new Device(fresh("stream-unbound"));
            check(DCarPlayBridge.streamCipherInit(0, new byte[64]) == -1, "unbound cipherInit -> -1");
            check(DCarPlayBridge.streamCipherInit(0, null) == -1, "unbound cipherInit(null) -> -1");
            check(DCarPlayBridge.streamSeal(0, new byte[8], 0, 8, new byte[32], 0) == -1, "unbound streamSeal -> -1");
            check(DCarPlayBridge.streamOpen(0, new byte[26], 0, 26, new byte[32], 0) == -1, "unbound streamOpen -> -1");
            check(DCarPlayBridge.uiSyncStep(0, null, 0, 0, null) == -1, "unbound uiSyncStep(0) -> -1");
            check(DCarPlayBridge.uiSyncStep(1, new byte[8], 0, 8, new byte[16]) == -1, "unbound uiSyncStep(1) -> -1");
            check(unbound.cipherInits == 0 && unbound.cipherSeals == 0
                    && unbound.cipherOpens == 0 && unbound.uiSyncs == 0,
                    "unbound bridge never dispatches to Platform");

            // 2. Bounds validation when bound
            Device d = new Device(fresh("stream-bound"));
            DCarPlayBridge.onCarPlayAndroidLoaded();
            for (int badSlot : new int[] {-1, 2, 4}) {
                check(DCarPlayBridge.streamCipherInit(badSlot, new byte[64]) == -1, "bad slot cipherInit " + badSlot);
                check(DCarPlayBridge.streamSeal(badSlot, new byte[4], 0, 4, new byte[32], 0) == -1, "bad slot seal " + badSlot);
                check(DCarPlayBridge.streamOpen(badSlot, new byte[22], 0, 22, new byte[32], 0) == -1, "bad slot open " + badSlot);
            }
            check(DCarPlayBridge.streamCipherInit(0, new byte[63]) == -1
                    && DCarPlayBridge.streamCipherInit(0, new byte[65]) == -1, "cipherInit requires 64 B or null");

            byte[] plain = new byte[10];
            byte[] out = new byte[32];
            check(DCarPlayBridge.streamSeal(0, null, 0, 0, out, 0) == -1, "seal null plain");
            check(DCarPlayBridge.streamSeal(0, plain, 0, 4, null, 0) == -1, "seal null out");
            check(DCarPlayBridge.streamSeal(0, plain, -1, 4, out, 0) == -1, "seal negative plainOff");
            check(DCarPlayBridge.streamSeal(0, plain, 0, -1, out, 0) == -1, "seal negative plainLen");
            check(DCarPlayBridge.streamSeal(0, plain, 7, 4, out, 0) == -1, "seal plainOff+plainLen overflow");
            check(DCarPlayBridge.streamSeal(0, plain, 0, 4, out, -1) == -1, "seal negative outOff");
            check(DCarPlayBridge.streamSeal(0, plain, 0, 4, out, 33) == -1, "seal outOff > out.length");

            byte[] sealed = new byte[24];
            check(DCarPlayBridge.streamOpen(1, null, 0, 18, out, 0) == -1, "open null sealed");
            check(DCarPlayBridge.streamOpen(1, sealed, 0, 18, null, 0) == -1, "open null out");
            check(DCarPlayBridge.streamOpen(1, sealed, -1, 18, out, 0) == -1, "open negative sealedOff");
            check(DCarPlayBridge.streamOpen(1, sealed, 0, 17, out, 0) == -1, "open sealedLen < 18");
            check(DCarPlayBridge.streamOpen(1, sealed, 8, 18, out, 0) == -1, "open sealedOff+sealedLen overflow");
            check(DCarPlayBridge.streamOpen(1, sealed, 0, 18, out, -1) == -1, "open negative outOff");
            check(DCarPlayBridge.streamOpen(1, sealed, 0, 18, out, 33) == -1, "open outOff > out.length");

            check(DCarPlayBridge.uiSyncStep(-1, plain, 0, 4, out) == -1, "uiSyncStep op=-1");
            check(DCarPlayBridge.uiSyncStep(2, plain, 0, 4, out) == -1, "uiSyncStep op=2");
            check(DCarPlayBridge.uiSyncStep(1, null, 0, 4, out) == -1, "uiSyncStep null in");
            check(DCarPlayBridge.uiSyncStep(1, plain, 0, 4, null) == -1, "uiSyncStep null out");
            check(DCarPlayBridge.uiSyncStep(1, plain, 0, 4, new byte[7]) == -1, "uiSyncStep out.length < 8");
            check(DCarPlayBridge.uiSyncStep(1, plain, -1, 4, out) == -1, "uiSyncStep negative inOff");
            check(DCarPlayBridge.uiSyncStep(1, plain, 0, -1, out) == -1, "uiSyncStep negative inLen");
            check(DCarPlayBridge.uiSyncStep(1, plain, 8, 4, out) == -1, "uiSyncStep inOff+inLen overflow");
            check(d.cipherInits == 0 && d.cipherSeals == 0 && d.cipherOpens == 0 && d.uiSyncs == 0,
                    "invalid arguments never reach Platform");

            // 3. Platform override dispatch when bound
            byte[] k64 = new byte[64];
            k64[0] = 0x5A;
            check(DCarPlayBridge.streamCipherInit(3, k64) == 103
                    && d.cipherInits == 1 && d.lastSlot == 3 && d.lastInitKey != null && d.lastInitKey[0] == 0x5A,
                    "Platform cipherInit(3, k64) dispatched");
            check(DCarPlayBridge.streamCipherInit(1, null) == 101
                    && d.cipherInits == 2 && d.lastSlot == 1 && d.lastInitKey == null,
                    "Platform cipherInit(1, null) wipe dispatched");
            check(DCarPlayBridge.streamSeal(3, plain, 2, 5, out, 4) == 23
                    && d.cipherSeals == 1 && d.lastSlot == 3 && d.lastPlainOff == 2
                    && d.lastPlainLen == 5 && d.lastOutOff == 4,
                    "Platform cipherSeal dispatched");
            check(DCarPlayBridge.streamOpen(0, sealed, 2, 20, out, 3) == 2
                    && d.cipherOpens == 1 && d.lastSlot == 0 && d.lastSealedOff == 2
                    && d.lastSealedLen == 20 && d.lastOutOff == 3,
                    "Platform cipherOpen dispatched");
            check(DCarPlayBridge.uiSyncStep(0, null, 0, 0, null) == 0
                    && d.uiSyncs == 1 && d.lastUiOp == 0,
                    "Platform uiSync(0) dispatched");
            check(DCarPlayBridge.uiSyncStep(1, plain, 1, 6, new byte[8]) == 8
                    && d.uiSyncs == 2 && d.lastUiOp == 1 && d.lastUiInOff == 1 && d.lastUiInLen == 6,
                    "Platform uiSync(1) dispatched");

            // LinkageError marks broken & fails closed with -1
            d.streamThrowsLinkage = true;
            check(DCarPlayBridge.streamSeal(0, plain, 0, 4, out, 0) == -1 && !DCarPlayBridge.carplayAvailable()
                    && d.lastProp().equals("sys.danpung.d.carplay=0"),
                    "LinkageError on stream method marks broken and publishes 0");
        } finally {
            stream = null;
            RuntimeFixture.bridge(DCarPlayBridge.class, new DCarPlayBridge.Platform());
        }
    }

    static void deferredAndFailedBind() throws IOException {
        Device d = new Device(fresh("deferred"));
        d.bindResult = DCarPlayBridge.BIND_DEFERRED;
        DCarPlayBridge.onCarPlayAndroidLoaded();
        check(d.loads == 1 && d.binds == 1 && d.props.equals(Arrays.asList("sys.danpung.d.carplay=0")),
                "DEFERRED publishes 0");
        check(DCarPlayBridge.climateAvailable(), "DEFERRED keeps the loaded climate rail");
        DCarPlayBridge.sessionStart();
        d.bindResult = DCarPlayBridge.BIND_OK;
        d.tick();
        check(!DCarPlayBridge.carplayAvailable() && d.binds == 1, "no bind while a session runs");
        DCarPlayBridge.sessionEnd();
        d.tick();
        check(DCarPlayBridge.carplayAvailable() && d.binds == 2 && d.loads == 1, "DEFERRED retried after the session");
        check(text(d.receipt("d_carplay.starts")).equals("boot-a 12500 1\n"), "DEFERRED retry keeps the start count");
        check(!d.receipt("d_carplay.loading").exists(), "retry clears its marker");

        Device f = new Device(fresh("failed"));
        f.bindResult = -5;
        DCarPlayBridge.onCarPlayAndroidLoaded();
        f.tick();
        check(!DCarPlayBridge.carplayAvailable() && f.binds == 1, "a failed bind is not retried");
        check(f.lastProp().equals("sys.danpung.d.carplay=0") && DCarPlayBridge.climateAvailable(),
                "failed bind: d.carplay=0, climate rail unaffected");

        Device t = new Device(fresh("throws"));
        t.loadThrows = true;
        DCarPlayBridge.onCarPlayAndroidLoaded();
        check(t.props.equals(Arrays.asList("sys.danpung.d.carplay=0")) && !t.receipt("d_carplay.loading").exists(),
                "a load error clears the marker and publishes 0");
        t.tick();
        check(!DCarPlayBridge.carplayAvailable() && !DCarPlayBridge.climateAvailable() && t.loads == 1, "broken stays off");

        Device a = new Device(fresh("abi"));
        a.abi = 1;
        DCarPlayBridge.onCarPlayAndroidLoaded();
        check(a.binds == 0 && a.lastProp().endsWith("=0"), "ABI mismatch never binds");

        Device v = new Device(fresh("vfs"));
        v.isFileThrows = true;
        DCarPlayBridge.onCarPlayAndroidLoaded(); // must not throw out of <clinit>
        check(v.loads == 0 && v.lastProp().equals("sys.danpung.d.carplay=0"), "a throwing platform stays inside <clinit>");
    }

    static void killSwitchesAndFuses() throws IOException {
        for (String name : new String[] {"D.off", "D.off.safemode", "DCarPlay.off"}) {
            Device d = new Device(fresh("off"));
            put(new File(d.control, name), "");
            DCarPlayBridge.onCarPlayAndroidLoaded();
            check(d.loads == 0 && d.props.equals(Arrays.asList("sys.danpung.d.carplay=0")), name + " never loads");
            check(!DCarPlayBridge.climateAvailable(), name + " also stops the climate rail");
        }
        Device c = new Device(fresh("dcrash"));
        put(new File(c.control, "dcrash.carplay"), "boot-a 2\n");
        DCarPlayBridge.onCarPlayAndroidLoaded();
        check(c.loads == 0 && c.lastProp().endsWith("=0"), "dcrash.carplay of this boot never loads");
        Device old = new Device(fresh("dcrash-old"));
        put(new File(old.control, "dcrash.carplay"), "boot-z 2\n");
        DCarPlayBridge.onCarPlayAndroidLoaded();
        check(old.binds == 1 && old.lastProp().endsWith("=1"), "an older boot's dcrash.carplay does not apply");

        Device climateOnly = new Device(fresh("climate-only"));
        put(new File(climateOnly.control, "DClimate.off"), "");
        put(new File(climateOnly.control, "dcrash.climate"), "boot-a 3\n");
        DCarPlayBridge.onCarPlayAndroidLoaded();
        check(climateOnly.binds == 1 && DCarPlayBridge.carplayAvailable(), "DClimate.off + dcrash.climate: CarPlay bound");
        check(!DCarPlayBridge.climateAvailable(), "and the climate rail off (fail-closed, stock CarPlay)");

        // A crash between System.load and the bind return leaves the marker: the next process is fused.
        Device crash = new Device(fresh("marker"));
        put(crash.receipt("d_carplay.loading"), "v=1 boot=boot-a\n");
        DCarPlayBridge.onCarPlayAndroidLoaded();
        check(crash.loads == 0 && crash.lastProp().endsWith("=0"), "stale loading marker fuses the boot");
        put(crash.receipt("d_carplay.loading"), "v=1 boot=boot-old\n");
        RuntimeFixture.bridge(DCarPlayBridge.class, crash);
        DCarPlayBridge.onCarPlayAndroidLoaded();
        check(crash.loads == 1, "a previous boot's marker does not fuse");

        Device starts = new Device(fresh("starts"));
        put(starts.receipt("d_carplay.starts"), "boot-a 12000 2\n");
        DCarPlayBridge.onCarPlayAndroidLoaded();
        check(starts.loads == 0 && text(starts.receipt("d_carplay.starts")).equals("boot-a 12000 3\n"),
                "third load inside ten minutes is fused");

        // Two sessions that never reached 5 s: the next process stays unbound for this boot.
        Device s = new Device(fresh("session"));
        DCarPlayBridge.onCarPlayAndroidLoaded();
        DCarPlayBridge.sessionStart();
        check(text(s.receipt("d_carplay.sess_guard")).equals("boot-a 1 12500\n"), "session guard armed");
        RuntimeFixture.bridge(DCarPlayBridge.class, s); // process death
        put(s.receipt("d_carplay.starts"), "boot-a 12500 0\n");
        DCarPlayBridge.onCarPlayAndroidLoaded();
        DCarPlayBridge.sessionStart();
        check(text(s.receipt("d_carplay.sess_guard")).equals("boot-a 2 12500\n"), "second unclean session counted");
        RuntimeFixture.bridge(DCarPlayBridge.class, s);
        put(s.receipt("d_carplay.starts"), "boot-a 12500 0\n");
        int before = s.loads;
        DCarPlayBridge.onCarPlayAndroidLoaded();
        check(s.loads == before && s.lastProp().endsWith("=0"), "two unclean sessions fuse the next process");
        check(text(s.receipt("d_carplay.sess_guard")).equals("boot-a 2 0\n"), "session fuse latched");

        // A session that ends cleanly clears its own guard.
        Device ok = new Device(fresh("clean-session"));
        DCarPlayBridge.onCarPlayAndroidLoaded();
        DCarPlayBridge.sessionStart();
        DCarPlayBridge.sessionEnd();
        check(!ok.receipt("d_carplay.sess_guard").exists(), "session end clears the guard");

        // Not this process or no library: absent, published 0, no load.
        Device other = new Device(fresh("other"));
        put(new File(other.proc, "self/cmdline"), "com.tcc.iap2server\0");
        DCarPlayBridge.onCarPlayAndroidLoaded();
        check(other.loads == 0 && other.lastProp().endsWith("=0"), "other process never loads");
        Device missing = new Device(fresh("missing"));
        missing.present = false;
        DCarPlayBridge.onCarPlayAndroidLoaded();
        check(missing.loads == 0 && missing.lastProp().endsWith("=0"), "absent DSO publishes 0");
    }

    static void climateDisabledContract() throws IOException {
        Device d = new Device(fresh("contract"));
        check(!DCarPlayBridge.disabled() && !DCarPlayBridge.carplayDisabled(), "clean");
        for (String name : new String[] {"D.off", "D.off.safemode", "DCarPlay.off"}) {
            File f = new File(d.control, name);
            put(f, "");
            check(DCarPlayBridge.disabled() && DCarPlayBridge.carplayDisabled(), name + " stops both rails");
            check(f.delete(), "remove " + name);
        }
        for (String name : new String[] {"DCore.off", "DClimate.off"}) {
            File f = new File(d.control, name);
            put(f, "");
            check(DCarPlayBridge.disabled() && !DCarPlayBridge.carplayDisabled(), name + " stops the climate rail only");
            check(f.delete(), "remove " + name);
        }
    }

    /** VsChannel lanes 0/1 take the in-memory key, never the r1 key file on the unit. */
    static void vsChannelKeys() throws Exception {
        stream = null;
        Device d = new Device(fresh("vs"));
        Class<?> vs = Class.forName("kr.danpung.cpc.VsChannel");
        java.lang.reflect.Constructor<?> make = vs.getDeclaredConstructor(int.class, File.class,
                Class.forName("kr.danpung.cpc.VsChannel$Log"), Class.forName("[Lkr.danpung.cpc.VehicleState;"),
                java.lang.reflect.Array.newInstance(vs, 0).getClass());
        make.setAccessible(true);
        Method read = vs.getDeclaredMethod("readKeys", byte[].class, int[].class);
        byte[] record=new byte[64];
        int[] layout=new int[3];
        read.setAccessible(true);
        put(new File(d.files, "cpc-vs-1.key"), "r1 key file that must not be read on the unit");
        Object lane1 = make.newInstance(1, d.files, null, null, null);
        check(!((Boolean)read.invoke(lane1,record,layout)) && d.takes == 0, "unbound and no host seam: no key, no file read");
        DCarPlayBridge.onCarPlayAndroidLoaded();
        d.streamLayout = (37 << 22) | 0x42;
        check((Boolean)read.invoke(lane1,record,layout) && d.takes==1,"in-memory key record");
        for(int i=0;i<64;i++)check(record[i]==0x41,"key byte "+i);
        check(layout[0]==d.streamLayout,"native key and full packed layout from the same session");
        d.streamLayout = 0;
        Object lane0 = make.newInstance(0, d.files, null, null, null);
        check((Boolean)read.invoke(lane0,record,layout)&&record[0]==0x40&&d.takes==2&&layout[0]==0,
                "empty layout is a successful lane 0 key");
        d.streamLayout = -1;
        // First reject the tagged and layout-aware forms, then consume the legacy slot once.
        check((Boolean)read.invoke(lane0,record,layout)&&d.takes==5&&layout[0]==0x1FC1FFFF,
                "older DSO keeps the original 64-byte API");
        Object lane3 = make.newInstance(3, d.files, null, null, null);
        check(!((Boolean)read.invoke(lane3,record,layout)) && d.takes==5,
                "a VS reader cannot consume the UI theme slot");
        d.takeResult=0;
        check(!((Boolean)read.invoke(lane0,record,layout)), "an empty slot gives no key");
        Files.write(new File(d.files, "cpc-vs-1.key").toPath(), new byte[76]);
        check(!((Boolean)read.invoke(lane1,record,layout)), "even a complete legacy file cannot replace an empty slot");
        Method ended = Class.forName("kr.danpung.cpc.CarPlayPolicy").getDeclaredMethod("sessionEnded");
        ended.setAccessible(true);
        ended.invoke(null);
    }

    static boolean posix() {
        return java.nio.file.FileSystems.getDefault().supportedFileAttributeViews().contains("posix");
    }

    static boolean link(File link, File target) {
        try {
            Files.createSymbolicLink(link.toPath(), target.toPath());
            return true;
        } catch (Exception unsupported) {
            return false;
        }
    }

    /** CP36: DiPO의 files/가 아직 없을 때 CarPlay 레일과 공조 레일 모두 한 단계 0700 files/를 만들고 바인딩한다. */
    static void cp36FilesDir() throws IOException {
        Device d = new Device(fresh("cp36-create"));
        Files.delete(d.files.toPath());
        RuntimeFixture.bridge(DCarPlayBridge.class, d);
        DCarPlayBridge.onCarPlayAndroidLoaded();
        check(d.files.isDirectory() && d.loads == 1 && d.binds == 1 && DCarPlayBridge.carplayAvailable()
                && d.lastProp().equals("sys.danpung.d.carplay=1"), "cp36: CarPlay rail creates files/ and binds");
        if (posix()) check(Files.getPosixFilePermissions(d.files.toPath()).equals(PosixFilePermissions.fromString("rwx------")),
                "cp36: files/ is owner-only 0700");

        Device climate = new Device(fresh("cp36-climate"));
        Files.delete(climate.files.toPath());
        RuntimeFixture.bridge(DCarPlayBridge.class, climate);
        check(DCarPlayBridge.climateAvailable() && climate.files.isDirectory() && climate.loads == 1,
                "cp36: the climate rail alone also creates files/");

        Device orphan = new Device(fresh("cp36-orphan"));
        File parent = orphan.files.getParentFile();
        Files.delete(orphan.files.toPath());
        Files.delete(parent.toPath());
        RuntimeFixture.bridge(DCarPlayBridge.class, orphan);
        DCarPlayBridge.onCarPlayAndroidLoaded();
        check(!parent.exists() && orphan.loads == 0 && orphan.lastProp().endsWith("=0") && !DCarPlayBridge.climateAvailable(),
                "cp36: no package directory, no mkdirs()");

        Device plain = new Device(fresh("cp36-plain"));
        Files.delete(plain.files.toPath());
        put(plain.files, "not a directory");
        RuntimeFixture.bridge(DCarPlayBridge.class, plain);
        DCarPlayBridge.onCarPlayAndroidLoaded();
        check(plain.files.isFile() && plain.loads == 0 && plain.lastProp().endsWith("=0"), "cp36: a regular file named files is refused");

        for (String name : new String[] {"D.off", "D.off.safemode", "DCarPlay.off"}) {
            Device off = new Device(fresh("cp36-off"));
            Files.delete(off.files.toPath());
            put(new File(off.control, name), "");
            RuntimeFixture.bridge(DCarPlayBridge.class, off);
            DCarPlayBridge.onCarPlayAndroidLoaded();
            check(!DCarPlayBridge.climateAvailable() && !off.files.exists() && off.loads == 0,
                    "cp36: " + name + " leaves DiPO's package directory untouched");
        }

        Device other = new Device(fresh("cp36-other"));
        Files.delete(other.files.toPath());
        put(new File(other.proc, "self/cmdline"), "com.tcc.iap2server\0");
        RuntimeFixture.bridge(DCarPlayBridge.class, other);
        DCarPlayBridge.onCarPlayAndroidLoaded();
        check(!other.files.exists() && other.loads == 0, "cp36: another process never creates DiPO's files/");

        File lroot = fresh("cp36-link");
        Device linked = new Device(lroot);
        File outside = new File(lroot, "outside");
        Files.createDirectories(outside.toPath());
        Files.delete(linked.files.toPath());
        if (link(linked.files, outside)) {
            RuntimeFixture.bridge(DCarPlayBridge.class, linked);
            DCarPlayBridge.onCarPlayAndroidLoaded();
            check(linked.loads == 0 && outside.list().length == 0 && linked.lastProp().endsWith("=0"),
                    "cp36: a symlinked files/ is refused");
            File proot = fresh("cp36-parent-link");
            Device up = new Device(proot);
            File pkg = up.files.getParentFile(), moved = new File(proot, "moved");
            Files.move(pkg.toPath(), moved.toPath());
            check(link(pkg, moved), "cp36: parent link");
            Files.delete(new File(moved, "files").toPath());
            RuntimeFixture.bridge(DCarPlayBridge.class, up);
            DCarPlayBridge.onCarPlayAndroidLoaded();
            check(up.loads == 0 && moved.list().length == 0, "cp36: a symlinked package directory is refused");
            Device dangling = new Device(fresh("cp36-dangling"));
            File nowhere = new File(dangling.files.getParentFile(), "nowhere");
            Files.delete(dangling.files.toPath());
            check(link(dangling.files, nowhere), "cp36: dangling link");
            RuntimeFixture.bridge(DCarPlayBridge.class, dangling);
            DCarPlayBridge.onCarPlayAndroidLoaded();
            check(dangling.loads == 0 && !nowhere.exists() && Files.isSymbolicLink(dangling.files.toPath()),
                    "cp36: a dangling files/ link is neither followed nor replaced");
        } else {
            System.out.println("cp36: symbolic links unavailable on this host, link cases not run");
        }
    }

    public static void main(String[] args) throws Exception {
        try {
            if (args.length == 1 && args[0].equals("--cp36")) {
                cp36FilesDir();
                System.out.println("cp36 DCarPlayBridge files/: " + assertions + " checks");
                return;
            }
            if (args.length == 2 && args[0].equals("--stream-jni")) {
                System.load(args[1]);
                vsChannelKeys();
                System.out.println("Bound VehicleState stream and layout contract: " + assertions + " checks");
                return;
            }
            nativeDeclarations();
            cleanBindAndRails();
            missingPublication();
            keysAndPolicyBounds();
            streamAndUiSyncContract();
            deferredAndFailedBind();
            killSwitchesAndFuses();
            climateDisabledContract();
            cp36FilesDir();
            System.out.println("DCarPlayBridge 25 JNI rows, rail split, <clinit> fuse, d.carplay publish, keys, stream AEAD, uiSync and frames: "
                    + assertions + " checks");
        } finally {
            stream = null;
            RuntimeFixture.bridge(DCarPlayBridge.class, new DCarPlayBridge.Platform());
        }
    }
}
