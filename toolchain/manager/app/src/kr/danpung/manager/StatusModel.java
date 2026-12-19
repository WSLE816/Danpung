package kr.danpung.manager;

import static kr.danpung.manager.UiText.t;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Reads the key=value lines of control.sh. No Android class here, so a host test can run it. */
final class StatusModel {
    private final Map<String, String> values = new LinkedHashMap<String, String>();
    private final List<String> lines = new ArrayList<String>();

    static StatusModel parse(String text) {
        StatusModel model = new StatusModel();
        if (text == null) return model;
        for (String line : text.split("\n")) {
            line = line.trim();
            if (line.length() == 0) continue;
            int at = line.indexOf('=');
            if (at <= 0 || !isKey(line, at)) {
                model.lines.add(line);
            } else if ("out".equals(line.substring(0, at))) {
                model.lines.add(line.substring(at + 1));
            } else {
                model.values.put(line.substring(0, at), line.substring(at + 1));
            }
        }
        return model;
    }

    /** kv keys are plain tokens. A sentence that holds = stays a sentence: "설정했습니다: ar_dist_m=110". */
    private static boolean isKey(String line, int end) {
        for (int i = 0; i < end; i++) {
            char c = line.charAt(i);
            boolean token = c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '_' || c == '.' || c == '-';
            if (!token) return false;
        }
        return true;
    }

    String get(String key, String fallback) {
        String value = values.get(key);
        return value == null ? fallback : value;
    }

    boolean on(String key) {
        String value = values.get(key);
        return "1".equals(value) || "on".equals(value);
    }

    int number(String key, int fallback) {
        try {
            return Integer.parseInt(get(key, ""));
        } catch (NumberFormatException notNumeric) {
            return fallback;
        }
    }

    int cpClimateLayout() {
        int mask = CpClimateLayout.parse(get("cpcc_layout", ""));
        return mask >= 0 ? mask : CpClimateLayout.DEFAULT;
    }

    String userPreset(boolean carPlay, int slot) {
        if (slot < 1 || slot > 3) return "";
        String raw = get((carPlay ? "cpcc_preset_" : "cc_preset_") + slot, "");
        if (carPlay) return CpClimateLayout.parse(raw) >= 0 ? raw : "";
        String normalized = ClimateLayoutSpec.normalizeStoredSpec(raw);
        return normalized == null ? "" : normalized;
    }

    int cpClimateCaps() {
        return CpClimateLayout.decimal(get("cpcc_caps", ""));
    }

    /** 2-state detected equipment bitmask (0..4194303); falls back to cpcc_caps only if cpcc_detected is absent. */
    int cpClimateDetected() {
        if (!values.containsKey("cpcc_detected")) return cpClimateCaps();
        return CpClimateLayout.decimal(values.get("cpcc_detected"));
    }

    boolean jobRunning() {
        return "running".equals(get("job", "none"));
    }

    boolean jobEnded() {
        String job = get("job", "none");
        return "done".equals(job) || "lost".equals(job);
    }

    String unsavedLabel() {
        int count = number("incidents", 0);
        if (count >= 1 && count <= 10) {
            return t("오류 " + count + "건", count + (count == 1 ? " error" : " errors"));
        }
        return on("unsaved") ? t("있음", "Yes") : t("없음", "None");
    }

    /** Guard shared by both 미저장 기록 삭제 buttons (recordPage and managePage) to match control.sh do_erase(). */
    boolean canEraseUnsaved() {
        return !on("recording") && !on("session") && !jobRunning();
    }

    /** do_ui_state always prints job and build, so anything else is a refusal or a bridge failure. */
    boolean validState(int exitCode) {
        return exitCode == 0 && values.containsKey("job") && values.containsKey("build");
    }

    boolean hasDModuleStatus() {
        return values.containsKey("d_off") || values.containsKey("d_fused");
    }

    String dModuleSummary(String cleared) {
        StringBuilder summary = new StringBuilder();
        for (String entry : get("d_state", "").split(",")) {
            int at = entry.indexOf(':');
            if (at <= 0 || !isKey(entry, at)) continue;
            String label;
            switch (entry.substring(at + 1)) {
                case "ready": label = t("준비됨", "Ready"); break;
                case "absent": label = t("대기(재부팅 필요)", "Pending reboot"); break;
                case "off": label = t("꺼짐", "Off"); break;
                case "fused": label = t("자동 차단", "Blocked"); break;
                default: continue;
            }
            summary.append(entry.substring(0, at)).append("  ").append(label).append('\n');
        }
        if (values.containsKey("d_off")) summary.append(t("꺼진 모듈  ", "Disabled modules  ")).append(dModuleNames("d_off")).append('\n');
        if (values.containsKey("d_fused")) summary.append(t("충돌로 차단된 모듈  ", "Blocked after crashes  ")).append(dModuleNames("d_fused")).append('\n');
        if ("1".equals(cleared)) summary.append(t("이전 D 모듈 차단을 해제했습니다.", "Previous D module block cleared."));
        return summary.toString().trim();
    }

    private String dModuleNames(String key) {
        String modules = get(key, "");
        if ("none".equals(modules)) return t("없음", "None");
        return modules.length() == 0 ? t("확인 불가", "Unavailable") : modules.replace(",", ", ");
    }

    static final int TAB_RECORD = 0, TAB_DIAG = 4;

    static int jobOwnerTab(String kind) {
        if ("pattern".equals(kind) || "check".equals(kind) || "livepatch-repair".equals(kind)) return TAB_DIAG;
        return TAB_RECORD;
    }

    static int actionOwnerTab(String action) {
        if ("collect".equals(action) || "stop".equals(action)) return TAB_RECORD;
        if ("pattern check".equals(action)) return TAB_DIAG;
        if (action != null && action.startsWith("pattern ")) return TAB_DIAG;
        return jobOwnerTab(action);
    }

