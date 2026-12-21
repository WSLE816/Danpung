// SPDX-License-Identifier: GPL-3.0-or-later
use super::*;

fn class(p: &mut Pool, desc: &str) -> Class {
    Class {
        ty: p.sid(desc.as_bytes()),
        flags: PUBLIC | 16,
        parent: p.sid(b"Ljava/lang/Object;"),
        file: NONE,
        interfaces: vec![],
        methods: vec![],
        fields: vec![],
        anns: vec![],
    }
}

fn add_field(p: &mut Pool, c: &mut Class, name: &str, ty: &str) -> Id {
    let name = p.sid(name.as_bytes());
    let sig = p.sid(ty.as_bytes());
    let id = p.fields.intern(Member {
        owner: c.ty,
        name,
        sig,
    });
    c.fields.push(Field {
        id,
        flags: 2,
        value: None,
        anns: vec![],
    });
    id
}

fn add_method(p: &mut Pool, c: &mut Class, name: &str, ret: &str, flags: u32, units: Vec<u32>) {
    let name = p.sid(name.as_bytes());
    let ret = p.sid(ret.as_bytes());
    let sig = p.protos.intern(Proto { ret, args: vec![] });
    let id = p.methods.intern(Member {
        owner: c.ty,
        name,
        sig,
    });
    c.methods.push(Method {
        id,
        flags,
        virtual_: flags & STATIC == 0,
        params: vec![],
        anns: vec![],
        code: Some(Box::new(Code {
            regs: 2,
            ins: u16::from(flags & STATIC == 0),
            units,
            tries: vec![],
            debug: Debug::default(),
        })),
    });
}

fn status(p: &mut Pool, names: [&str; 4]) -> Class {
    let mut c = class(p, STATUS);
    for (role, name) in ROLES.into_iter().zip(names) {
        let id = add_field(p, &mut c, role, "I");
        add_method(p, &mut c, name, "I", PUBLIC, vec![0x1052, id, 0xf]);
    }
    c
}

fn slots(p: &mut Pool) -> Class {
    let mut c = class(p, SWITCH);
    let mut u = vec![0x1a, p.sid(b"jP")];
    for role in ROLES.into_iter().chain(SERVICE_ROLES).rev() {
        u.extend([0x1a, p.sid(format!("@{role}").as_bytes())]);
    }
    u.push(0x0e);
    add_method(p, &mut c, "<clinit>", "V", STATIC, u);
    c
}

fn bundle(p: &mut Pool, ids: [Id; 4]) -> [Id; 11] {
    let mut names = [NONE; 11];
    names[..4].copy_from_slice(&ids);
    for (i, name) in ["resume", "manager", "outer", "list", "queue", "lQ", "lP"]
        .into_iter()
        .enumerate()
    {
        names[i + 4] = p.sid(name.as_bytes());
    }
    names
}

#[test]
fn maps_swapped_and_new_names_once_and_preserves_the_keys() {
    for (names, rebind) in [
        (LEGACY, false),
        (RECENT, false),
        (RECENT, true),
        (["jR", "iW", "jQ", "jP"], true),
        (["readPPType", "t", "conn_8", "readyState"], true),
    ] {
        let mut p = Pool::default();
        let stock = status(&mut p, names);
        let mut table = slots(&mut p);
        let before = table.clone();
        let ids = readers(&p, &stock).unwrap();
        assert_eq!(ids.map(|i| p.text(i)), names);
        let expected = bundle(&mut p, ids);
        bind_slots(&p, &mut table, expected, rebind).unwrap();
        assert_eq!(before != table, rebind);
        let code = table.methods[0].code.as_ref().unwrap();
        assert_eq!(p.text(code.units[1]), "jP");
        if rebind {
            for (i, name) in expected.into_iter().enumerate() {
                assert_eq!(code.units[23 - i * 2], name);
            }
        }
    }
}

