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
                if ("ui-state".equals(action)) return response("build=0.9.7-r4\njob=" + job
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

    public static void main(String[] args) throws Exception {
        check(args.length == 0 || (args.length == 1 && Arrays.asList("polling", "modes").contains(args[0])),
                "expected polling or modes");
        for (int width : new int[]{1920, 800}) {
            if (args.length == 0 || "polling".equals(args[0])) {
                polling(width, true);
                polling(width, false);
                queuedDuringRead(width);
                System.out.println("polling passed width=" + width);
            }
            if (args.length == 0 || "modes".equals(args[0])) {
                modeControls(width);
                probeCard(width);
                System.out.println("CarPlay and developer controls passed width=" + width);
            }
        }
    }
}
