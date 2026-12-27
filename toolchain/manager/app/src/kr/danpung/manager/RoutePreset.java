// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.manager;

import static kr.danpung.manager.UiText.t;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;

/** The Manager edits typed fields only. DCore rechecks all fields and owns USB parsing. */
final class RoutePreset {
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final String HEX = "0123456789abcdef";
    static final String[] KEYS = {
        "name_change.mode", "name_change.speed_margin_mps", "name_change.base_margin_m",
        "name_change.long_from_m", "name_change.long_extra_m", "name_change.pair_ms", "name_change.hold_ms",
        "gap.mode", "gap.max_s", "gap.increase", "lanes.min_delta_m", "lanes.max_delta_m",
        "icons.fork"
    };
    static final int[] MIN = {0,0,0,500,0,100,100,0,1,0,-250,0,0};
    static final int[] MAX = {1,20,200,5000,300,3000,15000,2,600,1,0,250,1};
    static final String[][] MODES = {
        {"off","paired"}, null, null, null, null, null, null,
        {"original","bounded","until_passed"}, null, {"original","confirm"}, null, null,
        {"original","next_66_71"}
    };
    final int id;
    final long revision;
    final String digest;
    final boolean usb;
    String name;
    final int[] values;

    private RoutePreset(int id, long revision, String digest, String name, int[] values, boolean usb) {
        this.id = id;
        this.revision = revision;
        this.digest = digest;
        this.name = name;
        this.values = values;
        this.usb = usb;
    }

    static RoutePreset blank() {
        return new RoutePreset(0, 0, "0", t("내 프리셋", "My preset"),
                new int[]{0,8,40,1000,100,1500,12000,0,30,0,-120,80,0}, false);
    }

    RoutePreset copy(boolean fresh) {
        return fresh ? new RoutePreset(0, 0, "0", title() + t(" 복사본", " copy"), values.clone(), false)
                : new RoutePreset(id, revision, digest, name, values.clone(), usb);
    }

    String title() {
        if (!usb && id == 1) return t("기본 프리셋 1 · 회전 우선", "Preset 1 · Turn priority");
        if (!usb && id == 2) return t("기본 프리셋 2 · 최소 보정", "Preset 2 · Minimal changes");
        return name;
    }

    String ref() { return id + " " + digest; }

    static String encode(String value) {
        StringBuilder text = new StringBuilder();
        for (byte b : value.getBytes(UTF8)) text.append(HEX.charAt((b & 255) >> 4)).append(HEX.charAt(b & 15));
        return text.toString();
    }

    static String decode(String hex) {
        if (hex.length() > 320 || hex.length() == 0 || hex.length() % 2 != 0) throw new IllegalArgumentException();
        byte[] bytes = new byte[hex.length() / 2];
        for (int i = 0; i < bytes.length; i++) {
            int high = HEX.indexOf(hex.charAt(i * 2)), low = HEX.indexOf(hex.charAt(i * 2 + 1));
            if (high < 0 || low < 0) throw new IllegalArgumentException();
            bytes[i] = (byte)((high << 4) | low);
        }
        String name = new String(bytes, UTF8);
        if (!encode(name).equals(hex)) throw new IllegalArgumentException();
        return name;
    }

    static boolean validName(String value) {
        if (value == null || value.isEmpty() || value.length() > 80 || value.codePointCount(0, value.length()) > 40
                || !value.equals(value.trim()) || Character.isSpaceChar(value.charAt(0))
                || Character.isSpaceChar(value.charAt(value.length() - 1))) return false;
        for (int i = 0; i < value.length();) {
            int code = value.codePointAt(i);
            int kind = Character.getType(code);
            if (kind == Character.CONTROL || kind == Character.FORMAT || kind == Character.SURROGATE
                    || kind == Character.LINE_SEPARATOR || kind == Character.PARAGRAPH_SEPARATOR) return false;
            i += Character.charCount(code);
        }
        return true;
    }

