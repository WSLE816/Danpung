// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import android.os.FileObserver;
import android.os.SystemProperties;
import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** Real marker files, Android events delivered independently of the watcher thread. */
public final class HostLogFenceTest {
    private static int checks;

    private static void check(boolean value, String reason) {
        if (!value) throw new AssertionError(reason);
        checks++;
    }

    private static void until(BooleanSupplier condition, String message) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (!condition.getAsBoolean() && System.nanoTime() < end) Thread.sleep(2);
        check(condition.getAsBoolean(), message);
    }

    private static void set(DanpungLog log, String name, Object value) throws Exception {
        Field field = DanpungLog.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(log, value);
    }

    private static void put(Path path, String text) throws Exception {
        Path tmp = path.resolveSibling("request.tmp");
        Files.write(tmp, (text + "\n").getBytes(StandardCharsets.US_ASCII));
        Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
    }

    private static String read(Path path) {
        try { return new String(Files.readAllBytes(path), StandardCharsets.US_ASCII); }
        catch (Exception missing) { return ""; }
    }

    private static void exercise(boolean denied) throws Exception {
        Path folder = Files.createTempDirectory("danpung-fence-");
        final Path marker = folder.resolve("log-fence");
        final Path epoch = folder.resolve("log-generation");
        final Path ack = folder.resolve("ack");
        // File.renameTo replaces the prior ACK on Android and Linux. Windows
        // requires the consumer to remove that file after verifying it.
        boolean consume = File.separatorChar == '\\';
        Constructor<DanpungLog> ctor = DanpungLog.class.getDeclaredConstructor();
        ctor.setAccessible(true);
        final DanpungLog log = ctor.newInstance();
        set(log, "started", "88");
        set(log, "ack", ack.toFile());
        set(log, "watched", true);
        FileObserver.denied = denied;
        SystemProperties.P.put("persist.danpung.log", 1);
        SystemProperties.P.put("sys.danpung.accstop", 0);
        check(DanpungLog.on(), "initial log gate");
        put(epoch, "4 ready manual");
        Thread worker = new Thread(new Runnable() {
            public void run() { log.monitor(epoch.toFile(), marker.toFile()); }
        });
        worker.setDaemon(true);
        worker.start();
        try {
            until(() -> read(ack).equals("4 ready manual 88 0 0\n"), "initial generation");
            FileObserver obs = FileObserver.last;
            check((obs == null) == denied, "watch registration result");
            if (obs != null) {
                check((obs.mask & FileObserver.MOVED_TO) != 0, "missing rename");
                check(new File(obs.directory).equals(folder.toFile()), "wrong watch target");
                obs.onEvent(FileObserver.MOVED_TO, null);
                obs.onEvent(FileObserver.MOVED_TO, "log-fence.tmp");
            }
            synchronized (DanpungLog.WRITER) {
                put(marker, "5 rotate always");
                if (obs != null) {
                    obs.onEvent(FileObserver.MOVED_TO, "log-fence");
                    obs.onEvent(FileObserver.CLOSE_WRITE, "log-fence");
                }
                until(() -> worker.getState() == Thread.State.BLOCKED, "writer lock not reached");
                check(read(ack).equals("4 ready manual 88 0 0\n"), "ACK before close");
                if (consume) Files.delete(ack);
                DanpungLog.fileClosed(true);
            }
            until(() -> read(ack).equals("5 rotate always 88 1 0\n"), "rotated receipt");
            check("danpung-lane.log.g5".equals(DanpungLog.fileName()), "generation not switched");
            if (consume) Files.delete(ack);
            put(marker, "6 lost manual");
            until(() -> read(ack).equals("6 lost manual 88 1 0\n"), "dropped event");
            check(DanpungLog.on(), "enabled after barrier");
            int previous = DanpungLog.generation();
            SystemProperties.P.put("sys.danpung.accstop", 1);
            SystemProperties.P.put("persist.danpung.log", 0);
            // No simulated cache time elapses. The monitor must notice the new log gate.
            until(() -> !DanpungLog.on(), "logging continued while parked");
            SystemProperties.P.put("sys.danpung.accstop", 0);
            SystemProperties.P.put("persist.danpung.log", 1);
            until(() -> DanpungLog.on(), "missed resume");
            check(DanpungLog.generation() == previous + 1, "wrong resume generation");
            synchronized (DanpungLog.WRITER) {
                DanpungLog.fileClosed(false);
                put(marker, "7 retry manual");
                if (obs != null) obs.onEvent(FileObserver.MOVED_TO, "log-fence");
            }
            until(() -> "danpung-lane.log.g7".equals(DanpungLog.fileName()), "fault fence not consumed");
            check(read(ack).equals("6 lost manual 88 1 0\n"), "faulty write acknowledged");
            if (consume) Files.delete(ack);
            synchronized (DanpungLog.WRITER) { DanpungLog.fileClosed(true); }
            until(() -> read(ack).equals("7 retry manual 88 2 0\n"), "retry did not complete");
        } finally {
            worker.interrupt();
            worker.join(3000);
            check(!worker.isAlive() && FileObserver.last == null, "watch still active");
            for (Path p : new Path[] {marker, epoch, ack, folder.resolve("ack.tmp"), folder.resolve("request.tmp"), folder}) Files.deleteIfExists(p);
        }
    }

    private static void recentMetrics() throws Exception {
        SystemProperties.P.put(DanpungLog.KEY, 0);
        SystemProperties.P.put("sys.danpung.recent", 1);
        SystemProperties.P.put("sys.danpung.accstop", 0);
        DanpungLog.reset();
        int generation = DanpungLog.generation();
        check(!DanpungLog.on() && DanpungLog.metrics(), "RAM and ordinary gates must be independent");
        check(!DanpungLog.developer(), "diagnostic mode must stay off");
        android.util.Log.LINES.clear();
        DanpungLane.note("aa", "not an approved observation");
        DanpungLog.i("DanpungLane", "private free text");
        check(android.util.Log.LINES.isEmpty(), "generic log path still disabled");
        String guard = "aactl v=1 seq=14 ev=13 a=6 b=4 c=4731 d=3601";
        DanpungLane.metric("aa", guard);
        DanpungLog.cpStop(3, 2);
        check(android.util.Log.LINES.size() == 2, "guard and CP stop reach health reader");
        check(android.util.Log.LINES.get(0).contains("dp src=aa aactl v=1 seq=")
                && android.util.Log.LINES.get(0).endsWith(" ev=13 a=6 b=4 c=4731 d=3601"), "typed guard");
        check(android.util.Log.LINES.get(1).contains("cpdiag v=1 seq="), "typed CP observation");
        check(DanpungLog.generation() == generation, "no file generation change");
        SystemProperties.P.put("sys.danpung.accstop", 1);
        DanpungLog.reset();
        check(!DanpungLog.metrics(), "standby");
        SystemProperties.P.put("sys.danpung.accstop", 0);
        SystemProperties.P.put("sys.danpung.recent", 0);
        DanpungLog.reset();
        DanpungLane.metric("aa", guard);
        check(android.util.Log.LINES.size() == 2, "inactive DHealth suppresses typed observations");
    }

    /** Use a real state frame so the memory-only gate also covers the hot AA diagnostics. */
    private static void navigationMetrics(boolean enabled) {
        android.util.Log.LINES.clear();
        Object receiver = new Object() {
            private final Object mClusterService = new HostCpStandardTest.FakeCluster();
        };
        boolean saved = DanpungGuide.noHandler;
        byte[] lane = new NavigationMessageTest.Wire().message(1,
                new NavigationMessageTest.Wire().integer(1, 1).integer(2, 1).bytes()).bytes();
        byte[] state = NavigationMessageTest.state(NavigationMessageTest.step(3, "PRIVATE_TURN", lane));
        try {
            DanpungGuide.noHandler = true;
            NavigationMessageTest.bridgeCommit(receiver, DanpungNav.STATE_KIND, state);
            DanpungNavBridge.in(receiver, "", 2, 3, 0, 0);
            DanpungNavBridge.in(receiver, "", DanpungNav.STATE_KIND, DanpungNav.END,
                    state.length, NavigationMessageTest.crc(state));
            int diag = 0, lanes = 0, main = 0;
            for (String line : android.util.Log.LINES) {
                check(!line.contains("PRIVATE_TURN"), "instruction must not reach diagnostics");
                if (line.startsWith("I/DanpungLane: dp src=aa navdiag v=1 seq=")) diag++;
                if (line.startsWith("I/DanpungLane: dp src=aa navlane v=1 seq=")) lanes++;
                if (line.startsWith("I/DanpungLane: dp src=aa navmain v=1 seq=")) main++;
            }
            int expected = enabled ? 1 : 0;
            check(diag == expected && lanes == expected && main == expected,
                    "AA diagnostics " + enabled + " " + diag + "/" + lanes + "/" + main);
        } finally {
            DanpungGuide.noHandler = saved;
            DanpungNav.end(receiver);
            android.util.Log.LINES.clear();
        }
    }

    private static void diagnosticSnapshots() throws Exception {
        Path app = Files.createTempDirectory("danpung-cards-").toRealPath();
        Path files = app.resolve("files"), target = files.resolve("current"), backup = files.resolve("prior");
        Path tmp = files.resolve("staging");
        try {
            File dir = DanpungLog.privateFolder(app.toString());
            check(dir != null, "private diagnostic directory");
            check(DanpungLog.snapshot(dir, "current", "staging", null, "first", false), "initial snapshot");
            Files.createDirectory(tmp);
            check(!DanpungLog.snapshot(dir, "current", "staging", "prior", "blocked", false)
                    && !Files.exists(backup) && Files.isRegularFile(target), "invalid staging never rotates");
            Files.delete(tmp);
            check(DanpungLog.snapshot(dir, "current", "staging", "prior", "second", true), "rotate and sync");
            check("first".equals(new String(Files.readAllBytes(backup), "US-ASCII"))
                    && "second".equals(new String(Files.readAllBytes(target), "US-ASCII"))
                    && !Files.exists(tmp), "complete files retained");
            if (File.separatorChar == '/') {
                Files.createSymbolicLink(tmp, target);
                check(!DanpungLog.snapshot(dir, "current", "staging", null, "third", false)
                        && Files.isSymbolicLink(tmp) && Files.isRegularFile(target), "reject staging symlink");
            }
        } finally {
            Files.deleteIfExists(tmp);
            Files.deleteIfExists(backup);
            Files.deleteIfExists(target);
            Files.deleteIfExists(files);
            Files.deleteIfExists(app);
        }
    }

    public static void main(String[] args) throws Exception {
        diagnosticSnapshots();
        exercise(args.length != 0 && "denied".equals(args[0]));
        recentMetrics();
        navigationMetrics(false);
        SystemProperties.P.put("sys.danpung.recent", 1);
        DanpungLog.reset();
        navigationMetrics(true);
        SystemProperties.P.put("sys.danpung.accstop", 1);
        DanpungLog.reset();
        navigationMetrics(false);
        System.out.println("HostLogFenceTest passed=" + checks);
    }
}
