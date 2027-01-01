// SPDX-License-Identifier: GPL-3.0-or-later
//! GPM, DiPO and the navigation app share the same passive day/night policy.
//! Binder reads, session identity and synchronization stay with the app.
use d_kitkat_rt::digits::{canonical, unsigned};

use d_common::passive_projection_display as display;

fn video(dim: i32, light: i32) -> i32 {
    match (dim, light) {
        (1, _) | (0 | 3, 1) => 0,
        (2, _) | (0 | 3, 0) => 1,
        _ => -1,
    }
}

fn reason(words: &[i32]) -> Option<i32> {
    let &[raw, dim, light, ui, theme, clock, fresh, sensor] = words else {
        return None;
    };
    // Both the UI and the vehicle must agree. The higher of the two
    // day thresholds (46, 296) is valid only for the newer sensor.
    Some(match (raw, dim, light, ui, theme, clock, fresh, sensor) {
        (1, 0, 0, 16, 0 | 2 | 3, _, 1, 296..=65534) => 1,
        (1, 0, 0, 16, 2 | 3, 1, _, i32::MIN..=-1) => 2,
        _ => 0,
    })
}

fn palette(words: &mut [i32], update: i64, same: i64) -> Option<i32> {
    let [mode, last_dim, last_light, last_ui, dim, light, ui, why, initial] = words else {
        return None;
    };
    if update != 0 {
        if update == 2 {
            *mode = *initial;
            *last_dim = -1;
        }
        // A map observation is tied to the exact inputs, including when
        // the map window is hidden. Stale reads cannot latch a new palette.
        if matches!(*dim, 1 | 2)
            || (*last_dim >= 0 && (*last_dim != *dim || *last_light != *light || *last_ui != *ui))
        {
            *mode = -1;
        }
        if *mode >= 0 && matches!(*dim, 0 | 3) {
            *last_dim = *dim;
            *last_light = *light;
            *last_ui = *ui;
        }
    }
    Some(
        if *why < 3 && *mode >= 0 && matches!(*dim, 0 | 3) && same == 1 {
            if *mode == 1 {
                6
            } else {
                5
            }
        } else {
            *why
        },
    )
}

fn initial(head: &mut [i32; 10], text: &[i32], now: i64, current: i64) -> Option<i32> {
    let [gen, dim, light, ui, why, first, seq, lo, hi, mode] = head;
    // A direct dimmer choice always wins, including over an absent or
    // malformed map hint. Never install a hint on an unknown video mode.
    if *why >= 3 || matches!(*dim, 1 | 2) {
        return Some(4);
    }
    if !matches!(*dim, 0 | 3) {
        return Some(6);
    }
    if text.is_empty() {
        return Some(2);
    }
    use d_kitkat_rt::map_observation::{snapshot, Sample, Snapshot};
    let Sample { sequence: n, mode: m, at: time, dim: d, light: l, ui: u } =
        match snapshot(text, *gen, now)? {
            Snapshot::OtherCycle => return Some(3),
            Snapshot::Unregistered => return Some(6),
            Snapshot::Empty => return Some(2),
            Snapshot::Observed(value) => value,
        };
    *seq = n;
    let age = now.wrapping_sub(time);
    *lo = age as i32;
    *hi = (age >> 32) as i32;
    if (d >= 0 && d != *dim)
        || (l >= 0 && l != *light)
        || (u != 0 && u != *ui)
        || i64::from(*gen) != current
    {
        return Some(3);
    }
    // Only the ignition's actual first observation is eligible. A sequence
    // of one can also be a writer restart. Keep the next live event authoritative.
    if n == 1 && m == 1 && matches!(*why, 1 | 2) && *first == 1 {
        return Some(if *why == 1 { 8 } else { 9 });
    }
    *mode = m;
    Some(0)
}

fn generation(text: &[i32], stop_len: i64, stop: i64) -> Option<i32> {
    if !matches!((stop_len, stop), (0, _) | (1, 48)) {
        return None;
    }
    if text.is_empty() {
        Some(0)
    } else {
        canonical(text).filter(|n| *n >= 0)
    }
}

