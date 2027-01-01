package kr.danpung.dnative;

import kr.danpung.test.RuntimeFixture;

import java.io.File;
import java.io.IOException;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.zip.CRC32;
import kr.danpung.DanpungNav;

/** 실제 퓨즈·DCL1 단일 경로(fail-closed) 선택 및 Java 수신기의 합성 입력 회귀. */
public final class HostDAaTest {
    private static int assertions;
    private static void check(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
        assertions++;
    }
    private static void put(File f, String s) throws IOException {
        Files.createDirectories(f.toPath().getParent());
        Files.write(f.toPath(), s.getBytes(StandardCharsets.US_ASCII));
    }
    private static String read(File f) throws IOException {
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.US_ASCII);
    }
    private static final class Device extends DAaBridge.Platform {
        int checks, loads, binds, calls, deadline, bindResult = 1;
        long now = 100;
        boolean present = true, loadThrows, bindThrows, rpcThrows, replyOk = true;
        boolean blockClearLoading, throwInIsFile;
        String railOverride;
        File unlinkOnIsFile;
        Device(File root) throws IOException {
            control = new File(root, "control");
            files = new File(root, "data/com.google.android.projection.sink/files");
            proc = new File(root, "proc");
            Files.createDirectories(files.toPath());
            put(new File(proc, "self/cmdline"), "com.google.android.projection.sink\0");
            put(new File(proc, "sys/kernel/random/boot_id"), "boot-a\n");
            put(new File(proc, "uptime"), "2.500 10.000\n");
            RuntimeFixture.bridge(DAaBridge.class, this);
        }
        boolean libraryPresent() { checks++; return present; }
        boolean isFile(File f) {
            checks++;
            if (throwInIsFile) throw new RuntimeException("transient vfs error");
            boolean ok = super.isFile(f);
            if (ok && unlinkOnIsFile != null && unlinkOnIsFile.equals(f)) {
                unlinkOnIsFile.delete();
                unlinkOnIsFile = null;
            }
            return ok;
        }
        String climateRail() {
            return railOverride != null ? railOverride : super.climateRail();
        }
        boolean replace(File tmp, File dest) throws IOException {
            Files.move(tmp.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            return true;
        }
        long monoMs() { return now; }
        File file(String name) { return new File(files, "d_aa." + name); }
        void markerPresent() {
            try { check(read(file("loading")).equals("v=1 boot=boot-a\n"), "적재 및 바인딩 중 표식"); }
            catch (IOException e) { throw new AssertionError(e); }
        }
        int loadAbi() {
            loads++;
            markerPresent();
            if (loadThrows) throw new UnsatisfiedLinkError();
            return 2;
        }
        int bind() {
            binds++;
            markerPresent();
            if (blockClearLoading) {
                // 비어 있지 않은 디렉터리로 교체해 finally의 clear("loading")가 IOException을 던지도록 유도한다.
                File loading = file("loading");
                loading.delete();
                loading.mkdir();
                try { put(new File(loading, "hold"), "x"); } catch (IOException e) { throw new AssertionError(e); }
            }
            if (bindThrows) throw new LinkageError();
            return bindResult;
        }
        boolean exchange(int op, int expected, int timeoutMs, int[] reply) {
            calls++;
            deadline = timeoutMs;
            check(op == 32 && expected == 0x0201 && reply.length == 26, "DCC4 쓰기 인자");
            if (rpcThrows) throw new LinkageError();
            if (!replyOk) { reply[25] = 0x0101; return false; }
            for (int i = 0; i < 26; i++) {
                reply[i] = i == 0 ? 0 : Integer.MIN_VALUE + 0x012345 + i;
            }
            return true;
        }
    }
    private static int[] rpc(int timeout) { return DAaBridge.tryClimateExchange(32, 0x0201, timeout); }

    private static boolean posix() {
        return java.nio.file.FileSystems.getDefault().supportedFileAttributeViews().contains("posix");
    }

    private static boolean link(File link, File target) {
        try {
            Files.createSymbolicLink(link.toPath(), target.toPath());
            return true;
        } catch (Exception unsupported) {
            return false;
        }
    }

    /** CP36: GPM의 files/가 없을 때 한 단계 0700 files/를 만들어 수신기를 바인딩한다. 링크·부모 부재는 거부한다. */
    private static void cp36FilesDir(File root) throws Exception {
        Device d = new Device(new File(root, "create"));
        Files.delete(d.files.toPath());
        RuntimeFixture.bridge(DAaBridge.class, d);
        DAaBridge.onAutoReceiverLoaded();
        check(d.files.isDirectory() && d.loads == 1 && d.binds == 1 && read(d.file("starts")).equals("boot-a 2500 1\n"),
                "cp36: GPM creates files/ and binds");
        if (posix()) check(Files.getPosixFilePermissions(d.files.toPath()).equals(
                java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")), "cp36: files/ is owner-only 0700");

        Device orphan = new Device(new File(root, "orphan"));
        File parent = orphan.files.getParentFile();
        Files.delete(orphan.files.toPath());
        Files.delete(parent.toPath());
        RuntimeFixture.bridge(DAaBridge.class, orphan);
        DAaBridge.onAutoReceiverLoaded();
        check(!parent.exists() && orphan.loads == 0, "cp36: no package directory, no mkdirs()");

        Device plain = new Device(new File(root, "plain"));
        Files.delete(plain.files.toPath());
        put(plain.files, "not a directory");
        RuntimeFixture.bridge(DAaBridge.class, plain);
        DAaBridge.onAutoReceiverLoaded();
        check(plain.files.isFile() && plain.loads == 0, "cp36: a regular file named files is refused");

        for (String name : new String[] {"D.off", "D.off.safemode", "DAA.off"}) {
            Device off = new Device(new File(root, "off-" + name));
            Files.delete(off.files.toPath());
            put(new File(off.control, name), "");
            RuntimeFixture.bridge(DAaBridge.class, off);
            DAaBridge.onAutoReceiverLoaded();
            check(!off.files.exists() && off.loads == 0, "cp36: " + name + " leaves GPM's package directory untouched");
        }
        Device other = new Device(new File(root, "other"));
        Files.delete(other.files.toPath());
        put(new File(other.proc, "self/cmdline"), "com.daudio.app.dipo\0");
        RuntimeFixture.bridge(DAaBridge.class, other);
        DAaBridge.onAutoReceiverLoaded();
        check(!other.files.exists() && other.loads == 0, "cp36: another process never creates GPM's files/");

        Device linked = new Device(new File(root, "link"));
        File outside = new File(root, "link/outside");
        Files.createDirectories(outside.toPath());
        Files.delete(linked.files.toPath());
        if (link(linked.files, outside)) {
            RuntimeFixture.bridge(DAaBridge.class, linked);
            DAaBridge.onAutoReceiverLoaded();
            check(linked.loads == 0 && outside.list().length == 0, "cp36: a symlinked files/ is refused");
            Device up = new Device(new File(root, "parent"));
            File pkg = up.files.getParentFile(), moved = new File(root, "parent/moved");
            Files.move(pkg.toPath(), moved.toPath());
            check(link(pkg, moved), "cp36: parent link");
            Files.delete(new File(moved, "files").toPath());
            RuntimeFixture.bridge(DAaBridge.class, up);
            DAaBridge.onAutoReceiverLoaded();
            check(up.loads == 0 && moved.list().length == 0, "cp36: a symlinked package directory is refused");
            Device dangling = new Device(new File(root, "dangling"));
            File nowhere = new File(dangling.files.getParentFile(), "nowhere");
            Files.delete(dangling.files.toPath());
            check(link(dangling.files, nowhere), "cp36: dangling link");
            RuntimeFixture.bridge(DAaBridge.class, dangling);
            DAaBridge.onAutoReceiverLoaded();
            check(dangling.loads == 0 && !nowhere.exists() && Files.isSymbolicLink(dangling.files.toPath()),
                    "cp36: a dangling files/ link is neither followed nor replaced");
        } else {
            System.out.println("cp36: symbolic links unavailable on this host, link cases not run");
        }
    }

    private static void routes(File root) throws Exception {
        Device d = new Device(root);
        check(rpc(350) == null && d.checks == 0 && d.loads == 0, "순정 적재 전");
        d.present = false;
        DAaBridge.onAutoReceiverLoaded();
        check(rpc(350) == null && d.files.list().length == 0, "libDAA 부재 시 영수증 없음");
        d.present = true;
        d.bindResult = 0;
        DAaBridge.onAutoReceiverLoaded();
        check(rpc(350) == null && !d.file("loading").exists(), "미매핑 폴백");
        d.bindResult = 1;
        DAaBridge.onAutoReceiverLoaded();
        DAaBridge.onAutoReceiverLoaded();
        check(d.loads == 1 && d.binds == 2 && read(d.file("starts")).equals("boot-a 2500 1\n"), "중복 적재 훅");
        int[] first = rpc(350);
        check(first != null && first.length == 26 && first[0] == 0 && d.deadline == 350, "초기 마감");
        for (int i = 1; i < first.length; i++) check(first[i] == Integer.MIN_VALUE + 0x012345 + i, "LE 워드 " + i);
        d.checks = 0;
        for (int i = 0; i < 25; i++) rpc(1200);
        check(d.deadline == 600 && d.checks == 0, "일반 마감과 캐시의 VFS 호출 수");
        for (String cpOnly : new String[] {"DCarPlay.off", "dcrash.carplay"}) {
            File marker = new File(d.control, cpOnly);
            put(marker, "boot-a 2\n");
            d.now += 1000;
            int prior = d.calls;
            check(rpc(600) != null && d.calls == prior + 1, cpOnly + " AA 공조 유지");
            Files.delete(marker.toPath());
        }
        for (String flag : new String[] {"DCore.off", "DClimate.off", "DAA.off", "D.off.safemode", "D.off"}) {
            File marker = new File(d.control, flag);
            put(marker, "");
            int prior = d.calls;
            d.now += 1000;
            check(rpc(600) == null && d.calls == prior, flag + " 공조 레일 폐쇄(fail-closed)");
            d.checks = 0;
            d.now += 999;
            check(rpc(600) == null && d.checks == 0, flag + " 999 ms 캐시");
            Files.delete(marker.toPath());
            d.now++;
            check(rpc(600) != null && d.binds == 2, flag + " 제거");
        }
        // 1,000 ms 스로틀 창 안에서도 sys.danpung.d.climate=off(DiPO 레일 폐쇄) 시 VFS 접근 0회로 즉시 null 반환
        d.checks = 0;
        int callsBeforeRail = d.calls;
        d.railOverride = "off";
        d.now += 100; // < 1000 ms 스로틀 창 내부
        check(rpc(600) == null && d.checks == 0 && d.calls == callsBeforeRail,
                "off 레일 속성 즉시 null 및 VFS 0회");
        d.railOverride = "dcore";
        check(rpc(600) != null && d.checks == 0 && d.calls == callsBeforeRail + 1,
                "dcore 레일 복원 및 스로틀 창 VFS 0회");

        // loaded == true 상태에서 일시적 가드 파일 I/O 예외가 발생해도 active 강등 방지
        d.now += 1000;
        d.throwInIsFile = true;
        check(rpc(600) != null, "loaded 상태에서 일시적 VFS 예외 시 active 유지");
        d.throwInIsFile = false;

        d.replyOk = false;
        int calls = d.calls;
        int[] missing = rpc(350);
        check(missing.length == 26 && missing[0] == 3 && missing[1] == 12 && missing[25] == 0 && d.calls == calls + 1, "데몬 무응답");
        d.replyOk = true;
        check(rpc(600)[0] == 0, "같은 세션 복구");
        d.rpcThrows = true;
        check(rpc(600)[1] == 12 && rpc(600) == null, "JNI 예외에서 진행 중인 쓰기 재시도 없음");
    }

    private static void fuses(File root) throws Exception {
        Device climate = new Device(new File(root, "climate"));
        DAaBridge.onAutoReceiverLoaded();
        int prior = climate.calls;
        for (String fuseName : new String[] {"dcrash.climate", "dcrash.aa"}) {
            for (String record : new String[] {"boot-a 2", "boot-a 3", "boot-a -1", "boot-a", "boot-a 0 extra", "boot-a 0\nboot-a 2"}) {
                put(new File(climate.control, fuseName), record + "\n");
                climate.now += 1000;
                check(rpc(350) == null && climate.calls == prior, fuseName + " 퓨즈 차단 " + record);
            }
            for (String record : new String[] {"previous 2", "boot-a 0", "boot-a\t1"}) {
                put(new File(climate.control, fuseName), record + "\n");
                climate.now += 1000;
                check(rpc(350) != null && climate.calls == ++prior, fuseName + " 퓨즈 승인 " + record);
            }
            // 동시 d-reset unlink(FileNotFoundException) 내성 -> 미퓨즈 처리
            File fuseFile = new File(climate.control, fuseName);
            put(fuseFile, "boot-a 2\n");
            climate.unlinkOnIsFile = fuseFile;
            climate.now += 1000;
            check(rpc(350) != null && climate.calls == ++prior, fuseName + " 동시 unlink FileNotFoundException 내성");
            // 비정규 파일(디렉터리) -> fail-closed
            check(fuseFile.mkdir(), fuseName + " mkdir");
            climate.now += 1000;
            check(rpc(350) == null && climate.calls == prior, fuseName + " 비정규 파일 fail-closed");
            check(fuseFile.delete(), fuseName + " rmdir");
        }
        // read() 동시 unlink FileNotFoundException 내성
        Device unlinkRead = new Device(new File(root, "unlink-read"));
        put(unlinkRead.file("loading"), "v=1 boot=boot-a\n");
        unlinkRead.unlinkOnIsFile = unlinkRead.file("loading");
        DAaBridge.onAutoReceiverLoaded();
        check(unlinkRead.loads == 1 && rpc(600) != null, "read() 동시 unlink 내성");

        // bind() finally의 clear("loading") IOException 보호
        Device clearFail = new Device(new File(root, "clear-fail"));
        clearFail.blockClearLoading = true;
        DAaBridge.onAutoReceiverLoaded();
        check(clearFail.loads == 1 && clearFail.binds == 1 && rpc(600) != null,
                "bind() finally clear(loading) IOException 보호");
        new File(clearFail.file("loading"), "hold").delete();
        clearFail.file("loading").delete();

        // loaded == false 상태에서 일시적 예외 발생 시 active = false 유지(fail-closed)
        Device preLoadFail = new Device(new File(root, "preload-fail"));
        preLoadFail.throwInIsFile = true;
        DAaBridge.onAutoReceiverLoaded();
        check(preLoadFail.loads == 0 && rpc(600) == null, "미적재 상태 예외 시 fail-closed");
        preLoadFail.throwInIsFile = false;
        for (String name : new String[] {"load", "bind"}) {
            Device d = new Device(new File(root, name));
            d.loadThrows = name.equals("load");
            d.bindThrows = name.equals("bind");
            DAaBridge.onAutoReceiverLoaded();
            check(!d.file("loading").exists() && rpc(600) == null, name + " Throwable 표식 정리");
        }
        Device d = new Device(new File(root, "stale"));
        put(d.file("loading"), "v=1 boot=boot-a\n");
        DAaBridge.onAutoReceiverLoaded();
        check(d.loads == 0 && rpc(600) == null, "적재 중단");
        put(d.file("loading"), "v=1 boot=previous\n");
        DAaBridge.onAutoReceiverLoaded();
        check(d.loads == 1 && rpc(600) != null, "새 부팅");

        Device rapid = new Device(new File(root, "starts"));
        for (int i = 0; i < 3; i++) {
            RuntimeFixture.bridge(DAaBridge.class, rapid);
            DAaBridge.onAutoReceiverLoaded();
        }
        check(rapid.loads == 2 && rpc(600) == null && read(rapid.file("starts")).equals("boot-a 2500 3\n"),
                "10분 창 재적재 3회 차단");
        Device sess = new Device(new File(root, "sessions"));
        DAaBridge.onAutoReceiverLoaded();
        Object first = new Object();
        check(!DAaBridge.controlsReady(first), "등록 직전 수신기 소유권 없음");
        DAaBridge.sessionStart(first);
        DAaBridge.sessionStart(first);
        DAaBridge.sessionEnd(new Object());
        check(DAaBridge.controlsReady(first) && !DAaBridge.controlsReady(new Object()),
                "실제 바인딩된 세션만 공조 서비스 열기");
        check(read(sess.file("sess_guard")).equals("boot-a 1 2500\n"), "중복 시작 및 이전 수신기 종료");
        DAaBridge.sessionEnd(first);
        check(!sess.file("sess_guard").exists() && !DAaBridge.controlsReady(first), "정상 종료");
        DAaBridge.sessionStart(first);
        RuntimeFixture.bridge(DAaBridge.class, sess); // 정상 종료 없이 재시작
        DAaBridge.onAutoReceiverLoaded();
        DAaBridge.sessionStart(new Object());
        check(read(sess.file("sess_guard")).equals("boot-a 2 2500\n"), "두 번째 세션 보호");
        RuntimeFixture.bridge(DAaBridge.class, sess);
        DAaBridge.onAutoReceiverLoaded();
        check(read(sess.file("sess_guard")).equals("boot-a 2 0\n") && rpc(600) == null, "연속 크래시 퓨즈");
        Device healthy = new Device(new File(root, "healthy"));
        DAaBridge.onAutoReceiverLoaded();
        DAaBridge.sessionStart(first);
        synchronized (DAaBridge.class) {
            healthy.now += 5000;
            DAaBridge.class.notifyAll();
        }
        long waitUntil = System.nanoTime() + 2000000000L;
        while (healthy.file("sess_guard").exists() && System.nanoTime() < waitUntil) Thread.sleep(5);
        check(!healthy.file("sess_guard").exists(), "세션 5초 생존");
        DAaBridge.sessionEnd(first);
    }

    private static int event(Object recv, int kind, int type, int offset, int crc, String text) {
        return DanpungNav.accept(recv, text, kind, type, offset, crc, 100L);
    }
    private static int crc(byte[] payload) {
        CRC32 crc = new CRC32();
        crc.update(payload);
        return (int)crc.getValue();
    }
    private static String hex(byte[] payload, int offset, int count) {
        StringBuilder result = new StringBuilder(count * 2);
        for (int i = offset; i < offset + count; i++) {
            int v = payload[i] & 255;
            result.append(Character.forDigit(v >>> 4, 16)).append(Character.forDigit(v & 15, 16));
        }
        return result.toString();
    }
    private static byte[] packet(int size) {
        byte[] b = new byte[size];
        b[0] = 10; // 첫 알려진 필드는 길이가 0인 하위 메시지
        if (size > 2) {
            b[2] = 0x32;
            int pad = size - 5;
            b[3] = (byte)((pad & 127) | 128);
            b[4] = (byte)(pad >>> 7);
        }
        return b;
    }
    /** The receiver owns the destination. A malformed UTF-16 unit cannot
     * alias an ASCII hex digit or publish a prefix of a rejected chunk. */
    private static void chunkContract() {
        int[] state = new int[36];
        byte[] bytes = new byte[]{0x41, 0x42, 0x43, 0x44};
        int sum = crc(bytes);
        state[0] = 0x8006;
        state[1] = bytes.length;
        state[2] = sum;
        long epoch = (1L << 32) - 1;
        check(DAaBridge.projection(0x70, state, null, epoch, 0) == 1, "direct chunk start");
        state[1] = 0;
        byte[] body = new byte[]{7, 7, 7, 7};
        int[] first = state.clone();
        for (String text : new String[] {null, "", "4", "XX", "414243\u01344", "4\u0000",
                "\ud800\udc00", "4142434445", hex(new byte[257], 0, 257)}) {
            state[3] = text == null ? 0 : text.length();
            int[] before = state.clone();
            check(DAaBridge.nativeRouteChunk(state, body, text, epoch + 1) == -1
                    && java.util.Arrays.equals(before, state) && java.util.Arrays.equals(body, new byte[]{7,7,7,7}),
                    "bad chunk must leave both arrays untouched");
        }
        state[3] = 4;
        for (int len : new int[]{0, 15, 35, 37, 160}) {
            int[] malformed = java.util.Arrays.copyOf(state, len);
            check(DAaBridge.nativeRouteChunk(malformed, body, "4142", epoch + 1) == -1, "state length");
        }
        int[] damaged = state.clone();
        damaged[30] = 2;
        check(DAaBridge.nativeRouteChunk(damaged, body, "4142", epoch + 1) == -1, "invalid route boolean");
        check(java.util.Arrays.equals(body, new byte[]{7,7,7,7}), "invalid states leave no bytes");
        check(DAaBridge.nativeRouteChunk(state, null, "4142", epoch + 1) == -1, "null destination");
        check(DAaBridge.nativeRouteChunk(state, new byte[5], "4142", epoch + 1) == -1, "foreign length");
        check(DAaBridge.nativeRouteChunk(first, body, "4142", epoch + 1) == -1, "character count");
        check(DAaBridge.nativeRouteChunk(state, body, "4142", epoch - 1) == -1, "earlier time");
        check(DAaBridge.nativeRouteChunk(state, body, "4142", epoch + 2001) == -1, "expired");
        check(DAaBridge.nativeRouteChunk(state, body, "4142", epoch + 1) == 1
                && java.util.Arrays.equals(body, new byte[]{0x41,0x42,7,7}), "valid prefix");
        state[0] = 0x8006;
        state[1] = 0;
        check(DAaBridge.nativeRouteChunk(state, body, "FFFF", epoch + 2) == -1
                && java.util.Arrays.equals(body, new byte[]{0x41,0x42,7,7}), "replayed offset");
        state[1] = 2;
        check(DAaBridge.nativeRouteChunk(state, body, "4344", epoch + 2000) == 1
                && java.util.Arrays.equals(bytes, body), "valid tail at the deadline");
        state[0] = 0x8006;
        state[1] = bytes.length;
        state[3] = 0;
        check(DAaBridge.projection(0x72, state, body, epoch + 2000, 1) == 1, "commit assembled bytes");
    }

    private static void nav() {
        chunkContract();
        Object receiver = new Object();
        for (int kind : new int[] {0x8006, 0x8007}) {
            for (int n : new int[] {1, 256, 257, 16384}) {
                byte[] b = packet(n);
                int sum = crc(b);
                check(event(receiver, kind, 0x70, n, sum, "") == DanpungNav.CONTROL, "BEGIN " + n);
                for (int off = 0; off < n; off += 256) {
                    check(event(receiver, kind, 0x71, off, sum, hex(b, off, Math.min(256, n - off)))
                            == DanpungNav.CONTROL, "CHUNK " + n);
                }
                int commit = event(receiver, kind, 0x72, n, sum, "");
                // 1바이트는 전송·CRC를 통과하지만 protobuf 자체는 길이 워드가 잘려 있다.
                check(DanpungNav.diagnostics(receiver).length == n, "COMMIT 후 실제 파서 도달 " + n);
                if (n == 1) { check(commit == DanpungNav.REJECTED, "1 B protobuf"); continue; }
                check(commit == (kind == 0x8006 ? DanpungNav.STATE : DanpungNav.POSITION), "원문 수락");
                check(event(receiver, kind, 0x73, n, sum, "") == DanpungNav.CONTROL, "END");
            }
        }
        byte[] b = packet(257);
        int sum = crc(b);
        int kind = 0x8006;
        check(event(receiver, kind, 0x70, b.length, sum + 1, "") == 1, "CRC 대조 시작");
        event(receiver, kind, 0x71, 0, sum + 1, hex(b, 0, 256));
        event(receiver, kind, 0x71, 256, sum + 1, hex(b, 256, 1));
        check(event(receiver, kind, 0x72, b.length, sum + 1, "") == -1, "CRC 변조 거부");
        check(event(receiver, kind, 0x70, b.length, sum, "") == 1, "CRC 변조 직후 재시작");
        check(event(receiver, kind, 0x71, 256, sum, hex(b, 256, 1)) == -1, "앞 조각 누락");
        check(event(receiver, kind, 0x70, b.length, sum, "") == 1, "누락 직후 재시작");
        event(receiver, kind, 0x71, 0, sum, hex(b, 0, 256));
        check(event(receiver, kind, 0x72, b.length, sum, "") == -1, "마지막 조각 누락");
        check(event(receiver, kind, 0x70, 16385, sum, "") == -1, "상한 초과");
        check(event(receiver, kind, 0x70, b.length, sum, "") == 1, "상한 초과 후 재시작");
        check(event(receiver, kind, 0x74, 16385, 0, "") == -1 && !DanpungNav.assembling(receiver, 100),
                "INVALID가 진행 중 수신 파기");
        DanpungNav.end(receiver);
    }

    // Java가 흉내 낸 JNI 카운터 대신 실제 Rust 디스패처에 모의 JNIEnv를 연결한 시험을 실행한다.
    private static void nativeNavigation(File root) throws Exception {
        // 시험 단계는 시험 묶음에 든 같은 시험 프로그램을 실행만 한다.
        String built = System.getenv("DANPUNG_DAA_TESTS");
        ProcessBuilder cargo = (built != null ? new ProcessBuilder(built, "nav::tests::", "--test-threads=1")
                : new ProcessBuilder("cargo", "test", "--manifest-path", "src/d-native/Cargo.toml",
                "-p", "d-aa", "--offline", "--locked", "nav::tests::", "--", "--test-threads=1"))
                .directory(root).redirectErrorStream(true);
        cargo.environment().putIfAbsent("CARGO_TARGET_DIR", new File(root, "build/host-aa-cargo").getAbsolutePath());
        Process child = cargo.start();
        StringBuilder log = new StringBuilder();
        try (BufferedReader lines = new BufferedReader(new InputStreamReader(child.getInputStream(), "UTF-8"))) {
            String line;
            while ((line = lines.readLine()) != null) log.append(line).append('\n');
        }
        check(child.waitFor() == 0, log.toString());
        for (String test : new String[] {"persistent_thread_ten_thousand_packets",
                "navigation_and_sink_results_are_distinct", "lengths_hex_offsets_and_commit_scope",
                "invalid_payloads_do_not_get_read_and_still_close", "event_failure_discards_partial_stream_and_stock_runs_once",
                "unrecognized_or_detached_only_runs_original"}) {
            check(log.indexOf("nav::tests::" + test + " ... ok") >= 0, "native " + test + "\n" + log);
        }
    }

    // API 18 대역을 포함한 classpath에서 생산 exchange()와 두 실제 선택 분기를 함께 검사한다.
    private static void climateRail(File root) throws Exception {
        Device d = new Device(root);
        Class<?> client = Class.forName("kr.danpung.DanpungAaClimateClient");
        java.lang.reflect.Method exchange = client.getMethod("exchange", Class.forName("android.content.Context"),
                Integer.TYPE, Integer.TYPE, int[].class, Integer.TYPE);
        Class.forName("android.os.SystemProperties").getMethod("set", String.class, String.class)
                .invoke(null, "persist.danpung.aa.climate", "1");
        Class.forName("android.os.SystemProperties").getMethod("set", String.class, String.class)
                .invoke(null, "sys.danpung.d.climate", "dcore");
        DAaBridge.onAutoReceiverLoaded();
        Object receiver = new Object();
        DAaBridge.sessionStart(receiver);
        String sessionGuard = read(d.file("sess_guard"));
        int[] why = new int[2];
        int[] reply = (int[])exchange.invoke(null, null, 32, 0x0201, why, 350);
        check(reply != null && reply.length == 26 && why[0] == 0 && d.calls == 1, "생산 DCL1 경로");
        d.replyOk = false;
        reply = (int[])exchange.invoke(null, null, 32, 0x0201, why, 350);
        check(reply != null && reply[0] == 3 && reply[1] == 12 && why[0] == 0 && d.calls == 2,
                "생산 DCL1 실패의 쓰기 재전송 차단");
        check(sessionGuard.equals(read(d.file("sess_guard"))), "공조 무응답 중 AA 세션 유지");
        DAaBridge.sessionEnd(receiver);
        check(!d.file("sess_guard").exists(), "공조 무응답 후 동일 세션 정상 종료");
        // sys.danpung.d.climate=off 즉시 차단 (1초 스로틀 창 안, VFS 0회): 아무것도 보내지 않고 대체 경로도 없다.
        d.checks = 0;
        int failConnect = client.getField("FAIL_CONNECT").getInt(null);
        Class.forName("android.os.SystemProperties").getMethod("set", String.class, String.class)
                .invoke(null, "sys.danpung.d.climate", "off");
        reply = (int[])exchange.invoke(null, null, 32, 0x0201, why, 350);
        check(reply == null && why[0] == failConnect && why[1] == -1 && d.calls == 2 && d.checks == 0,
                "sys.danpung.d.climate=off 즉시 FAIL_CONNECT, DCL1 송신 0회 및 VFS 0회");
        Class.forName("android.os.SystemProperties").getMethod("set", String.class, String.class)
                .invoke(null, "sys.danpung.d.climate", "dcore");
        put(new File(d.control, "DClimate.off"), "");
        d.now += 1000;
        reply = (int[])exchange.invoke(null, null, 32, 0x0201, why, 350);
        check(reply == null && why[0] == failConnect && why[1] == -1 && d.calls == 2,
                "DClimate.off 킬스위치: FAIL_CONNECT, DCL1 송신 0회");
        Files.delete(new File(d.control, "DClimate.off").toPath());
        // 수신기 미바인딩(libDAA 미결속): 레일이 없으면 null, 대체 LocalSocket 연결 시도 0회.
        RuntimeFixture.bridge(DAaBridge.class, new DAaBridge.Platform());
        reply = (int[])exchange.invoke(null, null, 0, -1, why, 350);
        check(reply == null && why[0] == failConnect && why[1] == -1 && d.calls == 2, "미바인딩 DAaBridge FAIL_CONNECT");
        check(Class.forName("android.net.LocalSocket").getField("connects").getInt(null) == 0,
                "어떤 경로도 LocalSocket.connect를 호출하지 않음");
    }

    private static void gal() {
        long counts = DAaBridge.nativeSinkCounts();
        String expected = " kind=32789 ok=" + (counts >>> 32) + " fail=" + (counts & 0xffffffffL);
        for (int event : new int[]{1,2}) {
            check(("aasink v=1 ev=" + event + expected).equals(DAaBridge.record(235, event)),
                    "AA process counts from the receiver");
            check(DAaBridge.record(235, event, 0) == null && DAaBridge.record(235, 0) == null,
                    "no stale report after a malformed event");
        }
        int[] media = new int[32];
        int initial = DAaBridge.projection(215,media,null,0,2000);
        check(initial>0 && (initial & 1)==0 && media[8]==0, "no sync without MediaOptions");
        check("aapark v=1 link=7 moving=0 p=1 brake=0 epb=0 reg=0".equals(
                DAaBridge.record(232,7,0,1,0,0,0)), "park without EPB is an observation");
        check("aapark v=1 link=7 moving=1 p=-1 brake=-1 epb=1 reg=-1".equals(
                DAaBridge.record(232,7,58,-1,2,1,-1)), "unknown facts stay unknown");
        check(DAaBridge.record(232,7,0,1,1,1)==null,"short parking sample rejected");
        check(DAaBridge.projection(215,media,null,0,2250)>0 && media[8]==0
                && DAaBridge.record(218,media).startsWith("aaav v=2 "), "logging cannot grant sync");

        int[] a=new int[64];
        a[0]=a[1]=a[3]=a[12]=1;
        a[4]=2; a[5]=38; a[8]=9530;
        check(DAaBridge.projection(224,a,null,0,0)==1,"radio admitted");
        check(DAaBridge.projection(226,a,null,1300,0)==5,"read station list on open");
        check(DAaBridge.projection(227,a,null,1310,1300)==0,"no unsolicited action");
        byte[] out=new byte[640];
        for (int id : new int[]{26,27}) {
            int size=DAaBridge.projection(229,a,out,1310,0);
            check(size>4 && out[0]==(byte)128 && out[1]==id,"radio update "+id);
        }
        byte[] tune={(byte)128,30,10,8,10,6,8,1,16,(byte)0xb4,(byte)0x97,6};
        check(DAaBridge.projection(225,a,tune,1500,0)==1,"tune accepted");
        check(DAaBridge.projection(227,a,null,1520,1510)==5 && a[29]==10130,"101.3 MHz");
        check(DAaBridge.projection(228,a,null,1530,1)==1 && DAaBridge.projection(229,a,out,1530,0)==0,
                "the return from directTune is insufficient");
        a[8]=10130;
        check(DAaBridge.projection(227,a,null,1550,1540)==0 && DAaBridge.projection(229,a,out,1550,0)==4
                && out[1]==31 && out[3]==1,"acknowledge after readback");
        a[0]=0;
        check(DAaBridge.projection(226,a,null,1551,0)==-1,"permission revoked");
        check(DAaBridge.projection(219,new int[27],null,0,1)==-1,"old report layout");
        int[] battery=new int[35];
        check(DAaBridge.projection(219,battery,null,0,10)==0,"no battery access without opt-in");
        battery[0]=battery[1]=battery[2]=1;
        check(DAaBridge.projection(219,battery,null,0,11)==1,"battery trial");
        battery[0]=Float.floatToIntBits(75.5f);battery[1]=321;battery[2]=38700;
        battery[28]++;
        check(DAaBridge.projection(220,battery,null,11,29)==0,"wrong energy permission generation");
        battery[28]--;
        check(DAaBridge.projection(220,battery,null,11,30)==1 &&
                DAaBridge.projection(221,battery,null,0,31)==1,"energy report");
        String line=DAaBridge.record(222,battery);
        check(line!=null && line.contains("soc=75500 range=321000 cap=77400 wh=58437"),"actual energy wire units");
        check(line.endsWith(" nack=0 retry=0 radv=0 ropen=0 rrx=0 rdo=0 rok=0 rbad=0") && line.contains(" sub=0 tx=0 "),"queue outcomes only");
        check(DAaBridge.projection(223,battery,null,0,33)==1,"end radio and sensors");
    }

    public static void main(String[] args) throws Exception {
        File root = Files.createTempDirectory("danpung-aa-test-").toFile();
        try {
            if (args.length == 1 && args[0].equals("--cp36")) {
                cp36FilesDir(new File(root, "cp36"));
                System.out.println("HostDAaTest cp36 files/ passed=" + assertions);
                return;
            }
            if (args.length == 2 && args[0].equals("--climate-only")) {
                System.load(args[1]);
                routes(new File(root, "routes"));
                fuses(new File(root, "fuses"));
                climateRail(new File(root, "rail"));
                System.out.println("HostDAaTest climate-only passed=" + assertions);
                return;
            }
            routes(new File(root, "routes"));
            fuses(new File(root, "fuses"));
            cp36FilesDir(new File(root, "cp36"));
            nav();
            nativeNavigation(args.length == 0 ? new File(".") : new File(args[0]));
            gal();
            if (args.length == 2 && args[1].equals("--android-rail")) climateRail(new File(root, "rail"));
            System.out.println("HostDAaTest passed=" + assertions);
        } finally {
            try (java.util.stream.Stream<java.nio.file.Path> paths = Files.walk(root.toPath())) {
                paths.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try { Files.delete(p); } catch (IOException e) { throw new java.io.UncheckedIOException(e); }
                });
            }
        }
    }
}
