// SPDX-License-Identifier: GPL-3.0-or-later
//! Standard cluster symbols, AR range, held scale and paired trap output.
//! Each JVM owns its history under the display monitor. The JNI call
//! operates on a copy and never calls back into Android while deciding.
const AA: i32 = 1;
const CP: i32 = 2;
const GAUGE: i32 = 3;
const TRAP: i32 = 4;
const DISTANCE: i32 = 6;
const LEVEL: i32 = 7;
const FOCUS: i32 = 8;
const CONFIG: i32 = 9;
const HOLD_MS: i64 = 600_000;
const RISE: i32 = 50;
const MAX_SEQUENCE: i32 = 99_999_999;
const MAX_TENTHS: i32 = 327_679;
const MAX_HUD: i32 = 40_959;

type Output = [i32; 4];

pub(super) fn level(meters: i32, scale: i32, trap: bool) -> i32 {
    if meters < i32::from(trap) || scale <= 0 {
        return 0;
    }
    let step = if meters >= scale {
        9
    } else {
        meters.wrapping_mul(10).checked_div(scale).unwrap_or(0)
    };
    if trap {
        step.min(9).wrapping_add(1).wrapping_mul(10)
    } else {
        step.clamp(1, 9).wrapping_mul(10)
    }
}

pub(super) fn arrival(side: i32) -> i32 {
    match side {
        2 => 113,
        1 => 114,
        _ => 112,
    }
}

#[inline(never)]
fn output(shape: i32, angle: i32, bar: i32) -> Output {
    [shape, angle, bar, if shape < 64 { 0 } else { 65535 }]
}

pub(super) fn ar_type(kind: i32) -> bool {
    matches!(kind, 13 | 17 | 18 | 25 | 31..=33)
}

pub(super) fn slight_exit(event: i32, kind: i32) -> bool {
    event == 3 && matches!(kind, 21 | 22)
}
pub(super) fn exit_icon(icon: i32) -> i32 {
    match icon {
        0x42 => 0x51,
        0x47 => 0x52,
        x => x,
    }
}

struct Request {
    mode: i32,
    step: i32,
    kind: i32,
    side: i32,
    icon: i32,
    angle: i32,
    meters: i32,
    detail: i32,
    scale: i32,
}

fn destination(mode: i32, kind: i32, side: i32) -> Option<i32> {
    match (mode, kind) {
        (AA, 19) => Some(arrival(side)),
        (CP, 112..=114) => Some(kind),
        _ => None,
    }
}

impl Request {
    fn stock(&self, shape: i32, angle: i32, icon: i32, window: i32) -> Output {
        if shape == 3 || (112..=114).contains(&shape) && (0..20).contains(&self.meters) {
            return output(3, 0, 0);
        }
        if (112..=114).contains(&shape) {
            return output(shape, 0, 0);
        }
        if !(0..=window).contains(&self.meters) {
            return output(icon, self.angle, 0);
        }
        output(
            shape,
            angle.rem_euclid(360),
            level(self.meters, self.scale, false),
        )
    }

    fn display(&self, window: i32) -> Output {
        if self.mode == CP {
            return self.stock(self.kind, self.side, self.icon, window);
        }
        let near = (0..=window).contains(&self.meters);
        let bar = if near {
            level(self.meters, self.scale, false)
        } else {
            0
        };
        if self.mode == GAUGE {
            return [self.kind, self.side, bar, self.detail];
        }
        if self.kind == 19 {
            return self.stock(arrival(self.side), 0, self.icon, window);
        }
        let (event, icon) = if slight_exit(self.kind, self.detail) {
            (8, exit_icon(self.icon))
        } else {
            (self.kind, self.icon)
        };
        if !near {
            return output(icon, self.angle, 0);
        }
        let right = self.side == 2;
        let directed = matches!(self.side, 1 | 2);
        let degrees = if right { 90 } else { 270 };
        let (shape, angle) = match event {
            14 if self.detail == 1 || self.meters == 0 => return output(icon, self.angle, 0),
            14 | 10 => (13, 0),
            2 => (13, if directed { degrees } else { 0 }),
            3 | 7 if directed => (13, if right { 45 } else { 315 }),
            7 => (13, 0),
            4 if directed => (13, degrees),
            5 if directed => (13, if right { 135 } else { 225 }),
            6 => (31, degrees),
            9 if directed => (25, degrees),
            8 if directed => (if right { 17 } else { 18 }, degrees),
            12 | 13 => (
                if matches!(icon, 33 | 0xc0..=0xca) {
                    33
                } else {
                    32
                },
                self.angle,
            ),
            _ => return output(icon, self.angle, bar),
        };
        self.stock(shape, angle, icon, window)
    }

