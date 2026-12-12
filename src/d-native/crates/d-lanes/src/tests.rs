// SPDX-License-Identifier: GPL-3.0-or-later
use super::lanes::{aa_step_hint, encode_lane, recolour_frame};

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
    arrows
        .iter()
        .enumerate()
        .fold(arrows.len() as i32, |p, (i, &(a, c))| {
            p | (i32::from(a | c << 4) << (4 + 8 * i))
        })
}

fn wire_family(code: u8) -> u8 {
    match code {
        0 => 0,
        1 | 9 | 16 | 42 | 37 | 47 => 1,
        2 | 3 | 4 | 18 | 19 | 44 | 45 | 49 => 2,
        6 | 7 | 8 | 12 | 13 | 14 | 15 | 39 | 53 => 3,
        5 | 10 | 56 => 4,
        _ => panic!("unknown emitted atlas code {code}"),
    }
}

fn lane_colours(status: u8) -> [u8; 3] {
    [status & 3, status >> 2 & 3, status >> 4 & 3]
}

#[test]
fn direct_atlas_slots_and_colours() {
    for (arrows, codes) in ATLAS {
        let size = if arrows[2] == 0 { 2 } else { 3 };
        for i in 0..3usize.pow(size as u32) {
            let mut input = [(0, 0); 3];
            let mut colours = [0; 3];
            let mut n = i;
            for k in 0..size {
                colours[k] = 1 + (n % 3) as u8;
                input[k] = (arrows[k], colours[k]);
                n /= 3;
            }
            let packed = pack(&input[..size]);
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
}

fn check_recolour(lane: Lane, target: u8, dim: i32, hl: bool) {
    let (st, codes) = lane;
    let colours = lane_colours(st);
    let families = codes.map(wire_family);
    let matched = (0..3).any(|s| families[s] == target && colours[s] != 0);
    // One lane suffices to check frameBytes's header/count/length checks and
    // each active slot's wire code. The Java consumer is updated on track T2.
    let mut frame = [0; 81];
    frame[0] = 0xf1;
    frame[1] = 1;
    frame[3] = 0xc0 | st;
    frame[19..22].copy_from_slice(&codes);
    let mut expected = frame;
    let mut out = colours;
    for s in 0..3 {
        if codes[s] != 0 {
            if target == families[s] {
                if hl {
                    out[s] = 2;
                }
            } else if (dim == 2 && !(s == 0 && matched)) || (dim == 1 && !matched) {
                out[s] = 3;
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
}

const POSITIONS: [(i32, i32); 4] = [(0, 1), (0, 3), (1, 3), (2, 3)];
const PERMUTATIONS: [[usize; 3]; 6] = [
    [0, 1, 2],
    [1, 0, 2],
    [0, 2, 1],
    [1, 2, 0],
    [2, 0, 1],
    [2, 1, 0],
];

fn check_permutations(sorted: &[Arrow]) -> usize {
    let size = sorted.len();
    let turns = match size {
        1 => 1,
        2 => 2,
        _ => 6,
    };
    let mut words = [0; 6];
    let mut input_families = 0;
    let mut cyan_families = 0u8;
    let mut mask = 0u16;
    for &(a, c) in sorted {
        mask |= 1 << a;
        input_families |= 1 << wire_family(a);
        if c == 2 {
            cyan_families |= 1 << wire_family(a);
        }
    }
    for (p, word) in words[..turns].iter_mut().enumerate() {
        let mut ordered = [(0, 0); 3];
        for i in 0..size {
            ordered[i] = sorted[PERMUTATIONS[p][i]];
        }
        *word = pack(&ordered[..size]);
    }
    let legacy = if size == 1 {
        Some((1, [sorted[0].0, 0, 0]))
    } else {
        ATLAS
            .iter()
            .find(|(dirs, _)| {
                dirs.iter()
                    .filter(|&&a| a != 0)
                    .fold(0u16, |m, &a| m | (1 << a))
                    == mask
            })
            .map(|(_, codes)| (if size == 2 { 5 } else { 21 }, *codes))
    };
    for (index, count) in POSITIONS {
        for hint in 0..=8 {
            let canonical = encode_lane(index, count, words[0], hint);
            for &packed in &words[..turns] {
                let got = encode_lane(index, count, packed, hint);
                // ⑦ All permutations agree. ⑩ No inferred legacy colours,
                // geometric hints or dropped arrows, even for adversarial colours.
                assert_eq!(got, canonical);
                assert_eq!(encode_lane(index, count, LEGACY | packed, hint), legacy);
                // ⑧ Unbound/derived CP maneuvers can only supply zero to JNI.
                // With opposing equally ranked arrows the only valid discriminator
                // for zero is lane geometry. Single and interior lanes conflict.
                if size == 2
                    && hint == 0
                    && sorted[0].1 == sorted[1].1
                    && input_families == (1 << 2 | 1 << 3)
                {
                    let expected = match (index, count) {
                        (0, 3) => Some((sorted[1].1, [sorted[1].0, 0, 0])),
                        (2, 3) => Some((sorted[0].1, [sorted[0].0, 0, 0])),
                        _ => None,
                    };
                    assert_eq!(got, expected);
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
                for s in 0..3 {
                    let f = wire_family(codes[s]);
                    assert_eq!(f != 0, colours[s] != 0);
                    if f != 0 {
                        assert!(input_families & (1 << f) != 0);
                        assert!(codes[1] == 0 || codes[s] > 8);
                        if colours[s] == 2 {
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
                    (hint % 4 + 1) as u8,
                    (index + hint) % 3,
                    hint % 2 == 0,
                );
            }
        }
    }
    turns * 4 * 9
}

#[test]
fn exhaustive_345600() {
    let start = std::time::Instant::now();
    let mut count = [0; 3];
    for a in 1..=8 {
        for ca in 1..=3 {
            count[0] += check_permutations(&[(a, ca)]);
            for b in a + 1..=8 {
                for cb in 1..=3 {
                    count[1] += check_permutations(&[(a, ca), (b, cb)]);
                    for c in b + 1..=8 {
                        for cc in 1..=3 {
                            count[2] += check_permutations(&[(a, ca), (b, cb), (c, cc)]);
                        }
                    }
                }
            }
        }
    }
    assert_eq!(count, [864, 18_144, 326_592]);
    std::println!("345,600 cases / 10 invariants: {:?}", start.elapsed());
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
fn recolour_bounds_and_third_slot() {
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
        assert_eq!(recolour_frame(&mut short[..n], 2, 0, true), -1);
        assert_eq!(short, before);
    }
    for n in [257usize, 258, 512] {
        let mut wide = std::vec![0u8; n];
        for (i, b) in wide.iter_mut().enumerate() {
            *b = ((i * 29) ^ 0x5a) as u8;
        }
        wide[0] = 0xf1;
        wide[1] = 16;
        wide[18] = 0xf3;
        wide[64..67].copy_from_slice(&[47, 49, 53]);
        let tail_before = wide[67..].to_vec();
        assert_eq!(recolour_frame(&mut wide, 3, 0, true), 1);
        assert_eq!(wide[18], 0xe1);
        assert_eq!(&wide[67..], tail_before.as_slice());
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
        static ENV_PTR: Cell<usize> = const { Cell::new(0) };
        static FRAMES: Cell<i32> = const { Cell::new(0) };
    }

    static mut GOOD_TOKEN: u8 = 0;
    static mut BAD_TOKEN: u8 = 0;

    fn reset() {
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
    }

    unsafe extern "system" fn get_env(_: JavaVm, out: *mut JniEnv, ver: i32) -> i32 {
        assert_eq!(ver, JNI_VERSION_1_6);
        *out = ENV_PTR.with(Cell::get) as JniEnv;
        0
    }

    unsafe extern "system" fn find_class(_: JniEnv, name: *const c_char) -> *mut c_void {
        assert!(!PENDING.with(Cell::get));
        assert_eq!(FRAMES.with(Cell::get), 1);
        let ord = LOOKUPS.with(|c| {
            let v = c.get();
            c.set(v + 1);
            v as i32
        });
        let got = CStr::from_ptr(name).to_str().unwrap();
        let expected = if ord == 0 {
            std::string::String::from("kr/danpung/dnative/DLanesBridge")
        } else {
            std::format!("kr/danpung/dnative/DLanesBridge$nms{ord}")
        };
        assert_eq!(got, expected);
        if ord == NONNATIVE_AT.with(Cell::get) {
            return ptr::addr_of_mut!(BAD_TOKEN).cast();
        }
        if ord == GOOD_AT.with(Cell::get) {
            return ptr::addr_of_mut!(GOOD_TOKEN).cast();
        }
        PENDING.with(|p| p.set(true));
        ptr::null_mut()
    }

    unsafe extern "system" fn clear_exception(_: JniEnv) {
        assert!(PENDING.with(Cell::get));
        PENDING.with(|p| p.set(false));
        CLEARS.with(|c| c.set(c.get() + 1));
    }

    unsafe extern "system" fn check_exception(_: JniEnv) -> u8 {
        u8::from(PENDING.with(Cell::get))
    }

    unsafe extern "system" fn push_frame(_: JniEnv, cap: i32) -> i32 {
        assert!(!PENDING.with(Cell::get));
        assert!(cap >= 1);
        assert_eq!(FRAMES.with(Cell::get), 0);
        FRAMES.with(|f| f.set(1));
        0
    }

    unsafe extern "system" fn pop_frame(_: JniEnv, res: *mut c_void) -> *mut c_void {
        assert!(!PENDING.with(Cell::get));
        assert_eq!(FRAMES.with(Cell::get), 1);
        FRAMES.with(|f| f.set(0));
        res
    }

    unsafe extern "system" fn register_natives(
        _: JniEnv,
        cls: *mut c_void,
        methods: *const NativeMethod,
        count: i32,
    ) -> i32 {
        assert!(!PENDING.with(Cell::get));
        assert_eq!(FRAMES.with(Cell::get), 1);
        assert!(!methods.is_null() && count == 4);
        REGS.with(|r| r.set(r.get() + 1));
        if cls == ptr::addr_of_mut!(BAD_TOKEN).cast() {
            PENDING.with(|p| p.set(true));
            return -1;
        }
        assert_eq!(cls, ptr::addr_of_mut!(GOOD_TOKEN).cast());
        0
    }

    unsafe extern "system" fn array_length(_: JniEnv, array: *mut c_void) -> i32 {
        assert!(!PENDING.with(Cell::get));
        (*(array.cast::<MockBytes>())).len
    }

    unsafe extern "system" fn wrong_boolean_trap(
        _: JniEnv,
        _: *mut c_void,
        _: i32,
        _: i32,
        _: *mut c_void,
    ) {
        panic!("BooleanArrayRegion slot 199/207 must never be called");
    }

    unsafe extern "system" fn get_byte_region(
        _: JniEnv,
        array: *mut c_void,
        start: i32,
        len: i32,
        dst: *mut u8,
    ) {
        assert!(!PENDING.with(Cell::get));
        if FAIL_GET.with(|f| f.replace(false)) {
            PENDING.with(|p| p.set(true));
            return;
        }
        let arr = &*(array.cast::<MockBytes>());
        let s = usize::try_from(start).unwrap();
        let n = usize::try_from(len).unwrap();
        assert!(s + n <= usize::try_from(arr.len).unwrap());
        ptr::copy_nonoverlapping(arr.data.as_ptr().add(s), dst, n);
    }

    unsafe extern "system" fn set_byte_region(
        _: JniEnv,
        array: *mut c_void,
        start: i32,
        len: i32,
        src: *const u8,
    ) {
        assert!(!PENDING.with(Cell::get));
        if FAIL_SET.with(|f| f.replace(false)) {
            PENDING.with(|p| p.set(true));
            return;
        }
        let arr = &mut *(array.cast::<MockBytes>());
        let s = usize::try_from(start).unwrap();
        let n = usize::try_from(len).unwrap();
        assert!(s + n <= usize::try_from(arr.len).unwrap());
        ptr::copy_nonoverlapping(src, arr.data.as_mut_ptr().add(s), n);
        WRITES.with(|w| w.set(w.get() + 1));
    }

    fn make_slots() -> [*const c_void; 229] {
        let mut s = [ptr::null::<c_void>(); 229];
        s[6] = find_class as *const c_void;
        s[17] = clear_exception as *const c_void;
        s[19] = push_frame as *const c_void;
        s[20] = pop_frame as *const c_void;
        s[171] = array_length as *const c_void;
        s[199] = wrong_boolean_trap as *const c_void;
        s[200] = get_byte_region as *const c_void;
        s[207] = wrong_boolean_trap as *const c_void;
        s[208] = set_byte_region as *const c_void;
        s[215] = register_natives as *const c_void;
        s[228] = check_exception as *const c_void;
        s
    }

    #[test]
    fn native_encode_dynamic_floor_43b_and_exact_bounds() {
        reset();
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
            assert_eq!(exact.data[(3 + index) as usize], 0x15);
            let at = (19 + index * 3) as usize;
            assert_eq!(&exact.data[at..at + 3], &[0x2f, 0x31, 0x35]);
        }
    }

    #[test]
    fn native_recolour_wide_frames_aliasing_and_untouched_output_on_error() {
        reset();
        let slots = make_slots();
        let mut funcs = slots.as_ptr();
        let env: JniEnv = &mut funcs;

        for len in [67i32, 81, 256, 257, 258, 512, 580] {
            let mut src = MockBytes {
                len,
                data: [0; 600],
            };
            for i in 0..len as usize {
                src.data[i] = ((i * 37) ^ 0x5a) as u8;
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
            assert_eq!(&out.data[4..len as usize], &src.data[4..len as usize]);

            // source == output aliasing on wide frame
            let src_ptr = (&mut src as *mut MockBytes).cast::<c_void>();
            let rc = unsafe { native_recolour_frame(env, ptr::null_mut(), src_ptr, 3, 2, 1, src_ptr) };
            assert_eq!(rc, 1, "aliased len={len}");
            assert_eq!(&src.data[..len as usize], &out.data[..len as usize]);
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
    }

    #[test]
    fn native_entrypoints_guard_pending_and_region_exceptions() {
        reset();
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
        reset();
        NONNATIVE_AT.with(|v| v.set(0));
        GOOD_AT.with(|v| v.set(1));

        let slots = make_slots();
        let mut funcs = slots.as_ptr();
        let env: JniEnv = &mut funcs;
        ENV_PTR.with(|p| p.set(env as usize));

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
