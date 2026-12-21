// SPDX-License-Identifier: GPL-3.0-or-later
//! GPM 수명, 영상 준비, 비토글 재생 정책. 서비스와 Handler 토큰은 Java에만 둔다.

const INVALID: i32 = -1;
const SKIP: i32 = 0;
const ACT: i32 = 1;
const RETRY_MS: i32 = 1500;
const EARLY_MS: i32 = 800;
const ENTRY_RECHECK_MS: i32 = 500;

#[derive(Clone, Copy, PartialEq)]
enum Stage {
    Enter,
    Play,
    Retry,
    Return,
}

impl Stage {
    fn parse(code: i32) -> Option<Self> {
        match code {
            1 => Some(Self::Enter),
            2 => Some(Self::Play),
            3 => Some(Self::Retry),
            4 => Some(Self::Return),
            _ => None,
        }
    }

    fn blocked(self) -> i32 {
        if self == Self::Play {
            RETRY_MS
        } else {
            SKIP
        }
    }
}

// 0 소유자 없음, 1 동일한 서비스, 2 교체 서비스, 3 이미 교체된 서비스.
// 상태 2..5로 돌아가도 기존 6에서 예약된 작업은 실행할 수 없다.
fn lifecycle(status: i32, owner: i32) -> i32 {
    match (status, owner) {
        (6, 0 | 2) => 2,       // 새 세션
        (s, 1) if s != 6 => 1, // 현재 세션 해제
        (_, 0..=3) => SKIP,
        _ => INVALID,
    }
}

fn video(projected: bool, enabled: bool, now: i64, due: i64) -> i32 {
    if projected && enabled && due.saturating_sub(now) > i64::from(EARLY_MS) {
        EARLY_MS
    } else {
        SKIP
    }
}

// GPM snapshot bits (not the OEM safety flags consumed by ready()).
// Waking a reservation never authorizes the Activity itself.
fn wake_enter(snapshot: i32, now: i64, due: i64) -> i32 {
    const SESSION: i32 = 1;
    const PROJECTED: i32 = 2;
    const WIRELESS: i32 = 16;
    const WIRED: i32 = 32;
    let required = SESSION | PROJECTED | WIRELESS;
    i32::from(now < due && snapshot & (required | WIRED) == required)
}

const ACTIVE: i32 = 1;
const POWER_OFF: i32 = 2;
const DISPLAY_OFF: i32 = 4;
const REAR: i32 = 8;
const CALL: i32 = 16;
const SOS: i32 = 32;
const CONFIRMED: i32 = 64;
const SOUND_SETTINGS: i32 = 128;
const INHIBIT: i32 = POWER_OFF | DISPLAY_OFF | REAR | CALL | SOS;

fn ready(stage: Stage, facts: i32, already: bool, enabled: bool) -> i32 {
    let inhibit = INHIBIT
        | if stage == Stage::Enter {
            0
        } else {
            SOUND_SETTINGS
        };
    if !enabled || already {
        SKIP
    } else if facts & (ACTIVE | CONFIRMED | inhibit) == (ACTIVE | CONFIRMED) {
        ACT
    } else if stage == Stage::Return && facts & inhibit == 0 {
        // Only activation or confirmation is missing. Inhibitors must
        // end the attempt even if they might clear before the next tick.
        ENTRY_RECHECK_MS
    } else {
        stage.blocked()
    }
}

fn focus(stage: Stage, request: i32, held: bool, playing: bool) -> i32 {
    if matches!(stage, Stage::Enter | Stage::Return) {
        INVALID
    } else if playing {
        SKIP
    } else if request == 1 || held {
        ACT
    } else {
        stage.blocked()
    }
}

fn frames(mode: i32, channel: i32, stock: i32, large: bool) -> i32 {
    if large && mode == 2 && matches!(channel, 4 | 20) && stock >= 24 {
        36
    } else {
        stock
    }
}

fn popup(facts: i32, mode: i32, held: bool) -> i32 {
    i32::from(held && mode == 116 && facts & (ACTIVE | POWER_OFF | CALL) == ACTIVE)
}

