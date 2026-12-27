// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.manager;

import static kr.danpung.manager.UiText.t;

import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.Looper;
import android.widget.TextView;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * 정보 탭의 업데이트. 확인, 받기, 설치 요청을 작업 스레드에서 하나씩 실행하고 결과를 카드의 상태 줄에 적는다.
 * 앱을 열 때 하루 한 번 새 버전만 조용히 확인하고, 받기와 설치는 사용자가 누를 때만 한다. job은 화면 스레드에서만 바꾼다.
 */
class AppUpdate {
    static final UpdateVersion CURRENT = UpdateVersion.parse(About.VERSION);
    private static final String CHECKED = "update_checked", FOUND = "update_found";
    private static final int MB = 1000 * 1000;
    /** 설치를 마치면 이전 기록을 비우는 첫 버전. 더 낮은 버전의 설치 과정은 기록을 그대로 둔다. */
    private static final UpdateVersion EMPTIES = UpdateVersion.parse("1.0.4-r1");
    /** 첫 목록에 보이는 이전 버전의 수. 더 많으면 800x480에서 목록이 창보다 길어진다. */
    private static final int NEAR = 3;

    /** 저장하는 로그에 남는 결과 번호. 숫자만 남으므로 순서를 바꾸지 않고 뒤에만 더한다. DCore의 거절은 98, 여기 없는 낱말은 99다. */
    private static final List<String> CODES = Arrays.asList("current", "newer", "unknown", "offline", "modem", "modem_unknown", "clock",
            "refused", "timeout", "connection", "trust", "redirect", "limit", "missing", "range", "http", "cancelled", "data", "size",
            "damaged", "package", "differs", "space", "write", "state", "ready", "queued", "unanswered", "unfinished", "vehicle",
            "nemesis", "installed", "unchecked");

    private final Handler main = new Handler(Looper.getMainLooper());
    private final MainActivity app;
    private final Bridge bridge;
    private AlertDialog dialog;
    private Job job;
    /** 읽은 지 이만큼 지난 모뎀 옵션은 다시 읽는다. NEMESIS 1.17.4는 옵션을 끄면 앱의 모뎀 연결을 스스로 막지만 이전 버전은 막지 않는다. */
    int againMs = 10000;
    /** 마지막으로 읽은 net_modem. 읽지 못했으면 빈 값이다. */
    private volatile String option = "";
    /** opened는 앱을 연 뒤 자동 확인을 아직 하지 않았는지, seen은 마지막 결과를 화면에 보였는지, watched는 작업이 끝날 때 진행 창이 떠 있었는지다. */
    private boolean opened, seen, watched;
    /** 마지막 결과. 언어를 바꾸면 다시 옮길 수 있게 글이 아니라 단어로 둔다. DCore가 거절한 이유는 앞에 -를 붙인다. */
    private String word = "";
    /** 누른 작업. 결과를 적을 파일 이름이다. */
    private String step = "check";
    private long retryAt;
    private UpdateVersion subject;
    /** 업데이트 작업이 마지막으로 읽은 차량 상태와 목록. 읽지 못했으면 null. */
    private StatusModel car;
    private UpdateCatalog.Listing listing;
    /** 목록을 다시 확인하거나 파일을 받아도 먼저 맡긴 설치의 시한은 바뀌지 않는다. */
    private Runnable stuck;
    // The install is asynchronous. Its deadline and acknowledgement are
    // independent of a check or download performed while it is pending.
    private boolean overdue, warningSeen;

    private void clearInstallTimer() {
        if (stuck != null) main.removeCallbacks(stuck);
        stuck = null;
    }

    /** 설치가 되면 NEMESIS가 앱을 먼저 지운다. 실패는 앱에 알려 주지 않는다. */
    private final class InstallTimer implements Runnable {
        @Override public void run() {
            if (stuck != this) return;
            clearInstallTimer();
            overdue = true;
            warningSeen = false;
            if ("queued".equals(word)) word = "";
            record("install", 1, "unfinished");
            render();
        }
    }

    AppUpdate(MainActivity app, Bridge bridge) {
        this.app = app;
        this.bridge = bridge;
    }

    // 시험은 아래 둘을 바꿔 인터넷에 접속하지 않는다.
    UpdateNetwork network(Modem modem) { return new AppNetwork(app, modem); }

    UpdateHttp http(UpdateNetwork network) throws UpdateFailure { return new UpdateHttp(network); }

    private UpdateStore store() { return new UpdateStore(new File(app.getFilesDir(), "update")); }

    private String nemesis() {
        try {
            return app.getPackageManager().getPackageInfo("com.nemesis.manager", 0).versionName;
        } catch (PackageManager.NameNotFoundException missing) {
            return null;
        }
    }

    private static boolean modem(StatusModel state) { return state != null && "1".equals(state.get("net_modem", "")); }

    private static boolean registered(StatusModel state) { return "verified".equals(state.get("compat_tier", "")); }

    /** 작업 하나가 쓰는 모뎀 옵션. 켜져 있으면 받는 동안에도 다시 읽고, 켜졌다고 읽지 못하면 그 작업이 끝날 때까지 쓰지 않는다. */
    final class Modem {
        private boolean on;
        private long read = System.nanoTime();

