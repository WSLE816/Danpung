// SPDX-License-Identifier: GPL-3.0-or-later
//! Convert a single set of OEM readings to the existing CarPlay values.
//! No cached or fabricated data when a sensor is unavailable.
const AGE_MS: i64 = 5_000;
const SUMMARY: usize = 17; // count of code points, then eight (IID, value) slots
const REMOVALS: usize = 52; // nine fixed IID or zero slots, then range visibility

struct Frame<'a> {
    out: &'a mut [i32; 64],
    pairs: usize,
    chars: usize,
}

impl Frame<'_> {
    fn value(&mut self, iid: i32, value: i32) -> Option<()> {
        let start = self.pairs.wrapping_mul(2).wrapping_add(1);
        *self.out.get_mut(start..SUMMARY)?.first_chunk_mut::<2>()? = [iid, value];
        self.pairs = self.pairs.wrapping_add(1);
        Some(())
    }

    fn text(&mut self, text: &str) -> Option<()> {
        for ch in text.chars() {
            self.push(ch as i32)?;
        }
        Some(())
    }

    fn push(&mut self, ch: i32) -> Option<()> {
        *self.out.get_mut(SUMMARY..REMOVALS)?.get_mut(self.chars)? = ch;
        self.chars = self.chars.wrapping_add(1);
        Some(())
    }

    fn number(&mut self, n: i32) -> Option<()> {
        if !(0..=1999).contains(&n) {
            return None;
        }
        for d in [1000, 100, 10, 1] {
            if d == 1 || n >= d {
                self.push(48i32.wrapping_add(n.checked_div(d)? % 10))?;
            }
        }
        Some(())
    }

    fn separator(&mut self) -> Option<()> {
        if self.chars != 0 {
            self.text(" · ")?;
        }
        Some(())
    }
}

pub(super) fn sample(data: &mut [i32], held: bool) -> Option<i32> {
    let out: &mut [i32; 64] = data.try_into().ok()?;
    let [ambient, soc, km, system, media, mute, ..] = *out;
    let mut row = Frame {
        out,
        pairs: 0,
        chars: 0,
    };
    if (-100..=140).contains(&ambient) {
        row.text("외기 ")?;
        if ambient < 0 {
            row.text("-")?;
        }
        row.number(ambient.wrapping_abs() / 2)?;
        row.text(if ambient & 1 == 0 { ".0°C" } else { ".5°C" })?;
    }
    if (0..=100).contains(&soc) {
        row.value(1538, soc)?;
        row.separator()?;
        row.number(soc)?;
        row.text("%")?;
    }
    if (0..2000).contains(&km) {
        // One mile = 1.609344 km = 25146/15625 km.
        let miles = km.wrapping_mul(15_625).wrapping_add(12_573) / 25_146;
        for (metric, imperial) in [(1541, 1542), (1794, 1795)] {
            row.value(metric, km)?;
            row.value(imperial, miles)?;
        }
        row.separator()?;
        row.number(km)?;
        row.text("km")?;
    }
    let mut volume = None;
    if !held && (0..=100).contains(&system) {
        row.value(2306, system)?;
        row.value(
            2309,
            if matches!(mute, 0 | 1) {
                mute
            } else {
                i32::from(system == 0)
            },
        )?;
        volume = Some(system);
    }
    if !held && (0..=100).contains(&media) {
        row.value(2317, media)?;
        volume = Some(media);
    }
    if let Some(v) = volume.filter(|_| row.chars == 0) {
        row.text("음량 ")?;
        row.number(v)?;
        row.text("%")?;
    }
    // A stale volume must not leak into the text even if all other
    // sensors are absent. Omit the old levels but preserve a pending slider.
    let hide = !(0..2000).contains(&km);
    let system_missing = !held && !(0..=100).contains(&system);
    let media_missing = !held && !(0..=100).contains(&media);
    let remove = |missing: bool, iid| if missing { iid } else { 0 };
    *row.out.get_mut(REMOVALS..)?.first_chunk_mut::<10>()? = [
        remove(row.chars == 0, 1308), remove(!(0..=100).contains(&soc), 1538),
        remove(hide, 1541), remove(hide, 1542), remove(hide, 1794), remove(hide, 1795),
        remove(system_missing, 2306), remove(system_missing, 2309), remove(media_missing, 2317),
        i32::from(hide),
    ];
    row.out[0] = row.chars as i32;
    Some(row.pairs as i32)
}

pub(super) fn dispatch(op: i32, a: i32, b: i32, x: i64) -> Option<i32> {
    match op {
        41 => Some(i32::from(
            (0..=AGE_MS).contains(&x) && (a == 0 || (-100..=140).contains(&b)),
        )),
        42 => {
            let value = f64::from_bits(x as u64);
            (0.0..=100.0).contains(&value).then_some(value as i32)
        }
        43 => (1..2000).contains(&a).then_some(a),
        44 => super::volume::unscaled(a, b),
        _ => None,
    }
}

