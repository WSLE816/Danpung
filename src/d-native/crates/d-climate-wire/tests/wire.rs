// SPDX-License-Identifier: GPL-3.0-or-later
use d_climate_wire::{
    dcc4, status, CallerRole, Dcb1, Dcl1, Error, Header, ListenerEventKind, MethodId, OemService,
    Protocol, DCB1_ADDRESS, DCL1_ADDRESS, HEADER_BYTES, MAX_PAYLOAD,
};

#[test]
fn dcl1_all_frames_round_trip_including_negative_words() -> Result<(), Error> {
    let words = core::array::from_fn(|i| -100 - i as i32);
    let cases = [
        (
            Dcl1::Hello {
                role: CallerRole::Cp,
                abi_ver: 0x0102,
                build_hash: u64::MAX - 5,
            },
            0x01,
            13,
        ),
        (
            Dcl1::HelloOk {
                epoch: 7,
                caps_mask: 1 << 63,
                words,
            },
            0x02,
            116,
        ),
        (
            Dcl1::Req {
                req_id: u32::MAX,
                dcc4_op: 32,
                expected: -1,
                deadline_ms: 650,
            },
            0x10,
            11,
        ),
        (
            Dcl1::Rep {
                req_id: 1,
                why: dcc4::WHY_TIMEOUT,
                words,
            },
            0x11,
            112,
        ),
        (Dcl1::Sub { mask: 42 }, 0x20, 4),
        (
            Dcl1::Evt {
                seq: u32::MAX,
                caps_mask: u64::MAX,
                words,
            },
            0x21,
            116,
        ),
        (Dcl1::Ping { nonce: 123 }, 0x30, 4),
        (Dcl1::Pong { nonce: 456 }, 0x31, 4),
        (Dcl1::Bye, 0x3f, 0),
    ];
    let mut out = [0; HEADER_BYTES + MAX_PAYLOAD];
    for (message, op, len) in cases {
        let n = message.encode(&mut out)?;
        assert_eq!(n, HEADER_BYTES + usize::from(len));
        let frame = out.get(..n).ok_or(Error::Length)?;
        assert_eq!(Protocol::Dcl1.decode_header(frame), Ok(Header { op, len }));
        assert_eq!(Dcl1::decode(frame), Ok(message));
        assert_eq!(Dcb1::decode(frame), Err(Error::Magic));
        for i in 0..n {
            assert!(Dcl1::decode(frame.get(..i).ok_or(Error::Length)?).is_err());
        }
        assert_eq!(
            message.encode(out.get_mut(..n - 1).ok_or(Error::Length)?),
            Err(Error::ShortBuffer)
        );
    }
    Ok(())
}

#[test]
fn dcb1_all_frames_round_trip_with_eight_fixed_slots() -> Result<(), Error> {
    let vals = [i32::MIN, -1, 0, 1, 3, 4, 5, i32::MAX];
    let cases = [
        (
            Dcb1::Hello {
                abi_ok_mask: (1 << 45) | (1 << 44) | (1 << 22) | (1 << 31),
                service_caps: 1 << 63,
            },
            0x01,
            16,
        ),
        (
            Dcb1::Call {
                call_id: 9,
                caller_role: CallerRole::Aa,
                svc: OemService::Bcm,
                method: MethodId::RequestHeatingSeatProfileCmd,
                is_write: true,
                argc: 8,
                args: [3, 3, 3, 7, 15, 15, 15, 3],
            },
            0x40,
            42,
        ),
        (
            Dcb1::Call {
                call_id: 10,
                caller_role: CallerRole::Cp,
                svc: OemService::Vr,
                method: MethodId::GetVrStatus,
                is_write: false,
                argc: 1,
                args: [0x52, 0, 0, 0, 0, 0, 0, 0],
            },
            0x40,
            42,
        ),
        (
            Dcb1::Call {
                call_id: 8,
                caller_role: CallerRole::Cp,
                svc: OemService::Datc,
                method: MethodId::GetTemperatureUnit,
                is_write: false,
                argc: 0,
                args: [0; 8],
            },
            0x40,
            42,
        ),
        (
            Dcb1::Ret {
                call_id: 8,
                status: status::ERR_BINDER,
                valc: 8,
                vals,
            },
            0x41,
            41,
        ),
        (
            Dcb1::Lsn {
                svc: OemService::Datc,
                kind: ListenerEventKind::DatcTemperatures,
                valc: 8,
                vals,
            },
            0x42,
            36,
        ),
    ];
    let mut out = [0; HEADER_BYTES + MAX_PAYLOAD];
    for (message, op, len) in cases {
        let n = message.encode(&mut out)?;
        assert_eq!(n, HEADER_BYTES + usize::from(len));
        let frame = out.get(..n).ok_or(Error::Length)?;
        assert_eq!(Protocol::Dcb1.decode_header(frame), Ok(Header { op, len }));
        assert_eq!(Dcb1::decode(frame), Ok(message));
        assert_eq!(Dcl1::decode(frame), Err(Error::Magic));
        for i in 0..n {
            assert!(Dcb1::decode(frame.get(..i).ok_or(Error::Length)?).is_err());
        }
        assert_eq!(
            message.encode(out.get_mut(..n - 1).ok_or(Error::Length)?),
            Err(Error::ShortBuffer)
        );
    }
    Ok(())
}

