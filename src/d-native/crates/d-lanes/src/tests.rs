// SPDX-License-Identifier: GPL-3.0-or-later
use super::lanes::{aa_frame, aa_step_hint, cp_frame, encode_lane, recolour_frame, AA_INPUT_BYTES};

type Arrow = (u8, u8); // (direction, colour)
type Lane = (u8, [u8; 3]);
const LEGACY: i32 = 1 << 26;
const ATLAS: [([u8; 3], [u8; 3]); 9] = [
    ([1, 7, 0], [9, 12, 0]),
    ([1, 8, 0], [9, 13, 0]),
    ([1, 3, 0], [16, 18, 0]),
    ([1, 2, 0], [16, 19, 0]),
    ([7, 5, 0], [14, 10, 0]),
    ([8, 5, 0], [15, 10, 0]),
    ([1, 3, 4], [42, 44, 45]),
    ([1, 7, 5], [37, 39, 56]),
    ([1, 3, 7], [47, 49, 53]),
];

fn pack(arrows: &[Arrow]) -> i32 {
    assert!(arrows.len() <= 3);
    arrows
        .iter()
        .zip([4, 12, 20])
        .fold(arrows.len() as i32, |p, (&(a, c), shift)| {
            p | (i32::from(a | c << 4) << shift)
        })
}

#[test]
fn cp_batch_matches_single_lane_for_every_slot_mark_status_and_hint() {
    let mut tested = 0;
    let mut input = std::vec::Vec::with_capacity(3);
    for value in 0..729 {
        let geometry = [(value % 9) as u8, (value / 9 % 9) as u8, (value / 81) as u8];
        for info in 0..32u8 {
            let has_mark = geometry
                .iter()
                .enumerate()
                .any(|(j, &code)| code != 0 && info & (1 << j) != 0);
            input.clear();
            for (j, &code) in geometry.iter().enumerate() {
                if code == 0 {
                    continue;
                }
                let marked = info & (1 << j) != 0;
                let raw = i32::from(info >> 3) - 1;
                let colour = if raw == 0 || (raw >= 1 && has_mark && !marked) {
                    3
                } else if raw == 2 && marked {
                    2
                } else {
                    1
                };
                input.push((code, colour));
            }
            for hint in 0..=8 {
                let mut f = [0x77; 81];
                f[0] = 0xf1;
                f[1] = 1;
                f[19..22].copy_from_slice(&geometry);
                let expected = encode_lane(0, 1, pack(&input), hint);
                let got =
                    cp_frame(&mut f, u64::from(info), hint).map(|()| (f[3], [f[19], f[20], f[21]]));
                assert_eq!(got, expected, "{geometry:?} {info} {hint}");
                assert!(f[4..19].iter().chain(&f[22..]).all(|&v| v == 0x77));
                tested += 1;
            }
        }
    }
    assert_eq!(tested, 209952);
}

#[test]
fn aa_batch_compares_all_three_token_rows_against_scalar_encoding() -> Result<(), &'static str> {
    let shapes = [1, 8, 2, 7, 3, 6, 4, 5, 5];
    let mut tested = 0;
    for mut value in 0..27usize.pow(3) {
        let mut tokens = [3, 0, 0, 0];
        let mut row = [(0, 0); 3];
        for (entry, token) in row.iter_mut().zip(&mut tokens[1..]) {
            let v = value % 27;
            value /= 27;
            let shape = *shapes.get(v % 9).ok_or("invalid AA shape index")?;
            let colour = *[1, 3, 2].get(v / 9).ok_or("invalid AA colour index")?;
            *entry = (shape, colour);
            *token = (v % 9 + 1 + (v / 9) * 16) as u8;
        }
        let mut rec = 0u16;
        for (code, colour) in row {
            if colour == 2 {
                rec |= 1 << code;
            }
        }
        for mode in 0..4 {
            let adjusted = row.map(|(code, colour)| match colour {
                2 if mode & 2 == 0 => (code, 1),
                3 if mode & 1 == 0 || rec == 0 => (code, 1),
                _ => (code, colour),
            });
            for kind in [0, 5, 6] {
                let mut hint = aa_step_hint(kind, 0, 0);
                if hint == 0 && rec.count_ones() == 1 {
                    hint = rec.trailing_zeros() as i32;
                }
                let expected = encode_lane(0, 1, pack(&adjusted), hint);
                let result = aa_frame(&tokens, kind, mode).map(|f| (f[3], [f[19], f[20], f[21]]));
                assert_eq!(result, expected, "{tokens:?} {kind} {mode}");
                tested += 1;
            }
        }
    }
    assert_eq!(tested, 236196);
    Ok(())
}

