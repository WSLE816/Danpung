// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.dnative;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;

/** Preload paths have to work before any native code or Android APIs are available. */
public final class HostNativeFilesTest {
    private static int checks;

    private static void check(boolean ok, String name) {
        if (!ok) throw new AssertionError(name);
        checks++;
    }

    private static void put(File file, String data) throws IOException {
        Files.write(file.toPath(), data.getBytes(StandardCharsets.US_ASCII));
    }

    private static void readTokens(File root) throws Exception {
        File file = new File(root, "cmdline");
        char[] bytes = new char[256];
        Arrays.fill(bytes, 'p');
        String limit = new String(bytes);
        for (String end : new String[] {"", "\0tail"}) {
            put(file, limit + end);
            check(NativeFiles.token(file, 0).equals(limit), "256 bytes");
        }
        put(file, limit + "p\0");
        try {
            NativeFiles.token(file, 0);
            throw new AssertionError("accepted truncated token");
        } catch (IOException expected) {
            checks++;
        }
        put(file, "\0unused");
        check(NativeFiles.token(file, 0).isEmpty(), "empty first argument");
        byte[] binary = new byte[] {0,-1,10,1,2};
        Files.write(file.toPath(),binary);
        check(Arrays.equals(NativeFiles.prefix(file,8),binary), "binary prefix ignores delimiters");
        check(Arrays.equals(NativeFiles.prefix(file,3),Arrays.copyOf(binary,3)), "exact prefix");
        check(Arrays.equals(NativeFiles.recordBytes(file,5),binary), "exact record");
        try {
            NativeFiles.recordBytes(file,4);
            throw new AssertionError("truncated binary record accepted");
        } catch (IOException expected) { checks++; }
        File up = new File(root, "uptime");
        check(NativeFiles.uptimeMillis(root) == -1, "missing uptime");
        put(up, "12.50 21.00\n");
        check(NativeFiles.uptimeMillis(root) == 12500, "uptime");
        for (String bad : new String[] {"NaN", "Infinity", "-0.01", "1e21", "garbage"}) {
            put(up, bad + " 9");
            check(NativeFiles.uptimeMillis(root) == -1, "uptime " + bad);
        }
    }

    private static void checkCounters(File root) throws Exception {
        File target = new File(root, "starts");
        check(NativeFiles.receipt(target).isEmpty(), "first boot");
        put(target, "old 3 101\n");
        File temp = NativeFiles.stage(target, "current 1 99");
        String old = NativeFiles.receipt(target);
        check(old.equals("old 3 101"), "staging must not publish");
        check(Arrays.equals(NativeFiles.record(old, "current"), new long[] {0, 0}), "previous boot");
        Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
        check(Arrays.equals(NativeFiles.record(NativeFiles.receipt(target), "current"), new long[] {1, 99}),
              "published");
        for (String bad : new String[] {"current", "current 4", "current 1 2 3", "current -1 2",
                                       "current 0 -3", "current 1 9223372036854775808"}) {
            try {
                NativeFiles.record(bad, "current");
                throw new AssertionError("accepted " + bad);
            } catch (NumberFormatException | IOException expected) {
                checks++;
            }
        }
        NativeFiles.clear(target);
        NativeFiles.clear(target);
        check(!target.exists(), "idempotent cleanup");
        File lock = new File(root, "test.lock");
        for (int attempt = 0; attempt < 2; attempt++) {
            try (RandomAccessFile handle = NativeFiles.lock(lock)) {
                check(handle.getChannel().isOpen(), "lock closed by helper");
            }
        }
    }

    private static class MarkerOnly extends NativeFiles {
        MarkerOnly(String prefix) { super(prefix); }
        @Override int loadAbi() { throw new AssertionError("unexpected load"); }
    }

    private static void loadProtocol(File root) throws Exception {
        final class Fixture extends NativeFiles {
            int loads, binds, abi = 2, reply;
            boolean guarded;
            Fixture() { super("preload."); files=root; }
            @Override int loadAbi() {
                loads++;
                try { guarded = "v=1 boot=B".equals(readMarker("loading")); }
                catch (IOException invalid) { guarded = false; }
                if (abi < 0) throw new UnsatisfiedLinkError();
                return abi;
            }
            @Override int bind() {
                binds++;
                if (reply < 0) throw new UnsatisfiedLinkError();
                return reply;
            }
        }
        Fixture f = new Fixture();
        Object io = new Object();
        for (int abi : new int[] {1, -1, 2}) {
            f.clearMarker("starts");
            f.abi = abi;
            f.guarded = false;
            int result = f.load(io, "B", false, false, false);
            check(result == (abi == 2 ? NativeFiles.READY : NativeFiles.BAD_ABI), "preload ABI " + abi);
            check(f.guarded && f.readMarker("loading").isEmpty(), "bracketed load " + abi);
        }
        check(f.loads == 3 && f.binds == 0, "ABI-only");
        for (int reply : new int[] {0, 1, 2, -1}) {
            f.reply = reply;
            int result = f.load(io, "B", true, false, true);
            check(result == (reply == 0 || reply == 1 ? reply : NativeFiles.BAD_BIND), "bind " + reply);
            check(f.readMarker("loading").isEmpty() && f.counter("starts", "B")[1] == 1, "retry marker");
        }
        f.writeMarker("loading", "v=1 boot=B");
        check(f.load(io, "B", true, false, true) == NativeFiles.FUSED, "loading guard");
        check(f.loads == 3 && f.binds == 4, "fused before native call");
        check(f.load(io, "next", false, false, false) == NativeFiles.READY, "new boot");
    }

