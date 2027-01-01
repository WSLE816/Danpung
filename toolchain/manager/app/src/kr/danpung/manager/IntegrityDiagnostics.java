// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.manager;

import static kr.danpung.manager.UiText.t;

import android.graphics.Typeface;
import android.widget.LinearLayout;
import android.widget.TextView;

/** One user-initiated inspection. Reported targets and compared files use different denominators. */
final class IntegrityDiagnostics extends DiagnosticReport {
    private final StatusModel result;
    private final String raw;
    private final int[] original, added, output;
    private final int live, total, gap;
    private final String state, packageState, summary;
    private final int items, same, different, unknown;
    private final boolean detail;

    private static int[] pair(String s) {
        int i = s.indexOf('/');
        if (i <= 0 || i > 4 || s.length() > 9) return null;
        int ok = StatusModel.countValue(s.substring(0, i));
        int total = StatusModel.countValue(s.substring(i + 1));
        return ok >= 0 && ok <= total ? new int[]{ok, total} : null;
    }

    private int number(String key) {
        return StatusModel.countValue(result.get(key, ""));
    }

    IntegrityDiagnostics(StatusModel result, String raw) {
        this.result = result;
        this.raw = raw;
        original = pair(result.get("mounted", ""));
        added = pair(result.get("farmed", ""));
        output = pair(result.get("out_verified", ""));
        live = original == null || added == null ? -1 : original[0] + added[0];
        total = live < 0 ? -1 : original[1] + added[1];
        gap = number("unmounted");
        state = result.get("status", "");
        packageState = result.get("pkg_status", "");
        summary = " " + result.get("integrity", "") + " ";
        items = number("integrity_items");
        same = number("integrity_equal");
        different = number("integrity_different");
        unknown = number("integrity_unknown");
        detail = "v1".equals(result.get("integrity_detail", ""))
                && "collector".equals(result.get("integrity_scope", ""))
                && items > 0 && items <= 32 && same >= 0 && different >= 0 && unknown >= 0
                && same + different + unknown == items;
    }

    private boolean field(String key, String value) {
        String marker = " " + key + "=";
        int at = summary.indexOf(marker);
        return at >= 0 && !value.isEmpty() && value.indexOf(' ') < 0
                && summary.startsWith(value + " ", at + marker.length())
                && summary.indexOf(marker, at + 1) < 0;
    }

    boolean readable() {
        if (result.duplicateKeys() || total < 0 || gap != total - live || output == null || output[1] != total) return false;
        if (total == 0 && !"unavailable".equals(state) && !"safe_mode".equals(state)) return false;
        if (!field("pkg_status", packageState) || !field("wrapper", result.get("wrapper", ""))
                || !field("safe", result.get("safe", ""))) return false;
        if (!field("live", live + "/" + total) || !field("status", state)
                || !field("mounted", result.get("mounted", "")) || !field("farmed", result.get("farmed", ""))
                || !field("out", result.get("out_verified", "")) || !field("unmounted", "" + gap)) return false;
        if (!result.get("stock_kept", "").isEmpty() || summary.contains(" stock_kept=")) {
            if (!"CarPlayUtils".equals(result.get("stock_kept", "")) || !field("stock_kept", "CarPlayUtils"))
                return false;
        }
        if ("ok".equals(state)) {
            return gap == 0 && output[0] == total && "1".equals(result.get("wrapper", ""))
                    && "0".equals(result.get("safe", "")) && "ok".equals(packageState)
                    && result.get("integrity_detail", "").isEmpty();
        }
        return "mismatch".equals(state) || "unavailable".equals(state) || "safe_mode".equals(state);
    }