// Registration, live observation and projection confirmation share one
// wire format with PhoneProjection. The first observation is scoped to
// the ignition cycle, never the order in which receivers subscribe.
fn observation(data: &mut [i32], now: i64, kind: i64) -> Option<i32> {
    use d_kitkat_rt::{numeric_fields, numeric_line::Line};
    let (header, out) = data.split_at_mut_checked(30)?;
    let [cycle, count, gen, mode, dim, light, ui, first, ..] = header else {
        return None;
    };
    if *gen < 0 {
        return None;
    }
    let mut bytes = [0; 91];
    let mut line = Line(&mut bytes, 0);
    line.field(b"v1;", *gen)?;
    match kind {
        0 | 1 => {
            line.field(b";", kind as i32)?;
            line.add(b";0;-1;0;-1;-1;0")?;
        }
        2 if now > 0 && matches!(*mode, 0 | 1) => {
            let next = if *cycle == *gen {
                count.checked_add(1).unwrap_or(1).max(1)
            } else {
                1
            };
            line.map_observation([next, *mode, *dim, *light, *ui], now)?;
            *first = i32::from(next == 1);
            *count = next;
            *cycle = *gen;
        }
        3 => {
            numeric_fields!(line, ";" => *count, ";" => *mode);
            line.add(b";")?;
            line.long(now)?;
            line.field(b";", *dim)?;
        }
        _ => return None,
    }
    line.pack(out)
}

// A light-test property is an elapsed-realtime start stamp, never a
// stored wall clock. Keep 64-bit age through rollover on ARMv7.
fn pulse(text: &[i32], now: i64, choice: i64) -> Option<i32> {
    let start = unsigned(text)?;
    if start <= 0 || start > now {
        return None;
    }
    let age = now.wrapping_sub(start) as u64;
    // 2^32 == 7296 (mod 20000). Avoid the 64-bit division runtime on KitKat.
    let hi = ((age >> 32) as u32) % 20_000;
    let phase = hi.wrapping_mul(7_296).wrapping_add((age as u32) % 20_000) % 20_000;
    let night = i32::from(phase >= 10_000);
    match choice {
        -1 => Some(night),
        2 | 3 if (choice as i32) & 1 == night => {
            Some(10_000i32.wrapping_sub((phase % 10_000) as i32))
        }
        2 | 3 => Some(1),
        _ => None,
    }
}

fn output(choice: i32, source: i32, why: i32) -> i32 {
    if choice >= 0 {
        return choice & 1;
    }
    match why {
        0 => source,
        6 => 1,
        _ => 0,
    }
}

// The session monitor and the receiver lock are held in the Java bridge.
// Sensor reads occur between PREPARE and COMMIT. A new sensor sample, stop
// or changed generation must veto the older observation at commit time.
fn refresh(row: &mut [i32], event: i64) -> Option<i32> {
    let [mode, last, sensor, replay, watching, a, observed, c, d] = row else { return None };
    let (a,b,c,d) = (*a,*observed,*c,*d);
    Some(match event {
        // Fresh physical sensor sample. Reset any synthetic phase.
        0 => {
            *last = a;
            *sensor = b;
            *replay = -1;
            *watching = c;
            i32::from(c == 1 && a >= 2)
        }
        1 => { *watching = 0; 0 }
        2 => {
            let resume = b & 1 != 0;
            if b & 6 == 2 && *last >= 0 { return Some(0); }
            let prior = *mode;
            if !resume {
                let next = a & 0x30;
                if !matches!(next,16|32) || next == prior { return Some(0); }
                *mode = next;
            }
            if *watching != 1 { 0 }
            else if c != 1 { *watching = 0; 2 }
            else { i32::from(resume || prior != 0) }
        }
        // Issue a new read only for automatic operation or a new choice.
        // A test phase which just ended may need the original sensor value.
        3 => i32::from(a < 0 || *last != a) | (i32::from(a >= 2) << 1),
        // Recheck the owner, selection and current UI before resolving any
        // palette, and once more before the OEM sensor receives the result.
        4 | 6 if *watching == 1 && (-1..=3).contains(&a) => {
            if d & 1 == 0 { *watching = 0; 2 }
            else if d & 2 == 0 { if a >= 2 { 3 } else { 0 } }
            else if event == 6 {
                if d & 4 == 0 && a < 0 && c != *mode { return Some(0); }
                *observed = if b < 0 && a < 0 && *last >= 2 { *sensor } else { b };
                1
            }
            else if !matches!(b,0|1) { 0 }
            else if d & 4 != 0 && a < 0 && *last == a && *replay == b {
                if c >= 0 { *sensor = c; }
                0
            } else { 1 }
        }
        5 if *watching == 1 => {
            *last = a;
            *replay = b;
            if c >= 0 { *sensor = c; }
            1
        }
        4..=6 => 0,
        _ => return None,
    })
}

