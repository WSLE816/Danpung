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

    public static void main(String[] args) throws Exception {
        exercise(args.length != 0 && "denied".equals(args[0]));
        System.out.println("HostLogFenceTest passed=" + checks);
    }
}
