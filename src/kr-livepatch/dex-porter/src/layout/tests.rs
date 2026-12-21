// SPDX-License-Identifier: GPL-3.0-or-later
use super::*;

fn sample() -> (Pool, Class, Vec<u32>) {
    let mut p = Pool::default();
    let c = Class {
        ty: p.sid(b"Lexample/Owner;"),
        parent: p.sid(b"Ljava/lang/Object;"),
        flags: PUBLIC,
        file: NONE,
        interfaces: vec![],
        fields: vec![],
        methods: vec![],
        anns: vec![],
    };
    let owner = p.sid(b"Landroid/util/Log;");
    let name = p.sid(b"d");
    let string = p.sid(b"Ljava/lang/String;");
    let ret = p.sid(b"I");
    let sig = p.protos.intern(Proto {
        args: vec![string, string],
        ret,
    });
    let log = p.methods.intern(Member { owner, name, sig });
    let tag = p.sid(b"Owner");
    let msg = p.sid(b"example");
    (p, c, vec![0x1a, tag, 0x11a, msg, 0x2071, log, 0x10])
}
fn code(units: &[u32]) -> Code {
    Code {
        regs: 6,
        ins: 2,
        units: units.to_vec(),
        tries: vec![],
        debug: Debug::default(),
    }
}
fn adapt(p: &Pool, c: &Class, base: &Code, src: &Code) -> Result<Adjusted> {
    let hints = describe(p, c, base, &Loggers::default())?;
    assert!(valid_hints(&hints.forms));
    align(p, c, src, &hints, &Loggers::default())?.ok_or_else(|| "expected a layout change".into())
}
#[test]
fn restore_entry_trace_before_the_guard_and_keep_the_handler_on_the_old_body() {
    let (p, c, mut log) = sample();
    let mut base = code(&[0x2012, 0x0e, 0x10d, 0xe]);
    base.tries.push(Try {
        start: 0,
        end: 1,
        handlers: vec![(NONE, 2)],
    });
    log.push(0);
    let mut src = code(&[log.clone(), base.units.clone()].concat());
    src.tries.push(Try {
        start: 8,
        end: 9,
        handlers: vec![(NONE, 10)],
    });
    let view = adapt(&p, &c, &base, &src).unwrap();
    assert_eq!(view.code, base);
    let mut patched = base.clone();
    view.restore(&mut patched, &[]).unwrap();
    assert_eq!(patched, src);
    src.tries[0].start = 0;
    assert!(adapt(&p, &c, &base, &src).is_err());
}
#[test]
fn interior_trace_requires_a_retained_span_and_proven_dead_locals() {
    let (p, c, log) = sample();
    let base = code(&[0x438, 4, 0x12, 0x1112, 0x0e]);
    let src = code(&[vec![0x438, 11], log.clone(), vec![0x12, 0x1112, 0x0e]].concat());
    let view = adapt(&p, &c, &base, &src).unwrap();
    assert_eq!(view.code, base);
    let mut patched = code(&[0x12, 0x438, 4, 0x12, 0x1112, 0x0e]);
    view.restore(&mut patched, &[(0, 1, 5)]).unwrap();
    assert_eq!(
        patched.units,
        [
            vec![0x12, 0x438, 12],
            log.clone(),
            vec![0, 0x12, 0x1112, 0xe]
        ]
        .concat()
    );
    assert!(view.restore(&mut base.clone(), &[(2, 2, 3)]).is_err());
    let mut enters = src.clone();
    for target in 2..9 {
        enters.units[1] = target;
        assert!(adapt(&p, &c, &base, &enters).is_err());
    }
    for next in [0x010f, 0xc, 0xd, 0x10a, 0x101, 0x227] {
        let original = code(&[0x12, next]);
        let changed = code(&[vec![0x12], log.clone(), vec![next]].concat());
        assert!(adapt(&p, &c, &original, &changed).is_err());
    }
    let mut wrong = src;
    wrong.regs = 3;
    assert!(adapt(&p, &c, &base, &wrong).is_err());
}

