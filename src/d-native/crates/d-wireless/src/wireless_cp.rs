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

        // A new activation publishes transport facts only once. A repeat
        // must not grant a second launch, even if the first one is held.
        (25, 0..=2, -1..=2, 0..=15, 0, -1.., -1..) => {
            let flags = match activation(a, b, c, x, y) {
                Activation::RepeatedWireless => 3,
                Activation::RepeatedWired => 1,
                Activation::Resume => 4,
                Activation::New => 0,
            };
            flags
                | (match a {
                    1 => 17,
                    0 => 33,
                    _ => 1,
                } << 8)
        }
        // Never manufacture a peer from a wired or finalized session.
        (26, 0..=255, 0, 0, 0, 0, 0) => match () {
            _ if a & 7 != 0 => 0,
            _ if a & 8 != 0 => 1,
            _ if a & 16 != 0 => 2,
            _ if a & 224 == 224 => 3,
            _ => 0,
        },
        (27, 0..=7, 0, 0, 0, _, _) => i32::from(a & 3 == 0 && (x == y || a & 4 != 0)),
        // Replace only a single observable bit of an active session.
        (28, 1..=127, 2 | 4 | 8 | 64, _, 0, 0, 0) if a & 1 == 1 && (c == b || c == 0) => a & !b | c,
        (29, 0..=1, 0..=2, 0..=1, 0, 0, 0) => i32::from(a == 1 && (b != 1 || c == 1)),
        _ => -1,
    }
}

// Playback words belong to one DiPO class monitor. Admission, the
// observation-only retry and MainAudio reservation are atomic with the
// corresponding state change. A callback made for a retired generation
// must never close the next session's window.
const DONE: i32 = 1;
const ATTEMPTED: i32 = 2;
const CLOSED: i32 = 4;
const ARMED: i32 = 8;

// Every delayed task is a contender until the gate result is committed.
// Binder calls stay outside the DiPO monitor. Only the owner and the
// requested effect may submit its result. 0 means no further effect.
const SAMPLE: i32 = 11;
const FOCUS: i32 = 12;
const MAIN: i32 = 13;
const REQUEST: i32 = 14;
const CONFIRM: i32 = 15;
const PLAY: i32 = 16;
const FINISH: i32 = 17;
const PLAYING: i32 = 18;
const TEARDOWN: i32 = 19;
const HOLD: i32 = 20;
const RETRY: i32 = 1500;

pub(super) fn playback(
    event: i32,
    stage: i32,
    input: i32,
    words: &mut [i32],
    epoch: i64,
    current: i64,
) -> Option<i64> {
    let [flags, main, session, pending] = words else {
        return None;
    };
    if epoch != current || !(0..=15).contains(flags) || !(0..=127).contains(session) {
        return Some(0);
    }
    let next = match event {
        0 | 1 => {
            *flags = if event == 1 {
                DONE | ATTEMPTED | CLOSED
            } else if input == 1 {
                0
            } else {
                DONE | CLOSED
            };
            *main = 0;
            *pending = 0;
            return Some(1);
        }
        2 | 4 if matches!(stage, 0 | 2..=4) && *pending == 0 => {
            let window = play(stage, *flags, false, *session);
            match window {
                Play::Observe => *flags |= DONE,
                Play::Allow if event == 4 && stage == 0 => *flags |= ARMED,
                _ => {}
            }
            return Some(window as i64);
        }
        7 => {
            *flags |= DONE;
            *pending = 0;
            return Some(0);
        }
        10 => {
            return Some(match stage {
                1 => 1200,
                2 => 1500,
                4 | 6 => 600,
                _ => 0,
            })
        }
        _ if !matches!(stage, 2..=4) || *flags & DONE != 0 => return Some(0),
        // Option, teardown, activation, system guard, reconnect hold.
        // A blocked screen callback must not consume the activation slot.
        5 if *pending == 0 && (0..=31).contains(&input) => {
            let window = play(stage, *flags, input & 12 != 12, *session);
            if matches!(window, Play::Skip | Play::Observe) {
                return Some(0);
            }
            let stop = match () {
                _ if input & 1 == 0 => 0,
                _ if input & 2 != 0 => TEARDOWN,
                _ if matches!(window, Play::Defer) => return Some(Play::Defer as i64),
                _ if matches!(window, Play::Close) => Play::Close as i32,
                _ if input & 16 != 0 => HOLD,
                _ => SAMPLE,
            };
            if stop != SAMPLE {
                *flags |= DONE | CLOSED;
                return Some(i64::from(stop));
            }
            *flags |= ATTEMPTED | CLOSED;
            SAMPLE
        }
        _ if *pending != (stage << 5 | event) || !(SAMPLE..=FINISH).contains(&event) => {
            return Some(0)
        }
        SAMPLE => {
            if input == 1 {
                *flags |= DONE;
                *pending = 0;
                return Some(i64::from(PLAYING));
            }
            if !(-1..=2).contains(&input) {
                *flags |= DONE;
                *pending = 0;
                return Some(0);
            }
            FOCUS
        }
        FOCUS if input == 1 => MAIN,
        MAIN => match audio(true, input, false, *main != 0) {
            Audio::RequestMain => {
                *main = 1;
                REQUEST
            }
            Audio::Play => CONFIRM,
            _ => FINISH,
        },
        REQUEST => MAIN,
        CONFIRM if input == 0 => PLAY,
        FINISH => {
            *pending = 0;
            if stage == 3 || input != 0 {
                *flags |= DONE;
                return Some(0);
            }
            return Some(i64::from(RETRY));
        }
        _ => FINISH,
    };
    *pending = stage << 5 | next;
    Some(i64::from(next))
}

