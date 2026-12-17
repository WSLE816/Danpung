// SPDX-License-Identifier: GPL-3.0-or-later
//! Small independent inputs exercise the compiler and the device-side path.
//! No OEM files, Java tools or pre-existing application binaries are needed.
use crate::{binary, model::*, reader, rules, writer};

fn sample(p: &mut Pool, name: &str, field: &str) -> Class {
    let owner = p.sid(b"Lfixture/Runner;");
    let parent = p.sid(b"Ljava/lang/Object;");
    let ty = p.sid(b"I");
    let f = p.sid(field.as_bytes());
    let field = p.fields.intern(Member {
        owner,
        name: f,
        sig: ty,
    });
    let n = p.sid(name.as_bytes());
    let sig = p.protos.intern(Proto {
        ret: ty,
        args: vec![],
    });
    let id = p.methods.intern(Member {
        owner,
        name: n,
        sig,
    });
    Class {
        ty: owner,
        flags: PUBLIC,
        parent,
        interfaces: vec![],
        file: NONE,
        anns: vec![],
        fields: vec![Field {
            id: field,
            flags: STATIC,
            value: None,
            anns: vec![],
        }],
        methods: vec![Method {
            id,
            flags: PUBLIC | STATIC,
            virtual_: false,
            anns: vec![],
            params: vec![],
            code: Some(Box::new(Code {
                regs: 1,
                ins: 0,
                units: vec![0x60, field, 0x0f],
                tries: vec![],
                debug: Debug::default(),
            })),
        }],
    }
}

fn recipe() -> Vec<u8> {
    let mut p = Pool::default();
    let original = sample(&mut p, "a", "x");
    let mut fragment = original.clone();
    fragment.fields.clear();
    let code = fragment.methods[0].code.as_mut().unwrap();
    code.regs = 2;
    code.units.splice(0..0, [0x160, original.fields[0].id]);
    code.debug.events = vec![(2, DebugOp::Line(1)), (4, DebugOp::Line(3))];
    let result = rules::compile(
        &mut p,
        &[original],
        std::slice::from_mut(&mut fragment),
        "C Lfixture/Runner;\nK a()I\n",
    )
    .unwrap();
    // The original sget, operand and return are holes in the installed plan.
    assert_eq!(
        fragment.methods[0].code.as_ref().unwrap().units[2..],
        [0, 0, 0]
    );
    result
}

fn boot_fixture() -> Vec<u8> {
    let mut p = Pool::default();
    let mut c = sample(&mut p, "privateHelper", "staticCounter");
    let mut layout = sample(&mut p, "dispatch", "instanceCounter");
    layout.fields[0].flags = PUBLIC;
    layout.methods[0].flags = PUBLIC;
    layout.methods[0].virtual_ = true;
    let code = layout.methods[0].code.as_mut().unwrap();
    code.ins = 1;
    code.units = vec![0x12, 0x0f];
    c.fields.extend(layout.fields);
    c.methods.extend(layout.methods);
    c.file = p.sid(b"Runner.java");
    c.interfaces.push(p.sid(b"Lfixture/Marker;"));
    writer::build(&mut p, &mut [c]).unwrap()
}

#[test]
fn boot_keeps_only_layout_members_and_borrows_unused_strings() {
    let mut p = Pool::default();
    let mut rows = vec![];
    reader::boot(&mut p, &boot_fixture(), |ty, def| rows.push((ty, def))).unwrap();
    assert_eq!(rows.len(), 1);
    let (ty, def) = rows.pop().unwrap();
    assert_eq!(p.text(ty), "Lfixture/Runner;");
    assert_eq!(p.text(def.parent), "Ljava/lang/Object;");
    assert_eq!(def.flags, PUBLIC);
    assert_eq!(def.interfaces, [p.lookup("Lfixture/Marker;").unwrap()]);
    assert_eq!(p.fields.items.len(), 1);
    assert_eq!(p.methods.items.len(), 1);
    assert_eq!(def.instance, [0]);
    assert_eq!(def.virtuals, [0]);
    assert_eq!(p.text(p.fields[0].name), "instanceCounter");
    assert_eq!(p.text(p.methods[0].name), "dispatch");
    for unused in ["privateHelper", "staticCounter", "Runner.java"] {
        assert_eq!(p.lookup(unused), None);
    }
}

