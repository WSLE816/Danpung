// SPDX-License-Identifier: GPL-3.0-or-later
//! CarPlay 0x5201 display facts for the current turn only.
//! Validate decimal syntax before interpreting the unit. Carry the count
//! of decimal places separately: "0.1" and "0.10" imply different precision.

const CONSISTENT: i32 = 1;
const COARSE: i32 = 2;
const ROUNDED: i32 = 4;
const OVER: i32 = 8;

const PLACES: u32 = 54;
const DIGITS: i64 = (1i64 << PLACES) - 1;

fn decimal(text: &[i32]) -> i64 {
    if text.is_empty() || text.len() > 16 {
        return -1;
    }
    let mut dot = None;
    let mut digits = 0i64;
    for (index, &ch) in text.iter().enumerate() {
        match ch {
            48..=57 => digits = digits.wrapping_mul(10).wrapping_add(i64::from(ch.wrapping_sub(48))),
            46 if dot.is_none() && text.len() != 1 => dot = Some(index),
            _ => return -1,
        }
    }
    let places = dot.map_or(0, |i| text.len().saturating_sub(i.wrapping_add(1)));
    digits | ((places as i64) << PLACES)
}

fn scale(unit: i32) -> f64 {
    match unit {
        0 => 1000.0,
        1 => 1609.344,
        2 => 1.0,
        3 => 0.9144,
        4 => 0.3048,
        _ => -1.0,
    }
}

fn denominator(decimals: i32) -> f64 {
    let mut d = 1.0;
    for _ in 0..decimals {
        d *= 10.0;
    }
    d
}

pub(super) fn evaluate(op: i32, a: i32, b: i32, data: &[i32], packed: i64) -> i64 {
    let places = (packed >> PLACES) as i32;
    let digits = packed & DIGITS;
    match op {
        1 => decimal(data),
        2 | 3 if (0..=15).contains(&places) && digits < 10_000_000_000_000_000 => {
            let raw = digits as f64 / denominator(places);
            let value = if op == 2 { raw } else { raw * scale(a) };
            if op == 3 && (!(0..=4).contains(&a) || value > 99_999_999.0) {
                return -1;
            }
            value.to_bits() as i64
        }
        4 => scale(a).to_bits() as i64,
        5 => i64::from(facts(a, b, places, digits)),
        _ => -1,
    }
}

/// Op 94. Negative means invalid input, never a set of approved facts.
/// The digit limit includes the decimal point, if any. Thus every fractional
/// mantissa and denominator converts exactly to f64 before the division.
pub(crate) fn facts(exact: i32, unit: i32, decimals: i32, mantissa: i64) -> i32 {
    if !(0..=15).contains(&decimals)
        || !(0..10_000_000_000_000_000).contains(&mantissa)
        || decimals > 0 && mantissa >= 1_000_000_000_000_000
    {
        return -1;
    }
    let scale = scale(unit);
    if scale <= 0.0 {
        return -1;
    }
    let denominator = denominator(decimals);
    let meters = (mantissa as f64 / denominator) * scale;
    if meters > 99_999_999.0 {
        return -1;
    }

    // Two fractional digits in miles and the meter cap imply < 6.3M.
    // Keep the remainder 32-bit to avoid pulling in ARM unwinding helpers.
    let quarter_mile = unit == 1
        && decimals == 2
        && i32::try_from(mantissa).is_ok_and(|n| matches!(n % 100, 25 | 75));
    let coarse = unit <= 1 && decimals <= 1 || quarter_mile;
    let mut result = if coarse { COARSE } else { 0 };
    let anchor = f64::from(exact);
    let half_step = 0.55 * scale / denominator.min(1_000_000.0);
    let tolerance = if exact < 30 {
        15.0
    } else {
        (anchor * 0.25).max(half_step.clamp(15.0, 120.0))
    };
    if meters > anchor + tolerance {
        result |= OVER;
    }
    let delta = (meters - anchor).abs();
    // Zero is an explicit distance. A rounding tolerance must never turn
    // a non-zero display into a verified arrival, or vice versa.
    if exact >= 0 && (exact == 0) == (meters == 0.0) && delta <= tolerance {
        result |= CONSISTENT;
        let step = if quarter_mile { 20.0 } else { denominator };
        if coarse && exact > 0 && delta <= (0.55 * scale / step).min(120.0) {
            result |= ROUNDED;
        }
    }
    result
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn exact_decimal_input_and_boundary_bits() {
        assert_eq!(decimal(&[48, 46, 49, 48]), (2 << PLACES) | 10);
        assert_eq!(decimal(&[49, 46]), 1);
        assert_eq!(decimal(&[46]), -1);
        assert_eq!(decimal(&[48, 46, 49, 46]), -1);
        assert_eq!(decimal(&[57; 16]), 9_999_999_999_999_999);
        assert_eq!(decimal(&[57; 17]), -1);
        assert_eq!(evaluate(3, -1, 0, &[], 0), -1);
        assert_eq!(evaluate(3, 0, 0, &[], 100000), -1);
        assert_eq!(
            evaluate(3, 1, 0, &[], (2 << PLACES) | 25),
            402.336f64.to_bits() as i64
        );
    }

    #[test]
    fn precision_and_quarters_are_preserved() {
        assert_eq!(facts(120, 0, 1, 1), CONSISTENT | COARSE | ROUNDED);
        assert_eq!(facts(120, 0, 2, 10), CONSISTENT);
        assert_eq!(facts(402, 1, 2, 25), CONSISTENT | COARSE | ROUNDED);
        assert_eq!(facts(1207, 1, 2, 75), CONSISTENT | COARSE | ROUNDED);
        assert_eq!(facts(402, 1, 3, 250), CONSISTENT);
        assert_eq!(facts(250, 0, 2, 25), CONSISTENT);
        assert_eq!(facts(1000, 0, 1, 11), CONSISTENT | COARSE);
        assert_eq!(facts(0, 0, 0, 0), CONSISTENT | COARSE);
        assert_eq!(facts(0, 0, 2, 1), 0);
        assert_eq!(facts(1, 0, 1, 0), COARSE);
        assert_eq!(facts(-1, 1, 2, 25), OVER | COARSE);
    }

    #[test]
    fn limits_and_units() {
        assert_eq!(facts(20, 2, 0, 35), CONSISTENT);
        assert_eq!(facts(20, 2, 10, 350_000_000_001), OVER);
        assert_eq!(facts(30, 4, 0, 100), CONSISTENT);
        assert_eq!(facts(91, 3, 0, 100), CONSISTENT);
        assert_eq!(facts(99_999_999, 0, 3, 99_999_999), CONSISTENT);
        assert_eq!(facts(99_999_999, 0, 4, 999_999_991), -1);
        assert_eq!(facts(1, 2, 15, 1), CONSISTENT);
        for (unit, places, mantissa) in [
            (-1, 0, 1),
            (5, 0, 1),
            (0, -1, 1),
            (0, 16, 1),
            (2, 0, -1),
            (4, 0, i64::MAX),
            (4, 15, 1_000_000_000_000_000),
        ] {
            assert_eq!(facts(1, unit, places, mantissa), -1);
        }
    }
}