fn event(v: &[i32], now: i64, then: i64) -> Option<i32> {
    let elapsed = now.saturating_sub(then);
    Some(match *v {
        // With no CP generation yet, prolonged silence also starts a new palette.
        [0, same, early] => i32::from(same != 1 || elapsed < 0 || early == 1 && elapsed > 60_000),
        // The dimmer and illumination themselves are always read afresh.
        // Nine words are an immutable Android sample. For this shape
        // 'now' is its age, 'then' the four current inputs, signed i8.
        [side, dim, light, ui, _, _, _, _, raw] => {
            // Scalar comparisons keep this ARMv7 DSO independent of libc.
            let [d, l, u, r] = i32::try_from(then).ok()?.to_le_bytes();
            i32::from(side != 2 || !(0..500).contains(&now)
                || dim != i32::from(d as i8) || light != i32::from(l as i8)
                || ui != i32::from(u as i8) || raw != i32::from(r as i8))
        }
        [2, same, mode, why, dim] => {
            i32::from(same == 1 && matches!(mode, 0 | 1) && why < 3 && matches!(dim, 0 | 3))
        }
        [3, choice, source, why] => output(choice, source, why),
        [5, choice, raw, dim, light, ui, theme, clock, fresh, sensor] => {
            let input = video(dim,light);
            let source = if input < 0 { raw } else { input };
            let why = if choice >= 2 { 4 } else if choice >= 0 { 3 }
                else { reason(&[source,dim,light,ui,theme,clock,fresh,sensor])? };
            (why << 2) | source.wrapping_add(1)
        }
        [4, opened, current, changed] => match (opened, current, changed) {
            (1, _, _) => 1,
            (0, 1, 1) => 2,
            _ => 0,
        },
        _ => return None,
    })
}

// Shared AA/CP palette. A read can complete out of order even within one
// elapsed-realtime tick. Only a newer result may replace the committed mode.
fn sample(data: &mut [i32], now: i64, order: i64) -> Option<i32> {
    let (tone, row) = data.split_first_chunk_mut::<9>()?;
    let [il, ih, al, ah, tl, th, session, opening, result, step, flags, value, choice, source] = row
        else { return None };
    let join = |lo: i32, hi: i32| (i64::from(hi) << 32) | i64::from(lo as u32);
    let issued = join(*il,*ih);
    let applied = join(*al,*ah);
    let cp = *flags & 1 != 0;
    let same = i32::from(*flags & 2 != 0);
    let opened = i32::from(*flags & 4 != 0);
    match *step {
        0 | 1 => {
            let next = issued.checked_add(1).unwrap_or(1);
            *il = next as i32;
            *ih = (next >> 32) as i32;
            if *step == 0 {
                *al = *il;
                *ah = *ih;
                *opening = -1;
                *result = -1;
                tone[0] = -1;
                if cp { *session = session.checked_add(1).unwrap_or(1); }
            } else if next == 1 {
                *al = 0;
                *ah = 0;
            }
            Some(1)
        }
        5 if matches!(*value, 0 | 1) => {
            let changed = i32::from(tone[0] != *value);
            let code = event(&[4,opened,same,changed],0,0)?;
            match code {
                1 => *opening = *value,
                2 => { tone[0] = *value; tone[1] = -1; }
                _ => {}
            }
            Some(code)
        }
        2..=4 if order <= applied || order > issued || *flags & 8 == 0 => {
            // -2 permits returning the last *committed* output for this
            // session. A stale sample cannot issue a diagnostic or map event.
            Some(if same == 1 && *result >= 0 { -2 } else { -1 })
        }
        2..=4 => {
            let early = i32::from(cp && *session == 0);
            let changed = event(&[0,same,early],now,join(*tl,*th))? == 1;
            if *step == 2 {
                if changed && opened == 0 { *opening = -1; return Some(1); }
                return Some(0);
            }
            if *step == 3 {
                if !changed { return Some(0); }
                return Some(if event(&[2,opened,*opening,tone[7],tone[4]],0,0)? == 1 { 2 } else { 1 });
            }
            let why = palette(tone, if changed { 2 } else { 1 }, 1)?;
            *al = order as i32;
            *ah = (order >> 32) as i32;
            *tl = now as i32;
            *th = (now >> 32) as i32;
            *result = output(*choice,*source,why);
            Some(why)
        }
        _ => None,
    }
}

