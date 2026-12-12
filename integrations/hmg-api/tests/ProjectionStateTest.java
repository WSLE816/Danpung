package kr.danpung.example.projection;

public final class ProjectionStateTest {
    private static void check(boolean result, String message) {
        if (!result) throw new AssertionError(message);
    }

    public static void main(String[] args) {
        ProjectionState s = new ProjectionState();
        check(s.androidAuto == ProjectionState.Link.UNKNOWN, "시작 전 AA 상태");
        check(s.carPlay == ProjectionState.Link.UNKNOWN, "시작 전 CarPlay 상태");
        check(!s.receive("aa_guidance", 1), "연결 전 안내는 보류");
        check(s.receive("aa_connected", 0), "AA 연결");
        check(s.receive("aa_guidance", 1) && s.guidance == ProjectionState.Guidance.ACTIVE, "안내 중");
        check(s.receive("aa_connected", 0) && s.guidance == ProjectionState.Guidance.ACTIVE, "중복 연결");
        check(s.receive("aa_guidance", 3) && s.guidance == ProjectionState.Guidance.REROUTING, "재탐색");
        check(!s.receive("aa_guidance", 8) && s.guidance == ProjectionState.Guidance.REROUTING, "알 수 없는 값");
        check(!s.receive("aa_navigation_message", 0), "원본 경로 메시지 제외");
        check(!s.receive(null, 0), "이벤트 이름 누락");
        check(s.receive("cp_connected", 1) && s.carPlayWireless, "무선 CarPlay 연결");
        check(s.receive("aa_guidance", 2) && s.guidance == ProjectionState.Guidance.INACTIVE, "안내 종료");
        check(s.receive("aa_disconnected", 0) && s.guidance == ProjectionState.Guidance.UNKNOWN, "AA 종료");
        check(s.carPlay == ProjectionState.Link.CONNECTED && s.carPlayWireless, "다른 종류의 종료 격리");
        check(!s.receive("aa_guidance", 1), "늦은 안내 무시");
        check(s.receive("cp_disconnected", 0) && !s.carPlayWireless, "CarPlay 종료");
        check(s.receive("cp_connected", 2) && !s.carPlayWireless, "그 밖의 전송값을 무선으로 단정하지 않음");
        System.out.println("프로젝션 상태 전환 시험 통과");
    }
}
