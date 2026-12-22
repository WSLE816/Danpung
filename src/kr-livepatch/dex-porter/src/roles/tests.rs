// SPDX-License-Identifier: GPL-3.0-or-later
use super::*;
use crate::link::{anchor, Bindings};
use std::collections::HashSet;

fn class(p: &mut Pool, name: &str) -> Class {
    Class {
        ty: p.sid(name.as_bytes()),
        flags: PUBLIC,
        parent: p.sid(b"Ljava/lang/Object;"),
        file: NONE,
        interfaces: vec![],
        methods: vec![],
        fields: vec![],
        anns: vec![],
    }
}

fn method_ref(p: &mut Pool, owner: Id, name: &str, args: &[&str], ret: &str) -> Id {
    let name = p.sid(name.as_bytes());
    let args = args.iter().map(|a| p.sid(a.as_bytes())).collect();
    let ret = p.sid(ret.as_bytes());
    let sig = p.protos.intern(Proto { args, ret });
    p.methods.intern(Member { owner, name, sig })
}

fn body(id: Id, regs: u16, ins: u16, units: Vec<u32>) -> Method {
    Method {
        id,
        flags: STATIC,
        virtual_: false,
        anns: vec![],
        params: vec![],
        code: Some(Box::new(Code {
            regs,
            ins,
            units,
            tries: vec![],
            debug: Debug::default(),
        })),
    }
}

#[test]
fn prototype_has_exact_arity_and_return_type() {
    let mut p = Pool::default();
    let c = class(&mut p, "Lexample;");
    let id = method_ref(&mut p, c.ty, "a", &["Ljava/lang/String;", "[B"], "Z");
    let sig = p.methods[id].sig;
    assert!(prototype(&p, sig, "(Ljava/lang/String;[B)Z"));
    for wrong in [
        "(Ljava/lang/String;)Z",
        "(Ljava/lang/String;[BI)Z",
        "(Ljava/lang/String;[B)I",
        "(Ljava/lang/String;[B)ZZ",
        "(Ljava/lang/String;[B",
    ] {
        assert!(!prototype(&p, sig, wrong));
    }
}

#[test]
fn app_markers_and_role_claims_are_exclusive() {
    let p = Pool::default();
    assert!(discover(&p, &[], &HashSet::new(), |name| name == GPM || name == BT).is_err());
    for marker in [GPM, SETTINGS, MEDIA, BT, IAP, NAV] {
        assert!(discover(&p, &[], &HashSet::new(), |name| name == marker).is_err());
    }
    let mut map = Catalog::default();
    map.label(3, Role::Position).unwrap();
    assert!(map.label(4, Role::Position).is_err());
    assert!(map.label(3, Role::Duration).is_err());
    assert_eq!(Roles::App(Box::new(map)).tag(Ref::Field, 3), None);
}

#[test]
fn stable_typed_endpoint_controls_bluetooth_deletion() {
    let mut p = Pool::default();
    let mut c = class(&mut p, "Llocal/Editor;");
    let pp = p.sid(b"Landroid/phoneprojection/PPManager;");
    let string = "Ljava/lang/String;";
    let good = method_ref(
        &mut p,
        pp,
        "onWLDeviceDeleteDB",
        &[string, string, "I"],
        "Z",
    );
    let wrong_return = method_ref(
        &mut p,
        pp,
        "onWLDeviceDeleteDB",
        &[string, string, "I"],
        "V",
    );
    let wrong_owner = method_ref(
        &mut p,
        c.ty,
        "onWLDeviceDeleteDB",
        &[string, string, "I"],
        "Z",
    );
    let mut map = Catalog::default();
    for (i, target) in [wrong_return, wrong_owner, good].into_iter().enumerate() {
        let id = method_ref(&mut p, c.ty, ["l", "add", "moved"][i], &[string], "Z");
        c.methods
            .push(body(id, 4, 1, vec![0x406e, target, 0x3210, 0x12, 0x0f]));
    }
    services::inspect(SETTINGS, &p, &c, &mut map).unwrap();
    assert_eq!(map.labels.len(), 1);
    assert_eq!(map.labels[&c.methods[2].id], Role::DeviceDeletion);
    let duplicate = method_ref(&mut p, c.ty, "dup", &[string], "Z");
    let mut copy = c.methods[2].clone();
    copy.id = duplicate;
    c.methods.push(copy);
    assert!(services::inspect(SETTINGS, &p, &c, &mut Catalog::default()).is_err());
}