pub(crate) fn decide(op: i32, a: i32, b: i32, c: i32, d: i32, x: i64, y: i64) -> i32 {
    let bit = |n| matches!(n, 0 | 1);
    match op {
        10 => lifecycle(a, b),
        11 if bit(c) && x >= 0 && y >= 0 => video(a == b, c == 1, x, y),
        12 if (0..=255).contains(&b) && bit(c) && bit(d) => {
            Stage::parse(a).map_or(INVALID, |s| ready(s, b, c == 1, d == 1))
        }
        13 if bit(b) => match Stage::parse(a) {
            Some(Stage::Enter) => {
                if b == 1 {
                    350
                } else {
                    SKIP
                }
            }
            Some(Stage::Play) => {
                if b == 1 {
                    1600
                } else {
                    SKIP
                }
            }
            Some(Stage::Return) if b == 1 => ENTRY_RECHECK_MS,
            _ => INVALID,
        },
        14 if bit(c) && bit(d) => Stage::parse(a).map_or(INVALID, |s| focus(s, b, c == 1, d == 1)),
        15 if c >= 0 && bit(d) => frames(a, b, c, d == 1),
        16 if (0..=255).contains(&a) && bit(c) => popup(a, b, c == 1),
        17 if (0..=127).contains(&a) && b == 0 && c == 0 && d == 0 && x >= 0 && y >= 0 => {
            wake_enter(a, x, y)
        }
        _ => INVALID,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ownership_and_activation() {
        assert_eq!(lifecycle(6, 0), 2);
        assert_eq!(lifecycle(6, 1), SKIP);
        assert_eq!(lifecycle(6, 2), 2);
        for status in 0..=6 {
            assert_eq!(lifecycle(status, 3), SKIP);
            if status != 6 {
                assert_eq!(lifecycle(status, 1), 1);
                assert_eq!(lifecycle(status, 2), SKIP);
            }
        }
    }

    #[test]
    fn one_earlier_deadline() {
        assert_eq!(video(true, true, 1000, 1801), 800);
        assert_eq!(video(true, true, 1000, 1800), SKIP);
        assert_eq!(video(true, true, 1000, 800), SKIP);
        assert_eq!(video(false, true, 1000, 2000), SKIP);
        assert_eq!(video(true, false, 1000, 2000), SKIP);
    }

    #[test]
    fn guards_and_retry_budget() {
        for flags in 0..=255 {
            let enter = matches!(flags, 65 | 193);
            let play = flags == 65;
            assert_eq!(ready(Stage::Enter, flags, false, true), i32::from(enter));
            assert_eq!(
                ready(Stage::Play, flags, false, true),
                if play { ACT } else { RETRY_MS }
            );
            assert_eq!(ready(Stage::Retry, flags, false, true), i32::from(play));
            assert_eq!(ready(Stage::Play, flags, true, true), SKIP);
            assert_eq!(ready(Stage::Play, flags, false, false), SKIP);
            let returning = match flags {
                65 => ACT,
                0 | 1 | 64 => ENTRY_RECHECK_MS,
                _ => SKIP,
            };
            assert_eq!(decide(12, 4, flags, 0, 1, 0, 0), returning);
            assert_eq!(decide(12, 4, flags, 1, 1, 0, 0), SKIP);
            assert_eq!(decide(12, 4, flags, 0, 0, 0, 0), SKIP);
        }
        assert_eq!(decide(13, 4, 1, 0, 0, 0, 0), ENTRY_RECHECK_MS);
        assert_eq!(focus(Stage::Return, 1, true, false), INVALID);
        assert_eq!(focus(Stage::Play, 0, false, false), RETRY_MS);
        assert_eq!(focus(Stage::Retry, 0, false, false), SKIP);
        assert_eq!(focus(Stage::Play, 1, false, true), SKIP);
        assert_eq!(focus(Stage::Play, 0, true, false), ACT);
    }

    #[test]
    fn projected_wireless_session_can_wake_only_a_pending_entry() {
        for flags in 0..=127 {
            let eligible = flags & 51 == 19;
            assert_eq!(decide(17, flags, 0, 0, 0, 349, 350), i32::from(eligible));
            assert_eq!(decide(17, flags, 0, 0, 0, 350, 350), SKIP);
            assert_eq!(decide(17, flags, 0, 0, 0, 351, 350), SKIP);
        }
        assert_eq!(decide(17, 19, 0, 0, 0, -1, 350), INVALID);
        assert_eq!(decide(17, 128, 0, 0, 0, 0, 350), INVALID);
    }

    #[test]
    fn audio_selection_and_invalid_inputs() {
        assert_eq!(frames(2, 20, 24, true), 36);
        assert_eq!(frames(2, 4, 24, true), 36);
        assert_eq!(frames(2, 21, 24, true), 24);
        assert_eq!(frames(1, 20, 24, true), 24);
        assert_eq!(frames(2, 20, 12, true), 12);
        assert_eq!(popup(ACTIVE, 116, true), ACT);
        assert_eq!(popup(ACTIVE | CALL, 116, true), SKIP);
        assert_eq!(decide(10, 6, 4, 0, 0, 0, 0), INVALID);
        assert_eq!(decide(11, 1, 1, 1, 0, -1, 0), INVALID);
        assert_eq!(decide(12, 2, 321, 0, 1, 0, 0), INVALID);
        assert_eq!(decide(14, 0, 0, 1, 0, 0, 0), INVALID);
        assert_eq!(decide(19, 0, 0, 0, 0, 0, 0), INVALID);
    }
}