#[test]
fn rejects_non_readers_and_reads_from_a_different_register() {
    let mut p = Pool::default();
    let original = status(&mut p, RECENT);
    let mut alt = original.clone();
    let code = alt.methods[3].code.as_mut().unwrap();
    code.regs = 3;
    code.units[0] = 0x2152;
    code.units[2] = 0x10f;
    assert_eq!(readers(&p, &original), readers(&p, &alt));
    for case in 0..16 {
        let mut c = original.clone();
        let m = &mut c.methods[3];
        let u = m.code.as_mut().unwrap();
        match case {
            0 => u.units[0] = 0x0052,
            1 => u.units[0] = 0x1252,
            2 => u.units[2] = 0x010f,
            3 => u.units[2] = 0x000e,
            4 => u.units.push(0),
            5 => u.units[0] = 0x1054,
            6 => u.units[1] = c.fields[0].id,
            7 => u.ins = 2,
            8 => u.tries.push(Try {
                start: 0,
                end: 2,
                handlers: vec![],
            }),
            9 => m.flags |= STATIC,
            10 => m.flags |= 0x20000,
            11 => m.virtual_ = false,
            12 => c.fields[3].flags = STATIC,
            13 => m.code = None,
            14 => u.regs = 0,
            _ => m.flags = 2,
        }
        assert!(readers(&p, &c).is_err(), "case {case}");
    }
}

#[test]
fn rejects_ambiguity_and_incomplete_tables_without_partial_edits() {
    let mut p = Pool::default();
    let c = status(&mut p, RECENT);
    let ids = readers(&p, &c).unwrap();
    let mut copy = c.clone();
    add_method(&mut p, &mut copy, "jR", "V", PUBLIC, vec![0xe]);
    assert!(readers(&p, &copy).is_err());
    let mut copy = c.clone();
    add_method(
        &mut p,
        &mut copy,
        "alias",
        "I",
        PUBLIC,
        vec![0x1052, c.fields[3].id, 0xf],
    );
    assert!(readers(&p, &copy).is_err());
    let all = bundle(&mut p, ids);
    for bad in [p.sid(b"@unknown"), p.sid(b"@mPPType"), p.sid(b"@current")] {
        let mut helper = slots(&mut p);
        helper.methods[0].code.as_mut().unwrap().units[3] = bad;
        let original = helper.clone();
        assert!(bind_slots(&p, &mut helper, all, true).is_err());
        assert_eq!(helper, original);
    }
}

#[test]
fn service_members_cannot_be_selected_from_getter_names() {
    let mut p = Pool::default();
    let mut svc = class(&mut p, SERVICE);
    let mut bt = class(&mut p, BTCM);
    let mut handler = class(&mut p, HANDLER);
    add_method(&mut p, &mut svc, "dg", "V", PUBLIC, vec![0xe]);
    for (name, typ) in [
        ("lN", "Ljava/util/List;"),
        ("lO", HANDLER),
        ("lP", STATUS),
        ("lQ", STATUS),
    ] {
        add_field(&mut p, &mut svc, name, typ);
    }
    add_field(&mut p, &mut handler, "Gw", SERVICE);
    assert!(service_layout(&p, &svc, &handler, &bt).is_err());
    add_field(&mut p, &mut bt, "xz", MANAGER);
    assert_eq!(service_layout(&p, &svc, &handler, &bt), Ok(240));
    // A perfect name/type table with empty bodies may not pass discovery.
    let readers = status(&mut p, RECENT);
    assert!(discover(&p, &[svc.clone(), handler.clone(), bt.clone(), readers]).is_err());
    add_field(&mut p, &mut handler, "Gv", SERVICE);
    add_field(&mut p, &mut bt, "xy", MANAGER);
    assert!(service_layout(&p, &svc, &handler, &bt).is_err());
    bt.fields[0].flags = STATIC;
    assert_eq!(service_layout(&p, &svc, &handler, &bt), Ok(39));
    svc.methods[0].flags = 2;
    assert!(service_layout(&p, &svc, &handler, &bt).is_err());
}

#[test]
fn renamed_references_preserve_read_write_and_call_relationships() {
    use crate::link::anchor;
    let mut p = Pool::default();
    let mut helper = class(&mut p, "Ltest/record/a;");
    let left = add_field(&mut p, &mut helper, "aa", "I");
    let right = add_field(&mut p, &mut helper, "bb", "I");
    for name in ["xx", "yy", "zz"] {
        add_method(&mut p, &mut helper, name, "V", PUBLIC, vec![0x0e]);
    }
    let [a, b, c] = [0, 1, 2].map(|i| helper.methods[i].id);
    let local = [helper.ty].into_iter().collect();
    let fingerprint = |x, y, z, u, v| {
        let mut m = helper.methods[2].clone();
        m.code.as_mut().unwrap().units = vec![
            0x1052, x, 0x1052, y, 0x1059, z, 0x106e, u, 1, 0x106e, v, 1, 0x0e,
        ];
        anchor(&p, &local, &m, None).unwrap().shape
    };
    let original = fingerprint(left, right, left, a, a);
    assert_eq!(original, fingerprint(right, left, right, b, b));
    assert_ne!(original, fingerprint(left, right, right, a, a));
    assert_ne!(original, fingerprint(left, left, left, a, a));
    assert_ne!(original, fingerprint(left, right, left, a, c));
}

