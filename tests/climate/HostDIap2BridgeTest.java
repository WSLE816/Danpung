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
import java.util.LinkedHashMap;
import java.util.Map;

/** DIap2Bridge: 3개 JNI 선언, Iap2ServerApp 전용 2단 퓨즈, CarPlay 킬스위치만 반영, <clinit> 무예외. */
public final class HostDIap2BridgeTest {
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

    static final class Device extends DIap2Bridge.Platform {
        int loads, binds, unbinds, bindResult = DIap2Bridge.BIND_OK;
        long mono = 1000L;
        boolean present = true, loadThrows, isFileThrows;

        Device(File root) throws IOException {
            control = new File(root, "control");
            files = new File(root, "data/com.tcc.iap2server/files");
            proc = new File(root, "proc");
            Files.createDirectories(files.toPath());
            Files.createDirectories(control.toPath());
            put(new File(proc, "self/cmdline"), "com.tcc.iap2server\0");
            put(new File(proc, "sys/kernel/random/boot_id"), "boot-a\n");
            put(new File(proc, "uptime"), "7.250 1.0\n");
            RuntimeFixture.bridge(DIap2Bridge.class, this);
        }

        File receipt(String name) { return new File(files, "d_carplay." + name); }

        void markerHeld(String stage) {
            try {
                check(text(receipt("loading")).equals("v=1 boot=boot-a\n"), "loading marker held during " + stage);
            } catch (IOException e) {
                throw new AssertionError(stage, e);
            }
        }

        @Override boolean libraryPresent() { return present; }
        @Override boolean isFile(File path) {
            if (isFileThrows) throw new RuntimeException("synthetic vfs failure");
            return path.isFile();
        }
        @Override boolean replace(File tmp, File dst) throws IOException {
            Files.move(tmp.toPath(), dst.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            return true;
        }
        @Override long monoMs() { return mono; }
        @Override int loadAbi() {
            loads++;
            markerHeld("System.load");
            if (loadThrows) throw new UnsatisfiedLinkError("synthetic");
            return 2;
        }
        @Override int bind() {
            binds++;
            markerHeld("nativeBindIap2Session");
            return unbinds == 0 ? bindResult : -2;
        }
        @Override void unbind() { unbinds++; }
        void tick() { mono += 1500L; }
    }

    static File fresh(String name) throws IOException {
        File root = Files.createTempDirectory("diap2-" + name).toFile();
        root.deleteOnExit();
        return root;
    }

    static void nativeDeclarations() {
        Map<String, String> want = new LinkedHashMap<String, String>();
        want.put("nativeAbiVersion", "()I");
        want.put("nativeBindIap2Session", "()I");
        want.put("nativeUnbindIap2Session", "()V");
        Map<String, String> got = new LinkedHashMap<String, String>();
        for (Method m : DIap2Bridge.class.getDeclaredMethods()) {
            if (!Modifier.isNative(m.getModifiers())) continue;
            check(Modifier.isPrivate(m.getModifiers()) && Modifier.isStatic(m.getModifiers()), "private static " + m.getName());
            got.put(m.getName(), java.lang.invoke.MethodType.methodType(
                    m.getReturnType(), m.getParameterTypes()).toMethodDescriptorString());
        }
        check(got.equals(want), "exactly the 3 DIap2Bridge ACC_NATIVE rows: " + got);
        for (Method m : DIap2Bridge.class.getDeclaredMethods())
            check(!m.getName().contains("CarPlayCore") && !m.getName().contains("Policy") && !m.getName().contains("StreamKey"),
                    "no libCarPlayCore surface in the iAP2 bridge: " + m.getName());
    }