// The bridge executes only the requested stock read. A measured grouped
// level supplies both sliders. Otherwise prefer the first available system
// stream, and sample STREAM_MUSIC once even after the first success.
pub(super) fn audio(stream: i32, maximum: i32, level: i32, row: &mut [i32],
                    known: i64, finger: i64) -> Option<i32> {
    let [system, media, mute] = row else { return None };
    if stream == 0 {
        *system = -1;
        *media = -1;
        *mute = 0;
        if !(0..=100).contains(&level) { return Some(1); }
        *system = level;
        *media = level;
        *mute = i32::from(level == 0);
        return Some(0);
    }
    if !matches!(stream, 1 | 11 | 3) { return None; }
    let sample = if known == 1 {
        super::volume::percent(level, maximum, i32::try_from(finger).ok()?)
    } else {
        super::volume::unscaled(level, maximum)
    };
    if let Some(percent) = sample {
        if *system < 0 {
            *system = percent;
            *mute = i32::from(level == 0);
        }
        if stream == 3 { *media = percent; }
    }
    Some(match stream {
        3 => 0,
        1 if *system < 0 => 11,
        _ => 3,
    })
}

// The CP worker and its monitor own the clock samples. Neither an old
// session nor a monotonic-clock regression may suppress a fresh read.
pub(super) fn due(kind: i32, now: i64, previous: i64) -> Option<i32> {
    let interval = match kind {
        0 => 1000, // VideoSetup
        1 => 2000, // regular telemetry
        2 => 90,   // music gauge, one read per idle socket pass
        _ => return None,
    };
    Some(i32::from(previous < 0 || now < previous || now.saturating_sub(previous) >= interval))
}