        Modem(StatusModel state) { on = modem(state); }

        synchronized boolean on() {
            if (on && System.nanoTime() - read >= againMs * 1000000L) {
                on = modem(state());
                read = System.nanoTime();
            }
            return on;
        }
    }

    /** 누른 작업마다 새로 읽는다. 읽지 못하면 null이며 모뎀은 꺼진 것으로 본다. */
    private StatusModel state() {
        StringBuilder out = new StringBuilder();
        int code = bridge.execute("ui-state", out);
        StatusModel state;
        synchronized (out) { state = StatusModel.parse(out.toString()); }
        boolean valid = state.validState(code);
        option = valid ? state.get("net_modem", "") : "";
        return valid ? state : null;
    }

    // ---- 작업 ----

    /** 작업 하나. work()는 작업 스레드에서 실행하고, 돌려준 일은 화면 스레드에서 한다. */
    private abstract class Job extends UpdateWatch implements Runnable {
        /** DCore에 설치를 맡기면 되돌릴 수 없어 취소 버튼을 두지 않는다. */
        boolean stoppable = true;
        private long done, total;
        private int shown = -1;

        /** 진행 중에 보일 말. 비어 있으면 화면에 알리지 않는 작업이다. */
        abstract String title();
        abstract Runnable work() throws UpdateFailure;

        /** 취소 버튼. */
        void stop() { cancel(); }

        @Override void progress(long done, long total) {
            int percent = total > 0 ? (int) (done * 100 / total) : (int) (done / MB);
            synchronized (this) {
                this.done = done;
                this.total = total;
            }
            if (percent == shown) return;
            shown = percent;
            main.post(new Runnable() {
                @Override public void run() {
                    if (job != Job.this) return;
                    render();
                    if (showing()) dialog.setMessage(status());
                }
            });
        }

        synchronized String status() {
            if (done == 0) return title();
            return title() + "\n" + (total > 0 ? done * 100 / total + "%  ·  " + mb(done) + " / " + mb(total) : mb(done)) + " MB";
        }

        @Override public void run() {
            Runnable next;
            try {
                next = work();
            } catch (final UpdateFailure failure) {
                next = new Runnable() {
                    @Override public void run() { result(failure.word, failure.retryAt, null); }
                };
            }
            final Runnable last = next;
            main.post(new Runnable() {
                @Override public void run() {
                    if (job != Job.this) return;
                    watched = showing();
                    if (busy()) close();
                    job = null;
                    if (last != null) last.run();
                    render();
                }
            });
        }
    }

    private static String mb(long bytes) { return String.format(Locale.US, "%.1f", bytes / (double) MB); }

    /** 조용한 확인은 누른 작업에 자리를 내준다. */
    private void start(Job next) {
        if (job != null) job.cancel();
        job = next;
        render();
        showJob();
        // 화면을 먼저 그린다. 받은 양은 언제나 아래 progress()의 한 번으로 카드와 창에 함께 나온다.
        new Thread(next, "danpung-app-update").start();
    }

    private boolean busy() { return job != null && !job.title().isEmpty(); }

    private void result(String word, long retryAt, UpdateVersion subject) {
        result(word, retryAt, subject, false);
    }

    /** 설치 준비 결과와 실제 update 응답을 구분한다. 대기열 사용 중이면 앞선 설치가 계속될 수 있다. */
    private void result(String word, long retryAt, UpdateVersion subject, boolean updateReply) {
        word = exact(word);
        // A denied or unanswered second request cannot cancel the first.
        if (updateReply && "queued".equals(word)) {
            clearInstallTimer();
            overdue = warningSeen = false;
            stuck = new InstallTimer();
            main.postDelayed(stuck, 5 * 60 * 1000);
        }
        record(step, 1, word);
        seen = false;
        this.word = word;
        this.retryAt = retryAt;
        this.subject = subject;
    }

    /** 꺼져 있다고 읽은 것과 읽지 못한 것은 운전자가 할 일이 다르다. */
    private String exact(String word) { return "modem".equals(word) && !"0".equals(option) ? "modem_unknown" : word; }

    /** 저장하는 로그가 마지막 결과를 보여 주도록 숫자 한 줄을 남긴다. by는 0 자동, 1 버튼이다. DCore의 ctl/update.rs가 읽는다. */
    private void record(String step, int by, String word) {
        if (word.isEmpty()) return;
        int code = word.startsWith("-") ? 98 : CODES.indexOf(word);
        String line = "v=1 at=" + System.currentTimeMillis() / 1000 + " by=" + by + " rc=" + (code < 0 ? 99 : code) + "\n";
        try {
            FileOutputStream out = new FileOutputStream(new File(app.getFilesDir(), "update." + step));
            try {
                out.write(line.getBytes("US-ASCII"));
            } finally {
                out.close();
            }
        } catch (IOException ignored) {
            // 남기지 못해도 업데이트는 그대로 한다.
        }
    }

