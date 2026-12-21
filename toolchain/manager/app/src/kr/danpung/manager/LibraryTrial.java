// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.manager;

import static kr.danpung.manager.UiText.t;

/** Fixed names and bounded counters from the local, opt-in memory test. */
final class LibraryTrial {
    private LibraryTrial() {}
    private static final String[] NAMES = {"DAA", "DCarPlay", "DLanes", "DWireless"};

    static String hint() {
        return t("정차 후 시험을 시작하고 같은 휴대전화와 방식으로 세 번 연결하세요. 결과는 이번 시동 동안만 보관합니다.",
                "While parked, start the test and connect the same phone three times using the same method. Results last for this ignition cycle.");
    }

    private static String change(String a, String b) {
        return ("x".equals(a) ? "—" : a) + " → " + ("x".equals(b) ? "—" : b);
    }

    private static String[] data(String entry, int size) {
        if ("x".equals(entry)) return new String[]{"x","x","x","x"};
        String[] parts = entry.split(",", -1);
        if (parts.length != size) return null;
        for (String n : parts) if (!n.matches("x|[0-9]{1,10}")) return null;
        return parts;
    }

    static String describe(String raw) {
        if ("idle".equals(raw)) return hint();
        String unknown = t("측정 결과를 확인할 수 없습니다.", "No measurement available.");
        if (raw == null || raw.length() > 768) return unknown;
        String[] words = raw.split(" ", -1);
        if (words.length != 11 || !words[0].matches("(waiting|sampling|partial|done|changed),[0-3],[023],(0|16|32)"))
            return unknown;
        String[] head = words[0].split(",");
        if ("changed".equals(head[0])) return t("연결 방식이 달라졌거나 종료 기록이 없습니다. 시험을 다시 시작하세요.",
                "Transport changed or the session end was missed. Restart the test.");
        if ("0".equals(head[1])) return t("다음 연결 대기 중  ·  0 / 3", "Waiting for the next connection  ·  0 / 3");
        StringBuilder out = new StringBuilder("2".equals(head[2]) ? "Android Auto" : "CarPlay");
        out.append("16".equals(head[3]) ? t(" 무선", " wireless") : " USB").append("  ·  ").append(head[1]).append(" / 3");
        if ("sampling".equals(head[0])) out.append(t("   측정 중", "   Sampling"));
        if ("partial".equals(head[0])) out.append(t("   일부 미확인", "   Partial results"));
        if ("done".equals(head[0])) out.append(t("   완료", "   Complete"));
        String[] a = data(words[1], 3), b = data(words[6], 3);
        if (a == null || b == null) return unknown;
        out.append(t("\n첫 연결 → 세 번째 연결   ·   전면 확인 ", "\nFirst → third connection   ·   Foreground "))
                .append(change(a[0], b[0])).append(" ms")
                .append(t("   ·   측정 시점 ", "   ·   Sample at ")).append(change(a[1], b[1])).append(" ms");
        for (int i = 0; i < NAMES.length; i++) {
            if ("x".equals(words[i+2]) && "x".equals(words[i+7])) continue;
            String[] start = data(words[i+2], 4), end = data(words[i+7], 4);
            if (start == null || end == null) return unknown;
            out.append('\n').append(NAMES[i]).append("   RSS ").append(change(start[0], end[0]))
                    .append(t("    공유 ", "    Shared ")).append(change(start[1], end[1]))
                    .append(t("    전용 ", "    Private ")).append(change(start[2], end[2]))
                    .append("    PSS ").append(change(start[3], end[3])).append(" KiB");
        }
        return out.append(t("\n선택한 앱의 단풍 라이브러리만 집계합니다. — 표시는 측정값이 없습니다.",
                            "\nOnly Danpung libraries in this app are counted. A dash means no sample.")).toString();
    }
}
