// SPDX-License-Identifier: GPL-3.0-or-later
//! Numeric AA observations only. Route names and raw frame data are never accepted.
use core::mem::MaybeUninit;
use d_kitkat_rt::jni::{ByteArray, IntArray};

use d_kitkat_rt::numeric_line::Line;

#[inline(never)]
fn encode(v: &[i32], dst: &mut [u8], flags: i64, next: i64) -> Option<usize> {
    let &[seq, kind, bytes, parsed, selected, frame, gate, output, scan, level, fields, steps, unknown, _dest, overflow, dirs, shapes, rec, n, t, ref tail @ ..] =
        v
    else {
        return None;
    };
    if !(0..=64).contains(&n) || !(0..=32).contains(&t) {
        return None;
    }
    let (lanes, tail) = tail.split_at_checked(n as usize)?;
    let (tags, tail) = tail.split_at_checked((t as usize).checked_mul(4)?)?;
    let count = tail.len() / 6;
    if count > 64 || !tail.len().is_multiple_of(6) || selected < -1 || selected >= count as i32 {
        return None;
    }
    let mut line = Line(dst, 0);
    d_kitkat_rt::numeric_fields!(line,
        "navdiag v=1 seq=" => seq,
        " kind=" => kind,
        " bytes=" => bytes,
        " scan=" => scan,
        " parse=" => parsed,
        " level=" => level,
        " fields=" => fields,
        " steps=" => steps);
    line.add(b" lanes=")?;
    if lanes.is_empty() {
        line.add(b"-")?;
    }
    for (i, &size) in lanes.iter().enumerate() {
        line.sep(i)?;
        line.num(size)?;
    }
    d_kitkat_rt::numeric_fields!(line,
        " dirs=" => dirs,
        " shapes=" => shapes,
        " recfields=" => rec,
        " unknown=" => unknown,
        " overflow=" => i32::from(overflow != 0));
    line.field(
        b" tagcap=",
        i32::from(
            tags.as_chunks::<4>()
                .0
                .iter()
                .any(|[_, number, _, _]| *number > 65535),
        ),
    )?;
    line.add(b" tags=")?;
    if tags.is_empty() {
        line.add(b"-")?;
    }
    for (i, row) in tags.as_chunks::<4>().0.iter().enumerate() {
        let &[a, b, c, d] = row;
        line.sep(i)?;
        line.num(a)?;
        d_kitkat_rt::numeric_fields!(line,
            "." => b.min(65536),
            "." => c,
            "." => d);
    }
    line.field(b" psteps=", count as i32)?;
    line.add(b" planes=")?;
    if count == 0 {
        line.add(b"-")?;
    }
    let (mut directions, mut marked) = (0i32, 0i32);
    for (i, row) in tail.as_chunks::<6>().0.iter().enumerate() {
        let &[size, d, _, _, m, u] = row;
        directions = directions.checked_add(d)?;
        marked = marked.checked_add(m)?.checked_add(u)?;
        line.sep(i)?;
        line.num(size)?;
    }
    d_kitkat_rt::numeric_fields!(line,
        " pdirs=" => directions,
        " prec=" => marked,
        " selected=" => selected,
        " frame=" => frame,
        " gate=" => gate,
        " output=" => output);
    // Maps uses destination[0].2.2 for charger power. Other providers
    // need not. This is a diagnostic band, never a vehicle command or
    // confirmation that the last request opened the right destination.
    if flags == 7 && kind == 0x8006 && parsed == 2 {
        let band = match next {
            1..=50_000 => 1,
            50_001..=2_147_483_647 => 2,
            _ => 0,
        };
        line.field(b" evnext=", band)?;
    }
    if selected >= 0 {
        let &[size, d, reason, shape, m, u] = tail.as_chunks::<6>().0.get(selected as usize)?;
        d_kitkat_rt::numeric_fields!(line,
            "\nnavlane v=1 seq=" => seq,
            " step=" => selected,
            " lanes=" => size,
            " dirs=" => d,
            " unrep=" => reason,
            " pshape=" => shape,
            " rec=" => m,
            " unkrec=" => u);
    }
    Some(line.1)
}

#[inline(never)]
pub(super) fn observation(array: &IntArray<'_>, bytes: &ByteArray<'_>, flags: i64, next: i64) -> Option<i32> {
    let mut words = [MaybeUninit::uninit(); 596];
    let input = array.read_all(&mut words).ok()?;
    let mut line = [0u8; 2048];
    let len = encode(input, &mut line, flags, next)?;
    bytes.write(0, line.get(..len)?).ok()?;
    Some(len as i32)
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn numeric_record_is_bounded() {
        let mut buf = [0u8; 1024];
        let mut v = [
            8, 32774, 490, 1, 0, 2, 1, 1, 1, -1, 100, 1, 1, 0, 1, 2, 2, 1, 1, 1, 4, 2, 100000, 2,
            1, 4, 2, 0, 2, 1, 1,
        ];
        let n = encode(&v, &mut buf, 0, 0).unwrap();
        let s = core::str::from_utf8(&buf[..n]).unwrap();
        assert!(s.contains("overflow=1 tagcap=1 tags=2.65536.2.1 psteps=1 planes=4 pdirs=2 prec=2"));
        assert!(s.ends_with(
            "\nnavlane v=1 seq=8 step=0 lanes=4 dirs=2 unrep=0 pshape=2 rec=1 unkrec=1"
        ));
        assert!(encode(&v, &mut buf[..n - 1], 0, 0).is_none());
        v[19] = 33;
        assert!(encode(&v, &mut buf, 0, 0).is_none());
        assert!(encode(&v[..4], &mut buf, 0, 0).is_none());
    }
}