    /** 요청을 보내도 되는 연결일 때만 시각을 남긴다. 실패해도 다음 날까지 자동으로 다시 묻지 않는다. */
    private UpdateHttp ask(UpdateNetwork network) throws UpdateFailure {
        network.check();
        memory().edit().putString(CHECKED, Long.toString(network.now())).apply();
        return http(network);
    }

    private SharedPreferences memory() { return app.getSharedPreferences("ui", Context.MODE_PRIVATE); }

    // ---- 확인 ----

    /** 앱이 화면에 나올 때. 받은 파일이나 설치 요청이 아닌 지난 결과는 지운다. 앱을 나간 동안 나온 결과는 한 번 보인 다음에 지운다. */
    void opened() {
        opened = true;
        if (seen && !"ready".equals(word) && !"queued".equals(word)) word = "";
        if (warningSeen) overdue = warningSeen = false;
        seen = false;
        render();
    }

    /** 앱을 연 뒤 처음 읽은 상태로 하루 한 번 새 버전만 확인한다. 실패는 알리지 않는다. */
    void daily(StatusModel status) {
        if (!opened) return;
        opened = false;
        final UpdateNetwork network = network(new Modem(status));
        if (job != null || !UpdateNetwork.due(lastCheck(), network.now())) return;
        option = status.get("net_modem", "");
        if (network.type() < 0) {
            record("check", 0, "offline");
            return;
        }
        start(new Job() {
            @Override String title() { return ""; }
            @Override Runnable work() {
                try {
                    final UpdateVersion latest = UpdateCatalog.latest(ask(network), this);
                    return new Runnable() {
                        @Override public void run() {
                            found(latest);
                            record("check", 0, latest.compareTo(CURRENT) > 0 ? "newer" : "current");
                        }
                    };
                } catch (final UpdateFailure silent) {
                    return new Runnable() {
                        @Override public void run() { record("check", 0, exact(silent.word)); }
                    };
                }
            }
        });
    }

    private long lastCheck() {
        String saved = memory().getString(CHECKED, "");
        return saved.matches("[0-9]{1,15}") ? Long.parseLong(saved) : 0;
    }

    private void found(UpdateVersion latest) { memory().edit().putString(FOUND, latest.toString()).apply(); }

    /** 지금보다 새 버전. 없거나 모르면 null. */
    private UpdateVersion newer() {
        UpdateVersion found = UpdateVersion.parse(memory().getString(FOUND, ""));
        return found != null && found.compareTo(CURRENT) > 0 ? found : null;
    }

    /** ‘업데이트’ 버튼. */
    void press() {
        if (!app.shown()) return;
        if (busy()) {
            showJob();
            return;
        }
        step = "check";
        start(new Job() {
            @Override String title() { return t("새 버전을 확인하고 있습니다.", "Checking for a new version."); }

            /** 차량 상태를 읽는 동안에는 멈출 수 없으므로 기다리지 않고 놓는다. 늦게 온 답은 버려진다. */
            @Override void stop() {
                if (job != this) return;
                cancel();
                job = null;
                result("", 0, null);
                record("check", 1, "cancelled");
                render();
            }

            @Override Runnable work() {
                final StatusModel seen = state();
                UpdateCatalog.Listing read = null;
                UpdateFailure failure = null;
                try {
                    read = UpdateCatalog.load(ask(network(new Modem(seen))), CURRENT, this);
                } catch (UpdateFailure stopped) {
                    failure = stopped;
                }
                final UpdateCatalog.Listing got = read;
                final UpdateFailure why = failure;
                return new Runnable() {
                    @Override public void run() {
                        car = seen;
                        listing = got;
                        if (got != null) {
                            found(got.releases.get(0).version);
                            result(got.state(CURRENT), 0, null);
                        } else {
                            result(why.word, why.retryAt, null);
                        }
                        if (watched && !rows().isEmpty()) choose(false);
                    }
                };
            }
        });
    }

    // ---- 고르기 ----

    private static final class Row implements Comparable<Row> {
        final UpdateVersion version;
        /** 목록에 없으면 null. */
        final UpdateCatalog.Release release;
        /** 받아 두지 않았거나 목록의 지문과 다르면 null. */
        final UpdateStore.Saved saved;

        Row(UpdateVersion version, UpdateCatalog.Release release, UpdateStore.Saved saved) {
            this.version = version;
            this.release = release;
            this.saved = saved;
        }

        boolean older() { return version.compareTo(CURRENT) < 0; }

        /** 설정을 많이 잃거나 앱에서 설치할 수 없는 이전 버전은 한 번 더 들어가야 보인다. */
        boolean deep() {
            String[] known = UpdateOffer.older(version);
            return older() && (known == null || Arrays.asList(known).contains("old_step"));
        }

        String label() {
            int order = version.compareTo(CURRENT);
            return version + "   " + (order > 0 ? t("새 버전", "New") : order == 0 ? t("설치됨", "Installed") : t("이전 버전", "Older"))
                    + (saved != null ? t(" · 받음", " · Downloaded") : "");
        }

        @Override public int compareTo(Row other) { return other.version.compareTo(version); }
    }