// Two getters of the same shape and type. Only the first field also
// receives a write. The evidence must stay with the field after a rename.
#[test]
fn field_producer_survives_renaming_and_ambiguous_original_is_refused() {
    let mut p = Pool::default();
    let mut c = class(&mut p, "Lfixture/Store;");
    let int = p.sid(b"I");
    let [left, right] = ["a", "b"].map(|n| {
        let name = p.sid(n.as_bytes());
        p.fields.intern(Member {
            owner: c.ty,
            name,
            sig: int,
        })
    });
    let [read, other, rebound] =
        ["get", "alt", "new"].map(|n| method_ref(&mut p, c.ty, n, &[], "I"));
    let put = method_ref(&mut p, c.ty, "put", &["I"], "V");
    let getter = |id, field| body(id, 1, 0, vec![0x60, field, 0x0f]);
    c.methods = vec![
        getter(read, left),
        getter(other, right),
        body(put, 1, 1, vec![0x67, left, 0x0e]),
    ];
    let local = HashSet::from([c.ty]);
    let graph = |c: &Class| {
        let mut app = Catalog::default();
        app.effects
            .inspect(&p, c, &HashSet::from([c.ty]), &app.labels, &app.views)
            .unwrap();
        Roles::App(Box::new(app))
    };
    let original = graph(&c);
    let proof = anchor(&p, &local, &c.methods[0], Some(&original)).unwrap();
    let resolver =
        |c: &Class| Bindings::default().resolve(&p, &local, c, read, &proof, Some(&graph(c)));
    c.methods[0].id = rebound;
    assert_eq!(resolver(&c), Ok(rebound));
    c.methods[0].id = read;
    c.methods.push(getter(rebound, left));
    assert!(resolver(&c).unwrap_err().contains("ambiguous"));
}

#[test]
fn local_delegates_are_checked_beyond_the_first_call() {
    let mut p = Pool::default();
    let mut c = class(&mut p, "Lfixture/Hub;");
    let framework = p.sid(b"Landroid/example/Service;");
    let a = method_ref(&mut p, framework, "startSession", &[], "V");
    let b = method_ref(&mut p, framework, "stopSession", &[], "V");
    let forward = method_ref(&mut p, c.ty, "x", &[], "V");
    let nested = method_ref(&mut p, c.ty, "y", &[], "V");
    let call = |id, target| body(id, 0, 0, vec![0x71, target, 0, 0x0e]);
    c.methods = vec![call(forward, nested), call(nested, a)];
    let proof = |c: &Class| {
        let mut app = Catalog::default();
        app.effects
            .inspect(&p, c, &HashSet::from([c.ty]), &app.labels, &app.views)
            .unwrap();
        anchor(
            &p,
            &HashSet::from([c.ty]),
            &c.methods[0],
            Some(&Roles::App(Box::new(app))),
        )
        .unwrap()
    };
    let before = proof(&c);
    c.methods[1] = call(nested, b);
    assert_ne!(proof(&c).shape, before.shape);
}

#[test]
fn role_names_do_not_leak_into_peer_evidence_and_public_calls_stay_distinct() {
    let mut p = Pool::default();
    let mut c = class(&mut p, "Lfixture/Controller;");
    let framework = p.sid(b"Landroid/example/Service;");
    let get = method_ref(&mut p, framework, "get", &[], "V");
    let set = method_ref(&mut p, framework, "set", &[], "V");
    let first = method_ref(&mut p, c.ty, "updateRejectedParameter", &[], "V");
    let next = method_ref(&mut p, c.ty, "f", &[], "V");
    let caller = method_ref(&mut p, c.ty, "run", &[], "V");
    let local = HashSet::from([c.ty]);
    let context = |c: &mut Class, id, call, role| {
        // Many batches plus a short tail. Changing just the final framework
        // call must still be visible.
        let mut words = [0x71, id, 0].repeat(1024);
        words.extend_from_slice(&[0x71, call, 0, 0x0e]);
        c.methods = vec![body(caller, 0, 0, words)];
        let mut app = Catalog::default();
        app.label(id, role).unwrap();
        app.effects
            .inspect(&p, c, &local, &app.labels, &app.views)
            .unwrap();
        let mut bytes = vec![];
        app.effects.append(Ref::Method, caller, &mut bytes);
        bytes
    };
    let original = context(&mut c, first, get, Role::Rejected);
    assert_eq!(original, context(&mut c, next, get, Role::Rejected));
    assert_ne!(original, context(&mut c, next, set, Role::Rejected));
    assert_ne!(original, context(&mut c, next, get, Role::SubmitParcel));
}