// The 23-word prefix is the receiver's private palette. The following
// nine words are an immutable snapshot of Android sensor readings. Fetch a
// property only on opening, then revalidate order before committing it.
// A losing callback may read the latest output but cannot refresh its age.
fn project(data: &mut [i32], now: i64, order: i64) -> Option<i32> {
    let (state, rest) = data.split_first_chunk_mut::<23>()?;
    let [_, dim, light, ui, theme, clock, fresh, sensor, raw, gen, first, cycle, len, _, text @ ..] =
        rest else { return None };
    let decision = event(&[5, state[21], *raw, *dim, *light, *ui, *theme, *clock, *fresh, *sensor], 0, 0)?;
    let commit = state[18] == 7;
    let why = decision >> 2;
    state[4] = *dim;
    state[5] = *light;
    state[6] = *ui;
    state[7] = why;
    state[8] = -1;
    state[22] = (decision & 3).wrapping_sub(1);
    state[18] = 3;
    let opening = sample(state, now, order)?;
    if opening < 0 || (opening > 0 && !commit) {
        return Some(opening);
    }
    // Output slots 32..36 hold ignition, sequence, timestamp delta and
    // result. The pending broadcast wins over the stored observation.
    let mut report = [-1, 0, -1, -1, 2];
    if opening != 0 {
        let mut inputs = [*gen, *dim, *light, *ui, why, *first, 0, -1, -1, -1];
        report[0] = *gen;
        if opening == 2 {
            state[8] = state[16];
            report = [*gen, 0, 0, 0, 1];
        } else if *gen < 0 || *len == -2 {
            report[4] = 6;
        } else if (0..=91).contains(len) {
            report[4] = initial(&mut inputs, text.get(..*len as usize)?, now, i64::from(*cycle)).unwrap_or(5);
            report[1] = inputs[6];
            report[2] = inputs[7];
            report[3] = inputs[8];
            state[8] = inputs[9];
        } else {
            report[4] = 5;
        }
    }
    state[18] = 4;
    let result = sample(state, now, order)?;
    if result >= 0 {
        state[7] = result;
        let dst = rest.get_mut(9..)?.first_chunk_mut::<5>()?;
        *dst = report;
        Some(0)
    } else {
        Some(result)
    }
}

fn diagnostics(row: &mut [i32], now: i64) -> Option<i32> {
    use d_kitkat_rt::{numeric_fields, numeric_line::Line};
    let (header, out) = row.split_at_mut_checked(30)?;
    let (fresh, rest) = header.split_at_mut_checked(11)?;
    let (previous, clock) = rest.split_at_mut_checked(11)?;
    let [lo, hi, ..] = clock else { return None };
    let &[side, dim, light, ui, theme, setting, sensor_kind, sensor, raw, value, why] = &*fresh
    else {
        return None;
    };
    let at = (i64::from(*hi) << 32) | i64::from(*lo as u32);
    // Compare the two 11-word records in place. Slice equality imports
    // memcmp from libc, which the standalone lanes DSO cannot depend on.
    if side == 2
        && (0..10_000).contains(&now.saturating_sub(at))
        && fresh.iter().zip(previous.iter()).all(|(a, b)| a == b)
    {
        return Some(0);
    }
    let mut dst = [0; 256];
    let mut line = Line(&mut dst, 0);
    numeric_fields!(line,"projlight v=1 side="=>side," dim="=>dim," illum="=>light," ui="=>ui,
            " theme="=>theme," clock="=>setting," new="=>sensor_kind," sensor="=>sensor,
            " raw="=>raw," out="=>value," why="=>why);
    let n = line.pack(out)?;
    for (slot, input) in previous.iter_mut().zip(fresh) {
        *slot = *input;
    }
    *lo = now as i32;
    *hi = (now >> 32) as i32;
    Some(n)
}