#[test]
fn whole_frame_bounds_and_cross_lane_recommendations() -> Result<(), &'static str> {
    let mut max = [0x11; AA_INPUT_BYTES];
    let (rows, remainder) = max.as_chunks_mut::<17>();
    assert!(remainder.is_empty());
    for row in rows {
        row[0] = 16;
    }
    max[AA_INPUT_BYTES - 1] = 0x24;
    let frame = aa_frame(&max, 0, 3).ok_or("maximum AA frame rejected")?;
    assert_eq!(&frame[..3], &[0xf1, 16, 0]);
    assert_eq!(&frame[3..18], &[3; 15]);
    assert_eq!(frame[18], 9);
    assert_eq!(&frame[64..], &[9, 12, 0]);
    assert!(aa_frame(&max[..AA_INPUT_BYTES - 1], 0, 3).is_none());
    assert!(aa_frame(&[1; 34], 0, 3).is_none());
    assert!(aa_frame(&[1, 2], 0, 4).is_none());
    let invalid: &[&[u8]] = &[
        &[],
        &[0],
        &[1],
        &[1, 0],
        &[1, 10],
        &[1, 0x31],
        &[17; 18],
        &[4, 1, 2, 3, 4],
        &[1, 5, 1, 0xff],
    ];
    for row in invalid {
        assert!(aa_frame(row, 0, 3).is_none(), "{row:?}");
    }
    let mut f = [0; 43];
    f[0] = 0xf1;
    f[1] = 1;
    f[19] = 7;
    assert!(cp_frame(&mut f[..42], 0, 0).is_none());
    assert!(cp_frame(&mut f, 0x20, 0).is_none());
    assert!(cp_frame(&mut f, 0, 9).is_none());
    f[1] = 9;
    assert!(cp_frame(&mut f, 0, 0).is_none());
    Ok(())
}

fn wire_family(code: u8) -> Result<u8, std::string::String> {
    Ok(match code {
        0 => 0,
        1 | 9 | 16 | 42 | 37 | 47 => 1,
        2 | 3 | 4 | 18 | 19 | 44 | 45 | 49 => 2,
        6 | 7 | 8 | 12 | 13 | 14 | 15 | 39 | 53 => 3,
        5 | 10 | 56 => 4,
        _ => return Err(std::format!("unknown emitted atlas code {code}")),
    })
}

fn lane_colours(status: u8) -> [u8; 3] {
    [status & 3, status >> 2 & 3, status >> 4 & 3]
}

#[test]
fn direct_atlas_slots_and_colours() -> Result<(), &'static str> {
    for (arrows, codes) in ATLAS {
        let size = if arrows[2] == 0 { 2 } else { 3 };
        for i in 0..3usize.pow(size as u32) {
            let mut input = [(0, 0); 3];
            let mut colours = [0; 3];
            let mut n = i;
            let slots = input.get_mut(..size).ok_or("invalid atlas entry")?;
            for ((slot, colour), arrow) in slots.iter_mut().zip(&mut colours).zip(arrows) {
                *colour = 1 + (n % 3) as u8;
                *slot = (arrow, *colour);
                n /= 3;
            }
            let packed = pack(slots);
            let got = encode_lane(0, 1, packed, 0);
            if size == 3 && !(colours[0] == colours[1] && colours[1] == colours[2]) {
                if let Some((_, shapes)) = got {
                    assert_eq!(shapes[2], 0);
                }
            } else if size == 2 && colours[..2] == [3, 1] {
                assert_eq!(got, Some((1, [arrows[1], 0, 0])));
            } else {
                if colours[0] == 3 && colours[1..].contains(&2) {
                    colours[0] = 1;
                }
                assert_eq!(
                    got,
                    Some((colours[0] | colours[1] << 2 | colours[2] << 4, codes))
                );
            }
        }
    }
    Ok(())
}

fn check_recolour(lane: Lane, target: u8, dim: i32, hl: bool) -> Result<(), std::string::String> {
    let (st, codes) = lane;
    let colours = lane_colours(st);
    let [a, b, c] = codes.map(wire_family);
    let families = [a?, b?, c?];
    let matched = families
        .into_iter()
        .zip(colours)
        .any(|(family, colour)| family == target && colour != 0);
    // One lane suffices to check frameBytes's header/count/length checks and
    // each active slot's wire code. The Java consumer is updated on track T2.
    let mut frame = [0; 81];
    frame[0] = 0xf1;
    frame[1] = 1;
    frame[3] = 0xc0 | st;
    frame[19..22].copy_from_slice(&codes);
    let mut expected = frame;
    let mut out = colours;
    for (s, ((colour, code), family)) in out.iter_mut().zip(codes).zip(families).enumerate() {
        if code != 0 {
            if target == family {
                if hl {
                    *colour = 2;
                }
            } else if (dim == 2 && !(s == 0 && matched)) || (dim == 1 && !matched) {
                *colour = 3;
            }
        }
    }
    if out[0] == 3 && out[1..].contains(&2) {
        out[0] = 1;
    }
    expected[3] = 0xc0 | out[0] | out[1] << 2 | out[2] << 4;
    assert_eq!(
        recolour_frame(&mut frame, i32::from(target), dim, hl),
        i32::from(matched)
    );
    assert_eq!(frame, expected);
    Ok(())
}