    // The same explicit-arrival lease is used by AA and CP. A destination
    // close to the receiver remains a destination until a real Arrived update.
    fn destination(&self, flags: i32) -> Option<i32> {
        if flags & 4 == 0 {
            return None;
        }
        destination(self.mode, self.kind, self.side)
    }

    fn decide(&self, memory: &mut [i32], flags: i32, now: i64, stood: i64) -> Option<Output> {
        let [held, step, shape, direction, icon, minimum, active_scale, lo, hi, marked, kind, tbt, trap, kept] =
            memory
        else {
            return None;
        };
        if let Some(shape) = self.destination(flags) {
            *held = 0;
            return Some(output(shape, 0, 0));
        }
        let mut result = self.display(self.scale);
        if flags & 1 == 0 {
            return Some(result);
        }
        let wide = self.display(i32::MAX);
        // Keep this DSO import-free on ARM. Array equality otherwise
        // lowers to libc memcmp for the four-word display.
        let difference = wide
            .iter()
            .zip(self.display(-1))
            .fold(0i32, |bits, (a, b)| bits | (a ^ b));
        let visible = self.meters >= 0 && difference != 0;
        let stamp = (i64::from(*hi) << 32) | i64::from(*lo as u32);
        let same = *held != 0
            && *step == self.step
            && *shape == wide[0]
            && *direction == wide[1]
            && *icon == self.icon
            && self.meters <= minimum.saturating_add(RISE)
            && (0..=HOLD_MS.saturating_add(stood)).contains(&now.saturating_sub(stamp));
        let mut scale = self.scale;
        if !visible || !same && self.meters > scale {
            *held = 0;
        } else {
            if !same {
                *step = self.step;
                *shape = wide[0];
                *direction = wide[1];
                *icon = self.icon;
                *minimum = self.meters;
                *held = 1;
            } else {
                *minimum = self.meters.min(*minimum);
            }
            *lo = now as i32;
            *hi = (now >> 32) as i32;
            if flags & 2 == 0 {
                *active_scale = 0;
            } else if !same || *active_scale == 0 {
                *active_scale = scale;
            }
            if self.meters > scale {
                result = wide;
                *kept = if *kept >= MAX_SEQUENCE {
                    1
                } else {
                    kept.wrapping_add(1)
                };
            }
            if *active_scale > 0 {
                scale = *active_scale;
                if result[2] > 0 {
                    result[2] = level(self.meters, scale, false);
                }
            }
        }
        *kind = result[0];
        *tbt = result[2];
        *trap = if *tbt > 0 {
            level(self.meters, scale, true)
        } else {
            0
        };
        *marked = 1;
        Some(result)
    }
}

fn bound(v: i32, fallback: i32, speed: bool) -> i32 {
    let valid = if speed {
        (0..=200).contains(&v) && v % 5 == 0
    } else {
        (50..=1000).contains(&v) && v % 10 == 0
    };
    if valid {
        v
    } else {
        fallback
    }
}
fn interpolate(kmh: i32, low: i32, a: i32, high: i32, b: i32) -> i32 {
    if kmh <= low {
        return a;
    }
    if kmh >= high {
        return b;
    }
    // The caller has validated 0 <= low < high <= 200 and the 10 m grid.
    let span = high.wrapping_sub(low);
    let total = a
        .wrapping_mul(span)
        .wrapping_add(b.wrapping_sub(a).wrapping_mul(kmh.wrapping_sub(low)));
    let denom = span.wrapping_mul(20);
    if denom <= 0 {
        return a;
    }
    total
        .wrapping_mul(2)
        .wrapping_add(span.wrapping_mul(10))
        .checked_div(denom)
        .unwrap_or(0)
        .wrapping_mul(10)
        .clamp(50, 1000)
}

