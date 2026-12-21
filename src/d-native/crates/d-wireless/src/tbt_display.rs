// SPDX-License-Identifier: GPL-3.0-or-later
//! CarPlay 0x5201 display facts for the current turn only.
//! The app validates item identity, type and decimal syntax. Carry the count
//! of decimal places separately: "0.1" and "0.10" imply different precision.

const CONSISTENT: i32 = 1;
const COARSE: i32 = 2;
const ROUNDED: i32 = 4;
const OVER: i32 = 8;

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
    let scale = match unit {
        0 => 1000.0,   // km
        1 => 1609.344, // mi
        2 => 1.0,      // m
        3 => 0.9144,   // yd
        4 => 0.3048,   // ft
        _ => return -1,
    };
    let mut denominator: f64 = 1.0;
    for _ in 0..decimals {
        denominator *= 10.0;
    }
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
