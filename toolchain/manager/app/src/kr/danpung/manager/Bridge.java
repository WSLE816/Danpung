package kr.danpung.manager;

import static kr.danpung.manager.UiText.t;

import android.os.Handler;
import android.os.Looper;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/** One root call at a time per instance, outside the UI thread. Actions are fixed strings from this app; nothing is typed in. */
final class Bridge {
    interface Listener {
        void finished(String action, int exitCode, String output);
    }

    interface BatchListener {
        void finished(int appliedCount, int totalCount, String failedAction, int exitCode, String output);
    }

    interface ProcessStarter {
        Process start(String action) throws IOException;
    }

    static final class Timing {
        final String actionKind;
        final int exitCode;
        final long elapsedNanos;

        Timing(String actionKind, int exitCode, long elapsedNanos) {
            this.actionKind = actionKind;
            this.exitCode = exitCode;
            this.elapsedNanos = elapsedNanos;
        }
    }

    // 일반 명령, 북마크, 패턴 중지에 쓰이는 모든 Bridge가 완료 순서로 공유한다.
    private static final Timing[] timings = new Timing[64];
    private static int nextTiming;
    private static int timingCount;

    private static synchronized void recordTiming(String kind, int code, long nanos) {
        timings[nextTiming] = new Timing(kind, code, nanos);
        nextTiming = (nextTiming + 1) % timings.length;
        timingCount = Math.min(timingCount + 1, timings.length);
    }

    static synchronized Timing[] timingSnapshot() {
        Timing[] copy = new Timing[timingCount];
        int oldest = (nextTiming + timings.length - timingCount) % timings.length;
        for (int i = 0; i < copy.length; i++) {
            copy[i] = timings[(oldest + i) % timings.length];
        }
        return copy;
    }

    private static final String CONTROL = "/data/nemesis/apps/danpung/bin/DCore ctl ";
    private static final int OUTPUT_LIMIT = 16384;
    private static final long TIMEOUT_MS = 2L * 60L * 1000L;
    private static final long READER_DRAIN_CAP_NANOS = TimeUnit.MILLISECONDS.toNanos(1500L);
    private static final String AGE = "(?: (?:0|[1-9][0-9]{0,3}))?";
    // Only fixed opcodes, bounded IDs, SHA-256, a hex UTF-8 display name and
    // 17 decimal fields are admitted. No TOML, shell syntax or paths.
    private static final String ID = "(?:[1-9]|1[0-9]|2[0-6])";
    private static final String FP = "[0-9a-f]{64}";
    private static final String NAME = "(?:[0-9a-f]{2}){1,160}";
    private static final String TARGET = "(?:0 0|" + ID + " " + FP + ")";
    private static final Pattern ROUTE = Pattern.compile(
            "nav-(?:list|scan|off|edit)|nav-set " + ID + " " + FP
            + "|nav-delete " + ID + " " + FP + " (?:0|" + FP + ")"
            + "|nav-export " + ID + " " + FP + " " + FP
            + "|nav-import " + ID + " " + FP + " " + TARGET + " " + NAME
            + "|nav-save " + TARGET + " " + NAME + " (?:-?[0-9]{1,5},){12}-?[0-9]{1,5}");
    private static final Pattern CONTROL_ACTION = Pattern.compile(
            "ui-state|demo-guard|start|stop|collect|defaults|job-status|job-read|erase-unsaved|pattern-stop|dev-from-usb|dev-off"
            + "|(?:cc|cpcc)-preset-clear [1-3]"
            + "|livepatch-status|livepatch-safe (?:on|off)|livepatch-repair|cp-theme-retry"
            + "|light-test (?:on|off)"
            + "|d-set (?:D|DCore|DCorectl|DHealth|DLogd|DClimate|DCarPlay|DLanes|DAA) (?:on|off)|d-reset"
            + "|diag (?:lanes|conn|wifi|climate|health|integrity)|pattern (?:[a-l]|all|check)"
            + "|memory (?:arm|status|clear)"
            + "|lab (?:mode (?:[0135-79]|10)|(?:lookup|route|mode 4) [0-9a-f]{32}|(?:aaev|aa240|hudfork|energy) [01]|radio [012]|inspect|status|search|test|stop|settings|clear|cancel|send (?:aa|cp|google|naver|kakao) [0-9a-f]{16})"
            + "|mark [1-5]" + AGE
            + "|set (?:ar_speed|log|dist_round|warn_guard|arrival_hold|tunnel_guide|boot_confirm|switch_autoplay|media_auto_popup|knob_focus|cp_demo|music_resume|nav_focus|aa_split_cc|projection_climate) (?:on|off)"
            + "|set (?:ar_dist_m|ar_low_m|ar_high_m) (?:[5-9]0|[1-9][0-9]0|1000)"
            + "|set (?:ar_low_kmh|ar_high_kmh) (?:0|5|[1-9][05]|1[0-9][05]|200)"
            + "|set aa_split_dpi (?:auto|240|216|200|180|160)"
            + "|set aa_seat_c (?:[0-9]|[12][0-9]|3[0-5])|set aa_dpi (?:240|216|200|180|160)|set aa_buffer (?:normal|large)"
            + "|set aa_stock_lanes (?:off|on|estimate)|set aa_roundabout (?:auto|cw|ccw)"
            + "|set cp_appearance (?:auto|light|dark)"
            + "|set cp_scale (?:85|92|100|108|115)|set cp_dock (?:auto|bottom|left)|set cp_fps (?:60|30)|set cp_nav_db (?:0|3|6|9|12)");