// Session clock state belongs to the single DiPO client. Use full
// monotonic samples even when 32-bit uptime wraps. Reset volume timing
// separately when the gauge becomes hidden or the session changes.
pub(super) fn cadence(event: i32, flags: i32, gen: i32, row: &mut [i32], now: i64, end: i64) -> Option<i32> {
    let [session, seen, th, tl, vh, vl, gap, read, tx, lane] = row else { return None };
    let join = |h: i32, l: i32| (i64::from(h) << 32) | i64::from(l as u32);
    let diff = |n: i64, p: i64| n.saturating_sub(p).clamp(0, 99999) as i32;
    match event {
        0 => { *seen = 0; }
        1 if flags & !3 == 0 => {
            if flags & 2 != 0 { return Some(0); }
            if flags & 1 == 0 || *session != gen { *seen = 0; }
            if *seen & 1 != 0 && due(1, now, join(*th, *tl))? == 0 { return Some(0); }
            *session = gen;
            *seen |= 1;
            *th = (now >> 32) as i32;
            *tl = now as i32;
        }
        2 if flags == 0 => { *seen &= !2; return Some(0); }
        2 if flags == 1 => {
            let last = if *seen & 2 != 0 && *session == gen { join(*vh, *vl) } else { -1 };
            if due(2, now, last)? == 0 { return Some(0); }
            if *session != gen { *seen = 0; }
            *session = gen;
            *seen |= 2;
            *gap = if last < 0 || now < last { -1 } else { diff(now, last) };
            *vh = (now >> 32) as i32;
            *vl = now as i32;
        }
        3 if *session == gen && *seen & 2 != 0 && (-1..=1).contains(&flags) => {
            *read = diff(now, join(*vh, *vl));
            *tx = diff(end, now);
            *lane = flags;
        }
        _ => return None,
    }
    Some(1)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn gauge_and_status_intervals_reset_on_session_and_clock_change() {
        let mut row = [0; 10];
        let now = i64::from(u32::MAX);
        assert_eq!(cadence(1,0,1,&mut row,now,0),Some(1));
        assert_eq!(cadence(1,1,1,&mut row,now+1999,0),Some(0));
        assert_eq!(cadence(2,1,1,&mut row,now,0),Some(1));
        assert_eq!(cadence(2,1,1,&mut row,now+89,0),Some(0));
        assert_eq!(cadence(2,1,1,&mut row,now+90,0),Some(1));
        assert_eq!(cadence(3,1,1,&mut row,now+95,now+104),Some(1));
        assert_eq!(row[6..],[90,5,9,1]);
        assert_eq!(cadence(2,1,1,&mut row,now-1,0),Some(1));
        assert_eq!(row[6],-1);
        assert_eq!(cadence(2,1,2,&mut row,now,0),Some(1));
        assert_eq!(cadence(3,0,1,&mut row,now,now),None);
        assert_eq!(cadence(1,1,2,&mut row,now,0),Some(1));
        assert_eq!(cadence(1,3,2,&mut row,now+2001,0),Some(0));
        assert_eq!(cadence(2,0,2,&mut row,now,0),Some(0));
        assert_eq!(cadence(2,1,2,&mut row,now+1,0),Some(1));
    }
    #[test]
    fn grouped_levels_and_optional_streams() {
        let mut row = [0; 3];
        let mut sample = |source, max, level| {
            let next = audio(source, max, level, &mut row, 1, -1);
            (next, row)
        };
        assert_eq!(sample(0, 0, 0), (Some(0), [0, 0, 1]));
        assert_eq!(sample(0, 0, 72), (Some(0), [72, 72, 0]));
        assert_eq!(sample(0, 0, -1), (Some(1), [-1, -1, 0]));
        assert_eq!(sample(1, 45, 9), (Some(3), [50, -1, 0]));
        assert_eq!(sample(3, 75, 30), (Some(0), [50, 100, 0]));
        sample(0, 0, -1);
        assert_eq!(sample(1, -1, -1), (Some(11), [-1, -1, 0]));
        assert_eq!(sample(11, 0, 1), (Some(3), [-1, -1, 0]));
        assert_eq!(sample(3, 45, 0), (Some(0), [0, 0, 1]));
        assert_eq!(audio(3, 45, 9, &mut [-1; 2], 0, -1), None);
        let mut unknown = [-1; 3];
        assert_eq!(audio(3, 45, 9, &mut unknown, 0, -1), Some(0));
        assert_eq!(unknown, [20, 20, 0]);
    }

    #[test]
    fn held_audio_is_not_a_summary_and_missing_ev_does_not_clear_pending_levels() {
        for held in [true, false] {
            for ev in [true, false] {
                for fresh in [true, false] {
                    let mut row = [-1; 64];
                    row[0] = -999;
                    if ev { row[1] = 0; row[2] = 0; }
                    if fresh { row[3] = 81; row[4] = 50; }
                    let n = sample(&mut row, held).unwrap();
                    assert_eq!(n, if ev { 5 } else { 0 } + if fresh && !held { 3 } else { 0 });
                    assert_eq!(row[0] > 0, ev || fresh && !held);
                    assert_eq!(row[52] == 1308, !ev && (!fresh || held));
                    assert_eq!(row[53] == 1538, !ev);
                    assert_eq!(row[61], i32::from(!ev));
                    assert_eq!(&row[58..61], if held || fresh { &[0,0,0] } else { &[2306,2309,2317] });
                }
            }
        }
        let mut out = [0; 64];
        out[..6].copy_from_slice(&[-99, 100, 1999, 100, 100, 0]);
        assert_eq!(sample(&mut out, true), Some(5));
        assert_eq!(&out[52..62], &[0;10]);
    }

    #[test]
    fn exact_boundaries_and_clock_regression() {
        for (kind, interval) in [(0,1000),(1,2000),(2,90)] {
            assert_eq!(due(kind, 0, -1), Some(1));
            assert_eq!(due(kind, 0, 1), Some(1));
            assert_eq!(due(kind, interval, 1), Some(0));
            assert_eq!(due(kind, interval, 0), Some(1));
        }
    }
    #[test]
    fn missing_fields_never_reuse_previous_slots() {
        let mut out = [0; 64];
        out[..6].copy_from_slice(&[-1, 100, 1999, 0, 100, -1]);
        assert_eq!(sample(&mut out, false), Some(8));
        assert_eq!(out[13..17], [2309, 1, 2317, 100]);
        assert_eq!(out[17..21], ['외' as i32, '기' as i32, 32, 45]);
        out[..6].copy_from_slice(&[-9999, 101, 2000, -1, 101, 1]);
        assert_eq!(sample(&mut out, false), Some(0));
        assert_eq!(out[0], 0);
        assert_eq!(sample(&mut out[..63], false), None);
    }

    #[test]
    fn measurement_age_and_percent_are_independent_of_commands() {
        assert_eq!(dispatch(41, 1, -100, 5000), Some(1));
        assert_eq!(dispatch(41, 1, 141, 0), Some(0));
        assert_eq!(dispatch(41, 0, 0, -1), Some(0));
        assert_eq!(dispatch(41, 0, 0, 5001), Some(0));
        for f in [f64::NAN, f64::INFINITY, -0.1, 100.1] {
            assert_eq!(dispatch(42, 0, 0, f.to_bits() as i64), None);
        }
        assert_eq!(
            dispatch(42, 0, 0, 97.9f64.to_bits() as i64),
            Some(97)
        );
        assert_eq!(dispatch(43, 0, 0, 0), None);
        assert_eq!(dispatch(44, 15, 30, 0), Some(50));
    }
}