const POSITIONS: [(i32, i32); 4] = [(0, 1), (0, 3), (1, 3), (2, 3)];

fn check_permutations(sorted: &[Arrow]) -> Result<usize, std::string::String> {
    let unpermuted = pack(sorted);
    let words: &[i32] = match *sorted {
        [_] => &[unpermuted],
        [a, b] => &[unpermuted, pack(&[b, a])],
        [a, b, c] => &[
            unpermuted,
            pack(&[b, a, c]),
            pack(&[a, c, b]),
            pack(&[b, c, a]),
            pack(&[c, a, b]),
            pack(&[c, b, a]),
        ],
        _ => return Err("expected one to three arrows".into()),
    };
    let mut input_families = 0;
    let mut cyan_families = 0u8;
    let mut mask = 0u16;
    for &(a, c) in sorted {
        mask |= 1 << a;
        let family = wire_family(a)?;
        input_families |= 1 << family;
        if c == 2 {
            cyan_families |= 1 << family;
        }
    }
    let legacy = if let [only] = sorted {
        Some((1, [only.0, 0, 0]))
    } else {
        ATLAS
            .iter()
            .find(|(dirs, _)| {
                dirs.iter()
                    .filter(|&&a| a != 0)
                    .fold(0u16, |m, &a| m | (1 << a))
                    == mask
            })
            .map(|(_, codes)| (if sorted.len() == 2 { 5 } else { 21 }, *codes))
    };
    let mut checked = 0usize;
    for (index, count) in POSITIONS {
        for (hint, target) in (0..=8).zip((1..=4).cycle()) {
            let canonical = encode_lane(index, count, unpermuted, hint);
            for &packed in words {
                checked = checked.checked_add(1).ok_or("lane case count overflow")?;
                let got = encode_lane(index, count, packed, hint);
                // ⑦ All permutations agree. ⑩ No inferred legacy colours,
                // geometric hints or dropped arrows, even for adversarial colours.
                assert_eq!(got, canonical);
                assert_eq!(encode_lane(index, count, LEGACY | packed, hint), legacy);
                // ⑧ Unbound/derived CP maneuvers can only supply zero to JNI.
                // With opposing equally ranked arrows the only valid discriminator
                // for zero is lane geometry. Single and interior lanes conflict.
                if let [a, b] = sorted {
                    if hint == 0 && a.1 == b.1 && input_families == (1 << 2 | 1 << 3) {
                        let expected = match (index, count) {
                            (0, 3) => Some((b.1, [b.0, 0, 0])),
                            (2, 3) => Some((a.1, [a.0, 0, 0])),
                            _ => None,
                        };
                        assert_eq!(got, expected);
                    }
                }
                if cyan_families.is_power_of_two() {
                    assert!(got.is_some());
                }
                let Some((st, codes)) = got else { continue };
                let colours = lane_colours(st);
                let mut kept_cyan = 0u8;
                // ① overlay, ② occlusion, ③ third slot, ④ recognised wire
                // codes and slot colours, ⑤ recommendation, ⑥ no new family.
                assert!(!matches!(st, 7 | 11));
                assert!(!(colours[0] == 3 && colours[1..].contains(&2)));
                assert_ne!(codes[0], 0);
                for (code, colour) in codes.into_iter().zip(colours) {
                    let f = wire_family(code)?;
                    assert_eq!(f != 0, colour != 0);
                    if f != 0 {
                        assert!(input_families & (1 << f) != 0);
                        assert!(codes[1] == 0 || code > 8);
                        if colour == 2 {
                            kept_cyan |= 1 << f;
                        }
                    }
                }
                if cyan_families.is_power_of_two() {
                    assert_eq!(kept_cyan, cyan_families);
                }
                // ⑨ Check output including both secondary colour fields, high
                // bits and all untouched bytes across the full matrix.
                check_recolour(
                    (st, codes),
                    target,
                    index.checked_add(hint).ok_or("lane hint overflow")? % 3,
                    hint % 2 == 0,
                )?;
            }
        }
    }
    Ok(checked)
}

