// SPDX-License-Identifier: GPL-3.0-or-later
//! Wireless CarPlay 0x4301 request window. Each theme worker holds one record
//! under its own monitor. No session identity, address or file is retained here.
use super::hub;

const FORGET: i64 = 1;
const PREPARE: i64 = 2;
const VERIFY_SETUP: i64 = 4;
const EVALUATE: i64 = 8;

fn join(lo: i32, hi: i32) -> i64 {
    (i64::from(hi) << 32) | i64::from(lo as u32)
}

fn due(now: i64, then: i64, delay: i64) -> bool {
    then >= 0 && (now < then || now.saturating_sub(then) >= delay)
}

// Request IDs are positive. Zero first/next marks an empty slot. The next
// request keeps the timestamp and ignition cycle of its first observation.
#[inline(never)]
pub(crate) fn update(
    event: i32,
    tx: i32,
    flags: i32,
    words: &mut [i32],
    now: i64,
    live: i64,
) -> Option<i64> {
    let [max, ack, first, last, next, disconnect, power, pending_power, lo, hi, flo, fhi, nlo, nhi, settling] =
        words
    else {
        return None;
    };
    let active = *first > 0;
    let session = live & 1 != 0;
    let opened = live & 2 != 0;
    let mut effects = 0;
    let mut begin = None;
    let mut finish = false;
    let mut arm = false;
    let start = join(*lo, *hi);
    match event {
        // Consume all observations, including the final on-disk request.
        1 => {
            *max = (*max).max(tx);
            *ack = *max;
            finish = true;
        }
        2 if active => {
            arm = true;
            if tx == 1 {
                *disconnect = 1;
            }
        }
        3 if tx > 0 => {
            let increased = tx > *max;
            *max = (*max).max(tx);
            if session {
                *ack = *max;
                finish = true;
            } else if *max > *ack && (increased || flags == 1) {
                let cycle = hub::power_cycle();
                let previous = if *next == 0 { *power } else { *pending_power };
                if !active || (increased && hub::interrupted(previous, cycle)) {
                    *ack = (*ack).max(*next);
                    finish = active;
                    begin = Some((*max, now, if cycle == -1 { 0 } else { cycle }));
                } else if *max > *last {
                    if *settling != 0 || (!opened && due(now, start, 6_000)) {
                        if *max > *next {
                            if *next == 0 {
                                *nlo = now as i32;
                                *nhi = (now >> 32) as i32;
                                *pending_power = if cycle == -1 { 0 } else { cycle };
                            }
                            *next = *max;
                        }
                        arm = true;
                    } else {
                        *last = *max;
                    }
                }
            }
        }
        4 if active => {
            if *settling == 0 {
                if !opened && due(now, start, 10_000) {
                    return Some(VERIFY_SETUP);
                }
            } else if due(now, join(*flo, *fhi), 250) {
                if session {
                    *ack = *max;
                    finish = true;
                } else if *next == 0 && opened {
                    *settling = 0;
                } else {
                    return Some(EVALUATE);
                }
            }
        }
        // Commit the observed SETUP/strike outcome. A tripped guard consumes
        // queued attempts. A later attempt starts with its original deadline.
        5 if active => {
            if flags == 1 {
                *ack = *max;
            } else if flags == 0 && *next > (*ack).max(*last) {
                begin = Some((*next, join(*nlo, *nhi), *pending_power));
            }
            finish = true;
        }
        2..=5 => (),
        _ => return None,
    }
    if arm && *settling == 0 {
        *flo = now as i32;
        *fhi = (now >> 32) as i32;
        *settling = 1;
    }
    if finish {
        *ack = (*ack).max(*last);
        *first = 0;
        *last = 0;
        *next = 0;
        *settling = 0;
        *disconnect = 0;
        if active {
            effects |= FORGET;
        }
    }
    if let Some((id, at, cycle)) = begin {
        *first = id;
        *last = id;
        *lo = at as i32;
        *hi = (at >> 32) as i32;
        *power = cycle;
        effects |= PREPARE;
    }
    Some(effects)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn exact_windows_and_replacement_above_32_bit_time() {
        let mut r = [0; 15];
        let t = (1_i64 << 33) - 4;
        assert_eq!(update(3, 1, 1, &mut r, t, 0), Some(PREPARE));
        assert_eq!(update(3, 2, 1, &mut r, t + 5999, 0), Some(0));
        assert_eq!(update(3, 3, 1, &mut r, t + 6000, 0), Some(0));
        assert_eq!(update(4, 0, 0, &mut r, t + 6249, 0), Some(0));
        assert_eq!(update(4, 0, 0, &mut r, t + 6250, 0), Some(EVALUATE));
        assert_eq!(update(5, 0, 0, &mut r, t + 6250, 0), Some(FORGET | PREPARE));
        assert_eq!(&r[..5], &[3, 2, 3, 3, 0]);
        assert_eq!(update(4, 0, 0, &mut r, t + 15999, 0), Some(0));
        assert_eq!(update(4, 0, 0, &mut r, t + 16000, 0), Some(VERIFY_SETUP));
        assert_eq!(update(4, 0, 0, &mut r, t + 16000, 2), Some(0));
        assert_eq!(update(1, 0, 0, &mut r, t + 16000, 0), Some(FORGET));
        assert_eq!(&r[..5], &[3, 3, 0, 0, 0]);
    }
}