    private List<Row> rows() {
        List<Row> rows = new ArrayList<Row>();
        List<UpdateStore.Saved> saved = store().list();
        if (listing != null) for (UpdateCatalog.Release release : listing.releases) {
            UpdateStore.Saved mine = null;
            for (int i = saved.size() - 1; i >= 0; i--) if (saved.get(i).version.equals(release.version)) {
                UpdateStore.Saved file = saved.remove(i);
                if (release.sha256 == null || release.sha256.equals(file.sha256)) mine = file;
            }
            rows.add(new Row(release.version, release, mine));
        }
        for (UpdateStore.Saved file : saved) rows.add(new Row(file.version, null, file));
        Collections.sort(rows);
        return rows;
    }

    private void choose(final boolean deep) {
        final List<Row> rows = new ArrayList<Row>();
        List<String> labels = new ArrayList<String>();
        boolean more = false;
        int near = 0;
        for (Row row : rows()) {
            boolean hidden = row.deep() || row.older() && ++near > NEAR;
            if (hidden != deep) {
                more |= hidden;
                continue;
            }
            rows.add(row);
            labels.add(row.label());
        }
        if (more) labels.add(t("이전 버전 더 보기", "More older versions"));
        String title = deep ? t("이전 버전", "Older versions") : listing == null
                ? message() + "\n" + t("받아 둔 버전은 설치할 수 있습니다.", "You can still install a downloaded version.") : message();
        show(app.titledDialog(title).setItems(labels.toArray(new String[0]), new DialogInterface.OnClickListener() {
            @Override public void onClick(DialogInterface window, int which) {
                if (which >= 0 && which < rows.size()) offer(rows.get(which));
                else if (which == rows.size()) choose(true);
            }
        }).setNegativeButton(t("닫기", "Close"), null));
    }

    /** 고른 버전의 이유와 잃는 것을 적고, 받기나 설치를 묻는다. */
    private void offer(final Row row) {
        UpdateOffer offer = car == null ? null : UpdateOffer.of(row.version, CURRENT, nemesis(), registered(car));
        String refuse = offer == null ? "state" : offer.refuse == null && car.on("reboot_pending") ? "restart" : offer.refuse;
        final boolean receive = row.saved == null;
        // 이 두 이유는 운전자가 없앨 수 있으므로 미리 받아 둘 수 있다.
        boolean allowed = refuse == null || receive && ("nemesis".equals(refuse) || "restart".equals(refuse));
        final String lost = allowed && !receive ? lostRecords(row.version, car) : "";
        boolean empties = row.version.compareTo(EMPTIES) >= 0;
        StringBuilder body = new StringBuilder();
        if (refuse != null) body.append(told(refuse)).append("\n\n");
        if (allowed) {
            int head = body.length();
            // 표에 적은 버전은 공개한 뒤에 대조했으므로 알리지 않는다.
            String doubt = !offer.notices.contains("settings_newer") ? "" : listing == null ? "unsure" : listing.doubt(row.version);
            for (String notice : offer.notices) {
                String line = notice(notice);
                // 줄을 늘리면 800x480에서 P단 안내가 창 밖으로 밀리므로 이전 버전이라는 줄을 바꿔 적는다. 지워질 기록은 1.0.4-r1부터 아래에 따로 적는다.
                if ("older".equals(notice)) {
                    if (!receive && !doubt.isEmpty()) line = notice(doubt);
                    if (!lost.isEmpty() && !empties) line = lost + (doubt.isEmpty() ? "" : "\n· " + line);
                }
                if (!line.isEmpty()) body.append("· ").append(line).append('\n');
            }
            if (receive && !doubt.isEmpty()) body.append("· ").append(notice("unlisted")).append('\n');
            if (body.length() > head) body.append('\n');
            if (!lost.isEmpty() && empties) body.append(t("저장하지 않은 기록이 있습니다. (", "You have unsaved records: ")).append(lost)
                .append(t(")\n설치가 끝나면 모두 지워집니다. 필요하면 먼저 USB에 저장하세요.\n\n",
                    ".\nThe install deletes them. Save them to USB first if you need them.\n\n"));
            body.append(receive ? receiveText(row.release.size, refuse == null) : installText());
        }
        AlertDialog.Builder window = app.titledDialog(row.version + "  ·  " + (!allowed ? t("설치할 수 없음", "Unavailable")
                : receive ? t("받기", "Download") : t("설치", "Install"))).setMessage(body.toString().trim())
                .setNegativeButton(allowed ? t("취소", "Cancel") : t("닫기", "Close"), null);
        if (allowed) window.setPositiveButton(receive ? t("받기", "Download") : t("설치", "Install"), new DialogInterface.OnClickListener() {
            @Override public void onClick(DialogInterface dialog, int which) {
                if (!app.shown() || busy()) return;
                if (receive) download(row.release); else install(row, lost);
            }
        });
        if (!lost.isEmpty()) window.setNeutralButton(t("USB에 저장", "Save to USB"), new DialogInterface.OnClickListener() {
            @Override public void onClick(DialogInterface dialog, int which) { app.saveRecords(); }
        });
        show(window);
    }