#[test]
fn exhaustive_345600() -> Result<(), std::string::String> {
    let start = std::time::Instant::now();
    let mut count = [0; 3];
    for a in 1..=8 {
        for ca in 1..=3 {
            count[0] += check_permutations(&[(a, ca)])?;
            for b in a + 1..=8 {
                for cb in 1..=3 {
                    count[1] += check_permutations(&[(a, ca), (b, cb)])?;
                    for c in b + 1..=8 {
                        for cc in 1..=3 {
                            count[2] += check_permutations(&[(a, ca), (b, cb), (c, cc)])?;
                        }
                    }
                }
            }
        }
    }
    assert_eq!(count, [864, 18_144, 326_592]);
    std::println!("345,600 cases / 10 invariants: {:?}", start.elapsed());
    Ok(())
}

#[test]
fn input_validation_and_family_collapsing() {
    let one = pack(&[(7, 2)]);
    for (i, n, p, h) in [
        (-1, 3, one, 0),
        (2, 2, one, 0),
        (0, 17, one, 0),
        (0, 1, one, -1),
        (0, 1, one, 9),
        (0, 1, one | 4, 0),
        (0, 1, one | 1 << 30, 0),
        (0, 1, pack(&[(9, 2)]), 0),
        (0, 1, pack(&[(7, 0)]), 0),
        (0, 1, one | 0x1000, 0),
        (0, 1, 0, 0),
    ] {
        assert_eq!(encode_lane(i, n, p, h), None);
    }
    assert_eq!(
        encode_lane(0, 1, pack(&[(8, 1), (8, 2)]), 0),
        Some((2, [8, 0, 0]))
    );
    assert_eq!(
        encode_lane(0, 1, LEGACY | pack(&[(8, 1), (8, 2)]), 0),
        Some((1, [8, 0, 0]))
    );
    let straight_uturn = pack(&[(5, 2), (1, 2)]);
    for h in 0..=8 {
        assert_eq!(
            encode_lane(0, 1, straight_uturn, h),
            Some((2, [if h == 5 { 5 } else { 1 }, 0, 0]))
        );
    }
    assert_eq!(
        encode_lane(0, 1, pack(&[(2, 1), (4, 1), (1, 1)]), 0),
        Some((5, [16, 18, 0]))
    );
    assert_eq!(
        encode_lane(0, 1, pack(&[(2, 1), (4, 1), (1, 1)]), 2),
        Some((5, [16, 19, 0]))
    );
}

#[test]
fn recolour_bounds_and_third_slot() -> Result<(), &'static str> {
    let mut frame = [0x55; 256];
    frame[0] = 0xf1;
    frame[1] = 16;
    frame[18] = 0xf3; // third slot active while second is disabled
    frame[64..67].copy_from_slice(&[47, 49, 53]);
    assert_eq!(recolour_frame(&mut frame, 3, 0, true), 1);
    assert_eq!(frame[18], 0xe1);
    for n in [0, 1, 2, 66] {
        let mut short = [0xfa; 66];
        short[0] = 0xf1;
        short[1] = 1;
        let before = short;
        let prefix = short.get_mut(..n).ok_or("short frame fixture length")?;
        assert_eq!(recolour_frame(prefix, 2, 0, true), -1);
        assert_eq!(short, before);
    }
    for n in [257usize, 258, 512] {
        let mut wide = std::vec![0u8; n];
        for (i, b) in wide.iter_mut().enumerate() {
            *b = ((i * 29) ^ 0x5a) as u8;
        }
        let header = wide
            .first_chunk_mut::<67>()
            .ok_or("missing wide frame header")?;
        header[0] = 0xf1;
        header[1] = 16;
        header[18] = 0xf3;
        header[64..67].copy_from_slice(&[47, 49, 53]);
        let tail_before = wide.get(67..).ok_or("missing wide frame tail")?.to_vec();
        assert_eq!(recolour_frame(&mut wide, 3, 0, true), 1);
        assert_eq!(wide.get(18), Some(&0xe1));
        assert_eq!(wide.get(67..), Some(tail_before.as_slice()));
    }
    for (tag, count, fam) in [
        (0, 1, 1),
        (0xf1, 0, 1),
        (0xf1, 17, 1),
        (0xf1, 1, 0),
        (0xf1, 1, 5),
    ] {
        frame[0] = tag;
        frame[1] = count;
        let before = frame;
        assert_eq!(recolour_frame(&mut frame, fam, 0, true), -1);
        assert_eq!(frame, before);
    }
    Ok(())
}