    static void bindAndSwitches() throws IOException {
        Device d = new Device(fresh("clean"));
        check(!DIap2Bridge.available(), "nothing before Iap2Service.<clinit>");
        DIap2Bridge.onIap2AccLoaded();
        check(d.loads == 1 && d.binds == 1 && !d.receipt("loading").exists(), "one load and bind, marker cleared");
        check(text(d.receipt("starts")).equals("boot-a 7250 1\n"), "start counted in the iAP2 app's own folder");
        check(DIap2Bridge.available(), "bound");

        // Climate switches never touch the iAP2 bridge.
        put(new File(d.control, "DClimate.off"), "");
        put(new File(d.control, "DCore.off"), "");
        put(new File(d.control, "dcrash.climate"), "boot-a 2\n");
        d.tick();
        check(DIap2Bridge.available() && d.unbinds == 0, "climate switches leave libiap2session bound");

        put(new File(d.control, "DCarPlay.off"), "");
        check(DIap2Bridge.available(), "cached inside the recheck window");
        d.tick();
        check(!DIap2Bridge.available() && d.unbinds == 1, "DCarPlay.off unbinds");
        check(new File(d.control, "DCarPlay.off").delete(), "remove DCarPlay.off");
        d.tick();
        check(!DIap2Bridge.available() && d.binds == 2 && d.loads == 1, "unbound native table refuses rebinding");
        d.tick();
        check(!DIap2Bridge.available() && d.binds == 2, "terminal bind result stays on the stock path");

        for (String name : new String[] {"D.off", "D.off.safemode", "DCarPlay.off"}) {
            Device o = new Device(fresh("off"));
            put(new File(o.control, name), "");
            DIap2Bridge.onIap2AccLoaded();
            check(o.loads == 0 && !DIap2Bridge.available(), name + " never loads");
        }
        Device c = new Device(fresh("dcrash"));
        put(new File(c.control, "dcrash.carplay"), "boot-a 2\n");
        DIap2Bridge.onIap2AccLoaded();
        check(c.loads == 0, "dcrash.carplay of this boot never loads");

        Device other = new Device(fresh("other"));
        put(new File(other.proc, "self/cmdline"), "com.daudio.app.dipo\0");
        DIap2Bridge.onIap2AccLoaded();
        check(other.loads == 0, "only com.tcc.iap2server loads the iAP2 bridge");

        Device v = new Device(fresh("vfs"));
        v.isFileThrows = true;
        DIap2Bridge.onIap2AccLoaded(); // must not throw out of <clinit>
        check(v.loads == 0 && !DIap2Bridge.available(), "a throwing platform stays inside <clinit>");
    }