#[test]
fn golden_req_carries_signed_expected_and_650_ms_in_little_endian() -> Result<(), Error> {
    let request = Dcl1::Req {
        req_id: 0x12345678,
        dcc4_op: 32,
        expected: -2,
        deadline_ms: 650,
    };
    let bytes = *b"DCL1\x02\x10\x0b\0\x78\x56\x34\x12\x20\xfe\xff\xff\xff\x8a\x02";
    let mut out = [0; 19];
    assert_eq!(request.encode(&mut out)?, out.len());
    assert_eq!(out, bytes);
    assert_eq!(Dcl1::decode(&bytes), Ok(request));

    for (offset, bad) in [(12, 33), (17, 0x8b)] {
        let mut malformed = bytes;
        *malformed.get_mut(offset).ok_or(Error::InvalidField)? = bad;
        assert_eq!(Dcl1::decode(&malformed), Err(Error::InvalidField));
    }
    for (op, deadline) in [(33, 650), (0, 651)] {
        let invalid = Dcl1::Req {
            req_id: 0,
            dcc4_op: op,
            expected: -1,
            deadline_ms: deadline,
        };
        assert_eq!(invalid.encode(&mut out), Err(Error::InvalidField));
    }
    Ok(())
}

#[test]
fn golden_hello_role_and_hash_with_no_alignment_bytes() -> Result<(), Error> {
    let msg = Dcl1::Hello {
        role: CallerRole::Aa,
        abi_ver: 0x12345678,
        build_hash: 0x8877665544332211,
    };
    let mut bytes = *b"DCL1\x02\x01\x0d\0\x01\x78\x56\x34\x12\x11\x22\x33\x44\x55\x66\x77\x88";
    assert_eq!(Dcl1::decode(&bytes), Ok(msg));
    bytes[8] = 0;
    assert_eq!(Dcl1::decode(&bytes), Err(Error::InvalidField));
    Ok(())
}

#[test]
fn bridge_rejects_unknown_ids_mistagged_writes_and_wrong_counts() -> Result<(), Error> {
    let call = |svc, is_write, argc| Dcb1::Call {
        call_id: 0x12345678,
        caller_role: CallerRole::Cp,
        svc,
        method: MethodId::SetRrDefoggerCmdAvn,
        is_write,
        argc,
        args: [1, 0, 0, 0, 0, 0, 0, 0],
    };
    let mut frame = [0; 50];
    let valid = call(OemService::Vr, true, 1);
    assert_eq!(valid.encode(&mut frame)?, frame.len());
    assert_eq!(
        frame.get(..22),
        Some(b"DCB1\x02\x40\x2a\0\x78\x56\x34\x12\x02\x08\x01\x08\x01\x01\x01\0\0\0".as_slice())
    );
    assert_eq!(Dcb1::decode(&frame), Ok(valid));
    for malformed in [
        call(OemService::Bcm, true, 1),
        call(OemService::Vr, false, 1),
        call(OemService::Vr, true, 0),
        call(OemService::Vr, true, 9),
    ] {
        assert_eq!(malformed.encode(&mut frame), Err(Error::InvalidField));
    }
    for (offset, bad) in [
        (12, 3),
        (13, 0),
        (13, 2),
        (14, 0xff),
        (16, 0),
        (16, 2),
        (17, 0),
        (17, 9),
    ] {
        let mut malformed = frame;
        *malformed.get_mut(offset).ok_or(Error::InvalidField)? = bad;
        assert_eq!(Dcb1::decode(&malformed), Err(Error::InvalidField));
    }
    let mut ret = [0; 49];
    Dcb1::Ret {
        call_id: 1,
        status: status::OK,
        valc: 8,
        vals: [0; 8],
    }
    .encode(&mut ret)?;
    ret[16] = 9;
    assert_eq!(Dcb1::decode(&ret), Err(Error::InvalidField));
    let mut lsn = [0; 44];
    Dcb1::Lsn {
        svc: OemService::Datc,
        kind: ListenerEventKind::DatcTemperatures,
        valc: 8,
        vals: [0; 8],
    }
    .encode(&mut lsn)?;
    for (offset, bad) in [(8, 2), (9, 0xff), (11, 7), (11, 9)] {
        let mut malformed = lsn;
        *malformed.get_mut(offset).ok_or(Error::InvalidField)? = bad;
        assert_eq!(Dcb1::decode(&malformed), Err(Error::InvalidField));
    }
    Ok(())
}