    static boolean isJobTabForKind(int shownTab, String kind) {
        return shownTab == jobOwnerTab(kind);
    }

    static boolean shouldFetchUnreadJob(int shownTab, StatusModel state, boolean jobAnswered, boolean suppressForRecentAction) {
        if (suppressForRecentAction || jobAnswered || state == null || !state.on("job_unread") || state.jobRunning()) {
            return false;
        }
        return isJobTabForKind(shownTab, state.get("job_kind", ""));
    }

    /**
     * The one root call that follows a finished one, or null. job_unread comes from control.sh, which keeps it across
     * instances of this app and across reboots, so a job the app was away for is reported once. job-read clears it, sent
     * only after the answer was shown. jobAnswered: this instance has read the finished job, as it stands before this
     * result. allowUnreadJob: false when the user is on a Settings/Climate tab or just ran a non-job action so unread
     * RECORD_TAB completion text never overwrites resultOutput.
     */
    static String followUp(String action, int exitCode, StatusModel result, boolean jobAnswered) {
        return followUp(action, exitCode, result, jobAnswered, true);
    }

    static String followUp(String action, int exitCode, StatusModel result, boolean jobAnswered, boolean allowUnreadJob) {
        if (action.startsWith("diag ") || "livepatch-status".equals(action)) return null;
        if ("ui-state".equals(action)) {
            return allowUnreadJob && !jobAnswered && result.validState(exitCode) && result.on("job_unread")
                    ? "job-status" : null;
        }
        if ("job-status".equals(action)) {
            if (exitCode != 0 || result.jobRunning()) return null;
            return result.jobEnded() ? "job-read" : "ui-state";
        }
        return "ui-state";
    }

    /** The next root call: what was queued first, and a follow-up never replaces it or is lost to it. */
    static String nextCall(List<String> queue, String followUp) {
        if (followUp != null && !queue.contains(followUp)) queue.add(followUp);
        return queue.isEmpty() ? null : queue.remove(0);
    }

    /** Seconds since the press for control.sh, which takes 0..9999. */
    static int markAge(long millis) {
        if (millis <= 0) return 0;
        return (int) Math.min(millis / 1000L, 9999L);
    }

    /** The main screen names the mode. dev_mode comes from control.sh (dev.mode of this BUILD), never from the app. */
    String modeLine() {
        return t("단풍 ", "Danpung ") + get("build", "?") + "  ·  " + (on("dev_mode") ? t("개발 모드", "Developer mode") : t("배포판", "Standard"));
    }

    boolean cpClimateThemeOn() {
        return "on".equals(get("cp_climate", "off")) && "on".equals(get("cp_theme", "off"));
    }

    /** Independent climate and theme settings used by developer diagnostics. */
    String cpModeLine() {
        return cpModeLine(true);
    }

    private String cpSelectedMode(boolean devMode) {
        String selected = cpClimateThemeOn() ? "S2" : "S0";
        if (devMode && !"S2".equals(selected)) {
            String climate = get("cp_climate", "");
            if ("on".equals(climate) && "off".equals(get("cp_theme", ""))) selected = "S1";
            else if (!"off".equals(climate)) selected = "";
        }
        return selected;
    }

    String cpModeLine(boolean devMode) {
        return t("무선 설정 모드  ", "Wireless setting  ") + cpModeName(cpSelectedMode(devMode))
                + t("\n현재 CarPlay 모드  ", "\nCurrent CarPlay mode  ") + cpModeName(get("cp_mode_live", ""));
    }

    private static String cpModeName(String mode) {
        if ("S0".equals(mode)) return t("S0 순정", "S0 Stock");
        if ("S1".equals(mode)) return t("S1 표준 외관·월페이퍼 + 공조", "S1 Standard appearance, wallpaper and climate");
        if ("S2".equals(mode)) return t("S2 Ultra 테마 + 공조", "S2 Ultra theme and climate");
        return t("확인 대기", "Pending");
    }

    // cp_probe v1. Keep wire indexes so a malformed field cannot shift the lane counters.
    private static final int[] PROBE_MAX = {
        0, 9999, 1, 2, 15, 15, 9999, 9999, 2, 1, 2, 1, 9999, 79992, 79992
    };

    private static String probeMask(int value) {
        return value < 0 ? t("미확인", "Unknown") : Integer.toString(value);
    }