    /**
     * 이 버전을 설치하면 지워지거나 그 버전에서 저장할 수 없는 기록. 화면의 상태는 앱을 연 때의 것일 수 있어 작업이 읽은 상태로 센다.
     * 1.0.4보다 낮은 버전은 앞의 10건만 읽고, 1.0.0-r4에는 오류 기록이 없다. 그 경우에는 창에 적을 말을 돌려준다.
     */
    private static String lostRecords(UpdateVersion version, StatusModel car) {
        if (version.compareTo(EMPTIES) >= 0) return car.unsavedRecords();
        boolean none = "1.0.0-r4".equals(version.toString());
        if (car.number("incidents", 0) <= (none ? 0 : 10)) return "";
        return none ? t("이전 버전은 오류 기록을 읽지 못합니다. 먼저 저장하세요.", "This older version saves no error records. Save first.")
            : t("이전 버전이라 오류 기록을 10건까지만 저장할 수 있습니다. 먼저 USB에 저장하세요.", "This older version can save only 10 error records. Save yours to USB first.");
    }

    private static String receiveText(long size, boolean asked) {
        return (size > 0 ? t("크기 ", "Size ") + mb(size) + " MB. " : "")
                + (asked ? t("받은 뒤 설치할지 다시 묻습니다.", "You will be asked before it is installed.") : "");
    }

    private static String installText() {
        return t("설치하는 동안 단풍 앱이 닫힙니다. 받아 둔 파일과 앱 언어 선택은 지워집니다.\n\n",
                "Danpung closes during the install. Downloaded files and the app language choice are deleted.\n\n")
            + t("설치가 끝나면 답하지 않아도 25초 뒤 차량 화면이 자동으로 다시 시작합니다. NEMESIS 창에서 ‘Later’(나중에)를 눌러야만 멈춥니다.\n\n",
                "After the install the head unit restarts by itself in 25 seconds, even without an answer. Only ‘Later’ in the NEMESIS window stops it.\n\n")
            + t("다시 시작이 끝날 때까지 P단에 세워 두세요.", "Stay parked in P until the restart is over.");
    }

    // ---- 받기와 설치 ----

    private void download(final UpdateCatalog.Release release) {
        step = "get";
        start(new Job() {
            @Override String title() { return release.version + t(" 받는 중", " · Downloading"); }
            @Override Runnable work() throws UpdateFailure {
                UpdateNetwork network = network(new Modem(state()));
                network.check();
                final UpdateStore.Saved saved = store().download(http(network), release, this);
                final StatusModel after = state(); // 받는 동안 기록이 늘었을 수 있다.
                return new Runnable() {
                    @Override public void run() {
                        if (after != null) car = after;
                        result("ready", 0, saved.version);
                        if (watched) offer(new Row(saved.version, release, saved));
                    }
                };
            }
        });
    }

    /** named는 창에 적은 기록이다. 그 뒤에 기록이 달라졌으면 맡기지 않고 다시 묻는다. */
    private void install(final Row row, final String named) {
        if (app.editsPending()) return;
        final UpdateStore.Saved saved = row.saved;
        step = "install";
        start(new Job() {
            { stoppable = false; }
            @Override String title() { return saved.version + t(" 설치를 준비하고 있습니다.", " · Preparing to install"); }
            @Override Runnable work() throws UpdateFailure {
                final StatusModel seen = state();
                if (seen == null) throw new UpdateFailure("state");
                String lost = lostRecords(saved.version, seen);
                if (!lost.isEmpty() && !lost.equals(named)) return new Runnable() {
                    @Override public void run() {
                        car = seen;
                        result("ready", 0, saved.version);
                        if (watched) offer(row);
                    }
                };
                UpdateStore store = store();
                UpdatePackage ready = store.prepare(saved, CURRENT, nemesis(), registered(seen), this);
                check();
                StringBuilder out = new StringBuilder();
                int code;
                try {
                    code = bridge.execute("update " + ready.version.packageVersion() + " " + ready.sha256, out);
                } finally {
                    store.clearPackage();
                }
                StatusModel reply;
                synchronized (out) { reply = StatusModel.parse(out.toString()); }
                final String answer = code == 0 && "queued".equals(reply.get("update", "")) ? "queued"
                        : code <= 0 ? "unanswered" : "-" + reply.get("update_error", "");
                return new Runnable() {
                    @Override public void run() {
                        car = seen;
                        result(answer, 0, null, true);
                    }
                };
            }
        });
    }

    // ---- 창과 상태 줄 ----

    private boolean showing() { return dialog != null && dialog.isShowing(); }

    private void show(AlertDialog.Builder window) {
        close();
        if (!app.shown()) return;
        dialog = window.show();
        dialog.setCanceledOnTouchOutside(false);
        // 기본 크기에서는 800과 1280 화면에서 이전 버전의 설치 안내가 창을 넘쳐 다시 시작과 P단 안내가 가려진다.
        TextView body = (TextView) dialog.findViewById(android.R.id.message);
        if (body != null) body.setTextSize(15);
    }

