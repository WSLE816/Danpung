// SPDX-License-Identifier: GPL-3.0-or-later
//! DTB1 records received in app_process. A diagnostic tap can inspect all
//! seven kinds but only the primary worker is allowed to issue a stock turn.
//! Validate on the receiver, before Java unpacks or calls the stock method.

use super::wire::Output;

// Zero denotes the read-only observer. Primary sequences start at one,
// must be consecutive and skip zero at wrap. Check before allocating a body.
pub(super) fn header(expected: i32, input: &[u8], out: &mut Output<'_>) -> Option<()> {
    let [magic, descriptor, counter, reserved] =
        <&[[u8; 4]; 4]>::try_from(input.as_chunks::<4>().0).ok()?;
    let [kind, flags, low, high] = *descriptor;
    let n = i32::from(u16::from_le_bytes([low, high]));
    let seq = i32::from_le_bytes(*counter);
    let needed = capability(i32::from(kind), n);
    if input.len() != 16
        || magic != b"DTB1"
        || flags != 0
        || seq == 0
        || *reserved != [0; 4]
        || needed == 0
        || expected != 0 && seq != expected
    {
        return None;
    }
    out.int(i32::from(kind))?;
    out.int(n)?;
    out.int(seq)?;
    out.int(if expected == 0 {
        0
    } else if seq == -1 {
        1
    } else {
        seq.wrapping_add(1)
    })?;
    out.int(needed)
}

/// Select the wire status and compute the CRC against the same payload.
/// 4..7 are local bridge events. Only 0..3 ever appear on the DTB1 wire.
/// A completed write is an observation, never a request for another write.
pub(super) fn answer(
    tag: i32, seq: i32, caps: i32, body: &[u8], out: &mut Output<'_>,
) -> Option<()> {
    let kind = tag & 255;
    const ALL: i32 = 63;
    const BOUND: i32 = 0x100 | ALL;
    let status = match (tag >> 8, kind) {
        (4, 0) if caps & !ALL == 0 => if caps == ALL { 0 } else { 2 },
        (5, 0) if caps & !ALL == 0 || caps == BOUND => if caps == BOUND { 0 } else { 2 },
        (mode @ (6 | 7), 1..=7) if caps & !ALL == 0 => {
            let needed = capability(kind, body.len() as i32);
            if !valid(kind, 0, body) { 1 }
            else if mode == 6 && caps & needed == needed { 0 }
            else { 2 }
        }
        (status @ (0 | 3), 1) if caps == BOUND && valid(kind, 1, body) => status,
        (status @ (1 | 2), 1..=7) => status,
        _ => return None,
    };
    response(kind | (status << 8), seq, caps, body, out)
}

fn response(
    tag: i32,
    seq: i32,
    caps: i32,
    body: &[u8],
    out: &mut Output<'_>,
) -> Option<()> {
    let status = u8::try_from(tag >> 8).ok()?;
    let kind = tag as u8;
    let hello = kind == 0;
    if status > 3
        || (caps & !0x13f) != 0
        || if hello {
            !body.is_empty() || seq != 0 || !matches!(status, 0 | 2)
        } else {
            seq == 0 || capability(i32::from(kind), body.len() as i32) == 0
        }
    {
        return None;
    }
    out.bytes(b"DTB1")?;
    out.bytes(&[
        if hello { 0 } else { kind | 128 },
        status,
        if hello { 0 } else { 4 },
        0,
    ])?;
    out.bytes(&seq.to_le_bytes())?;
    out.bytes(&caps.to_le_bytes())?;
    if !hello {
        out.bytes(&d_common::crc32(body).to_le_bytes())?;
    }
    Some(())
}

pub(super) fn capability(kind: i32, length: i32) -> i32 {
    match (kind, length) {
        (1, 36) => 1,
        (2, 81) => 2,
        (3, 16) => 4,
        (4, 20) => 8,
        (5, 88) => 16,
        (6, 2..=4096) => 32,
        (7, 96) => 63,
        _ => 0,
    }
}