    private String comparison() {
        if (!detail) return "";
        String lead;
        if (different > 0) {
            lead = t("현재 파일과 생성 파일이 다릅니다.", "Visible files differ from the built files.");
        } else if (unknown > 0 || !"0".equals(result.get("integrity_truncated", ""))) {
            lead = t("일부 파일은 비교를 마치지 못했습니다.", "Some files could not be compared.");
        } else {
            lead = t("비교한 파일 내용은 일치합니다.", "The compared files match.");
        }
        return lead + "\n" + t("파일 단위  ·  일치 ", "Files  ·  Match ") + same
                + t("  ·  다름 ", "  ·  Differ ") + different + t("  ·  미확인 ", "  ·  Unknown ") + unknown;
    }

    static String describe(StatusModel result, String raw) {
        String caption = new IntegrityDiagnostics(result, raw).comparison();
        return caption.isEmpty() ? raw : t("적용 확인 필요", "Check installation") + "\n" + caption
                + "\n" + scope() + "\n\n" + raw;
    }

    private static String scope() {
        return t("진단에서 읽은 파일만 비교합니다. 실행 중인 앱의 적용 여부는 별도입니다.",
                "This checks files visible to Diagnostics. Running apps may use a different version.");
    }

    // Only explain an isolated unlisted audio input. A mounted file and
    // a matching chain do not amount to an independently verified output.
    private boolean audioReferenceMissing() {
        if (!detail || !readable() || total <= 0 || gap != 0 || output[0] != total - 1
                || !"unavailable".equals(state) || !"ok".equals(packageState)
                || !"1".equals(result.get("wrapper", "")) || !"0".equals(result.get("safe", ""))
                || items != 1 || unknown != 1 || !"0".equals(result.get("integrity_truncated", ""))
                || !"unlisted".equals(result.get("stock_cp_audio", ""))
                || !"livepatch_table_v1".equals(result.get("stock_inputs", ""))
                || !field("sys_bad", "0") || !field("shared", "0") || !field("chain_only", "1")
                || !field("out_chain", total + "/" + total)) return false;
        String item = result.get("integrity_item_1", "");
        return "CarPlayAudio,farmed,chain,unknown".equals(item)
                || "CarPlayAudio,mounted,chain,unknown".equals(item);
    }

    private String heading() {
        if ("safe_mode".equals(state)) return t("안전 모드  ·  패치 꺼짐", "Safe mode  ·  Patches off");
        if (total == 0) return t("단풍 적용 대상 목록 미확인", "Danpung target list unavailable");
        if ("unavailable".equals(state)) return "pending".equals(packageState)
                ? t("재시작 대기 중", "Restart pending") : t("검사 미완료", "Check incomplete");
        String title = "ok".equals(state) ? t("검사 통과", "Checks passed") : t("점검 필요", "Check needed");
        return title + t("  ·  적용 확인 ", "  ·  Applied ") + live + "/" + total
                + (gap > 0 ? t("  ·  미확인 ", "  ·  Unconfirmed ") + gap : "");
    }

    private static String component(String key) {
        switch (key) {
            case "GPM": return "Android Auto";
            case "DiPO": return "CarPlay";
            case "Navi": return t("순정 내비", "Factory navigation");
            case "PhoneProjection": return t("폰 프로젝션", "Phone projection");
            case "BtSettings": return t("블루투스 설정", "Bluetooth settings");
            case "FeatureXml": return t("차량 설정", "Vehicle settings");
            case "Wifi": case "Hotspot": case "WifiAa": case "WifiCp":
                return t("통신 권한", "Wireless permissions") + " (" + key + ")";
            case "AaReceiver": return t("AA 수신기", "AA receiver");
            case "Iap2Session": return t("iAP2 세션", "iAP2 session");
            case "Bluetooth": case "iAP2":
            case "CarPlayCore": case "CarPlayAudio": case "CarPlayUtils":
            case "DCarPlay": case "DLanes": case "DAA": case "DWireless": return key;
            default: return t("기타 파일", "Other file");
        }
    }