    int problem() {
        if (!validName(name)) return -2;
        for (int i = 0; i < values.length; i++) if (values[i] < MIN[i] || values[i] > MAX[i]) return i;
        if (values[6] < values[5]) return 6;
        if (values[7] == 1 && values[8] > 60) return 8;
        return -1;
    }

    String vector() {
        StringBuilder items = new StringBuilder();
        for (int i = 0; i < KEYS.length; ++i) {
            if (items.length() != 0) items.append(',');
            items.append(values[i]);
        }
        return items.toString();
    }

    String toml() {
        StringBuilder result = new StringBuilder("schema = 1\nname = \"");
        result.append(name.replace("\\", "\\\\").replace("\"", "\\\"")).append("\"\ntarget = \"aa\"\n");
        String last = "";
        for (int i = 0; i < KEYS.length; ++i) {
            int pos = KEYS[i].indexOf('.');
            String table = KEYS[i].substring(0, pos);
            if (!table.equals(last)) result.append("\n[").append(table).append("]\n");
            last = table;
            result.append(KEYS[i].substring(pos + 1)).append(" = ");
            if (MODES[i] == null) result.append(values[i]);
            else result.append('"').append(MODES[i][values[i]]).append('"');
            result.append('\n');
        }
        return result.toString();
    }

    static String[] labels() {
        return new String[]{
            t("거리 급감과 이름 변경", "Distance drop and name change"),
            t("속도 여유 (m/s)", "Speed margin (m/s)"),
            t("기본 여유 (m)", "Distance margin (m)"),
            t("장거리 시작 (m)", "Long distance from (m)"),
            t("장거리 추가 여유 (m)", "Extra margin (m)"),
            t("짝 확인 시간 (ms)", "Pairing window (ms)"),
            t("최대 보류 (ms)", "Maximum hold (ms)"),
            t("주행 중 거리 미수신", "No distance while moving"),
            t("최대 유지 (초)", "Time limit (seconds)"),
            t("갑작스러운 거리 증가", "Sudden increase"),
            t("회전 거리 차 최솟값 (m)", "Minimum turn offset (m)"),
            t("회전 거리 차 최댓값 (m)", "Maximum turn offset (m)"),
            t("후속 갈림길", "Upcoming forks")
        };
    }

    String display(int i) {
        int v = values[i];
        if (MODES[i] == null) return Integer.toString(v);
        switch (i) {
            case 0: return v == 0 ? t("끔", "Off") : t("짝 확인", "Match pairs");
            case 7: return v == 0 ? t("기본", "Original") : v == 1 ? t("시간 제한", "Timed") : t("통과 전까지", "Until passed");
            case 9: return v == 0 ? t("기본", "Original") : t("한 번 더 확인", "Confirm twice");
            default: return v == 0 ? t("기본 173·174", "Default 173/174") : t("비스듬히 66·71", "Slight 66/71");
        }
    }

    String changes(RoutePreset current, boolean estimate) {
        String[] labels = labels();
        StringBuilder result = new StringBuilder();
        RoutePreset before = current == null ? blank() : current;
        for (int i = 0; i < values.length; ++i) {
            if (before.values[i] == values[i]) continue;
            result.append(labels[i]).append("   ").append(before.display(i)).append(" → ").append(display(i)).append('\n');
        }
        if (result.length() == 0) result.append(t("현재 안내와 같은 규칙입니다.\n", "The rules match the current guidance.\n"));
        if (values[0] == 0) result.append(t("이름 변경 보류 시간은 사용하지 않습니다.\n", "Name-change timing is inactive.\n"));
        if (values[7] == 0) result.append(t("미수신 유지 시간은 사용하지 않습니다.\n", "The gap time limit is inactive.\n"));
        if (estimate) result.append(t("추천 추정에는 −120~+50m 안의 범위만 사용합니다.", "Turn offsets are limited to −120 to +50 m."));
        else result.append(t("차선 범위는 추천 추정에서만 사용합니다.", "Lane offsets apply only in Estimate lanes mode."));
        return result.toString();
    }

