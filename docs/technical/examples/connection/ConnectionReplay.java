package kr.danpung.usbexisting;

/** 전화 A·B·C와 시험 시계만 사용한다. 화면이나 무선 연결의 성공을 모사하지 않는다. */
public final class ConnectionReplay {
    private static final SwitchCore.Peer AA = phone("phone-A", 2);
    private static final SwitchCore.Peer CP = phone("phone-B", 1);
    private static final SwitchCore.Peer OTHER_CP = phone("phone-C", 1);

    private static SwitchCore.Peer phone(String name, int type) {
        return new SwitchCore.Peer(name, "", type, 1, 0);
    }

    static void check(boolean condition, String step) {
        if (!condition) throw new AssertionError(step);
    }

    // 한 번만 허용된 순정 메시지가 전달된 뒤의 재시도 경로를 재생한다.
    private static boolean scheduled(SwitchCore core, SwitchCore.Peer from, int status,
                                     SwitchCore.Peer request, long now) {
        Object message = new Object();
        if (!core.reserveEnd(from, status, request, request.user, now, message, true)) return false;
        check(core.has(SwitchCore.ORIGINAL_PENDING) && core.originalObject == message, "원본 메시지 연결");
        check(core.change(SwitchCore.CONSUME, true) && core.originalObject == null, "원본 메시지 소비");
        return true;
    }

    private static void switchTo(SwitchCore.Peer from, SwitchCore.Peer to) {
        SwitchCore core = new SwitchCore();
        check(core.select(to, from, 3, 0), "선택 등록");
        check(!scheduled(core, from, 2, to, 10), "연결 중 상태로 종료 확정 금지");
        check(!scheduled(core, OTHER_CP, 4, to, 20), "제3의 전화 종료 거절");
        check(!scheduled(core, from, 4, OTHER_CP, 30), "현재 요청 대상과 일치해야 함");
        check(!core.reserveEnd(from,4,to,to.user+1,35,new Object(),true), "다른 사용자 거절");
        check(scheduled(core, from, 4, to, 40), "기존 전화의 실제 종료 승인");
        check(core.mayRetry(to.address, "", 50), "현재 요청 대상 재시도 승인");
        Object message = new Object();
        check(core.markQueued(message, 60), "재시도 등록");
        check(!core.takeQueued(core.generation, new Object(), 70), "다른 메시지 거절");
        check(core.takeQueued(core.generation, message, 80), "같은 요청 한 번 전달");
        check(!core.takeQueued(core.generation, message, 90), "중복 전달 거절");
    }

    private static void changedSelection() {
        SwitchCore core = new SwitchCore();
        check(core.select(AA, CP, 3, 0), "A 선택");
        check(scheduled(core, CP, 4, AA, 100), "B 종료");
        Object message = new Object();
        int oldGeneration = core.generation;
        check(core.markQueued(message, 200), "첫 선택 메시지 등록");
        check(core.select(OTHER_CP, AA, 3, 250), "C로 재선택");
        check(scheduled(core, AA, 4, OTHER_CP, 260), "새 대상의 이전 전화 종료");
        check(core.markQueued(message, 270), "같은 객체로 새 세대 검사");
        check(!core.takeQueued(oldGeneration, message, 280), "취소된 세대 거절");
        check(core.alive(10250) && !core.alive(10251), "선택부터 10초의 일반 요청 경계");
        check(!core.takeQueued(core.generation, message, 10251), "만료된 메시지 거절");
    }

    private static void trackHolder() {
        HolderTable table = new HolderTable();
        table.report(CP, 2, 0);
        int epoch = table.get(1).epoch;
        table.report(CP, 3, 50);
        check(table.get(1).epoch == epoch, "같은 전화 상태 재통지는 같은 연결");
        check(table.report(OTHER_CP, 4, 100) == HolderTable.MISMATCH, "다른 같은 종류 전화의 종료");
        check(table.get(1).peer.same(CP), "기존 연결 보존");
        check(table.report(CP, 4, 150) == HolderTable.CLEARED, "해당 전화의 종료로 정리");
        table.report(CP, 2, 200);
        check(table.get(1).epoch != epoch, "종료 후 재접속은 새 연결");
    }

    public static void main(String[] args) {
        switchTo(AA, CP);
        System.out.println("AA → CP  이전 전화의 종료를 확인하고 새 요청을 한 번 전달");
        switchTo(CP, AA);
        System.out.println("CP → AA  이전 전화의 종료를 확인하고 새 요청을 한 번 전달");
        changedSelection();
        System.out.println("대상 재선택  이전 요청 거절, 10,000 ms에서 유효, 10,001 ms에서 만료");
        trackHolder();
        System.out.println("세션 보유자  다른 전화의 종료 무시, 같은 전화도 종료 후 재접속하면 새 세션");
    }
}
