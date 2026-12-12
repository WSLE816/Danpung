/* SPDX-License-Identifier: GPL-3.0-or-later */
#ifndef D_CARPLAY_HOST_H
#define D_CARPLAY_HOST_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/* Linux 64비트 정적 라이브러리. 각 세션은 한 호출자만 변경한다.
 * 입력 버퍼는 호출이 끝나면 해제할 수 있다. 출력 버퍼는 독립된 쓰기 가능한 공간이다. */
typedef struct DcpHostSession DcpHostSession;
typedef struct DcpPolicyMailbox DcpPolicyMailbox;
typedef struct DcpLinkWorker DcpLinkWorker;
typedef struct DcpThemeFiles DcpThemeFiles;
typedef struct { int32_t width, height; } DcpDimensions;

/* 할당 실패 시 NULL. 세션이 끝나면 한 번 해제한다. */
DcpHostSession *dcp_host_new(void);
void dcp_host_free(DcpHostSession *session);
/* 여러 세션이 공유하는 비차단 정책 게시소. 모든 호출이 끝난 뒤 해제한다.
 * sync 결과는 성공 0, 입력 오류 -1, 쓰기 경합 -2이다. */
DcpPolicyMailbox *dcp_policy_new(void);
void dcp_policy_free(DcpPolicyMailbox *mailbox);
int32_t dcp_policy_sync(const DcpPolicyMailbox *mailbox, const uint8_t *frame, size_t len);
int32_t dcp_host_info_from(DcpHostSession *session, const DcpPolicyMailbox *mailbox,
                           int32_t wireless, int32_t ready);
/* 유효한 DCP2 프레임이면 승인 모드 0..2, 입력 오류면 -1. */
int32_t dcp_host_info(DcpHostSession *session, const uint8_t *frame, size_t len,
                      int32_t wireless, int32_t ready);
/* offer는 -1(목록 생략) 또는 비트 0..3의 마스크. 승인 마스크를 반환한다.
 * 순정 응답 유지 시 -1, 잘못된 호출 인자는 -2. */
int32_t dcp_host_setup(DcpHostSession *session, int32_t offer);
int32_t dcp_host_setup_from(DcpHostSession *session, const DcpPolicyMailbox *mailbox, int32_t offer);
int32_t dcp_host_session_caps(const DcpHostSession *session);
int32_t dcp_host_accepts_port(const DcpHostSession *session, uint16_t port);
/* 장비/단수 마스크가 적용된 VSPI. (NULL, 0)은 필요 바이트 조회다.
 * 순정 모드는 0, 출력 공간 부족 또는 잘못된 호출은 -1. */
int32_t dcp_host_catalog(const DcpHostSession *session, uint8_t *out, size_t capacity);
int32_t dcp_host_stream_opened(DcpHostSession *session, uint16_t port);
/* 갱신 1, 순정 유지 0, 오류 -1. 두 출력은 메인 화면과 패널의 mm 치수이다. */
int32_t dcp_host_ax1_physical(const DcpHostSession *session, DcpDimensions current_pixels,
                              DcpDimensions maximum_pixels, DcpDimensions default_mm,
                              DcpDimensions *display_mm, DcpDimensions *panel_mm);
/* 순정 /info bplist로부터 병합할 표시 사전을 작성한다. (NULL, 0)은 필요 크기 조회다.
 * displays/displayPanels/hidDevices/initialVideoStreams의 각 사전은 원래 인덱스에 병합하고
 * 배열 끝의 새 사전은 추가한다. extendedFeatures는 중복 없이 추가한다.
 * S0은 0, 오류는 -1. 성공 시 out의 첫 반환 바이트가 유효하다. */
int32_t dcp_host_display_overlay(const DcpHostSession *session, const uint8_t *stock, size_t len,
                                 DcpDimensions maximum_pixels, uint8_t *out, size_t capacity);
/* 발급한 티켓 수 또는 -1. tickets[target]이 0이면 해당 타깃에 송신할 명령이 없다.
 * 응답은 티켓을 발급한 같은 세션에 전달한다. */