fn turn(words: &[[u8; 4]], primary: bool) -> bool {
    let [kind, side, angle, dist, err, which, scale, bar, bar_err] = words else {
        return false;
    };
    let direction = f32::from_le_bytes(*angle);
    let meters = f32::from_le_bytes(*dist);
    if !primary {
        return direction.is_finite() && meters.is_finite();
    }
    // NavigationCluster normalizes out-of-domain values, e.g. bar -1 to
    // bar 15 with error -2. An unchanged call is the only admissible one.
    let int = |x: &[u8; 4]| i32::from_le_bytes(*x);
    (0..=65535).contains(&int(kind))
        && (0..=65535).contains(&int(side))
        && (0.0..=360.0).contains(&direction)
        && (0.0..=f32::MAX).contains(&meters)
        && (-3..=0).contains(&int(err))
        && (0..=4).contains(&int(which))
        && matches!(int(scale), 0..=4 | 15)
        && (0..=100).contains(&int(bar))
        && (-2..=0).contains(&int(bar_err))
}

fn summary(words: &[[u8; 4]]) -> bool {
    let Some((fields, tail)) = words.split_first_chunk::<8>() else {
        return false;
    };
    let [kind, count, primary, turn, step, lanes, meters, unit] = fields.map(i32::from_le_bytes);
    let ok = match kind {
        0x8006 => {
            (0..=64).contains(&count)
                && (-1..count).contains(&primary)
                && meters == -1
                && unit == -1
                && (if primary < 0 {
                    turn == -1
                } else {
                    matches!(turn,3..=29|32..=50)
                })
                && (-1..count).contains(&step)
                && (-1..=16).contains(&lanes)
                && (step < 0) == (lanes == 0)
        }
        0x8007 => [count, primary, turn, step, lanes] == [-1; 5] && meters >= -1 && unit >= -1,
        _ => false,
    };
    ok && tail.iter().enumerate().all(|(i, b)| {
        let x = u32::from_le_bytes(*b);
        ((i as i32) < lanes || x == 0) && x <= 0x3ffff && ((x >> 9) & !x) == 0
    })
}

