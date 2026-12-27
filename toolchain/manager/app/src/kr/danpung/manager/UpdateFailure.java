// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.manager;

/**
 * 업데이트가 멈춘 이유. 화면 문구는 이 단어로 고른다. 주소나 파일 경로는 넣지 않는다.
 *
 * <p>연결 전: offline(연결 없음), modem(내장 모뎀뿐이고 옵션이 꺼짐), clock(차량 시각이 틀림).
 * <br>연결: refused(거절됨. 모뎀 옵션을 켠 직후일 수 있음), timeout, connection(끊김), trust(인증서 확인 실패),
 * redirect(정해 둔 곳이 아닌 주소로 넘김), limit(GitHub 조회 제한), missing(404), range(이어 받을 위치가 틀림. UpdateStore가 처음부터 다시 받는다),
 * http(그 밖의 응답), cancelled.
 * <br>내용: data(목록이나 지문을 읽을 수 없음), size(너무 큼), damaged(지문이 다르거나 깨짐),
 * package(단풍 정식 Native 설치 ZIP이 아니거나 고른 버전과 다름), differs(GitHub에 올린 파일과 지문이 다름).
 * <br>저장: space(공간 부족), write(쓰기 실패).
 * <br>설치 준비: vehicle, nemesis, installed, unchecked. UpdateOffer가 고를 수 없다고 한 이유와 같다.
 */
final class UpdateFailure extends Exception {
    final String word;
    /** limit일 때 다시 조회할 수 있는 시각(밀리초). 모르면 0. */
    final long retryAt;

    UpdateFailure(String word) { this(word, null, 0); }
    UpdateFailure(String word, Throwable cause) { this(word, cause, 0); }

    UpdateFailure(String word, Throwable cause, long retryAt) {
        super(word, cause);
        this.word = word;
        this.retryAt = retryAt;
    }
}