pub(super) fn pick(cfg: &[i32; 9], speed: i32, now: i64, at: i64) -> [i32; 3] {
    let [enabled, fixed, low, a, high, b, ..] = *cfg;
    let low = bound(low, 30, true);
    let high = bound(high, 80, true);
    let (mode, range, reading) = if enabled != 1 || low >= high {
        (0, bound(fixed, 350, false), -1)
    } else {
        let a = bound(a, 300, false);
        let b = bound(b, 1000, false);
        let win = interpolate(speed, low, a, high, b);
        if !(0..511).contains(&speed) || !(0..=5000).contains(&now.saturating_sub(at)) {
            (2, win, -1)
        } else {
            (1, win, speed)
        }
    };
    [mode, range, reading]
}

// Preserve all intermediate binary32 roundings of the KitKat API.
pub(super) fn distance(v: &mut [i32]) -> Option<i32> {
    let [raw, unit, rounded, hud] = v else {
        return None;
    };
    let value = f32::from_bits(*raw as u32);
    let meters = if *unit == 1 { value * 1000.0 } else { value };
    if !matches!(*unit, 0 | 1) || !(meters > 0.0 && meters < 32_767_950.0) {
        *raw = (-1.0_f32).to_bits() as i32;
        *hud = -1;
        return Some(0);
    }
    *raw = meters.to_bits() as i32;
    *hud = -1;
    if meters >= 1000.0 {
        let n = (meters / 100.0 + 0.5) as i32;
        *hud = n.min(MAX_HUD);
        if n > MAX_TENTHS {
            return Some(0);
        }
        *unit = 1;
        *rounded = n;
        return Some(1);
    }
    if *rounded == 0 {
        if *unit != 0 || value <= 999.0 {
            return Some(0);
        }
        *rounded = 999;
        return Some(1);
    }
    let dm = (meters * 10.0 + 0.5) as i32;
    if dm <= 0 {
        return Some(0);
    }
    *unit = i32::from(dm >= 9500);
    *rounded = if dm >= 9500 {
        dm.wrapping_add(500) / 1000
    } else if dm >= 3000 {
        (dm.wrapping_add(500) / 1000).wrapping_mul(100)
    } else {
        (dm.wrapping_add(50) / 100).wrapping_mul(10)
    };
    Some(1)
}

// The manager string and optional change-only diagnostic must describe
// the same sampling decision. [0..3] is the previous logged tuple.
fn publish(v: &mut [i32], now: i64, generation: i64) -> Option<i32> {
    if now < 0 {
        return None;
    }
    let (state, tail) = v.split_at_mut_checked(30)?;
    let [old_mode, old_window, old_generation, on, mode, win, speed, ..] = state else {
        return None;
    };
    if !(0..=2).contains(&*mode)
        || !(50..=1000).contains(&*win)
        || !(-1..=510).contains(&*speed)
        || !matches!(*on, 0 | 1)
    {
        return None;
    }
    let generation = i32::try_from(generation).ok()?;
    let mut bytes = [0u8; 120];
    let mut row = d_kitkat_rt::numeric_line::Line(&mut bytes, 0);
    row.add(b"v1;")?;
    // Format uptime seconds without pulling a 64-bit division runtime into
    // the freestanding ARM library. Drop the final three decimal ms digits.
    if now < 1000 {
        row.add(b"0")?;
    } else {
        row.long(now)?;
        row.1 = row.1.checked_sub(3)?;
    }
    row.fields(b";\0;\0;\0", &[*mode, *speed, *win])?;
    if *on == 1 && (*old_mode != *mode || *old_window != *win || *old_generation != generation) {
        row.fields(b"\narwin v=1 mode=\0 kmh=\0 win=\0", &[*mode, *speed, *win])?;
        *old_mode = *mode;
        *old_window = *win;
        *old_generation = generation;
    }
    row.pack(tail)
}

fn display_units(v: &mut [i32], hud: bool) -> Option<i32> {
    let mut row: [i32; 4] = (&*v).try_into().ok()?;
    let valid = distance(&mut row)?;
    let [_meters, unit, n, tenths] = row;
    if hud {
        if tenths < 0 {
            return Some(0);
        }
        v.first_chunk_mut::<3>()?
            .copy_from_slice(&[1, tenths % 10, tenths / 10]);
    } else if valid == 1 {
        let shown = if unit == 1 { n as f32 / 10.0 } else { n as f32 };
        *v.first_chunk_mut::<2>()? = [shown.to_bits() as i32, unit];
    } else {
        return Some(0);
    }
    Some(1)
}