pub(super) fn valid(kind: i32, role: i32, bytes: &[u8]) -> bool {
    if capability(kind, bytes.len() as i32) == 0 {
        return false;
    }
    match (role, kind) {
        (0 | 1, 1) => turn(bytes.as_chunks::<4>().0, role == 1),
        (0, 2) => bytes.first() == Some(&0xf1),
        (0, 3..=5) => true,
        (0, 6) => matches!(bytes, [0xf2, 0] | [0xf2, _, _, ..]),
        (0, 7) => summary(bytes.as_chunks::<4>().0),
        _ => false,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn only_a_bound_primary_can_claim_a_write_and_verification_is_read_only() {
        let answer_code = |tag, caps, payload: &[u8]| {
            let mut bytes = [0;20];
            let mut out = Output::new(&mut bytes);
            answer(tag, i32::from(!payload.is_empty()), caps, payload, &mut out)?;
            out.slice().get(5).copied()
        };
        let turn = [0;36];
        let mut lane = [0;81];
        lane[0] = 0xf1;
        for caps in 0..=63 {
            assert_eq!(answer_code(4 << 8, caps, &[]), Some(if caps == 63 {0} else {2}));
            assert_eq!(answer_code(5 << 8, caps, &[]), Some(2));
            assert_eq!(answer_code(0x601, caps, &turn), Some(if caps & 1 == 1 {0} else {2}));
            assert_eq!(answer_code(0x602, caps, &lane), Some(if caps & 2 == 2 {0} else {2}));
            assert_eq!(answer_code(0x702, caps, &lane), Some(2));
            assert_eq!(answer_code(0x702, caps, &[0;81]), Some(1));
            assert_eq!(answer_code(1, caps, &turn), None);
        }
        assert_eq!(answer_code(5 << 8, 319, &[]), Some(0));
        assert_eq!(answer_code(4 << 8, 319, &[]), None);
        assert_eq!(answer_code(0x601, 319, &turn), None);
        assert_eq!(answer_code(1, 319, &turn), Some(0));
        assert_eq!(answer_code(2, 319, &lane), None);
        assert_eq!(answer_code(0x301, 319, &turn), Some(3));
        assert_eq!(answer_code(0x801, 319, &turn), None);
    }

    #[test]
    fn frame_headers_and_replies_keep_roles_distinct() {
        let mut packet = *b"DTB1\x01\0\x24\0\xff\xff\xff\xff\0\0\0\0";
        for (expected, next) in [(-1, 1i32), (0, 0)] {
            let mut bytes = [0; 20];
            let mut output = Output::new(&mut bytes);
            header(expected, &packet, &mut output).unwrap();
            assert_eq!(
                output.slice(),
                [1, 36, -1, next, 1].map(i32::to_be_bytes).concat()
            );
        }
        assert!(header(1, &packet, &mut Output::new(&mut [0; 20])).is_none());
        for i in [0, 1, 4, 5, 6, 7, 12, 13, 14, 15] {
            packet[i] ^= 1;
            assert!(header(0, &packet, &mut Output::new(&mut [0; 20])).is_none());
            packet[i] ^= 1;
        }
        packet[8..12].fill(0);
        assert!(header(0, &packet, &mut Output::new(&mut [0; 20])).is_none());
        let mut bytes = [0; 20];
        let mut wire = Output::new(&mut bytes);
        response(0, 0, 319, &[], &mut wire).unwrap();
        assert_eq!(wire.slice(), b"DTB1\0\0\0\0\0\0\0\0\x3f\x01\0\0");
        assert!(response(0, 1, 63, &[], &mut Output::new(&mut bytes)).is_none());
        let mut wire = Output::new(&mut bytes);
        response(0x301, -1, 319, &[0; 36], &mut wire).unwrap();
        assert_eq!(
            &wire.slice()[..16],
            b"DTB1\x81\x03\x04\0\xff\xff\xff\xff\x3f\x01\0\0"
        );
        assert_eq!(&wire.slice()[16..], d_common::crc32(&[0; 36]).to_le_bytes());
    }
    #[test]
    fn roles_and_exact_sizes() {
        let lengths = [0, 36, 81, 16, 20, 88, 2, 96];
        for kind in 0..9 {
            for n in 0..=4097 {
                let expected = match kind {
                    0 | 8 => false,
                    6 => (2..=4096).contains(&n),
                    _ => lengths[kind] == n,
                };
                assert_eq!(capability(kind as i32, n) > 0, expected);
            }
        }
        for (i, &n) in lengths.iter().enumerate() {
            let mut record = std::vec![0;n as usize];
            if i == 2 {
                record[0] = 0xf1;
            }
            if i == 6 {
                record[0] = 0xf2;
            }
            assert_eq!(valid(i as i32, 1, &record), i == 1);
            assert!(!valid(i as i32, 2, &record));
        }
    }
    #[test]
    fn tap_and_primary_are_independent() {
        let mut sample = [0; 36];
        for angle in [-1.0f32, 360.125, f32::NAN, f32::INFINITY, 360.0, -0.0] {
            sample[8..12].copy_from_slice(&angle.to_le_bytes());
            assert_eq!(valid(1, 0, &sample), angle.is_finite());
            assert_eq!(valid(1, 1, &sample), (0.0..=360.0).contains(&angle));
        }
        sample[28..32].copy_from_slice(&(-1_i32).to_le_bytes());
        assert!(!valid(1, 1, &sample));
    }
    #[test]
    fn only_a_subset_of_signalled_directions_can_be_preferred() {
        let mut sample = [0; 96];
        for (buf, v) in sample
            .chunks_exact_mut(4)
            .zip([0x8006i32, 1, 0, 3, 0, 1, -1, -1])
        {
            buf.copy_from_slice(&v.to_le_bytes());
        }
        for mask in 0_i32..=0x3ffff {
            sample[32..36].copy_from_slice(&mask.to_le_bytes());
            assert_eq!(
                valid(7, 0, &sample),
                mask & 511 == (mask & 511) | (mask >> 9)
            );
        }
        sample[36] = 1;
        assert!(!valid(7, 0, &sample));
    }
}