#[test]
fn diagnostic_is_exact_and_existing_traces_are_still_anchored() {
    let (mut p, mut c, log) = sample();
    for n in 0..log.len() {
        assert!(diagnostic(&p, &c, &log[..n], &Loggers::default()).is_none());
    }
    for (ix, word) in [(4, 0x206e), (4, 0x1071), (6, 0x01), (6, 0), (2, 0x1a)] {
        let mut bad = log.clone();
        bad[ix] = word;
        assert!(diagnostic(&p, &c, &bad, &Loggers::default()).is_none());
    }
    let mut range = log.clone();
    range[4] = 0x277;
    range[6] = 0;
    assert!(diagnostic(&p, &c, &range, &Loggers::default()).is_some());
    let base = code(&[log.clone(), vec![0x12, 0x0e]].concat());
    let changed = code(&[log.clone(), vec![0x13, 0, 0x0e]].concat());
    let adjusted = adapt(&p, &c, &base, &changed).unwrap();
    assert!(adjusted.logs.is_empty());
    assert_eq!(adjusted.code, base);
    let mut field = log.clone();
    field[0] = 0x62;
    let name = p.sid(b"TAG");
    let sig = p.sid(b"Ljava/lang/String;");
    let id = p.fields.intern(Member {
        owner: c.ty,
        name,
        sig,
    });
    field[1] = id;
    c.fields.push(Field {
        id,
        flags: STATIC,
        value: None,
        anns: vec![],
    });
    assert!(diagnostic(&p, &c, &field, &Loggers::default()).is_none());
    c.fields[0].flags |= 0x10;
    assert!(diagnostic(&p, &c, &field, &Loggers::default()).is_some());
    p.methods.items[log[5] as usize].owner = c.ty;
    assert!(diagnostic(&p, &c, &log, &Loggers::default()).is_none());
}

#[test]
fn if_goto_fold_preserves_both_successors_and_has_no_other_entry() {
    let (p, c, _) = sample();
    for op in 0x32..=0x3d {
        let base = code(&[op, 3, 0x12, 0x0e]);
        for go in [vec![0x228], vec![0x29, 3], vec![0x2a, 4, 0]] {
            let src = code(&[vec![op ^ 1, 2 + go.len() as u32], go, vec![0x12, 0xe]].concat());
            assert_eq!(adapt(&p, &c, &base, &src).unwrap().code, base);
        }
    }
    for bad in [
        vec![0x39, 3, 0x29, 3, 0x12, 0xe],
        vec![0x39, 4, 0x29, 1, 0x12, 0xe],
        vec![0x39, 4, 0x29, 3, 0xfe28, 0xe],
        vec![0x39, 4, 0x129, 3, 0x12, 0xe],
        vec![0x39, 3, 0x28, 0x12, 0xe],
        vec![0x39, 3, 0x12, 0xe],
        vec![0x39, 3],
    ] {
        assert!(adapt(&p, &c, &code(&[0x38, 3, 0x12, 0xe]), &code(&bad)).is_err());
    }
    // A changed target is *not* made equivalent by a correct fold.
    let base = code(&[0x38, 3, 0x12, 0xe]);
    let other = code(&[0x39, 4, 0x29, 2, 0x12, 0xe]);
    assert_ne!(adapt(&p, &c, &base, &other).unwrap().code, base);
}

#[test]
fn inverse_fallthrough_keeps_a_diagnostic_but_jump_into_it_is_rejected() {
    let (p, c, log) = sample();
    let base = code(&[0x38, 4, 0x12, 0x1112, 0xe]);
    let mut src = code(
        &[
            vec![0x39, 4, 0x29, 11],
            log.clone(),
            vec![0x12, 0x1112, 0xe],
        ]
        .concat(),
    );
    let view = adapt(&p, &c, &base, &src).unwrap();
    assert_eq!(view.code, base);
    let mut out = base.clone();
    view.restore(&mut out, &[(0, 0, 5)]).unwrap();
    assert_eq!(
        out.units,
        [vec![0x38, 12], log, vec![0, 0x12, 0x1112, 0xe]].concat()
    );
    for i in 2..=8 {
        src.units[3] = i;
        assert!(adapt(&p, &c, &base, &src).is_err());
    }
}

#[test]
fn swapped_constants_need_distinct_locals_and_no_midpoint_entry() {
    let (p, c, _) = sample();
    for (x, y) in [(0x12, 0x2112), (0x2112, 0x12)] {
        let base = code(&[0x38, 4, x, y, 0xe]);
        let mut src = code(&[0x38, 4, y, x, 0xe]);
        assert_eq!(adapt(&p, &c, &base, &src).unwrap().code, base);
        src.units[1] = 3;
        assert!(adapt(&p, &c, &base, &src).is_err());
        src.units[1] = 4;
        src.tries.push(Try {
            start: 3,
            end: 4,
            handlers: vec![(NONE, 4)],
        });
        assert!(adapt(&p, &c, &base, &src).is_err());
    }
    for pair in [[0x12, 0x1012], [0x12, 0x1412], [0x12, 0x101]] {
        assert_eq!(order(&code(&pair), 0), 0);
    }
}
#[test]
fn instruction_encodings_preserve_values_and_argument_order() {
    let (p, c, _) = sample();
    for (narrow, wide) in [
        (vec![0x2101], vec![0x102, 2]),
        (vec![0x2104], vec![0x6, 1, 2]),
        (vec![0x2107], vec![0x108, 2]),
        (vec![0xf112], vec![0x113, 0xffff]),
        (vec![0x8112], vec![0x114, 0xfff8, 0xffff]),
        (vec![0x11a, 1], vec![0x11b, 1, 0]),
        (vec![0x206e, 5, 0x21], vec![0x274, 5, 1]),
        (vec![0x128, 0xe], vec![0x29, 2, 0xe]),
        (vec![0x128, 0xe], vec![0x2a, 3, 0, 0xe]),
    ] {
        let (a, b) = (code(&narrow), code(&wide));
        assert_eq!(adapt(&p, &c, &a, &b).unwrap().code, a);
        assert_eq!(adapt(&p, &c, &b, &a).unwrap().code, b);
    }
    for (op, hint) in [
        (vec![0x2071, 5, 0x12], 5),
        (vec![0x2071, 5, 0x121], 5),
        (vec![0x277, 5, 5], 4),
        (vec![0x105, 5], 1),
        (vec![0x103, 1, 2], 1),
        (vec![0x113, 8], 1),
        (vec![0x11b, 1, 1], 2),
        (vec![0x129, 2], 1),
    ] {
        assert!(forms::emit(&op, hint, 6, &mut Vec::new()).is_err());
    }
}