#[inline(never)]
pub(super) fn dispatch(op: i32, data: &mut [i32], now: i64, aux: i64) -> Option<i32> {
    match op {
        212 if aux == 0 => refresh(data,now),
        213 if matches!(data.get(18), Some(6 | 7)) => project(data, now, aux),
        213 => sample(data.get_mut(..23)?, now, aux),
        182 => pulse(data, now, aux),
        183 => Some(match data {
            [108, 105, 103, 104, 116] => 0,
            [100, 97, 114, 107] => 1,
            _ => -1,
        }),
        184 => event(data, now, aux),
        185 => diagnostics(data, now),
        146 => generation(data, now, aux),
        219 if now > 0 && (0..=i64::from(i32::MAX)).contains(&aux) => {
            Some(i32::from(d_kitkat_rt::map_observation::has_first(data, aux as i32, now)))
        }
        147 => observation(data, now, aux),
        80 => Some(display(data).unwrap_or(0)),
        81 => match data {
            [dim, light] => Some(video(*dim, *light)),
            _ => None,
        },
        82 => reason(data),
        83 => palette(data, now, aux),
        84 => {
            let (head, text) = data.split_first_chunk_mut::<10>()?;
            Some(initial(head, text, now, aux).unwrap_or(5))
        }
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::vec::Vec;
    fn vehicle(fw: &str, t: &str, b: &str) -> i32 {
        let mut data = std::vec![fw.len() as i32, t.len() as i32];
        data.extend(fw.bytes().chain(t.bytes()).chain(b.bytes()).map(i32::from));
        display(&data).unwrap_or(0)
    }
    #[test]
    fn refresh_revalidates_cycle_and_avoids_replaying_a_test_as_a_sensor() {
        let mut s = [16,0,0,-1,0,0,0,0,0];
        let mut run = |op, args: [i32;4]| {
            s[5..].copy_from_slice(&args);
            refresh(&mut s,op).unwrap()
        };
        assert_eq!(run(0,[2,1,1,0]),1);
        assert_eq!(run(2,[16,0,1,0]),0);
        assert_eq!(run(2,[32,0,1,0]),1);
        assert_eq!(run(2,[0,3,1,0]),0);
        assert_eq!(run(2,[0,7,1,0]),1);
        assert_eq!(run(3,[2,0,0,0]),2);
        assert_eq!(run(3,[-1,0,0,0]),1);
        assert_eq!(run(6,[-1,1,16,3]),0);
        assert_eq!(run(6,[-1,1,32,3]),1);
        assert_eq!(run(6,[-1,1,0,5]),0);
        assert_eq!(run(4,[-1,1,1,7]),1);
        assert_eq!(run(5,[-1,1,1,0]),1);
        assert_eq!(run(4,[-1,1,0,7]),0);
        assert_eq!(run(4,[3,1,1,5]),3);
        assert_eq!(run(4,[3,1,1,6]),2);
        assert_eq!(run(4,[3,1,1,7]),0);
        assert_eq!(s[2],0);
    }

    #[test]
    fn ending_a_test_can_recover_only_an_actual_sensor_observation() {
        for last in -1..=3 {
            for selection in -1..=3 {
                let mut s=[16,last,1,-1,1,selection,-1,16,7];
                assert_eq!(refresh(&mut s,6),Some(1));
                assert_eq!(s[6],if last>=2 && selection<0 {1} else {-1});
                s[8]=6;
                assert_eq!(refresh(&mut s,6),Some(2));
                s[8]=7;
                assert_eq!(refresh(&mut s,6),Some(0));
            }
        }
    }

    #[test]
    fn an_old_or_repeated_sensor_reply_cannot_reverse_a_new_display() {
        let mut data = [0; 23];
        data[19] = 1;
        data[15] = i32::MAX;
        assert_eq!(sample(&mut data,0,0),Some(1));
        assert_eq!(data[15],1);
        data[18] = 1;
        data[9] = -1;
        assert_eq!(sample(&mut data,0,0),Some(1));
        assert_eq!((data[9],data[10]), (0,1));
        data[18] = 4;
        data[8] = -1;
        data[19] = 9;
        data[21] = -1;
        data[22] = 1;
        assert_eq!(sample(&mut data,77,1i64<<32),Some(0));
        assert_eq!(data[17],1);
        data[19] = 11;
        data[22] = 0;
        assert_eq!(sample(&mut data,77,2),Some(-2));
        assert_eq!(sample(&mut data,77,1i64<<32),Some(-2));
        assert_eq!(data[17],1);
        data[19] = 9;
        assert_eq!(sample(&mut data,77,2),Some(-1));
    }

    #[test]
    fn timer_and_session_boundaries_cover_high_words_and_clock_rollbacks() {
        for t in [
            0,
            1,
            9999,
            10000,
            19999,
            20000,
            1i64 << 32,
            (1i64 << 49) + 3,
            i64::MAX - 1,
        ] {
            let want = ((t / 10_000) & 1) as i32;
            assert_eq!(pulse(&[49], 1 + t, -1), Some(want));
            assert_eq!(
                pulse(&[49], 1 + t, i64::from(want) + 2),
                Some((10_000 - t % 10_000) as i32)
            );
            assert_eq!(pulse(&[49], 1 + t, 3 - i64::from(want)), Some(1));
        }
        assert_eq!(pulse(&[48], 2, -1), None);
        assert_eq!(pulse(&[50], 1, -1), None);
        for (age, new, reload) in [
            (-1, 1, 1),
            (0, 0, 0),
            (499, 0, 0),
            (500, 0, 1),
            (60_000, 0, 1),
            (60_001, 1, 1),
        ] {
            assert_eq!(event(&[0, 1, 1], 10 + age, 10), Some(new));
            let row = [2, -1, 0, 16, 2, 1, 0, 290, -1];
            let live = i64::from(i32::from_le_bytes([255, 0, 16, 255]));
            assert_eq!(event(&row, age, live), Some(reload));
            for k in [0, 1, 2, 3, 8] {
                let mut changed = row;
                changed[k] ^= 1;
                assert_eq!(event(&changed, age, live), Some(1));
            }
        }
    }
    #[test]
    fn unchanged_console_line_waits_ten_seconds_only_on_cp() {
        let mut row = [0; 128];
        row[..11].copy_from_slice(&[2, 1, 0, 16, 0, 1, 1, 2, 0, 1, 4]);
        let n = diagnostics(&mut row, 10).unwrap();
        let bytes: Vec<_> = row[30..]
            .iter()
            .flat_map(|v| v.to_le_bytes())
            .take(n as usize)
            .collect();
        assert_eq!(bytes,b"projlight v=1 side=2 dim=1 illum=0 ui=16 theme=0 clock=1 new=1 sensor=2 raw=0 out=1 why=4");
        assert_eq!(diagnostics(&mut row, 10009), Some(0));
        assert_eq!(diagnostics(&mut row, 10010), Some(n));
        assert_eq!(diagnostics(&mut row, 10), Some(n));
        row[0] = 1;
        assert_eq!(diagnostics(&mut row, 10), Some(n));
        assert_eq!(diagnostics(&mut row, 11), Some(n));
    }
    #[test]
    fn passive_display_never_implies_control_or_an_unregistered_hud() {
        let ax = "AX1.KOR.0000.V040.001.261103";
        assert_eq!(vehicle(ax, "", ""), 2);
        assert!(!d_common::projection_vehicle(ax.as_bytes(), b"", b""));
        assert_eq!(vehicle(ax, "ax1_kr", "/system/onebin/nx4_kr/"), 0);
        assert_eq!(
            vehicle(
                "HYUNDAI.KOR.S5W_M.V039.001.260902",
                "",
                "/system/onebin/ax1_kr/"
            ),
            2
        );
        assert_eq!(vehicle("HYUNDAI.KOR.S5W_M.V039.001.260902", "", ""), 0);
        assert_eq!(vehicle("QX23.KOR.0000.V040.001.261103", "qx23_kr", ""), 0);
        assert_eq!(vehicle("CEEV.KOR.0000.V040.001.261103", "", ""), 0);
        assert_eq!(vehicle("CEEV.KOR.0000.V039.001.260902", "", ""), 1);
    }
    #[test]
    fn power_and_observation_epochs() {
        let parse = |v: &str, len, ch| {
            generation(
                &v.encode_utf16().map(i32::from).collect::<Vec<_>>(),
                len,
                ch,
            )
        };
        assert_eq!(parse("", 0, 0), Some(0));
        assert_eq!(parse("889", 1, 48), Some(889));
        for bad in ["00", "-0", "+1", "-1", "２", "2147483648"] {
            assert_eq!(parse(bad, 0, 0), None);
        }
        assert_eq!(parse("1", 1, 49), None);
        assert_eq!(parse("1", 2, 48), None);
        let mut r = [0; 128];
        r[..7].copy_from_slice(&[-1, 42, 7, 1, 3, 1, 16]);
        for (kind, gen, want) in [
            (1, 7, "v1;7;1;0;-1;0;-1;-1;0"),
            (2, 7, "v1;7;1;1;1;4294967297;3;1;16"),
            (2, 7, "v1;7;1;2;1;4294967297;3;1;16"),
            (2, 8, "v1;8;1;1;1;4294967297;3;1;16"),
            (3, 8, "v1;8;1;1;4294967297;3"),
        ] {
            r[2] = gen;
            let n = observation(&mut r, 4294967297, kind).unwrap();
            assert_eq!(n, want.len() as i32);
            assert!(r[30..]
                .iter()
                .copied()
                .flat_map(i32::to_le_bytes)
                .take(n as usize)
                .eq(want.bytes()));
        }
        r[1] = i32::MAX;
        assert!(observation(&mut r, 1, 2).is_some());
        assert_eq!((r[1], r[7]), (1, 1));
        assert_eq!(
            initial(&mut [1, 2, 0, 0, 1, 0, 0, -1, -1, -1], &[], 10, 1),
            Some(4)
        );
    }
    #[test]
    fn initial_fetch_cannot_overwrite_a_newer_session_or_direct_signal() {
        let mut p = [0; 128];
        p[18] = 1;
        assert_eq!(dispatch(213, &mut p, 0, 0), Some(1));
        p[18..23].copy_from_slice(&[6, 9, 0, -1, -1]);
        p[23..32].copy_from_slice(&[2, 0, 1, 16, -1, -1, -1, -1, 0]);
        assert_eq!(dispatch(213, &mut p, 100, 1), Some(1));
        let mut retired = p;
        retired[18] = 0;
        assert_eq!(dispatch(213, &mut retired, 0, 0), Some(1));
        retired[18] = 7;
        assert_eq!(dispatch(213, &mut retired, 100, 1), Some(-1));
        assert_eq!(retired[17], -1);

        p[18..21].copy_from_slice(&[5, 13, 1]);
        assert_eq!(dispatch(213, &mut p, 0, 0), Some(1));
        p[18] = 7;
        p[32..36].copy_from_slice(&[77, 0, 77, -1]);
        assert_eq!(dispatch(213, &mut p, 100, 1), Some(0));
        assert_eq!(&p[32..37], &[77, 0, 0, 0, 1]);
        assert_eq!(p[17], 1);
        p[18..20].copy_from_slice(&[6, 11]);
        assert_eq!(dispatch(213, &mut p, 101, 1), Some(-2));
        assert_eq!(p[17], 1);
    }

    #[test]
    fn sensor_threshold_and_sentinel() {
        for (sensor, code) in [(-1, 2), (0, 0), (295, 0), (296, 1), (65534, 1), (65535, 0)] {
            assert_eq!(reason(&[1, 0, 0, 16, 2, 1, 1, sensor]), Some(code));
        }
        assert_eq!(reason(&[1, 0, 0, 16, 2, 1, 0, 296]), Some(0));
    }
    #[test]
    fn snapshot_validation_before_palette_and_64bit_time() {
        let check = |row: &str, first: i32, gen: i64| {
            let mut state = Vec::from([7, 0, 0, 16, 1, first, 0, -1, -1, -1]);
            state.extend(row.bytes().map(i32::from));
            let code = dispatch(84, &mut state, 0x1_0000_0020, gen);
            (code, state[6], state[7], state[8], state[9])
        };
        let row = "v1;7;1;1;1;10;0;0;16";
        assert_eq!(check(row, 0, 7), (Some(0), 1, 22, 1, 1));
        assert_eq!(check(row, 1, 7), (Some(8), 1, 22, 1, -1));
        assert_eq!(check(row, 0, 8), (Some(3), 1, 22, 1, -1));
        for bad in [
            "v1;7;1;1;1;010;0;0;16",
            "v1;7;1;1;1;10;0;0;16;",
            "v1;7;1;1;1;10;0;0;+16",
        ] {
            assert_eq!(check(bad, 0, 7), (Some(5), 0, -1, -1, -1));
        }
    }
}
