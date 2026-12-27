package kr.danpung.dnative;

import java.io.File;
import java.io.IOException;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public final class HostDLanesFuseTest {
    private static final String PKG = "com.mnsoft.navi";
    private static final String BOOT = "boot-a";

    private static void expect(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
    }

    private static void put(File f, String value) throws Exception {
        Files.write(f.toPath(), value.getBytes(StandardCharsets.US_ASCII));
    }

    private static String get(File f) throws Exception {
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.US_ASCII);
    }

    private static final class Fixture extends DLanesBridge.Platform {
        File dir, cmd, id;
        volatile long clock = 100L;
        volatile long mono = 100L;
        int watchTick = -1;
        CountDownLatch initialWait, earlyWake;
        int loads, abi = 2;
        String reportedKey, reportedState;
        int reports;
        boolean denyReport;
        void report(String key, String value) {
            if (denyReport) throw new SecurityException("diagnostic disabled");
            reportedKey = key; reportedState = value;
            reports++;
        }
        int libChecks, vfsChecks;
        boolean libPresent = true;
        boolean fail, crashLoad, pauseLoad, failReplace;
        Fixture(String pkg) throws Exception {
            this(pkg, Files.createTempDirectory(new File(".").toPath(), "lane-fuse-").toFile(), true);
        }
        Fixture(String pkg, File root, boolean fresh) throws Exception {
            proc = new File(root, "proc");
            control = new File(root, "control");
            data = new File(root, "data");
            dir = new File(data, pkg + "/files");
            cmd = new File(proc, "self/cmdline");
            id = new File(proc, "sys/kernel/random/boot_id");
            if (fresh) {
                expect(dir.mkdirs() && control.mkdir() && cmd.getParentFile().mkdirs()
                        && id.getParentFile().mkdirs(), "fixture");
                put(cmd, pkg + ":renderer\0ignored");
                put(id, BOOT + "\n");
            }
            restart();
        }
        void restart() { DLanesBridge.resetForTest(this); }
        void advance(long ms) { clock += ms; mono += ms; }
        void clearCounts() { libChecks = 0; vfsChecks = 0; }
        File marker(String suffix) { return new File(dir, "d_lanes." + suffix); }
        boolean libraryPresent() {
            libChecks++;
            return libPresent;
        }
        boolean isFile(File path) {
            vfsChecks++;
            return super.isFile(path);
        }
        long monoMs() {
            if (Thread.currentThread().getName().equals("DLanes-health") && watchTick >= 0) {
                int tick = watchTick++;
                if (tick == 0) { initialWait.countDown(); return 3030L; }
                if (tick == 1) { earlyWake.countDown(); return 8029L; }
                return 8030L;
            }
            return mono;
        }
        long now() {
            return clock;
        }
        boolean replace(File temporary, File target) throws IOException {
            if (failReplace) throw new IOException("injected replace failure");
            // Windows File.renameTo는 기존 파일 교체를 거부한다. KitKat rename(2)와 동일한 원자적 교체.
            if (File.separatorChar != '\\') return super.replace(temporary, target);
            Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE,
                       StandardCopyOption.REPLACE_EXISTING);
            return true;
        }
        int loadAbi() {
            loads++;
            try {
                expect(get(marker("loading")).equals("v=1 boot=" + get(id).trim() + "\n"), "before load");
                if (pauseLoad) {
                    // 교차 시험에서 다른 프로세스가 실제 FileChannel 잠금과 inode를 검사한다.
                    System.out.println("locked");
                    System.out.flush();
                    expect(System.in.read() == 'x', "resume load");
                }
            } catch (Exception e) { throw new AssertionError(e); }
            if (crashLoad) Runtime.getRuntime().halt(0);
            if (fail) throw new UnsatisfiedLinkError("missing library");
            return abi;
        }
        void state(String expected) {
            String actual = DLanesBridge.state();
            expect(expected.equals(actual), "expected " + expected + ", got " + actual + ", loads " + loads);
        }
    }

    private static void switchesAndPaths() throws Exception {
        for (String pkg : new String[] {"com.google.android.projection.sink", "com.daudio.app.dipo",
                                        "com.tcc.iap2server", PKG}) {
            Fixture f = new Fixture(pkg);
            for (String name : new String[] {"D.off", "D.off.safemode", "DLanes.off"}) {
                File flag = new File(f.control, name);
                put(flag, "");
                f.state("off");
                expect(f.loads == 0 && f.dir.list().length == 0, name);
                expect(flag.delete(), name);
            }
            f.state("on");
            expect(!f.marker("loading").exists() && f.loads == 1, "ABI returned");
            String role = pkg.equals(PKG) ? "navi" : pkg.endsWith("sink") ? "gpm"
                    : pkg.endsWith("dipo") ? "dipo" : "iap2";
            expect(("sys.danpung.d.lanes." + role).equals(f.reportedKey) && "on".equals(f.reportedState)
                    && f.reports == 3, "exact process, no repeated reports for an unchanged state");
            File live = new File(f.control, "DLanes.off");
            put(live, "");
            f.state("off");
            expect("off".equals(f.reportedState), "disabled is visible");
            expect(live.delete(), "live on");
            f.state("on");
            expect(f.loads == 1 && get(f.marker("starts")).equals("boot-a 100 1\n"), "no reload");
        }
        Fixture f = new Fixture(PKG);
        Fixture disabled = new Fixture(PKG);
        disabled.denyReport = true;
        disabled.state("on");
        Fixture missing = new Fixture(PKG);
        missing.fail = true;
        missing.state("absent");
        expect("absent".equals(missing.reportedState), "load failure is visible");
        Fixture blocked = new Fixture(PKG);
        put(blocked.marker("starts"), BOOT + " 1 3\n");
        blocked.state("fused");
        expect("fused".equals(blocked.reportedState), "blocked startup is visible");
        for (String process : new String[] {PKG + ".fake", " " + PKG, "bogus\0" + PKG, "../" + PKG}) {
            put(f.cmd, process);
            f.restart();
            f.state("absent");
            expect(f.dir.list().length == 0 && f.loads == 0, "package");
        }
        put(f.cmd, PKG);
        expect(f.dir.delete() && f.dir.getParentFile().delete(), "remove the package directory");
        f.restart();
        f.state("absent");
        expect(f.loads == 0 && !f.dir.exists() && !f.dir.getParentFile().exists(), "missing package directory");
        cp36FilesDir();
    }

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

    /** CP36: 네 앱 모두 /data/data/<pkg>만 있고 files/가 없을 때 한 단계 0700 files/를 만들어 적재한다. */
    private static void cp36FilesDir() throws Exception {
        for (String pkg : new String[] {"com.google.android.projection.sink", "com.daudio.app.dipo",
                                        "com.tcc.iap2server", PKG}) {
            Fixture f = new Fixture(pkg);
            expect(f.dir.delete(), "cp36: start without files/");
            f.restart();
            f.state("on");
            expect(f.dir.isDirectory() && f.loads == 1 && get(f.marker("starts")).equals("boot-a 100 1\n"),
                    "cp36: " + pkg + " creates files/ and loads");
            if (posix()) expect(Files.getPosixFilePermissions(f.dir.toPath()).equals(
                    java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")), "cp36: " + pkg + " files/ is 0700");
        }
        for (String name : new String[] {"D.off", "D.off.safemode", "DLanes.off"}) {
            Fixture off = new Fixture(PKG);
            expect(off.dir.delete(), "cp36: off start");
            put(new File(off.control, name), "");
            off.restart();
            off.state("off");
            expect(!off.dir.exists() && off.loads == 0, "cp36: " + name + " leaves the package directory untouched");
        }
        Fixture other = new Fixture(PKG);
        expect(other.dir.delete(), "cp36: other start");
        put(other.cmd, "com.android.settings");
        other.restart();
        other.state("absent");
        expect(!other.dir.exists() && other.loads == 0, "cp36: an unlisted process never creates files/");

        Fixture plain = new Fixture(PKG);
        expect(plain.dir.delete(), "cp36: plain start");
        put(plain.dir, "not a directory");
        plain.restart();
        plain.state("absent");
        expect(plain.dir.isFile() && plain.loads == 0, "cp36: a regular file named files is refused");

        Fixture linked = new Fixture(PKG);
        File outside = new File(linked.data, "outside");
        expect(outside.mkdir() && linked.dir.delete(), "cp36: link start");
        if (link(linked.dir, outside)) {
            linked.restart();
            linked.state("absent");
            expect(linked.loads == 0 && outside.list().length == 0, "cp36: a symlinked files/ is refused");
            Fixture up = new Fixture(PKG);
            File pkg = up.dir.getParentFile(), moved = new File(up.data, "moved");
            expect(up.dir.delete() && pkg.renameTo(moved) && link(pkg, moved), "cp36: parent link");
            up.restart();
            up.state("absent");
            expect(up.loads == 0 && moved.list().length == 0, "cp36: a symlinked package directory is refused");
            Fixture dangling = new Fixture(PKG);
            File nowhere = new File(dangling.dir.getParentFile(), "nowhere");
            expect(dangling.dir.delete() && link(dangling.dir, nowhere), "cp36: dangling link");
            dangling.restart();
            dangling.state("absent");
            expect(dangling.loads == 0 && !nowhere.exists() && Files.isSymbolicLink(dangling.dir.toPath()),
                    "cp36: a dangling files/ link is neither followed nor replaced");
        } else {
            System.out.println("cp36: symbolic links unavailable on this host, link cases not run");
        }
    }

    private static void loadsAndWindow() throws Exception {
        Fixture f = new Fixture(PKG);
        put(f.marker("loading"), "v=1 boot=boot-a\n");
        f.state("fused");
        expect(f.loads == 0, "load crashed this boot");
        put(f.id, "boot-b\n");
        f.restart();
        f.state("on");
        expect(!f.marker("loading").exists(), "previous boot");
        f.advance(600000L);
        f.restart();
        f.state("on");
        expect(get(f.marker("starts")).equals("boot-b 600100 1\n"), "window boundary");
        f.advance(1);
        f.restart();
        f.state("on");
        f.advance(599998L);
        f.restart();
        f.state("fused");
        expect(f.loads == 3 && get(f.marker("starts")).equals("boot-b 600100 3\n"), "third start");
        f.advance(600001L);
        f.restart();
        f.state("fused");
        put(f.id, "boot-c");
        f.restart();
        f.state("on");

        // Java Throwable 및 잘못된 ABI는 네이티브 프로세스 급사가 아니므로 d_lanes.loading을 반드시 지운다.
        f = new Fixture(PKG);
        f.fail = true;
        f.state("absent");
        expect(!f.marker("loading").exists(), "load Throwable clears loading");
        expect(DLanesBridge.aaStepHint(7, 1, 0) == 0, "load Throwable");
        f = new Fixture(PKG);
        f.abi = 1;
        f.state("absent");
        expect(!f.marker("loading").exists(), "wrong ABI clears loading");

        // 네이티브 dlopen/JNI_OnLoad 중 프로세스 급사는 d_lanes.loading을 남겨 다음 프로세스를 fused 처리한다.
        f = new Fixture(PKG);
        runChild(new String[] {"records", f.control.getParent(), PKG, "fail", "absent"}, "native crash");
        expect(get(f.marker("loading")).equals("v=1 boot=boot-a\n"), "native crash leaves loading");
        f.restart();
        f.state("fused");
        expect(f.loads == 0, "fused after native crash");

        f = new Fixture(PKG);
        // 모의 ABI 조회만 성공한다. JNI가 없으면 새 힌트를 발행할 수 없다.
        expect(DLanesBridge.aaStepHint(7, 1, 0) == 0, "native Throwable");
        f.state("absent");
        f = new Fixture(PKG);
        byte[] src = new byte[81], out = new byte[81];
        src[0] = (byte) 0xf1;
        src[1] = 1;
        expect(!DLanesBridge.encodeLane(src, 0, 1, 0x111, 0) && src[19] == 0, "encode Throwable");
        f.state("absent");
        f = new Fixture(PKG);
        expect(DLanesBridge.recolourFrame(src, 1, 0, true, out) == -1 && out[3] == 0, "colour Throwable");
        f.state("absent");
    }

    private static void sessions() throws Exception {
        Fixture f = new Fixture(PKG);
        DLanesBridge.sessionStart();
        DLanesBridge.sessionStart();
        expect(get(f.marker("sess_guard")).equals("boot-a 1 100\n"), "session start once");
        f.advance(4999);
        DLanesBridge.sessionHealthy();
        expect(f.marker("sess_guard").isFile(), "early heartbeat");
        f.advance(1);
        DLanesBridge.sessionHealthy();
        expect(!f.marker("sess_guard").exists(), "healthy");
        DLanesBridge.sessionStart();
        expect(!f.marker("sess_guard").exists(), "ongoing healthy session");
        DLanesBridge.sessionEnd();
        DLanesBridge.sessionStart();
        DLanesBridge.sessionEnd();
        expect(!f.marker("sess_guard").exists(), "clean end");

        // 5초 생존 타이머는 wall/uptime 역전·점프와 무관하게 단조 시계(monoMs)만 따른다.
        f.clock = 5000L;
        f.mono = 20000L;
        DLanesBridge.sessionStart();
        expect(get(f.marker("sess_guard")).equals("boot-a 1 5000\n"), "wall timestamp preserved on disk");
        f.clock = 999999L; // wall 시계가 1000초 앞으로 점프해도 단조 시계 0 ms면 조기 해제 금지
        DLanesBridge.sessionHealthy();
        expect(f.marker("sess_guard").isFile(), "wall forward jump does not clear early");
        f.clock = 10L;     // wall 시계가 역전되어도 단조 시계 4999 ms면 유지, 5000 ms면 해제
        f.mono = 24999L;
        DLanesBridge.sessionHealthy();
        expect(f.marker("sess_guard").isFile(), "mono 4999 ms keeps guard");
        f.mono = 25000L;
        DLanesBridge.sessionHealthy();
        expect(!f.marker("sess_guard").exists(), "mono 5000 ms clears guard despite wall jump");
        DLanesBridge.sessionEnd();
        f.clock = 5100L;
        f.mono = 25100L;

        DLanesBridge.sessionStart();
        f.restart();
        DLanesBridge.sessionStart();
        expect(get(f.marker("sess_guard")).equals("boot-a 2 5100\n"), "second unclean start");
        f.restart();
        f.state("fused");
        expect(f.loads == 2, "unclean session at process start");
        f = new Fixture(PKG);
        f.state("on");
        put(f.marker("sess_guard"), "boot-a 2 0\n");
        DLanesBridge.sessionStart();
        f.state("fused");

        DLanesBridge.Platform device = new DLanesBridge.Platform();
        device.proc = f.proc;
        put(new File(f.proc, "uptime"), "7.125 0.0\n");
        expect(device.now() == 7125L, "uptime");
        put(new File(f.proc, "uptime"), "malformed\n");
        long before = System.nanoTime() / 1000000L;
        long fallback = device.now();
        expect(fallback >= before && fallback <= System.nanoTime() / 1000000L, "monotonic fallback");
    }

    private static void hotPathRecoveryAndResilience() throws Exception {
        // 1. !libraryPresent() -> 기록 0건 absent -> 마운트 후 자동 복구 (즉시 및 핫패스 1초 스로틀).
        Fixture f = new Fixture(PKG);
        f.libPresent = false;
        f.state("absent");
        expect(f.dir.list().length == 0 && f.loads == 0 && f.libChecks == 1, "absent writes nothing");
        f.clearCounts();
        f.mono += 999L;
        expect(DLanesBridge.aaStepHint(7, 1, 0) == 0, "absent hot path");
        expect(f.vfsChecks == 0 && f.libChecks == 0 && f.loads == 0, "absent hot path 0 VFS < 1000 ms");
        f.libPresent = true;
        // 1000 ms 이전 핫패스는 여전히 0 VFS 스로틀 유지.
        expect(!DLanesBridge.hotEnabledForTest() && f.vfsChecks == 0 && f.libChecks == 0, "absent throttled");
        // 1000 ms 경과 시 핫패스가 자동 재초기화하여 on 복구.
        f.mono += 1L;
        expect(DLanesBridge.hotEnabledForTest() && f.loads == 1, "post-mount hot recovery");
        f.state("on");

        // 즉시 복구: state()와 sessionStart()는 1000 ms를 기다리지 않고 마운트 직후 on으로 복구한다.
        f = new Fixture(PKG);
        f.libPresent = false;
        f.state("absent");
        expect(f.dir.list().length == 0, "no records before mount");
        f.libPresent = true;
        f.state("on");
        expect(f.loads == 1, "immediate state() recovery after mount");

        f = new Fixture(PKG);
        f.libPresent = false;
        f.state("absent");
        f.libPresent = true;
        DLanesBridge.sessionStart();
        expect(f.loads == 1 && f.marker("sess_guard").isFile(), "immediate sessionStart() recovery after mount");
        DLanesBridge.sessionEnd();

        // 2. 핫패스 loaded && on: < 1000 ms 0 VFS, >= 1000 ms *.off* 3개만 확인(starts/sess_guard 미판독).
        f = new Fixture(PKG);
        f.state("on");
        f.clearCounts();
        File offFlag = new File(f.control, "DLanes.off");
        put(offFlag, "");
        put(f.marker("starts"), "boot-a 100 3\n");
        put(f.marker("sess_guard"), "corrupt-record\n");
        for (int dt = 0; dt < 1000; dt += 111) {
            f.mono = 100L + dt;
            expect(DLanesBridge.hotEnabledForTest(), "hot on within 1000 ms");
        }
        expect(f.vfsChecks == 0 && f.libChecks == 0, "0 VFS within 1000 ms hot path");
        expect(offFlag.delete(), "remove off before 1000 ms tick");
        f.mono = 1100L;
        expect(DLanesBridge.hotEnabledForTest(), "hot >= 1000 ms ignores starts/sess_guard");
        expect(f.vfsChecks == 3 && f.libChecks == 0, "hot >= 1000 ms checks only 3 *.off* flags");

        // 킬스위치 활성화 -> 1000 ms 후 off 전환 -> 제거 후 1000 ms 스로틀 뒤 on 복구.
        put(f.marker("starts"), "boot-a 100 1\n");
        expect(f.marker("sess_guard").delete(), "clean sess_guard");
        put(offFlag, "");
        f.clearCounts();
        f.mono = 2100L;
        expect(!DLanesBridge.hotEnabledForTest(), "hot observes off at 1000 ms");
        expect(offFlag.delete(), "clear off flag");
        f.clearCounts();
        f.mono = 3099L;
        expect(!DLanesBridge.hotEnabledForTest() && f.vfsChecks == 0, "off hot throttled 0 VFS");
        f.mono = 3100L;
        expect(DLanesBridge.hotEnabledForTest() && f.loads == 1, "off -> on hot recovery without reload");

        // 3. d-reset 복구: loaded == true + fused -> 마커 삭제 후 on 복구(재적재 없음).
        put(f.marker("starts"), "boot-a 100 3\n");
        f.state("fused");
        expect(f.marker("starts").delete(), "d-reset deletes starts");
        f.clearCounts();
        f.mono += 999L;
        expect(!DLanesBridge.hotEnabledForTest() && f.vfsChecks == 0, "fused hot throttled 0 VFS");
        f.mono += 1L;
        expect(DLanesBridge.hotEnabledForTest() && f.loads == 1, "loaded fused -> on hot recovery");

        // d-reset 즉시 복구 (state()): loaded == false + fused -> 마커 삭제 후 즉시 initialize() -> on.
        f = new Fixture(PKG);
        put(f.marker("loading"), "v=1 boot=boot-a\n");
        f.state("fused");
        expect(f.loads == 0, "unloaded fused");
        expect(f.marker("loading").delete(), "d-reset deletes loading");
        f.state("on");
        expect(f.loads == 1, "unloaded fused -> on immediate recovery");

        // 4. Astra P1: loaded == true 이후 가드 파일 I/O 예외는 절대 absent(nativeFailed)로 강등하지 않는다.
        f = new Fixture(PKG);
        f.state("on");
        f.failReplace = true;
        DLanesBridge.sessionStart();
        f.state("on");
        expect(DLanesBridge.hotEnabledForTest(), "on preserved after sessionStart replace IOException");
        f.failReplace = false;

        // diskFused() 판독 중 일시적 손상/IOException이 나도 loaded == true이면 on 유지.
        put(f.marker("starts"), "boot-a bad\n");
        f.state("on");
        put(f.marker("starts"), "boot-a 100 1\n");

        // sessionHealthy() 및 sessionEnd() 중 과대 레코드 IOException이 나도 on 유지.
        DLanesBridge.sessionStart();
        expect(f.marker("sess_guard").isFile(), "session started");
        StringBuilder huge = new StringBuilder();
        for (int i = 0; i < 300; i++) huge.append('x');
        put(f.marker("sess_guard"), huge.toString());
        f.advance(5000L);
        DLanesBridge.sessionHealthy();
        f.state("on");
        DLanesBridge.sessionEnd();
        f.state("on");
        expect(f.marker("sess_guard").delete(), "cleanup huge guard");

        // 동시 삭제로 sess_guard가 이미 없어도 sessionEnd()는 정상 완료하고 on 유지.
        DLanesBridge.sessionStart();
        expect(f.marker("sess_guard").delete(), "concurrent delete before sessionEnd");
        DLanesBridge.sessionEnd();
        f.state("on");
    }

    private static void runChild(String[] childArgs, String label) throws Exception {
        File java = new File(new File(System.getProperty("java.home"), "bin"),
                             File.separatorChar == '\\' ? "java.exe" : "java");
        String[] cmd = new String[4 + childArgs.length];
        cmd[0] = java.toString();
        cmd[1] = "-cp";
        cmd[2] = System.getProperty("java.class.path");
        cmd[3] = HostDLanesFuseTest.class.getName();
        System.arraycopy(childArgs, 0, cmd, 4, childArgs.length);
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        try {
            expect(p.waitFor(20, TimeUnit.SECONDS), "child timeout " + label);
            BufferedReader lines = new BufferedReader(new InputStreamReader(p.getInputStream(), "UTF-8"));
            StringBuilder detail = new StringBuilder();
            try {
                String line;
                while ((line = lines.readLine()) != null) detail.append(line).append('\n');
            } finally {
                lines.close();
            }
            expect(p.exitValue() == 0, "child " + label + " " + detail);
        } finally {
            p.destroy();
        }
    }

    private static void childState(Fixture f, long now, String expected) throws Exception {
        runChild(new String[] {"child", f.control.getParent(), Long.toString(now), expected}, expected);
    }

    private static void sharedBootLatch() throws Exception {
        Fixture f = new Fixture(PKG);
        f.state("on");
        // 이전 프로세스가 비정상 종료한 뒤 현재 프로세스가 두 번째 세션에 들어간다.
        put(f.marker("sess_guard"), "boot-a 1 99\n");
        DLanesBridge.sessionStart();
        childState(f, 101, "fused");
        expect(get(f.marker("sess_guard")).equals("boot-a 2 0\n"), "session fuse persisted");
        DLanesBridge.sessionEnd();
        expect(get(f.marker("sess_guard")).equals("boot-a 2 0\n"), "peer cannot clear boot latch");
        f.state("fused");
        childState(f, 700101, "fused");
        put(f.id, "boot-b\n");
        childState(f, 100, "on");

        f = new Fixture(PKG);
        f.state("on");
        childState(f, 101, "on");
        childState(f, 102, "fused");
        f.state("fused");
        expect(get(f.marker("starts")).equals("boot-a 100 3\n"), "loaded peer observes starts fuse");
    }

    private static void healthWorker() throws Exception {
        Fixture f = new Fixture(PKG);
        f.clock = 3030L;
        f.mono = 3030L;
        f.initialWait = new CountDownLatch(1);
        f.earlyWake = new CountDownLatch(1);
        f.watchTick = 0;
        DLanesBridge.sessionStart();
        expect(f.initialWait.await(2, TimeUnit.SECONDS), "timer started");
        expect(f.earlyWake.await(8, TimeUnit.SECONDS), "timer reached 4999 ms");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (f.marker("sess_guard").exists() && System.nanoTime() < deadline) Thread.sleep(10);
        expect(!f.marker("sess_guard").exists(), "timer retries remaining millisecond without a callback");
        DLanesBridge.sessionEnd();

        f = new Fixture(PKG);
        f.clock = 0;
        f.mono = 0;
        for (int i = 0; i < 30; i++) {
            DLanesBridge.sessionStart();
            expect(get(f.marker("sess_guard")).equals("boot-a 1 1\n"), "positive active_since at boot");
            DLanesBridge.sessionEnd();
        }
        int workers = 0;
        for (Thread thread : Thread.getAllStackTraces().keySet())
            if (thread.getName().equals("DLanes-health")) workers++;
        expect(workers == 1 && !f.marker("sess_guard").exists(), "one worker after thirty ended sessions");
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 1 && args[0].equals("--cp36")) {
            cp36FilesDir();
            System.out.println("cp36 DLanesBridge files/ 통과");
            return;
        }
        if (args.length == 5 && args[0].equals("records")) {
            Fixture f = new Fixture(args[2], new File(args[1]), false);
            f.pauseLoad = args[3].equals("pause");
            f.crashLoad = args[3].equals("fail");
            if (args[3].equals("session")) DLanesBridge.sessionStart();
            f.state(args[4]);
            return;
        }
        if (args.length == 4 && args[0].equals("child")) {
            Fixture f = new Fixture(PKG, new File(args[1]), false);
            f.clock = Long.parseLong(args[2]);
            f.mono = f.clock;
            f.state(args[3]);
            expect(f.loads == (args[3].equals("on") ? 1 : 0), "child load count");
            return;
        }
        switchesAndPaths();
        loadsAndWindow();
        sessions();
        hotPathRecoveryAndResilience();
        sharedBootLatch();
        healthWorker();
        System.out.println("4앱, 킬스위치 3종, ABI, 핫패스/복구/내성, 적재 창, 세션 및 부트 전환 통과");
    }
}