#[test]
fn header_limits_exact_body_lengths_and_unknown_opcode() -> Result<(), Error> {
    let mut bytes = *b"DCL1\x02\x3f\x00\x08";
    let max = Header {
        op: 0x3f,
        len: 2048,
    };
    assert_eq!(Protocol::Dcl1.decode_header(&bytes), Ok(max));
    let mut out = [0; 8];
    max.encode(Protocol::Dcl1, &mut out)?;
    assert_eq!(out, bytes);
    bytes[6] = 1;
    assert_eq!(Protocol::Dcl1.decode_header(&bytes), Err(Error::Length));
    assert_eq!(
        Header { op: 0, len: 2049 }.encode(Protocol::Dcb1, &mut out),
        Err(Error::Length)
    );
    assert_eq!(Dcl1::decode(b"DCL1\x01\x3f\0\0"), Err(Error::Version));
    assert_eq!(Dcl1::decode(b"DCL1\x02\x40\0\0"), Err(Error::Opcode));
    assert_eq!(Dcb1::decode(b"DCB1\x02\x20\0\0"), Err(Error::Opcode));
    assert_eq!(Dcl1::decode(b"DCL1\x02\x3f\0\0\0"), Err(Error::Length));
    assert_eq!(Dcl1::decode(b"DCL1\x02\x3f\x01\0\0"), Err(Error::Length));
    assert_eq!(
        Dcl1::decode(b"DCL1\x02\x30\x03\0\0\0\0"),
        Err(Error::ShortBuffer)
    );
    assert_eq!(Dcl1::decode(b"DCL1\x02\x3f\0\0"), Ok(Dcl1::Bye));
    Ok(())
}

#[test]
fn abstract_address_contains_one_leading_nul_and_optional_boot_suffix() -> Result<(), Error> {
    let id = "668377e3-ab01-4ddc-1234-9b3695ca7fd7";
    for (p, base) in [
        (Protocol::Dcl1, DCL1_ADDRESS),
        (Protocol::Dcb1, DCB1_ADDRESS),
    ] {
        let mut out = [0xff; 109];
        let n = p.address(None, &mut out)?;
        assert_eq!(out.get(..n), Some(base));
        assert_eq!(out.get(n), Some(&0xff));
        let n = p.address(Some(id), &mut out)?;
        assert_eq!(out.get(..base.len()), Some(base));
        assert_eq!(out.get(base.len()), Some(&b'.'));
        assert_eq!(out.get((base.len() + 1)..n), Some(id.as_bytes()));
        assert_eq!(out.get(n), Some(&0xff));
        for invalid in ["", "a\0b", "a/b", "id\n"] {
            assert_eq!(p.address(Some(invalid), &mut out), Err(Error::InvalidField));
        }
        assert_eq!(p.address(Some(id), &mut [0; 8]), Err(Error::ShortBuffer));
        let long_id = core::str::from_utf8(&[b'a'; 108]).map_err(|_| Error::InvalidField)?;
        assert_eq!(p.address(Some(long_id), &mut out), Err(Error::ShortBuffer));
    }
    Ok(())
}