    private static int[] rules(String encoded) {
        if (encoded == null || encoded.length() > 128) throw new IllegalArgumentException();
        String[] items = encoded.split(",", -1);
        if (items.length != KEYS.length) throw new IllegalArgumentException();
        int[] values = new int[KEYS.length];
        for (int i = 0; i < items.length; i++) values[i] = Integer.parseInt(items[i]);
        return values;
    }

    /** A missing snapshot must not be presented as either built-in preset. */
    static RoutePreset applied(StatusModel status) {
        String state = status.get("nav_filter", "");
        if ("off".equals(state) || "damaged".equals(state)) return blank();
        String encoded = status.get("nav_preview", "");
        int id = status.number("nav_slot", 0);
        if (!"on".equals(state) || id < 1 || id > 26) return null;
        try {
            RoutePreset preview = new RoutePreset(id, 0, "", "preview", rules(encoded), false);
            return preview.problem() == -1 && preview.vector().equals(encoded) ? preview : null;
        } catch (IllegalArgumentException invalid) { return null; }
    }

    static final class Catalog {
        final List<RoutePreset> saved = new ArrayList<RoutePreset>();
        final List<String> errors = new ArrayList<String>();
        RoutePreset active;
        String device;
        boolean damaged;
        RoutePreset named(String name) {
            for (RoutePreset p : saved) if (p.name.equals(name)) return p;
            return null;
        }
    }

    private static String hash(String text) {
        if (!text.matches("[0-9a-f]{64}")) throw new IllegalArgumentException();
        return text;
    }

    static boolean complete(String output) {
        return output != null && output.length() <= 16000 && output.startsWith("nav=1\n") && output.endsWith("\nend=ok\n");
    }

    static Catalog catalog(String output, boolean usb) {
        if (!complete(output)) throw new IllegalArgumentException();
        Catalog catalog = new Catalog();
        boolean[] seen = new boolean[27];
        String[] lines = output.split("\n");
        if (lines.length < 3) throw new IllegalArgumentException();
        for (int i = 1; i < lines.length - 1; ++i) {
            String[] f = lines[i].split(" ", -1);
            if (i == 1 && usb) {
                if (f.length != 2 || !"device".equals(f[0])) throw new IllegalArgumentException();
                catalog.device = hash(f[1]);
                continue;
            }
            if (i == 1 && ("off".equals(lines[i]) || "damaged".equals(lines[i]))) {
                catalog.damaged = "damaged".equals(lines[i]);
                continue;
            }
            if (!usb && i > 1 && f.length == 2 && "bad".equals(f[0])) {
                catalog.errors.add(t("손상된 저장본 ", "Damaged preset ") + Integer.parseInt(f[1]));
                continue;
            }
            if (usb && f.length == 4 && "invalid".equals(f[0]) && f[3].matches("[a-z0-9._]+")) {
                String label = "-".equals(f[2]) ? "#" + Integer.parseInt(f[1]) : decode(f[2]);
                if (!validName(label)) label = "#" + Integer.parseInt(f[1]);
                catalog.errors.add(label + " · " + f[3]);
                continue;
            }
            if (f.length != (usb ? 5 : 6) || !(usb ? "usb" : i == 1 ? "active" : "row").equals(f[0]))
                throw new IllegalArgumentException();
            int id = Integer.parseInt(f[1]);
            long revision = usb ? 0 : Long.parseLong(f[2]);
            if (id < 1 || id > (usb ? 24 : 26) || !usb && revision <= 0) throw new IllegalArgumentException();
            int[] values = rules(f[f.length - 1]);
            RoutePreset p = new RoutePreset(id, revision, hash(f[f.length - 3]), decode(f[f.length - 2]), values, usb);
            if (p.problem() != -1 || !p.vector().equals(f[f.length - 1])) throw new IllegalArgumentException();
            if (i == 1) catalog.active = p;
            else {
                if (seen[id]) throw new IllegalArgumentException();
                seen[id] = true;
                catalog.saved.add(p);
            }
        }
        if (!usb && (!seen[1] || !seen[2])) throw new IllegalArgumentException();
        return catalog;
    }
}