#[test]
fn payload_words_are_not_executable_evidence() {
    let method = body(0, 0, 0, vec![0x300, 2, 3, 0, 0x106e, 0, 0, 0x0e]);
    let mut offsets = vec![];
    walk(method.code.as_ref().unwrap(), |pc, _| offsets.push(pc)).unwrap();
    assert_eq!(offsets, [0, 7]);
    let bad = body(0, 0, 0, vec![0x200, 0xffff]);
    assert!(walk(bad.code.as_ref().unwrap(), |_, _| ()).is_err());
}

// Full dispatch → parcel → copy → locked field → getter fixture. No method
// except the native ABI callback has a reference firmware's spelling.
#[test]
fn rejection_requires_the_dispatch_argument_slot_lock_and_returned_copy() {
    let mut p = Pool::default();
    let mut c = class(&mut p, IAP);
    let message = "Lcom/tcc/iap2/Iap2NotiMsg;";
    let msg = p.sid(message.as_bytes());
    let parcel = p.sid(b"Landroid/os/Parcel;");
    let object = p.sid(b"Ljava/lang/Object;");
    let [lock, field, other] = [
        ("lock", object),
        ("mRejectedParameterMsg", msg),
        ("other", msg),
    ]
    .map(|(n, sig)| {
        let name = p.sid(n.as_bytes());
        let id = p.fields.intern(Member {
            owner: c.ty,
            name,
            sig,
        });
        c.fields.push(Field {
            id,
            flags: STATIC,
            value: None,
            anns: vec![],
        });
        id
    });
    let event = method_ref(
        &mut p,
        c.ty,
        "postEventFromNative",
        &["I", "I", "I", "Ljava/lang/Object;"],
        "V",
    );
    let reader = method_ref(&mut p, c.ty, "parse", &["Ljava/lang/Object;"], "V");
    let ctor = method_ref(&mut p, msg, "<init>", &["Landroid/os/Parcel;"], "V");
    let set = method_ref(&mut p, c.ty, "store", &[message], "V");
    let copy = method_ref(&mut p, msg, "<init>", &[message], "V");
    let get = method_ref(&mut p, c.ty, "fetch", &[], message);
    c.methods = vec![
        body(
            event,
            4,
            4,
            vec![
                0x2c, 8, 0, 0x1071, reader, 3, 14, 0, 0x200, 1, 0xc8, 0, 3, 0,
            ],
        ),
        body(
            reader,
            2,
            1,
            vec![
                0x22, msg, 0x11f, parcel, 0x2070, ctor, 0x10, 0x1071, set, 0, 14,
            ],
        ),
        body(
            set,
            3,
            1,
            vec![
                0x162, lock, 0x11d, 0x22, msg, 0x2070, copy, 0x20, 0x69, field, 0x11e, 14,
            ],
        ),
        body(
            get,
            4,
            1,
            vec![
                0x12, 0x162, lock, 0x11d, 0x262, field, 0x238, 9, 0x22, msg, 0x262, field, 0x2070,
                copy, 0x20, 0x11e, 0x11,
            ],
        ),
    ];
    c.methods[3].flags = PUBLIC;
    let identify = |service: &Class| {
        let mut map = Catalog::default();
        rejection::discover(&p, service, &mut map)?;
        map.labels
            .get(&reader)
            .copied()
            .ok_or_else(|| "not a parser".to_owned())
    };
    assert_eq!(identify(&c), Ok(Role::Rejected));
    let mut packed = c.clone();
    let u = &mut packed.methods[0].code.as_mut().unwrap().units;
    u[0] = 0x2b;
    u[8] = 0x100;
    assert_eq!(identify(&packed), Ok(Role::Rejected));
    let mut moved = c.clone();
    let v = &mut moved.methods[3].code.as_mut().unwrap().units;
    v[7] = 10;
    v[8] = 0x322;
    v[14] = 0x23;
    v.insert(15, 0x3007);
    assert_eq!(identify(&moved), Ok(Role::Rejected));
    for (method, off, value) in [
        (0, 0, 0x12c),
        (0, 1, 9),
        (0, 1, 0xffff),
        (0, 5, 2),
        (0, 9, u32::MAX),
        (0, 10, 0x1d),
        (0, 12, 4),
        (0, 12, 0xffff),
        (1, 6, 0x00),
        (1, 9, 1),
        (2, 7, 0x10),
        (2, 8, 0x269),
        (2, 9, other),
        (3, 2, other),
        (3, 4, 0x462),
        (3, 12, 0x2170),
        (3, 5, other),
        (3, 7, 8),
        (3, 11, other),
        (3, 14, 0x10),
        (3, 15, 0x21e),
        (3, 16, 0x211),
    ] {
        let mut bad = c.clone();
        bad.methods[method].code.as_mut().unwrap().units[off] = value;
        assert!(identify(&bad).is_err(), "method {method} word {off}");
    }
    for len in 0..14 {
        let mut short = c.clone();
        short.methods[0].code.as_mut().unwrap().units.truncate(len);
        assert!(identify(&short).is_err());
    }
}

