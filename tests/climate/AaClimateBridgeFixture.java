// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.dnative;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

/**
 * GPM의 실제 DAaBridge(libDAA.so ↔ DCore DCL1 단일 경로)에 호스트 대역 데몬을 붙인다. DanpungAaClimateClient와
 * DanpungCarControl은 제품 코드 그대로 이 브리지로만 공조를 주고받는다(LocalSocket 없음).
 */
public final class AaClimateBridgeFixture extends DAaBridge.Platform {
    /** DCore 대역: 26워드 응답, 또는 null(데몬 무응답 → libDAA false → status 3·WHY 12). */
    public interface Daemon {
        int[] reply(int op, int expected) throws Exception;
    }

    public static volatile Daemon daemon;
    public static volatile String rail = "dcore";
    public static volatile int calls;
    private static AaClimateBridgeFixture installed;
    private final File root;

    private AaClimateBridgeFixture(File root) throws IOException {
        this.root = root;
        control = new File(root, "control");
        files = new File(root, "data/com.google.android.projection.sink/files");
        proc = new File(root, "proc");
        Files.createDirectories(control.toPath());
        Files.createDirectories(files.toPath());
        put(new File(proc, "self/cmdline"), "com.google.android.projection.sink\0");
        put(new File(proc, "sys/kernel/random/boot_id"), "boot-a\n");
        put(new File(proc, "uptime"), "2.500 10.000\n");
    }

    private static void put(File f, String s) throws IOException {
        Files.createDirectories(f.toPath().getParent());
        Files.write(f.toPath(), s.getBytes(StandardCharsets.US_ASCII));
    }

    /** 순정 수신기 적재 뒤처럼 바인딩된 브리지를 설치한다. 이전 설치는 먼저 걷어 낸다. */
    public static synchronized void install(Daemon d) throws IOException {
        uninstall();
        AaClimateBridgeFixture f = new AaClimateBridgeFixture(Files.createTempDirectory("danpung-aa-rail-").toFile());
        daemon = d;
        rail = "dcore";
        calls = 0;
        installed = f;
        DAaBridge.resetForTest(f);
        DAaBridge.onAutoReceiverLoaded();
    }

    /** 미적재 상태로 되돌린다: 이후 tryClimateExchange는 아무것도 보내지 않고 null이다. */
    public static synchronized void uninstall() {
        AaClimateBridgeFixture f = installed;
        installed = null;
        daemon = null;
        DAaBridge.resetForTest(new DAaBridge.Platform());
        if (f != null) delete(f.root);
    }

    private static void delete(File file) {
        File[] children = file.listFiles();
        if (children != null) for (File child : children) delete(child);
        file.delete();
    }

    @Override boolean libraryPresent() { return true; }
    @Override boolean replace(File tmp, File dst) throws IOException {
        Files.move(tmp.toPath(), dst.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        return true;
    }
    @Override long monoMs() { return System.nanoTime() / 1000000L; }
    @Override int loadAbi() { return 2; }
    @Override int bind() { return 1; }
    @Override String climateRail() { return rail; }

    @Override boolean exchange(int op, int expected, int timeoutMs, byte[] reply) {
        calls++;
        Daemon d = daemon;
        int[] words;
        try {
            words = d == null ? null : d.reply(op, expected);
        } catch (Exception noReply) {
            words = null;
        }
        if (words == null) return false;
        if (words.length * 4 != reply.length) throw new AssertionError("DCC4 워드 수");
        for (int i = 0; i < words.length; i++) {
            for (int j = 0; j < 4; j++) reply[i * 4 + j] = (byte)(words[i] >>> (j * 8));
        }
        return true;
    }
}
