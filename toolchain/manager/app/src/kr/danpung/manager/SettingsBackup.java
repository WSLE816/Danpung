// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.manager;

import static kr.danpung.manager.UiText.t;
import android.content.Context;
import android.content.DialogInterface;
import java.util.ArrayList;
import java.util.List;

/** USB file selection and preview. The controller owns file access and all validation. */
final class SettingsBackup {
    private final MainActivity app;
    SettingsBackup(MainActivity app) { this.app = app; }

    private String language() {
        String saved = app.getSharedPreferences("ui", Context.MODE_PRIVATE).getString("language", "");
        return "ko".equals(saved) || "en".equals(saved) ? saved : "auto";
    }

    void request(String command) { app.backupCommand(command + " " + language()); }

    private static String file(int id) {
        return "settings-" + (id < 10 ? "0" : "") + id + ".dpb";
    }

    static String error(String key) {
        if ("park".equals(key)) return t("주차 상태를 확인한 뒤 다시 시도하세요.", "Park the vehicle before using backups.");
        if ("undo".equals(key)) return t("돌아갈 이전 설정이 없습니다.", "No previous settings available.");
        if ("changed".equals(key)) return t("설정 또는 USB가 변경됐습니다. 다시 비교하세요.", "Settings or the drive changed. Compare again.");
        if ("damaged".equals(key)) return t("손상됐거나 지원하지 않는 백업입니다.", "Damaged or unsupported backup.");
        if ("space".equals(key)) return t("차량 저장 공간이 부족합니다. 복원하려면 2 MiB 이상 확보하세요.", "Free at least 2 MiB on the vehicle to restore settings.");
        if ("usb".equals(key)) return t("기록용 USB 한 개와 여유 공간을 확인하세요.", "Check that one writable USB drive with free space is connected.");
        if ("write".equals(key)) return t("복원에 실패했습니다. 이전 설정의 복구 상태를 확인하세요.", "Restore failed. Check that your previous settings were recovered.");
        return t("설정을 읽을 수 없습니다. 상태를 확인하세요.", "Cannot read settings. Check status.");
    }

    private static String label(String k) {
        if (k.startsWith("nav.") && k.endsWith(".toml")) return t("필터 ", "Filter ") + k.substring(4, 6);
        String[] keys = {"language","ar_dist_m","ar_speed","ar_low_kmh","ar_low_m","ar_high_kmh","ar_high_m","dist_round",
            "switch_autoplay","aa_seat_c","aa_dpi","aa_buffer","aa_stock_lanes","aa_roundabout","warn_guard","arrival_hold",
            "tunnel_guide","cp_appearance","media_auto_popup","knob_focus","cp_scale","cp_nav_db","nav_focus","aa_split_cc","aa_split_dpi",
            "cp_demo","nav.active","cc.layout","cpcc.layout","cc.split","projection_climate"};
        String[] labels = UiText.english() ?
            new String[]{"Language","Near view (m)","Speed link","Low speed (km/h)","Low range (m)","High speed (km/h)","High range (m)","Distance rounding",
                "Music autoplay","Smart climate threshold (°C)","AA DPI","Audio buffer","AA lanes","Roundabouts","Warning priority","Arrival hold",
                "Tunnel guidance","Map theme","Track popup","Map knob focus","CarPlay scale (%)","Guidance (dB)","Navigation focus","Split climate","Split DPI",
                "Vehicle demo","Active filter","AA climate layout","CarPlay climate layout","AA split","AA climate and CarPlay S2"} :
            new String[]{"언어","근접 거리(m)","속도 연동","저속(km/h)","저속 거리(m)","고속(km/h)","고속 거리(m)","거리 반올림",
                "음악 자동 재생","스마트 공조 기준(°C)","AA DPI","오디오 버퍼","AA 차선","회전교차로","순정 경고 우선","도착 안내 유지",
                "터널 보정","지도 테마","곡명 팝업","지도 노브 포커스","CarPlay 배율(%)","안내음(dB)","길안내 집중","분할 공조","분할 DPI",
                "차량 데모","적용 필터","AA 공조 배치","CarPlay 공조 배치","AA 분할","AA 공조 및 CarPlay S2"};
        for (int i=0; i<keys.length; i++) if (keys[i].equals(k)) return labels[i];
        if (k.contains(".preset.")) return (k.startsWith("cp") ? "CarPlay" : "AA") + t(" 프리셋 ", " preset ") + k.substring(k.length()-1);
        return k;
    }

    static String changes(String output) {
        StringBuilder body = new StringBuilder();
        for (String row : output.split("\n")) {
            String[] p = row.split(" ");
            if (p.length == 4 && "change".equals(p[0])) {
                body.append(label(p[1])).append("    ").append(p[2]).append(" → ").append(p[3]).append('\n');
            } else if (p.length == 3 && "file".equals(p[0])) {
                body.append(label(p[1])).append("    ").append("remove".equals(p[2]) ? t("삭제","Remove")
                    : "add".equals(p[2]) ? t("추가","Add") : t("교체","Replace")).append('\n');
            }
        }
        return body.toString().trim();
    }

    void handle(String action, int code, String output) {
        if (code != 0 || !output.startsWith("backup=1\n") || !output.trim().endsWith("end=ok")) {
            String key = StatusModel.parse(output).get("backup_error","");
            app.backupMessage("park".equals(key) ? app.previewStatus().parkRefusal(error(key)) : error(key),true);
            return;
        }
        String[] rows = output.split("\n");
        if ("backup-list".equals(action.split(" ")[0])) {
            final List<String> names=new ArrayList<String>(), ids=new ArrayList<String>();
            for (String line : rows) if (line.matches("slot [1-9][0-9]?")) {
                ids.add(line.substring(5));
                names.add(file(Integer.parseInt(line.substring(5))));
            }
            if (ids.isEmpty()) { app.backupMessage(t("DANPUNG/BACKUP에 백업이 없습니다.","No backups in DANPUNG/BACKUP."),true); return; }
            app.titledDialog(t("비교할 백업 선택","Choose a backup to compare")).setItems(names.toArray(new String[0]),
                new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d,int which) {
                        if (which >= 0 && which < ids.size()) request("backup-preview " + ids.get(which));
                    }
                }).show();
        } else if (rows[1].matches("saved settings-[0-9]{2}\\.dpb")) {
            app.backupMessage(t("저장 완료 · ","Saved · ") + "DANPUNG/BACKUP/" + rows[1].substring(6),false);
        } else if (rows[1].matches("preview [0-9a-f]{64}")) {
            String changes = changes(output);
            if (changes.isEmpty()) { app.backupMessage(t("현재 설정과 같습니다.","Already matches your settings."),false); return; }
            boolean undo=action.startsWith("backup-undo-preview ");
            String id=action.split(" ")[1];
            final String command=(undo ? "backup-undo " : "backup-restore "+id+" ") + rows[1].substring(8);
            app.titledDialog(undo ? t("이전 설정으로 되돌리기","Undo restore") : file(Integer.parseInt(id)))
                .setMessage(t("아래 항목만 변경됩니다. 적용 전 설정은 한 번 되돌릴 수 있습니다.\n\n",
                    "Only these entries will change. You can undo one restore.\n\n") + changes)
                .setNegativeButton(t("취소","Cancel"),null)
                .setPositiveButton(t("복원","Restore"),new DialogInterface.OnClickListener(){
                    @Override public void onClick(DialogInterface d,int which) { request(command); }
                }).show();
        } else if (rows[1].matches("restored (ko|en|auto)")) {
            app.backupApplied(rows[1].substring(9));
        } else app.backupMessage(error("format"),true);
    }
}