fn focus_window(kmh: i32) -> i32 {
    if !(0..511).contains(&kmh) {
        80
    } else {
        (kmh.wrapping_mul(20).wrapping_add(8) / 9).clamp(30, 500)
    }
}

fn focus(v: &mut [i32]) -> Option<i32> {
    let &[kind, dir, raw, kmh, has_focus, old_type, old_dir, old_meters, event, aa_type, unit] =
        &*v
    else {
        return None;
    };
    let mut point = [raw, unit, 0, -1];
    if f32::from_bits(raw as u32) == 0.0 && matches!(unit, 0 | 1) {
        point[0] = 0;
    } else {
        distance(&mut point)?;
    }
    *v.get_mut(5..)?.first_chunk_mut::<3>()? = [kind, dir, point[0]];
    let m = f32::from_bits(point[0] as u32);
    let d = f32::from_bits(dir as u32);
    let arrived = kind == 3 || (112..=114).contains(&kind) && (0.0..=60.0).contains(&m);
    let turning = ar_type(kind) && (kind != 13 || d != 0.0)
        || matches!(kind, 66 | 71 | 173 | 174)
        || matches!(kind, 81 | 82) && slight_exit(event, aa_type);
    let stopped = kmh == 0
        && has_focus != 0
        && kind == old_type
        && d == f32::from_bits(old_dir as u32)
        && m <= f32::from_bits(old_meters as u32) + 10.0;
    Some(i32::from(
        arrived || turning && m >= 0.0 && (m <= focus_window(kmh) as f32 || stopped),
    ))
}

// Experimental HUD-only projection. 173/174 also represent on-ramps
// and keep-left/right, so icon equality alone is insufficient evidence.
fn hud(v: &mut [i32], compatible: i64) -> Option<i32> {
    let [icon, event, side, angle, exit] = v else {
        return None;
    };
    if compatible == 2 {
        // Authenticated CarPlay main receipt: icon, type, shape, direction.
        *icon = match (*icon, *event, *side, *angle) {
            (174, 52, 25, 270) => 71,
            (173, 53, 25, 90) => 66,
            _ => *icon,
        };
        return Some(1);
    }
    if compatible == 1 && *event == 9 {
        *icon = match (*icon, *side) {
            (174, 1) => 71,
            (173, 2) => 66,
            _ => *icon,
        };
    }
    let mut ev = *event;
    if ev == 19 {
        *icon = arrival(*side)
    }
    // Zero represents *no* previous exit. Two absent sides are not a match.
    if ev == 3 && matches!(*side, 1 | 2) && *side == *exit {
        *icon = exit_icon(*icon);
        ev = 8
    }
    // AX1 keeps the factory HUD variant. Other panels use the main icon.
    *event = match (ev, *side, *icon, *angle) {
        (7, 2, 0xad, 30) => 0xa1,
        (7, 1, 0xae, 330) => 0xa2,
        (8, 2, 0x51, 30) => 0xa4,
        (8, 1, 0x52, 330) => 0xa5,
        _ => *icon,
    };
    Some(1)
}