    /** 창을 닫아도 작업은 이어진다. 그때는 끝나도 창을 열지 않고 카드에만 적으며, ‘업데이트’를 누르면 다시 보인다. */
    private void showJob() {
        if (!busy()) return;
        final Job shown = job;
        AlertDialog.Builder window = app.titledDialog(t("업데이트", "Update")).setMessage(shown.status())
                .setPositiveButton(t("숨기기", "Hide"), null);
        if (shown.stoppable) window.setNegativeButton(t("취소", "Cancel"), new DialogInterface.OnClickListener() {
            @Override public void onClick(DialogInterface dialog, int which) { shown.stop(); }
        });
        show(window);
    }

    void close() {
        if (dialog != null) dialog.dismiss();
        dialog = null;
    }

    void destroy() {
        close();
        clearInstallTimer();
        if (job != null) job.cancel();
        job = null;
    }

    /** 정보 탭 이름 아래에 적을 말. */
    String note(String build) { return newer() == null ? build : t("새 버전 ", "New ") + newer(); }

    void render() {
        boolean running = busy();
        if (!running && app.updateVisible()) {
            seen = true;
            if (overdue && !showing()) warningSeen = true;
        }
        if (stuck != null || overdue) {
            boolean failed = !running && fault();
            boolean detailReady = failed || "ready".equals(word) || "cancelled".equals(word);
            String detail = running ? job.status() : detailReady ? said() : "";
            String line = reason(overdue ? "unfinished" : "queued");
            if (!detail.isEmpty()) line += "\n" + detail;
            String notice = overdue && !running ? news() : "";
            if (!notice.isEmpty()) line += "\n" + notice;
            app.updateState(line, overdue || failed ? DanpungColors.CRIMSON : DanpungColors.EMERALD);
            return;
        }
        app.updateState(busy() ? job.status() : message(), busy() ? DanpungColors.SKY : fault() ? DanpungColors.CRIMSON
                : "current".equals(word) || "queued".equals(word) ? DanpungColors.EMERALD : DanpungColors.AMBER);
    }

    private boolean fault() {
        return !Arrays.asList("", "newer", "current", "unknown", "ready", "queued", "cancelled").contains(word);
    }

    private String news() {
        UpdateVersion version = newer();
        return version == null ? "" : t("새 버전이 있습니다. ", "New version available. ") + CURRENT + " → " + version;
    }

    private String message() {
        String news = news();
        String said = word.isEmpty() ? "" : "newer".equals(word) ? news : said(), more = "";
        // 실패한 업데이트에서 되돌린 이전 버전도 다시 시작해야 적용되므로 어느 버전인지 적는다.
        if (fault()) more = news;
        else if (!"queued".equals(word) && app.previewStatus().on("reboot_pending"))
            more = t("설치했습니다. 다시 시작하면 적용됩니다. (", "Installed. Restart to apply it. (") + CURRENT + ")";
        if (!said.isEmpty() || !more.isEmpty()) return said + (said.isEmpty() || more.isEmpty() ? "" : "\n") + more;
        return !news.isEmpty() ? news : t("앱을 열 때 하루 한 번 새 버전을 확인합니다. 받기와 설치는 직접 누를 때만 합니다.",
                "Checks for a new version once a day when the app opens. It downloads and installs only when you ask.");
    }

    private String said() {
        if ("ready".equals(word)) return subject + t(" 받기를 마쳤습니다. 설치하려면 ‘업데이트’에서 고르세요.", " is downloaded. Choose it under ‘Update’ to install.");
        if ("limit".equals(word)) return t("GitHub 조회 횟수 제한에 걸렸습니다. ", "GitHub’s request limit was reached. ") + (retryAt > 0
                ? String.format(Locale.US, t("%tH:%<tM 이후에 다시 확인하세요.", "Check again after %tH:%<tM."), retryAt)
                : t("한 시간 뒤 다시 확인하세요.", "Check again in an hour."));
        if ("missing".equals(word) && "get".equals(step)) return t("GitHub에 이 버전의 정식 설치 파일이 없습니다. 다른 버전을 고르세요.",
                "GitHub has no official install file for this version. Choose another version.");
        return word.startsWith("-") ? refusal(word.substring(1), car) : told(word);
    }

    /** 시험판은 같은 번호의 정식판이 나와도 그 정식판이 아니다. */
    private String told(String word) {
        boolean listed = false;
        if (listing != null) for (UpdateCatalog.Release release : listing.releases) listed |= release.version.equals(CURRENT);
        return reason(listed && car != null && "fast-test".equals(car.get("build_tier", ""))
                && ("current".equals(word) || "installed".equals(word)) ? "trial" : word);
    }

