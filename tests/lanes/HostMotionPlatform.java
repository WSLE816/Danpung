// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.dnative;

import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import kr.danpung.HostTunnelDistanceTest;

/** API 19 fixture for the host and the restored GPM/DiPO apps in Dalvik.
 * Only the test driver and this file go into the guest probe DEX. */
public final class HostMotionPlatform extends DLanesBridge.Platform {
    private final String library;

    private HostMotionPlatform(String lib, File root, String pkg) throws Exception {
        library = lib;
        data = new File(root, "data");
        proc = new File(root, "proc");
        control = new File(root, "control");
        if (!control.mkdirs() || !new File(data, pkg).mkdirs()) throw new AssertionError("private files");
        write(new File(proc, "self/cmdline"), pkg + "\0");
        write(new File(proc, "sys/kernel/random/boot_id"), "motion-probe\n");
    }

    private static void write(File file, String value) throws Exception {
        if (!file.getParentFile().mkdirs()) throw new AssertionError("proc");
        FileOutputStream out = new FileOutputStream(file);
        try { out.write(value.getBytes("US-ASCII")); }
        finally { out.close(); }
    }

    @Override boolean libraryPresent() { return new File(library).isFile(); }
    @Override long now() { return 10000L; }
    @Override long monoMs() { return 10000L; }

    @Override int loadAbi() {
        System.load(library);
        try {
            Method abi = DLanesBridge.class.getDeclaredMethod("nativeAbiVersion");
            abi.setAccessible(true);
            return (Integer) abi.invoke(null);
        } catch (Exception e) { throw new AssertionError(e); }
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 3) throw new IllegalArgumentException("library private-root package");
        // The host and each Dalvik probe start in a fresh process. Only the two
        // probe classes travel in this DEX. Exercise the app's own hot-path gate.
        Field platform = DLanesBridge.class.getDeclaredField("platform");
        platform.setAccessible(true);
        platform.set(null, new HostMotionPlatform(args[0], new File(args[1]), args[2]));
        Method enabled = DLanesBridge.class.getDeclaredMethod("enabled", Boolean.TYPE);
        enabled.setAccessible(true);
        if (!Boolean.TRUE.equals(enabled.invoke(null, true))) throw new AssertionError(DLanesBridge.state());
        HostTunnelDistanceTest.main(new String[0]);
        if (!Boolean.TRUE.equals(enabled.invoke(null, true))) throw new AssertionError(DLanesBridge.state());
    }
}