    private String files() {
        StringBuilder lines = new StringBuilder();
        int equal = 0, diff = 0;
        for (int i = 1; i <= items; i++) {
            String[] f = result.get("integrity_item_" + i, "").split(",", -1);
            if (f.length != 4) return "";
            boolean match = "same".equals(f[3]) || "equal".equals(f[3]);
            boolean differs = "different".equals(f[3]);
            if ((match || differs) && !"verified".equals(f[2])) return "";
            if (match) equal++;
            if (differs) diff++;
            String report = "mounted".equals(f[1]) || "farmed".equals(f[1]) ? t("적용 보고", "Reported applied")
                    : "unmounted".equals(f[1]) ? t("적용 미확인", "Unconfirmed") : t("보고 없음", "No report");
            String file = match ? t("내용 일치", "Match") : differs ? t("내용 다름", "Different")
                    : "chain".equals(f[2]) ? t("단풍 단독 검증 불가", "Danpung not verified separately")
                    : "unavailable".equals(f[2]) ? t("생성 검증 자료 부족", "Missing output record")
                    : "failed".equals(f[2]) ? t("생성 파일 오류", "Built file failed")
                    : "unreadable".equals(f[3]) ? t("읽기 실패", "Unreadable") : t("비교 미확인", "Not compared");
            if (i > 1) lines.append('\n');
            lines.append(i).append(".  ").append(component(f[0])).append("  ·  ").append(report).append("  ·  ").append(file);
        }
        return equal == same && diff == different ? lines.toString() : "";
    }

    // No inference about the car or the entire firmware. Labels come
    // from the stock input column of the locally recorded patch table.
    private static boolean reference(String id) {
        return id.matches("(?:(?:NEEV|AX1|NX4|CEEV)\\.V039|(?:NEEV|AX1|NX4|CEEV|CVEV)\\.V040)");
    }

    private String stock(String key) {
        String value = result.get(key, "");
        if ("unlisted".equals(value)) return t("일치 자료 없음", "No exact match");
        if ("missing".equals(value)) return t("기록 없음", "No record");
        if ("ambiguous".equals(value)) return t("기록 중복", "Multiple records");
        if (value.length() == 0 || value.length() > 128) return t("확인 불가", "Unavailable");
        StringBuilder text = new StringBuilder();
        for (String entry : value.split(",", -1)) {
            if (!reference(entry)) return t("확인 불가", "Unavailable");
            if (text.length() > 0) text.append(", ");
            text.append(entry.replace('.', ' '));
        }
        return text.toString();
    }

    // Ordered like references.rs. The app verifies the declared verdict against
    // the label group so a truncated row cannot silently become a match.
    private static final String[] STOCK_KEYS = {"aa_receiver", "gpm", "phone_projection", "iap2", "dipo",
            "navi", "bluetooth", "bt_settings", "iap2_session", "cp_core", "cp_audio", "cp_utils", "feature"};
    private static final String[] STOCK_NAMES = {"AaReceiver", "GPM", "PhoneProjection", "iAP2", "DiPO",
            "Navi", "Bluetooth", "BtSettings", "Iap2Session", "CarPlayCore", "CarPlayAudio", "CarPlayUtils", "FeatureXml"};