#[test]
fn media_bridge_requires_the_forwarded_value_and_one_output_field() {
    let mut p = Pool::default();
    let mut c = class(&mut p, MEDIA);
    let sink = p.sid(b"Lfixture/Display;");
    let mode = p.sid(b"Lcom/hkmc/mode/ModeManager;");
    let [field, decoy] = ["a", "b"].map(|s| {
        let name = p.sid(s.as_bytes());
        p.fields.intern(Member {
            owner: c.ty,
            name,
            sig: sink,
        })
    });
    let getmode = method_ref(&mut p, mode, "getCurrentMode", &[], "I");
    let set = method_ref(&mut p, sink, "x", &["I"], "I");
    let valid = method_ref(&mut p, sink, "y", &["Z"], "I");
    let send = method_ref(&mut p, sink, "send", &["I"], "V");
    let inner = method_ref(&mut p, c.ty, "unrelated", &["I", "I", "I"], "V");
    let wrapper = method_ref(&mut p, c.ty, "wrapper", &[MEDIA, "I"], "V");
    let mut work = body(
        inner,
        6,
        4,
        vec![
            0x106e, getmode, 0, 0x2054, field, 0x206e, set, 0x30, 0x2054, field, 0x206e, valid,
            0x40, 0x2054, field, 0x206e, send, 0x50, 0x0e,
        ],
    );
    work.flags = 2;
    c.methods = vec![
        body(
            wrapper,
            4,
            2,
            vec![0x2012, 0x7112, 0x4070, inner, 0x1032, 0x0e],
        ),
        work,
    ];
    let role = |c: &Class| {
        let mut map = Catalog::default();
        media::discover(&p, c, &mut map).unwrap();
        map.labels.get(&wrapper).copied()
    };
    assert_eq!(role(&c), Some(Role::Duration));
    for (method, pc, v) in [
        (0, 4, 0x1023),
        (0, 0, 0x3012),
        (0, 1, 0x6112),
        (1, 4, decoy),
        (1, 9, decoy),
        (1, 14, decoy),
        (1, 17, 0x51),
    ] {
        let mut other = c.clone();
        other.methods[method].code.as_mut().unwrap().units[pc] = v;
        assert_eq!(role(&other), None);
    }
}

fn instance(id: Id, regs: u16, ins: u16, words: Vec<u32>) -> Method {
    let mut m = body(id, regs, ins, words);
    m.flags = PUBLIC;
    m.virtual_ = true;
    m
}
fn property(p: &mut Pool, owner: Id, ty: Id, name: &str) -> Id {
    let name = p.sid(name.as_bytes());
    p.fields.intern(Member {
        owner,
        name,
        sig: ty,
    })
}