#[test]
fn aa_semantic_step_table() {
    for t in -1..=51 {
        let expected = match t {
            1 | 2 | 19 | 20 | 37..=40 | 47..=50 => 1,
            3 | 13 | 21 => 8,
            4 | 14 | 22 => 2,
            5 | 15 | 17 | 23 | 25 | 27 | 34 | 35 => 7,
            6 | 16 | 18 | 24 | 26 | 28 | 31..=33 | 44 | 46 => 3,
            7 | 41 => 6,
            8 | 42 => 4,
            9 | 10 => 5,
            _ => 0,
        };
        for side in 1..=3 {
            for angle in [i32::MIN, 0, 90, 180, 360, i32::MAX] {
                assert_eq!(aa_step_hint(t, side, angle), expected);
            }
        }
    }
}

mod jni_contract {
    use super::pack;
    use crate::{native_encode_lane, native_recolour_frame, JNI_OnLoad};
    use core::ffi::{c_char, c_void, CStr};
    use d_kitkat_rt::jni::{JavaVm, JniEnv, NativeMethod, JNI_VERSION_1_6};
    use std::{cell::Cell, ptr};

    #[repr(C)]
    struct MockBytes {
        len: i32,
        data: [u8; 600],
    }

    std::thread_local! {
        static PENDING: Cell<bool> = const { Cell::new(false) };
        static CLEARS: Cell<u32> = const { Cell::new(0) };
        static WRITES: Cell<u32> = const { Cell::new(0) };
        static FAIL_GET: Cell<bool> = const { Cell::new(false) };
        static FAIL_SET: Cell<bool> = const { Cell::new(false) };
        static LOOKUPS: Cell<u32> = const { Cell::new(0) };
        static REGS: Cell<u32> = const { Cell::new(0) };
        static NONNATIVE_AT: Cell<i32> = const { Cell::new(-1) };
        static GOOD_AT: Cell<i32> = const { Cell::new(0) };
        static ENV_PTR: Cell<JniEnv> = const { Cell::new(ptr::null_mut()) };
        static FRAMES: Cell<i32> = const { Cell::new(0) };
        static ERROR: Cell<Option<&'static str>> = const { Cell::new(None) };
    }

    static GOOD_TOKEN: u8 = 1;
    static BAD_TOKEN: u8 = 2;

    fn fault(reason: &'static str) {
        ERROR.set(Some(reason));
        PENDING.set(true);
    }

    // Keep all assertions outside the non-unwinding JNI ABI.
    struct CallCheck;
    impl Drop for CallCheck {
        fn drop(&mut self) {
            ENV_PTR.set(ptr::null_mut());
            if !std::thread::panicking() {
                assert_eq!(ERROR.get(), None);
                assert_eq!(FRAMES.get(), 0);
            }
        }
    }

    fn reset() -> CallCheck {
        ERROR.set(None);
        PENDING.with(|v| v.set(false));
        CLEARS.with(|v| v.set(0));
        WRITES.with(|v| v.set(0));
        FAIL_GET.with(|v| v.set(false));
        FAIL_SET.with(|v| v.set(false));
        LOOKUPS.with(|v| v.set(0));
        REGS.with(|v| v.set(0));
        NONNATIVE_AT.with(|v| v.set(-1));
        GOOD_AT.with(|v| v.set(0));
        FRAMES.with(|v| v.set(0));
        CallCheck
    }

    unsafe extern "system" fn get_env(_: JavaVm, out: *mut JniEnv, ver: i32) -> i32 {
        if ver != JNI_VERSION_1_6 || out.is_null() {
            fault("invalid GetEnv");
            return -1;
        }
        // SAFETY: the mock getter receives room for one live JNIEnv.
        unsafe { out.write(ENV_PTR.get()) };
        0
    }

    unsafe extern "system" fn find_class(_: JniEnv, name: *const c_char) -> *mut c_void {
        if PENDING.get() || FRAMES.get() != 1 || name.is_null() {
            fault("invalid FindClass");
            return ptr::null_mut();
        }
        let ord = LOOKUPS.with(|c| {
            let v = c.get();
            c.set(v.saturating_add(1));
            v as i32
        });
        // SAFETY: FindClass receives a terminated name in the caller's frame.
        let got = unsafe { CStr::from_ptr(name) }.to_bytes();
        let expected = if ord == 0 {
            std::string::String::from("kr/danpung/dnative/DLanesBridge")
        } else {
            std::format!("kr/danpung/dnative/DLanesBridge$nms{ord}")
        };
        if got != expected.as_bytes() {
            fault("incorrect owner lookup order");
            return ptr::null_mut();
        }
        if ord == NONNATIVE_AT.with(Cell::get) {
            return ptr::from_ref(&BAD_TOKEN).cast_mut().cast();
        }
        if ord == GOOD_AT.with(Cell::get) {
            return ptr::from_ref(&GOOD_TOKEN).cast_mut().cast();
        }
        PENDING.with(|p| p.set(true));
        ptr::null_mut()
    }