    private String selection(boolean exactInput, boolean otherInput) {
        String[] fields = result.get("stock_selector", "").split(",", -1);
        String missing = t("선택 기록 없음", "No selection recorded");
        if (fields.length != 2) return missing;
        String kind;
        switch (fields[0]) {
            case "39": kind = t("V039 기본형", "Standard V039"); break;
            case "139": kind = t("CEEV V039형", "CEEV V039"); break;
            case "40": kind = t("NEEV V040형", "NEEV V040"); break;
            case "140": kind = t("AX1·NX4·CEEV V040형", "AX1/NX4/CEEV V040"); break;
            case "240": kind = t("EV6 V040 혼합형", "EV6 V040 mixed"); break;
            case "255":
                if (!"5".equals(fields[1])) return missing;
                kind = t("순정 동작 대조", "Matched by behavior"); break;
            default: return missing;
        }
        String reason;
        switch (fields[1]) {
            case "0": reason = t("근거 미확인", "Could not verify"); break;
            case "1": reason = t("11개 선언 일치", "11 declarations matched"); break;
            case "2": reason = t("여러 형식 일치", "Multiple matches"); break;
            case "3":
                if (!"39".equals(fields[0])) return missing;
                reason = t("정보 부족으로 기본값 사용", "Incomplete data, used default"); break;
            case "4": reason = t("상태 조회 함수 자동 연결", "Status readers mapped by field"); break;
            case "5":
                if (!"255".equals(fields[0])) return missing;
                reason = t("11개 역할 자동 연결", "11 roles matched"); break;
            default: return missing;
        }
        String readers = result.get("stock_readers", "");
        String grade = t("미확인", "Unknown");
        if ("ok".equals(state) && ("1".equals(fields[1]) || "4".equals(fields[1]) || "5".equals(fields[1]))) {
            if ("verified".equals(readers) && "1".equals(fields[1]) && exactInput)
                grade = t("검증  ·  순정 파일과 역할 일치", "Verified  ·  Original file and roles match");
            if ("compatible".equals(readers) && otherInput)
                grade = t("호환  ·  확인된 필드로 연결", "Compatible  ·  Matched by field");
        }
        return kind + "  ·  " + reason + t("\n기기 연결  ·  ", "\nDevice connection  ·  ") + grade;
    }

    private String stockRows() {
        String current = result.get("stock_baseline", "");
        boolean known = reference(current);
        String status = result.get("stock_comparison", "");
        boolean legacy = status.isEmpty() && current.isEmpty();
        boolean valid = known && status.matches("[MDU]{13}");
        int same = 0, diff = 0;
        boolean exactInput = false, otherInput = false;
        StringBuilder lines = new StringBuilder();
        for (int i = 0; i < (legacy ? 4 : STOCK_KEYS.length); i++) {
            String key = "stock_" + STOCK_KEYS[i], group = result.get(key, "");
            String name = i == 1 ? t("AA 앱", "AA app") : i == 3 ? t("iAP2 앱", "iAP2 app") : component(STOCK_NAMES[i]);
            String label = stock(key);
            lines.append('\n');
            if (!legacy) {
                boolean listed = !group.isEmpty() && group.length() <= 128;
                if (listed) for (String entry : group.split(",", -1)) if (!reference(entry)) listed = false;
                boolean has = listed && ("," + group + ",").contains("," + current + ",");
                if ("phone_projection".equals(STOCK_KEYS[i])) {
                    exactInput = valid && status.charAt(i) == 'M' && has;
                    otherInput = (listed || "unlisted".equals(group)) && !has
                            && ((valid && status.charAt(i) == 'D') ||
                                ("unknown".equals(current) && "UUUUUUUUUUUUU".equals(status)));
                }
                if (valid && status.charAt(i) == 'M' && has) {
                    same++;
                    lines.append(t("일치", "Match"));
                } else if (valid && status.charAt(i) == 'D' && !has && (listed || "unlisted".equals(group))) {
                    diff++;
                    lines.append(t("다름", "Different"));
                } else lines.append(t("미확인", "Unknown"));
                lines.append("   ");
            }
            lines.append(name).append("  ·  ").append(label);
        }
        String scope = t("설치 때 기록한 순정 입력을 대조합니다. 같은 파일을 여러 차종에서 쓸 수 있습니다.",
                "Compares factory inputs recorded during installation. Several models may share a file.");
        if (retained()) scope += t("\nCarPlayUtils는 현재 순정 파일을 직접 대조했습니다.",
                "\nCarPlayUtils was checked against the visible stock file.");
        if (legacy) return scope + "\n" + lines;
        String heading = valid
                ? current.replace('.', ' ') + t(" 기준   일치 ", "   Match ") + same
                  + t("  ·  다름 ", "  ·  Different ") + diff
                  + t("  ·  미확인 ", "  ·  Unknown ") + (STOCK_KEYS.length - same - diff)
                : t("차량 기준 미확인  ·  같은 파일이 등록된 차종만 표시합니다.",
                    "No vehicle baseline. Only known file matches are shown.");
        return heading + t("\n무선 연결 앱의 최근 선택  ·  ", "\nLatest connection app selection  ·  ")
                + selection(exactInput, otherInput) + "\n" + scope + "\n" + lines;
    }