#[test]
fn renamed_connect_status_must_write_read_and_forward_the_same_parameter() {
    let mut p = Pool::default();
    let mut c = class(&mut p, MEDIA);
    let id = method_ref(&mut p, c.ty, "anyName", &["I"], "V");
    let manager = p.sid(b"Landroid/dipo/DiPOManager;");
    let update = method_ref(&mut p, manager, "setDiPOConnectStatus", &["I"], "V");
    let int = p.sid(b"I");
    let status = property(&mut p, c.ty, int, "f");
    let unrelated = property(&mut p, c.ty, int, "z");
    let receiver = property(&mut p, c.ty, manager, "k");
    let words = vec![
        0x2359, status, 0x2152, status, 0x2054, receiver, 0x206e, update, 0x30, 0xe,
    ];
    let identify = |words| {
        let mut test = c.clone();
        test.methods.push(instance(id, 4, 2, words));
        let mut table = Catalog::default();
        behavior::inspect(MEDIA, &p, &test, &mut table).unwrap();
        table.labels.get(&id).copied()
    };
    assert_eq!(identify(words.clone()), Some(Role::ConnectStatus));
    for (index, value) in [
        (0, 0x2159),
        (3, unrelated),
        (4, 0x2154),
        (8, 0x31),
        (8, 0x10),
    ] {
        let mut bad = words.clone();
        bad[index] = value;
        assert_eq!(identify(bad), None);
    }
    c.methods.push(instance(id, 4, 2, words.clone()));
    let twin = method_ref(&mut p, c.ty, "other", &["I"], "V");
    c.methods.push(instance(twin, 4, 2, words));
    assert!(behavior::inspect(MEDIA, &p, &c, &mut Catalog::default()).is_err());
}

#[test]
fn cluster_transitions_check_the_receiver_and_values_at_both_calls() {
    let mut p = Pool::default();
    let c = class(&mut p, "Lcom/daudio/app/dipo/e/u;");
    let ty = p.sid(b"Lcom/hkmc/cluster/NavigationCluster;");
    let id = method_ref(&mut p, c.ty, "newName", &[], "V");
    let alive = method_ref(&mut p, ty, "responseNaviAliveStatus", &["Z"], "V");
    let state = method_ref(&mut p, ty, "updateOperationStatus", &["I"], "V");
    let first = property(&mut p, c.ty, ty, "one");
    let other = property(&mut p, c.ty, ty, "two");
    let identify = |words| {
        let mut test = c.clone();
        test.methods.push(instance(id, 3, 1, words));
        let mut table = Catalog::default();
        behavior::inspect(MEDIA, &p, &test, &mut table).unwrap();
        table.labels.get(&id).copied()
    };
    let mut words = vec![
        0x2054, first, 0x1112, 0x206e, alive, 0x10, 0x2054, first, 0x1112, 0x274, state, 0, 0xe,
    ];
    assert_eq!(identify(words.clone()), Some(Role::ClusterStart));
    let mut branched = words.clone();
    branched.splice(3..3, [0x39, 4, 0x29, 11]);
    assert_eq!(identify(branched.clone()), Some(Role::ClusterStart));
    branched[4] = 5;
    assert_eq!(identify(branched), None);
    words[2] = 0x112;
    words[8] = 0x2112;
    assert_eq!(identify(words.clone()), Some(Role::ClusterStop));
    for (i, bad) in [(5, 0), (7, other), (8, 0x1112), (11, 1)] {
        let mut v = words.clone();
        v[i] = bad;
        assert_eq!(identify(v), None);
    }
    // A temporary write must invalidate the previous constant in v1.
    words.splice(9..9, [0x11a, p.methods[id].name]);
    assert_eq!(identify(words), None);
}