    static boolean allowedAction(String action) {
        if (action == null) return false;
        if (action.startsWith("backup-")) {
            return action.length() <= 100 && action.matches("backup-(?:list|undo-preview|save|preview [1-9][0-9]?|undo " + FP + "|restore [1-9][0-9]? " + FP + ") (?:ko|en|auto)");
        }
        if (action.startsWith("update ")) {
            return action.matches("update [0-9]{1,3}(?:\\.[0-9]{1,3}){3} [0-9a-f]{64}");
        }
        if (action.startsWith("climate-layout ")) {
            String[] parts = action.split(" ", -1);
            return parts.length == 3 && "cc_split".equals(parts[1])
                    && ("absent".equals(parts[2]) || ClimateLayoutSpec.isValidSpec(parts[2]));
        }
        if (action.startsWith("nav-")) return action.length() <= 540 && ROUTE.matcher(action).matches();
        if (action.startsWith("cc-preset-save ") || action.startsWith("cpcc-preset-save ")) {
            String[] args = action.split(" ", -1);
            if (args.length != 3 || args[1].length() != 1 || args[1].charAt(0) < '1' || args[1].charAt(0) > '3') return false;
            return "cc-preset-save".equals(args[0]) ? ClimateLayoutSpec.isValidSpec(args[2])
                    : CpClimateLayout.parse(args[2]) >= 0;
        }
        if (action.startsWith("cpcc-layout ")) {
            return CpClimateLayout.parse(action.substring("cpcc-layout ".length())) >= 0;
        }
        if (action.startsWith("cc-layout ")) {
            return ClimateLayoutSpec.isValidSpec(action.substring("cc-layout ".length()));
        }
        return action.length() <= 80 && CONTROL_ACTION.matcher(action).matches();
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ProcessStarter starter;
    private final long timeoutMs;
    private boolean busy;

    Bridge() {
        this(TIMEOUT_MS);
    }

    Bridge(long deadline) {
        this(new ProcessStarter() {
            @Override public Process start(String action) throws IOException {
                return new ProcessBuilder("/system/xbin/nemesis", "root", "-c", "exec " + CONTROL + action)
                        .redirectErrorStream(true).start();
            }
        }, deadline);
    }

    Bridge(ProcessStarter starter, long timeoutMs) {
        this.starter = starter;
        this.timeoutMs = timeoutMs;
    }

    synchronized boolean busy() {
        return busy;
    }

    synchronized boolean run(final String action, final Listener listener) {
        if (busy) return false;
        busy = true;
        new Thread(new Runnable() {
            @Override public void run() {
                final StringBuilder output = new StringBuilder();
                final int code = execute(action, output);
                final String reply;
                synchronized (output) { reply = output.toString(); }
                main.post(new Runnable() {
                    @Override public void run() {
                        synchronized (Bridge.this) { busy = false; }
                        listener.finished(action, code, reply);
                    }
                });
            }
        }, "danpung-control").start();
        return true;
    }

    /** Pre-validates ALL actions via allowedAction() under lock; runs sequentially on one background thread;
     *  aborts immediately on first exitCode != 0; posts once to main Looper. */
    synchronized boolean runBatch(final List<String> actions, final BatchListener listener) {
        if (busy || actions == null || actions.isEmpty() || listener == null) return false;
        final List<String> copy = new ArrayList<String>(actions.size());
        for (int i = 0; i < actions.size(); i++) {
            String action = actions.get(i);
            if (!allowedAction(action)) return false;
            copy.add(action);
        }
        busy = true;
        new Thread(new Runnable() {
            @Override public void run() {
                int applied = 0;
                int lastCode = 0;
                String failed = null;
                StringBuilder combined = new StringBuilder();
                for (int i = 0; i < copy.size(); i++) {
                    String action = copy.get(i);
                    StringBuilder out = new StringBuilder();
                    int code = execute(action, out);
                    String piece;
                    synchronized (out) { piece = out.toString(); }
                    if (piece.length() > 0 && combined.length() < OUTPUT_LIMIT) {
                        if (combined.length() > 0 && combined.charAt(combined.length() - 1) != '\n') {
                            combined.append('\n');
                        }
                        int room = OUTPUT_LIMIT - combined.length();
                        if (room > 0) {
                            combined.append(piece.length() <= room ? piece : piece.substring(0, room));
                        }
                    }
                    if (code != 0) {
                        lastCode = code;
                        failed = action;
                        break;
                    }
                    applied++;
                }
                final int appliedCount = applied;
                final int totalCount = copy.size();
                final String failedAction = failed;
                final int exitCode = lastCode;
                final String output = combined.toString();
                main.post(new Runnable() {
                    @Override public void run() {
                        synchronized (Bridge.this) { busy = false; }
                        listener.finished(appliedCount, totalCount, failedAction, exitCode, output);
                    }
                });
            }
        }, "danpung-control-batch").start();
        return true;
    }

    int execute(String action, final StringBuilder output) {
        long start = System.nanoTime();
        String kind = "rejected";
        int code = -1;
        try {
            if (!allowedAction(action)) {
                output.append(t("허용되지 않은 요청입니다. 화면 상태를 다시 확인하세요.\n", "Request rejected. Refresh the status and try again.\n"));
                return -1;
            }
            int space = action.indexOf(' ');
            // KitKat의 substring은 원래 char[]를 공유하므로 명령어 부분만 복사한다.
            char[] name = new char[space < 0 ? action.length() : space];
            action.getChars(0, name.length, name, 0);
            kind = new String(name);
            code = executeAllowed(action, output);
            return code;
        } finally {
            recordTiming(kind, code, System.nanoTime() - start);
        }
    }

    /** Overflow-safe monotonic remaining budget calculation across System.nanoTime() wraparound. */
    static long remainingNanos(long startNanos, long nowNanos, long budgetNanos) {
        long elapsed = nowNanos - startNanos;
        if (elapsed < 0L) elapsed = 0L;
        return budgetNanos - elapsed;
    }

    /** Unsynchronized wrapper so KitKat Dalvik InputStreamReader (which sets Reader.lock = stream)
     *  never holds procIn's monitor across blocking pipe read() while ProcessInputStream.close()
     *  acquires synchronized(procIn). close() is a no-op because executeAllowed() closes procIn. */
    static InputStream wrapForReader(final InputStream stream) {
        if (stream == null) return null;
        return new InputStream() {
            @Override public int read() throws IOException {
                return stream.read();
            }

            @Override public int read(byte[] b, int off, int len) throws IOException {
                return stream.read(b, off, len);
            }

            @Override public int available() throws IOException {
                return stream.available();
            }

            @Override public void close() {
                // Intentionally no-op: executeAllowed()'s finally block owns closing procIn.
            }
        };
    }

    private static void closeQuietly(InputStream stream) {
        if (stream == null) return;
        try {
            stream.close();
        } catch (IOException ignored) {
        }
    }

    private int executeAllowed(String action, final StringBuilder output) {
        final long budgetNanos = TimeUnit.MILLISECONDS.toNanos(Math.max(0L, timeoutMs));
        final long startNanos = System.nanoTime();
        final AtomicBoolean closing = new AtomicBoolean(false);
        Process process = null;
        InputStream procIn = null;
        Thread reader = null;
        boolean destroyed = false;
        try {
            if (remainingNanos(startNanos, System.nanoTime(), budgetNanos) <= 0L) {
                throw new TimeoutException();
            }
            process = starter.start(action);
            process.getOutputStream().close();
            final Process running = process;
            final InputStream stream = running.getInputStream();
            procIn = stream;
            final InputStream unlockedStream = wrapForReader(stream);
            reader = new Thread(new Runnable() {
                @Override public void run() {
                    InputStreamReader in = null;
                    try {
                        in = new InputStreamReader(unlockedStream, "UTF-8");
                        char[] block = new char[1024];
                        int count;
                        while (!closing.get() && (count = in.read(block)) != -1) {
                            synchronized (output) {
                                if (closing.get()) break;
                                int kept = Math.min(count, OUTPUT_LIMIT - output.length());
                                if (kept > 0) output.append(block, 0, kept);
                            }
                        }
                    } catch (Exception closed) {
                        if (!closing.get()) {
                            synchronized (output) {
                                if (!closing.get()) {
                                    output.append(t("출력을 읽지 못했습니다.\n", "Could not read the response.\n"));
                                }
                            }
                        }
                    } finally {
                        if (in != null) {
                            try { in.close(); } catch (IOException ignored) {}
                        }
                    }
                }
            }, "danpung-control-output");
            reader.setDaemon(true);
            reader.start();
            long waitNanos = remainingNanos(startNanos, System.nanoTime(), budgetNanos);
            if (waitNanos <= 0L) {
                throw new TimeoutException();
            }
            // API 17에는 시간 제한을 받는 Process.waitFor가 없다. 데몬은 종료를,
            // Bridge 작업 스레드는 그 결과를 마감까지만 기다린다.
            FutureTask<Integer> exit = new FutureTask<Integer>(new Callable<Integer>() {
                @Override public Integer call() throws InterruptedException {
                    return running.waitFor();
                }
            });
            Thread waiter = new Thread(exit, "danpung-control-wait");
            waiter.setDaemon(true);
            waiter.start();
            int code;
            try {
                code = exit.get(waitNanos, TimeUnit.NANOSECONDS);
            } finally {
                exit.cancel(true);
            }
            long drainNanos = Math.min(
                    READER_DRAIN_CAP_NANOS,
                    remainingNanos(startNanos, System.nanoTime(), budgetNanos));
            if (drainNanos > 0L) {
                long joinMs = drainNanos / 1000000L;
                int joinNs = (int) (drainNanos % 1000000L);
                if (joinMs > 0L || joinNs > 0) {
                    reader.join(joinMs, joinNs);
                }
            }
            return code;
        } catch (TimeoutException timeout) {
            closing.set(true);
            if (process != null) {
                process.destroy();
                destroyed = true;
            }
            synchronized (output) { output.append(t("응답이 없습니다. 차량 쪽 작업은 계속될 수 있습니다.\n", "No response. The vehicle may still be working.\n")); }
            return -1;
        } catch (InterruptedException interrupted) {
            closing.set(true);
            if (process != null) {
                process.destroy();
                destroyed = true;
            }
            Thread.currentThread().interrupt();
            synchronized (output) { output.append(t("실행이 중단되었습니다.\n", "Operation interrupted.\n")); }
            return -1;
        } catch (Exception error) {
            closing.set(true);
            if (process != null) {
                process.destroy();
                destroyed = true;
            }
            synchronized (output) {
                output.append(t("실행하지 못했습니다. NEMESIS와 본 패키지 설치 상태를 확인하세요.\n", "Could not start. Check the NEMESIS and Danpung installations.\n"));
            }
            return -1;
        } finally {
            closing.set(true);
            if (process != null && !destroyed) {
                process.destroy();
            }
            if (reader != null) {
                reader.interrupt();
            }
            if (procIn != null) {
                if (reader != null && reader.isAlive()) {
                    final InputStream toClose = procIn;
                    Thread closer = new Thread(new Runnable() {
                        @Override public void run() {
                            closeQuietly(toClose);
                        }
                    }, "danpung-control-close");
                    closer.setDaemon(true);
                    closer.start();
                } else {
                    closeQuietly(procIn);
                }
            }
            synchronized (output) {
                // Barrier: wait for any in-flight reader append that saw closing==false.
            }
        }
    }
}