    /** UpdateFailure와 UpdateOffer의 단어, 그리고 이 화면의 결과. */
    static String reason(String word) {
        switch (word) {
            case "current": return t("최신 버전입니다. (", "Up to date. (") + CURRENT + ")";
            case "trial": return t("같은 번호의 시험판이 설치되어 있습니다. 정식판은 USB로 설치하세요.",
                "A test build with the same number is installed. Install the official release from USB.");
            case "unknown": return t("최신 버전인지 확인하지 못했습니다. 잠시 뒤 다시 확인하세요.", "Could not confirm the newest version. Check again later.");
            case "queued": return t("NEMESIS에 설치를 맡겼습니다. 곧 단풍이 닫히고, 설치가 끝나면 25초 뒤 자동으로 다시 시작합니다. 그때까지 P단에 세워 두세요.",
                "NEMESIS is installing it. Danpung will close, and the head unit restarts 25 seconds after the install. Stay parked in P until then.");
            case "unfinished": return t("설치가 아직 끝나지 않았습니다. 출발하기 전에 NEMESIS Manager에서 상태를 확인하세요.",
                "The install has not finished. Check NEMESIS Manager before you drive.");
            case "unanswered": return t("설치 요청의 답을 받지 못했습니다. 설치가 시작됐을 수 있으니 NEMESIS Manager에서 확인하세요.",
                "No answer to the install request. It may have started. Check NEMESIS Manager.");
            case "state": return t("차량 상태를 읽지 못했습니다. 잠시 뒤 ‘업데이트’를 다시 누르세요.", "Could not read the vehicle status. Press ‘Update’ again in a moment.");
            case "offline": return t("인터넷에 연결되어 있지 않습니다. Wi-Fi나 핫스팟에 연결한 뒤 다시 확인하세요. USB 설치는 인터넷 없이 NEMESIS Manager에서 할 수 있습니다.",
                "No internet connection. Connect to Wi-Fi or a hotspot and check again. NEMESIS Manager can install from USB without internet.");
            case "modem": return t("지금은 차량 내장 통신망만 연결되어 있습니다. NEMESIS 설정의 ‘Use built-in modem for network services’가 꺼져 있어 사용하지 않았습니다. Wi-Fi나 핫스팟에 연결하세요.",
                "Only the car’s built-in modem is connected. It was not used because ‘Use built-in modem for network services’ is off in NEMESIS. Connect to Wi-Fi or a hotspot.");
            case "modem_unknown": return t("차량 내장 통신망을 써도 되는지 확인하지 못해 사용하지 않았습니다. Wi-Fi나 핫스팟에 연결하거나 잠시 뒤 다시 시도하세요.",
                "Could not tell whether the car’s built-in modem may be used, so it was not used. Connect to Wi-Fi or a hotspot, or try again in a moment.");
            case "clock": return t("차량 시각이 맞지 않아 안전하게 연결할 수 없습니다. 날짜와 시각을 맞춘 뒤 다시 확인하세요.",
                "The car’s clock is wrong, so a secure connection is not possible. Set the date and time, then check again.");
            case "refused": return t("연결이 거절됐습니다. NEMESIS에서 모뎀 사용을 방금 켰다면 10초 뒤 다시 시도하세요.",
                "Connection refused. If you just allowed the modem in NEMESIS, try again in 10 seconds.");
            case "timeout": return t("GitHub가 응답하지 않습니다. 잠시 뒤 다시 시도하세요.", "GitHub is not responding. Try again later.");
            case "connection": return t("연결이 끊겼습니다. 다시 시도하세요. 받던 파일은 이어서 받습니다.", "The connection was interrupted. Try again. A partial download will resume.");
            case "trust": return t("GitHub 인증서를 확인하지 못해 연결하지 않았습니다. 다른 네트워크에서 다시 시도하거나 USB로 설치하세요.",
                "GitHub’s certificate could not be verified, so nothing was loaded. Try another network or install from USB.");
            case "cancelled": return t("취소했습니다. 받던 파일은 다음에 이어서 받습니다.", "Cancelled. A partial download will resume next time.");
            case "damaged": return t("받은 파일이 원본과 달라 지웠습니다. 다시 받아 주세요.", "The file did not match the original and was deleted. Download it again.");
            case "package": return t("단풍 정식 설치 파일의 형식이 아니거나 고른 버전과 달라 사용하지 않았습니다.",
                "Not used. The file is not in the format of a Danpung release or its version differs.");
            case "differs": return t("GitHub에 적힌 정보와 파일이 달라 받지 않았습니다. 잠시 뒤 다시 확인하세요.", "Not downloaded. The file does not match GitHub’s information. Check again later.");
            case "space": return t("차량 저장 공간이 부족합니다. 공간을 확보한 뒤 다시 시도하세요.", "Not enough storage in the car. Free some space and try again.");
            case "write": return t("차량에 파일을 저장하지 못했습니다. 다시 시도하세요.", "Could not save the file in the car. Try again.");
            case "vehicle": return t("등록되지 않은 차량이라 주차 상태를 확인할 수 없습니다. 설치 ZIP을 USB에 넣어 NEMESIS Manager에서 설치하세요.",
                "This vehicle is not registered, so its parked state cannot be checked. Install from USB with NEMESIS Manager.");
            case "nemesis": return t("앱에서 설치하려면 NEMESIS 1.17.4 이상이 필요합니다. 먼저 NEMESIS를 업데이트하세요. 이전 NEMESIS에서는 설치에 실패하면 단풍이 남지 않을 수 있습니다.",
                "Installing from the app needs NEMESIS 1.17.4 or newer. Update NEMESIS first. With an older NEMESIS a failed install can leave the car without Danpung.");
            case "restart": return t("먼저 차량 화면을 다시 시작해야 합니다. 다시 시작한 뒤 시도하세요.", "The head unit has to restart first. Try again after the restart.");
            case "installed": return t("지금 설치된 버전입니다.", "This version is installed now.");
            case "unchecked": return t("설정을 안전하게 되돌릴 수 있는지 확인하지 않은 이전 버전이라 앱에서 설치할 수 없습니다.",
                "The app cannot install this older version because the change of its settings was not checked.");
            default: return t("GitHub에서 설치 파일 정보를 읽지 못했습니다. 잠시 뒤 다시 시도하세요.", "Could not read the release information from GitHub. Try again later.");
        }
    }