int32_t dcp_host_appearance_tick(DcpHostSession *session, int32_t foreground, uint32_t tickets[4]);
int32_t dcp_host_appearance_dispatch(DcpHostSession *session, int32_t foreground, uint32_t tickets[4]);
void dcp_host_appearance_complete(DcpHostSession *session, uint32_t ticket,
                                  int32_t status, uint32_t http_status);

typedef struct DcpFrameGrace {
    uint32_t deadline_ms, cap_ms, header_done, used, expected, got;
} DcpFrameGrace;
enum { DCP_HEADER = 1, DCP_BODY = 2, DCP_DEFAULT_CAP_MS = 1500 };
/* 프레임당 0으로 초기화하고 헤더(128 B)와 본문 호출이 한 레코드를 공유한다.
 * 서로 다른 세 fd가 모두 유효해야 한다. 호출자가 fd를 소유한다.
 * got은 현재 부분에서 이미 수신한 바이트 수다.
 * 성공 0, 시간 초과 -6722, 취소 -6723, EOF -6753, 잘못된 인자 -22. */
int32_t dcp_read_frame_part(DcpFrameGrace *frame, int32_t data_fd, int32_t cancel_fd,
                            int32_t command_fd, uint32_t phase, uint8_t *dst, size_t len,
                            uint32_t got, int32_t initial_status, uint32_t sender_left_ms,
                            uint32_t cap_ms);

enum DcpLinkKind {
    DCP_MAIN_AUDIO = 1, DCP_FRAME = 2, DCP_KEEPALIVE = 3, DCP_LOW_POWER = 4,
    DCP_SCREEN = 5, DCP_GRACE = 6, DCP_END = 7
};
/* at_ms는 세션 공통 단조 시계다. a..d는 사건 순서대로 다음 값을 담는다.
 * KEEPALIVE(profile, error), LOW_POWER(on), SCREEN(phase, expected, received, error),
 * GRACE(1 시도, 2 성공, 3 실패, 4 취소), END(cause, error).
 * cause는 1 제어 단절, 2 sessionDied, 3 전체 TEARDOWN, 4 단건 TEARDOWN. */
typedef struct {
    uint32_t kind, at_ms;
    int32_t a, b, c, d;
} DcpLinkEvent;
/* 기존 디렉터리의 UTF-8 경로(len에 NUL 제외). 실패 시 NULL. */
DcpLinkWorker *dcp_link_start(const uint8_t *dir, size_t len, int32_t generation);
/* 생산자는 동시 호출할 수 있다. 수락 1, 혼잡 누락 0, 입력 오류 -1. */
int32_t dcp_link_event(const DcpLinkWorker *worker, const DcpLinkEvent *event);
int32_t dcp_link_request(const DcpLinkWorker *worker, const uint8_t *protocol,
                         size_t len, uint32_t at_ms);
/* 생산자 종료 후 한 번 호출한다. 대기 중 사건을 기록하고 워커를 회수한다.
 * 성공 0, 기록·종료 오류 -1. drops는 생산자 누락 건수다. */
int32_t dcp_link_finish(DcpLinkWorker *worker, uint32_t *drops);

/* 테마 소비자 경계 시험. 검증 결과는 프레임 길이 또는 -1이다.
 * mono_secs는 gate를 기록한 SystemClock.uptimeMillis()와 같은 CLOCK_MONOTONIC 정수 초다. */
DcpThemeFiles *dcp_theme_open(const uint8_t *files, size_t files_len,
                             const uint8_t *control, size_t control_len);
int32_t dcp_theme_validate(const DcpThemeFiles *theme, const uint8_t *params,
                           size_t len, uint32_t mono_secs);
/* outcome은 1 전송 수락, 2 인자, 3 응답, 4 패킷, 5 메모리, 6 링크 결과다. */
int32_t dcp_theme_note(const DcpThemeFiles *theme, int32_t outcome);
void dcp_theme_close(DcpThemeFiles *theme);

#ifdef __cplusplus
}
#endif
#endif
