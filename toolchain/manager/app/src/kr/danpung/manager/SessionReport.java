// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.manager;

import static kr.danpung.manager.UiText.t;

/** A single controller read. Never use a saved preference as evidence of phone acceptance. */
final class SessionReport {
    private SessionReport() {}

    private static String link(String value) {
        if ("usb".equals(value)) return "USB";
        if ("wireless".equals(value)) return t("무선","Wireless");
        return t("연결 방식 미확인","Transport unconfirmed");
    }
    private static String on(boolean value) { return value ? t("켬","On") : t("끔","Off"); }

    private static String dimensions(String w,String h) {
        if ("0".equals(w) || "0".equals(h)) return t("미확인","Unknown");
        return w+"×"+h;
    }

    static String describe(StatusModel s) {
        StringBuilder b = new StringBuilder();
        String aa = s.get("aa_view","");
        String[] v = aa.split(";",-1);
        boolean valid = v.length==6 && "v1".equals(v[0]);
        for (int i=1;valid && i<v.length;i++) valid=v[i].matches("[0-9]{1,4}");
        String cp = s.get("cp_mode_live","");
        String transport = s.get("cp_transport","");
        boolean usb = "usb".equals(transport);
        boolean confirmed = "S0".equals(cp) || "S1".equals(cp) || "S2".equals(cp);
        boolean aaSeen = valid || s.hasLiveAaClimateSession();
        if (!s.on("projection_climate"))
            b.append(t("공통 설정에서 공조가 꺼져 있습니다. 다시 연결하면 AA 공조와 CarPlay S2를 요청하지 않습니다.",
                    "Climate is off in General. AA climate and CarPlay S2 will not be requested on reconnect.")).append('\n');
        if (aaSeen || !confirmed) {
            b.append("Android Auto    ").append(aaSeen ? link(s.get("aa_transport","")) : t("연결 대기","Waiting")).append('\n');
            b.append(t("요청  ","Requested  ")).append(s.get("aa_version","?")).append("  ·  ")
                .append(t("공조 ","Climate ")).append(on(s.aaClimateRequested())).append('\n');
            b.append(t("폰 협상 버전  미확인","Phone protocol version unconfirmed")).append('\n');
            if (valid) {
                b.append(t("영상  ","Video  ")).append(dimensions(v[1],v[2]));
                if (!"0".equals(v[3])) b.append("  ·  ").append(v[3]).append(" DPI");
                b.append('\n').append(t("표시 영역  ","Display area  ")).append(dimensions(v[4],v[5])).append('\n');
                if (s.widePanel() && "1280".equals(v[4])) b.append(t("분할 공조 설정  ","Split climate preference  ")).append(on(s.on("aa_split_cc"))).append('\n');
            }
            b.append(s.aaClimateStateLine()).append('\n');
            if (s.hasLiveAaClimateSession()) b.append(s.ccLayoutLiveLine(true)).append('\n');
            b.append(t("추천 차선 추정 설정  ","Estimated lanes preference  ")).append(on("estimate".equals(s.get("aa_stock_lanes","")))).append('\n');
        }
        if (confirmed || !transport.isEmpty() || !aaSeen) {
            if (b.length()!=0) b.append('\n');
            b.append("CarPlay    ").append(link(transport)).append('\n');
            String wanted = usb ? "S0" : s.cpRequestedMode();
            b.append(t("화면 조건상 요청  ","Screen policy  ")).append(wanted.isEmpty()?"?":wanted).append('\n');
            b.append(s.cpModeLine()).append('\n');
            String px=s.get("cp_pixels","");
            if (px.matches("[1-9][0-9]{1,3}x[1-9][0-9]{1,3}"))
                b.append(t("수신기 제시 크기  ","Receiver offer  ")).append(px.replace('x','×')).append('\n');
            if (usb) b.append(t("유선 연결은 순정 모드입니다.","USB uses stock mode."));
            else if (!s.cpWideAvailable() && s.on("projection_climate")) b.append(t("공조·테마는 와이드 전체 화면에서 무선으로 다시 연결하세요.","Reconnect wirelessly in wide full screen for climate and themes."));
            else if (confirmed) {
                b.append(s.cpClimateStateLine()).append('\n').append(s.cpThemeStateLine());
                if ("S2".equals(cp)) b.append('\n').append(t("차량 데모 설정  ","Vehicle demo preference  ")).append(on(s.on("cp_demo")));
            } else b.append(t("같은 연결의 수신 응답을 기다립니다.","Awaiting a matching session response."));
        }
        return b.append(t("\n\n차량 측 신호 기준입니다. 실제 버튼 표시는 휴대전화에서 결정합니다.",
            "\n\nThese are receiver observations. The phone controls the final layout.")).toString();
    }
}