#[test]
fn boot_still_validates_unused_names_members_and_offsets() {
    let original = boot_fixture();
    let class = binary::uint(&original, 100).unwrap();
    let members = binary::uint(&original, class + 24).unwrap();
    let file_idx = binary::uint(&original, class + 16).unwrap();
    let strings = binary::uint(&original, 60).unwrap();
    let file_data = binary::uint(&original, strings + file_idx * 4).unwrap();
    let fields = binary::uint(&original, 84).unwrap();
    let methods = binary::uint(&original, 92).unwrap();
    let proto = binary::uint(&original, 76).unwrap();
    // Each group has exactly one member, and every index and access flag fits one byte.
    assert_eq!(&original[members..members + 4], &[1, 1, 1, 1]);
    for (offset, replacement) in [
        (file_data, 0),          // unused source file MUTF-8 length
        (fields + 8 + 4, 255),   // static field name
        (methods + 8 + 4, 255),  // direct method name
        (fields + 8, 255),       // unused owner index
        (methods + 8 + 2, 255),  // unused method prototype index
        (members + 5, 0),        // static declaration with no static flag
        (members + 8, 127),      // direct declaration index
        (class + 16, 255),       // source file index
        (class + 31, 127),       // initializers outside file
        (proto, file_idx as u8), // shorty must match the declared proto
    ] {
        let mut bad = original.clone();
        bad[offset] = replacement;
        assert!(
            reader::boot(&mut Pool::default(), &bad, |_, _| {}).is_err(),
            "offset {offset}"
        );
    }
}

#[test]
fn rebuilds_from_destination_ids_and_relocates_insertions() {
    let plan = recipe();
    assert_eq!(recipe(), plan);
    let mut p = Pool::default();
    sample(&mut p, "unused", "unused");
    let mut stock = sample(&mut p, "b", "z");
    let file = p.sid(b"DifferentSource.java");
    stock.file = file;
    let id = stock.methods[0].id;
    let field = stock.fields[0].id;
    let mut out = vec![stock];
    rules::apply(&mut p, &mut out, &plan).unwrap();
    let dex = writer::build(&mut p, &mut out).unwrap();
    let actual = reader::parse(&mut p, &dex).unwrap();
    assert_eq!(actual[0].file, file);
    assert_eq!(actual[0].methods[0].id, id);
    assert_eq!(
        actual[0].methods[0].code.as_ref().unwrap().units,
        [0x160, field, 0x60, field, 0x0f]
    );
    assert!(rules::apply(&mut p, &mut out, &plan).is_err());
}

#[test]
fn no_arbitrary_choice_for_two_shape_matches() {
    let mut p = Pool::default();
    let mut c = sample(&mut p, "b", "z");
    c.methods.extend(sample(&mut p, "c", "z").methods);
    let reason = rules::apply(&mut p, &mut vec![c], &recipe()).unwrap_err();
    assert!(reason.contains("ambiguous method"));
}

#[test]
fn changed_import_or_method_is_rejected() {
    let mut p = Pool::default();
    let mut c = sample(&mut p, "a", "x");
    let plan = recipe();
    c.fields[0].flags |= PUBLIC;
    assert!(rules::apply(&mut p, &mut vec![c.clone()], &plan)
        .unwrap_err()
        .contains("access changed"));
    c.fields.clear();
    assert!(rules::apply(&mut p, &mut vec![c.clone()], &plan)
        .unwrap_err()
        .contains("missing stock import"));
    c.methods[0].code.as_mut().unwrap().units = vec![0x12, 0x0f];
    assert!(rules::apply(&mut p, &mut vec![c], &plan)
        .unwrap_err()
        .contains("context changed"));
}

#[test]
fn corrupt_input_fails_before_application() {
    let mut p = Pool::default();
    let mut original = vec![sample(&mut p, "a", "x")];
    let mut plan = recipe();
    for at in [0, 5, 12, 40, plan.len() - 1] {
        assert!(rules::apply(&mut p, &mut original, &plan[..at]).is_err());
    }
    plan[16] ^= 1;
    assert!(rules::apply(&mut p, &mut original, &plan).is_err());
    let mut raw = writer::build(&mut p, &mut original).unwrap();
    assert!(binary::odex(&raw).is_err());
    for n in [0, 8, 32, raw.len() - 1] {
        assert!(binary::dex_header(&raw[..n], false).is_err());
    }
    raw[12] ^= 1;
    let sum = adler2::adler32_slice(&raw[12..]);
    raw[8..12].copy_from_slice(&sum.to_le_bytes());
    assert!(binary::dex_header(&raw, false).is_err());
}