    unsafe extern "system" fn clear_exception(_: JniEnv) {
        if !PENDING.get() {
            return fault("ExceptionClear without exception");
        }
        PENDING.set(false);
        CLEARS.set(CLEARS.get().saturating_add(1));
    }

    unsafe extern "system" fn check_exception(_: JniEnv) -> u8 {
        u8::from(PENDING.with(Cell::get))
    }

    unsafe extern "system" fn push_frame(_: JniEnv, cap: i32) -> i32 {
        if PENDING.get() || cap < 1 || FRAMES.get() != 0 {
            fault("PushLocalFrame contract");
            return -1;
        }
        FRAMES.with(|f| f.set(1));
        0
    }

    unsafe extern "system" fn pop_frame(_: JniEnv, res: *mut c_void) -> *mut c_void {
        if PENDING.get() || FRAMES.get() != 1 {
            fault("PopLocalFrame contract");
        }
        FRAMES.with(|f| f.set(0));
        res
    }

    unsafe extern "system" fn register_natives(
        _: JniEnv,
        cls: *mut c_void,
        methods: *const NativeMethod,
        count: i32,
    ) -> i32 {
        if PENDING.get() || FRAMES.get() != 1 || methods.is_null() || count != 12 {
            fault("RegisterNatives contract");
            return -1;
        }
        REGS.set(REGS.get().saturating_add(1));
        if cls == ptr::from_ref(&BAD_TOKEN).cast_mut().cast() {
            PENDING.with(|p| p.set(true));
            return -1;
        }
        if cls != ptr::from_ref(&GOOD_TOKEN).cast_mut().cast() {
            fault("unexpected owner class");
            return -1;
        }
        0
    }

    unsafe extern "system" fn array_length(_: JniEnv, array: *mut c_void) -> i32 {
        if PENDING.get() || array.is_null() {
            fault("GetArrayLength contract");
            return -1;
        }
        // SAFETY: only live MockBytes instances are used as byte[] handles.
        unsafe { (*array.cast::<MockBytes>()).len }
    }

    unsafe extern "system" fn bad_get(_: JniEnv, _: *mut c_void, _: i32, _: i32, _: *mut u8) {
        fault("Boolean getter for a byte array");
    }

    unsafe extern "system" fn bad_set(_: JniEnv, _: *mut c_void, _: i32, _: i32, _: *const u8) {
        fault("Boolean setter for a byte array");
    }

    fn valid_range(arr: &MockBytes, start: i32, len: i32) -> Option<core::ops::Range<usize>> {
        let end = start.checked_add(len)?;
        (start >= 0 && end >= start && end <= arr.len && end as usize <= arr.data.len())
            .then_some(start as usize..end as usize)
    }

    unsafe extern "system" fn get_byte_region(
        _: JniEnv,
        array: *mut c_void,
        start: i32,
        len: i32,
        dst: *mut u8,
    ) {
        if PENDING.get() || array.is_null() || dst.is_null() {
            return fault("invalid getter");
        }
        if FAIL_GET.with(|f| f.replace(false)) {
            PENDING.with(|p| p.set(true));
            return;
        }
        // SAFETY: the caller lends this mock array for the synchronous getter.
        let arr = unsafe { &*array.cast::<MockBytes>() };
        let Some(bytes) = valid_range(arr, start, len).and_then(|r| arr.data.get(r)) else {
            return fault("getter range");
        };
        // SAFETY: the native workspace has room for len disjoint bytes.
        unsafe { ptr::copy_nonoverlapping(bytes.as_ptr(), dst, bytes.len()) };
    }

    unsafe extern "system" fn set_byte_region(
        _: JniEnv,
        array: *mut c_void,
        start: i32,
        len: i32,
        src: *const u8,
    ) {
        if PENDING.get() || array.is_null() || src.is_null() {
            return fault("invalid setter");
        }
        if FAIL_SET.with(|f| f.replace(false)) {
            PENDING.with(|p| p.set(true));
            return;
        }
        // SAFETY: no getter borrow survives into this synchronous setter.
        let arr = unsafe { &mut *array.cast::<MockBytes>() };
        let Some(bytes) = valid_range(arr, start, len).and_then(|r| arr.data.get_mut(r)) else {
            return fault("setter range");
        };
        // SAFETY: the caller provides len initialized bytes in a separate work buffer.
        unsafe { ptr::copy_nonoverlapping(src, bytes.as_mut_ptr(), bytes.len()) };
        WRITES.set(WRITES.get().saturating_add(1));
    }

