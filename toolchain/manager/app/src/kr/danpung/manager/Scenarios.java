package kr.danpung.manager;

/**
 * docs/kr-custom/KOR04R4_CONNECTION_SCENARIOS_KO.md (AA<->CP switches only) in short: the title, then one line per numbered step.
 * Titles, step counts and save points must match the sheet; tools/tests/kr-control/test_app.py compares them. No Android class here.
 */
final class Scenarios {
    private static final String[][] TABLE = {
        {"냉간 부팅 뒤 AA 탭, 곧바로 iPhone 탭", "시작, 확인 창은 실행", "시동 끔, 문 열고 닫기, 꺼지고 1분", "시동 켜기, 폰 만지지 않기", "3분 화면 보기, 메뉴에서 두 폰 보기", "앱에서 번호와 가동 시간 보기", "화면과 상관없이 메뉴에서 AA 폰 탭", "AA 화면 나오면 메뉴 다시 열고 iPhone 탭, 초 세기", "다시 누르지 않고 2분", "그대로 AA면 iPhone 한 번 더 탭, 2분"},
        {"메뉴에서 CP를 AA로", "시작", "AA 폰 알림창에 Android Auto 알림 있는지 메모", "메뉴에서 AA 폰 탭", "다시 누르지 않고 2분", "화면 보기"},
        {"메뉴에서 AA를 CP로 (같은 부팅 두 번째 CP)", "시작", "메뉴에서 iPhone 탭", "다시 누르지 않고 2분", "화면 보기"},
        {"연결 중에 마음 바꾸기", "시작", "메뉴에서 AA 폰 탭", "AA 화면 전에 메뉴 다시 열고 iPhone 탭, 초 세기", "다시 누르지 않고 2분", "화면과 메뉴의 두 폰 보기, 붙은 순서 메모"},
        {"화면 바뀌자마자 되돌리기", "시작", "메뉴에서 AA 폰 탭", "AA 화면 나오면 메뉴 다시 열고 iPhone 탭, 초 세기", "다시 누르지 않고 2분", "화면 보기"},
        {"CP 대체 시도 중 다시 탭", "시작", "CP 화면이면 AA 탭, AA 화면까지 2분", "메뉴에서 iPhone 탭, 50초 세기", "50초에 CP 없으면 iPhone 한 번 더 탭", "다시 누르지 않고 2분", "화면 보기"},
        {"BT 목록에서 CP를 AA로", "시작", "차 BT 목록에서 AA 폰 탭, 끊기 창이면 취소", "다시 누르지 않고 2분", "화면 보기"},
        {"BT 목록에서 AA를 CP로", "시작", "차 BT 목록에서 iPhone 탭, 끊기 창이면 취소", "다시 누르지 않고 2분", "화면 보기"},
        {"BT 목록에서 CP 끊고 AA 고르기", "시작", "BT 목록에서 iPhone 탭, 끊기 창에서 예", "CP 사라지면 메뉴에서 AA 폰 탭", "다시 누르지 않고 2분", "화면 보기"},
        {"BT 목록에서 AA 끊고 iPhone 고르기", "시작", "BT 목록에서 AA 폰 탭, 끊기 창에서 예", "AA 사라지면 메뉴에서 iPhone 탭", "다시 누르지 않고 2분", "화면 보기"},
        {"안내와 음악 중 CP를 AA로", "시작", "티맵 안내, 음악, 1분 듣기", "메뉴에서 AA 폰 탭, 2분", "네이버 안내와 Melon 켜기", "1분 듣고 안내 끝, 음악 멈춤"},
        {"안내와 음악 중 AA를 CP로", "시작", "네이버 안내, Melon, 1분 듣기", "메뉴에서 iPhone 탭, 2분", "티맵 안내와 음악 켜기", "1분 듣고 안내 끝, 음악 멈춤"},
        {"AA 폰 BT 껐다 켜서 팝업으로 전환", "시작", "AA 폰 설정 앱에서 BT 끄고 10초", "AA 폰 BT 켜기", "팝업이면 예, 2분 없으면 메뉴에서 AA 탭", "다시 누르지 않고 2분, 화면 보기"},
        {"iPhone BT 껐다 켜고 30초 뒤 탭", "시작", "iPhone 설정 앱에서 BT 끄고 10초", "BT 켜고 30초, CP가 저절로 오는지", "메뉴에서 iPhone 탭", "다시 누르지 않고 2분"},
        {"iPhone이 Wi-Fi로 CP를 끝낸 뒤 AA 탭", "시작", "iPhone 설정 앱에서 Wi-Fi만 끄기", "CP 사라지면 메뉴에서 AA 폰 탭", "다시 누르지 않고 2분", "iPhone Wi-Fi 켜고 1분 보기, 팝업은 누르지 않기"},
        {"AA 폰이 Wi-Fi로 AA를 끝낸 뒤 iPhone 탭", "시작", "AA 폰 설정 앱에서 Wi-Fi만 끄기", "AA 사라지면 메뉴에서 iPhone 탭", "다시 누르지 않고 2분", "AA 폰 Wi-Fi 켜고 2분, 팝업이면 예", "화면 보기"},
        {"AA 중 iPhone이 스스로 돌아오기", "시작", "iPhone 설정 앱에서 BT와 Wi-Fi 켜기, 만지지 않기", "2분 화면과 메뉴 보기, 팝업이면 예", "화면 보기"},
        {"둘 다 붙었을 때 iPhone 탭", "시작", "화면과 상관없이 메뉴에서 iPhone 탭", "다시 누르지 않고 2분", "화면 보기"},
        {"iPhone 돌아오자마자 탭", "시작", "차 메뉴 열어 두기", "iPhone 설정 앱에서 BT와 Wi-Fi 켜기", "메뉴에 iPhone 보이면 바로 탭, 초 세기", "다시 누르지 않고 2분", "화면 보기"},
        {"재부팅 뒤 AA를 CP로", "시작, 확인 창은 실행", "시동 끔, 문 열고 닫기, 꺼지고 1분", "시동 켜기, 폰 만지지 않기", "3분 화면 보기, 메뉴에서 두 폰 보기", "앱에서 번호와 가동 시간 보기", "AA 화면 아니면 AA 탭, AA 화면까지 2분", "메뉴에서 iPhone 탭", "다시 누르지 않고 2분", "화면 보기"},
        {"둘 다 붙었을 때 AA 폰 탭 (선택)", "시작", "화면과 상관없이 메뉴에서 AA 폰 탭", "다시 누르지 않고 2분", "화면 보기"},
        {"iPhone 꺼 둔 채 재부팅, 첫 CP를 탭으로 (선택)", "시작, 확인 창은 실행", "iPhone 설정 앱에서 BT와 Wi-Fi 끄기", "시동 끔, 문 열고 닫기, 1분 뒤 시동 켜기", "AA 화면까지 3분, iPhone은 꺼 둠", "메뉴에서 iPhone 탭, 못 누르면 메모", "곧바로 iPhone BT와 Wi-Fi 켜기", "다시 누르지 않고 2분", "화면 보기"},
    };

    /** The sheet's > **저장 n.** markers by the number that follows each: that number starts after USB save n. */
    private static final int[] SAVE_BEFORE = {7, 15, 21};

    private Scenarios() {}

    static int count() {
        return TABLE.length;
    }

    /** n is 1-based, as on the sheet and in control.sh. */
    static String title(int n) {
        return n >= 1 && n <= TABLE.length ? UiText.label(TABLE[n - 1][0]) : "?";
    }

    static int steps(int n) {
        return n >= 1 && n <= TABLE.length ? TABLE[n - 1].length - 1 : 0;
    }

    static String step(int n, int step) {
        return step >= 1 && step <= steps(n) ? UiText.label(TABLE[n - 1][step]) : "";
    }

    /** The save the sheet puts before number n, 1-based; 0 for none. */
    static int saveBefore(int n) {
        for (int i = 0; i < SAVE_BEFORE.length; i++) if (SAVE_BEFORE[i] == n) return i + 1;
        return 0;
    }
}