    /** The UI snapshot records observations on the head unit only. Empty means absent or invalid. */
    String cpProbeSummary() {
        if (!on("dev_mode")) return "";
        String raw = get("cp_probe", "");
        if ("off".equals(raw)) return t("수동 기록이 꺼져 있습니다.", "Manual recording is off.");
        if ("waiting".equals(raw)) return t("기록 중 · CarPlay 연결 대기", "Recording · Waiting for CarPlay");
        if (raw.length() > 96) return "";
        String[] fields = raw.split(";", -1);
        if (fields.length != 16 || !"v1".equals(fields[0])) return "";
        int[] v = new int[PROBE_MAX.length];
        for (int i = 1; i < v.length; i++) {
            if (i >= 3 && i <= 5 && "-1".equals(fields[i])) {
                v[i] = -1;
            } else {
                int value = CpClimateLayout.decimal(fields[i]);
                if (value < 0 || value > PROBE_MAX[i]) return "";
                v[i] = value;
            }
        }
        int sets = v[12], good = v[13], preferred = v[14];
        if (v[1] == 0 || good + preferred > 8 * sets) return "";
        if (v[4] >= 0 && v[5] >= 0 && (v[5] & ~v[4]) != 0) return "";
        String last = fields[15];
        String lanes;
        if (sets == 0) {
            if (!"-".equals(last)) return "";
            lanes = t("차로 미수신 · 판정 보류", "No lane data yet");
        } else {
            if (last.length() < 1 || last.length() > 8) return "";
            int recentGood = 0, recentPreferred = 0;
            StringBuilder order = new StringBuilder();
            for (int i = 0; i < last.length(); i++) {
                char lane = last.charAt(i);
                if (lane == '1') recentGood++;
                else if (lane == '2') recentPreferred++;
                else if (lane != '0') return "";
                if (i != 0) order.append('·');
                order.append(lane);
            }
            if (recentGood > good || recentPreferred > preferred
                    || good + preferred - recentGood - recentPreferred > 8 * (sets - 1)) return "";
            lanes = t("원본 st=1 ", "Raw st=1 ") + (good == 0 ? t("미관측", "Unseen") : t("수신 ", "Received ") + good + t("개", " items"))
                    + t(" · st=2 누적 ", " · Total st=2 ") + preferred + t("개", " items")
                    + t("\n차로 ", "\nLane groups · ") + sets + t("묶음 · 최근 ", " · Recent ") + order
                    + (recentPreferred > 1 ? t(" (추천 ", " (recommended ") + recentPreferred + t("개)", ")") : "");
        }
        String selected = cpSelectedMode(true);
        String mode = v[3] < 0 ? t("미확인", "Unknown") : "S" + v[3];
        String size = v[6] == 0 || v[7] == 0 ? t("크기 미확인", "Size unknown") : v[6] + "×" + v[7] + " mm";
        String edge = v[8] == 1 ? t("하단", "Bottom") : v[8] == 2 ? t("왼쪽", "Left") : t("미확인", "Unknown");
        String route = v[10] == 0 ? t("경로 대기", "Waiting for route") : v[10] == 1 ? t("경로 응답", "Route received") : t("경로 종료", "Route ended");
        return t("설정 ", "Setting ") + (selected.isEmpty() ? t("미확인", "Unknown") : selected) + t(" · 연결 ", " · Link ") + v[1]
                + (v[2] == 0 ? t(" 종료", " ended") : "") + t(" · 관측 ", " · Observed ") + mode
                + (v[9] == 1 ? t(" · 첫 협상 공조 보호", " · Initial climate protection") : "")
                + t("\n제안 ", "\nOffered ") + probeMask(v[4]) + t(" / 활성 ", " / Active ") + probeMask(v[5]) + " · " + size + t(" · 독 ", " · Dock ") + edge
                + " · " + route + t(" · 회전 상태 ", " · Turn ") + (v[11] == 1 ? t("관측", "Seen") : t("미관측", "Unseen"))
                + "\n" + lanes;
    }

    /** the five CarPlay theme readiness states derived by control.sh from sys.danpung.cptheme. */
    String cpThemeStateLine() {
        String s = get("cp_theme_state", "");
        if ("off".equals(s)) return t("CarPlay 테마 상태: 꺼짐", "CarPlay theme · Off");
        if ("wait_first".equals(s)) return t("CarPlay 테마 상태: 첫 연결 대기(다음 연결부터 적용)", "CarPlay theme · Awaiting first connection");
        if ("preparing".equals(s)) return t("CarPlay 테마 상태: 준비 중", "CarPlay theme · Preparing");
        if ("ready".equals(s)) return t("CarPlay 테마 상태: 준비 완료", "CarPlay theme · Ready");
        if ("guarded".equals(s)) return t("CarPlay 테마 상태: 이번 시동 Ultra 테마 보호 중지", "CarPlay Ultra theme suspended until reboot");
        return t("CarPlay 테마 상태: ?", "CarPlay theme · Unknown");
    }

    /** The DiPO diagnostic is the last CarPlay signal, not the phone's rendered theme or AA state. */
    String cpAppearanceStateLine() {
        String live = get("cp_appearance_live", "");
        if ("unobserved".equals(live)) return t("CarPlay 주야간 신호 대기 중", "Waiting for CarPlay day/night signal");
        String[] f = live.split(";", -1);
        if (f.length != 6 || !"v1".equals(f[0])) return t("CarPlay 주야간 신호 미확인", "CarPlay day/night signal unknown");
        String car = "0".equals(f[2]) ? t("주간", "Day") : "1".equals(f[2]) ? t("야간", "Night") : t("미확인", "Unknown");
        String eff = "0".equals(f[3]) ? t("주간", "Day") : "1".equals(f[3]) ? t("야간", "Night") : t("미확인", "Unknown");
        return t("CarPlay 최근 신호 ", "Latest CarPlay signal · ") + eff + t(" · 차량 입력 ", " · Vehicle ") + car;
    }

    static boolean isAllowedAaDpi(int value) {
        return value == 240 || value == 216 || value == 200 || value == 180 || value == 160;
    }

    int aaDpi() {
        int v = number("aa_dpi", 216);
        return isAllowedAaDpi(v) ? v : 216;
    }

    String aaDpiLine() {
        String raw = get("aa_dpi", "");
        if (raw.length() == 0) return t("Android Auto 화면 밀도(DPI): ?", "AA density unknown");
        int v = number("aa_dpi", -1);
        return t("Android Auto 화면 밀도(DPI): ", "AA density · ") + (isAllowedAaDpi(v) ? Integer.toString(v) : raw);
    }

    static final class AaClimateDiag {
        final int state;
        final int fails;
        final int last;
        final int lOk;
        final int lRef;
        final int tx5;
        final int rx1;
        final int dipo;
        final int layout;
        final boolean hasExt;
        final int leftCount;
        final int rightCount;
        final boolean compactFan;
        final int specFp;

        AaClimateDiag(int state, int fails, int last, int lOk, int lRef, int tx5, int rx1, int dipo, int layout,
                      boolean hasExt, int leftCount, int rightCount, boolean compactFan, int specFp) {
            this.state = state;
            this.fails = fails;
            this.last = last;
            this.lOk = lOk;
            this.lRef = lRef;
            this.tx5 = tx5;
            this.rx1 = rx1;
            this.dipo = dipo;
            this.layout = layout;
            this.hasExt = hasExt;
            this.leftCount = leftCount;
            this.rightCount = rightCount;
            this.compactFan = compactFan;
            this.specFp = specFp;
        }

