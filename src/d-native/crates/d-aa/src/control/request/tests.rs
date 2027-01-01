// SPDX-License-Identifier: GPL-3.0-or-later
use super::*;

#[test]
fn property_keeps_absolute_offsets_and_mixed_kinds() {
    // Wrapper + vendor field. Echo only the inner property.
    let inner = [10, 8, 8, 9, 18, 4, 18, 2, 1, 4, 24, 0];
    assert_eq!(property(&inner, 12), Some([9, 3, 5, 0, 3, 14, 22]));
    assert_eq!(
        property(&[8, 9, 18, 4, 16, 1, 24, 2], 0),
        Some([9, 2, 0, 3, 2, 0, 8])
    );
    assert_eq!(
        property(&[8, 9, 18, 4, 8, 3, 16, 1], 0),
        Some([9, 3, 1, 0, 3, 0, 8])
    );
    assert_eq!(
        property(&[8, 9, 18, 4, 8, 2, 16, 1], 0),
        Some([9, 2, 0, 1, 2, 0, 8])
    );
    assert_eq!(property(&[8, 9, 18, 3, 18, 1, 128], 0), None);
    assert_eq!(property(&[10, 4, 10, 2, 8, 9], 0), None);
    // A truncated area before a valid wrapper must not become a writable actuator.
    assert_eq!(property(&[18, 1, 42, 10, 2, 8, 9], 0), None);
    assert_eq!(
        property(&[8, 9, 18, 2, 16, 1, 18, 2, 24, 4], 0),
        Some([9, 2, 4, 0, 2, 0, 10])
    );
}

#[test]
fn reject_truncation_and_varint_overflow() {
    assert_eq!(property(&[8, 128], 0), None);
    assert_eq!(
        property(&[8, 128, 128, 128, 128, 128, 128, 128, 128, 128, 2], 0),
        None
    );
    assert_eq!(property(&[0], 0), None);
    assert_eq!(property(&[8, 1, 25, 0, 0], 0), None);
    let mut dst = [0; 7];
    for bytes in [&[][..], &[0x80], &[0x80, 1, 10], &[0x80, 1, 10, 1]] {
        assert_eq!(read(SET, bytes, 0, 0, &mut dst), None);
    }
    assert_eq!(read(0, &[8, 1], MAX_MESSAGE, 0, &mut dst), None);
    assert_eq!(read(0, &[8, 1], 1, 0, &mut [0; 3]), None);
    assert_eq!(
        read(LISTEN, &[128, 3, 10, 0, 10, 0], 0, 1, &mut dst),
        Some((-2, 0))
    );
}

#[test]
fn set_reply_carries_opaque_id_and_raw_float_bits() {
    let msg = [
        128, 1, 26, 3, 0xff, 0, 0x80, 18, 5, 21, 1, 0, 192, 127, 10, 2, 8, 9,
    ];
    let mut dst = [0; 6];
    assert_eq!(read(SET, &msg, 0, 0, &mut dst), Some((1, 6)));
    assert_eq!(dst, [16, 18, 2, 0x7fc0_0001, 4, 7]);
    assert_eq!(
        read(SET, &[128, 1, 10, 0, 18, 2, 24, 2], 0, 0, &mut dst),
        Some((1, 6))
    );
    assert_eq!(dst, [4, 4, 3, -1, -1, -1]);
}

#[test]
fn incoming_requests_keep_channel_13_type_and_rejection_separate() {
    let mut note = [0; 4];
    for kind in 0..=65535 {
        let mode = match kind {
            0x8003 => 1,
            0x8001 => 2,
            _ => 0,
        };
        assert_eq!(route(&mut note, 2, kind, None), Some(mode));
        if mode == 0 {
            assert_eq!(note, [12, kind, 2, if kind == 0x8006 { 1 } else { 2 }]);
        }
    }
    assert_eq!(route(&mut note, 1, 0, None), Some(0));
    assert_eq!(note, [12, 0, 1, 1]);
    assert_eq!(route(&mut note, 8193, LISTEN, None), None);
    assert_eq!(route(&mut note, 6, ACTION, Some(-1)), Some(0));
    assert_eq!(note, [12, 0x8006, 6, 1]);
    assert_eq!(route(&mut note, 6, ACTION, Some(9)), Some(0));
    assert_eq!(note, [10, 9, 0, 0]);
}
