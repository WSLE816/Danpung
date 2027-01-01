package kr.danpung.manager;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public final class ManagerBridgeTest {
    private static final String TIMEOUT = "응답이 없습니다. 차량 쪽 작업은 계속될 수 있습니다.\n";
    private static final String READ_ERROR = "출력을 읽지 못했습니다.\n";

    private static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }

    private static void await(CountDownLatch latch) throws InterruptedException {
        check(latch.await(4, TimeUnit.SECONDS), "대기 시간이 초과되었습니다.");
    }

    private static class Job extends Process {
        final CountDownLatch waiting = new CountDownLatch(1);
        final CountDownLatch exited = new CountDownLatch(1);
        final AtomicBoolean destroyed = new AtomicBoolean(false);
        final InputStream output;
        final int code;
        final Runnable onDestroy;

        Job(int code, String text) {
            this(code, new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)), null);
        }

        Job(int code, InputStream output) {
            this(code, output, null);
        }

        Job(int code, InputStream output, Runnable onDestroy) {
            this.code = code;
            this.output = output;
            this.onDestroy = onDestroy;
        }

        @Override public InputStream getInputStream() { return output; }
        @Override public InputStream getErrorStream() { return new ByteArrayInputStream(new byte[0]); }
        @Override public OutputStream getOutputStream() { return new ByteArrayOutputStream(); }
        @Override public int waitFor() throws InterruptedException {
            waiting.countDown();
            exited.await();
            return code;
        }
        @Override public int exitValue() {
            if (exited.getCount() != 0) throw new IllegalThreadStateException();
            return code;
        }
        @Override public void destroy() {
            destroyed.set(true);
            exited.countDown();
            if (onDestroy != null) onDestroy.run();
        }
    }

    private static Job completed(int code, String output) {
        Job job = new Job(code, output);
        job.exited.countDown();
        return job;
    }

    private static void allowlist() {
        check(Bridge.allowedAction("diag wifi"), "USB 동글 조회");
        check(Bridge.allowedAction("demo-guard"), "fixed vehicle demo interlock");
        for (String invalid : Arrays.asList("demo-guard 1", "demo-guard\n", "demo-guard;stop", "demo-guard on"))
            check(!Bridge.allowedAction(invalid), "deny additional demo arguments");
        String digest = new String(new char[64]).replace('\0', 'a');
        for (String valid : Arrays.asList("update 1.0.4.1 " + digest, "update 999.999.999.999 " + digest.replace('a', '9')))
            check(Bridge.allowedAction(valid), "update " + valid);
        for (String invalid : Arrays.asList("update", "update ", "update 1.0.4.1", "update 1.0.4 " + digest, "update 1.0.4.1.2 " + digest,
                "update 1.0.4-r1 " + digest, "update 1000.0.4.1 " + digest, "update 1.0.4.1 " + digest + "a", "update 1.0.4.1 " + digest.substring(1),
                "update 1.0.4.1 " + digest.toUpperCase(java.util.Locale.ROOT), "update 1.0.4.1  " + digest, "update 1.0.4.1 " + digest + "\n",
                "update 1.0.4.1 " + digest + " --accept-risk", "update 1.0.4.1 " + digest + ";d-reset", "update /data/x.zip " + digest,
                "update \u0661.0.4.1 " + digest))
            check(!Bridge.allowedAction(invalid), "reject " + invalid);
        check(Bridge.allowedAction("diag climate"), "read-only seat diagnostics");
        for (String invalid : Arrays.asList("diag climate on", "diag climate\n", "diag climate;dev-off",
                "diag  climate", "diag CLIMATE", "diag climate && set cp_climate on")) {
            check(!Bridge.allowedAction(invalid), "reject malformed climate request");
        }
        for (String invalid : Arrays.asList("diag wifi wlan0", "diag wifi\n", "diag wifi;diag conn",
                "diag wifi on", "diag  wifi", "diag WIFI", "diag wifi && d-reset")) {
            check(!Bridge.allowedAction(invalid), "동글 조회 인자 거부 " + invalid);
        }
        String devices = "권장 사양 미달 · 2×2 이상 필요\nRTL8821CU 계열 · wlan0\nUSB 0BDA:C811 · 드라이버 8821cu"
                + "\n\n권장 사양 충족 · AC1200급 이상\nRTL8812BU 계열 · wlan1\nUSB 0BDA:B812 · 드라이버 88x2bu";
        String payload = "out=" + devices.replace("\n", "\nout=") + "\n";
        check(StatusModel.parse(payload).text().equals(devices + "\n"), "동글별 줄바꿈과 구분 보존");
        // Only the shared switch may change the AA and CarPlay climate requests.
        for (String key : Arrays.asList("cp_climate", "cp_theme", "cp_climate_theme", "cp_keepbt",
                "cp_stability", "aa_climate", "aa_version")) {
            for (String value : Arrays.asList("on", "off", "1.6", "6.1", "default"))
                check(!Bridge.allowedAction("set " + key + " " + value), "internal key exposed " + key);
        }
        check(!Bridge.allowedAction("cp-stability on") && !Bridge.allowedAction("cp-stability off"),
                "stability command exposed");
        String[] publicDefaults = {
            "ar_dist_m 350", "ar_speed off", "ar_low_kmh 30", "ar_low_m 300",
            "ar_high_kmh 80", "ar_high_m 1000", "dist_round off", "log off",
            "switch_autoplay on", "aa_seat_c 18", "aa_dpi 216", "aa_buffer normal",
            "aa_stock_lanes off", "aa_roundabout auto", "warn_guard on", "arrival_hold off",
            "tunnel_guide off", "boot_confirm off", "cp_appearance auto", "media_auto_popup off", "knob_focus off",
            "cp_scale 100", "cp_dock auto", "cp_fps 60", "cp_nav_db 0",
            "music_resume off", "nav_focus off", "aa_split_cc off", "aa_split_dpi auto",
            "cp_demo off", "projection_climate on"
        };
        Set<String> keys = new HashSet<>();
        for (String setting : publicDefaults) {
            check(Bridge.allowedAction("set " + setting), "공개 설정 명령 " + setting);
            keys.add(setting.substring(0, setting.indexOf(' ')));
        }
        check(keys.size() == 31, "set 명령으로 바꾸는 공개 키 31개");
        check(Bridge.allowedAction("set knob_focus on"), "공통 노브 켜기");
        for (String value : Arrays.asList("0", "1", "test", "3", "on extra"))
            check(!Bridge.allowedAction("set knob_focus " + value), "공통 노브 입력 거부 " + value);
        check(Bridge.allowedAction("set projection_climate off"), "공통 공조 끄기");
        for (String value : Arrays.asList("1", "true", "auto", "S2", "on extra", "off\n"))
            check(!Bridge.allowedAction("set projection_climate " + value), "공통 공조 입력 거부 " + value);
        check(!Bridge.allowedAction("set cc_season off") && !Bridge.allowedAction("set cc_smart on"),
                "retired seasonal switches");
        check(Bridge.allowedAction("set aa_stock_lanes on"), "순정 차선 활성화");
        String sha = new String(new char[64]).replace('\0', 'a');
        String draft = "nav-save 0 0 6470 1,8,40,1000,100,1500,12000,1,30,1,-120,80,0";
        for (String a : new String[]{"nav-list", "nav-scan", "nav-off", draft, "nav-set 2 " + sha,
                "nav-import 24 " + sha + " 0 0 6869", "nav-export 3 " + sha + " " + sha,
                "nav-delete 26 " + sha + " 0"}) check(Bridge.allowedAction(a), "allowed " + a);
        for (String a : new String[]{"nav-delete 3", "nav-import 0 /a.toml", "nav-set 27 " + sha,
                "nav-save 0 0 aba 0", draft + " 1", draft + ";id", draft + "\n", "nav-scan /storage/usb0",
                "nav-off && echo", "nav-set 1 " + sha + "0", "nav-list; echo hi"})
            check(!Bridge.allowedAction(a), "invalid input " + a);
        check(Bridge.allowedAction("set aa_stock_lanes estimate"), "추천 차선 추정");
        check(Bridge.allowedAction("set aa_roundabout auto") && Bridge.allowedAction("set aa_roundabout cw")
                && Bridge.allowedAction("set aa_roundabout ccw") && !Bridge.allowedAction("set aa_roundabout left"), "회전교차로");
        check(Bridge.allowedAction("set arrival_hold on") && Bridge.allowedAction("set warn_guard off") && Bridge.allowedAction("set boot_confirm on"), "공통 옵션");
        check(!Bridge.allowedAction("set aa_stock_lanes 1"), "숫자 입력 거부");
        check(!Bridge.allowedAction("set aa_stock_lanes off extra"), "추가 인자 거부");
        check(!Bridge.allowedAction("set always_lanes on"), "은퇴한 무안내 차선 명령 거부");
        check(!Bridge.allowedAction("set always_lanes off"), "은퇴한 무안내 차선 명령 거부");
        check(StatusModel.parse("aa_stock_lanes=on\n").on("aa_stock_lanes"), "순정 차선 설정 표시");
        check(!StatusModel.parse("aa_version=6.1\n").on("aa_stock_lanes"), "기존 설정 기본값");
        for (String module : Arrays.asList("D", "DCore", "DCorectl", "DHealth", "DLogd",
                "DClimate", "DCarPlay", "DLanes", "DAA")) {
            for (String state : Arrays.asList("on", "off")) {
                check(Bridge.allowedAction("d-set " + module + " " + state), module + " " + state);
            }
        }
        check(!Bridge.allowedAction("light-test on 10") && !Bridge.allowedAction("light-test auto"),
                "deny unknown light-test commands");
        for (String action : Arrays.asList("d-reset", "light-test on", "light-test off",
                "ui-state", "job-status", "set cp_appearance dark", "set log on", "stop",
                "set cp_scale 85", "set cp_scale 92", "set cp_scale 100", "set cp_scale 108", "set cp_scale 115",
                "set cp_dock auto", "set cp_dock bottom", "set cp_dock left",
                "set cp_fps 60", "set cp_fps 30",
                "set cp_nav_db 0", "set cp_nav_db 3", "set cp_nav_db 6", "set cp_nav_db 9", "set cp_nav_db 12")) {
            check(Bridge.allowedAction(action), action);
        }
        for (String action : Arrays.asList(null, "", "D-reset", "d-reset on", "set detail_log on", "set detail_log off",
                "cp-stability auto", "cp-stability off extra", "set cp_stability off",
                "d-set DCorectl On", "d-set d on", "d-set DCoreCtl off", "d-set DProbe on",
                "d-set dhealth on", "d-set DHealth On", "d-set DHealth\ton", "d-set DHealth off extra",
                "d-set  D on", "d-set DClimate\ton", "d-set D on\n", "d-set D on;d-reset",
                "d-set D on && d-reset", "set cp_theme auto", "set cp_theme 'on'",
                "set cp_theme $(d-reset)", "set cp_theme off extra", "d-reset\u0000",
                "set cp_scale 105", "set cp_scale 80", "set cp_dock right", "set cp_dock top",
                "set cp_fps 120", "set cp_fps 24", "set cp_nav_db 15", "set cp_nav_db -3",
                "set cp_vehicle on", "set cp_vehicle off", "set cp_vehicle 0", "set cp_vehicle 1",
                "set cp_climate_theme 1", "set cp_climate_theme auto", "set cp_climate_theme on extra",
                "d-reset" + new String(new char[74]).replace('\u0000', ' '))) {
            check(!Bridge.allowedAction(action), "잘못된 명령이 승인됐습니다: " + action);
        }
    }

    private static void latency() throws Exception {
        long[] delays = new long[7];
        for (int i = 0; i < delays.length; i++) {
            Job job = new Job(0, "version=27\n");
            Bridge bridge = new Bridge(action -> job, 5000);
            CountDownLatch callback = new CountDownLatch(1);
            long[] callbackAt = new long[1];
            check(bridge.run("ui-state", (action, code, text) -> {
                callbackAt[0] = System.nanoTime();
                check(code == 0 && "version=27\n".equals(text), "종료 코드 또는 출력 손실");
                callback.countDown();
            }), "ui-state 요청 거절");
            await(job.waiting);
            long exitAt = System.nanoTime();
            job.exited.countDown();
            await(callback);
            delays[i] = callbackAt[0] - exitAt;
        }
        Arrays.sort(delays);
        long median = delays[delays.length / 2];
        System.out.println("exit_to_callback_median_ns=" + median + " samples=" + delays.length);
        check(median < TimeUnit.MILLISECONDS.toNanos(40), "종료 뒤 콜백 지연 " + median + " ns");
    }

    private static void drain() throws Exception {
        PipedInputStream pipe = new PipedInputStream();
        Job job = new Job(0, pipe);
        CountDownLatch callback = new CountDownLatch(1);
        String[] reply = new String[1];
        try (PipedOutputStream writer = new PipedOutputStream(pipe)) {
            Bridge bridge = new Bridge(action -> job, 5000);
            check(bridge.run("ui-state", (action, code, text) -> {
                reply[0] = text;
                callback.countDown();
            }), "ui-state 요청 거절");
            await(job.waiting);
            job.exited.countDown();
            check(!callback.await(80, TimeUnit.MILLISECONDS), "출력 판독보다 먼저 반환");
            writer.write("late-output".getBytes(StandardCharsets.UTF_8));
        }
        await(callback);
        check("late-output".equals(reply[0]), "종료 뒤 도착한 출력 손실");
    }

    private static void timeout() throws Exception {
        String java = new File(System.getProperty("java.home"), "bin/java").getPath();
        Process child = new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"),
                ManagerBridgeTest.class.getName(), "child").redirectErrorStream(true).start();
        try {
            check(child.getInputStream().read() == 'R', "시험 자식 JVM 시작 실패");
            Bridge bridge = new Bridge(action -> child, 60);
            CountDownLatch callback = new CountDownLatch(1);
            check(bridge.run("ui-state", (action, code, text) -> {
                check(code == -1 && text.contains(TIMEOUT), "타임아웃 종료 코드/안내문 " + code + " " + text);
                callback.countDown();
            }), "ui-state 요청 거절");
            await(callback);
            check(!bridge.busy(), "타임아웃 후 busy 잔류");
            check(child.waitFor(2, TimeUnit.SECONDS), "타임아웃 후 실제 자식 프로세스 잔류");
            Bridge.Timing[] rows = Bridge.timingSnapshot();
            check(rows.length == 1 && rows[0].exitCode == -1
                    && rows[0].elapsedNanos >= TimeUnit.MILLISECONDS.toNanos(50), "타임아웃 계측 누락");
        } finally {
            child.destroyForcibly();
            child.waitFor();
        }
    }

    private static void batch() throws Exception {
        List<String> started = new ArrayList<>();
        Bridge bridge = new Bridge(action -> {
            started.add(action);
            return completed(started.size() == 2 ? 7 : 0, action);
        }, 5000);
        List<String> actions = Arrays.asList("ui-state", "d-reset", "job-status");
        CountDownLatch callback = new CountDownLatch(1);
        check(!bridge.runBatch(Arrays.asList("ui-state", "unknown"), (a, n, f, c, t) -> {
            throw new AssertionError("거부한 배치에 콜백 발생");
        }), "배치 사전 검증 실패");
        check(started.isEmpty() && Bridge.timingSnapshot().length == 0, "거부한 배치가 실행됐습니다.");
        check(bridge.runBatch(actions, (applied, total, failed, code, output) -> {
            check(applied == 1 && total == 3 && "d-reset".equals(failed) && code == 7, "배치 실패 전파");
            check("ui-state\nd-reset".equals(output), "배치 출력 손실");
            callback.countDown();
        }), "배치 요청 거절");
        await(callback);
        check(started.equals(actions.subList(0, 2)) && !bridge.busy(), "실패 이후 명령 실행");
        check(Bridge.timingSnapshot().length == 2, "실제 실행한 배치 명령 수");
    }

    private static void ring() {
        AtomicInteger issued = new AtomicInteger();
        Bridge bridge = new Bridge(action -> completed(issued.getAndIncrement(), "fixture-output"), 5000);
        for (int i = 0; i < 70; i++) {
            String action = i % 2 == 0 ? "set cp_scale 100" : "mark 1 9999";
            check(bridge.execute(action, new StringBuilder()) == i, "종료 코드 " + i);
        }
        Bridge.Timing[] rows = Bridge.timingSnapshot();
        check(rows.length == 64, "링 크기");
        for (int i = 0; i < rows.length; i++) {
            int code = i + 6;
            check(rows[i].exitCode == code && rows[i].elapsedNanos > 0, "덮어쓰기 순서 " + code);
            check((code % 2 == 0 ? "set" : "mark").equals(rows[i].actionKind), "가변 인자 노출");
        }
        StringBuilder out = new StringBuilder();
        check(bridge.execute("private-fixture", out) == -1 && issued.get() == 70, "거부한 명령 실행");
        Bridge.Timing[] after = Bridge.timingSnapshot();
        check(after.length == 64 && after[0].exitCode == 7
                && after[63].exitCode == -1 && "rejected".equals(after[63].actionKind), "거부 원문 노출");
        check(rows[0].exitCode == 6 && rows[63].exitCode == 69, "이전 스냅샷 내용 변경");
    }

    private static void concurrent() throws Exception {
        ExecutorService workers = Executors.newFixedThreadPool(4);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> results = new ArrayList<>();
        try {
            for (int i = 0; i < 4; i++) {
                AtomicInteger nextCode = new AtomicInteger(i * 16);
                Bridge bridge = new Bridge(action -> completed(nextCode.getAndIncrement(), ""), 5000);
                results.add(workers.submit(() -> {
                    await(start);
                    for (int j = 0; j < 16; j++) {
                        bridge.execute("diag health", new StringBuilder());
                        Set<Integer> seen = new HashSet<>();
                        for (Bridge.Timing row : Bridge.timingSnapshot()) {
                            check("diag".equals(row.actionKind) && row.elapsedNanos > 0, "불완전한 표본");
                            check(seen.add(row.exitCode), "중복 표본 " + row.exitCode);
                        }
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> result : results) result.get(10, TimeUnit.SECONDS);
            Set<Integer> codes = new HashSet<>();
            for (Bridge.Timing row : Bridge.timingSnapshot()) codes.add(row.exitCode);
            for (int code = 0; code < 64; code++) check(codes.contains(code), "누락 표본 " + code);
        } finally {
            workers.shutdownNow();
        }
    }

    /** Blocking InputStream that optionally emits a prefix, then blocks until closed/interrupted and throws IOException. */
    private static final class ThrowOnCloseStream extends InputStream {
        private final byte[] prefix;
        private int pos;
        final CountDownLatch enteredBlock = new CountDownLatch(1);
        final CountDownLatch threw = new CountDownLatch(1);
        private final CountDownLatch closed = new CountDownLatch(1);

        ThrowOnCloseStream(String prefixText) {
            this.prefix = prefixText == null ? new byte[0] : prefixText.getBytes(StandardCharsets.UTF_8);
        }

        void triggerClose() {
            closed.countDown();
        }

        @Override public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n < 0 ? -1 : (one[0] & 0xff);
        }

        @Override public int read(byte[] b, int off, int len) throws IOException {
            if (pos < prefix.length) {
                int n = Math.min(len, prefix.length - pos);
                System.arraycopy(prefix, pos, b, off, n);
                pos += n;
                return n;
            }
            enteredBlock.countDown();
            try {
                closed.await();
            } catch (InterruptedException interrupted) {
                // Fall through and throw IOException as a closed pipe would.
            }
            threw.countDown();
            throw new IOException("stream closed during teardown");
        }

        @Override public void close() {
            closed.countDown();
        }
    }

    private static void deadlineBudget() throws Exception {
        // 1. Overflow-safe System.nanoTime() wraparound math
        check(Bridge.remainingNanos(Long.MAX_VALUE - 50_000_000L, Long.MIN_VALUE + 10_000_000L, 120_000_000L) == 59_999_999L,
                "nanoTime wraparound remaining mismatch");
        check(Bridge.remainingNanos(Long.MAX_VALUE - 50_000_000L, Long.MIN_VALUE + 80_000_000L, 120_000_000L) == -10_000_001L,
                "nanoTime wraparound expired mismatch");
        check(Bridge.remainingNanos(1000L, 1000L, 0L) == 0L, "zero budget");
        check(Bridge.remainingNanos(1000L, 2000L, 500L) == -500L, "expired budget");

        // 2. Fast-exiting child leaving stdout pipe open (simulating grandchild holding fd 1) must stay within timeoutMs
        PipedInputStream openPipe = new PipedInputStream();
        try (PipedOutputStream openWriter = new PipedOutputStream(openPipe)) {
            openWriter.write("early-ok\n".getBytes(StandardCharsets.UTF_8));
            openWriter.flush();
            Job fastExit = new Job(0, openPipe);
            fastExit.exited.countDown();
            Bridge bridge = new Bridge(action -> fastExit, 150);
            StringBuilder out = new StringBuilder();
            long t0 = System.nanoTime();
            int code = bridge.execute("ui-state", out);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            check(code == 0, "fast-exit code " + code);
            check("early-ok\n".equals(out.toString()), "fast-exit output=" + out);
            check(!out.toString().contains(READ_ERROR), "unexpected read error on open stdout");
            check(elapsedMs < 600, "reader.join overshot timeoutMs budget: " + elapsedMs + "ms");
            check(fastExit.destroyed.get(), "process.destroy() not called after drain budget");
        }

        // 3. Zero/expired remaining budget after exit.get MUST NOT hit Thread.join(0) infinite wait
        PipedInputStream zeroPipe = new PipedInputStream();
        try (PipedOutputStream zeroWriter = new PipedOutputStream(zeroPipe)) {
            Job expiredExit = new Job(0, zeroPipe) {
                @Override public int waitFor() throws InterruptedException {
                    waiting.countDown();
                    Thread.sleep(70);
                    exited.countDown();
                    return code;
                }
            };
            Bridge bridge = new Bridge(action -> {
                try {
                    Thread.sleep(25);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return expiredExit;
            }, 80);
            StringBuilder out = new StringBuilder();
            long t0 = System.nanoTime();
            int code = bridge.execute("ui-state", out);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            check(code == 0 || code == -1, "expired-after-exit code " + code);
            check(!out.toString().contains(READ_ERROR), "read error on zero remaining budget");
            check(elapsedMs < 500, "Thread.join(0) trap or overshoot: " + elapsedMs + "ms");
        }

        // 4. timeoutMs <= 0 immediately times out without blocking
        Bridge zeroBudget = new Bridge(action -> completed(0, "never"), 0);
        StringBuilder zeroOut = new StringBuilder();
        long z0 = System.nanoTime();
        int zCode = zeroBudget.execute("ui-state", zeroOut);
        long zMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - z0);
        check(zCode == -1 && TIMEOUT.equals(zeroOut.toString()) && zMs < 200,
                "zero timeoutMs failed: code=" + zCode + " ms=" + zMs + " out=" + zeroOut);

        // 5. Real OS child exiting promptly while real grandchild holds stdout open
        if (new File("/bin/sh").canExecute()) {
            Process real = new ProcessBuilder("/bin/sh", "-c",
                    "(sleep 5) & printf 'grandchild-ok\\n'; exit 0")
                    .redirectErrorStream(true).start();
            try {
                Bridge realBridge = new Bridge(action -> real, 180);
                StringBuilder out = new StringBuilder();
                long t0 = System.nanoTime();
                int code = realBridge.execute("ui-state", out);
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
                check(code == 0, "real grandchild exit code " + code);
                check(out.toString().contains("grandchild-ok\n"), "missing grandchild stdout: " + out);
                check(!out.toString().contains(READ_ERROR), "read error on real grandchild stdout: " + out);
                check(elapsedMs < 700, "real grandchild overshot timeoutMs budget: " + elapsedMs + "ms");
            } finally {
                real.destroyForcibly();
            }
        }
    }

    private static void interrupted() throws Exception {
        // 1. Interrupted while waiting in FutureTask.get
        ThrowOnCloseStream stream1 = new ThrowOnCloseStream(null);
        Job hanging = new Job(0, stream1, stream1::triggerClose);
        Bridge bridge1 = new Bridge(action -> hanging, 5000);
        AtomicInteger code1 = new AtomicInteger(99);
        AtomicBoolean flag1 = new AtomicBoolean(false);
        AtomicReference<String> out1 = new AtomicReference<>("");
        CountDownLatch done1 = new CountDownLatch(1);
        Thread worker1 = new Thread(() -> {
            StringBuilder sb = new StringBuilder();
            code1.set(bridge1.execute("ui-state", sb));
            flag1.set(Thread.currentThread().isInterrupted());
            out1.set(sb.toString());
            done1.countDown();
        });
        worker1.start();
        await(hanging.waiting);
        await(stream1.enteredBlock);
        worker1.interrupt();
        await(done1);
        await(stream1.threw);
        check(code1.get() == -1, "interrupted exit.get code " + code1.get());
        check(flag1.get(), "InterruptedException did not restore interrupt flag during exit.get");
        check(hanging.destroyed.get(), "interrupted exit.get did not destroy process");
        check(!out1.get().contains(READ_ERROR), "interrupted exit.get appended read error: " + out1.get());

        // 2. Interrupted while waiting in post-exit reader.join
        ThrowOnCloseStream stream2 = new ThrowOnCloseStream("partial\n");
        Job exited = new Job(0, stream2, stream2::triggerClose);
        exited.exited.countDown();
        Bridge bridge2 = new Bridge(action -> exited, 5000);
        AtomicInteger code2 = new AtomicInteger(99);
        AtomicBoolean flag2 = new AtomicBoolean(false);
        AtomicReference<String> out2 = new AtomicReference<>("");
        CountDownLatch done2 = new CountDownLatch(1);
        Thread worker2 = new Thread(() -> {
            StringBuilder sb = new StringBuilder();
            code2.set(bridge2.execute("ui-state", sb));
            flag2.set(Thread.currentThread().isInterrupted());
            out2.set(sb.toString());
            done2.countDown();
        });
        worker2.start();
        await(stream2.enteredBlock);
        Thread.sleep(25);
        worker2.interrupt();
        await(done2);
        await(stream2.threw);
        check(code2.get() == -1, "interrupted reader.join code " + code2.get());
        check(flag2.get(), "InterruptedException did not restore interrupt flag during reader.join");
        check(exited.destroyed.get(), "interrupted reader.join did not destroy process");
        check(!out2.get().contains(READ_ERROR), "interrupted reader.join appended read error: " + out2.get());
    }

    private static void deterministicCloseOutput() throws Exception {
        // 1. Timeout teardown throwing IOException must NEVER append READ_ERROR
        for (int i = 0; i < 25; i++) {
            ThrowOnCloseStream stream = new ThrowOnCloseStream(null);
            Job hanging = new Job(0, stream, stream::triggerClose);
            Bridge bridge = new Bridge(action -> hanging, 20);
            StringBuilder out = new StringBuilder();
            int code = bridge.execute("ui-state", out);
            await(stream.threw);
            Thread.sleep(2);
            check(code == -1, "iter " + i + " code=" + code);
            check(TIMEOUT.equals(out.toString()), "iter " + i + " unexpected output: " + out);
        }

        // 2. Drain-budget teardown after normal exit throwing IOException must NEVER append READ_ERROR
        for (int i = 0; i < 20; i++) {
            ThrowOnCloseStream stream = new ThrowOnCloseStream("ok\n");
            Job exited = new Job(0, stream, stream::triggerClose);
            exited.exited.countDown();
            Bridge bridge = new Bridge(action -> exited, 25);
            StringBuilder out = new StringBuilder();
            int code = bridge.execute("ui-state", out);
            await(stream.threw);
            Thread.sleep(2);
            check(code == 0, "drain iter " + i + " code=" + code);
            check("ok\n".equals(out.toString()), "drain iter " + i + " unexpected output: " + out);
        }

        // 3. Positive control: unexpected IOException BEFORE close still reports READ_ERROR
        CountDownLatch faulted = new CountDownLatch(1);
        InputStream broken = new InputStream() {
            @Override public int read() throws IOException {
                faulted.countDown();
                throw new IOException("genuine io fault");
            }
        };
        Job job = new Job(0, broken) {
            @Override public int waitFor() throws InterruptedException {
                waiting.countDown();
                faulted.await(2, TimeUnit.SECONDS);
                Thread.sleep(15);
                exited.countDown();
                return 0;
            }
        };
        Bridge bridge = new Bridge(action -> job, 5000);
        StringBuilder out = new StringBuilder();
        int code = bridge.execute("ui-state", out);
        check(code == 0 && out.toString().contains(READ_ERROR),
                "positive control missed genuine IOException: code=" + code + " out=" + out);
    }

    private static void stopStatusModel() {
        check("기록을 종료하는 중...".equals(StatusModel.startText("stop")),
                "startText(stop)=" + StatusModel.startText("stop"));
        check(!StatusModel.startText("stop").contains("USB") && !StatusModel.startText("stop").contains("패턴"),
                "startText(stop) mislabeled");
        check(StatusModel.startText("collect").contains("저장"), "startText(collect)");
        check(StatusModel.startText("pattern a").contains("패턴"), "startText(pattern a)");
        check(StatusModel.startText("pattern check").contains("변속"), "startText(pattern check)");
        check(StatusModel.startText("livepatch-repair").contains("다시 빌드"), "startText(livepatch-repair)");

        String done = "kind=livepatch-repair\njob=done\nrc=0\nout=repair_status=ok\n";
        StatusModel pending = StatusModel.parse(done);
        check(pending.repairNeedsAttention() && pending.jobText().contains("확인 불가"), "unverified rebuild");
        StatusModel missing = StatusModel.parse(done + "repair_status=mismatch\nrepair_live=13/21\n");
        check(missing.repairNeedsAttention() && missing.jobText().contains("13/21")
                && missing.jobText().contains("무결성"), "independent postcheck");
        StatusModel failedOutput = StatusModel.parse(done + "repair_status=mismatch\nrepair_live=21/21\n");
        check(failedOutput.repairNeedsAttention(), "all mounts alone do not verify generated files");
        StatusModel rebuilt = StatusModel.parse(done + "repair_status=ok\nrepair_live=21/21\n");
        check(!rebuilt.repairNeedsAttention() && rebuilt.jobText().contains("확인 21/21"), "rebuild verified");
        for (String invalid : new String[]{"0/0", "22/21", "13/21", "2/+2", "3/3/3", "arbitrary"}) {
            StatusModel refused = StatusModel.parse(done + "repair_status=ok\nrepair_live=" + invalid + "\n");
            check(refused.repairNeedsAttention() && refused.jobText().contains("확인 불가"), "invalid " + invalid);
        }
        check(!StatusModel.parse(done.replace("done", "running")).repairNeedsAttention(), "in progress");
        UiText.select("en", null);
        check(missing.jobText().contains("13/21") && missing.jobText().contains("Integrity"), "mismatch EN");
        check(rebuilt.jobText().contains("Verified"), "rebuilt EN");
        check(StatusModel.parse(done + "repair_status=safe_mode\n").jobText().contains("Safe mode"), "safe EN");
        check(StatusModel.parse(done.replace("rc=0", "rc=1") + "out=패치를 다시 빌드하지 못했습니다.\n")
                .jobText().contains("failed"), "nonzero repair command takes precedence");
        UiText.select("ko", null);

        check("없음".equals(StatusModel.parse("unsaved=0\n").unsavedLabel()), "empty log tile");
        check("있음".equals(StatusModel.parse("unsaved=1\n").unsavedLabel()), "ordinary log tile");
        StatusModel most = StatusModel.parse("unsaved=1\nincidents=20\n");
        check("오류 20건".equals(most.unsavedLabel()), "error log tile");
        check(most.canEraseUnsaved(), "a pending incident is not an active recording");
        UiText.select("en", null);
        check("20 errors".equals(most.unsavedLabel()), "English incident count");
        check("1 error".equals(StatusModel.parse("unsaved=1\nincidents=1\n").unsavedLabel()), "English singular");
        check("Yes".equals(StatusModel.parse("unsaved=1\nincidents=21\n").unsavedLabel()), "bad count");
        StatusModel dropped = StatusModel.parse("unsaved=1\nincidents=2\nincident_links=2\n");
        StatusModel mixed = StatusModel.parse("unsaved=1\nincidents=3\nincident_links=1\n");
        StatusModel lostCP = StatusModel.parse("unsaved=1\nincidents=6\nincident_links=6\nincident_source=cp\n");
        StatusModel lostBoth = StatusModel.parse("unsaved=1\nincidents=20\nincident_links=20\nincident_source=both\n");
        check(lostCP.incidentNotice().contains("CarPlay") && !lostCP.incidentNotice().contains("Android Auto")
            && lostBoth.incidentNotice().contains("phone"), "link message follows DCore source");
        check("2 drops".equals(dropped.unsavedLabel()) && "2 err · 1 drop".equals(mixed.unsavedLabel()), "English drops");
        check(!dropped.incidentNotice().contains("rror") && mixed.incidentNotice().contains("Error"), "English notice");
        StatusModel full = StatusModel.parse("unsaved=1\nincidents=20\nincident_links=19\n");
        StatusModel fullDropped = StatusModel.parse("unsaved=1\nincidents=20\nincident_links=20\n");
        check("1 err · 19 drops".equals(full.unsavedLabel()) && full.incidentNotice().startsWith("All 20 slots are full"),
                "English notice of twenty mixed records");
        UiText.select("ko", null);
        check("끊김 6건".equals(lostCP.unsavedLabel()) && lostCP.incidentNotice().contains("CarPlay 연결")
            && !lostCP.incidentNotice().contains("오류") && lostBoth.incidentNotice().contains("휴대전화"),
            "CP and combined records are retained without blaming the app");
        check("끊김 2건".equals(dropped.unsavedLabel()) && "오류 2 · 끊김 1".equals(mixed.unsavedLabel()), "lost link tile");
        check(!dropped.incidentNotice().contains("오류") && !dropped.recordingLine().contains("오류")
                && dropped.incidentNotice().contains("Android Auto 연결이 끊긴 기록"), "a lost link is not an error");
        check(mixed.incidentNotice().contains("오류 기록") && "오류 기록 보관 중".equals(mixed.recordingLine()),
                "one real error keeps the error text");
        check(most.incidentNotice().contains("오류 기록 20건이 모두 찼습니다"), "twenty errors");
        check("오류 1 · 끊김 19".equals(full.unsavedLabel()) && full.incidentNotice().startsWith("기록 20건이 모두 찼습니다"),
                "twenty mixed records are not twenty errors");
        check(fullDropped.incidentNotice().contains("끊긴 기록 20건이 모두 찼습니다"), "twenty lost links");
        for (String bad : new String[]{"4", "-1", "x", ""}) {
            StatusModel odd = StatusModel.parse("unsaved=1\nincidents=3\nincident_links=" + bad + "\n");
            check("오류 3건".equals(odd.unsavedLabel()) && odd.incidentNotice().contains("오류"), "bad link count " + bad);
        }

        StatusModel stopping = StatusModel.parse("job=running\njob_kind=stop\nrecording=1\nunsaved=1\nbuild=0.9.7-r2\n");
        check("기록 종료 중".equals(stopping.recordingLine()), "recordingLine(stop)=" + stopping.recordingLine());
        check(!stopping.recordingLine().contains("USB") && !stopping.recordingLine().contains("저장"),
                "recordingLine(stop) mislabeled as USB save: " + stopping.recordingLine());
        check(!stopping.canEraseUnsaved(), "canEraseUnsaved must be false while stop job is running");

        StatusModel collecting = StatusModel.parse("job=running\njob_kind=collect\nbuild=0.9.7-r2\n");
        check(collecting.recordingLine().contains("USB에 저장 중"), "recordingLine(collect)");

        check(StatusModel.jobOwnerTab("stop") == StatusModel.TAB_RECORD, "jobOwnerTab(stop)");
        check(StatusModel.actionOwnerTab("stop") == StatusModel.TAB_RECORD, "actionOwnerTab(stop)");
        check(StatusModel.actionOwnerTab("collect") == StatusModel.TAB_RECORD, "actionOwnerTab(collect)");
        check(StatusModel.actionOwnerTab("pattern a") == StatusModel.TAB_DIAG, "actionOwnerTab(pattern a)");
        check(StatusModel.actionOwnerTab("pattern check") == StatusModel.TAB_DIAG, "actionOwnerTab(pattern check)");
        check(StatusModel.actionOwnerTab("livepatch-repair") == StatusModel.TAB_DIAG, "actionOwnerTab(livepatch-repair)");

        StatusModel unreadStop = StatusModel.parse("job=done\njob_kind=stop\njob_unread=1\nbuild=0.9.7-r2\n");
        check(StatusModel.shouldFetchUnreadJob(StatusModel.TAB_RECORD, unreadStop, false, false), "unread stop on RECORD_TAB");
        check(!StatusModel.shouldFetchUnreadJob(StatusModel.TAB_DIAG, unreadStop, false, false), "unread stop on DIAG_TAB");
        check(!StatusModel.shouldFetchUnreadJob(3, unreadStop, false, false), "unread stop on AUTO_TAB");
    }

    /** Simulates Android 4.4.2 KitKat libcore ProcessManager$ProcessInputStream:
     *  read() blocks on pipe without holding this monitor, while close() enters synchronized(this)
     *  before closing the fd and waking read(). If InputStreamReader locked procIn (KitKat Reader.lock = in),
     *  close() would deadlock against read(). */
    private static final class KitKatProcessInputStream extends InputStream {
        private final byte[] prefix;
        private int pos;
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private final CountDownLatch closeSignal = new CountDownLatch(1);
        final CountDownLatch readEntered = new CountDownLatch(1);
        final CountDownLatch closeCompleted = new CountDownLatch(1);
        final CountDownLatch readWoke = new CountDownLatch(1);
        final AtomicBoolean heldMonitorInRead = new AtomicBoolean(false);

        KitKatProcessInputStream(String prefixText) {
            this.prefix = prefixText == null ? new byte[0] : prefixText.getBytes(StandardCharsets.UTF_8);
        }

        @Override public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n < 0 ? -1 : (one[0] & 0xff);
        }

        @Override public int read(byte[] b, int off, int len) throws IOException {
            if (Thread.holdsLock(this)) heldMonitorInRead.set(true);
            if (pos < prefix.length) {
                int n = Math.min(len, prefix.length - pos);
                System.arraycopy(prefix, pos, b, off, n);
                pos += n;
                return n;
            }
            readEntered.countDown();
            while (!closed.get()) {
                try {
                    closeSignal.await();
                } catch (InterruptedException ignored) {
                    // Simulate native pipe read(2) unblocked only by fd close, not Thread.interrupt().
                }
            }
            readWoke.countDown();
            throw new IOException("EBADF");
        }

        @Override public synchronized void close() {
            closed.set(true);
            closeSignal.countDown();
            closeCompleted.countDown();
        }
    }

    /** Pathological InputStream where both read() and close() synchronize on this monitor. */
    private static final class SyncLockedInputStream extends InputStream {
        final CountDownLatch readEntered = new CountDownLatch(1);
        final CountDownLatch releaseRead = new CountDownLatch(1);
        final CountDownLatch closeCompleted = new CountDownLatch(1);

        @Override public synchronized int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n < 0 ? -1 : (one[0] & 0xff);
        }

        @Override public synchronized int read(byte[] b, int off, int len) throws IOException {
            readEntered.countDown();
            while (releaseRead.getCount() > 0) {
                try {
                    releaseRead.await();
                } catch (InterruptedException ignored) {
                    // Stay blocked holding synchronized(this) until explicitly released.
                }
            }
            throw new IOException("sync stream released");
        }

        @Override public synchronized void close() {
            closeCompleted.countDown();
        }
    }

    private static void kitkatMonitorClose() throws Exception {
        // 1. Direct lock-separation proof: Reader.lock (= wrapped) != procIn, and wrapped.close() is a no-op
        // that never contends with synchronized(procIn).
        KitKatProcessInputStream direct = new KitKatProcessInputStream(null);
        InputStream wrapped = Bridge.wrapForReader(direct);
        check(wrapped != null && wrapped != direct, "wrapForReader must return a distinct delegating InputStream");
        CountDownLatch holdingWrapped = new CountDownLatch(1);
        CountDownLatch releaseWrapped = new CountDownLatch(1);
        Thread holder = new Thread(() -> {
            synchronized (wrapped) {
                holdingWrapped.countDown();
                try {
                    releaseWrapped.await(4, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                }
            }
        });
        holder.start();
        try {
            await(holdingWrapped);
            // Holding wrapped's monitor (what KitKat InputStreamReader locks during read) must NOT block direct.close()!
            direct.close();
            await(direct.closeCompleted);
        } finally {
            releaseWrapped.countDown();
            holder.join(4000);
        }
        // Holding direct's monitor must NOT block wrapped.close() (no-op in reader finally).
        CountDownLatch holdingDirect = new CountDownLatch(1);
        CountDownLatch releaseDirect = new CountDownLatch(1);
        Thread directHolder = new Thread(() -> {
            synchronized (direct) {
                holdingDirect.countDown();
                try {
                    releaseDirect.await(4, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                }
            }
        });
        directHolder.start();
        try {
            await(holdingDirect);
            wrapped.close();
        } finally {
            releaseDirect.countDown();
            directHolder.join(4000);
        }

        // 2. End-to-end Bridge simulation: fast-exiting child leaves KitKatProcessInputStream open past drain budget;
        // Bridge closes procIn (which acquires synchronized(procIn)) and wakes read() cleanly within budget.
        KitKatProcessInputStream stream = new KitKatProcessInputStream("kitkat-ok\n");
        Job fastExit = new Job(0, stream);
        fastExit.exited.countDown();
        Bridge bridge = new Bridge(action -> fastExit, 120);
        StringBuilder out = new StringBuilder();
        long t0 = System.nanoTime();
        int code = bridge.execute("ui-state", out);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
        await(stream.closeCompleted);
        await(stream.readWoke);
        check(code == 0, "kitkat monitor close code=" + code);
        check("kitkat-ok\n".equals(out.toString()), "kitkat monitor close output=" + out);
        check(!stream.heldMonitorInRead.get(), "InputStreamReader held procIn monitor during read()");
        check(!out.toString().contains(READ_ERROR), "kitkat monitor close appended read error: " + out);
        check(elapsedMs < 600, "kitkat monitor close overshot budget: " + elapsedMs + "ms");
    }

    private static void syncLockedStreamNoDeadlock() throws Exception {
        // 1. Timeout path with pathological synchronized(this) read() + close() MUST NOT deadlock danpung-control
        SyncLockedInputStream stream1 = new SyncLockedInputStream();
        Job hanging = new Job(0, stream1);
        Bridge bridge1 = new Bridge(action -> hanging, 100);
        CountDownLatch cb1 = new CountDownLatch(1);
        AtomicInteger cbCode1 = new AtomicInteger(99);
        AtomicReference<String> cbOut1 = new AtomicReference<>("");
        long t0 = System.nanoTime();
        try {
            check(bridge1.run("ui-state", (action, code, text) -> {
                cbCode1.set(code);
                cbOut1.set(text);
                cb1.countDown();
            }), "sync stream run rejected");
            await(stream1.readEntered);
            await(cb1);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            check(cbCode1.get() == -1 && TIMEOUT.equals(cbOut1.get()),
                    "sync stream timeout mismatch: code=" + cbCode1.get() + " out=" + cbOut1.get());
            check(!bridge1.busy(), "Bridge remained busy after sync stream timeout");
            check(elapsedMs < 600, "sync stream timeout deadlocked or overshot: " + elapsedMs + "ms");
        } finally {
            stream1.releaseRead.countDown();
        }
        await(stream1.closeCompleted);

        // 2. Fast-exit drain-expiry path with pathological synchronized(this) read() + close()
        SyncLockedInputStream stream2 = new SyncLockedInputStream();
        Job fastExit = new Job(0, stream2);
        fastExit.exited.countDown();
        Bridge bridge2 = new Bridge(action -> fastExit, 100);
        StringBuilder out2 = new StringBuilder();
        long t1 = System.nanoTime();
        try {
            int code2 = bridge2.execute("ui-state", out2);
            long elapsedMs2 = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t1);
            check(code2 == 0, "sync stream drain code=" + code2);
            check(!out2.toString().contains(READ_ERROR), "sync stream drain appended read error: " + out2);
            check(elapsedMs2 < 600, "sync stream drain deadlocked or overshot: " + elapsedMs2 + "ms");
        } finally {
            stream2.releaseRead.countDown();
        }
        await(stream2.closeCompleted);

        // 3. Interrupted path with pathological synchronized(this) stream still restores interrupt flag cleanly
        SyncLockedInputStream stream3 = new SyncLockedInputStream();
        Job hanging3 = new Job(0, stream3);
        Bridge bridge3 = new Bridge(action -> hanging3, 5000);
        AtomicInteger code3 = new AtomicInteger(99);
        AtomicBoolean flag3 = new AtomicBoolean(false);
        AtomicReference<String> out3 = new AtomicReference<>("");
        CountDownLatch done3 = new CountDownLatch(1);
        Thread worker3 = new Thread(() -> {
            StringBuilder sb = new StringBuilder();
            code3.set(bridge3.execute("ui-state", sb));
            flag3.set(Thread.currentThread().isInterrupted());
            out3.set(sb.toString());
            done3.countDown();
        });
        try {
            worker3.start();
            await(hanging3.waiting);
            await(stream3.readEntered);
            worker3.interrupt();
            await(done3);
            check(code3.get() == -1, "sync stream interrupt code=" + code3.get());
            check(flag3.get(), "sync stream interrupt lost interrupt flag via daemon close path");
            check(!out3.get().contains(READ_ERROR), "sync stream interrupt appended read error: " + out3.get());
        } finally {
            stream3.releaseRead.countDown();
        }
        await(stream3.closeCompleted);
    }

    public static void main(String[] args) throws Exception {
        switch (args[0]) {
            case "allowlist": allowlist(); break;
            case "latency": latency(); break;
            case "drain": drain(); break;
            case "timeout": timeout(); break;
            case "batch": batch(); break;
            case "ring": ring(); break;
            case "concurrent": concurrent(); break;
            case "deadlineBudget": deadlineBudget(); break;
            case "interrupted": interrupted(); break;
            case "deterministicCloseOutput": deterministicCloseOutput(); break;
            case "stopStatusModel": stopStatusModel(); break;
            case "kitkatMonitorClose": kitkatMonitorClose(); break;
            case "syncLockedStreamNoDeadlock": syncLockedStreamNoDeadlock(); break;
            case "child":
                System.out.write('R');
                System.out.flush();
                new CountDownLatch(1).await();
                break;
            default: throw new IllegalArgumentException(args[0]);
        }
    }
}