        String layoutLabel() {
            if (layout >= 1 && layout <= ClimateLayoutSpec.PRESETS.length) return t("배치 ", "Layout ") + layout;
            if (hasExt) {
                return t("사용자 배치(좌 ", "Custom (L ") + leftCount + t("/우 ", "/R ") + rightCount + (compactFan ? t(" · 풍량 컴팩트", " · Compact fan") : "") + ")";
            }
            return t("사용자 배치", "Custom layout");
        }

        boolean isLiveSession() {
            return state >= 1 && state <= 3;
        }

        boolean matchesSpec(ClimateLayoutSpec spec, int expectedLayout) {
            if (spec == null || (spec.isEmpty() && (state != 0 || !hasExt))) return false;
            if (hasExt) {
                return layout == expectedLayout
                        && leftCount == spec.left().size()
                        && rightCount == spec.right().size()
                        && compactFan == spec.isCompactFan()
                        && specFp == spec.specFingerprint();
            }
            return layout == expectedLayout;
        }

        boolean matchesSpec(ClimateLayoutSpec spec) {
            return spec != null && matchesSpec(spec, spec.matchedPreset());
        }
    }

    AaClimateDiag parseAaClimateDiag() {
        String s = get("aa_climate_state", "");
        if (!s.startsWith("v2;")) return null;
        String[] p = s.split(";", -1);
        if (p.length != 9 && p.length != 10 && p.length != 14) return null;
        try {
            int state = Integer.parseInt(p[1]);
            int fails = Integer.parseInt(p[2]);
            int last = Integer.parseInt(p[3]);
            int lOk = Integer.parseInt(p[4]);
            int lRef = Integer.parseInt(p[5]);
            int tx5 = Integer.parseInt(p[6]);
            int rx1 = Integer.parseInt(p[7]);
            int dipo = Integer.parseInt(p[8]);
            int layout;
            if (p.length >= 10) {
                layout = Integer.parseInt(p[9]);
            } else {
                String saved = savedCcLayoutSpec();
                layout = expectedLayoutId(saved, ClimateLayoutSpec.parseOrDefault(saved));
            }
            if (state < 0 || state > 4 || fails < 0 || last < 0 || last > 3
                    || layout < 0 || layout > ClimateLayoutSpec.PRESETS.length
                    || lOk < 0 || lRef < 0 || tx5 < 0 || rx1 < 0 || dipo < 0) return null;
            boolean hasExt = p.length == 14;
            int lc = 0, rc = 0, cf = 0, fp = 0;
            if (hasExt) {
                lc = Integer.parseInt(p[10]);
                rc = Integer.parseInt(p[11]);
                cf = Integer.parseInt(p[12]);
                fp = Integer.parseInt(p[13]);
                if (lc < 0 || lc > ClimateLayoutSpec.MAX_WIDGETS
                        || rc < 0 || rc > ClimateLayoutSpec.MAX_WIDGETS
                        || (cf != 0 && cf != 1)
                        || fp < 0 || fp >= 1000000) return null;
            }
            return new AaClimateDiag(state, fails, last, lOk, lRef, tx5, rx1, dipo, layout,
                    hasExt, lc, rc, cf == 1, fp);
        } catch (NumberFormatException bad) {
            return null;
        }
    }

    String savedCcLayoutSpec() {
        String normalized = ClimateLayoutSpec.normalizeStoredSpec(get("cc_layout", "1"));
        return normalized == null ? "1" : normalized;
    }

    boolean hasLiveAaClimateSession() {
        if ("1.6".equals(get("aa_version", "6.1")) || !on("aa_climate")) return false;
        AaClimateDiag d = parseAaClimateDiag();
        if (d != null) return d.isLiveSession();
        String s = get("aa_climate_state", "");
        return "declared".equals(s) || "active".equals(s);
    }

    static int expectedLayoutId(String rawSpec, ClimateLayoutSpec spec) {
        if (rawSpec != null && (rawSpec.startsWith("v2:") || rawSpec.startsWith("v3:"))) return 0;
        return spec != null ? spec.matchedPreset() : 1;
    }

    boolean liveAaClimateMatchesSaved() {
        if (!hasLiveAaClimateSession()) return false;
        AaClimateDiag d = parseAaClimateDiag();
        if (d == null) return false;
        String raw = savedCcLayoutSpec();
        ClimateLayoutSpec saved = ClimateLayoutSpec.parseOrDefault(raw);
        return d.matchesSpec(saved, expectedLayoutId(raw, saved));
    }

    /** State 1 of 3-state layout status: unsaved draft edits in the builder. Empty when not dirty. */
    String ccLayoutDraftLine(ClimateLayoutSpec draft, boolean draftDirty) {
        if (!draftDirty || draft == null) return "";
        return t("편집 중(미저장): ", "Unsaved draft · ") + draft.summaryLabel() + t("  ·  [배치 적용]을 눌러 저장하세요", "  ·  Tap Apply layout to save");
    }

    /** State 2 of 3-state layout status: persisted cc.layout on disk (applies on next AA reconnect). */
    String ccLayoutSavedLine(boolean statusValid) {
        if (!statusValid) return t("저장됨(다음 AA 재연결부터 적용): 확인 중", "Saved for next AA connection · Checking");
        ClimateLayoutSpec saved = ClimateLayoutSpec.parseOrDefault(savedCcLayoutSpec());
        AaClimateDiag diag = saved.isEmpty() ? parseAaClimateDiag() : null;
        if (liveAaClimateMatchesSaved() || (diag != null && diag.matchesSpec(saved, 0))) {
            return t("저장됨: ", "Saved · ") + saved.summaryLabel();
        }
        return t("저장됨(다음 AA 재연결부터 적용): ", "Saved for next AA connection · ") + saved.summaryLabel();
    }