// DiPO's existing USB grammar. Stages 2..=4 and actions 11..=20 have
// exactly the same meaning here as in the playback state machine above.
pub(super) fn report(line: &mut d_kitkat_rt::numeric_line::Line<'_>, v: &[i32]) -> Option<()> {
    let &[event, hi, lo, stage, value] = v else { return None };
    if event == HOLD {
        return match stage {
            0 => line.add(b"cp recovery hold unknown"),
            1 => line.add(b"cp recovery hold paused"),
            3 => {
                line.add(b"cp recovery hold vehicle audio mode=")?;
                line.num(super::cp_screen::decide(119,value,0,0,0,0,0))
            }
            _ => None,
        };
    }
    let kind: &[u8] = match event {
        0 if (0..=2).contains(&stage) && (0..=3).contains(&value) => b"arm",
        1 => b"screen_en",
        4 => match (stage,value) {
            (3,_) => b"enter already_fg",
            (4,_) => b"first_frame_retry lost_screen",
            (5,_) => b"first_frame_retry fg_changed",
            (..=0,1 | 3) => b"first_frame_retry blocked",
            (..=0,2) => b"enter screen_err",
            (..=0,0) => b"enter blocked",
            _ => return None,
        },
        5 => b"enter fallback Z(0)",
        2 => b"play blocked",
        3 => b"play deferred_screen",
        TEARDOWN => b"play teardown",
        PLAYING => b"play noop_playing",
        FOCUS => b"play focus_denied",
        PLAY if matches!(value,0|1) => b"play sent",
        _ => return None,
    };
    line.add(b"cp auto ")?;
    line.add(kind)?;
    line.add(b" gen=")?;
    line.long((i64::from(hi)<<32)|i64::from(lo as u32))?;
    if event == 0 {
        line.fields(b" tr=\0 enter=\0 play=\0",&[stage,value & 1,value >> 1])?;
    } else if matches!(event, 2 | TEARDOWN | PLAYING | FOCUS | PLAY) {
        if !(2..=4).contains(&stage) { return None; }
        line.add(b" retry=")?;
        line.num(i32::from(stage == 3))?;
        if event == PLAY {
            line.add(b" main=")?;
            line.num(value)?;
        }
    }
    Some(())
}

