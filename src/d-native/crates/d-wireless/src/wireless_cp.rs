// SPDX-License-Identifier: GPL-3.0-or-later
//! CarPlay 자동 진입·재생 정책. 서비스와 기기 객체는 DiPO에 남고 동일성만 전달된다.

#[repr(i32)]
enum Activation {
    New = 1,
    RepeatedWireless,
    RepeatedWired,
    Resume,
}

fn activation(transport: i32, previous: i32, flags: i32, now: i64, old: i64) -> Activation {
    let same_service = flags & 1 != 0;
    let same_owner = flags & 2 != 0;
    let selected = flags & 4 != 0;
    let resume_matches = flags & 8 != 0;
    if same_service && same_owner && transport == previous && now >= 0 && now == old {
        if transport == 1 {
            Activation::RepeatedWireless
        } else {
            Activation::RepeatedWired
        }
    } else if transport == 1 && !selected && resume_matches {
        Activation::Resume
    } else {
        Activation::New
    }
}

fn live(wireless: bool, service: bool, owner: bool, task: bool, now: i64, armed: i64) -> bool {
    service && task && (!wireless || (owner && now >= 0 && now == armed))
}

#[repr(i32)]
enum Play {
    Skip,
    Allow,
    Close,
    Defer,
    Observe,
}

// 단계 0은 화면 알림을 받을 때, 2·3·4는 각각 활성화, 재시도, 화면 예약을 실행할 때다.
fn play(stage: i32, flags: i32, blocked: bool, session: i32) -> Play {
    let done = flags & 1 != 0;
    let attempted = flags & 2 != 0;
    let closed = flags & 4 != 0;
    let armed = flags & 8 != 0;
    if done || (stage == 3) != attempted || (stage != 3 && closed) || (stage == 0 && armed) {
        Play::Skip
    } else if stage == 3 && session & (8 | 64) != 0 {
        // PLAYING or REQUESTED: a subsequent pause must not reclaim focus or send another Play.
        // Keep the existing retry for a denied focus or an unfinished MainAudio handoff.
        Play::Observe
    } else if !blocked {
        Play::Allow
    } else if stage == 4 {
        // 이른 화면 알림이 막혀도 활성화 시점의 1,500 ms 예약은 그대로 둔다.
        Play::Defer
    } else {
        Play::Close
    }
}

#[repr(i32)]
enum Audio {
    Wait,
    Focus,
    RequestMain,
    Play,
    AlreadyPlaying,
}

fn audio(focused: bool, main: i32, playing: bool, requested: bool) -> Audio {
    if main == 1 && playing {
        Audio::AlreadyPlaying
    } else if !focused {
        Audio::Focus
    } else if main == 2 && !requested {
        Audio::RequestMain
    } else if main == 1 {
        Audio::Play
    } else {
        Audio::Wait
    }
}

#[repr(i32)]
enum Frame {
    Cancel,
    Wait,
    Ready,
}

fn first_frame(flags: i32, stream: i32) -> Frame {
    match flags {
        -1..=1 => Frame::Wait,
        3 if stream > 0 => Frame::Ready,
        _ => Frame::Cancel,
    }
}

pub(crate) fn decide(op: i32, a: i32, b: i32, c: i32, d: i32, x: i64, y: i64) -> i32 {
    match (op, a, b, c, d, x, y) {
        (20, 0..=2, -1..=2, 0..=15, 0, -1.., -1..) => activation(a, b, c, x, y) as i32,
        (21, 0..=2, 0..=1, 0..=1, 0..=1, -1.., -1..) => {
            i32::from(live(a == 1, b == 1, c == 1, d == 1, x, y))
        }
        (22, 0 | 2..=4, 0..=15, 0..=1, 0..=127, 0, 0) => play(a, b, c == 1, d) as i32,
        (23, 0..=1, -1..=2, 0..=1, 0..=1, 0, 0) => audio(a == 1, b, c == 1, d == 1) as i32,
        (24, -1..=32, 0.., 0, 0, 0, 0) => first_frame(a, b) as i32,
        _ => -1,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn generations_and_same_phone_reselection() {
        assert_eq!(decide(20, 1, 1, 3, 0, 8, 8), 2);
        assert_eq!(decide(20, 1, 1, 1, 0, 8, 8), 1);
        assert_eq!(decide(20, 1, 1, 3, 0, 9, 8), 1);
        assert_eq!(decide(20, 0, 0, 3, 0, 3, 3), 3);
        assert_eq!(decide(20, 1, -1, 8, 0, 4, -1), 4);
        assert_eq!(decide(20, 1, -1, 12, 0, 4, -1), 1);
        assert_eq!(decide(21, 1, 1, 1, 1, 8, 8), 1);
        for (svc, owner, task, now) in [(0, 1, 1, 8), (1, 0, 1, 8), (1, 1, 0, 8), (1, 1, 1, 10)] {
            assert_eq!(decide(21, 1, svc, owner, task, now, 8), 0);
        }
    }

    #[test]
    fn activation_window_and_main_audio() {
        assert_eq!(decide(22, 0, 8, 0, 0, 0, 0), 0);
        assert_eq!(decide(22, 4, 8, 1, 0, 0, 0), 3);
        assert_eq!(decide(22, 2, 8, 1, 0, 0, 0), 2);
        assert_eq!(decide(22, 2, 6, 0, 0, 0, 0), 0);
        assert_eq!(decide(22, 3, 6, 0, 0, 0, 0), 1);
        for observed in [8, 64, 72] {
            assert_eq!(decide(22, 3, 6, 0, 17 | observed, 0, 0), 4);
            assert_eq!(decide(22, 3, 7, 0, 17 | observed, 0, 0), 0);
        }
        assert_eq!(decide(22, 3, 6, 0, 21, 0, 0), 1);
        assert_eq!(decide(22, 3, 6, 0, 128, 0, 0), -1);
        assert_eq!(decide(23, 0, 1, 1, 0, 0, 0), 4);
        assert_eq!(decide(23, 0, -1, 0, 0, 0, 0), 1);
        assert_eq!(decide(23, 1, 2, 0, 0, 0, 0), 2);
        assert_eq!(decide(23, 1, 2, 0, 1, 0, 0), 0);
        assert_eq!(decide(23, 1, 1, 0, 1, 0, 0), 3);
    }

    #[test]
    fn screen_ready_requires_a_decoded_stream() {
        for flags in [-1, 0, 1] {
            assert_eq!(decide(24, flags, 0, 0, 0, 0, 0), 1);
        }
        for flags in [15, 31, 32] {
            assert_eq!(decide(24, flags, 2, 0, 0, 0, 0), 0);
        }
        assert_eq!(decide(24, 3, 0, 0, 0, 0, 0), 0);
        assert_eq!(decide(24, 3, 1, 0, 0, 0, 0), 2);
        assert_eq!(decide(24, 3, -1, 0, 0, 0, 0), -1);
        assert_eq!(decide(20, 1, 1, 16, 0, 8, 8), -1);
        assert_eq!(decide(22, 1, 0, 0, 0, 0, 0), -1);
        assert_eq!(decide(23, 1, 3, 0, 1, 0, 0), -1);
        assert_eq!(decide(21, 1, 1, 1, 2, 8, 8), -1);
    }
}