    /** State 3 of 3-state layout status: layout currently declared/active in the live AA session. */
    String ccLayoutLiveLine(boolean statusValid) {
        if (!statusValid) return t("현재 AA 연결 적용됨: 확인 중", "Current AA layout · Checking");
        if ("1.6".equals(get("aa_version", "6.1"))) return t("현재 AA 연결 적용됨: 꺼짐 (버전 요청 1.6)", "Current AA · Off (1.6 requested)");
        String s = get("aa_climate_state", "");
        if (!on("aa_climate") || "off".equals(s)) return t("현재 AA 연결 적용됨: 꺼짐", "Current AA · Off");
        if ("paused".equals(s)) return t("이번 연결은 공조를 쉬고 다음 연결부터 저장한 배치를 사용합니다.", "Climate is paused for this connection. The saved layout returns on the next connection.");
        AaClimateDiag d = parseAaClimateDiag();
        if ("guarded".equals(s) || (d != null && d.state == 4)) return t("현재 AA 연결 적용됨: 이번 시동 보호 중지", "Current AA · Suspended until reboot");
        if (hasLiveAaClimateSession()) {
            String raw = savedCcLayoutSpec();
            ClimateLayoutSpec saved = ClimateLayoutSpec.parseOrDefault(raw);
            String stateTag = d != null ? (d.state == 3 ? t("활성", "Active") : d.state == 2 ? t("채널 13 열림", "Channel 13 open") : t("선언 완료", "Advertised"))
                    : ("active".equals(s) ? t("활성", "Active") : t("선언 완료", "Advertised"));
            if (d != null && d.matchesSpec(saved, expectedLayoutId(raw, saved))) {
                return t("현재 AA 연결 적용됨: ", "Current AA · ") + saved.summaryLabel() + " (" + stateTag + ")";
            }
            String liveLabel = d != null ? d.layoutLabel() : t("연결 중", "Connecting");
            return t("현재 AA 연결 적용됨: ", "Current AA · ") + liveLabel + " (" + stateTag + t(" · 저장 배치 반영은 AA 재연결 필요)", " · Reconnect to load the saved layout)");
        }
        if (savedCcLayoutSpec().startsWith("v3:")) return t("현재 AA 연결 적용됨: 공조 항목 없음", "Current AA · No controls");
        return t("현재 AA 연결 적용됨: 연결 대기 (AA 연결 시 저장 배치가 적용됩니다)", "Waiting for AA. The saved layout applies on connection.");
    }

    /** Android Auto CarControl channel states derived by control.sh from sys.danpung.aaclimate. */
    String aaClimateStateLine() {
        if ("1.6".equals(get("aa_version", "6.1"))) {
            return t("공조 채널 상태: 버전 요청 6.1 선택 시 사용 가능 (현재 1.6)", "Climate requires version 6.1 (currently 1.6)");
        }
        String s = get("aa_climate_state", "");
        if ("off".equals(s)) return t("공조 채널 상태: 꺼짐", "Climate channel · Off");
        if ("paused".equals(s)) return t("공조 요청 반복으로 이번 연결만 일시 중지했습니다. 다음 연결에서 복원됩니다.", "Repeated requests paused climate for this connection. It returns next time.");
        if ("1".equals(get("aa_pause_next", "0")) && !"guarded".equals(s))
            return t("공조 요청이 반복됐습니다. 3분 안에 다시 연결하면 한 번만 공조를 쉽니다.", "Repeated climate requests. Reconnect within 3 minutes to skip climate once.");
        boolean savedEmpty = savedCcLayoutSpec().startsWith("v3:");
        if ("waiting".equals(s)) return savedEmpty ? t("공조 채널 상태: 공조 항목 없음", "Climate channel · No controls") : t("공조 채널 상태: 연결 대기", "Climate channel · Waiting");
        if ("declared".equals(s)) return t("공조 채널 상태: 선언 완료 · 스마트폰 공조 UI 미요청", "Climate advertised · Phone has not requested the controls");
        if ("active".equals(s)) return t("공조 채널 상태: 연결됨 (채널 13 활성)", "Climate connected · Channel 13 active");
        if ("guarded".equals(s)) return t("공조 채널 상태: 이번 시동 보호 중지", "Climate suspended until reboot");
        AaClimateDiag d = parseAaClimateDiag();
        if (d != null) {
            String layoutLabel = d.layoutLabel();
            if (d.state == 4) return t("공조 채널 상태: 이번 시동 보호 중지", "Climate suspended until reboot");
            if (d.state == 1) {
                return t("공조 채널 상태: 선언 완료(", "Climate advertised (") + layoutLabel + t(") · 폰이 채널 13을 열지 않음", ") · Phone did not open channel 13");
            }
            if (d.state == 2) {
                if (d.lOk == 0 && d.lRef == 0) return t("공조 채널 상태: 채널 13 열림(", "Channel 13 open (") + layoutLabel + t(") · 구독 요청 대기", ") · Waiting for subscriptions");
                return t("공조 채널 상태: 채널 13 열림(", "Channel 13 open (") + layoutLabel + t(") · 구독 ", ") · Subscriptions ") + d.lOk + t("수락/", " accepted / ") + d.lRef + t("거절", " rejected");
            }
            if (d.state == 3) {
                String car = d.dipo == 1 ? t("차량연동 정상", "Vehicle connected") : d.dipo == 0 ? t("차량연동 대기", "Waiting for vehicle") : t("차량연동 실패 코드 ", "Vehicle error ") + d.dipo;
                return t("공조 채널 상태: 활성(", "Climate active (") + layoutLabel + t(" · 구독 ", " · Subscriptions ") + d.lOk + t("수락/", " accepted / ") + d.lRef + t("거절 · 송신 ", " rejected · Sent ") + d.tx5 + t(" · 조작수신 ", " · Commands ") + d.rx1 + " · " + car + ")";
            }
            if (savedEmpty) return t("공조 채널 상태: 공조 항목 없음", "Climate channel · No controls");
            if (d.last == 1) return t("공조 채널 상태: 연결 대기 (직전 연결: 선언 완료 · ", "Waiting (last connection advertised · ") + layoutLabel + t(" · 폰 채널 13 미개방)", " · Channel 13 unopened)");
            if (d.last == 2) {
                String sub = (d.lOk == 0 && d.lRef == 0) ? t("구독 미요청", "No subscriptions") : t("구독 ", "Subscriptions ") + d.lOk + t("수락/", " accepted / ") + d.lRef + t("거절", " rejected");
                return t("공조 채널 상태: 연결 대기 (직전 연결: 채널 13 열림 · ", "Waiting (last connection opened channel 13 · ") + layoutLabel + " · " + sub + ")";
            }
            if (d.last == 3) {
                return t("공조 채널 상태: 연결 대기 (직전 연결: 활성 · ", "Waiting (last connection active · ") + layoutLabel + t(" · 구독 ", " · Subscriptions ") + d.lOk + t("수락/", " accepted / ") + d.lRef + t("거절 · 송신 ", " rejected · Sent ") + d.tx5 + t(" · 조작수신 ", " · Commands ") + d.rx1 + ")";
            }
            return t("공조 채널 상태: 연결 대기", "Climate channel · Waiting");
        }
        return savedEmpty && on("aa_climate") ? t("공조 채널 상태: 공조 항목 없음", "Climate channel · No controls") : t("공조 채널 상태: ?", "Climate channel unknown");
    }

