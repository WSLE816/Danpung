// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.dnative;

import kr.danpung.test.RuntimeFixture;

import java.io.File;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/** 실제 JVM에서 퓨즈를 거쳐 호스트용 libDLanes를 적재한다. */
public final class HostLaneLibrary extends DLanesBridge.Platform {
    private final String library;
    private final File off;
    private long now = 10000;

    public HostLaneLibrary(String path) throws Exception {
        library = new File(path).getCanonicalPath();
        File root = Files.createTempDirectory(new File(".").toPath(), "lane-jni-").toFile();
        data = new File(root, "data");
        proc = new File(root, "proc");
        control = new File(root, "control");
        off = new File(control, "DLanes.off");
        String pkg = "com.google.android.projection.sink";
        File cmd = new File(proc, "self/cmdline");
        File boot = new File(proc, "sys/kernel/random/boot_id");
        if (!cmd.getParentFile().mkdirs() || !boot.getParentFile().mkdirs()
                || !control.mkdir() || !new File(data, pkg).mkdirs()) throw new AssertionError("fixture");
        Files.write(cmd.toPath(), (pkg + "\0").getBytes(StandardCharsets.US_ASCII));
        Files.write(boot.toPath(), "test-boot\n".getBytes(StandardCharsets.US_ASCII));
        RuntimeFixture.bridge(DLanesBridge.class, this);
    }

    @Override boolean libraryPresent() { return new File(library).isFile(); }
    @Override long monoMs() { return now; }
    @Override long now() { return now; }
    @Override int loadAbi() {
        System.load(library);
        try {
            Method abi = DLanesBridge.class.getDeclaredMethod("nativeAbiVersion");
            abi.setAccessible(true);
            return (Integer) abi.invoke(null);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    public void enable(boolean enabled) throws Exception {
        if (enabled) Files.deleteIfExists(off.toPath());
        else Files.write(off.toPath(), new byte[0]);
        now += 1001;
        expect(enabled);
    }

    public void expect(boolean enabled) {
        if (RuntimeFixture.lanesHot() != enabled
                || !(enabled ? "on" : "off").equals(DLanesBridge.state()))
            throw new AssertionError("DLanes mode " + DLanesBridge.state());
    }
}