    private boolean retained() {
        return "CarPlayUtils".equals(result.get("stock_kept", "")) && field("stock_kept", "CarPlayUtils");
    }

    private static void countTile(MainActivity app, LinearLayout row, String label, int[] pair, int base) {
        int color = pair[0] == pair[1] ? base : DanpungColors.AMBER;
        TextView[] value = new TextView[1];
        app.accentMetricTile(row, label, color, value);
        value[0].setText(pair[0] + " / " + pair[1]);
        value[0].setTextColor(color);
    }

    @Override void render(MainActivity app, LinearLayout box, boolean compact) {
        box.removeAllViews();
        boolean ok = "ok".equals(state);
        TextView title = app.text(heading(), 14);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(ok ? DanpungColors.EMERALD : DanpungColors.AMBER);
        title.setPadding(app.dp(2), app.dp(4), 0, app.dp(4));
        box.addView(title);
        if (total == 0 && !"safe_mode".equals(state)) {
            app.note(box, t("적용 수를 계산할 수 없습니다. USB로 로그를 저장해 주세요.",
                    "Applied counts are unavailable. Save a log to USB for diagnosis."));
        } else if (!"safe_mode".equals(state)) {
            LinearLayout row = new LinearLayout(app);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setBaselineAligned(false);
            int base = ok ? DanpungColors.EMERALD : DanpungColors.SKY;
            countTile(app, row, t("기존 파일", "Existing files"), original, base);
            countTile(app, row, t("추가 파일", "Added files"), added, base);
            countTile(app, row, t("생성 검증", "Output checks"), output, base);
            box.addView(row, new LinearLayout.LayoutParams(-1, -2));
            if (audioReferenceMissing())
                app.note(box, t("CarPlayAudio 적용은 보고됐지만 이 차량의 순정 파일과 대조할 기준이 없습니다. 순정 파일 추출 USB로 자료를 보관하세요.",
                        "CarPlayAudio is reported active. The stock audio reference is missing. Save a stock extraction to USB."));
            if (retained())
                app.note(box, t("CarPlayUtils 순정 유지 · 원본 지문이 일치해 별도 패치 수에서 제외했습니다.",
                        "CarPlayUtils kept stock · The original matches and needs no separate patch."));
            if ("pending".equals(packageState)) {
                app.note(box, t("NEMESIS가 재시작을 기다립니다. 다음 시동 후 무결성을 다시 확인하세요.",
                        "NEMESIS is waiting for a restart. Check integrity again after the next startup."));
            } else if ("bad".equals(packageState)) {
                app.note(box, t("NEMESIS가 패치 실패 또는 손상을 보고했습니다.",
                        "NEMESIS reported a failed or damaged patch."));
            }
            if (detail) {
                TextView resultText = app.text(comparison(), 12);
                resultText.setTextColor(different > 0 ? DanpungColors.CRIMSON : DanpungColors.TEXT_SOFT);
                resultText.setPadding(app.dp(2), app.dp(4), 0, app.dp(2));
                box.addView(resultText);
                app.note(box, scope());
                String rows = files();
                if (!rows.isEmpty()) {
                    if (rows.contains(t("차량 설정", "Vehicle settings")))
                        app.note(box, t("차량 설정은 적용 수에 한 묶음으로, 비교 결과에는 파일별로 표시합니다.",
                                "Vehicle settings count as one target. Their files are compared individually."));
                    toggle(app, box, rows, FILES);
                }
            } else if (!ok && !"pending".equals(packageState)) {
                app.note(box, t("자세한 내용은 진단 원문에서 확인하세요.", "See the diagnostic text for details."));
            }
        }
        if ("livepatch_table_v1".equals(result.get("stock_inputs", "")))
            toggle(app, box, stockRows(), STOCK);
        toggle(app, box, raw, RAW);
    }
}