pub(super) fn dispatch(op: i32, v: &mut [i32], now: i64, aux: i64) -> Option<i32> {
    match op {
        AA | CP | GAUGE => {
            let (data, mem) = v.split_at_mut_checked(9)?;
            let &[kind, side, icon, angle, meters, detail, scale, step, flags] = &*data else {
                return None;
            };
            let request = Request {
                mode: op,
                step,
                kind,
                side,
                icon,
                angle,
                meters,
                detail,
                scale,
            };
            let output = request.decide(mem, flags, now, aux)?;
            for (dst, word) in data.iter_mut().zip(output) {
                *dst = word;
            }
            Some(if request.destination(flags).is_some() {
                2
            } else {
                1
            })
        }
        TRAP => {
            let [shape, bar, _, _, _, _, _, _, _, _, _, _, _, _, _, _, _, _, marked, kind, tbt, trap, _] =
                v
            else {
                return None;
            };
            let paired = *marked != 0 && *shape == *kind && *bar == *tbt;
            if *bar > 0 {
                *marked = 0;
                if paired {
                    *bar = *trap;
                }
            }
            Some(1)
        }
        70 => hud(v, aux),
        215 if v.is_empty() => Some(i32::from(
            destination(now.try_into().ok()?, aux.try_into().ok()?, 0).is_some(),
        )),
        125 => {
            let [component, index] = v else { return None };
            let id = u16::try_from(*component).ok()?;
            let step = u16::try_from(*index).ok()?;
            // The hold compares opaque bits. Keep bit 15 of the iAP2 component.
            // Reserve zero for an unaddressed (or all-ones) junction.
            *component = ((i32::from(id) << 16) | i32::from(step)).wrapping_add(1);
            Some(1)
        }
        71 if v.len() == 6 => {
            let [event, side, kind, prior, direction, meters] = v else {
                return None;
            };
            if *event != *prior || *side != *direction {
                *meters = -1;
            }
            *direction = if matches!(*side, 1 | 2) && slight_exit(*event, *kind) {
                *side
            } else {
                0
            };
            Some(1)
        }
        71 => {
            let [event, kind, icon] = v else { return None };
            if !slight_exit(*event, *kind) {
                return Some(0);
            }
            *icon = exit_icon(*icon);
            Some(1)
        }
        DISTANCE => distance(v),
        197 => publish(v, now, aux),
        198..=199 => display_units(v, op == 199),
        LEVEL => match *v {
            [meters, scale, which] => Some(level(meters, scale, which != 0)),
            [kmh] => Some(focus_window(kmh)),
            _ => None,
        },
        FOCUS => focus(v),
        CONFIG => {
            let [enabled, _, low, _, high, _, round, focus, popup] = v else {
                return None;
            };
            *enabled = i32::from(*enabled == 1 && bound(*low, 30, true) < bound(*high, 80, true));
            *round = i32::from(*round == 1);
            *focus = i32::from(*focus == 1 && *popup == 1);
            Some(1)
        }
        _ => None,
    }
}

#[cfg(test)]
#[allow(clippy::indexing_slicing)]
mod tests {
    use super::*;

    #[test]
    fn explicit_destination_never_promotes_a_close_distance_into_arrival() {
        for (path, symbol, expected) in [
            (AA, 19, 113),
            (CP, 112, 112),
            (CP, 113, 113),
            (CP, 114, 114),
        ] {
            for distance in [0, 1, 19, 20, 21, 60] {
                for flags in [1, 5] {
                    let mut state = [0; 23];
                    state[..10].copy_from_slice(&[symbol, 2, 67, 0, distance, 0, 350, 3, flags, 1]);
                    let explicit = flags & 4 != 0;
                    assert_eq!(
                        dispatch(path, &mut state, 5, 0),
                        Some(if explicit { 2 } else { 1 })
                    );
                    assert_eq!(
                        state[0],
                        if explicit || distance >= 20 {
                            expected
                        } else {
                            3
                        }
                    );
                    if explicit {
                        assert_eq!(state[9], 0);
                    }
                }
            }
        }
    }

    #[test]
    fn one_report_supplies_both_bars_and_only_one_matching_consumer() {
        let mut state = [0; 23];
        state[..9].copy_from_slice(&[5, 1, 71, 270, 75, 9, 350, 0, 3]);
        let t = 0x1_0000_0007;
        assert_eq!(dispatch(AA, &mut state, t, 0), Some(1));
        assert_eq!(&state[..4], &[13, 225, 20, 0]);
        state[1] = 20;
        assert_eq!(dispatch(TRAP, &mut state, t, 0), Some(1));
        assert_eq!(state[1], 30);
        state[1] = 20;
        assert_eq!(dispatch(TRAP, &mut state, t, 0), Some(1));
        assert_eq!(state[1], 20);
        state[..9].copy_from_slice(&[5, 1, 71, 270, 70, 9, 50, 0, 3]);
        assert_eq!(dispatch(AA, &mut state, t + 600001, 1), Some(1));
        assert_eq!(&state[..4], &[13, 225, 20, 0]);
        state[..9].copy_from_slice(&[5, 1, 71, 270, 121, 9, 50, 0, 3]);
        assert_eq!(dispatch(AA, &mut state, t + 600002, 1), Some(1));
        assert_eq!(&state[..4], &[71, 270, 0, 65535]);
        assert_eq!(state[9], 0);
    }