#[cfg(test)]
#[test]
fn playback_reports_survive_the_usb_parser_without_truncating_session_or_mode() {
    let mut session = [0;4];
    assert_eq!(playback(10,6,0,&mut session,1,1),Some(600));
    for (event,stage,value,expected) in [
        (0,1,2,"cp auto arm gen=8589934591 tr=1 enter=0 play=1"),
        (1,0,0,"cp auto screen_en gen=8589934591"),
        (4,0,2,"cp auto enter screen_err gen=8589934591"),
        (4,0,3,"cp auto first_frame_retry blocked gen=8589934591"),
        (4,5,1,"cp auto first_frame_retry fg_changed gen=8589934591"),
        (4,4,1,"cp auto first_frame_retry lost_screen gen=8589934591"),
        (4,3,0,"cp auto enter already_fg gen=8589934591"),
        (5,0,0,"cp auto enter fallback Z(0) gen=8589934591"),
        (PLAY,3,1,"cp auto play sent gen=8589934591 retry=1 main=1"),
        (HOLD,3,115,"cp recovery hold vehicle audio mode=115"),
        (HOLD,3,555,"cp recovery hold vehicle audio mode=-1"),
        (HOLD,1,0,"cp recovery hold paused"),
        (HOLD,0,0,"cp recovery hold unknown"),
        (FOCUS,2,0,"cp auto play focus_denied gen=8589934591 retry=0"),
        (PLAYING,4,0,"cp auto play noop_playing gen=8589934591 retry=0"),
        (TEARDOWN,3,0,"cp auto play teardown gen=8589934591 retry=1"),
        (2,2,0,"cp auto play blocked gen=8589934591 retry=0"),
        (3,4,0,"cp auto play deferred_screen gen=8589934591"),
    ] {
        let mut row=[0;128];
        row[..5].copy_from_slice(&[event,1,-1,stage,value]);
        assert_eq!(super::owner_log::render(38,5,&mut row),Some(expected.len() as i64));
        assert!(expected.bytes().zip(&row[5..]).all(|(a,b)|i32::from(a)==*b));
    }
    for (event,stage,value) in [(PLAY,1,0),(PLAY,2,3),(4,1,0),(0,3,0),(-1,0,0)] {
        assert_eq!(report(&mut d_kitkat_rt::numeric_line::Line(&mut [0;112],0),
                          &[event,1,0,stage,value]),None);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn screen_tasks_do_not_steal_activation_and_stale_audio_never_reopens() {
        let mut s = [0; 4];
        let mut call =
            |event, stage, arg, epoch| playback(event, stage, arg, &mut s, epoch, 8).unwrap();
        assert_eq!(call(0, 0, 1, 8), 1);
        assert_eq!(call(4, 0, 0, 8), 1);
        assert_eq!(call(4, 0, 0, 8), 0);
        assert_eq!(call(5, 4, 1, 8), 3);
        assert_eq!(call(5, 2, 0, 7), 0);
        assert_eq!(call(5, 2, 13, 8), 11);
        assert_eq!(call(5, 2, 13, 8), 0);
        assert_eq!(call(11, 4, -1, 8), 0);
        assert_eq!(call(11, 2, -1, 8), 12);
        assert_eq!(call(11, 2, -1, 8), 0);
        assert_eq!(call(12, 2, 1, 8), 13);
        assert_eq!(call(13, 2, 2, 8), 14);
        assert_eq!(call(14, 2, 0, 8), 13);
        assert_eq!(call(13, 2, 2, 8), 17);
        assert_eq!(call(17, 2, 0, 8), 1500);
        assert_eq!(call(17, 2, 0, 8), 0);
        s[2] = 64;
        assert_eq!(playback(2, 3, 0, &mut s, 8, 8), Some(4));
        assert_eq!(playback(2, 3, 0, &mut s, 8, 8), Some(0));
        assert_eq!(playback(5, 3, 13, &mut s, 8, 8), Some(0));
    }
    #[test]
    fn playback_terminates_at_every_revocation_and_observes_manual_playback() {
        for stop in SAMPLE..=FINISH {
            let mut s = [0; 4];
            let mut call = |e, v| playback(e, 4, v, &mut s, 8, 8).unwrap() as i32;
            let mut action = call(5, 13);
            for (event, value) in [
                (SAMPLE, -1),
                (FOCUS, 1),
                (MAIN, 2),
                (REQUEST, 0),
                (MAIN, 1),
                (CONFIRM, 0),
                (PLAY, 0),
                (FINISH, 0),
            ] {
                assert_eq!(action, event);
                if stop == action {
                    assert_eq!(call(7, 0), 0);
                    assert_eq!(call(action, value), 0);
                    break;
                }
                action = call(action, value);
            }
        }
        for (event, expect) in [(0, 0), (1, 2), (3, 19), (29, 20), (13, 11)] {
            let mut s = [0; 4];
            assert_eq!(playback(5, 2, event, &mut s, 1, 1), Some(expect));
            if expect == 11 {
                assert_eq!(playback(11, 2, 1, &mut s, 1, 1), Some(18));
            }
            assert_ne!(s[0] & CLOSED, 0);
        }
    }

    #[test]
    fn new_activation_and_repeated_wireless_have_different_launch_rights() {
        assert_eq!(decide(25, 1, 1, 3, 0, 9, 9), 17 << 8 | 3);
        assert_eq!(decide(25, 0, 0, 3, 0, 9, 9), 33 << 8 | 1);
        assert_eq!(decide(25, 1, -1, 8, 0, 9, 8), 17 << 8 | 4);
        assert_eq!(decide(25, 1, -1, 12, 0, 9, 8), 17 << 8);
        assert_eq!(decide(26, 0xf8, 0, 0, 0, 0, 0), 1);
        assert_eq!(decide(26, 0xf0, 0, 0, 0, 0, 0), 2);
        assert_eq!(decide(26, 0xe0, 0, 0, 0, 0, 0), 3);
        for unavailable in [1, 2, 4] {
            assert_eq!(decide(26, 0xf8 | unavailable, 0, 0, 0, 0, 0), 0);
        }
        for mask in [2, 4, 8, 64] {
            assert_eq!(decide(28, 127, mask, 0, 0, 0, 0), 127 ^ mask);
            assert_eq!(decide(28, 0, mask, mask, 0, 0, 0), -1);
        }
        assert_eq!(decide(29, 1, 1, 0, 0, 0, 0), 0);
        assert_eq!(decide(29, 1, 0, 0, 0, 0, 0), 1);
        assert_eq!(decide(29, 0, 0, 1, 0, 0, 0), 0);
    }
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
