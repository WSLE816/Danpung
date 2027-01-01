// SPDX-License-Identifier: GPL-3.0-or-later
//! Keep the two telephony subscriptions independent and bind partial
//! success to one iAP2 Binder. A later media title stops the slow retries.
//! One opaque row per Android Runnable. Never accept an out-of-order result.
use super::decide;

const LIVE: i32 = 1;
const SAME: i32 = 2;
const KNOWN: i32 = 4;
const TITLE: i32 = 8;
const CLIENT: i32 = 16;
const STATE: i32 = 8;
const UPDATES: i32 = 9;
const FINISHED: i32 = 10;
const MUSIC: i32 = 11;
const DROPPED: i32 = 5;

pub(crate) fn update(
    channel: i32,
    event: i32,
    facts: i32,
    words: &mut [i32],
    value: i64,
) -> Option<i64> {
    let [attempt, held, first, second, waiting] = words else {
        return None;
    };
    if !matches!(channel, 1 | 2)
        || !matches!(event, 0 | STATE..=MUSIC)
        || *waiting != event
        || !(1..=3).contains(attempt)
        || !(0..=31).contains(&facts)
        || !(0..=3).contains(held)
        || !(-1..=3).contains(&value)
    {
        return None;
    }
    let mut reply = value as i32;
    if event == 0 {
        *first = -1;
        *second = -1;
        if facts & KNOWN == 0 {
            *held = 0;
        }
    }
    let live = facts & LIVE != 0;
    let same = facts & SAME != 0;
    let have_title = facts & TITLE != 0;
    let action = match (channel, event) {
        (1, 0) if !live || *held == 3 => DROPPED,
        (1, 0) if *held & 1 == 0 => STATE,
        (1, 0) => {
            *first = 1;
            UPDATES
        }
        (2, 0) if !live => DROPPED,
        (2, 0) if have_title => 7,
        (2, 0) => FINISHED,
        (1, STATE) if !live => {
            *first = reply;
            DROPPED
        }
        (1, STATE) if same && *held & 2 == 0 => {
            *first = reply;
            UPDATES
        }
        (2, FINISHED) if !live || have_title => DROPPED,
        (2, FINISHED) if same && reply != 1 => {
            *second = reply;
            MUSIC
        }
        (1, STATE | UPDATES) | (2, FINISHED | MUSIC) => {
            if !same {
                reply = 2;
            }
            if channel == 1 {
                if event == STATE {
                    *first = reply;
                    *second = 1;
                } else {
                    *second = reply;
                }
                if !same {
                    *first = 2;
                    *second = 2;
                }
                *held = i32::from(*first == 1) | (i32::from(*second == 1) << 1);
            } else if event == FINISHED {
                *first = if same { 4 } else { 2 };
                *second = reply;
            } else {
                *first = reply;
            }
            let ok = if channel == 1 {
                *held == 3
            } else {
                *first == 1
            };
            let permit =
                i32::from(live) | (i32::from(ok) << 1) | (i32::from(facts & CLIENT != 0) << 2);
            decide(135, channel, *attempt, permit, 0, 0, 0)
        }
        _ => return None,
    };
    *waiting = match action {
        STATE..=MUSIC => action,
        _ if action > 255 => {
            *attempt = attempt.saturating_add(1);
            0
        }
        _ => -1,
    };
    Some(i64::from(action))
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn incomplete_call_registration_follows_only_the_current_binder() {
        let mut s = [1, 0, -1, -1, 0];
        assert_eq!(update(1, 0, 3, &mut s, 0), Some(8));
        assert_eq!(update(1, 9, 3, &mut s, 1), None);
        assert_eq!(update(1, 8, 3, &mut s, 1), Some(9));
        assert_eq!(update(1, 9, 3, &mut s, 0), Some((500 << 8) | 2));
        assert_eq!(s, [2, 1, 1, 0, 0]);
        assert_eq!(update(1, 0, 7, &mut s, 0), Some(9));
        assert_eq!(update(1, 9, 1, &mut s, 1), Some((500 << 8) | 2));
        assert_eq!(s, [3, 0, 2, 2, 0]);
        assert_eq!(update(1, 0, 3, &mut s, 0), Some(8));
        assert_eq!(update(1, 8, 3, &mut s, 1), Some(9));
        assert_eq!(update(1, 9, 3, &mut s, 1), Some(3));
        assert_eq!(update(1, 0, 3, &mut s, 0), None);
    }
    #[test]
    fn old_activation_and_late_title_cannot_start_a_second_subscription() {
        let mut s = [1, 0, -1, -1, 0];
        assert_eq!(update(2, 0, 3, &mut s, 0), Some(10));
        assert_eq!(update(2, 10, 11, &mut s, 0), Some(5));
        let mut s = [1, 0, -1, -1, 0];
        assert_eq!(update(2, 0, 3, &mut s, 0), Some(10));
        assert_eq!(update(2, 10, 3, &mut s, -1), Some(11));
        assert_eq!(update(2, 11, 3, &mut s, 1), Some((5000 << 8) | 3));
        assert_eq!(update(2, 0, 11, &mut s, 0), Some(7));
        let mut s = [1, 0, -1, -1, 0];
        assert_eq!(update(1, 0, 3, &mut s, 0), Some(8));
        assert_eq!(update(1, 8, 2, &mut s, 1), Some(5));
    }
}