#[test]
fn payloads_rebase_with_width_and_alignment_changes() {
    let (p, c, _) = sample();
    for (op, table) in [
        (0x2b, vec![0x100, 1, 0, 0, 4, 0]),
        (0x2c, vec![0x200, 1, 0, 0, 4, 0]),
        (0x26, vec![0x300, 1, 2, 0, 0x217]),
    ] {
        let base = code(&[vec![op, 6, 0, 0x12, 0xe, 0], table.clone()].concat());
        let mut other = table.clone();
        if op != 0x26 {
            other[4] = 6;
        }
        let changed = code(&[vec![op, 8, 0, 0x14, 0, 0, 0xe, 0], other].concat());
        assert_eq!(adapt(&p, &c, &base, &changed).unwrap().code, base);
        let mut end = table;
        if op != 0x26 {
            end[4] = 5;
        }
        let middle = code(&[vec![op, 6, 0, 0x13, 0, 0xe], end].concat());
        assert_eq!(adapt(&p, &c, &base, &middle).unwrap().code, base);
        assert_eq!(adapt(&p, &c, &middle, &base).unwrap().code, middle);
    }
}
#[test]
fn malformed_layouts_do_not_fall_back_to_a_name() {
    let mut good = b"DW03".to_vec();
    good.extend([1, 38, 2, 3, 1 | ASC, 1, 0]);
    let check = |buf: &[u8]| Layouts::decode(&mut Reader::new(buf, 0).unwrap(), buf.len());
    assert_eq!(check(&good).unwrap().len(), 1);
    for n in 1..good.len() {
        assert!(check(&good[..n]).is_err());
    }
    for pos in [0, 4, 6, 7, 8, 9, 10] {
        let mut bad = good.clone();
        bad[pos] = 0xff;
        assert!(check(&bad).is_err());
    }
    good.push(0);
    assert!(check(&good).is_err());
    let (p, c, log) = sample();
    for excess in [vec![0; 65], log.repeat(9)] {
        let changed = code(&[excess, vec![0xe]].concat());
        assert!(adapt(&p, &c, &code(&[0xe]), &changed).is_err());
    }
}

#[test]
fn distinguish_added_and_existing_diagnostics_with_the_same_opcodes() {
    let (mut p, c, mut old) = sample();
    let mut added = old.clone();
    added[3] = p.sid(b"added before original");
    old.push(0);
    added.push(0);
    let base = code(&[vec![0x212], old.clone(), vec![0xe]].concat());
    let src = code(&[vec![0x212], added.clone(), old.clone(), vec![0xe]].concat());
    let view = adapt(&p, &c, &base, &src).unwrap();
    assert_eq!(view.code, base);
    let mut out = base.clone();
    view.restore(&mut out, &[(0, 0, 10)]).unwrap();
    assert_eq!(out, src);
    let removed = code(&[vec![0x212], added, vec![0x012, 0xe]].concat());
    assert!(adapt(&p, &c, &base, &removed).is_err());
}