#[test]
fn direct_integer_provenance_survives_renaming_and_an_independent_trace() {
    let mut p = Pool::default();
    let stock = status(&mut p, ["kindNow", "viaNow", "liveNow", "readyNow"]);
    let owner = p.sid(b"Landroid/util/Log;");
    let name = p.sid(b"d");
    let string = p.sid(b"Ljava/lang/String;");
    let ret = p.sid(b"I");
    let sig = p.protos.intern(Proto {
        args: vec![string, string],
        ret,
    });
    let log = p.methods.intern(Member { owner, name, sig });
    let tag = p.sid(b"Tag");
    let value = p.sid(b"Status was read");
    let diag = vec![0x11a, tag, 0x21a, value, 0x2071, log, 0x21, 0];
    let mut changed = stock.clone();
    let fields = changed.fields.clone();
    for (i, m) in changed.methods.iter_mut().enumerate() {
        let code = m.code.as_mut().unwrap();
        code.regs = 4;
        let get = vec![0x3052, fields[i].id];
        code.units = match i {
            0 => [diag.clone(), get, vec![0x0f]].concat(),
            1 => [get, diag.clone(), vec![0x0f]].concat(),
            2 => [get, vec![0x101, 0x1201, 0x20f]].concat(),
            _ => [get, diag.clone(), vec![0x0102, 0, 0x03, 2, 1, 0x20f]].concat(),
        };
    }
    assert_eq!(readers(&p, &changed), readers(&p, &stock));
    for result in [
        vec![0x10f],
        vec![0x10a, 0x10f],
        vec![0x012, 0xf],
        vec![0xd8, 0x100, 0xf],
        vec![0x01, 0x10f],
        vec![0x402, 0, 0x40f],
        vec![0x138, 2, 0xf],
    ] {
        let mut invalid = changed.clone();
        let body = invalid.methods[3].code.as_mut().unwrap();
        body.units.truncate(2);
        body.units.extend(result);
        assert!(readers(&p, &invalid).is_err());
    }
    let mut clobber = changed.clone();
    let body = clobber.methods[3].code.as_mut().unwrap();
    body.units[2] = 0x1a;
    body.units[8] = 0x20;
    assert!(readers(&p, &clobber).is_err());
    let mut spoof = changed.clone();
    let fake = p.sid(b"Lnot/a/Logger;");
    let id = p.methods.intern(Member {
        owner: fake,
        name,
        sig,
    });
    spoof.methods[0].code.as_mut().unwrap().units[5] = id;
    assert!(readers(&p, &spoof).is_err());
}

#[test]
fn consumer_references_and_runtime_slots_are_distinct() {
    let table = Roles {
        methods: [0, 1, 2, 3, 4],
        fields: [0, 1, 2, 3, 4, 5],
        evidence: [5, 6, 7, 8],
        spp_check: 9,
        record: 10,
    };
    assert_eq!(table.layout_role(0), Some(1));
    assert_eq!(table.tag(Ref::Field, 0), Some(6));
    for i in 1..=4 {
        assert_eq!(table.layout_role(i), None);
    }
    for i in 5..9 {
        assert_eq!(table.layout_role(i), Some(i as u8 + 7));
    }
    // The first two methods implement Android callbacks. Only the queue
    // and selection consumers can have new names within the role.
    assert_eq!(table.tag(Ref::Method, 5), None);
    assert_eq!(table.tag(Ref::Method, 6), None);
    assert_eq!(table.tag(Ref::Method, 7), Some(14));
    assert_eq!(table.tag(Ref::Method, 8), Some(15));
    assert_eq!(table.tag(Ref::Method, 9), Some(0x80));
    assert_eq!(table.tag(Ref::Field, 9), None);
    assert_eq!(table.tag(Ref::Method, 10), Some(0x81));
    assert_eq!(table.tag(Ref::Method, 11), None);
    assert_eq!(table.layout_role(9), None);
    assert_eq!(table.methods.len() + table.fields.len(), 11);
}