    static void fuses() throws IOException {
        Device d = new Device(fresh("deferred"));
        d.bindResult = DIap2Bridge.BIND_DEFERRED;
        DIap2Bridge.onIap2AccLoaded();
        check(!DIap2Bridge.available() && d.binds == 1, "DEFERRED is unbound");
        d.bindResult = DIap2Bridge.BIND_OK;
        d.tick();
        check(DIap2Bridge.available() && d.binds == 2 && d.loads == 1, "DEFERRED retried with the same load");
        check(text(d.receipt("starts")).equals("boot-a 7250 1\n"), "retry keeps the start count");

        Device f = new Device(fresh("failed"));
        f.bindResult = -3;
        DIap2Bridge.onIap2AccLoaded();
        f.tick();
        check(!DIap2Bridge.available() && f.binds == 1, "a failed bind is not retried");

        Device t = new Device(fresh("throws"));
        t.loadThrows = true;
        DIap2Bridge.onIap2AccLoaded();
        check(!t.receipt("loading").exists() && !DIap2Bridge.available(), "load error clears the marker");

        Device m = new Device(fresh("marker"));
        put(m.receipt("loading"), "v=1 boot=boot-a\n");
        DIap2Bridge.onIap2AccLoaded();
        check(m.loads == 0 && !DIap2Bridge.available(), "stale marker of this boot fuses");
        check(m.receipt("loading").delete(), "d-reset removes the loading receipt");
        m.tick();
        check(DIap2Bridge.available() && m.loads == 1 && m.binds == 1, "d-reset permits the first load in this process");

        Device s = new Device(fresh("starts"));
        put(s.receipt("starts"), "boot-a 7000 2\n");
        DIap2Bridge.onIap2AccLoaded();
        check(s.loads == 0 && text(s.receipt("starts")).equals("boot-a 7000 3\n"), "third load in ten minutes fuses");
        check(s.receipt("starts").delete(), "d-reset removes the starts receipt");
        s.tick();
        check(DIap2Bridge.available() && s.loads == 1 && s.binds == 1, "d-reset clears the pre-load starts fuse");

        // Two iAP2 sessions that died within 5 s: the next process stays unbound.
        Device g = new Device(fresh("session"));
        DIap2Bridge.onIap2AccLoaded();
        DIap2Bridge.sessionStart();
        check(text(g.receipt("sess_guard")).equals("boot-a 1 7250\n"), "session guard armed");
        DIap2Bridge.sessionStart();
        check(text(g.receipt("sess_guard")).equals("boot-a 1 7250\n"), "one guard per live session");
        RuntimeFixture.bridge(DIap2Bridge.class, g);
        put(g.receipt("starts"), "boot-a 7250 0\n");
        DIap2Bridge.onIap2AccLoaded();
        DIap2Bridge.sessionStart();
        check(text(g.receipt("sess_guard")).equals("boot-a 2 7250\n"), "second unclean session");
        RuntimeFixture.bridge(DIap2Bridge.class, g);
        put(g.receipt("starts"), "boot-a 7250 0\n");
        int before = g.loads;
        DIap2Bridge.onIap2AccLoaded();
        check(g.loads == before && !DIap2Bridge.available(), "two unclean sessions fuse the next process");
        check(g.receipt("sess_guard").delete(), "d-reset removes the session receipt");
        g.tick();
        check(DIap2Bridge.available() && g.loads == before + 1, "d-reset clears the pre-load session fuse");

        Device h = new Device(fresh("healthy"));
        DIap2Bridge.onIap2AccLoaded();
        DIap2Bridge.sessionStart();
        h.mono += 5000L;
        RuntimeFixture.confirmIap2();
        check(!h.receipt("sess_guard").exists(), "5 s of session clears the guard");

        // A new identification after 5 s, before the watcher ran, must not count this live process as unclean.
        Device r = new Device(fresh("rearm"));
        DIap2Bridge.onIap2AccLoaded();
        for (int i = 0; i < 3; i++) {
            DIap2Bridge.sessionStart();
            check(text(r.receipt("sess_guard")).equals("boot-a 1 7250\n"), "re-armed guard stays at one, round " + i);
            check(DIap2Bridge.available() && r.unbinds == 0, "a live process is never fused by its own guard, round " + i);
            r.mono += 5000L;
            r.tick();
        }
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

    /** CP36: KitKat은 /data/data/<pkg>만 만들고 files/는 첫 getFilesDir()까지 없다. 브리지가 한 단계만 0700으로 만든다. */
    static void cp36FilesDir() throws IOException {
        File root = fresh("cp36-create");
        Device d = new Device(root);
        Files.delete(d.files.toPath());
        RuntimeFixture.bridge(DIap2Bridge.class, d);
        DIap2Bridge.onIap2AccLoaded();
        check(d.files.isDirectory() && d.loads == 1 && d.binds == 1 && DIap2Bridge.available(),
                "cp36: a missing files/ under a real package directory is created and bound");
        check(text(d.receipt("starts")).equals("boot-a 7250 1\n"), "cp36: receipts land in the new files/");
        if (posix()) check(Files.getPosixFilePermissions(d.files.toPath()).equals(PosixFilePermissions.fromString("rwx------")),
                "cp36: files/ is owner-only 0700");

        Device orphan = new Device(fresh("cp36-orphan"));
        File parent = orphan.files.getParentFile();
        Files.delete(orphan.files.toPath());
        Files.delete(parent.toPath());
        RuntimeFixture.bridge(DIap2Bridge.class, orphan);
        DIap2Bridge.onIap2AccLoaded();
        check(!parent.exists() && orphan.loads == 0 && !DIap2Bridge.available(), "cp36: no package directory, no mkdirs()");

        Device plain = new Device(fresh("cp36-plain"));
        Files.delete(plain.files.toPath());
        put(plain.files, "not a directory");
        RuntimeFixture.bridge(DIap2Bridge.class, plain);
        DIap2Bridge.onIap2AccLoaded();
        check(plain.files.isFile() && plain.loads == 0 && !DIap2Bridge.available(), "cp36: a regular file named files is refused");

        for (String name : new String[] {"D.off", "D.off.safemode", "DCarPlay.off"}) {
            Device off = new Device(fresh("cp36-off"));
            Files.delete(off.files.toPath());
            put(new File(off.control, name), "");
            RuntimeFixture.bridge(DIap2Bridge.class, off);
            DIap2Bridge.onIap2AccLoaded();
            check(!off.files.exists() && off.loads == 0, "cp36: " + name + " leaves the iAP2 package directory untouched");
        }
        Device fused = new Device(fresh("cp36-fused"));
        Files.delete(fused.files.toPath());
        put(new File(fused.control, "dcrash.carplay"), "boot-a 2\n");
        RuntimeFixture.bridge(DIap2Bridge.class, fused);
        DIap2Bridge.onIap2AccLoaded();
        check(!fused.files.exists() && fused.loads == 0, "cp36: a fired dcrash.carplay creates nothing");

        Device other = new Device(fresh("cp36-other"));
        Files.delete(other.files.toPath());
        put(new File(other.proc, "self/cmdline"), "com.daudio.app.dipo\0");
        RuntimeFixture.bridge(DIap2Bridge.class, other);
        DIap2Bridge.onIap2AccLoaded();
        check(!other.files.exists() && other.loads == 0, "cp36: another process never creates the iAP2 files/");

        File lroot = fresh("cp36-link");
        Device linked = new Device(lroot);
        File outside = new File(lroot, "outside");
        Files.createDirectories(outside.toPath());
        Files.delete(linked.files.toPath());
        if (link(linked.files, outside)) {
            RuntimeFixture.bridge(DIap2Bridge.class, linked);
            DIap2Bridge.onIap2AccLoaded();
            check(linked.loads == 0 && outside.list().length == 0 && !DIap2Bridge.available(), "cp36: a symlinked files/ is refused");
            File proot = fresh("cp36-parent-link");
            Device up = new Device(proot);
            File pkg = up.files.getParentFile(), moved = new File(proot, "moved");
            Files.move(pkg.toPath(), moved.toPath());
            check(link(pkg, moved), "cp36: parent link");
            Files.delete(new File(moved, "files").toPath());
            RuntimeFixture.bridge(DIap2Bridge.class, up);
            DIap2Bridge.onIap2AccLoaded();
            check(up.loads == 0 && moved.list().length == 0, "cp36: a symlinked package directory is refused");
            Device dangling = new Device(fresh("cp36-dangling"));
            File nowhere = new File(dangling.files.getParentFile(), "nowhere");
            Files.delete(dangling.files.toPath());
            check(link(dangling.files, nowhere), "cp36: dangling link");
            RuntimeFixture.bridge(DIap2Bridge.class, dangling);
            DIap2Bridge.onIap2AccLoaded();
            check(dangling.loads == 0 && !nowhere.exists() && Files.isSymbolicLink(dangling.files.toPath()),
                    "cp36: a dangling files/ link is neither followed nor replaced");
        } else {
            System.out.println("cp36: symbolic links unavailable on this host, link cases not run");
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 1 && args[0].equals("--cp36")) {
            cp36FilesDir();
            System.out.println("cp36 DIap2Bridge files/: " + assertions + " checks");
            return;
        }
        nativeDeclarations();
        bindAndSwitches();
        fuses();
        cp36FilesDir();
        System.out.println("DIap2Bridge 3 JNI rows, iAP2-only fuse folder, CarPlay-only switches, DEFERRED and session fuse: "
                + assertions + " checks");
    }
}
