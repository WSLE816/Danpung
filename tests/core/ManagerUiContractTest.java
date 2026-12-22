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

    private static boolean containsText(View view, String text) {
        for (TextView label : visibleLabels(view)) if (label.getText().toString().contains(text)) return true;
        return false;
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
        boolean projectionClimate = true;
        String cpProbe;
        String release = "build=0.9.7-r4";
        String seatData = "", integrityData = "", connectionData = "", cpLive = "unknown", cpView = "";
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
                        + "\nprojection_climate=" + (projectionClimate ? "on" : "off")
                        + "\naa_climate=" + (projectionClimate ? "on" : "off") + "\naa_seat_c=" + seatC + (lightTest[0] ? "\nlight_test=on" : "")
                        + "\ndev_mode=" + (dev ? "1" : "0") + "\ncp_climate=" + climate + "\ncp_theme=" + theme
                        + (stability == null ? "" : "\ncp_stability=" + stability)
                        + "\ncp_mode_live=" + cpLive + "\ncp_view=" + cpView
                        + (cpProbe == null ? "" : "\ncp_probe=" + cpProbe)
                        + "\ncp_theme_state=" + (guarded ? "guarded" : "ready")
                        + "\ncp_climate_state=" + (guarded ? "guarded" : "idle"));
                if (action.startsWith("set projection_climate ")) projectionClimate = action.endsWith(" on");
                if (action.startsWith("set aa_seat_c ")) seatC = Integer.parseInt(action.substring("set aa_seat_c ".length()));
                if (action.startsWith("set ")) return response("");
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
                if ("memory status".equals(action)) return response("memory=done,3,2,16 212,2001,1 8,4,4,6 x x x 324,2000,2 12,4,8,10 x x x");
                if ("diag conn".equals(action)) return response(connectionData);
                if ("diag climate".equals(action)) return response(seatData);
                if ("diag integrity".equals(action)) return response(integrityData);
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

    private static void fixedControls(Fixture f) throws Exception {
        for (String label : Arrays.asList("CarPlay 공조 · 테마", "CarPlay 공조", "CarPlay 세로 테마",
                "무선 CarPlay 중 블루투스 유지", "무선 연결 안정화"))
            check(matching(f.root(), label).isEmpty(), "internal CP option " + label);
        f.tab("Android Auto");
        for (String label : Arrays.asList("1.6", "6.1", "Android Auto 공조"))
            check(matching(f.root(), label).isEmpty(), "internal AA option " + label);
        f.tab("CarPlay");
    }

    private static void projectionClimate(int width, boolean dev) throws Exception {
        String master = "AA 공조 · CarPlay 공조 및 테마(S2)";
        String split = "분할 화면 공조 강제 요청";
        String demo = "차량 앱 · 아이오닉 5 테크 데모";
        try (Fixture f = new Fixture(width, dev, "none")) {
            f.tab("공통 설정");
            one(f.root(), master + " 켜짐");
            f.expectCommand(master, "set projection_climate off");
            one(f.root(), master + " 꺼짐");
            check(!one(f.root(), "외기 전환 기준 1도 증가").isEnabled(), "disabled threshold");
            f.tab("Android Auto");
            check(!one(f.root(), split).isEnabled() && matching(f.root(), master).isEmpty(), "split respects General");
            f.tab("CarPlay");
            check(matching(f.root(), master).isEmpty(), "no duplicate master");
            if (width == 1920) check(!one(f.root(), demo).isEnabled(), "disabled S2 demo");
            f.tab("공통 설정");
            f.expectCommand(master, "set projection_climate on");
            check(one(f.root(), "외기 전환 기준 1도 증가").isEnabled(), "restored threshold");
            f.tab("Android Auto");
            check(one(f.root(), split).isEnabled(), "restored split switch");
            f.tab("CarPlay");
            if (width == 1920) check(one(f.root(), demo).isEnabled(), "restored S2 demo");
        }
    }

    private static void modeControls(int width) throws Exception {
        String[] devOnly = {"S0·S1 독 · 상태바 위치", "최대 프레임레이트"};
        try (Fixture f = new Fixture(width, false, "none")) {
            f.tab("공통 설정");
            one(f.root(), "화면 테마");
            check(matching(f.root(), "복귀 시 이전 재생 상태 유지").isEmpty(), "developer music setting visible outside dev");
            f.expectCommand("길안내 집중 모드","set nav_focus on");
            check(!containsText(f.root(), "계절별 공조") && !containsText(f.root(), "외기 온도에 따른 공조 배치"),
                    "retired seasonal layouts");
            one(f.root(), "외기 전환 기준 1도 증가");
            f.tab("Android Auto");
            check(!containsText(f.root(), "외기 전환 기준"), "threshold must only be edited in General");
            f.expectCommand("분할 화면 공조 강제 요청", "set aa_split_cc on");
            one(f.root(), "분할 화면 밀도 (DPI)");
            f.tab("공통 설정");
            check(matching(f.root(), "10초마다 주간·야간 전환").isEmpty(), "light test visible outside development mode");
            f.expectCommand("라이트", "set cp_appearance light");
            f.expectCommand("다크", "set cp_appearance dark");
            f.expectCommand("자동", "set cp_appearance auto");
            f.tab("CarPlay");
            check(matching(f.root(), "화면 테마").isEmpty(), "duplicate release selector");
            check(f.nav("시나리오") == null, "release scenario tab");
            for (String label : devOnly) check(matching(f.root(), label).isEmpty(), "release exposed " + label);
            for (String label : Arrays.asList("표준 100%", "0 dB")) one(f.root(), label);
            check(matching(f.root(), "개발용").isEmpty(), "release CarPlay developer badge");
            fixedControls(f);
            for (TextView label : visibleLabels(f.root()))
                check(!label.getText().toString().contains("실시간 차량 상태"), "retired vehicle switch");
            if (width == 1920) {
                TextView editor = one(f.root(), "CarPlay 공조 요소 편집 펼치기, " + Integer.bitCount(CpClimateLayout.DEFAULT) + "개 선택");
                editor.performClick();
                for (int slot = 1; slot <= 3; slot++) check(one(f.root(), "내 프리셋 " + slot + "에 저장").isEnabled(),
                        "release preset slot " + slot);
                editor.performClick();
                f.cpView = "split";
                f.refresh();
                check(!containsText(f.root(), "CarPlay 공조 요소 편집") && containsText(f.root(), "순정 분할 화면"),
                        "split hides the saved editor while session mode is pending");
                one(f.root(), "공조는 차량에서 조절하세요");
                f.cpView = "wide";
                f.refresh();
                check(containsText(f.root(), "CarPlay 공조 요소 편집"), "full screen restores editor");
            } else {
                check(!containsText(f.root(), "CarPlay 공조 요소 편집")
                        && containsText(f.root(), "1920×720 와이드 전체 화면"), "compact has no climate editor");
            }
            for (String value : Arrays.asList(null, "", "unknown", "on", "off")) {
                f.stability = value;
                f.refresh();
                fixedControls(f);
            }
            if (width == 1920) {
                f.cpLive = "S2";
                f.refresh();
                one(f.root(), "CarPlay 공조 상태: 응답 대기 중");
                one(f.root(), "CarPlay 테마 상태: 준비 완료");
                f.cpLive = "S1";
                f.refresh();
                one(f.root(), "CarPlay 공조 상태: 응답 대기 중");
                one(f.root(), "CarPlay 테마 상태: 표준 화면");
            } else {
                f.cpView = "wide";
                f.refresh();
                check(!containsText(f.root(), "CarPlay 공조 요소 편집"), "stale wide cannot enable compact controls");
            }
            f.cpLive = "S0";
            f.refresh();
            one(f.root(), "공조는 차량에서 조절하세요");
            one(f.root(), "CarPlay 테마 상태: 표준 화면");
            f.guarded = true;
            f.refresh();
            if (width == 1920) {
                one(f.root(), "테마 보호 해제 · 다시 연결");
                f.cpView = "split";
                f.refresh();
            }
            check(matching(f.root(), "테마 보호 해제 · 다시 연결").isEmpty(), "no theme retry in stock-only view");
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
            one(f.root(), "일반 모드로 전환");
            hasBadge(f.root());
            check(f.nav("시나리오") != null && f.nav("시나리오").getText().toString().contains("개발용"),
                    "developer scenario tab badge");
            f.tab("진단");
            one(f.root(), "모듈 켜기");
            one(f.root(), "막대");
            check(matching(f.root(), "개발용").size() >= 2, "missing diagnostic badges");
            f.tab("공통 설정");
            one(f.root(), "화면 테마");
            f.expectCommand("복귀 시 이전 재생 상태 유지", "set music_resume on");
            f.expectCommand("10초마다 주간·야간 전환", "light-test on");
            f.tab("CarPlay");
            f.tab("공통 설정");
            f.expectCommand("10초마다 주간·야간 전환", "light-test off");
            f.expectCommand("다크", "set cp_appearance dark");
            f.tab("CarPlay");
            check(matching(f.root(), "화면 테마").isEmpty(), "duplicate developer selector");
            for (String label : devOnly) hasBadge((View) one(f.root(), label).getParent());
            for (String label : Arrays.asList("좌측 독", "30 FPS")) one(f.root(), label);
            fixedControls(f);
            f.climate = "on";
            f.theme = "off";
            f.refresh();
            fixedControls(f);
            f.dev = false;
            f.refresh();
            fixedControls(f);
            for (String label : devOnly) check(matching(f.root(), label).isEmpty(), "developer view after release switch");
        }
    }

    private static final String SEATS = "seat.backend=usm\nseat.driver.heat=3\nseat.driver.vent=3\n"
            + "seat.driver.mode=unknown\nseat.driver.level=-1\nseat.driver.reason=no_state\nseat.driver.cp_reason=no_state\nseat.driver.age_ms=-1\n"
            + "seat.passenger.heat=2\nseat.passenger.vent=0\nseat.passenger.mode=none\n"
            + "seat.passenger.level=0\nseat.passenger.reason=ready\nseat.passenger.cp_reason=ready\nseat.passenger.age_ms=126";

    private static void climateAndBuild(int width) throws Exception {
        try (Fixture f = new Fixture(width, false, "none")) {
            postpone(android.app.AlertDialog.last);
            final String product = "0123456789abcdef0123456789abcdef01234567";
            final String release = "build=danpung-" + About.VERSION + "\nbuild_tier=fast-test"
                    + "\nonebin_model=cvev_kr\ncc_layout=1\nproduct_commit=" + product
                    + "\ncommit=unsafe-input\ntest_commit=" + product;
            f.release = release;
            f.refresh();
            one(f.root(), "일반 모드");
            one(f.root(), "시험판 · " + About.VERSION);
            f.tab("진단");
            one(f.root(), "시험판 · " + About.VERSION + "  ·  일반 모드  ·  상세 보기").performClick();
            String details = android.app.AlertDialog.last.message.toString();
            check(details.contains("cvev_kr") && details.contains(product.substring(0, 12))
                    && !details.contains(product) && !details.contains("unsafe-input"), "validated build IDs");
            android.app.AlertDialog.last.dismiss();
            check(matching(f.root(), "측정 시작").isEmpty(), "memory trial hidden from normal mode");
            check(Bridge.allowedAction("memory status") && Bridge.allowedAction("memory arm")
                    && Bridge.allowedAction("memory clear") && !Bridge.allowedAction("memory 1024")
                    && !Bridge.allowedAction("memory arm extra"), "memory has a closed command vocabulary");
            f.connectionData = "recording=0\nreturn_trace=2,1,1,0,5,3,1,980,990,x,x";
            one(f.root(), "연결").performClick();
            Handler.deliverReply();
            check(containsText(f.root(), "같은 휴대전화 복귀") && containsText(f.root(), "후방 카메라 사용 중 보류")
                    && containsText(f.root(), "+980 ms") && !containsText(f.root(), "return_trace"), "wireless timeline");
            f.connectionData = "recording=0\nreturn_trace=3,2,0,1,11,0,0,0,310,450,802";
            one(f.root(), "연결").performClick();
            Handler.deliverReply();
            check(containsText(f.root(), "CarPlay  ·  유선") && containsText(f.root(), "연결 종료 요청 확인")
                    && containsText(f.root(), "+802 ms") && !containsText(f.root(), "블루투스 통신"), "wired stop");
            f.connectionData = "recording=0\nreturn_trace=3,2,1,1,0,0,1,x,x,20,30";
            one(f.root(), "연결").performClick();
            Handler.deliverReply();
            check(containsText(f.root(), "이번 시동의 연결 기록이 아직 없습니다.") && !containsText(f.root(), "+802 ms"),
                    "invalid timeline never retains older proof");
            f.seatData = SEATS + "\nseat.rear_left.heat=2\nseat.rear_left.vent=0\nseat.rear_left.reason=rear_locked"
                    + "\nseat.rear_right.heat=3\nseat.rear_right.vent=0\nseat.rear_right.mode=heat\nseat.rear_right.level=2"
                    + "\nseat.rear_right.reason=ready\nseat.rear_right.cp_reason=ready\nseat.rear_right.age_ms=15"
                    + "\nseat.rear_right.source=usm\nseat.rear_right.raw=7"
                    + "\nseat.aa.buttons=-------r-----d--------\nseat.aa.first=0\nseat.aa.latest=128\nseat.aa.shown=8320\nseat.aa.seed=0"
                    + "\nseat.cp.buttons=------------b---------\nseat.cp.first=0\nseat.cp.latest=4096\nseat.cp.shown=4096";
            int begin = f.requests.size();
            one(f.root(), "공조").performClick();
            Handler.deliverReply();
            one(f.root(), "앞좌석 공조  ·  USM");
            one(f.root(), "뒷좌석 왼쪽  ·  뒷좌석 잠금");
            one(f.root(), "Android Auto 버튼별 상태 보기").performClick();
            check(containsText(f.root(), "풍향  ·  활성화 전송 미확인")
                    && containsText(f.root(), "비활성 → 활성") && containsText(f.root(), "응답 전의 초기값"),
                    "show first and recent AA permissions without inventing seed values");
            one(f.root(), "CarPlay 버튼별 상태 보기").performClick();
            check(containsText(f.root(), "뒷유리 열선  ·  차량 제어 제한") && containsText(f.root(), "미수신 → 수신")
                    && containsText(f.root(), "iPhone 화면 표시는 다를 수 있습니다."), "CP reports vehicle readings");
            one(f.root(), "뒷좌석 오른쪽  ·  차량 제어 가능").performClick();
            String card = android.app.AlertDialog.last.message.toString();
            check(card.contains("열선 2단") && card.contains("차량 상태 코드  7")
                    && card.contains("CarPlay  ·  차량 제어 가능"), "each rear card uses the correct seat");
            android.app.AlertDialog.last.dismiss();
            one(f.root(), "운전석  ·  현재 단계 미수신");
            one(f.root(), "동승석  ·  차량 제어 가능");
            one(f.root(), "열선 3단  ·  통풍 3단\n관측 상태  미확인\n응답 경과  미확인\nAA 저장 배치  스마트 시트 (18 °C)");
            one(f.root(), "열선 2단  ·  통풍 미장착\n관측 상태  꺼짐\n응답 경과  126 ms\nAA 저장 배치  스마트 시트 (18 °C)");
            theme(f, android.content.res.Configuration.UI_MODE_NIGHT_NO);
            one(f.root(), "운전석  ·  현재 단계 미수신");
            f.seatData = SEATS.replace("usm", "bcm_vr").replace("no_state", "read_only")
                    .replace("level=-1", "level=2").replace("mode=unknown", "mode=heat")
                    .replace("age_ms=-1", "age_ms=1532");
            one(f.root(), "공조").performClick();
            check(matching(f.root(), "운전석  ·  현재 단계 미수신").isEmpty(), "clear pending snapshot");
            Handler.deliverReply();
            one(f.root(), "앞좌석 공조  ·  BCM + VR");
            one(f.root(), "운전석  ·  차량 제어 제한");
            one(f.root(), "열선 3단  ·  통풍 3단\n관측 상태  열선 2단\n응답 경과  1.5초\nAA 저장 배치  스마트 시트 (18 °C)");
            String split = f.seatData.replace("driver.cp_reason=read_only", "driver.cp_reason=ready")
                    .replace("passenger.cp_reason=ready", "passenger.cp_reason=read_only");
            f.seatData = split;
            one(f.root(), "공조").performClick();
            Handler.deliverReply();
            one(f.root(), "운전석  ·  AA 제한  ·  CarPlay 가능");
            one(f.root(), "동승석  ·  AA 가능  ·  CarPlay 제한");
            f.seatData = "seat.backend=none\nseat.driver.reason=unavailable\nseat.passenger.reason=disabled";
            one(f.root(), "공조").performClick();
            Handler.deliverReply();
            one(f.root(), "운전석  ·  차량 응답 없음");
            one(f.root(), "동승석  ·  공조 제어 꺼짐");
            f.seatData = "seat.backend=usm\nseat.driver.reason=ready\nseat.driver.level=0";
            one(f.root(), "공조").performClick();
            Handler.deliverReply();
            one(f.root(), "운전석  ·  제어 가능 여부 미확인");
            f.seatData = "";
            one(f.root(), "공조").performClick();
            Handler.deliverReply();
            one(f.root(), "공조 상태를 확인하지 못했습니다. 공조를 다시 눌러 주세요.");
            f.seatData = SEATS;
            one(f.root(), "공조").performClick();
            f.tab("정보");
            Handler.deliverReply();
            f.tab("진단");
            check(matching(f.root(), "운전석  ·  현재 단계 미수신").isEmpty(), "late snapshot after leaving tab");
            check(f.requests.subList(begin, f.requests.size()).equals(
                    java.util.Collections.nCopies(7, "diag climate")), "seat diagnostics must issue only explicit reads");
            f.tab("설정 관리");
            f.dev = true;
            f.climate = "on";
            f.release = release.replace("fast-test", "official-release") + "\ncp_dock=left\ncp_fps=30";
            f.refresh();
            check(matching(f.root(), "개발 모드").size() == 2, "developer header and settings card");
            f.tab("진단");
            int beforeMeasure = f.requests.size();
            one(f.root(), "측정 시작").performClick();
            check(android.app.AlertDialog.last.message.toString().contains("다음 연결부터")
                    && f.requests.size() == beforeMeasure, "explicit consent before memory measurements");
            android.app.AlertDialog.last.dismiss();
            one(f.root(), "측정 결과").performClick();
            Handler.deliverReply();
            check(containsText(f.root(), "전용 4 → 8") && containsText(f.root(), "전면 확인 212 → 324 ms")
                    && !containsText(f.root(), "DCarPlay   RSS"), "memory report is restricted to observed libraries");
            f.tab("설정 관리");
            one(f.root(), "정식판 · " + About.VERSION);
            one(f.root(), "일반 모드로 전환").performClick();
            String changes = android.app.AlertDialog.last.message.toString();
            check(changes.contains("독 위치 → 자동") && changes.contains("최대 프레임 → 60 FPS")
                    && !changes.contains("세로 테마"), "show real changes");
            android.app.AlertDialog.last.dismiss();
            f.release = release + "\ncp_dock=auto\ncp_fps=60";
            f.theme = "on";
            f.refresh();
            one(f.root(), "일반 모드로 전환").performClick();
            check(!android.app.AlertDialog.last.message.toString().contains("CarPlay"), "exclude unchanged options");
            android.app.AlertDialog.last.dismiss();
            UiText.select("en", null);
            try {
                String report = "integrity_detail=v1\nintegrity_scope=collector\nintegrity_items=9\n"
                        + "integrity_equal=9\nintegrity_different=0\nintegrity_unknown=0\nintegrity_truncated=0";
                String raw = "status = mismatch";
                String same = IntegrityDiagnostics.describe(StatusModel.parse(report), raw);
                check(same.contains("compared files match") && same.endsWith(raw), "preserve original warning");
                String change = report.replace("equal=9", "equal=8").replace("different=0", "different=1");
                check(IntegrityDiagnostics.describe(StatusModel.parse(change), raw).contains("Visible files differ"),
                        "different current file");
                check(IntegrityDiagnostics.describe(StatusModel.parse(report.replace("equal=9", "equal=10")), raw)
                        .equals(raw), "do not summarise broken counts");
                check(IntegrityDiagnostics.describe(StatusModel.parse(report.replace("truncated=0", "truncated=1")), raw)
                        .contains("could not be compared"), "partial evidence");
                StatusModel settings = StatusModel.parse("cc_layout=4\nbuild_tier=other\ncp_theme=on\ncp_climate=off");
                check(settings.tierLabel().equals("Tier unknown"), "unknown tier is not official");
                check(!settings.leaveDeveloperQuestion().contains("theme"), "leaving developer mode never changes the fixed theme");
                android.widget.LinearLayout box = new android.widget.LinearLayout(f.activity);
                new SeatDiagnostics(StatusModel.parse(SEATS), settings).render(f.activity, box, true);
                one(box, "Driver  ·  Waiting for seat state");
                one(box, "Passenger  ·  Vehicle control available");
                one(box, "Heat 2 levels  ·  Vent Not fitted\nObserved  Off\nSample age  126 ms\nSaved AA layout  No button");
                String mixed = SEATS.replace("seat.backend=usm", "seat.backend=mixed")
                        + "\nseat.driver.source=usm\nseat.passenger.source=bcm";
                new SeatDiagnostics(StatusModel.parse(mixed), settings).render(f.activity, box, true);
                one(box, "Front seats  ·  Per-seat sources");
                one(box, "Passenger  ·  Vehicle control available");
                check(containsText(box, "Source  USM") && containsText(box, "Source  BCM + VR"),
                        "mixed service sources follow the individual seat");
                new SeatDiagnostics(StatusModel.parse(mixed.replace("source=bcm", "source=bogus")), settings)
                        .render(f.activity, box, false);
                check(matching(box, "Passenger  ·  Vehicle control available").isEmpty(), "unknown route is never ready");

                String two = mixed.replace("mode=none", "mode=heat").replace("level=0", "level=2");
                for (String wrong : new String[]{two.replace("level=2", "level=3"), two.replace("mode=heat", "mode=vent"),
                        two.replace("heat=2", "heat=9"), two.replace("vent=0", "vent=-1"), two.replace("age_ms=126", "age_ms=5001")}) {
                    new SeatDiagnostics(StatusModel.parse(wrong), settings).render(f.activity, box, true);
                    check(matching(box, "Passenger  ·  Vehicle control available").isEmpty(),
                            "out-of-range, incomplete or stale samples cannot claim control");
                }
                new SeatDiagnostics(StatusModel.parse(two.replace("age_ms=126", "age_ms=5000")), settings)
                        .render(f.activity, box, false);
                one(box, "Passenger  ·  Vehicle control available");
                check(containsText(box, "Observed  Heat 2"), "valid two-step upper limit");
                new SeatDiagnostics(StatusModel.parse(split), settings).render(f.activity, box, true);
                one(box, "Driver  ·  AA restricted  ·  CarPlay available");
                one(box, "Passenger  ·  AA available  ·  CarPlay restricted");
                new SeatDiagnostics(StatusModel.parse(SEATS.replace("seat.passenger.cp_reason=ready", "")),
                        settings).render(f.activity, box, true);
                one(box, "Passenger  ·  AA available  ·  CarPlay unknown");
                new SeatDiagnostics(StatusModel.parse(SEATS.replace("driver.cp_reason=no_state", "driver.cp_reason=ready")),
                        settings).render(f.activity, box, true);
                one(box, "Driver  ·  AA Waiting for seat state  ·  CarPlay unknown");
            } finally { UiText.select("ko", null); }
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
            for (String label : Arrays.asList("미저장 기록 삭제", "상시 기록", "기본값 복원", "일반 모드로 전환"))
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

            f.tab("공통 설정");
            Handler.delayed.remove(0).task.run();
            TextView step = one(f.root(), "외기 전환 기준 1도 증가");
            check(step.isEnabled(), "draft edit during job-status");
            step.performClick();
            TextView apply = one(f.root(), "기준 적용");
            check(apply.isEnabled(), "draft Apply during job-status");
            apply.performClick();
            check(!apply.isEnabled(), "duplicate Apply while waiting");
            Handler.deliverReply(); // running job-status releases the queued batch
            Handler.deliverReply(); // batch requests fresh ui-state
            Handler.deliverReply();
            check(f.requests.equals(Arrays.asList("ui-state", "ui-state", "job-status", "set aa_seat_c 19", "ui-state")),
                    "overlapping read/write request order " + f.requests);
            one(f.root(), "외기 전환 기준  · 19 °C");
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
            String text = "요청 S2 · 연결 7 · 관측 S2\n제안 15 / 활성 15 · 292×110 mm · 독 왼쪽 · 경로 응답 · 회전 상태 관측"
                    + "\n원본 st=1 수신 1개 · st=2 누적 1개\n차로 1묶음 · 최근 1·2";
            TextView probe = one(f.root(), text);
            one(f.root(), "st는 원본 차로 등급입니다. 0 제외 · 1 가능 · 2 추천. 이번 경로에서 받은 차로 수를 누적합니다. 최근 차로는 수신 순서로 표시합니다.");
            check(probe.getLayoutParams().width == ViewGroup.LayoutParams.MATCH_PARENT
                    && probe.getLayoutParams().height == ViewGroup.LayoutParams.WRAP_CONTENT
                    && probe.getMaxLines() == Integer.MAX_VALUE && probe.getEllipsize() == null,
                    "probe must wrap at width " + width + " without truncating lane status");
            f.cpProbe = tied;
            f.refresh();
            one(f.root(), "요청 S2 · 연결 8 종료 · 관측 S0 · 첫 협상 공조 보호"
                    + "\n제안 1 / 활성 0 · 크기 미확인 · 독 하단 · 경로 종료 · 회전 상태 미관측"
                    + "\n원본 st=1 미관측 · st=2 누적 2개\n차로 1묶음 · 최근 2·2 (추천 2개)");
            f.cpProbe = "v1;9;1;-1;-1;-1;0;0;0;0;0;0;0;0;0;-";
            f.refresh();
            one(f.root(), "요청 S2 · 연결 9 · 관측 미확인\n제안 미확인 / 활성 미확인 · 크기 미확인 · 독 미확인"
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

    private static final String PREVIEW = "\nnav_focus=on\naa_split_cc=off\naa_stock_lanes=estimate\narrival_hold=on\nnav_filter=on\nnav_slot=2"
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
            one(first.content, "길안내 집중").performClick();
            GuidanceDiagram waiting = illustration(first.content);
            check(waiting.getContentDescription().toString().contains("설정을 확인"), "no made-up setting before read");
            f.release += PREVIEW + "\ntunnel_guide=on\ncp_appearance=dark";
            f.refresh();
            diagram(first.content, "길안내 유지");
            int before = f.requests.size();
            theme(f, android.content.res.Configuration.UI_MODE_NIGHT_NO | 3);
            android.app.AlertDialog light = android.app.AlertDialog.last;
            check(DanpungColors.light && DanpungColors.BG != dark && !first.isShowing()
                    && light != first && light.isShowing(), "daytime rebuilds visible notice");
            check(f.activity.selectedTheme == android.R.style.Theme_Holo_Light_NoActionBar_Fullscreen, "day theme");
            diagram(light.content, "직접 넘김");
            diagram(light.content, "길안내 유지");
            one(light.content, "스마트 버튼").performClick();
            diagram(light.content, "MAX A/C");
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
                    && !label.matches("(?s).*1\\.0\\.[0-9]+-r[0-9].*"), "no trial history in a release comparison");
            if (label.equals(UiText.t("AA와 CarPlay 공조 통합", "Shared climate switch"))) notes = true;
            if (notes && !(v instanceof Button)) copy.add(label);
        }
        check(copy.size() == 22, "eleven release changes and their explanations");
        one(root, UiText.t("AA 추천 차선", "AA lane suggestions"));
        one(root, UiText.t("AA 안내 거리", "AA guidance distance"));
        check(copy.toString().contains(UiText.t("50m 이내", "within 50 m")), "junction tolerance");
        one(root, UiText.t("내 차에 맞는 공조 배치", "Climate for your car"));
        // Every note names the control as the settings page labels it.
        for (String feature : new String[] {UiText.t("공통 설정 → 공조", "General → Climate"),
                UiText.t("분할 화면 공조 강제 요청", "Force split-screen climate request"),
                UiText.t("내 차량에 맞게 구성", "Match my car"), UiText.t("자동 맞춤", "Auto fit"),
                UiText.t("계기판·HUD 차선 안내", "Cluster and HUD lanes"), UiText.t("추천 추정", "Estimate lanes"),
                UiText.t("안내 보정", "Guidance adjustments"), UiText.t("미디어 · 오디오", "Media and audio"),
                UiText.t("설정 관리 → 내 설정 백업", "Settings → Settings backup"),
                UiText.t("테크 데모", "tech demo")}) {
            check(copy.toString().contains(feature), "missing entry point " + feature);
        }
        // Diagnostics and developer-only options belong in the change log.
        for (String internal : new String[] {UiText.t("개발", "eveloper"), UiText.t("진단", "iagnostic"),
                "audio-timeline"}) {
            check(!copy.toString().contains(internal), "internal topic in the owner's notes " + internal);
        }
        one(root, UiText.t("단풍 새 기능", "What’s new in Danpung") + "  ·  1.0.2 → 1.0.3");
        one(root, UiText.t("AA 분할 화면 공조", "AA split-screen climate"));
        one(root, UiText.t("순정 분할", "Split screen"));
        one(root, UiText.t("스마트 공조 버튼", "Smart climate controls"));
        one(root, UiText.t("길안내 집중 모드", "Navigation focus"));
        one(root, UiText.t("CarPlay 독과 음량 표시", "CarPlay dock and volume"));
        one(root, UiText.t("무선 연결 보강", "Wireless connection"));
        one(root, UiText.t("USB로 설정 옮기기", "Transfer your settings"));
        one(root, UiText.t("CarPlay 차량 앱 데모", "CarPlay Vehicle app demo"));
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
            diagram(trial.content, "핸들 열선");
            diagram(trial.content, "MAX A/C");
            int calls = f.requests.size();
            one(trial.content, "순정 분할").performClick();
            for (String text : new String[]{"Android Auto", "CarPlay", "1280 px", "640 px"})
                diagram(trial.content, text);
            one(trial.content, "길안내 집중").performClick();
            diagram(trial.content, "길안내 유지");
            f.release = version + "\nbuild_tier=fast-test\nmedia_auto_popup=off";
            f.refresh();
            diagram(trial.content, "팝업 꺼짐");
            f.release = version + "\nbuild_tier=fast-test";
            f.refresh();
            calls = f.requests.size();
            one(trial.content, "스마트 버튼").performClick();
            diagram(trial.content, "MAX A/C");
            check(f.requests.size() == calls, "preview sends no commands");
            check(complete.equals(releaseComparison(trial.content)), "examples do not change the comparison");
            check(matching(trial.content, "교차로 추천 차선").isEmpty(), "no stale release notes");
            f.seatC = 26;
            f.refresh();
            diagram(trial.content, "< 26 °C");
            diagram(trial.content, "≥ 26 °C");
            f.seatC = 18;
            f.refresh();
            diagram(trial.content, "≥ 18 °C");
            diagram(trial.content, "MAX A/C");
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
            f.activity.prefs.edit().putString("ack/test", "1.0.3-r10/86").commit();
            f.activity.onNewIntent(null);
            f.refresh();
            check(!trial.isShowing() && android.app.AlertDialog.last == trial, "older test build stays acknowledged");
            f.activity.prefs.edit().putString("ack/test", "1.0.1-r6/66")
                    .putString("seen/test/1.0.1-r6", "1").commit();
            f.activity.onNewIntent(null);
            f.refresh();
            trial = android.app.AlertDialog.last;
            check(trial.isShowing() && matching(trial.content, "AA 분할 화면 공조").size() == 1,
                    "r6 acknowledged must still include all updates since 1.0.2");
            check(complete.equals(releaseComparison(trial.content)), "full comparison after r6");
            diagram(trial.content, "MAX A/C");
            postpone(trial);
            check(f.activity.prefs.getString("ack/test", "").equals("1.0.1-r6/66"),
                    "previous version must survive postponement");
            f.activity.onNewIntent(null);
            f.refresh();
            trial = android.app.AlertDialog.last;
            check(trial.isShowing(), "new release still pending");
            one(trial.content, "다시 열지 않기").performClick();
            f.activity.prefs.edit().putString("ack/test", "1.0.1-r4/64").commit();
            f.activity.onNewIntent(null);
            f.refresh();
            trial = android.app.AlertDialog.last;
            check(trial.isShowing(), "a new test version opens even with the whole catalog marked as read");
            check(complete.equals(releaseComparison(trial.content)), "full comparison after r4");
            one(trial.content, "다시 열지 않기").performClick();
            f.activity.prefs.edit().putString("ack/official", "1.0.1-r7/67").commit();
            f.release = version + "\nbuild_tier=official-release\ndev_mode=1";
            f.activity.onNewIntent(null);
            f.refresh();
            android.app.AlertDialog official = android.app.AlertDialog.last;
            check(official != trial && official.isShowing(), "release independent of test acknowledgement");
            check(complete.equals(releaseComparison(official.content)), "full comparison after 1.0.1");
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

    private static final String PATCH_OK = "lp_wrapper=1\nlp_safe=0\nlp_mounted_ok=13\nlp_mounted_total=13\n"
            + "lp_farmed_ok=8\nlp_farmed_total=8\nlp_unmounted=0";
    private static final String PATCH_GAP = PATCH_OK.replace("mounted_ok=13", "mounted_ok=5")
            .replace("unmounted=0", "unmounted=8") + "\ncompat_tier=compat";

    private static String integrityReport(boolean ok) {
        String counts = ok ? "status=ok wrapper=1 safe=0 live=21/21 out=21/21 mounted=13/13 farmed=8/8 unmounted=0"
                : "status=mismatch wrapper=1 safe=0 live=13/21 out=20/21 mounted=5/13 farmed=8/8 unmounted=8";
        counts += " pkg_status=ok";
        String reply = "integrity=" + counts + "\n" + counts.replace(" out=", " out_verified=").replace(" ", "\n");
        if (ok) return reply;
        StringBuilder s = new StringBuilder(reply).append("\nintegrity_detail=v1\nintegrity_scope=collector")
                .append("\nintegrity_items=9\nintegrity_equal=7\nintegrity_different=1\nintegrity_unknown=1\nintegrity_truncated=0");
        int i = 0;
        for (String name : new String[]{"GPM","DiPO","Navi","PhoneProjection","iAP2","Bluetooth","BtSettings"})
            s.append("\nintegrity_item_").append(++i).append('=').append(name).append(",unmounted,verified,equal");
        return s.append("\nintegrity_item_8=FeatureXml,unmounted,verified,different")
                .append("\nintegrity_item_9=FeatureXml,absent,unavailable,unknown").toString();
    }

    private static void patchCard(int width) throws Exception {
        try (Fixture f = new Fixture(width, false, "none")) {
            f.release += "\n" + PATCH_GAP + "\nincidents=10";
            f.refresh();
            check(containsText(f.root(), "오류 기록 10건") && containsText(f.root(), "USB 저장 대기"), "retention hint");
            f.tab("진단");
            check(containsText(f.root(), "적용 확인  13/21") && containsText(f.root(), "호환 모드"), "watch summary");
            one(f.root(), "기존 파일");
            one(f.root(), "추가 파일");
            check(!containsText(f.root(), "DEX 팜"), "additional files are not DEX");
            f.integrityData = integrityReport(false)
                    + "\nstock_inputs=livepatch_table_v1\nstock_aa_receiver=AX1.V039,CVEV.V040,NEEV.V039,NX4.V039"
                    + "\nstock_gpm=unlisted\nstock_phone_projection=missing\nstock_iap2=../../synthetic";
            one(f.root(), "무결성").performClick();
            Handler.deliverReply();
            check(containsText(f.root(), "점검 필요  ·  적용 확인 13/21  ·  미확인 8")
                    && containsText(f.root(), "일치 7  ·  다름 1  ·  미확인 1"), "logical and physical counts");
            check(!containsText(f.root(), "integrity_item_") && !containsText(f.root(), "1.  Android Auto"),
                    "details start closed");
            int commands = f.requests.size();
            one(f.root(), "파일별 결과 보기").performClick();
            check(containsText(f.root(), "8.  차량 설정  ·  적용 미확인  ·  내용 다름"), "settings are individual files");
            check(!containsText(f.root(), "USB Wi-Fi 드라이버 안내"), "keep unrelated controls out of file comparisons");
            one(f.root(), "순정 파일 대조 보기").performClick();
            check(containsText(f.root(), "AA 수신기  ·  AX1 V039, CVEV V040, NEEV V039, NX4 V039")
                    && containsText(f.root(), "AA 앱  ·  일치 자료 없음")
                    && containsText(f.root(), "폰 프로젝션  ·  기록 없음")
                    && containsText(f.root(), "iAP2 앱  ·  확인 불가") && !containsText(f.root(), "synthetic"),
                    "only show closed stock labels outside raw view");
            one(f.root(), "순정 파일 대조 접기").performClick();
            one(f.root(), "진단 원문 보기").performClick();
            check(containsText(f.root(), "integrity_item_9 = FeatureXml,absent"), "preserve raw details");
            one(f.root(), "파일별 결과 접기").performClick();
            one(f.root(), "진단 원문 접기").performClick();
            check(f.requests.size() == commands, "expansion is purely local");
            String records = integrityReport(true) + "\nstock_inputs=livepatch_table_v1"
                    + "\nstock_aa_receiver=NEEV.V039,CVEV.V040\nstock_gpm=unlisted\nstock_cp_utils=CEEV.V040,CVEV.V040";
            f.integrityData = records + "\nstock_baseline=CVEV.V040\nstock_comparison=MDUUUUUUUUUMU\nstock_selector=240,1";
            one(f.root(), "무결성").performClick();
            Handler.deliverReply();
            one(f.root(), "순정 파일 대조 보기").performClick();
            check(containsText(f.root(), "CVEV V040 기준   일치 2  ·  다름 1  ·  미확인 10")
                    && containsText(f.root(), "EV6 V040 혼합형  ·  11개 선언 일치")
                    && containsText(f.root(), "기기 연결  ·  미확인")
                    && containsText(f.root(), "미확인   차량 설정"), "active model and observed selector are separate");
            String confirmed = records + "\nstock_baseline=CVEV.V040\nstock_comparison=MDMUUUUUUUUMU"
                    + "\nstock_selector=240,1\nstock_phone_projection=CVEV.V040\nstock_readers=verified";
            String mapped = records + "\nstock_baseline=unknown\nstock_comparison=UUUUUUUUUUUUU"
                    + "\nstock_selector=240,4\nstock_phone_projection=unlisted\nstock_readers=compatible";
            for (String[] example : new String[][]{
                    {confirmed, "검증"}, {mapped, "호환"},
                    {mapped.replace("240,4", "255,5"), "호환"},
                    {mapped.replace("240,4", "255,5").replace("compatible", "verified"), "미확인"},
                    {confirmed.replace("240,1", "255,5"), "미확인"},
                    {mapped.replace("240,4", "240,1"), "호환"},
                    {mapped.replace("unlisted\nstock_readers", "missing\nstock_readers"), "미확인"},
                    {confirmed.replace("240,1", "240,4"), "미확인"},
                    {confirmed.replace("MDM", "MDD"), "미확인"},
                    {confirmed.replace("240,1", "240,2"), "미확인"},
                    {mapped.replace("compatible", "verified"), "미확인"},
                    {mapped.replace(integrityReport(true), integrityReport(false)), "미확인"}}) {
                f.integrityData = example[0];
                one(f.root(), "무결성").performClick();
                Handler.deliverReply();
                one(f.root(), "순정 파일 대조 보기").performClick();
                boolean roles = example[0].contains("stock_selector=255,5");
                if (roles) check(containsText(f.root(), "11개 역할 자동 연결"), "missing native role result");
                check(containsText(f.root(), "기기 연결  ·  " + example[1]),
                        "reader grade must agree with stock input and current integrity " + example[1]);
            }
            f.integrityData = records + "\nstock_baseline=unknown\nstock_comparison=UUUUUUUUUUUUU\nstock_selector=39,3";
            one(f.root(), "무결성").performClick();
            Handler.deliverReply();
            one(f.root(), "순정 파일 대조 보기").performClick();
            check(containsText(f.root(), "차량 기준 미확인") && containsText(f.root(), "정보 부족으로 기본값 사용")
                    && !containsText(f.root(), "혼합형"), "never infer a vehicle from the fallback or a shared hash");
            f.integrityData = integrityReport(true);
            one(f.root(), "무결성").performClick();
            Handler.deliverReply();
            check(containsText(f.root(), "검사 통과  ·  적용 확인 21/21")
                    && !containsText(f.root(), "파일별 결과 보기"), "replace, never retain stale warnings");
            f.tab("기록");
            f.tab("진단");
            check(!containsText(f.root(), "검사 통과"), "discard stale evidence");
        }
        UiText.select("en", null);
        try {
            String full = integrityReport(true);
            for (String damaged : new String[]{full.replace("live=21", "live=13"),
                    full.replace("\nmounted=13/13", ""), full.replace("out_verified=21", "out_verified=19"),
                    full.replace("wrapper=1", "wrapper=0"), full.replace("farmed=8/8", "farmed=08/8"),
                    full.replace("unmounted=0", "unmounted=2"), full + "\nintegrity_detail=v1"})
                check(!new IntegrityDiagnostics(StatusModel.parse(damaged), damaged).readable(), "reject false pass");
            check(new IntegrityDiagnostics(StatusModel.parse(full), full).readable(), "complete report");
            String events = "nemesis_history_rows=2\nnemesis.history=seq=3 rc=26\nnemesis.history=seq=4 rc=0\n";
            StatusModel history = StatusModel.parse(events + full);
            check(history.text().contains("seq=3 rc=26") && history.text().indexOf("seq=3 rc=26")
                    < history.text().indexOf("seq=4 rc=0"), "keep each history row");
            check(new IntegrityDiagnostics(history, history.text()).readable(), "expected repeated history rows");
            for (String bad : new String[]{full.replace("pkg_status=ok", "pkg_status=pending"),
                    full.replace("pkg_status=ok", "pkg_status=bad"), full.replace("pkg_status=ok", ""),
                    full.replace("status=ok wrapper", "status=mismatch status=ok wrapper"),
                    full.replace("live=21/21 ", "live=0/21 live=21/21 "),
                    full + "\npkg_status=bad", "status=mismatch\n" + full}) {
                check(!new IntegrityDiagnostics(StatusModel.parse(bad), bad).readable(), "reject conflicting package status");
            }
            String pending = full.replace("pkg_status=ok", "pkg_status=pending")
                    .replace("status=ok", "status=unavailable");
            IntegrityDiagnostics waiting = new IntegrityDiagnostics(StatusModel.parse(pending), pending);
            check(waiting.readable(), "retain counts while pending");
            android.widget.LinearLayout pendingBox = new android.widget.LinearLayout(new MainActivity());
            waiting.render(new MainActivity(), pendingBox, false);
            one(pendingBox, "Restart pending");
            check(!containsText(pendingBox, "Checks passed"), "wait before claiming success");
            String empty = full.replace("status=ok", "status=unavailable").replace("21/21", "0/0")
                    .replace("13/13", "0/0").replace("8/8", "0/0");
            IntegrityDiagnostics missing = new IntegrityDiagnostics(StatusModel.parse(empty), empty);
            check(missing.readable(), "recognize explicitly missing targets");
            missing.render(new MainActivity(), pendingBox, false);
            one(pendingBox, "Danpung target list unavailable");
            check(!containsText(pendingBox, "0 / 0") && !containsText(pendingBox, "Checks passed"), "unknown counts");
            String zero = empty.replace("status=unavailable", "status=ok");
            check(!new IntegrityDiagnostics(StatusModel.parse(zero), zero).readable(), "reject an empty pass");
            String gap = integrityReport(false);
            android.widget.LinearLayout box = new android.widget.LinearLayout(new MainActivity());
            new IntegrityDiagnostics(StatusModel.parse(gap), gap).render(new MainActivity(), box, false);
            one(box, "Check needed  ·  Applied 13/21  ·  Unconfirmed 8");
            one(box, "Show file results").performClick();
            check(containsText(box, "Vehicle settings  ·  Unconfirmed  ·  Different"), "English details");
            check(containsText(box, "Missing output record"), "insufficient data for output check");
            String local = gap.replace("FeatureXml,absent,unavailable", "AaReceiver,farmed,chain");
            new IntegrityDiagnostics(StatusModel.parse(local), local).render(new MainActivity(), box, false);
            one(box, "Show file results").performClick();
            check(containsText(box, "AA receiver  ·  Reported applied  ·  Danpung not verified separately"),
                    "chain-only verification cannot be presented as a confirmed file");
        } finally { UiText.select("ko", null); }
    }

    private static void patchCounts() {
        for (String fragment : new String[]{"lp_unmounted=0", "lp_mounted_ok=13", "lp_farmed_total=8"}) {
            StatusModel partial = StatusModel.parse(PATCH_OK.replace(fragment, ""));
            check(partial.patchState() != StatusModel.PatchState.HEALTHY, "partial " + fragment);
        }
        for (String invalid : new String[]{"-1", "2147483647", "x", "08", "+8", "8.0"}) {
            StatusModel partial = StatusModel.parse(PATCH_OK.replace("=8", "=" + invalid));
            check(partial.patchState() != StatusModel.PatchState.HEALTHY, "bad report " + invalid);
        }
        check(StatusModel.parse(PATCH_OK).patchState() == StatusModel.PatchState.HEALTHY, "all targets applied");
        check(StatusModel.parse(PATCH_OK.replace("lp_", "")).patchState() == StatusModel.PatchState.HEALTHY,
                "standalone livepatch-status fields");
        check(StatusModel.parse(PATCH_OK.replace("lp_safe=0", "lp_safe=on")).patchState() ==
                StatusModel.PatchState.SAFE, "active safety mode");
        check(StatusModel.parse(PATCH_OK.replace("lp_farmed_ok=", "farmed_ok=")).patchState()
                != StatusModel.PatchState.HEALTHY, "no mixing two snapshots");
        StatusModel gap = StatusModel.parse(PATCH_GAP);
        check(gap.patchState() == StatusModel.PatchState.FAULT
                && gap.livepatchSummary().contains("13/21") && gap.livepatchNavNote().contains("13/21"),
                "report aggregate in both views");
    }

    private static void release103() {
        String proof = new String(new char[64]).replace('\0','e');
        for (String req : Arrays.asList("backup-save ko", "backup-list auto", "backup-preview 99 en",
                "backup-restore 1 "+proof+" ko","backup-undo "+proof+" en","backup-undo-preview auto",
                "set nav_focus on","set music_resume on","set cp_demo off","set aa_seat_c 0","set aa_seat_c 35",
                "set aa_split_dpi 200","set aa_split_cc on","climate-layout cc_split 1",
                "cpcc-layout v2:16777216","climate-layout cc_split v2:compact:SMART_WHEEL:AC")) {
            check(Bridge.allowedAction(req), "new command rejected " + req);
        }
        for (String req : Arrays.asList("backup-preview 0 ko", "backup-save en extra", "backup-list",
                "backup-restore 1 x ko", "backup-undo "+proof+" ../", "backup-undo "+proof+" ko\n",
                "climate-layout ../cc.layout 1","climate-layout cpcc_winter 2","set aa_split_dpi 600",
                "set cc_season off","set cc_smart on","climate-layout cpcc_summer v1:3","climate-layout cc_winter absent",
                "cpcc-layout v2:16777218","climate-layout cc_split v2:compact:SMART_WHEEL:MAX_AC",
                "set aa_split_cc true","set cp_demo 1")) {
            check(!Bridge.allowedAction(req), "unsafe command " + req);
        }
        for (String lang : new String[]{"ko","en"}) {
            UiText.select(lang,null);
            String raw = "aa_view=v1;1920;1080;324;1280;720\naa_transport=wireless\naa_version=6.1\naa_climate=on\naa_split_cc=on\naa_climate_state=active";
            StatusModel view = StatusModel.parse(raw);
            String aa = SessionReport.describe(view);
            String split = UiText.t("분할 공조 설정", "Split climate preference");
            view.setCpWidePanel(false);
            check(aa.contains(split) && !SessionReport.describe(view).contains(split), "1280 alone is not split");
            check(aa.contains("1920×1080") && aa.contains("1280×720") && aa.contains("324 DPI")
                    && aa.contains(UiText.t("미확인","unconfirmed")) && !aa.contains("CarPlay"),"AA observations");
            String cp = SessionReport.describe(StatusModel.parse("cp_transport=usb\ncp_mode_live=S0\ncp_theme=on\ncp_climate=on\ncp_pixels=1280x720"));
            check(cp.contains("USB") && cp.contains("1280×720") && cp.contains("S0") && !cp.contains("S2"),"USB CP observations");
            String stale = SessionReport.describe(StatusModel.parse("cp_transport=wireless\ncp_mode_live=S2\naa_view=v1;1234;BAD;8;6;9"));
            check(!stale.contains("1234") && stale.contains("S2"),"invalid frame omitted");
            StatusModel disabled = StatusModel.parse(raw + "\nprojection_climate=off\ncp_climate=on\ncp_theme=on\ncp_mode_live=S2\naa_seat_c=16");
            GuidancePreview preview = new GuidancePreview(disabled, null);
            check(!disabled.aaClimateRequested() && "S0".equals(disabled.cpRequestedMode())
                    && disabled.cpModeLine().contains("S2"), "stored request and live mode remain separate");
            check(disabled.on("aa_split_cc") && preview.splitClimate == GuidancePreview.OFF
                    && preview.caption(GuidanceDiagram.SPLIT).contains(UiText.t("공통 설정", "General"))
                    && preview.caption(GuidanceDiagram.SMART).contains(UiText.t("공통 설정", "General")),
                    "remember saved split request while the common switch is off");
            String[] focusStates = {"media_auto_popup=off\nnav_focus=on", "media_auto_popup=on\nnav_focus=on",
                    "media_auto_popup=on\nnav_focus=off"};
            String[] focusText = {UiText.t("팝업 꺼짐", "popups off"), UiText.t("집중 켜짐", "Focus on"),
                    UiText.t("집중 꺼짐", "Focus off")};
            for (int i = 0; i < focusStates.length; ++i)
                check(new GuidancePreview(StatusModel.parse(focusStates[i]), null)
                        .caption(GuidanceDiagram.FOCUS).contains(focusText[i]), "focus example " + i);
            for (String saved : new String[]{"off", "on"})
                check(new GuidancePreview(StatusModel.parse("projection_climate=on\naa_split_cc=" + saved), null)
                        .caption(GuidanceDiagram.SPLIT).contains(UiText.t("AA 분할 공조 ", "AA split climate ")
                        + ("on".equals(saved) ? UiText.t("켜짐", "on") : UiText.t("꺼짐", "off"))), "split example " + saved);
            String diff=SettingsBackup.changes("change aa_dpi 216 180\nchange projection_climate on off\nfile cc.split add\nfile nav.03.toml remove\n");
            check(diff.contains("216 → 180") && diff.contains(UiText.t("AA 분할","AA split"))
                  && diff.contains("on → off") && !diff.contains("projection_climate")
                  && diff.contains(UiText.t("삭제","Remove")), "backup comparison");
        }
        UiText.select("ko",null);
    }

    public static void main(String[] args) throws Exception {
        release103();
        patchCounts();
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
                projectionClimate(width, false);
                projectionClimate(width, true);
                modeControls(width);
                climateAndBuild(width);
                patchCard(width);
                probeCard(width);
                System.out.println("CarPlay and developer controls passed width=" + width);
            }
        }
    }
}
