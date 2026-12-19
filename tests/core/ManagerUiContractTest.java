package kr.danpung.manager;

import android.os.Handler;
import android.util.DisplayMetrics;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.TextView;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** From the repository root, run python -B toolchain/manager/test_ui.py. */
public final class ManagerUiContractTest {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static List<TextView> visibleLabels(View view) {
        List<TextView> labels = new ArrayList<>();
        if (view.getVisibility() != View.VISIBLE) return labels;
        if (view instanceof TextView) labels.add((TextView) view);
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) labels.addAll(visibleLabels(group.getChildAt(i)));
        }
        return labels;
    }

    private static List<TextView> matching(View view, String label) {
        List<TextView> matches = new ArrayList<>();
        for (TextView item : visibleLabels(view)) {
            if (label.contentEquals(item.getText()) || label.contentEquals(
                    item.getContentDescription() == null ? "" : item.getContentDescription())) matches.add(item);
        }
        return matches;
    }

    private static TextView one(View view, String label) {
        List<TextView> matches = matching(view, label);
        check(matches.size() == 1, "expected one visible '" + label + "', got " + matches.size());
        return matches.get(0);
    }

    private static void hasBadge(View row) {
        TextView badge = one(row, "개발용");
        check(badge.getCurrentTextColor() == 0xfff29b38 && badge.getBackground() != null, "amber pill");
    }

    private static Process response(String body) {
        return new Process() {
            final InputStream out = new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8));
            public InputStream getInputStream() { return out; }
            public OutputStream getOutputStream() { return new ByteArrayOutputStream(); }
            public InputStream getErrorStream() { return new ByteArrayInputStream(new byte[0]); }
            public int waitFor() { return 0; }
            public int exitValue() { return 0; }
            public void destroy() {}
        };
    }

    private static final class Fixture implements AutoCloseable {
        final MainActivity activity = new MainActivity();
        final List<String> requests = new ArrayList<>();
        String climate = "off", theme = "off", job = "none", kind = "collect";
        String stability = "on";
        String cpProbe;
        String release = "build=0.9.7-r4";
        int seatC = 18;
        boolean dev, guarded;

        Fixture(int width, boolean developer, String initialJob) throws Exception {
            dev = developer;
            job = initialJob;
            DisplayMetrics metrics = activity.getResources().getDisplayMetrics();
            metrics.widthPixels = width;
            metrics.heightPixels = width == 800 ? 480 : 720;
            metrics.density = width == 800 ? 1f : 1.5f;
            activity.onCreate(null);
            final boolean[] lightTest = {false};
            Bridge bridge = new Bridge(action -> {
                requests.add(action);
                if ("ui-state".equals(action)) return response(release + "\njob=" + job
                        + "\njob_kind=" + kind + "\nunsaved=1\npattern_tools=1\nd_off=none\nd_fused=none"
                        + "\naa_climate=on\naa_seat_c=" + seatC + (lightTest[0] ? "\nlight_test=on" : "")
                        + "\ndev_mode=" + (dev ? "1" : "0") + "\ncp_climate=" + climate + "\ncp_theme=" + theme
                        + (stability == null ? "" : "\ncp_stability=" + stability)
                        + (cpProbe == null ? "" : "\ncp_probe=" + cpProbe)
                        + "\ncp_theme_state=" + (guarded ? "guarded" : "ready")
                        + "\ncp_climate_state=" + (guarded ? "guarded" : "idle"));
                if (action.startsWith("set aa_seat_c ")) seatC = Integer.parseInt(action.substring("set aa_seat_c ".length()));
                if (action.startsWith("set ")) return response("");
                if (action.startsWith("cp-stability ")) {
                    check("on".equals(stability) || "off".equals(stability), "unsupported stability command");
                    stability = action.substring("cp-stability ".length());
                    return response("");
                }
                if (action.startsWith("light-test ")) {
                    lightTest[0] = "light-test on".equals(action);
                    return response("");
                }
                if ("collect".equals(action) || "stop".equals(action)) {
                    job = "running";
                    kind = action;
                    return response("job=started");
                }
                if ("job-status".equals(action)) return response("job=" + job + "\nkind=" + kind + "\nrc=0");
                if ("job-read".equals(action)) return response("");
                throw new AssertionError(action);
            }, 5000);
            Field field = MainActivity.class.getDeclaredField("bridge");
            field.setAccessible(true);
            field.set(activity, bridge);
            Field stop = MainActivity.class.getDeclaredField("stopBridge");
            stop.setAccessible(true);
            stop.set(activity, new Bridge(action -> {
                check("pattern-stop".equals(action), "expected independent pattern-stop");
                requests.add(action);
                return response("");
            }, 5000));
            activity.onResume();
            Handler.deliverReply();
        }

        View root() { return activity.rootView; }

        Button nav(String name) {
            for (TextView item : visibleLabels(root())) {
                String text = item.getText().toString();
                if (item instanceof Button && text.contains("\n")
                        && (text.startsWith(name + "\n") || text.startsWith(name + "  "))) return (Button) item;
            }
            return null;
        }

        void tab(String name) {
            Button button = nav(name);
            check(button != null, "missing tab " + name);
            button.performClick();
        }

        void refresh() throws Exception {
            one(root(), "상태 확인").performClick();
            Handler.deliverReply();
        }

        void expectCommand(String label, String expected) throws Exception {
            TextView control = one(root(), label);
            check(control.isEnabled(), label + " should be enabled");
            int before = requests.size();
            control.performClick();
            Handler.deliverReply();
            Handler.deliverReply();
            check(requests.subList(before, requests.size()).equals(Arrays.asList(expected, "ui-state")),
                    label + " must send one write then refresh: " + requests.subList(before, requests.size()));
        }

        public void close() {
            activity.onPause();
            activity.onDestroy();
            check(Handler.delayed.isEmpty(), "poll after destroy");
        }
    }

    private static void stabilityControls(Fixture f) throws Exception {
        final String stability = "무선 연결 안정화";
        View card = (View) one(f.root(), stability).getParent();
        check(matching(card, "개발용").isEmpty(), "public stability control marked as developer only");
        for (String unsupported : Arrays.asList(null, "", "unknown", "1")) {
            f.stability = unsupported;
            f.refresh();
            check(card.getVisibility() == View.GONE && matching(f.root(), stability).isEmpty(),
                    "unsupported stability card retained space");
        }
        f.stability = "on";
        for (String mode : Arrays.asList("S0", "S1", "S2")) {
            f.climate = "S0".equals(mode) ? "off" : "on";
            f.theme = "S2".equals(mode) ? "on" : "off";
            f.refresh();
            one(f.root(), stability + " 켜짐");
            f.expectCommand(stability, "cp-stability off");
            one(f.root(), stability + " 꺼짐");
            f.expectCommand(stability, "cp-stability on");
            one(f.root(), stability + " 켜짐");
        }
    }

    private static void modeControls(int width) throws Exception {
        final String combined = "CarPlay 공조 · 테마";
        String[] devOnly = {"CarPlay 공조", "CarPlay 세로 테마", "독 · 상태바 위치", "최대 프레임레이트"};
        try (Fixture f = new Fixture(width, false, "none")) {
            f.tab("공통 설정");
            one(f.root(), "화면 테마");
            check(matching(f.root(), "10초마다 주간·야간 전환").isEmpty(), "light test visible outside development mode");
            f.expectCommand("라이트", "set cp_appearance light");
            f.expectCommand("다크", "set cp_appearance dark");
            f.expectCommand("자동", "set cp_appearance auto");
            f.tab("CarPlay");
            check(matching(f.root(), "화면 테마").isEmpty(), "duplicate release selector");
            check(f.nav("시나리오") == null, "release scenario tab");
            for (String label : devOnly) check(matching(f.root(), label).isEmpty(), "release exposed " + label);
            for (String label : Arrays.asList("무선 CarPlay 중 블루투스 유지", "표준 100%", "0 dB")) one(f.root(), label);
            check(matching(f.root(), "개발용").isEmpty(), "release CarPlay developer badge");
            stabilityControls(f);
            for (TextView label : visibleLabels(f.root()))
                check(!label.getText().toString().contains("실시간 차량 상태"), "retired vehicle switch");
            TextView editor = one(f.root(), "CarPlay 공조 요소 편집 펼치기, " + Integer.bitCount(CpClimateLayout.DEFAULT) + "개 선택");
            editor.performClick();
            for (int slot = 1; slot <= 3; slot++) check(one(f.root(), "내 프리셋 " + slot + "에 저장").isEnabled(),
                    "release preset slot " + slot);
            editor.performClick();
            for (String climate : Arrays.asList("off", "on")) {
                for (String theme : Arrays.asList("off", "on")) {
                    f.climate = climate;
                    f.theme = theme;
                    f.refresh();
                    boolean on = climate.equals("on") && theme.equals("on");
                    check(one(f.root(), combined).getContentDescription().toString().endsWith(on ? "켜짐" : "꺼짐"),
                            "release switch state " + climate + "/" + theme);
                    f.expectCommand(combined, "set cp_climate_theme " + (on ? "off" : "on"));
                }
            }
            f.guarded = true;
            f.refresh();
            one(f.root(), "테마 보호 해제 · 다시 연결");
            one(f.root(), "CarPlay 공조 상태: 이번 시동 보호 중지");
            one(f.root(), "CarPlay 테마 상태: 이번 시동 Ultra 테마 보호 중지");
            f.tab("진단");
            check(matching(f.root(), "모듈 켜기").isEmpty() && matching(f.root(), "막대").isEmpty(),
                    "release diagnostic mutation exposed");
            f.tab("설정 관리");
            one(f.root(), "USB에서 개발 모드 켜기");
            hasBadge(f.root());

            f.dev = true;
            f.refresh();
            one(f.root(), "배포판으로 전환");
            hasBadge(f.root());
            check(f.nav("시나리오") != null && f.nav("시나리오").getText().toString().contains("개발용"),
                    "developer scenario tab badge");
            f.tab("진단");
            one(f.root(), "모듈 켜기");
            one(f.root(), "막대");
            check(matching(f.root(), "개발용").size() >= 2, "missing diagnostic badges");
            f.tab("공통 설정");
            one(f.root(), "화면 테마");
            f.expectCommand("10초마다 주간·야간 전환", "light-test on");
            f.tab("CarPlay");
            f.tab("공통 설정");
            f.expectCommand("10초마다 주간·야간 전환", "light-test off");
            f.expectCommand("다크", "set cp_appearance dark");
            f.tab("CarPlay");
            check(matching(f.root(), "화면 테마").isEmpty(), "duplicate developer selector");
            check(matching(f.root(), combined).isEmpty(), "combined switch in developer mode");
            for (String label : devOnly) hasBadge((View) one(f.root(), label).getParent());
            for (String label : Arrays.asList("좌측 독", "30 FPS")) one(f.root(), label);
            stabilityControls(f);
            f.climate = "on";
            f.theme = "off";
            f.refresh();
            f.expectCommand("CarPlay 공조", "set cp_climate off");
            f.expectCommand("CarPlay 세로 테마", "set cp_theme on");
            f.climate = "off";
            f.theme = "on";
            f.refresh();
            f.expectCommand("CarPlay 공조", "set cp_climate on");
            f.expectCommand("CarPlay 세로 테마", "set cp_theme off");
            f.expectCommand("무선 연결 안정화", "cp-stability off");
            f.dev = false;
            f.refresh();
            one(f.root(), combined);
            one(f.root(), "무선 연결 안정화 꺼짐");
            for (String label : devOnly) check(matching(f.root(), label).isEmpty(), "developer view after release switch");
        }
    }

    private static void assertJobControls(List<TextView> controls, boolean idle, TextView refresh, String phase) {
        for (TextView control : controls)
            check(control.isEnabled() == idle, phase + " / " + control.getText() + " enabled=" + control.isEnabled());
        check(refresh.isEnabled(), phase + " / status refresh flickered");
    }

    private static void polling(int width, boolean alreadyRunning) throws Exception {
        try (Fixture f = new Fixture(width, true, alreadyRunning ? "running" : "none")) {
            f.tab("진단");
            List<TextView> conflicts = new ArrayList<>();
            conflicts.add(one(f.root(), "막대"));
            conflicts.add(one(f.root(), "변속 값 읽기 (표시 없음)"));
            conflicts.add(one(f.root(), "모듈 끄기"));
            TextView abort = one(f.root(), "시험 중단");
            f.tab("설정 관리");
            for (String label : Arrays.asList("미저장 기록 삭제", "상시 기록", "기본값 복원", "배포판으로 전환"))
                conflicts.add(one(f.root(), label));
            f.tab("기록");
            List<TextView> saves = matching(f.root(), "USB 저장");
            check(saves.size() == 2, "header and record save controls");
            conflicts.addAll(saves);
            for (String label : Arrays.asList("시작", "종료", "미저장 삭제")) conflicts.add(one(f.root(), label));
            TextView refresh = one(f.root(), "상태 확인");
            if (!alreadyRunning) {
                assertJobControls(conflicts, true, refresh, "idle");
                one(f.root(), "종료").performClick();
                Handler.deliverReply();
                assertJobControls(conflicts, false, refresh, "job started, ui-state pending");
                Handler.deliverReply();
            }
            assertJobControls(conflicts, false, refresh, "running");
            int beforeAbort = f.requests.size();
            check(abort.isEnabled(), "immediate pattern stop disabled during job");
            f.tab("진단");
            abort.performClick();
            Handler.deliverReply();
            Handler.deliverReply();
            check(f.requests.subList(beforeAbort, f.requests.size()).equals(Arrays.asList("pattern-stop", "ui-state")),
                    "independent pattern stop");
            f.tab("기록");
            for (long delay : new long[]{150, 300, 500, 1000, 1000}) {
                check(Handler.delayed.size() == 1 && Handler.delayed.get(0).delay == delay, "poll schedule " + delay);
                Handler.delayed.remove(0).task.run();
                assertJobControls(conflicts, false, refresh, "job-status in flight " + delay);
                Handler.deliverReply();
                assertJobControls(conflicts, false, refresh, "job-status received " + delay);
                check("job-status".equals(f.requests.get(f.requests.size() - 1)), "missing poll");
            }
            f.job = "done";
            Handler.delayed.remove(0).task.run();
            Handler.deliverReply();
            if (!alreadyRunning) {
                check(refresh.isEnabled(), "job-read in flight");
                Handler.deliverReply();
                check(f.requests.contains("job-read"), "stop completion acknowledgement missing");
            }
            check(refresh.isEnabled(), "completion ui-state in flight");
            Handler.deliverReply();
            assertJobControls(conflicts, true, refresh, "completed");
            check(Handler.delayed.isEmpty(), "polling beyond completion");
        }
    }

    private static void queuedDuringRead(int width) throws Exception {
        try (Fixture f = new Fixture(width, false, "none")) {
            // The first read that discovers another job races a button which was enabled while idle.
            f.job = "running";
            one(f.root(), "상태 확인").performClick();
            one(f.root(), "시작").performClick();
            Handler.deliverReply();
            check(f.requests.equals(Arrays.asList("ui-state", "ui-state")), "queued recording start ran");
            check(!one(f.root(), "시작").isEnabled(), "conflicting control after discovery");

            f.tab("Android Auto");
            Handler.delayed.remove(0).task.run();
            TextView step = one(f.root(), "스마트 시트 외기 기준 1도 증가");
            check(step.isEnabled(), "draft edit during job-status");
            step.performClick();
            TextView apply = one(f.root(), "적용");
            check(apply.isEnabled(), "draft Apply during job-status");
            apply.performClick();
            check(!apply.isEnabled(), "duplicate Apply while waiting");
            Handler.deliverReply(); // running job-status releases the queued batch
            Handler.deliverReply(); // batch requests fresh ui-state
            Handler.deliverReply();
            check(f.requests.equals(Arrays.asList("ui-state", "ui-state", "job-status", "set aa_seat_c 19", "ui-state")),
                    "overlapping read/write request order " + f.requests);
            one(f.root(), "스마트 시트 외기 기준: 19 °C");
            check(step.isEnabled() && !apply.isEnabled(), "saved draft state");
            check(Handler.delayed.size() == 1, "lost polling after Apply");
        }
    }

    private static void probeCard(int width) throws Exception {
        String title = "CarPlay 협상 확인", refresh = "협상 정보 새로고침";
        String mixed = "v1;7;1;2;15;15;292;110;2;0;1;1;1;1;1;12";
        String tied = "v1;8;0;0;1;0;0;0;1;1;2;0;1;0;2;22";
        try (Fixture f = new Fixture(width, false, "none")) {
            f.tab("CarPlay");
            f.cpProbe = mixed;
            f.climate = f.theme = "on";
            f.refresh();
            check(matching(f.root(), title).isEmpty(), "release must not display probe data");
            f.dev = true;
            f.cpProbe = "off";
            f.refresh();
            hasBadge((View) one(f.root(), title).getParent());
            one(f.root(), "수동 기록이 꺼져 있습니다.");
            f.cpProbe = "waiting";
            f.refresh();
            one(f.root(), "기록 중 · CarPlay 연결 대기");
            int before = f.requests.size();
            f.cpProbe = mixed;
            one(f.root(), refresh).performClick();
            Handler.deliverReply();
            check(f.requests.subList(before, f.requests.size()).equals(Arrays.asList("ui-state")),
                    "probe only requests one ui-state");
            check(Handler.delayed.isEmpty(), "probe must not poll");
            String text = "설정 S2 · 연결 7 · 관측 S2\n제안 15 / 활성 15 · 292×110 mm · 독 왼쪽 · 경로 응답 · 회전 상태 관측"
                    + "\n원본 st=1 수신 1개 · st=2 누적 1개\n차로 1묶음 · 최근 1·2";
            TextView probe = one(f.root(), text);
            one(f.root(), "st는 원본 차로 등급입니다. 0 제외 · 1 가능 · 2 추천. 이번 경로에서 받은 차로 수를 누적합니다. 최근 차로는 수신 순서로 표시합니다.");
            check(probe.getLayoutParams().width == ViewGroup.LayoutParams.MATCH_PARENT
                    && probe.getLayoutParams().height == ViewGroup.LayoutParams.WRAP_CONTENT
                    && probe.getMaxLines() == Integer.MAX_VALUE && probe.getEllipsize() == null,
                    "probe must wrap at width " + width + " without truncating lane status");
            f.cpProbe = tied;
            f.refresh();
            one(f.root(), "설정 S2 · 연결 8 종료 · 관측 S0 · 첫 협상 공조 보호"
                    + "\n제안 1 / 활성 0 · 크기 미확인 · 독 하단 · 경로 종료 · 회전 상태 미관측"
                    + "\n원본 st=1 미관측 · st=2 누적 2개\n차로 1묶음 · 최근 2·2 (추천 2개)");
            f.cpProbe = "v1;9;1;-1;-1;-1;0;0;0;0;0;0;0;0;0;-";
            f.refresh();
            one(f.root(), "설정 S2 · 연결 9 · 관측 미확인\n제안 미확인 / 활성 미확인 · 크기 미확인 · 독 미확인"
                    + " · 경로 대기 · 회전 상태 미관측\n차로 미수신 · 판정 보류");
            // DCore snapshot vectors. Guard, incoming item 2 and lane rank are independent.
            String dev = "dev_mode=1\ncp_climate=on\ncp_theme=on\ncp_probe=";
            String first = StatusModel.parse(dev + "v1;1;1;0;7;4;0;0;0;1;0;0;0;0;0;-").cpProbeSummary();
            check(first.contains("관측 S0 · 첫 협상 공조 보호") && first.contains("제안 7 / 활성 4")
                    && first.contains("차로 미수신") && !first.contains("st=1"), "no lane sample means no verdict");
            String noRanks = StatusModel.parse(dev + "v1;2;1;2;15;15;292;110;1;0;1;1;1;0;2;22").cpProbeSummary();
            check(noRanks.contains("회전 상태 관측") && noRanks.contains("원본 st=1 미관측")
                    && noRanks.contains("2·2 (추천 2개)"), "maneuver observation is not a rank verdict");
            String ranked = StatusModel.parse(dev + "v1;2;0;2;15;15;292;110;1;0;1;0;1;1;1;12").cpProbeSummary();
            check(ranked.contains("연결 2 종료") && ranked.contains("회전 상태 미관측")
                    && ranked.contains("원본 st=1 수신 1개 · st=2 누적 1개\n차로 1묶음 · 최근 1·2"), "ended session retains ranks");
            String full = StatusModel.parse(dev + "v1;9999;1;1;5;5;9999;9999;2;0;1;0;9999;79992;0;11111111").cpProbeSummary();
            check(full.contains("관측 S1") && full.contains("원본 st=1 수신 79992개 · st=2 누적 0개")
                    && full.endsWith("최근 1·1·1·1·1·1·1·1"), "maximum counters");
            String previous = StatusModel.parse(dev + "v1;2;1;2;15;15;292;110;1;0;1;0;2;1;3;022").cpProbeSummary();
            check(previous.contains("원본 st=1 수신 1개 · st=2 누적 3개") && previous.contains("0·2·2 (추천 2개)"),
                    "preserve previous good rank and a leading excluded lane");
            String excluded = StatusModel.parse(dev + "v1;2;1;2;15;15;292;110;1;0;1;1;1;0;0;00").cpProbeSummary();
            check(excluded.endsWith("원본 st=1 미관측 · st=2 누적 0개\n차로 1묶음 · 최근 0·0"),
                    "an excluded-only set was received");
            for (String bad : Arrays.asList(null, "", "unsupported", "v1;7;1", mixed + ";",
                    "v1;1;1;2;1;15;0;0;0;0;0;0;0;0;0;-",
                    "v1;1;1;2;15;15;0;0;0;0;0;0;9999;79993;0;11111111",
                    "v1;1;1;2;15;15;0;0;0;0;0;0;1;1;1;00",
                    mixed.replace("v1;", "v2;"), mixed.replace(";7;", ";0;"), mixed.replace(";7;", ";+7;"),
                    mixed.replace(";15;", ";16;"), mixed.replace(";292;", ";10000;"),
                    mixed.replace(";110;", ";-1;"), mixed.replace(";12", ";13"),
                    mixed.replace(";12", ";000000012"), mixed.replace(";12", ";22"),
                    mixed.replace(";12", ";-"), mixed.replace(";12", ";11"), tied.replace(";22", ";12"),
                    "v1;1;1;0;0;0;0;0;0;0;0;0;0;0;0;0",
                    "v1;1;1;0;0;0;0;0;0;0;0;0;0;1;0;-")) {
                f.cpProbe = bad;
                f.refresh();
                check(matching(f.root(), title).isEmpty() && matching(f.root(), refresh).isEmpty(),
                        "malformed or absent observation must clear the card");
            }
            f.cpProbe = mixed;
            f.refresh();
            one(f.root(), text);
            f.dev = false;
            f.refresh();
            check(matching(f.root(), title).isEmpty() && matching(f.root(), text).isEmpty(),
                    "stale developer observations after release switch");
        }
    }

    private static final String PREVIEW = "\naa_stock_lanes=estimate\narrival_hold=on\nnav_filter=on\nnav_slot=2"
            + "\nnav_preview=1,8,40,1000,100,1500,12000,1,30,1,-120,80,0";

    private static GuidanceDiagram illustration(View root) {
        if (root.getVisibility() != View.VISIBLE) return null;
        if (root instanceof GuidanceDiagram) return (GuidanceDiagram) root;
        if (root instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) root;
            for (int i = 0; i < group.getChildCount(); ++i) {
                GuidanceDiagram v = illustration(group.getChildAt(i));
                if (v != null) return v;
            }
        }
        return null;
    }

    private static void diagram(View root, String text) {
        GuidanceDiagram view = illustration(root);
        check(view != null && view.getContentDescription().length() > 0, "missing accessible example");
        for (int width : new int[]{268, 310, 420, 580, 1200, 1620}) {
            int height = width < 400 ? 114 : 144;
            view.layoutSize(width, height);
            android.graphics.Canvas canvas = new android.graphics.Canvas();
            view.renderTo(canvas);
            check(canvas.drawOps >= 10 && canvas.labels.contains(text), "example " + text + " " + canvas.labels);
        }
    }

    private static void tunnelControls(int width) throws Exception {
        try (Fixture f = new Fixture(width, false, "none")) {
            f.tab("공통 설정");
            f.release += PREVIEW + "\ntunnel_guide=off\ntunnel_max_s=120\ntunnel_exit_s=5";
            f.refresh();
            one(f.root(), "안내 보정 (알고리즘 기반)");
            one(f.root(), "커스텀 필터 · Android Auto 전용");
            one(f.root(), "길안내 필터 및 프리셋");
            check(matching(f.root(), "120 s").isEmpty(), "hide disabled tunnel settings");
            f.expectCommand("차속으로 남은 거리 보정", "set tunnel_guide on");
            f.release = f.release.replace("tunnel_guide=off", "tunnel_guide=on");
            f.refresh();
            for (String option : new String[]{"이동 시간 한도", "출구 후 거리 확인", "120 s", "180 s"})
                check(matching(f.root(), option).isEmpty(), "no tunnel timer " + option);
            f.expectCommand("차속으로 남은 거리 보정", "set tunnel_guide off");
            f.tab("Android Auto");
            check(matching(f.root(), "차속으로 남은 거리 보정").isEmpty(), "common only");
            check(matching(f.root(), "길안내 필터 및 프리셋").isEmpty(), "one entry in General");
            one(f.root(), "추천 추정");
            diagram(f.root(), "우회전 39 m");
        }
    }

    private static void theme(Fixture f, int mode) {
        android.content.res.Configuration config = f.activity.getResources().getConfiguration();
        config.uiMode = mode;
        f.activity.onConfigurationChanged(config);
    }

    private static void appearanceAndExamples(int width) throws Exception {
        try (Fixture f = new Fixture(width, false, "none")) {
            int dark = DanpungColors.BG;
            check(!DanpungColors.light, "unknown boot mode must keep the old night palette");
            android.app.AlertDialog first = android.app.AlertDialog.last;
            check(first != null && first.isShowing(), "notice at launch");
            one(first.content, "추천 차선").performClick();
            GuidanceDiagram waiting = illustration(first.content);
            check(waiting.getContentDescription().toString().contains("설정을 확인"), "no made-up setting before read");
            f.release += PREVIEW + "\ntunnel_guide=on\ncp_appearance=dark";
            f.refresh();
            diagram(first.content, "회전할 차선");
            int before = f.requests.size();
            theme(f, android.content.res.Configuration.UI_MODE_NIGHT_NO | 3);
            android.app.AlertDialog light = android.app.AlertDialog.last;
            check(DanpungColors.light && DanpungColors.BG != dark && !first.isShowing()
                    && light != first && light.isShowing(), "daytime rebuilds visible notice");
            check(f.activity.selectedTheme == android.R.style.Theme_Holo_Light_NoActionBar_Fullscreen, "day theme");
            diagram(light.content, "앞 교차로 직진");
            diagram(light.content, "회전할 차선");
            one(light.content, "도착 안내").performClick();
            diagram(light.content, "도착");
            theme(f, 0);
            check(DanpungColors.light && light.isShowing(), "undefined uiMode keeps current appearance");
            postpone(light);
            check(f.requests.size() == before && f.activity.prefs.getString("ack/app", "").isEmpty(),
                    "display change neither writes nor acknowledges");
            f.tab("Android Auto");
            diagram(f.root(), "회전할 차선");
            f.release = f.release.replace("aa_stock_lanes=estimate", "aa_stock_lanes=off");
            f.refresh();
            diagram(f.root(), "차선 표시 끔");
            f.release = f.release.replace("aa_stock_lanes=off", "aa_stock_lanes=on");
            f.refresh();
            diagram(f.root(), "순정 차선 · 30 m");
            f.release = f.release.replace("aa_stock_lanes=on", "aa_stock_lanes=estimate")
                    .replace(",-120,80,0", ",-120,8,0");
            f.refresh();
            diagram(f.root(), "순정 차선 · 30 m");
            check(illustration(f.root()).getContentDescription().toString().contains("9m"), "custom 8 m bound");
            f.release = f.release.replace(",-120,8,0", ",-120,9,0");
            f.refresh();
            diagram(f.root(), "회전할 차선");
            f.release = f.release.replace("nav_filter=on", "nav_filter=off");
            f.refresh();
            diagram(f.root(), "회전할 차선");
            f.tab("공통 설정");
            one(f.root(), "도착 안내").performClick();
            diagram(f.root(), "도착");
            f.release = f.release.replace("arrival_hold=on", "arrival_hold=off");
            f.refresh();
            diagram(f.root(), "안내 해제");
            check(illustration(f.root()).getContentDescription().toString().startsWith("꺼짐"), "arrival off");
            f.release = f.release.replace("tunnel_guide=on", "tunnel_guide=off").replace("cp_appearance=dark", "cp_appearance=light");
            f.refresh();
            diagram(f.root(), "150 m");
            before = f.requests.size();
            theme(f, android.content.res.Configuration.UI_MODE_NIGHT_YES | 3);
            check(!DanpungColors.light && DanpungColors.BG == dark
                    && f.activity.selectedTheme == android.R.style.Theme_Holo_NoActionBar_Fullscreen,
                    "vehicle night mode independent of phone appearance");
            diagram(f.root(), "150 m");
            check(f.requests.size() == before, "redraw must not reissue vehicle commands");
            f.release = f.release.replace("tunnel_guide=off", "tunnel_guide=on");
            f.refresh();
            diagram(f.root(), "350 m");
            check(illustration(f.root()).getContentDescription().toString().startsWith("켜짐"), "tunnel on");
        }
    }

    private static void postpone(android.app.AlertDialog notice) {
        check(matching(notice.content, "×").isEmpty() && matching(notice.content, UiText.t("나중에 보기", "Show later")).isEmpty(),
                "no duplicate close affordance");
        TextView later = one(notice.content, UiText.t("닫기", "Close"));
        TextView save = one(notice.content, UiText.t("다시 열지 않기", "Don’t show again"));
        check(later.isFocused() && !save.isFocused(), "default action must be reversible");
        ViewGroup actions = (ViewGroup) later.getParent();
        check(actions.getChildCount() == 2 && actions.getChildAt(0) == save
                && actions.getChildAt(1) == later, "permanent choice left, primary dismissal right");
        android.graphics.drawable.StateListDrawable bg =
                (android.graphics.drawable.StateListDrawable) later.getBackground();
        android.graphics.drawable.GradientDrawable normal =
                (android.graphics.drawable.GradientDrawable) bg.drawables.get(bg.drawables.size() - 1);
        check(normal.fillColor == DanpungColors.AMBER && later.getCurrentTextColor() == DanpungColors.BG,
                "highlight only the temporary action");
        check(save.getCurrentTextColor() == DanpungColors.TEXT_SOFT, "quiet permanent action");
        later.performClick();
        check(!notice.isShowing(), "postponement closes this window");
    }

    private static List<String> releaseComparison(View root) {
        List<String> copy = new ArrayList<>();
        boolean notes = false;
        for (TextView v : visibleLabels(root)) {
            String label = v.getText().toString();
            check(!label.contains("이전 업데이트") && !label.contains("Previous update")
                    && !label.matches("(?s).*1\\.0\\.1-r[0-9].*"), "no trial history in a release comparison");
            if (label.equals(UiText.t("터널 보정 · AA와 CarPlay", "Tunnel correction · AA and CarPlay"))) notes = true;
            if (notes && !(v instanceof Button)) copy.add(label);
        }
        check(copy.size() == 20, "ten features and their explanations");
        one(root, UiText.t("단풍 새 기능", "What’s new in Danpung") + "  ·  1.0.0 → 1.0.1");
        one(root, UiText.t("교차로 추천 차선", "Lane recommendations"));
        one(root, UiText.t("시동 안내 자동 확인", "Automatic startup confirmation"));
        one(root, UiText.t("자동 오류 기록", "Automatic error logs"));
        one(root, UiText.t("차량별 공조 온도", "Vehicle temperature limits"));
        return copy;
    }

    private static void newFeatures(int width) throws Exception {
        try (Fixture f = new Fixture(width, false, "none")) {
            check(WhatsNew.newer("1.0.1-r10/70", "1.0.1-r9/69"), "numeric revision");
            check(WhatsNew.newer("1.10.0-r0/70", "1.9.99-r8/69"), "numeric release");
            check(!WhatsNew.newer("1.0.1-r6/66", "1.0.1-r7/67"), "no downgrade");
            check(!WhatsNew.newer("1.0.1-r6/66", "1.0.1-r6/66"), "same acknowledgement");
            check(WhatsNew.newer("1.0.1-r6/66", "broken"), "malformed acknowledgement");
            android.app.AlertDialog initial = android.app.AlertDialog.last;
            check(initial != null && initial.isShowing(), "APK notice even when the running service is older");
            postpone(initial);
            check(f.activity.prefs.getString("ack/app", "").isEmpty(), "close must not persist");
            android.app.AlertDialog.last = null;
            String version = "build=danpung-" + About.VERSION + PREVIEW + "\ntunnel_guide=on";
            f.activity.onNewIntent(null);
            f.release = version + "\nbuild_tier=fast-test\nlp_safe=on";
            f.refresh();
            check(android.app.AlertDialog.last == null, "safety mode priority");
            f.release = version;
            f.refresh();
            check(android.app.AlertDialog.last.isShowing(), "missing tier cannot block the APK notice");
            postpone(android.app.AlertDialog.last);
            f.activity.onNewIntent(null);
            f.kind = "check";
            f.release = version + "\nbuild_tier=fast-test\njob_unread=1";
            f.refresh();
            f.release = version + "\nbuild_tier=fast-test";
            android.app.AlertDialog trial = android.app.AlertDialog.last;
            check(trial != null && trial.isShowing() && !trial.outside, "first trial notice");
            List<String> complete = releaseComparison(trial.content);
            diagram(trial.content, "0 km/h");
            int calls = f.requests.size();
            one(trial.content, "추천 차선").performClick();
            diagram(trial.content, "우회전 39 m");
            one(trial.content, "회전 유지").performClick();
            diagram(trial.content, "이름 변경 348 m");
            check(f.requests.size() == calls, "preview sends no commands");
            check(complete.equals(releaseComparison(trial.content)), "examples do not change the comparison");
            one(trial.content, "자동 오류 기록");
            one(trial.content, "정차 후 USB에 저장");
            postpone(trial);
            check(f.activity.prefs.getString("ack/test", "").isEmpty()
                    && f.activity.prefs.getString("ack/app", "").isEmpty(), "postponement cannot confirm");
            f.refresh();
            check(!trial.isShowing() && android.app.AlertDialog.last == trial, "no duplicate during launch");
            f.activity.onPause();
            f.activity.onResume();
            Handler.deliverReply();
            check(android.app.AlertDialog.last.isShowing(), "unconfirmed notice returns on resume");
            postpone(android.app.AlertDialog.last);
            f.activity.onNewIntent(null);
            f.refresh();
            trial = android.app.AlertDialog.last;
            check(trial.isShowing(), "new explicit launch");
            f.activity.prefs.failCommit = true;
            one(trial.content, "다시 열지 않기").performClick();
            check(trial.isShowing(), "failed commit retains notice");
            f.activity.prefs.failCommit = false;
            one(trial.content, "저장 실패 · 다시 시도").performClick();
            check(!trial.isShowing(), "trial acknowledged");
            check(f.activity.prefs.getString("ack/test", "").equals(About.VERSION + "/" + About.VERSION_CODE),
                    "only explicit confirmation saves this APK");
            f.activity.onNewIntent(null);
            f.refresh();
            check(android.app.AlertDialog.last == trial, "trial acknowledgement persisted");
            f.activity.prefs.edit().putString("ack/test", "1.0.1-r10/70").commit();
            f.activity.onNewIntent(null);
            f.refresh();
            check(!trial.isShowing() && android.app.AlertDialog.last == trial, "older test build stays acknowledged");
            f.activity.prefs.edit().putString("ack/test", "1.0.1-r6/66")
                    .putString("seen/test/1.0.1-r6", "1").commit();
            f.activity.onNewIntent(null);
            f.refresh();
            trial = android.app.AlertDialog.last;
            check(trial.isShowing() && matching(trial.content, "교차로 추천 차선").size() == 1,
                    "r6 acknowledged must still include AA lane changes since 1.0.0");
            check(complete.equals(releaseComparison(trial.content)), "full comparison after r6");
            diagram(trial.content, "350 m");
            postpone(trial);
            check(f.activity.prefs.getString("ack/test", "").equals("1.0.1-r6/66"),
                    "previous version must survive postponement");
            f.activity.onNewIntent(null);
            f.refresh();
            trial = android.app.AlertDialog.last;
            check(trial.isShowing(), "r7 still pending");
            one(trial.content, "다시 열지 않기").performClick();
            f.activity.prefs.edit().putString("ack/test", "1.0.1-r4/64").commit();
            f.activity.onNewIntent(null);
            f.refresh();
            trial = android.app.AlertDialog.last;
            check(trial.isShowing(), "a new test version opens even with the whole catalog marked as read");
            check(complete.equals(releaseComparison(trial.content)), "full comparison after r4");
            one(trial.content, "다시 열지 않기").performClick();
            f.activity.prefs.edit().putString("ack/official", "1.0.0-r4/59").commit();
            f.release = version + "\nbuild_tier=official-release\ndev_mode=1";
            f.activity.onNewIntent(null);
            f.refresh();
            android.app.AlertDialog official = android.app.AlertDialog.last;
            check(official != trial && official.isShowing(), "release independent of test acknowledgement");
            check(complete.equals(releaseComparison(official.content)), "full comparison after 1.0.0");
            one(official.content, "다시 열지 않기").performClick();
            f.tab("정보");
            one(f.root(), "새 기능 확인 버전  ·  " + About.VERSION);
            one(f.root(), "새 기능 다시 보기").performClick();
            check(android.app.AlertDialog.last.isShowing(), "manual release notice");
            check(complete.equals(releaseComparison(android.app.AlertDialog.last.content)), "full manual comparison");
            check(matching(android.app.AlertDialog.last.content, "다시 열지 않기").isEmpty(), "already saved");
            one(android.app.AlertDialog.last.content, "닫기").performClick();
            check(WhatsNew.RELEASE_RANGE.endsWith(About.VERSION.split("-r")[0]), "comparison covers this release");
        }
    }

    private static void delayedNotice(int width) throws Exception {
        try (Fixture f = new Fixture(width, false, "none")) {
            postpone(android.app.AlertDialog.last);
            f.activity.onPause();
            f.release = "build=danpung-" + About.VERSION + "\nbuild_tier=fast-test";
            f.activity.onResume();
            check(Handler.delayed.size() == 1 && Handler.delayed.get(0).delay == 1800, "APK fallback scheduled");
            Handler.delayed.remove(0).task.run();
            android.app.AlertDialog notice = android.app.AlertDialog.last;
            check(notice.isShowing(), "can show without a daemon reply");
            one(notice.content, "다시 열지 않기").performClick();
            check(f.activity.prefs.getString("ack/app", "").equals(About.VERSION + "/" + About.VERSION_CODE),
                    "APK-only acknowledgement saved");
            Handler.deliverReply();
            f.activity.onNewIntent(null);
            f.refresh();
            check(!notice.isShowing() && android.app.AlertDialog.last == notice, "do not ask twice after reconnect");
        }
    }

    private static View routeView() {
        android.app.AlertDialog dialog = android.app.AlertDialog.last;
        check(dialog != null && dialog.isShowing() && dialog.content instanceof android.widget.ScrollView,
                "preset body must scroll");
        return dialog.content;
    }

    private static void pressRoute(String ko, String en, int replies) throws Exception {
        one(routeView(), UiText.t(ko, en)).performClick();
        for (int i = 0; i < replies; ++i) Handler.deliverReply();
    }

    private static void guidance(int width, boolean english) throws Exception {
        try (Fixture f = new Fixture(width, false, "none")) {
            UiText.select(english ? "en" : "ko", null);
            WhatsNew preview = new WhatsNew(f.activity);
            preview.show(StatusModel.parse(""), true, 360);
            releaseComparison(android.app.AlertDialog.last.content);
            postpone(android.app.AlertDialog.last);
            check(f.activity.prefs.getString("ack/app", "").isEmpty(), "manual postponement is local");
            final String sha = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
            final String basic = "1,8,40,1000,100,1500,12000,1,30,1,-120,80,0";
            final String turn = "1,8,40,1000,100,2500,12000,2,600,1,-120,80,1";
            final String original = RoutePreset.encode("Built-in 2");
            final String label = "Test #1 \"길\"";
            final String mine = RoutePreset.encode(label);
            final String row = "2 1 " + sha + " " + original + " " + basic + "\n";
            final String user = "3 1 " + sha + " " + mine + " " + basic + "\n";
            final String menu = "nav=1\nactive " + row + "row 1 1 " + sha + " 31 " + turn
                    + "\nrow " + row + "row " + user + "end=ok\n";
            final List<String> commands = new ArrayList<>();
            RouteEditor editor = new RouteEditor(f.activity, new Bridge(action -> {
                commands.add(action);
                if ("nav-list".equals(action)) return response(menu);
                if ("nav-edit".equals(action)) return response("nav=1\nparked\nend=ok\n");
                if ("nav-scan".equals(action)) return response("nav=1\ndevice " + sha + "\nusb 1 "
                        + sha + " " + mine + " " + basic + "\ninvalid 2 62 gap.max_s\nend=ok\n");
                if (action.startsWith("nav-save ") || action.startsWith("nav-import "))
                    return response("nav=1\nsaved " + user + "end=ok\n");
                if (action.startsWith("nav-export ")) return response("nav=1\nexported route-02-01.toml\nend=ok\n");
                if (action.startsWith("nav-set ")) return response("nav=1\nactive " + row + "end=ok\n");
                if ("nav-off".equals(action)) return response("nav=1\noff\nend=ok\n");
                throw new AssertionError(action);
            }, 5000));
            check("off".equals(MainActivity.startupResult("off").toLowerCase(java.util.Locale.ROOT)) == english,
                    "localized startup outcome");
            editor.open(true);
            Handler.deliverReply();
            check(editor.showing(), "guidance menu");
            pressRoute("기본 프리셋 1 · 회전 우선", "Preset 1 · Turn priority", 0);
            diagram(routeView(), "677 m");
            pressRoute("수신 중단", "Signal gap", 0);
            diagram(routeView(), UiText.t("45초 뒤", "45 s later"));
            pressRoute("갈림길", "Forks", 0);
            diagram(routeView(), UiText.t("비스듬히", "Diagonal"));
            editor.redraw();
            diagram(routeView(), UiText.t("비스듬히", "Diagonal"));
            check(matching(routeView(), "TOML").isEmpty(), "raw view collapsed");
            pressRoute("세부 규칙과 TOML 보기", "View rules and TOML", 0);
            one(routeView(), "TOML");
            pressRoute("세부 규칙 접기", "Hide rules", 0);
            pressRoute("목록", "Back to list", 0);
            pressRoute("기본 프리셋 2 · 최소 보정", "Preset 2 · Minimal changes", 0);
            pressRoute("수신 중단", "Signal gap", 0);
            diagram(routeView(), UiText.t("표시 종료", "Hidden"));
            pressRoute("갈림길", "Forks", 0);
            diagram(routeView(), UiText.t("두 갈래", "Split arrow"));
            check(commands.size() == 1, "preview and navigation are local only");
            check(matching(routeView(), UiText.t("편집", "Edit")).isEmpty(), "built-in must be read-only");
            pressRoute("복제", "Duplicate", 1);
            TextView name = one(routeView(), UiText.t("이름", "Name"));
            name.setText(" City ");
            pressRoute("검사 및 미리보기", "Validate and preview", 0);
            one(routeView(), UiText.t("이름은 앞뒤 공백 없이 1~40자로 입력하세요.",
                    "Enter a name of 1–40 characters with no surrounding spaces."));
            name.setText("City");
            TextView hold = one(routeView(), RoutePreset.labels()[6]);
            hold.setText("-");
            editor.redraw();
            hold = one(routeView(), RoutePreset.labels()[6]);
            check("City".contentEquals(one(routeView(), UiText.t("이름", "Name")).getText())
                    && "-".contentEquals(hold.getText()), "rebuilding must keep unfinished editor input");
            hold.setText("200");
            pressRoute("검사 및 미리보기", "Validate and preview", 0);
            check(commands.size() == 2, "invalid draft must stay in editor");
            hold.setText("12000");
            pressRoute("검사 및 미리보기", "Validate and preview", 0);
            one(routeView(), "TOML");
            pressRoute("저장", "Save", 3);
            check(commands.contains("nav-save 0 0 43697479 " + basic), "exact fields and no implicit application");
            pressRoute("USB에서 가져오기", "Import from USB", 1);
            pressRoute("#1   " + label, "#1   " + label, 0);
            pressRoute("검사 및 미리보기", "Validate and preview", 0);
            one(routeView(), UiText.t("기존 저장본 덮어쓰기", "Replace saved preset"));
            pressRoute("이름 변경", "Rename", 0);
            one(routeView(), UiText.t("이름", "Name")).setText("Trip");
            pressRoute("검사 및 미리보기", "Validate and preview", 0);
            pressRoute("저장", "Save", 3);
            check(commands.contains("nav-import 1 " + sha + " 0 0 54726970"), "import binds device file hash");
            pressRoute("기본 프리셋 2 · 최소 보정", "Preset 2 · Minimal changes", 0);
            pressRoute("USB로 내보내기", "Export to USB", 1);
            pressRoute("새 파일로 내보내기", "Export as new file", 3);
            check(commands.contains("nav-export 2 " + sha + " " + sha), "export device hash");
            pressRoute("기본 프리셋 2 · 최소 보정", "Preset 2 · Minimal changes", 0);
            pressRoute("적용", "Apply", 3);
            pressRoute("필터 끄기", "Turn off", 3);
            check(commands.contains("nav-set 2 " + sha) && commands.contains("nav-off"), "explicit activation");
            for (String bad : new String[] {menu.replace("end=ok\n", ""), menu + "extra",
                    menu.replace("row 1 ", "row 2 "), menu.replace(sha, "nohash"),
                    menu.replace(basic, basic.replace(",30,1,", ",61,1,")), menu.replace(original, "ff"), menu.replace(basic, basic + ",120"),
                    menu.replace(basic, basic + ",601,5"), menu.replace(basic, basic + ",120,11")}) {
                try {
                    RoutePreset.catalog(bad, false);
                    throw new AssertionError("broken response accepted");
                } catch (IllegalArgumentException expected) { }
            }
            RoutePreset value = RoutePreset.catalog(menu, false).saved.get(2);
            check(value.vector().equals(basic) && value.values.length == 13 && !value.toml().contains("[tunnel]"), "AA rules only");
            String prefix = "nav-save 0 0 43697479 ";
            check(Bridge.allowedAction(prefix + basic) && !Bridge.allowedAction(prefix + basic + ",180,8"),
                    "retired tunnel fields never sent to AA");
            for (String option : new String[]{"guide on","guide off"})
                check(Bridge.allowedAction("set tunnel_" + option), "common range " + option);
            for (String option : new String[]{"guide 1","max_s 1","max_s 600","exit_s 0","exit_s 10","max_s 00","max_s 0","max_s 601","exit_s 11","exit_s -1"})
                check(!Bridge.allowedAction("set tunnel_" + option), "invalid common range " + option);
            check(value.name.equals(label) && value.toml().contains("Test #1 \\\"길\\\""), "UTF-8 and TOML escaping");
            check(!RoutePreset.validName("\u202E") && !RoutePreset.validName("\udcff"), "reject hidden characters");
            editor.close();
            editor.open(false);
            editor.close();
            Handler.deliverReply();
            Handler.deliverReply();
            check(!editor.showing(), "late reply after close");
        } finally { UiText.select("ko", null); }
    }

    public static void main(String[] args) throws Exception {
        check(args.length == 0 || (args.length == 1 && Arrays.asList("polling", "modes").contains(args[0])),
                "expected polling or modes");
        if (args.length == 0 || "modes".equals(args[0])) {
            for (int width : new int[]{800, 1280, 1920}) {
                guidance(width, false);
                guidance(width, true);
                System.out.println("guidance passed ko/en width=" + width);
            }
        }
        for (int width : new int[]{1920, 1280, 800}) {
            if (args.length == 0 || "polling".equals(args[0])) {
                polling(width, true);
                polling(width, false);
                queuedDuringRead(width);
                System.out.println("polling passed width=" + width);
            }
            if (args.length == 0 || "modes".equals(args[0])) {
                newFeatures(width);
                delayedNotice(width);
                tunnelControls(width);
                appearanceAndExamples(width);
                modeControls(width);
                probeCard(width);
                System.out.println("CarPlay and developer controls passed width=" + width);
            }
        }
    }
}