    /** wireless Android Auto audio buffer setting label (numeric frame counts stay hidden). */
    String aaBufferLine() {
        String s = get("aa_buffer", "");
        if ("normal".equals(s)) return t("오디오 버퍼: 기본", "Audio buffer · Default");
        if ("large".equals(s)) return t("오디오 버퍼: 크게", "Audio buffer · Large");
        return t("오디오 버퍼: ?", "Audio buffer unknown");
    }

    String cpClimateStateLine() {
        String s = get("cp_climate_state", "");
        if ("off".equals(s)) return t("CarPlay 공조 상태: 꺼짐", "CarPlay climate · Off");
        if ("not_ready".equals(s)) return t("CarPlay 공조 상태: 준비 대기 (다음 연결부터 적용)", "CarPlay climate · Reconnect to apply");
        if ("idle".equals(s)) return t("CarPlay 공조 상태: 대기 중 (연결 이력 없음)", "CarPlay climate · No previous connection");
        if ("no_offer".equals(s)) return t("CarPlay 공조 상태: 연결됨 · iPhone이 공조 프로토콜을 제안하지 않음 (iOS 26 이상 필요)", "Connected. iPhone did not offer climate. Requires iOS 26 or later.");
        if ("setup_only".equals(s)) return t("CarPlay 공조 상태: SETUP 활성 · 데이터 스트림 대기", "CarPlay climate · SETUP active, waiting for data");
        if ("active".equals(s)) return t("CarPlay 공조 상태: 활성 (스트림 연결됨)", "CarPlay climate · Stream connected");
        if ("guarded".equals(s)) return t("CarPlay 공조 상태: 이번 시동 보호 중지", "CarPlay climate suspended until reboot");
        return t("CarPlay 공조 상태: ?", "CarPlay climate unknown");
    }

    /** The last scenario control.sh holds, 0 for none. It stays after a reboot; this app stores nothing. */
    int scenario() {
        return number("scenario", 0);
    }

    int scenarioStep() {
        return number("scenario_step", 0);
    }

    /** Started and neither 성공 nor 실패 yet. */
    boolean scenarioActive() {
        int result = number("scenario_result", 0);
        return scenario() > 0 && (result == 0 || result == 3);
    }

    /** The scenario to show while none runs: the one the owner chose, else after a 성공 or 실패 the next one, else the last, else the first.
     *  So 시작, 성공, 시작, 실패 alone walk the list; a retry is the number picked again. */
    int scenarioShown(int chosen) {
        if (scenarioActive()) return scenario();
        if (chosen > 0) return chosen;
        int result = number("scenario_result", 0);
        if (scenario() > 0 && (result == 1 || result == 2)) return Math.min(scenario() + 1, Scenarios.count());
        return Math.max(scenario(), 1);
    }

    /** The call of 다음 for a scenario in progress, or null at its last step. */
    String scenarioNext() {
        int step = scenarioStep();
        return step < Scenarios.steps(scenario()) ? "scenario " + scenario() + " " + (step + 1) + " 3" : null;
    }

    /** The USB save the sheet puts before the number shown, while it is still ahead: nothing runs and the last run was an earlier number.
     *  0 for none. The app cannot see whether the save was made, so this only asks. */
    int saveDue(int shown) {
        return !scenarioActive() && scenario() < shown ? Scenarios.saveBefore(shown) : 0;
    }

    /** The large line of the 시나리오 tab. */
    String scenarioLine(int shown) {
        String head = shown + ". " + Scenarios.title(shown);
        if (scenarioActive()) return t("진행 중: ", "Running · ") + head + t("  ·  단계 ", "  ·  Step ") + scenarioStep() + "/" + Scenarios.steps(shown);
        if (shown == scenario() && number("scenario_result", 0) == 1) return t("성공: ", "Passed · ") + head;
        if (shown == scenario() && number("scenario_result", 0) == 2) return t("실패: ", "Failed · ") + head;
        String next = saveDue(shown) > 0 ? t("USB 저장 ", "USB save ") + saveDue(shown) + t(" 뒤 시작: ", " then start · ") : t("다음 시작: ", "Start next · ");
        if (scenario() > 0 && number("scenario_result", 0) == 1) return next + head + "  ·  " + scenario() + t("번 성공", " passed");
        if (scenario() > 0 && number("scenario_result", 0) == 2) return next + head + "  ·  " + scenario() + t("번 실패", " failed");
        return next + head;
    }