#[test]
fn spec_level_requires_the_same_threshold_boolean_and_destination() {
    let mut p = Pool::default();
    let c = class(&mut p, "Lcom/daudio/app/dipo/i/e;");
    let id = method_ref(&mut p, c.ty, "bySpec", &[], "Z");
    let system = p.sid(b"Landroid/os/SystemProperties;");
    let get = method_ref(&mut p, system, "getInt", &["Ljava/lang/String;", "I"], "I");
    let key = p.sid(b"ro.product.opt.stepofspec");
    let identify = |branch: &[u32]| {
        let mut candidate = c.clone();
        let words = [
            vec![0x12, 0x11a, key, 0x2071, get, 1, 0x10a],
            branch.to_vec(),
        ]
        .concat();
        candidate.methods.push(body(id, 3, 0, words));
        let mut table = Catalog::default();
        behavior::inspect(MEDIA, &p, &candidate, &mut table).unwrap();
        table.labels.get(&id).copied()
    };
    let expected = Some(Role::StepOfSpec);
    assert_eq!(identify(&[0x213, 999, 0x2134, 3, 0x1012, 0xf]), expected);
    assert_eq!(
        identify(&[0x214, 999, 0, 0x2134, 4, 0x13, 1, 0xf]),
        expected
    );
    assert_eq!(
        identify(&[0x213, 999, 0x2135, 4, 0x29, 3, 0x1012, 0xf]),
        expected
    );
    assert_eq!(
        identify(&[0x213, 999, 0x2135, 3, 0x228, 0x1012, 0xf]),
        expected
    );
    for wrong in [
        vec![0x213, 998, 0x2134, 3, 0x1012, 0xf],
        vec![0x213, 999, 0x2135, 3, 0x1012, 0xf],
        vec![0x213, 999, 0x2135, 4, 0x29, 2, 0x1012, 0xf],
        vec![0x213, 999, 0x2134, 3, 0x1112, 0x10f],
    ] {
        assert_eq!(identify(&wrong), None);
    }
}

// A short name alone cannot distinguish this setter from an unrelated
// boolean property. Follow the OEM reader and both independent call paths.
#[test]
fn voice_state_needs_one_writer_and_all_three_transitions() {
    let mut p = Pool::default();
    let mut state = class(&mut p, "Lcom/daudio/app/dipo/i/e;");
    let mut service = class(&mut p, MEDIA);
    let mut listener = class(&mut p, "Lexample/Micom;");
    listener.parent = p.sid(b"Lcom/hkmc/media/MicomAudioStateChangeListener;");
    let z = p.sid(b"Z");
    let voice = property(&mut p, state.ty, z, "vo");
    let other = property(&mut p, state.ty, z, "zz");
    let reader = method_ref(&mut p, state.ty, "it", &[], "Z");
    let writer = method_ref(&mut p, state.ty, "renamed", &["Z"], "V");
    let decoy = method_ref(&mut p, state.ty, "am", &["Z"], "V");
    let start = method_ref(&mut p, listener.ty, "onVuiStart", &[], "V");
    let end = method_ref(&mut p, listener.ty, "onVuiEnd", &[], "V");
    let extra = method_ref(&mut p, service.ty, "y", &["I"], "V");
    let setter = |id, field| instance(id, 3, 2, vec![0x125c, field, 0xe]);
    state
        .methods
        .push(instance(reader, 2, 1, vec![0x1055, voice, 0xf]));
    state.methods.push(setter(writer, voice));
    state.methods.push(setter(decoy, other));
    let notify = |id, value| instance(id, 3, 1, vec![value, 0x206e, writer, 0x10, 0xe]);
    listener.methods.push(notify(start, 0x1112));
    listener.methods.push(notify(end, 0x0112));
    service.methods.push(instance(
        extra,
        4,
        2,
        vec![0x0112, 0x206e, writer, 0x10, 0xe],
    ));
    let original = [state, listener, service];
    let identify = |classes: &[Class]| {
        let mut table = Catalog::default();
        media::vui(&p, classes, &mut table)?;
        Ok::<_, String>(table.labels)
    };
    assert_eq!(
        identify(&original).unwrap(),
        HashMap::from([(writer, Role::VoiceState)])
    );
    for (index, method, word, replacement) in [
        (0, 0, 1, other),  // read a different flag
        (0, 0, 2, 0x10f),  // return a different register
        (0, 1, 0, 0x105c), // store a local instead of the boolean argument
        (0, 2, 1, voice),  // two candidate setters
        (1, 0, 2, decoy),  // voice start and stop no longer agree
        (1, 1, 2, decoy),
        (2, 0, 2, decoy), // alternate end not covered
    ] {
        let mut bad = original.clone();
        bad[index].methods[method].code.as_mut().unwrap().units[word] = replacement;
        assert!(identify(&bad).is_err());
    }
}