#[test]
fn service_consumer_requires_a_unique_callable_member_of_its_owner() {
    let mut p = Pool::default();
    let mut c = class(&mut p, SERVICE);
    add_method(
        &mut p,
        &mut c,
        "SendQueuedUpdate",
        "V",
        PUBLIC | 16,
        vec![0x0e],
    );
    let id = c.methods[0].id;
    let checked = |owner: &Class| flow::check_consumer(&p, owner, id).is_ok();
    assert!(checked(&c));
    let mut copy = c.clone();
    copy.ty = c.parent;
    assert!(!checked(&copy));
    let mut copy = c.clone();
    copy.methods[0].flags = PUBLIC;
    assert!(!checked(&copy));
    copy.methods[0].flags = PUBLIC | 16 | STATIC;
    assert!(!checked(&copy));
    let mut copy = c.clone();
    copy.methods[0].virtual_ = false;
    assert!(!checked(&copy));
    let mut copy = c.clone();
    copy.methods[0].code = None;
    assert!(!checked(&copy));
    c.methods.push(c.methods[0].clone());
    assert!(!checked(&c));
    let mut invalid = class(&mut p, SERVICE);
    add_method(&mut p, &mut invalid, "<init>", "V", PUBLIC | 16, vec![0x0e]);
    assert!(flow::check_consumer(&p, &invalid, invalid.methods[0].id).is_err());
}

#[test]
fn device_record_import_only_rewrites_the_two_argument_lookup() {
    fn member(p: &mut Pool, owner: Id, name: &str, args: &[&str], ret: &str) -> Id {
        let name = p.sid(name.as_bytes());
        let args = args.iter().map(|s| p.sid(s.as_bytes())).collect();
        let ret = p.sid(ret.as_bytes());
        let sig = p.protos.intern(Proto { args, ret });
        p.methods.intern(Member { owner, name, sig })
    }
    const OBJECT: &str = "Ljava/lang/Object;";
    const STRING: &str = "Ljava/lang/String;";
    const PEER: &str = "Lkr/danpung/usbexisting/SwitchCore$Peer;";
    let mut p = Pool::default();
    let mut helper = class(&mut p, RUNTIME);
    let svc = p.sid(SERVICE.as_bytes());
    let id = member(&mut p, svc, "Records", &[STRING, STRING], STATUS);
    let j = p.sid(b"j");
    let call = member(
        &mut p,
        helper.ty,
        "call",
        &[OBJECT, STRING, "[Ljava/lang/Class;", "[Ljava/lang/Object;"],
        OBJECT,
    );
    let lookup = member(&mut p, helper.ty, "oemRecord", &[OBJECT, PEER], "[I");
    let invoke = [0x21a, j, 0x5470, call, 0x3210, 0x11];
    for name in ["read", "bluetooth"] {
        add_method(&mut p, &mut helper, name, "[I", PUBLIC, invoke.to_vec());
    }
    helper.methods[0].id = lookup;
    for (op, regs) in [(0x5470, 0x3210), (0x576, 0)] {
        let mut f = helper.clone();
        let u = &mut f.methods[0].code.as_mut().unwrap().units;
        u[2] = op;
        u[4] = regs;
        bind_record(&p, std::slice::from_mut(&mut f), id).unwrap();
        assert_eq!(
            f.methods[0].code.as_ref().unwrap().units[1],
            p.methods[id].name
        );
        assert_eq!(f.methods[1].code.as_ref().unwrap().units, invoke);
        assert_eq!(p.text(j), "j");
    }
    for units in [
        [0x11a, j, 0x5470, call, 0x3210, 0x11].to_vec(),
        [0x21a, j, 0x5470, lookup, 0x3210, 0x11].to_vec(),
        [0x21a, j, 0x576, call, 1, 0x11].to_vec(),
        invoke.repeat(2),
        vec![0x21a, j, 0x11],
    ] {
        let mut f = helper.clone();
        f.methods[0].code.as_mut().unwrap().units = units.clone();
        assert!(bind_record(&p, std::slice::from_mut(&mut f), id).is_err());
        assert_eq!(f.methods[0].code.as_ref().unwrap().units, units);
    }
    assert!(bind_record(&p, &mut [helper.clone(), helper], id).is_err());
}