    fn make_slots() -> [*const c_void; 229] {
        let mut s = [ptr::null::<c_void>(); 229];
        s[6] = find_class as *const c_void;
        s[17] = clear_exception as *const c_void;
        s[19] = push_frame as *const c_void;
        s[20] = pop_frame as *const c_void;
        s[171] = array_length as *const c_void;
        s[199] = bad_get as *const c_void;
        s[200] = get_byte_region as *const c_void;
        s[207] = bad_set as *const c_void;
        s[208] = set_byte_region as *const c_void;
        s[215] = register_natives as *const c_void;
        s[228] = check_exception as *const c_void;
        s
    }

    #[test]
    fn native_encode_dynamic_floor_43b_and_exact_bounds() {
        let _check = reset();
        let slots = make_slots();
        let mut funcs = slots.as_ptr();
        let env: JniEnv = &mut funcs;
        let triple = pack(&[(1, 1), (3, 1), (7, 1)]);

        for count in 1..=16 {
            let min_len = 19 + count * 3;
            let index = count - 1;

            let mut too_short = MockBytes {
                len: min_len - 1,
                data: [0xaa; 600],
            };
            too_short.data[0] = 0xf1;
            too_short.data[1] = count as u8;
            let writes_before = WRITES.with(Cell::get);
            let rc = unsafe {
                native_encode_lane(
                    env,
                    ptr::null_mut(),
                    (&mut too_short as *mut MockBytes).cast(),
                    index,
                    count,
                    triple,
                    0,
                )
            };
            assert_eq!(rc, 0, "count={count} len={} must fail", min_len - 1);
            assert_eq!(WRITES.with(Cell::get), writes_before);

            let mut exact = MockBytes {
                len: min_len,
                data: [0xaa; 600],
            };
            exact.data[0] = 0xf1;
            exact.data[1] = count as u8;
            let rc = unsafe {
                native_encode_lane(
                    env,
                    ptr::null_mut(),
                    (&mut exact as *mut MockBytes).cast(),
                    index,
                    count,
                    triple,
                    0,
                )
            };
            assert_eq!(rc, 1, "count={count} len={min_len} must succeed");
            assert_eq!(exact.data.get((3 + index) as usize), Some(&0x15));
            let at = (19 + index * 3) as usize;
            assert_eq!(
                exact.data.get(at..at + 3),
                Some([0x2f, 0x31, 0x35].as_slice())
            );
        }
    }

    #[test]
    fn native_recolour_wide_frames_aliasing_and_untouched_output_on_error(
    ) -> Result<(), &'static str> {
        let _check = reset();
        let slots = make_slots();
        let mut funcs = slots.as_ptr();
        let env: JniEnv = &mut funcs;

        for len in [67i32, 81, 256, 257, 258, 512, 580] {
            let mut src = MockBytes {
                len,
                data: [0; 600],
            };
            let width = len as usize;
            let bytes = src
                .data
                .get_mut(..width)
                .ok_or("invalid mock frame length")?;
            for (i, byte) in bytes.iter_mut().enumerate() {
                *byte = ((i * 37) ^ 0x5a) as u8;
            }
            src.data[0] = 0xf1;
            src.data[1] = 1;
            src.data[3] = 0xd3;
            src.data[19..22].copy_from_slice(&[0x2f, 0x31, 0x35]);

            let mut out = MockBytes {
                len,
                data: [0xcc; 600],
            };
            let rc = unsafe {
                native_recolour_frame(
                    env,
                    ptr::null_mut(),
                    (&mut src as *mut MockBytes).cast(),
                    3,
                    2,
                    1,
                    (&mut out as *mut MockBytes).cast(),
                )
            };
            assert_eq!(rc, 1, "len={len}");
            assert_eq!(out.data[3], 0xe1);
            assert_eq!(src.data[3], 0xd3);
            assert_eq!(&out.data[..3], &src.data[..3]);
            let produced = out.data.get(..width).ok_or("invalid JNI output length")?;
            assert_eq!(produced.get(4..), src.data.get(4..width));

            // source == output aliasing on wide frame
            let src_ptr = (&mut src as *mut MockBytes).cast::<c_void>();
            let rc =
                unsafe { native_recolour_frame(env, ptr::null_mut(), src_ptr, 3, 2, 1, src_ptr) };
            assert_eq!(rc, 1, "aliased len={len}");
            assert_eq!(src.data.get(..width), Some(produced));
        }