    private static void independentBridges(File root) throws Exception {
        NativeFiles lanes = new MarkerOnly("d_lanes.") {};
        NativeFiles car = new MarkerOnly("d_carplay.") {};
        try {
            lanes.guardLock().close();
            throw new AssertionError("missing app directory");
        } catch (IOException expected) {
            checks++;
        }
        lanes.files = car.files = root;
        lanes.writeMarker("sess_guard", "same");
        car.writeMarker("sess_guard", "same");
        car.clearMatchingGuard(root, "older");
        check(car.readMarker("sess_guard").equals("same"), "never clear a newer guard");
        car.clearMatchingGuard(root, "same");
        check(car.readMarker("sess_guard").isEmpty(), "clear matching marker");
        check(lanes.readMarker("sess_guard").equals("same"), "keep other module");
        check(new File(root, "d_carplay.lock").isFile(), "CarPlay lock name");
        File dir = new File(root, "next");
        check(dir.mkdir(), "next directory");
        lanes.files = dir;
        lanes.writeMarker("sess_guard", "same");
        lanes.clearMatchingGuard(root, "same");
        check(!new File(root, "d_lanes.sess_guard").exists(), "old directory");
        check(lanes.readMarker("sess_guard").equals("same"), "keep new directory");
        try (RandomAccessFile first = lanes.guardLock(); RandomAccessFile other = car.guardLock()) {
            check(first.getChannel().isOpen() && other.getChannel().isOpen(), "independent locks");
        }
    }

    private static void lateHealth(File root) throws Exception {
        final long[] mono={4000};
        NativeFiles app=new MarkerOnly("test.") {
            @Override long now(){return 17L;}
            @Override long monoMs(){return mono[0];}
        };
        Object monitor=new Object(), io=new Object();
        synchronized (monitor) {
            app.files=root;
            check(app.armSession("boot",io),"first session");
            mono[0]+=5000;
            String stale=app.awaitHealth(monitor);
            check("boot 1 17".equals(stale),"original due record");
            app.endSession(io);
            check(app.armSession("boot",io),"next session");
            app.checkHealth(monitor,io,stale);
            check(app.armed() && stale.equals(app.readMarker("sess_guard")),
                    "stale worker cannot remove identical new bytes");
            mono[0]-=1;
            app.confirm(io);
            check(app.armed(),"monotonic rollback");
            mono[0]+=5001;
            app.confirm(io);
            check(!app.armed() && app.readMarker("sess_guard").isEmpty(),"matching owner retires guard");
        }
    }

    public static void main(String[] args) throws Exception {
        File root = Files.createTempDirectory(new File(".").toPath(), "preload-").toFile();
        readTokens(root);
        checkCounters(root);
        independentBridges(root);
        loadProtocol(root);
        lateHealth(root);
        File dir = new File(root, "files");
        check(NativeFiles.ownFilesDir(dir) && NativeFiles.ownFilesDir(dir), "existing leaf");
        check(!NativeFiles.ownFilesDir(new File(root, "absent/files")), "do not create parent");
        if (File.separatorChar == '/') {
            File alias = new File(root, "alias");
            Files.createSymbolicLink(alias.toPath(), dir.getCanonicalFile().toPath());
            check(!NativeFiles.ownFilesDir(alias), "redirected leaf");
            check(!NativeFiles.ownFilesDir(new File(alias, "files")), "redirected parent");
            check(!new File(dir, "files").exists(), "redirected parent side effects");
        }
        File fuse = new File(dir, "crash");
        check(!NativeFiles.crashFused(fuse, "current"), "missing");
        for (String valid : new String[] {"old 2", "current 0\n", "current\t1"}) {
            put(fuse, valid);
            check(!NativeFiles.crashFused(fuse, "current"), "blocked " + valid);
        }
        for (String blocked : new String[] {"", "current 2", "current -1", "current 1\nold 0",
                                           "current 0\rold 0", "current 0 0", "current 0" + new String(new char[128])}) {
            put(fuse, blocked);
            check(NativeFiles.crashFused(fuse, "current"), "accepted " + blocked);
        }
        put(fuse, "current 0");
        check(NativeFiles.crashFused(fuse, null), "missing boot");
        System.out.println(checks + " preload file checks passed");
    }
}