    /** DCore의 update_error. 같은 단어라도 앱이 멈춘 이유와 뜻이 다를 수 있다. */
    static String refusal(String word, StatusModel car) {
        switch (word) {
            case "compat": return reason("vehicle");
            case "space": case "restart": return reason(word);
            case "nemesis": return t("NEMESIS가 1.17.4 이상인지 확인하지 못했습니다. NEMESIS를 업데이트하고 차량 화면을 다시 시작한 뒤 시도하세요.",
                "Could not confirm NEMESIS 1.17.4 or newer. Update NEMESIS, restart the head unit, then try again.");
            case "package": return t("NEMESIS에서 이 차에 설치할 수 있는 파일인지 확인하지 못해 설치하지 않았습니다. NEMESIS Manager에서 단풍 상태를 확인하세요.",
                "Not installed. NEMESIS did not confirm that this file can be installed in this car. Check Danpung in NEMESIS Manager.");
            case "depends": return t("이 버전에 필요한 NEMESIS 패키지가 없거나 오래되어 설치하지 않았습니다. NEMESIS를 업데이트한 뒤 다시 시도하세요.",
                "Not installed. This version needs a NEMESIS package that is missing or too old. Update NEMESIS, then try again.");
            case "busy": return t("단풍이 다른 작업을 하고 있습니다. 끝난 뒤 다시 시도하세요.", "Danpung is busy with another task. Try again when it is done.");
            case "queue": return t("NEMESIS가 다른 설치를 처리하고 있습니다. 끝난 뒤 다시 시도하세요.", "NEMESIS is handling another install. Try again when it is done.");
            case "park": return car.parkRefusal(t("P단과 차속 0을 확인한 뒤 다시 시도하세요.", "Park the vehicle and try again at zero speed."));
            case "settings": return t("끝나지 않은 설정 변경이 있거나 지금 설정을 보관하지 못했습니다. 차량 화면을 다시 시작한 뒤 시도하세요.",
                "A settings change is unfinished, or the current settings could not be kept. Restart the head unit and try again.");
            case "missing": case "damaged": return t("설치 파일을 넘기는 중에 문제가 생겨 설치하지 않았습니다. 다시 시도하세요.", "Not installed. The file could not be handed over intact. Try again.");
            case "refused": return t("NEMESIS가 설치를 받지 않았습니다. NEMESIS Manager에서 상태를 확인하세요.", "NEMESIS did not accept the install. Check its status in NEMESIS Manager.");
            default: return t("설치를 요청하지 못했습니다. 잠시 뒤 다시 시도하세요.", "Could not request the install. Try again later.");
        }
    }

    /** UpdateOffer의 알림. old_step은 목록에서만 쓴다. unlisted는 받기 창에, unsure와 absent는 설치 창에 적는다. */
    static String notice(String word) {
        switch (word) {
            case "older": return t("지금보다 이전 버전입니다.", "This version is older than the installed one.");
            case "no_updater": return t("이 버전에는 업데이트 기능이 없습니다. 다시 올리려면 USB가 필요합니다.", "This version has no updater. You need a USB stick to come back.");
            case "settings_lost": return t("이 버전에 없는 설정 6개를 잃습니다. 새 버튼을 넣은 공조 배치는 기본 배치로 보입니다.",
                "Six settings that this version does not have are lost. A climate layout with newer buttons appears as the default layout.");
            case "climate_on": return t("꺼 둔 공조가 다시 켜집니다.", "Climate turns on again if you turned it off.");
            case "climate_off": return t("CarPlay 공조와 테마가 꺼집니다. 설치한 뒤 다시 켜세요.", "CarPlay climate and theme turn off. Turn them on again after the install.");
            case "guidance_lost": return t("안내 필터를 쓰지 않으며 설정 5개를 더 잃습니다.", "Guidance filters are not used and five more settings are lost.");
            case "settings_newer": return t("설정은 유지하고, 이 버전이 모르는 것은 기본값이 됩니다.",
                "Settings are kept. What this version does not know returns to its default.");
            case "unlisted": return t("GitHub 조회 제한으로 공개를 중단한 버전인지 확인하지 못했습니다.",
                "GitHub’s request limit prevented a check whether this version was withdrawn.");
            case "unsure": return t("공개를 중단했는지 확인하지 못한 이전 버전입니다.", "Older version. Could not check whether it was withdrawn.");
            case "absent": return t("GitHub에서 공개를 중단했을 수 있는 이전 버전입니다.", "Older version, possibly withdrawn. GitHub does not list it.");
            default: return "";
        }
    }
}