        // matches < 0 must leave output completely untouched without any writes
        let mut bad_src = MockBytes {
            len: 512,
            data: [0x11; 600],
        };
        bad_src.data[0] = 0x00; // invalid tag
        let mut untouched_out = MockBytes {
            len: 512,
            data: [0xee; 600],
        };
        let writes_before = WRITES.with(Cell::get);
        let rc = unsafe {
            native_recolour_frame(
                env,
                ptr::null_mut(),
                (&mut bad_src as *mut MockBytes).cast(),
                3,
                2,
                1,
                (&mut untouched_out as *mut MockBytes).cast(),
            )
        };
        assert_eq!(rc, -1);
        assert_eq!(WRITES.with(Cell::get), writes_before);
        assert!(untouched_out.data[..512].iter().all(|&b| b == 0xee));
        Ok(())
    }

    #[test]
    fn native_entrypoints_guard_pending_and_region_exceptions() {
        let _check = reset();
        let slots = make_slots();
        let mut funcs = slots.as_ptr();
        let env: JniEnv = &mut funcs;
        let triple = pack(&[(1, 1), (3, 1), (7, 1)]);

        let mut src = MockBytes {
            len: 81,
            data: [0; 600],
        };
        src.data[0] = 0xf1;
        src.data[1] = 1;
        src.data[3] = 0xd3;
        src.data[19..22].copy_from_slice(&[0x2f, 0x31, 0x35]);
        let mut out = MockBytes {
            len: 81,
            data: [0x99; 600],
        };

        // Pre-existing pending exception: reject without clearing
        PENDING.with(|p| p.set(true));
        assert_eq!(
            unsafe {
                native_encode_lane(
                    env,
                    ptr::null_mut(),
                    (&mut src as *mut MockBytes).cast(),
                    0,
                    1,
                    triple,
                    0,
                )
            },
            0
        );
        assert_eq!(
            unsafe {
                native_recolour_frame(
                    env,
                    ptr::null_mut(),
                    (&mut src as *mut MockBytes).cast(),
                    3,
                    2,
                    1,
                    (&mut out as *mut MockBytes).cast(),
                )
            },
            -1
        );
        assert!(PENDING.with(Cell::get));
        assert_eq!(CLEARS.with(Cell::get), 0);
        PENDING.with(|p| p.set(false));

        // GetByteArrayRegion exception cleared cleanly
        FAIL_GET.with(|f| f.set(true));
        assert_eq!(
            unsafe {
                native_encode_lane(
                    env,
                    ptr::null_mut(),
                    (&mut src as *mut MockBytes).cast(),
                    0,
                    1,
                    triple,
                    0,
                )
            },
            0
        );
        assert!(!PENDING.with(Cell::get));
        assert_eq!(CLEARS.with(Cell::get), 1);

        FAIL_GET.with(|f| f.set(true));
        assert_eq!(
            unsafe {
                native_recolour_frame(
                    env,
                    ptr::null_mut(),
                    (&mut src as *mut MockBytes).cast(),
                    3,
                    2,
                    1,
                    (&mut out as *mut MockBytes).cast(),
                )
            },
            -1
        );
        assert!(!PENDING.with(Cell::get));
        assert_eq!(CLEARS.with(Cell::get), 2);

        // SetByteArrayRegion exception cleared cleanly
        FAIL_SET.with(|f| f.set(true));
        assert_eq!(
            unsafe {
                native_encode_lane(
                    env,
                    ptr::null_mut(),
                    (&mut src as *mut MockBytes).cast(),
                    0,
                    1,
                    triple,
                    0,
                )
            },
            0
        );
        assert!(!PENDING.with(Cell::get));
        assert_eq!(CLEARS.with(Cell::get), 3);

        FAIL_SET.with(|f| f.set(true));
        assert_eq!(
            unsafe {
                native_recolour_frame(
                    env,
                    ptr::null_mut(),
                    (&mut src as *mut MockBytes).cast(),
                    3,
                    2,
                    1,
                    (&mut out as *mut MockBytes).cast(),
                )
            },
            -1
        );
        assert!(!PENDING.with(Cell::get));
        assert_eq!(CLEARS.with(Cell::get), 4);
    }

    #[test]
    fn bind_continues_to_nms1_after_nonnative_class_collision() {
        let _check = reset();
        NONNATIVE_AT.with(|v| v.set(0));
        GOOD_AT.with(|v| v.set(1));

        let slots = make_slots();
        let mut funcs = slots.as_ptr();
        let env: JniEnv = &mut funcs;
        ENV_PTR.set(env);

        let mut vm_slots = [ptr::null::<c_void>(); 7];
        vm_slots[6] = get_env as *const c_void;
        let mut vm_funcs = vm_slots.as_ptr();
        let vm: JavaVm = &mut vm_funcs;

        let rc = unsafe { JNI_OnLoad(vm, ptr::null_mut()) };
        assert_eq!(rc, JNI_VERSION_1_6);
        assert!(!PENDING.with(Cell::get));
        assert_eq!(FRAMES.with(Cell::get), 0);
        assert_eq!(LOOKUPS.with(Cell::get), 2);
        assert_eq!(CLEARS.with(Cell::get), 1);
        assert_eq!(REGS.with(Cell::get), 2);
    }
}