    /** The step line under it: where a run stands, the steps ahead while none runs. */
    String scenarioDetail(int shown) {
        if (scenarioActive()) return Scenarios.step(shown, scenarioStep());
        StringBuilder out = new StringBuilder();
        for (int i = 1; i <= Scenarios.steps(shown); i++) {
            if (i > 1) out.append(" > ");
            out.append(Scenarios.step(shown, i));
        }
        return out.toString();
    }

    /** ui-state의 lp_safe 또는 livepatch-status의 safe에서 안전 모드 상태를 읽는다. */
    boolean livepatchSafe() {
        return "1".equals(get("lp_safe", get("safe", "0")));
    }

    enum PatchState { UNKNOWN, SAFE, HEALTHY, COMPATIBLE, FAULT }

    private int patchCount(String name) {
        return number("lp_" + name, number(name, 0));
    }

    PatchState patchState() {
        String wrapper = get("lp_wrapper", get("wrapper", "unknown"));
        if (!"0".equals(wrapper) && !"1".equals(wrapper)) return PatchState.UNKNOWN;
        if (livepatchSafe()) return PatchState.SAFE;
        int mounts = patchCount("mounted_total"), farms = patchCount("farmed_total");
        if ("1".equals(wrapper) && patchCount("unmounted") == 0 && mounts + farms > 0
                && patchCount("mounted_ok") == mounts && patchCount("farmed_ok") == farms) {
            return "compat".equals(get("compat_tier", "")) ? PatchState.COMPATIBLE : PatchState.HEALTHY;
        }
        return PatchState.FAULT;
    }

    String livepatchSummary() {
        PatchState state = patchState();
        if (state == PatchState.UNKNOWN) return t("LivePatch 상태: 확인 불가", "LivePatch status unavailable");
        if (state == PatchState.SAFE) return t("LivePatch 상태: 안전 모드 (순정 부팅 중 · 단풍 패치 비활성)", "Safe mode · Stock boot, Danpung patches off");
        String counts = t("마운트 ", "Mounts ") + patchCount("mounted_ok") + "/" + patchCount("mounted_total")
                + t(" · 팜 ", " · Farm ") + patchCount("farmed_ok") + "/" + patchCount("farmed_total");
        String compat = "compat".equals(get("compat_tier", "")) ? t(" · 미명시 한국 차량 호환 적용", " · Compatibility for unlisted Korean model") : "";
        if (state == PatchState.FAULT) {
            return t("LivePatch 상태: 점검 필요 (래퍼 ", "LivePatch needs attention (wrapper ") + get("lp_wrapper", get("wrapper", "?")) + " · " + counts
                    + t(" · 미적용 ", " · Missing ") + patchCount("unmounted") + compat + ")";
        }
        return t("LivePatch 상태: 정상 (", "LivePatch OK (") + counts + compat + ")";
    }

    String livepatchNavNote() {
        PatchState state = patchState();
        if (state == PatchState.UNKNOWN) return t("차선 · 연결 · 상태 · 무결성", "Lanes · Link · Status · Integrity");
        if (state == PatchState.SAFE) return t("안전 모드 (순정)", "Safe mode (stock)");
        if (state == PatchState.FAULT) return t("점검 필요 (미적용 ", "Check (missing ") + patchCount("unmounted") + ")";
        String label = state == PatchState.COMPATIBLE ? t("호환 적용 (", "Compatible (") : t("정상 (", "OK (");
        return label + (patchCount("mounted_ok") + patchCount("farmed_ok")) + "/"
                + (patchCount("mounted_total") + patchCount("farmed_total")) + ")";
    }

    String mountMetric() {
        PatchState s = patchState();
        if (s == PatchState.UNKNOWN) return t("확인 중", "Checking");
        if (s == PatchState.SAFE) return t("안전 모드", "Safe mode");
        return patchCount("mounted_ok") + " / " + patchCount("mounted_total");
    }

    String farmMetric() {
        PatchState s = patchState();
        if (s == PatchState.UNKNOWN) return t("확인 중", "Checking");
        if (s == PatchState.SAFE) return t("비활성", "Inactive");
        return patchCount("farmed_ok") + " / " + patchCount("farmed_total");
    }

    /** One large line on the 기록 tab. */
    String recordingLine() {
        if (jobRunning()) {
            String kind = get("job_kind", "");
            if ("check".equals(kind)) return t("변속 값 읽는 중 (표시 없음)", "Reading gear without display");
            if ("livepatch-repair".equals(kind)) return t("LivePatch 패치 다시 빌드 중", "Rebuilding patches");
            if ("stop".equals(kind)) return t("기록 종료 중", "Stopping recording");
            return "pattern".equals(kind) ? t("패턴 시험 중", "Testing cluster") : t("USB에 저장 중, USB를 빼지 마세요", "Saving to USB. Keep the drive connected.");
        }
        if (on("recording")) return on("session") ? t("기록 중", "Recording") : t("상시 기록 중", "Auto recording");
        if (on("paused")) return t("상시 기록 쉬는 중 (다음 부팅까지)", "Auto recording paused until reboot");
        if ("low_space".equals(get("alert", ""))) return t("저장 공간 부족으로 멈춤", "Stopped · Low storage");
        if ("restart_limit".equals(get("alert", ""))) return t("기록기가 반복 종료되어 멈춤", "Stopped · Repeated recorder exits");
        return on("unsaved") ? t("멈춤, 저장하지 않은 기록 있음", "Stopped · Unsaved logs") : t("기록 중 아님", "Idle");
    }