    #[test]
    fn a_missing_side_is_never_an_exit_and_a_new_direction_invalidates_the_range() {
        for side in [-1, 0, 1, 2, 3, 65535] {
            let mut row = [3, side, if side == 1 { 21 } else { 22 }, 3, 2, 71];
            assert_eq!(dispatch(71, &mut row, 0, 0), Some(1));
            assert_eq!(row[5], if side == 2 { 71 } else { -1 });
            let icon = if side == 1 { 71 } else { 66 };
            let mut list = [icon, 3, side, 30, row[4]];
            assert_eq!(hud(&mut list, 0), Some(1));
            assert_eq!(
                list[0],
                match side {
                    1 => 82,
                    2 => 81,
                    _ => 66,
                }
            );
        }
    }

    #[test]
    fn fork_alias_is_limited_to_authenticated_current_forks() {
        for (icon, side, kind, dir, alias) in [(174, 1, 52, 270, 71), (173, 2, 53, 90, 66)] {
            for event in 0..=53 {
                let mut cp = [icon, event, 25, dir, 0];
                assert_eq!(hud(&mut cp, 2), Some(1));
                assert_eq!(cp[0], if event == kind { alias } else { icon });
            }
            for event in [7, 9] {
                for mode in [0, 1] {
                    let mut aa = [icon, event, side, 0, 0];
                    assert_eq!(hud(&mut aa, mode), Some(1));
                    assert_eq!(aa[0], if event == 9 && mode == 1 { alias } else { icon });
                }
            }
            for mut stale in [[icon, kind, 13, dir, 0], [icon, kind, 25, 0, 0]] {
                assert_eq!(hud(&mut stale, 2), Some(1));
                assert_eq!(stale[0], icon);
            }
        }
    }

    #[test]
    fn ar_window_publication_tracks_changes_and_logging_generation() {
        let mut v = [0; 128];
        let mut take = |now, gen, on, mode, speed, window| {
            v[3..7].copy_from_slice(&[on, mode, window, speed]);
            let n = dispatch(197, &mut v, now, gen).unwrap();
            v[30..]
                .iter()
                .flat_map(|v| v.to_le_bytes())
                .take(n as usize)
                .collect::<std::vec::Vec<_>>()
        };
        assert_eq!(take(0, 1, 0, 0, -1, 350), b"v1;0;0;-1;350");
        assert_eq!(take(999, 1, 0, 0, -1, 350), b"v1;0;0;-1;350");
        assert_eq!(take(1000, 1, 0, 0, -1, 350), b"v1;1;0;-1;350");
        assert_eq!(take(2999, 1, 0, 0, -1, 350), b"v1;2;0;-1;350");
        assert_eq!(
            take(3000, 1, 1, 0, -1, 350),
            b"v1;3;0;-1;350\narwin v=1 mode=0 kmh=-1 win=350"
        );
        assert_eq!(take(5000, 1, 1, 0, -1, 350), b"v1;5;0;-1;350");
        assert_eq!(
            take(7000, 1, 1, 1, 11, 300),
            b"v1;7;1;11;300\narwin v=1 mode=1 kmh=11 win=300"
        );
        assert_eq!(take(9000, 1, 1, 1, 12, 300), b"v1;9;1;12;300");
        assert_eq!(
            take(11000, 2, 1, 1, 12, 300),
            b"v1;11;1;12;300\narwin v=1 mode=1 kmh=12 win=300"
        );
        assert_eq!(
            take(i64::MAX, 2, 1, 2, -1, 1000),
            b"v1;9223372036854775;2;-1;1000\narwin v=1 mode=2 kmh=-1 win=1000"
        );
    }
    #[test]
    fn main_rounding_and_hud_keep_their_own_thresholds() {
        for (m, unit, digits, hud) in [
            (949.0_f32, 0, 900, -1),
            (950.0, 1, 10, -1),
            (1000.0, 1, 10, 10),
            (1440.0, 1, 14, 14),
            (4_200_000.0, 1, 42000, 40959),
        ] {
            let mut v = [m.to_bits() as i32, 0, 1, -1];
            assert_eq!(dispatch(DISTANCE, &mut v, 0, 0), Some(1));
            assert_eq!(&v[1..], &[unit, digits, hud]);
        }
        for value in [f32::INFINITY, f32::NAN, 0.0, -1.0, 32_767_950.0] {
            let mut v = [value.to_bits() as i32, 0, 1, -1];
            assert_eq!(dispatch(DISTANCE, &mut v, 0, 0), Some(0));
            assert_eq!(v[0], (-1.0_f32).to_bits() as i32);
        }
    }
}
