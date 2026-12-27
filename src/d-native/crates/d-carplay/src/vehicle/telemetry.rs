// SPDX-License-Identifier: GPL-3.0-or-later
//! Convert a single set of OEM readings to the existing CarPlay values.
//! No cached or fabricated data when a sensor is unavailable.
const AGE_MS: i64 = 5_000;
const SUMMARY: usize = 17; // count of code points, then eight (IID, value) slots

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
        *self.out.get_mut(SUMMARY.wrapping_add(self.chars))? = ch;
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

fn sample(data: &mut [i32]) -> Option<i32> {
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
    if (0..=100).contains(&system) {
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
    if (0..=100).contains(&media) {
        row.value(2317, media)?;
        volume = Some(media);
    }
    if let Some(v) = volume.filter(|_| row.chars == 0) {
        row.text("음량 ")?;
        row.number(v)?;
        row.text("%")?;
    }
    row.out[0] = row.chars as i32;
    Some(row.pairs as i32)
}

pub(super) fn dispatch(op: i32, a: i32, b: i32, data: &mut [i32], x: i64) -> Option<i32> {
    match op {
        40 => sample(data),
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

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn missing_fields_never_reuse_previous_slots() {
        let mut out = [0; 64];
        out[..6].copy_from_slice(&[-1, 100, 1999, 0, 100, -1]);
        assert_eq!(sample(&mut out), Some(8));
        assert_eq!(out[13..17], [2309, 1, 2317, 100]);
        assert_eq!(out[17..21], ['외' as i32, '기' as i32, 32, 45]);
        out[..6].copy_from_slice(&[-9999, 101, 2000, -1, 101, 1]);
        assert_eq!(sample(&mut out), Some(0));
        assert_eq!(out[0], 0);
        assert_eq!(sample(&mut out[..63]), None);
    }

    #[test]
    fn measurement_age_and_percent_are_independent_of_commands() {
        assert_eq!(dispatch(41, 1, -100, &mut [], 5000), Some(1));
        assert_eq!(dispatch(41, 1, 141, &mut [], 0), Some(0));
        assert_eq!(dispatch(41, 0, 0, &mut [], -1), Some(0));
        assert_eq!(dispatch(41, 0, 0, &mut [], 5001), Some(0));
        for f in [f64::NAN, f64::INFINITY, -0.1, 100.1] {
            assert_eq!(dispatch(42, 0, 0, &mut [], f.to_bits() as i64), None);
        }
        assert_eq!(
            dispatch(42, 0, 0, &mut [], 97.9f64.to_bits() as i64),
            Some(97)
        );
        assert_eq!(dispatch(43, 0, 0, &mut [], 0), None);
        assert_eq!(dispatch(44, 15, 30, &mut [], 0), Some(50));
    }
}
