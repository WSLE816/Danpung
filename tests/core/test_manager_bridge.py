"""실제 관리 앱 Bridge·StatusModel·MainActivity 비동기 stop 계약을 호스트 JVM에서 검증한다."""
import importlib.util
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "tools"))
from build import compile_java, jdk

ASYNC_STOP_DRIVER = r'''package kr.danpung.manager;

import android.app.AlertDialog;
import android.os.Handler;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public final class AsyncStopUiTest {
    private static void check(String why, boolean ok) {
        if (!ok) throw new AssertionError("FAIL: " + why);
    }

    private static Process response(String text) {
        InputStream stream = new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
        return new Process() {
            @Override public InputStream getInputStream() { return stream; }
            @Override public OutputStream getOutputStream() { return new ByteArrayOutputStream(); }
            @Override public InputStream getErrorStream() { return new ByteArrayInputStream(new byte[0]); }
            @Override public int waitFor() { return 0; }
            @Override public int exitValue() { return 0; }
            @Override public void destroy() {}
        };
    }

    private static void setBridge(MainActivity act, Bridge bridge) throws Exception {
        Field f = MainActivity.class.getDeclaredField("bridge");
        f.setAccessible(true);
        f.set(act, bridge);
    }

    private static Object field(MainActivity act, String name) throws Exception {
        Field f = MainActivity.class.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(act);
    }

    private static void runStopScenario(String stopDoneOutput, boolean expectClearedBanner) throws Exception {
        AlertDialog.showCount = 0;
        Handler.delayed.clear();
        MainActivity act = new MainActivity();
        act.onCreate(null);
        List<String> requests = new ArrayList<String>();
        final String[] state = {
            "build=0.9.7-r2\njob=none\nrecording=1\nsession=1\nunsaved=1\n"
        };
        final String[] jobStatus = {
            "job=running\nkind=stop\nrc=0\n"
        };
        setBridge(act, new Bridge(action -> {
            requests.add(action);
            if ("ui-state".equals(action)) return response(state[0]);
            if ("stop".equals(action)) {
                state[0] = "build=0.9.7-r2\njob=running\njob_kind=stop\nrecording=1\nsession=1\nunsaved=1\n";
                return response("job=started\n");
            }
            if ("job-status".equals(action)) return response(jobStatus[0]);
            if ("job-read".equals(action)) {
                state[0] = "build=0.9.7-r2\njob=done\njob_kind=stop\njob_unread=0\nrecording=0\nsession=0\nunsaved=1\n";
                return response("");
            }
            throw new AssertionError("unexpected action: " + action);
        }, 5000));

        Method call = MainActivity.class.getDeclaredMethod("call", String.class);
        call.setAccessible(true);

        act.onResume();
        Handler.deliverReply(); // initial ui-state
        check("initial ui-state", requests.equals(Arrays.asList("ui-state")));

        call.invoke(act, "stop");
        Handler.deliverReply(); // stop -> job=started
        String[] tabResults = (String[]) field(act, "tabResultText");
        TextView resultOutput = (TextView) field(act, "resultOutput");
        Button ack = (Button) field(act, "acknowledgeJob");
        check("stop started banner", "기록을 종료하는 중...".equals(resultOutput.getText().toString()));
        check("stop started routed to RECORD_TAB", "기록을 종료하는 중...".equals(tabResults[0]));
        check("stop started NOT routed to DIAG_TAB", "".equals(tabResults[4]));
        check("no popup dialog on stop start", AlertDialog.showCount == 0);

        Handler.deliverReply(); // follow-up ui-state (job=running, job_kind=stop)
        TextView stateLine = (TextView) field(act, "stateLine");
        TextView recordPill = (TextView) field(act, "recordPill");
        check("stateLine shows 기록 종료 중", "기록 종료 중".equals(stateLine.getText().toString()));
        check("recordPill shows 기록 종료 중", "기록 종료 중".equals(recordPill.getText().toString()));
        check("never mislabeled as USB save", !stateLine.getText().toString().contains("USB"));
        check("acknowledgeJob hidden while stop running", ack.getVisibility() == View.GONE);
        check("poll scheduled at 150ms", Handler.delayed.size() == 1 && Handler.delayed.get(0).delay == 150L);

        // Complete stop job
        jobStatus[0] = "job=done\nkind=stop\nrc=0\n" + stopDoneOutput;
        Handler.delayed.remove(0).task.run();
        Handler.deliverReply(); // job-status -> schedules job-read
        check("acknowledgeJob stays GONE on stop done", ack.getVisibility() == View.GONE);
        check("no popup dialog on stop done", AlertDialog.showCount == 0);
        if (expectClearedBanner) {
            check("empty stop done clears stale stopping banner", "".equals(resultOutput.getText().toString()));
        } else {
            check("stop done displays completion text",
                    resultOutput.getText().toString().contains("기록을 멈췄습니다."));
        }

        Handler.deliverReply(); // job-read -> schedules ui-state
        Handler.deliverReply(); // final ui-state refresh
        check("exact async stop call sequence",
                requests.equals(Arrays.asList("ui-state", "stop", "ui-state", "job-status", "job-read", "ui-state")));
        check("final stateLine refreshed after stop",
                "멈춤, 저장하지 않은 기록 있음".equals(stateLine.getText().toString()));
        check("polling stopped cleanly", Handler.delayed.isEmpty());
        check("acknowledgeJob stays GONE after refresh", ack.getVisibility() == View.GONE);
        check("zero confirmation dialogs shown throughout async stop", AlertDialog.showCount == 0);
        act.onDestroy();
    }

    private static void verifyCollectStillShowsAck() throws Exception {
        AlertDialog.showCount = 0;
        Handler.delayed.clear();
        MainActivity act = new MainActivity();
        act.onCreate(null);
        final String[] state = { "build=0.9.7-r2\njob=none\nrecording=0\nunsaved=1\n" };
        final String[] jobStatus = { "job=done\nkind=collect\nrc=0\nout=저장 완료\n" };
        setBridge(act, new Bridge(action -> {
            if ("ui-state".equals(action)) return response(state[0]);
            if ("collect".equals(action)) {
                state[0] = "build=0.9.7-r2\njob=running\njob_kind=collect\nrecording=0\nunsaved=1\n";
                return response("job=started\n");
            }
            if ("job-status".equals(action)) {
                state[0] = "build=0.9.7-r2\njob=done\njob_kind=collect\njob_unread=1\nrecording=0\nunsaved=0\n";
                return response(jobStatus[0]);
            }
            throw new AssertionError("unexpected collect action: " + action);
        }, 5000));
        Method call = MainActivity.class.getDeclaredMethod("call", String.class);
        call.setAccessible(true);
        act.onResume();
        Handler.deliverReply();
        call.invoke(act, "collect");
        Handler.deliverReply(); // collect -> job=started
        Handler.deliverReply(); // ui-state -> job=running
        Handler.delayed.remove(0).task.run();
        Handler.deliverReply(); // job-status -> done
        Handler.deliverReply(); // ui-state
        Button ack = (Button) field(act, "acknowledgeJob");
        check("collect still shows acknowledgeJob button", ack.getVisibility() == View.VISIBLE);
        act.onDestroy();
    }

    private static void verifyUnreadStopOnResume() throws Exception {
        AlertDialog.showCount = 0;
        Handler.delayed.clear();
        MainActivity act = new MainActivity();
        act.onCreate(null);
        List<String> requests = new ArrayList<String>();
        final String[] state = {
            "build=0.9.7-r2\njob=done\njob_kind=stop\njob_unread=1\nrecording=0\nunsaved=1\n"
        };
        setBridge(act, new Bridge(action -> {
            requests.add(action);
            if ("ui-state".equals(action)) return response(state[0]);
            if ("job-status".equals(action)) return response("job=done\nkind=stop\nrc=0\nout=기록을 멈췄습니다.\n");
            if ("job-read".equals(action)) {
                state[0] = "build=0.9.7-r2\njob=done\njob_kind=stop\njob_unread=0\nrecording=0\nunsaved=1\n";
                return response("");
            }
            throw new AssertionError("unexpected resume stop action: " + action);
        }, 5000));
        act.onResume();
        Handler.deliverReply(); // ui-state (job_unread=1, job_kind=stop)
        Handler.deliverReply(); // job-status
        Handler.deliverReply(); // job-read
        Handler.deliverReply(); // ui-state (job_unread=0)
        Button ack = (Button) field(act, "acknowledgeJob");
        check("unread stop resume sequence",
                requests.equals(Arrays.asList("ui-state", "job-status", "job-read", "ui-state")));
        check("unread stop keeps acknowledgeJob GONE", ack.getVisibility() == View.GONE);
        check("unread stop shows zero confirmation dialogs", AlertDialog.showCount == 0);
        act.onDestroy();
    }

    public static void main(String[] args) throws Exception {
        runStopScenario("out=기록을 멈췄습니다. 기록은 기기에 남아 있습니다. USB에 저장하세요.\n", false);
        runStopScenario("", true);
        verifyUnreadStopOnResume();
        verifyCollectStillShowsAck();
        System.out.println("AsyncStopUiTest passed");
    }
}
'''


class ManagerBridgeTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        tmp_dir = tempfile.TemporaryDirectory(prefix="danpung-bridge-")
        cls.addClassCleanup(tmp_dir.cleanup)
        tmp = Path(tmp_dir.name)
        cls.classes = tmp / "classes"
        # 테스트 콜백을 즉시 전달한다. 프로세스 대기·출력 스레드는 실제 Bridge가 생성한다.
        handler = tmp / "Handler.java"
        handler.write_text(
            "package android.os;\n"
            "public class Handler {\n"
            "    public Handler(Looper looper) {}\n"
            "    public boolean post(Runnable work) { work.run(); return true; }\n"
            "}\n", encoding="utf-8", newline="\n")
        manager = ROOT / "toolchain/manager/app/src/kr/danpung/manager"
        stubs = ROOT / "tests/lanes/stubs/android/os"
        compile_java([manager / "ControlMessages.java", manager / "UiText.java", manager / "Bridge.java", manager / "StatusModel.java",
                      manager / "Scenarios.java", manager / "ClimateLayoutSpec.java",
                      manager / "CpClimateLayout.java", stubs / "Looper.java", handler,
                      Path(__file__).with_name("ManagerBridgeTest.java")], cls.classes)

    def run_case(self, case):
        result = subprocess.run(
            [jdk("java"), "-Dfile.encoding=UTF-8", "-cp", str(self.classes),
             "kr.danpung.manager.ManagerBridgeTest", case],
            capture_output=True, encoding="utf-8", errors="replace", timeout=20)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        if result.stdout:
            print(result.stdout.strip())

    def test_allowed_actions(self):
        self.run_case("allowlist")

    def test_wait_for_exit_latency(self):
        self.run_case("latency")

    def test_process_exit_drains_late_output(self):
        self.run_case("drain")

    def test_timeout_destroys_process_and_releases_bridge(self):
        self.run_case("timeout")

    def test_batch_stops_at_first_failure(self):
        self.run_case("batch")

    def test_ring_wraparound_and_private_arguments(self):
        self.run_case("ring")

    def test_concurrent_timing_snapshots(self):
        self.run_case("concurrent")

    def test_deadline_budget_and_grandchild_stdout(self):
        self.run_case("deadlineBudget")

    def test_interrupted_restores_flag_and_destroys_process(self):
        self.run_case("interrupted")

    def test_deterministic_close_output_suppresses_read_error(self):
        self.run_case("deterministicCloseOutput")

    def test_stop_job_status_model(self):
        self.run_case("stopStatusModel")

    def test_kitkat_process_input_stream_monitor_no_deadlock(self):
        self.run_case("kitkatMonitorClose")

    def test_synchronized_input_stream_daemon_close_no_deadlock(self):
        self.run_case("syncLockedStreamNoDeadlock")

    def test_main_activity_async_stop_lifecycle(self):
        kitkat_path = ROOT / "tests/climate/test_manager_kitkat_drawables.py"
        spec = importlib.util.spec_from_file_location("manager_kitkat_stubs", kitkat_path)
        mod = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(mod)
        stubs = dict(mod.KITKAT_STUBS)
        stubs["android/app/AlertDialog.java"] = (
            "package android.app;\n"
            "import android.content.Context;\n"
            "import android.content.DialogInterface;\n"
            "public class AlertDialog {\n"
            "    public void dismiss() {}\n"
            "    public void setCanceledOnTouchOutside(boolean flag) {}\n"
            "    public void setOnDismissListener(DialogInterface.OnDismissListener listener) {}\n"
            "    public boolean isShowing() { return true; }\n"
            "    public static int showCount = 0;\n"
            "    public static class Builder {\n"
            "        public Builder(Context ctx) {}\n"
            "        public Builder setTitle(CharSequence title) { return this; }\n"
            "        public Builder setMessage(CharSequence msg) { return this; }\n"
            "        public Builder setView(android.view.View v) { return this; }\n"
            "        public Builder setItems(CharSequence[] items, DialogInterface.OnClickListener l) { return this; }\n"
            "        public Builder setNegativeButton(CharSequence text, DialogInterface.OnClickListener l) { return this; }\n"
            "        public Builder setPositiveButton(CharSequence text, DialogInterface.OnClickListener l) { return this; }\n"
            "        public Builder setNeutralButton(CharSequence text, DialogInterface.OnClickListener l) { return this; }\n"
            "        public AlertDialog show() { showCount++; return new AlertDialog(); }\n"
            "    }\n"
            "}\n"
        )
        manager_src = ROOT / "toolchain/manager/app/src/kr/danpung/manager"
        with tempfile.TemporaryDirectory(prefix="danpung-async-stop-") as td:
            tmp = Path(td)
            src_dir = tmp / "src"
            classes = tmp / "classes"
            inputs = []
            for rel, content in stubs.items():
                p = src_dir / rel
                p.parent.mkdir(parents=True, exist_ok=True)
                p.write_text(content, encoding="utf-8", newline="\n")
                inputs.append(p)
            driver = src_dir / "kr/danpung/manager/AsyncStopUiTest.java"
            driver.parent.mkdir(parents=True, exist_ok=True)
            driver.write_text(ASYNC_STOP_DRIVER, encoding="utf-8", newline="\n")
            inputs.append(driver)
            inputs.extend(sorted(manager_src.glob("*.java")))
            compile_java(inputs, classes)
            result = subprocess.run(
                [jdk("java"), "-Dfile.encoding=UTF-8", "-cp", str(classes),
                 "kr.danpung.manager.AsyncStopUiTest"],
                capture_output=True, encoding="utf-8", errors="replace", timeout=20)
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
            self.assertIn("AsyncStopUiTest passed", result.stdout)


if __name__ == "__main__":
    unittest.main()