#[test]
fn one_temporary_is_rebased_in_both_directions_only_for_entry_traces() {
    let (p, c, mut log) = sample();
    log.push(0);
    for (ins, old, new) in [
        (
            1,
            vec![0x22, 0, 0x11f, 0, 0x2070, 1, 0x10, 0x1071, 2, 0, 0xe],
            vec![0x22, 0, 0x21f, 0, 0x2070, 1, 0x20, 0x1071, 2, 0, 0xe],
        ),
        (
            3,
            vec![
                0x71, 1, 0, 0xa, 0x39, 3, 0xe, 0x238, 0xffff, 0x338, 0xfffd, 0x1054, 0, 0x306e, 1,
                0x320, 0xf628,
            ],
            vec![
                0x71, 1, 0, 0xa, 0x39, 3, 0xe, 0x338, 0xffff, 0x438, 0xfffd, 0x2054, 0, 0x306e, 1,
                0x430, 0xf628,
            ],
        ),
    ] {
        let mut base = code(&old);
        base.regs = ins + 1;
        base.ins = ins;
        let mut changed = base.clone();
        changed.regs += 1;
        changed.units = [log.clone(), new].concat();
        let view = adapt(&p, &c, &base, &changed).unwrap();
        assert_eq!(view.code, base);
        let mut dst = base.clone();
        view.restore(&mut dst, &[]).unwrap();
        assert_eq!(dst, changed);

        let mut overlap = changed.clone();
        overlap.units[log.len() + if ins == 1 { 2 } else { 11 }] =
            if ins == 1 { 0x11f } else { 0x1054 };
        assert!(adapt(&p, &c, &base, &overlap).is_err());
        let mut bare = base.clone();
        bare.regs += 1;
        assert!(adapt(&p, &c, &base, &bare).is_err());
    }
}

#[test]
fn spp_result_uses_original_peer_parameter_after_expansion() {
    let mut dst = code(&[0x1054, 0, 0x306e, 1, 0x320, 0x0a, 0x2071, 2, 0x2, 0x0e]);
    dst.regs = 4;
    dst.ins = 3;
    let original = dst.clone();
    registers::rebase(&mut dst, true).unwrap();
    assert_eq!(dst.regs, 5);
    assert_eq!(
        dst.units,
        [0x2054, 0, 0x306e, 1, 0x430, 0xa, 0x2071, 2, 3, 0x0e]
    );
    registers::rebase(&mut dst, false).unwrap();
    assert_eq!(dst, original);
    for op in [0x115, 0x204, 0x1d, 0x76, 0x406e, 0x11, 0x2b] {
        let mut unsupported = original.clone();
        unsupported.units[2] = op;
        assert!(registers::rebase(&mut unsupported, true).is_err());
    }
}

#[test]
fn fold_only_an_isolated_copy_of_the_receiver_and_retain_the_trace() {
    let (p, c, mut log) = sample();
    log[0] = 0x21a;
    log[2] = 0x31a;
    log[6] = 0x32;
    log.push(0);
    let before = vec![0x4154, 0];
    let after = vec![0x106e, 1, 1, 0x10a, 0x262, 1, 0x322, 1, 0xe];
    let original = code(&[before.clone(), after.clone()].concat());
    let expected = code(&[before.clone(), log.clone(), after].concat());
    for form in [vec![0x1307], vec![0x0308, 1], vec![0x09, 3, 1]] {
        let mut src = expected.clone();
        src.units[12] = 3;
        src.units.splice(10..10, form.clone());
        let result = adapt(&p, &c, &original, &src).unwrap();
        assert_eq!(result.code, original);
        let mut dst = original.clone();
        result.restore(&mut dst, &[(0, 0, 11)]).unwrap();
        assert_eq!(dst, expected);
        for (pos, v) in [(10 + form.len() + 2, 2), (10, 0x2307), (2, 0x11a)] {
            let mut broken = src.clone();
            broken.units[pos] = v;
            if pos == 2 {
                broken.units[8] = 0x31;
            }
            assert!(adapt(&p, &c, &original, &broken).is_err(), "{pos}");
        }
    }
}

#[test]
fn a_receiver_copy_cannot_change_an_argument_or_enter_a_second_path() {
    let (p, c, _) = sample();
    let base = code(&[0x4154, 1, 0x206e, 1, 0x21, 0x10a, 0x262, 1, 0xe]);
    for words in [
        vec![0x4154, 1, 0x1207, 0x206e, 1, 0x22, 0x10a, 0x262, 1, 0xe],
        vec![
            0x4154, 1, 0x1307, 0x206e, 1, 0x23, 0x10a, 0x206e, 1, 0x30, 0xe,
        ],
        vec![0x4154, 1, 0x1407, 0x206e, 1, 0x24, 0x10a, 0x262, 1, 0xe],
    ] {
        assert!(adapt(&p, &c, &base, &code(&words)).is_err());
    }
    let mut entered = code(&[
        0x338, 4, 0x4154, 1, 0x1207, 0x106e, 1, 2, 0x10a, 0x262, 1, 0xe,
    ]);
    let ref_code = code(&[0x338, 4, 0x4154, 1, 0x106e, 1, 1, 0x10a, 0x262, 1, 0xe]);
    for edge in [4, 5] {
        entered.units[1] = edge;
        assert!(adapt(&p, &c, &ref_code, &entered).is_err());
        assert!(!straight_line(&entered, 2, 5));
    }
}
