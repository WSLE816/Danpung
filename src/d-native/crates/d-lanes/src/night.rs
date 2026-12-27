// SPDX-License-Identifier: GPL-3.0-or-later
//! GPM, DiPO and the navigation app share the same passive day/night policy.
//! Binder reads, session identity and synchronization stay with the app.
use d_kitkat_rt::digits::{canonical, unsigned};

fn equals(a: &[u8], b: &[u8]) -> bool {
    a.len() == b.len() && a.iter().zip(b).all(|(x, y)| x == y)
}

// The strict projection table requires an active model for all actions.
// Passive display is also permitted on these direct builds without one.
// Never infer an active model for a shared image, a switch or a control.
fn display(words: &[i32]) -> Option<i32> {
    let [product_len, target_len, text @ ..] = words else {
        return None;
    };
    let mut buf = [0u8; 91];
    let bytes = buf.get_mut(..text.len())?;
    for (dest, &ch) in bytes.iter_mut().zip(text) {
        *dest = u8::try_from(ch).ok()?;
    }
    let (product, rest) = bytes.split_at_checked(usize::try_from(*product_len).ok()?)?;
    let (target, onebin) = rest.split_at_checked(usize::try_from(*target_len).ok()?)?;
    let direct = target.is_empty() && onebin.is_empty();
    let target = if direct {
        let (head, build) = product.split_at_checked(product.iter().position(|&c| c == b'.')?)?;
        match head {
            b"AX1" => b"ax1_kr".as_slice(),
            b"NEEV" => b"neev_kr",
            b"NX4" => b"nx4_kr",
            b"CEEV"
                if equals(build, b".KOR.0000.V039.001.260902")
                    || equals(build, b".KOR.S5W_M.V039.001.260902") =>
            {
                b"ceev_kr"
            }
            _ => return Some(0),
        }
    } else {
        target
    };
    if !d_common::projection_vehicle(product, target, onebin) {
        return Some(0);
    }
    let active = if target.is_empty() { onebin } else { target };
    let ax1 = equals(active, b"ax1_kr")
        || equals(active, b"/system/onebin/ax1_kr")
        || equals(active, b"/system/onebin/ax1_kr/");
    Some(if ax1 { 2 } else { 1 })
}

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

fn initial(words: &mut [i32], now: i64, current: i64) -> Option<i32> {
    let [gen, dim, light, ui, why, first, seq, lo, hi, mode, text @ ..] = words else {
        return None;
    };
    if text.is_empty() {
        return Some(2);
    }
    if text.len() > 91 || text.iter().filter(|&&v| v == 59).count() != 8 {
        return None;
    }
    let mut f = text.split(|&c| c == 59);
    if !matches!(f.next()?, [118, 49]) {
        return None;
    }
    if canonical(f.next()?)? != *gen {
        return Some(3);
    }
    if !matches!(f.next()?, [49]) {
        return Some(6);
    }
    let n = canonical(f.next()?)?;
    let m = canonical(f.next()?)?;
    let time = f.next()?;
    if n == 0 && m == -1 && matches!(time, [48]) {
        return Some(2);
    }
    if n <= 0 || !matches!(m, 0 | 1) || matches!(time, [48, ..]) {
        return None;
    }
    let time = unsigned(time)?;
    if time > now {
        return None;
    }
    let d = canonical(f.next()?)?;
    let l = canonical(f.next()?)?;
    let u = canonical(f.next()?)?;
    if !(-1..=3).contains(&d) || !(-1..=1).contains(&l) || !matches!(u, 0 | 16 | 32) {
        return None;
    }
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

pub(super) fn dispatch(op: i32, data: &mut [i32], now: i64, aux: i64) -> Option<i32> {
    match op {
        80 => Some(display(data).unwrap_or(0)),
        81 => match data {
            [dim, light] => Some(video(*dim, *light)),
            _ => None,
        },
        82 => reason(data),
        83 => palette(data, now, aux),
        84 => Some(initial(data, now, aux).unwrap_or(5)),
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