    /** What a detached job says when it starts. A check sends nothing to the cluster, so it never says a test began. */
    static String startText(String action) {
        if ("collect".equals(action)) return t("저장을 시작했습니다. 끝날 때까지 USB를 빼지 마세요.", "Saving. Keep the USB drive connected until complete.");
        if ("stop".equals(action)) return t("기록을 종료하는 중...", "Stopping recording…");
        if ("livepatch-repair".equals(action)) return t("패치 다시 빌드를 시작했습니다. 완료될 때까지 기다려 주세요.", "Rebuilding patches. Please wait.");
        return "pattern check".equals(action) ? t("변속 값을 읽는 중입니다 (표시 없음).", "Reading gear without changing the display.") : t("패턴 시험을 시작했습니다.", "Cluster test started.");
    }

    /** L3: messages with any lane field, out of all guidance messages. */
    String laneMetric() {
        String value = get("lane_summary", "none");
        int slash = value.indexOf('/');
        if (slash <= 0) return t("없음", "None");
        return value + t(" 메시지", " messages");
    }

    /** Clamps an AR distance value inside 50..1000 m. */
    static int clampMeter(int value) {
        if (value < 50) return 50;
        return value > 1000 ? 1000 : value;
    }

    /** Clamps an AR speed value inside 0..200 km/h. */
    static int clampKmh(int value) {
        if (value < 0) return 0;
        return value > 200 ? 200 : value;
    }

    /** Clamps outdoor ambient temperature threshold for AA smart seat inside 0..35 C. */
    static int clampSeatC(int value) {
        if (value < 0) return 0;
        return value > 35 ? 35 : value;
    }

    /** The next distance for a -10/+10 button, kept inside 50..1000. */
    static int step(int current, int delta) {
        return clampMeter(current + delta);
    }

    /** The next speed for a -5/+5 button, kept inside 0..200. */
    static int stepKmh(int current, int delta) {
        return clampKmh(current + delta);
    }

    /** outdoor ambient temperature threshold for AA seat heat/ventilation switch, clamped 0..35 C. */
    static int stepSeatC(int current, int delta) {
        return clampSeatC(current + delta);
    }

    /** the AR switch distance as the app shows it: the fixed value, or the speed band and what applies now. */
    String arLine() {
        return arDraftLine(number("ar_dist_m", 350), number("ar_low_kmh", 30), number("ar_low_m", 300),
                number("ar_high_kmh", 80), number("ar_high_m", 1000), false);
    }

    /** AR switch distance summary reflecting either live saved values or in-progress batch draft edits. */
    String arDraftLine(int fixed, int lowKmh, int lowM, int highKmh, int highM, boolean dirty) {
        if (!on("ar_speed")) {
            return t("근접 안내 전환 거리: 고정 ", "Close-up at ") + fixed + t(" m (속도 연동 꺼짐)", " m (fixed)") + (dirty ? t(" · 미적용", " · Pending") : "");
        }
        String band = t("속도 연동: ", "By speed · ") + lowKmh + t(" km/h 이하 ", " km/h or less → ") + lowM + " m, " + highKmh + t(" km/h 이상 ", " km/h or more → ") + highM + " m"
                + (dirty ? t(" · 미적용", " · Pending") : "");
        if (lowKmh >= highKmh) return band + t("\n저속 속도가 고속 속도보다 작아야 합니다. 지금은 고정 ", "\nLow speed must be below high speed. Using a fixed ") + fixed + " m";
        if (dirty) return band + t("\n[적용]을 누르면 변경된 값이 2초 내에 반영됩니다.", "\nTap Apply for changes to take effect within 2 seconds.");
        String source = "cp".equals(get("ar_src", "-")) ? "CarPlay" : "Android Auto";
        int mode = number("ar_mode", -1), window = number("ar_win", -1);
        if (mode == 1 && window > 0) return band + t("\n지금 ", "\nCurrent distance ") + window + " m (" + number("ar_kmh", -1) + " km/h, " + source + ")";
        // A stale sample keeps the last speed's window (before any reading the low-speed distance), never the fixed one.
        if (mode == 2 && window > 0) return band + t("\n지금 ", "\nCurrent distance ") + window + t(" m (속도를 읽지 못함, 마지막 속도 기준, ", " m (using last known speed, ") + source + ")";
        return band + t("\n지금 속도: 안내 중에만 읽습니다. 속도를 읽기 전에는 ", "\nSpeed is read during guidance. Until then, using ") + lowM + " m";
    }

    /** Lines of diag or a finished job, as text. */
    String text() {
        StringBuilder out = new StringBuilder();
        for (Map.Entry<String, String> entry : values.entrySet()) {
            out.append(entry.getKey()).append(" = ").append(entry.getValue()).append('\n');
        }
        for (String line : lines) out.append(ControlMessages.display(line)).append('\n');
        return out.toString();
    }

    /** What a plain action said. Nothing said and exit 0 is the empty string: the last message stays. */
    String actionText(int exitCode) {
        return exitCode == 0 ? outputText() : t("실패\n", "Failed\n") + outputText();
    }

    /** For a failed ui-state: its own words, because that is all that is known. */
    String failureText() {
        String said = outputText();
        return said.length() > 0 ? said : t("응답이 없습니다.\n", "No response.\n");
    }

    /** job-status. Empty while a job has printed nothing yet, so the start text is not blanked. */
    String jobText() {
        String said = outputText();
        if ("lost".equals(get("job", ""))) return said + t("작업이 중간에 끊겨 결과를 확인할 수 없습니다.\n", "Interrupted. Result unavailable.\n");
        if (said.length() == 0 && "done".equals(get("job", "")) && !"0".equals(get("rc", "0"))) return t("작업이 실패했습니다.\n", "Task failed.\n");
        return said;
    }

    String outputText() {
        StringBuilder out = new StringBuilder();
        for (String line : lines) out.append(ControlMessages.display(line)).append('\n');
        return out.toString();
    }
}
