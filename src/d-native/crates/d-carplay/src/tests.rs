// SPDX-License-Identifier: GPL-3.0-or-later
use super::*;
use d_climate_wire::{MethodId, OemService};

#[test]
fn frozen_frames_require_cp_role_abi_and_direction() -> Result<(), d_climate_wire::Error> {
    let mut buf = [0; MAX_FRAME];
    for (role, abi, accepted) in [
        (CallerRole::Cp, 2, true),
        (CallerRole::Aa, 2, false),
        (CallerRole::Cp, 1, false),
    ] {
        let n = Dcl1::Hello {
            role,
            abi_ver: abi,
            build_hash: 0,
        }
        .encode(&mut buf)?;
        let data = buf.get(..n).ok_or(d_climate_wire::Error::Length)?;
        assert_eq!(valid_frame(Protocol::Dcl1, data, true), accepted);
        assert!(!valid_frame(Protocol::Dcl1, data, false));
        assert!(!valid_frame(Protocol::Dcb1, data, true));
    }
    let n = Dcb1::Call {
        call_id: 123,
        caller_role: CallerRole::Aa,
        svc: OemService::Datc,
        method: MethodId::SetVrClimateStatus,
        is_write: true,
        argc: 3,
        args: [0; 8],
    }
    .encode(&mut buf)?;
    let data = buf.get_mut(..n).ok_or(d_climate_wire::Error::Length)?;
    assert!(valid_frame(Protocol::Dcb1, data, false));
    assert!(!valid_frame(Protocol::Dcb1, data, true));
    *data.get_mut(16).ok_or(d_climate_wire::Error::Length)? = 0;
    assert!(!valid_frame(Protocol::Dcb1, data, false));
    Ok(())
}

#[test]
fn request_budget_is_nonzero_and_bounded_to_600ms() -> Result<(), d_climate_wire::Error> {
    for (budget, accepted) in [(0, false), (1, true), (600, true), (601, false)] {
        let mut buf = [0; MAX_FRAME];
        let n = Dcl1::Req {
            req_id: 1,
            dcc4_op: 1,
            expected: 5,
            deadline_ms: budget,
        }
        .encode(&mut buf)?;
        let data = buf.get(..n).ok_or(d_climate_wire::Error::Length)?;
        assert_eq!(valid_frame(Protocol::Dcl1, data, true), accepted);
    }
    Ok(())
}

#[cfg(target_os = "linux")]
mod linux {
    use super::*;
    use std::{
        io::{Read, Write},
        os::{fd::AsRawFd, unix::net::UnixStream},
        time::Instant,
    };

    #[test]
    fn idle_timeout_can_resume_but_partial_frame_fails_closed() -> std::io::Result<()> {
        let (c, mut peer) = UnixStream::pair()?;
        c.set_nonblocking(true)?;
        let mut buf = [0; MAX_FRAME];
        let start = Instant::now();
        let fd = c.as_raw_fd();
        assert_eq!(socket::recv_frame(Protocol::Dcl1, fd, &mut buf, 20), 0);
        assert!(start.elapsed().as_millis() < 600);
        peer.write_all(b"DCL1\x02\x21\x04\x00\x01\x02\x03\x04")?;
        assert_eq!(socket::recv_frame(Protocol::Dcl1, fd, &mut buf, 50), 12);
        peer.write_all(b"DC")?;
        assert_eq!(socket::recv_frame(Protocol::Dcl1, fd, &mut buf, 20), -1);
        Ok(())
    }

    #[test]
    fn partial_body_oversize_eof_and_sigpipe_are_fatal() -> std::io::Result<()> {
        for header in [b"DCL1\x02\x21\x04\x00", b"DCL1\x02\x21\x01\x08"] {
            let (c, mut peer) = UnixStream::pair()?;
            c.set_nonblocking(true)?;
            let fd = c.as_raw_fd();
            assert_eq!(socket::send_frame(fd, header, 50), 8);
            let mut ack = [0; 8];
            peer.read_exact(&mut ack)?;
            assert_eq!(&ack, header);
            peer.write_all(header)?;
            let mut buf = [0; MAX_FRAME];
            assert_eq!(socket::recv_frame(Protocol::Dcl1, fd, &mut buf, 20), -1);
            drop(peer);
            assert_eq!(socket::recv_frame(Protocol::Dcl1, fd, &mut buf, 50), -1);
            assert_eq!(socket::send_frame(fd, header, 50), -1);
        }
        Ok(())
    }
}

#[allow(
    clippy::unwrap_used,
    clippy::expect_used,
    clippy::indexing_slicing,
    clippy::arithmetic_side_effects,
    clippy::panic
)]
mod jni_streams {
    use super::*;
    use d_danpung_cp::{
        bplist::{self, BplistEncode},
        opack::OpackWriter,
    };
    use std::{cell::Cell, vec::Vec};

    struct MockArray {
        data: Vec<u8>,
    }

    #[repr(C)]
    struct MockEnvState {
        table_ptr: *const *const c_void,
        exception: Cell<bool>,
        frames: Cell<i32>,
        before_write: Cell<Option<fn() -> bool>>,
    }

    unsafe extern "system" fn mock_clear(env: JniEnv) {
        // SAFETY: all callbacks share an immutable fixture. Only Cell state changes.
        let st = unsafe { &*env.cast::<MockEnvState>() };
        st.exception.set(false);
    }

    unsafe extern "system" fn mock_push(env: JniEnv, cap: i32) -> i32 {
        // SAFETY: all callbacks share an immutable fixture. Only Cell state changes.
        let st = unsafe { &*env.cast::<MockEnvState>() };
        if cap <= 0 {
            st.exception.set(true);
            return -1;
        }
        st.frames.set(st.frames.get().saturating_add(1));
        0
    }

    unsafe extern "system" fn mock_pop(env: JniEnv, res: *mut c_void) -> *mut c_void {
        // SAFETY: all callbacks share an immutable fixture. Only Cell state changes.
        let st = unsafe { &*env.cast::<MockEnvState>() };
        st.frames.set(st.frames.get().saturating_sub(1));
        res
    }

    unsafe extern "system" fn mock_len(_: JniEnv, arr: *mut c_void) -> i32 {
        // SAFETY: this mock receives a live MockArray as the only byte[] representation.
        let a = unsafe { &*arr.cast::<MockArray>() };
        i32::try_from(a.data.len()).unwrap_or(-1)
    }

    unsafe extern "system" fn mock_get(
        env: JniEnv,
        arr: *mut c_void,
        start: i32,
        len: i32,
        dst: *mut u8,
    ) {
        // SAFETY: all callbacks share an immutable fixture. Only Cell state changes.
        let st = unsafe { &*env.cast::<MockEnvState>() };
        // SAFETY: this mock receives a live MockArray as the only byte[] representation.
        let a = unsafe { &*arr.cast::<MockArray>() };
        let (s,n) = (start as usize, len as usize);
        if s.checked_add(n).is_none_or(|end| end > a.data.len()) {
            st.exception.set(true);
            return;
        }
        // SAFETY: the checked input and JNI destination are distinct buffers of n bytes.
        unsafe { core::ptr::copy_nonoverlapping(a.data.as_ptr().add(s), dst, n) };
    }

    unsafe extern "system" fn mock_set(
        env: JniEnv,
        arr: *mut c_void,
        start: i32,
        len: i32,
        src: *const u8,
    ) {
        // SAFETY: all callbacks share an immutable fixture. Only Cell state changes.
        let st = unsafe { &*env.cast::<MockEnvState>() };
        // SAFETY: the mock setter holds exclusive access for this synchronous copy.
        let a = unsafe { &mut *arr.cast::<MockArray>() };
        let (s,n) = (start as usize, len as usize);
        if s.checked_add(n).is_none_or(|end| end > a.data.len()) || st.before_write.take().is_some_and(|hook| !hook()) {
            st.exception.set(true);
            return;
        }
        // SAFETY: the range fits, and the source is a distinct native buffer.
        unsafe { core::ptr::copy_nonoverlapping(src, a.data.as_mut_ptr().add(s), n) };
    }

    unsafe extern "system" fn mock_check(env: JniEnv) -> u8 {
        // SAFETY: the full mock lives on the invoking test thread.
        let st = unsafe { &*env.cast::<MockEnvState>() };
        u8::from(st.exception.get())
    }

    fn mock_table() -> [*const c_void; 229] {
        let mut slots = [core::ptr::null(); 229];
        slots[17] = mock_clear as *const c_void;
        slots[19] = mock_push as *const c_void;
        slots[20] = mock_pop as *const c_void;
        slots[171] = mock_len as *const c_void;
        slots[200] = mock_get as *const c_void;
        slots[208] = mock_set as *const c_void;
        slots[228] = mock_check as *const c_void;
        slots
    }

    #[test]
    fn dpjni01_table_matches_contract() {
        assert_eq!(&TABLE.magic, b"DPJNI01\0");
        assert_eq!(TABLE.count, 28);
        assert_eq!(CP_ROWS, 25);
        assert_eq!(IAP2_ROWS, 3);
        let cp = carplay_methods();
        let expected_cp: [(&[u8], &[u8]); 25] = [
            (b"nativeAbiVersion\0", b"()I\0"),
            (b"nativeOpen\0", b"(I)I\0"),
            (b"nativeSend\0", b"(II[BI)I\0"),
            (b"nativeRecv\0", b"(II[BI)I\0"),
            (b"nativeClose\0", b"(I)V\0"),
            (b"nativeBindCarPlayCore\0", b"()I\0"),
            (b"nativeUnbindCarPlayCore\0", b"()V\0"),
            (b"nativeSyncCarPlayPolicy\0", b"([B)I\0"),
            (b"nativeTakeStreamKey\0", b"(I[B)I\0"),
            (b"nativeStreamCipherInit\0", b"(I[B)I\0"),
            (b"nativeStreamSeal\0", b"(I[BII[BI)I\0"),
            (b"nativeStreamOpen\0", b"(I[BII[BI)I\0"),
            (b"nativeUiSyncStep\0", b"(I[BII[B)I\0"),
            (b"nativePrimaryTbt\0", b"(IIIIIIIII)I\0"),
            (b"nativeDisplayFlags\0", b"()I\0"),
            (b"nativeProjectionWidth\0", b"(IIII)I\0"),
            (b"nativePanelEvent\0", b"(II)I\0"),
            (b"nativeDemoArchive\0", b"(I[B)I\0"),
            (b"nativeClimateLayout\0", b"([BII)I\0"),
            (b"nativeOpackDecode\0", b"([B[I)[I\0"),
            (b"nativeOpackEncode\0", b"([I[B)[B\0"),
            (b"nativeVehicle\0", b"(IIII[IJJ)I\0"),
            (b"nativeClimateFrame\0", b"(I[I[BJ)I\0"),
            (b"nativeVehicleFrame\0", b"(I[BII[IJ)I\0"),
            (b"nativeOpackView\0", b"(I[I[B)[B\0"),
        ];
        for (row, (name, sig)) in cp.iter().zip(expected_cp) {
            let got_name =
                unsafe { core::slice::from_raw_parts(row.name.cast::<u8>(), name.len()) };
            let got_sig =
                unsafe { core::slice::from_raw_parts(row.signature.cast::<u8>(), sig.len()) };
            assert_eq!(got_name, name);
            assert_eq!(got_sig, sig);
            assert!(!row.function.is_null());
        }
    }

    #[test]
    fn layout_reader_has_no_session_or_frame_side_effects() {
        let slots = mock_table();
        let mock = MockEnvState {
            table_ptr: slots.as_ptr(),
            exception: Cell::new(false),
            frames: Cell::new(0),
            before_write: Cell::new(None),
        };
        let env: JniEnv = core::ptr::from_ref(&mock).cast_mut().cast();
        let select = |row: Option<&[u8]>, packed, hints| {
            let mut storage = row.map(|r| MockArray { data: r.to_vec() });
            let array = storage.as_mut().map_or(core::ptr::null_mut(), |s| {
                core::ptr::from_mut(s).cast()
            });
            // SAFETY: the mock JNI table and optional byte[] outlive this synchronous call.
            let value = unsafe {
                native_climate_layout(env, core::ptr::null_mut(), array, packed, hints)
            };
            assert_eq!(mock.frames.get(), 0);
            assert!(!mock.exception.get());
            value
        };
        let all = (1 << 22) - 1;
        let cool = 15 << 23;
        let smart = Some(&b"v2:29360128\n"[..]);
        assert_eq!(select(smart, all, cool), (3 << 20) | 2);
        assert_eq!(select(smart, all, 0), (3 << 15) | (1 << 17));
        assert_eq!(select(smart, -1, cool), -1);
        assert_eq!(select(None, all, cool), 131071);
        assert_eq!(select(Some(b"v1:0\n"), all, cool), 0);
        assert_eq!(select(Some(b"v1:0\r\n"), all, cool), 131071);
        assert_eq!(select(Some(b"v2:29360128\n "), all, cool), -1);
    }

    #[test]
    fn jni_stream_cipher_multi_frame_and_ui_sync_roundtrip() {
        // The function table has its own stable allocation. Callbacks only
        // borrow immutable state and never invalidate the table's provenance.
        let slots = mock_table();
        let mock = MockEnvState {
            table_ptr: slots.as_ptr(),
            exception: Cell::new(false),
            frames: Cell::new(0),
            before_write: Cell::new(None),
        };
        let env: JniEnv = core::ptr::from_ref(&mock).cast_mut().cast();
        let cls = core::ptr::null_mut();

        // Invalid slots are rejected.
        for bad_slot in [-1, 2, 4] {
            assert_eq!(
                unsafe { native_stream_cipher_init(env, cls, bad_slot, core::ptr::null_mut()) },
                -1
            );
        }

        // Slot 0 uses symmetric 32-byte key in both directions so slot 1 can open slot 0's frames.
        let mut keys_a = MockArray { data: std::vec![0u8; 64] };
        let mut keys_b = MockArray { data: std::vec![0u8; 64] };
        for i in 0..32 {
            keys_a.data[i] = (i as u8) + 1;
            keys_a.data[32 + i] = (i as u8) + 101;
            keys_b.data[i] = (i as u8) + 101;
            keys_b.data[32 + i] = (i as u8) + 1;
        }
        let mut bad_keys = MockArray { data: std::vec![0u8; 63] };
        assert_eq!(
            unsafe {
                native_stream_cipher_init(env, cls, 0, (&mut bad_keys as *mut MockArray).cast())
            },
            -1
        );
        assert_eq!(
            unsafe {
                native_stream_cipher_init(env, cls, 0, (&mut keys_a as *mut MockArray).cast())
            },
            0
        );
        assert_eq!(
            unsafe {
                native_stream_cipher_init(env, cls, 1, (&mut keys_b as *mut MockArray).cast())
            },
            0
        );

        // Multi-frame 40 KiB payload (3 chunks: 16384 + 16384 + 8192 = 40960 -> + 54 = 41014 B).
        let payload_len = 40 * 1024;
        let mut plain = MockArray {
            data: (0..(payload_len + 16)).map(|i| (i * 7 + 3) as u8).collect(),
        };
        let expected_sealed = payload_len + 3 * 18;
        let mut short_out = MockArray {
            data: std::vec![0u8; expected_sealed - 1],
        };
        // Short output fails atomically without advancing write_count!
        assert_eq!(
            unsafe {
                native_stream_seal(
                    env,
                    cls,
                    0,
                    (&mut plain as *mut MockArray).cast(),
                    8,
                    payload_len as i32,
                    (&mut short_out as *mut MockArray).cast(),
                    0,
                )
            },
            -1
        );

        let mut sealed = MockArray {
            data: std::vec![0u8; expected_sealed + 4],
        };
        let written = unsafe {
            native_stream_seal(
                env,
                cls,
                0,
                (&mut plain as *mut MockArray).cast(),
                8,
                payload_len as i32,
                (&mut sealed as *mut MockArray).cast(),
                4,
            )
        };
        assert_eq!(written, expected_sealed as i32);

        // Open all 3 frames on slot 1 at non-zero offsets.
        let mut opened = MockArray {
            data: std::vec![0xee; payload_len + 10],
        };
        let mut s_cursor = 4usize;
        let mut p_cursor = 5usize;
        for chunk_len in [0x4000usize, 0x4000, 0x2000] {
            let flen = 2 + chunk_len + 16;
            let got = unsafe {
                native_stream_open(
                    env,
                    cls,
                    1,
                    (&mut sealed as *mut MockArray).cast(),
                    s_cursor as i32,
                    flen as i32,
                    (&mut opened as *mut MockArray).cast(),
                    p_cursor as i32,
                )
            };
            assert_eq!(got, chunk_len as i32);
            s_cursor += flen;
            p_cursor += chunk_len;
        }
        assert_eq!(&opened.data[5..5 + payload_len], &plain.data[8..8 + payload_len]);

        // Cross-check wire byte-equivalence against d_danpung_cp::StreamCipher::seal_frames.
        let mut ref_sender = d_danpung_cp::StreamCipher::new();
        ref_sender.init(keys_a.data.first_chunk::<64>().unwrap());
        let mut ref_sealed = std::vec![0u8; expected_sealed];
        assert_eq!(
            ref_sender.seal_frames(&plain.data[8..8 + payload_len], &mut ref_sealed),
            Some(expected_sealed)
        );
        assert_eq!(&sealed.data[4..4 + expected_sealed], &ref_sealed[..]);

        // Empty payload seals 18-byte empty frame and opens to 0 bytes; tampered tag zero-wipes destination!
        let mut empty_sealed = MockArray { data: std::vec![0u8; 18] };
        assert_eq!(
            unsafe {
                native_stream_seal(
                    env,
                    cls,
                    0,
                    (&mut plain as *mut MockArray).cast(),
                    0,
                    0,
                    (&mut empty_sealed as *mut MockArray).cast(),
                    0,
                )
            },
            18
        );
        assert_eq!(
            unsafe {
                native_stream_open(
                    env,
                    cls,
                    1,
                    (&mut empty_sealed as *mut MockArray).cast(),
                    0,
                    18,
                    (&mut opened as *mut MockArray).cast(),
                    0,
                )
            },
            0
        );

        // Seal a 32-byte frame, tamper its tag, verify open returns -1 AND zeroes destination slice!
        let mut small_sealed = MockArray { data: std::vec![0u8; 50] };
        assert_eq!(
            unsafe {
                native_stream_seal(
                    env,
                    cls,
                    0,
                    (&mut plain as *mut MockArray).cast(),
                    0,
                    32,
                    (&mut small_sealed as *mut MockArray).cast(),
                    0,
                )
            },
            50
        );
        small_sealed.data[49] ^= 0x01;
        let mut dirty_out = MockArray { data: std::vec![0xaa; 40] };
        assert_eq!(
            unsafe {
                native_stream_open(
                    env,
                    cls,
                    1,
                    (&mut small_sealed as *mut MockArray).cast(),
                    0,
                    50,
                    (&mut dirty_out as *mut MockArray).cast(),
                    4,
                )
            },
            -1
        );
        assert_eq!(&dirty_out.data[..4], &[0xaa; 4]);
        assert_eq!(&dirty_out.data[4..36], &[0x00; 32]);
        assert_eq!(&dirty_out.data[36..], &[0xaa; 4]);

        // UiSync JNI: op=0 reopen, op=1 RESET frame -> 1 reply (>= 8 B), unbind wipes ciphers & UI_SYNC.
        assert_eq!(
            unsafe {
                native_ui_sync_step(env, cls, 0, core::ptr::null_mut(), 0, 0, core::ptr::null_mut())
            },
            0
        );
        assert_eq!(
            unsafe {
                native_ui_sync_step(env, cls, 2, core::ptr::null_mut(), 0, 0, core::ptr::null_mut())
            },
            -1
        );
        let mut hdr_buf = [0u8; 256];
        let hdr_len = bplist::encode(
            &BplistEncode::Dict(&[
                ("type", BplistEncode::Int(0)),
                ("ssn", BplistEncode::Int(0)),
                ("psn", BplistEncode::Int(1)),
                ("version", BplistEncode::Int(2)),
            ]),
            &mut hdr_buf,
        )
        .unwrap();
        let mut opack_buf = [0u8; 512];
        let mut ow = OpackWriter::new(&mut opack_buf);
        let open_tok = ow.begin_container(0xe0, 2).unwrap();
        ow.write_str("displayUUID").unwrap();
        ow.write_str("Cluster_Display").unwrap();
        ow.write_str("data").unwrap();
        ow.write_data(&hdr_buf[..hdr_len]).unwrap();
        ow.end_container(open_tok).unwrap();
        let opack_len = ow.position();

        let mut ui_in = MockArray {
            data: opack_buf[..opack_len].to_vec(),
        };
        let mut ui_out = MockArray {
            data: std::vec![0u8; 1024],
        };
        let step_n = unsafe {
            native_ui_sync_step(
                env,
                cls,
                1,
                (&mut ui_in as *mut MockArray).cast(),
                0,
                opack_len as i32,
                (&mut ui_out as *mut MockArray).cast(),
            )
        };
        assert!(step_n > 8);
        assert_eq!(ui_out.data[2], 1); // session = 1
        assert_eq!(ui_out.data[6], 1); // reply_count = 1

        // Verify locked .bss plaintext/ui_sync scratch buffers were volatile-zeroed before lock release!
        cipher_slot(0).unwrap().with(|s| {
            assert!(s.plain_buf.iter().all(|&b| b == 0));
        });
        cipher_slot(1).unwrap().with(|s| {
            assert!(s.plain_buf.iter().all(|&b| b == 0));
        });
        UI_SYNC.with(|u| {
            assert!(u.in_buf.iter().all(|&b| b == 0));
            assert!(u.out_buf.iter().all(|&b| b == 0));
        });

        // Depth 33 OPACK packet on JNI uiSyncStep returns -1 cleanly without panic or stack blowup.
        let mut deep33 = std::vec![0xd1u8; 32];
        deep33.push(0x01);
        let mut deep_in = MockArray { data: deep33 };
        assert_eq!(
            unsafe {
                native_ui_sync_step(
                    env,
                    cls,
                    1,
                    (&mut deep_in as *mut MockArray).cast(),
                    0,
                    33,
                    (&mut ui_out as *mut MockArray).cast(),
                )
            },
            -1
        );

        // 0.9.8 center DDP: op 0 latches the profile, op 1 answers Center_Display on its own session and appends the
        // first RequestLayout once a verified layout and a session target exist, op 3 sends later light/dark changes
        // without waiting for the phone. op 2 stays reserved.
        fn envelope(uuid: &str, kind: i64, ssn: i64, psn: i64, cmd: Option<&[u8]>) -> Vec<u8> {
            let mut fields = std::vec![
                ("type", BplistEncode::Int(kind)),
                ("ssn", BplistEncode::Int(ssn)),
                ("psn", BplistEncode::Int(psn)),
                ("version", BplistEncode::Int(2)),
            ];
            if let Some(c) = cmd {
                fields.push(("data", BplistEncode::Data(c)));
            }
            let mut hdr = [0u8; 2048];
            let hn = bplist::encode(&BplistEncode::Dict(&fields), &mut hdr).unwrap();
            let mut out = [0u8; 4096];
            let mut w = OpackWriter::new(&mut out);
            let tok = w.begin_container(0xe0, 2).unwrap();
            w.write_str("displayUUID").unwrap();
            w.write_str(uuid).unwrap();
            w.write_str("data").unwrap();
            w.write_data(&hdr[..hn]).unwrap();
            w.end_container(tok).unwrap();
            let n = w.position();
            out[..n].to_vec()
        }
        fn frames(out: &[u8], n: i32) -> Vec<Vec<u8>> {
            let n = n as usize;
            let count = usize::from(out[6]);
            let mut at = 8;
            let mut v = Vec::new();
            for _ in 0..count {
                let len = u32::from_le_bytes(out[at..at + 4].try_into().unwrap()) as usize;
                v.push(out[at + 4..at + 4 + len].to_vec());
                at += 4 + len;
            }
            assert_eq!(at, n);
            v
        }
        fn command_of(frame: &[u8]) -> (std::string::String, Vec<u8>) {
            let doc = d_danpung_cp::opack::validate(frame).unwrap();
            let uuid = doc.root_dict_get_str("displayUUID").unwrap().into();
            let hdr = bplist::decode_validate(doc.root_dict_get_data("data").unwrap(), 1 << 16).unwrap();
            (uuid, hdr.dict_get_data(hdr.root(), "data").map(<[u8]>::to_vec).unwrap_or_default())
        }
        let step = |pkt: &[u8], out: &mut MockArray| -> i32 {
            let mut input = MockArray { data: pkt.to_vec() };
            unsafe {
                native_ui_sync_step(
                    env,
                    cls,
                    1,
                    (&mut input as *mut MockArray).cast(),
                    0,
                    pkt.len() as i32,
                    (out as *mut MockArray).cast(),
                )
            }
        };
        let poll = |out: &mut MockArray| -> i32 {
            unsafe { native_ui_sync_step(env, cls, 3, core::ptr::null_mut(), 0, 0, (out as *mut MockArray).cast()) }
        };
        let mut big = MockArray { data: std::vec![0u8; 8192] };
        let mut tiny = MockArray { data: std::vec![0u8; 7] };
        assert_eq!(poll(&mut tiny), -1);
        assert_eq!(
            unsafe { native_ui_sync_step(env, cls, 3, core::ptr::null_mut(), 0, 0, core::ptr::null_mut()) },
            -1
        );
        const PREVIOUS: u32 = 0x003f_ffff;
        const CURRENT: u32 = 0x0040_0000;
        const NEXT: u32 = 0x0040_0001;
        let mut key = MockArray { data: std::vec![0u8; stream_keys::KEY_BYTES] };
        // Same JNI selector and jint interpretation as both VehicleState lanes.
        for lane in [0, 1] {
            for layout in [0x2000_0008, 0x4000_0010, 0x6000_0018, i32::MAX] {
                KEYS.publish_session(CURRENT, lane, &[3; 32], &[4; 32], layout).unwrap();
                let mut read = || {
                    // SAFETY: the mock JNIEnv and byte array are live on this thread.
                    unsafe { native_take_stream_key(env, cls, lane + 4, (&mut key as *mut MockArray).cast()) }
                };
                assert_eq!(read(), layout.wrapping_add(1));
                assert_eq!(read(), 0);
                assert_eq!(key.data[0], 3);
                assert_eq!(key.data[32], 4);
            }
        }
        let take_key = |key: &mut MockArray| unsafe {
            native_take_stream_key(env, cls, 3, (key as *mut MockArray).cast())
        };
        ddp::BOARD.publish(PREVIOUS, Some(0), Some(1));
        KEYS.publish_session(PREVIOUS, 3, &[5; 32], &[6; 32], 0).unwrap();
        mock.before_write.set(Some(|| {
            // A has consumed its key but has not returned its tag. B publishes across the old 22-bit limit.
            // While A is paused, B must be excluded from both the lane-3 take and REOPEN critical section.
            ddp::BOARD.publish(CURRENT, Some(0), Some(0));
            KEYS.publish_session(CURRENT, 3, &[7; 32], &[8; 32], 0).is_some()
                && UI_SYNC.try_with(|_| ()).is_none()
        }));
        assert_eq!(take_key(&mut key), 64);
        assert_eq!(key.data[0], 5);
        assert_eq!(take_key(&mut key), 64);
        assert_eq!(key.data[0], 7);
        assert_eq!(
            unsafe { native_stream_cipher_init(env, cls, 3, (&mut key as *mut MockArray).cast()) },
            0
        );
        assert_eq!(
            unsafe { native_ui_sync_step(env, cls, 0, core::ptr::null_mut(), 0, 0, core::ptr::null_mut()) },
            0
        );
        UI_SYNC.with(|u| assert_eq!(u.state.bound_generation(), CURRENT));
        ddp::BOARD.publish(PREVIOUS, Some(0), Some(1));
        let n = step(&envelope("Center_Display", 0, 0, 1, None), &mut big);
        assert_eq!(frames(&big.data, n).len(), 1);
        let n = step(&envelope("Center_Display", 1, 1, 2, None), &mut big);
        assert_eq!(frames(&big.data, n).len(), 1);
        let mut layout_cmd = [0u8; 1024];
        let active = [("zoneA", BplistEncode::Str("maps"))];
        let data = [
            ("layoutID", BplistEncode::Str("C1")),
            ("paletteID", BplistEncode::Str("P1")),
            ("activeComponents", BplistEncode::Dict(&active)),
        ];
        let ln = bplist::encode(
            &BplistEncode::Dict(&[("type", BplistEncode::Int(3)), ("data", BplistEncode::Dict(&data))]),
            &mut layout_cmd,
        )
        .unwrap();
        let n = step(&envelope("Center_Display", 2, 1, 3, Some(&layout_cmd[..ln])), &mut big);
        let got = frames(&big.data, n);
        assert_eq!(got.len(), 2, "ACK + first RequestLayout");
        let (uuid, cmd) = command_of(&got[1]);
        assert_eq!(uuid, "Center_Display");
        assert_eq!(d_danpung_cp::ui_sync::request_layout_appearance(&cmd), Some((0, 0)));
        // Night: the session resolver publishes dark; the next poll sends (1,1) on the center envelope.
        ddp::BOARD.publish(CURRENT, Some(0), Some(1));
        let n = poll(&mut big);
        let got = frames(&big.data, n);
        assert_eq!(got.len(), 1);
        assert_eq!(d_danpung_cp::ui_sync::request_layout_appearance(&command_of(&got[0]).1), Some((1, 1)));
        assert_eq!(poll(&mut big), 8, "pending; the retry timer has not expired");
        // S2 -> S0 cancels; returning to S2 sends again.
        ddp::BOARD.publish(CURRENT, Some(0), None);
        assert_eq!(poll(&mut big), 8);
        ddp::BOARD.publish(CURRENT, Some(0), Some(1));
        let n = poll(&mut big);
        assert_eq!(frames(&big.data, n).len(), 1);
        // The output scratch is wiped before the lock is released.
        UI_SYNC.with(|u| assert!(u.out_buf.iter().all(|&b| b == 0)));

        // A newer CarPlay session publishes while this connection is still bound to CURRENT. Its target cannot
        // use the old center SSN, layout or envelope, and CURRENT cannot republish over it.
        ddp::BOARD.publish(NEXT, Some(0), Some(0));
        for _ in 0..40 {
            assert_eq!(poll(&mut big), 8);
        }
        ddp::BOARD.publish(CURRENT, Some(0), Some(1));
        assert_eq!(ddp::BOARD.snapshot().generation, NEXT);
        assert_eq!(poll(&mut big), 8);
        UI_SYNC.with(|u| assert!(!u.state.center_pending()));
        // NEXT leaves S2 (generation kept), then its 7135 connection takes its key.
        ddp::BOARD.publish(NEXT, None, None);
        KEYS.publish_session(NEXT, 3, &[7; 32], &[8; 32], 0).unwrap();
        assert_eq!(take_key(&mut key), 64);

        // Reference and signal-only profiles both keep 7135 for the cluster alone.
        MAILBOX.init(policy_mailbox::PolicyMailbox::default);
        let mut dcp2 = [
            0x32, 0x50, 0x43, 0x44, 2, 2, 0x10, 1, 0, 0, 0, 0, 0x80, 0x07, 0x06, 0x80, 0, 0, 0, 0, 0, 255, 0, 0,
        ];
        for tag in [0x10, 0x50] {
            dcp2[6] = tag;
            assert!(mailbox().unwrap().publish(&dcp2).is_ok());
            assert_eq!(
                unsafe { native_ui_sync_step(env, cls, 0, core::ptr::null_mut(), 0, 0, core::ptr::null_mut()) },
                0
            );
            assert_eq!(step(&envelope("Center_Display", 0, 0, 1, None), &mut big), 8);
            assert_eq!(poll(&mut big), 8);
            let n = step(&envelope("Cluster_Display", 0, 0, 1, None), &mut big);
            assert_eq!(frames(&big.data, n).len(), 1, "the cluster still negotiates");
        }
        dcp2[6] = 0;
        assert!(mailbox().unwrap().publish(&dcp2).is_ok());

        // Unbind clears all cipher slots and resets UI_SYNC.
        native_unbind_carplay_core(env, cls);
        assert_eq!(
            unsafe {
                native_stream_seal(
                    env,
                    cls,
                    0,
                    (&mut plain as *mut MockArray).cast(),
                    0,
                    4,
                    (&mut small_sealed as *mut MockArray).cast(),
                    0,
                )
            },
            -1
        );
        for slot_id in [0, 1, 3] {
            cipher_slot(slot_id).unwrap().with(|s| {
                // Never read repr(Rust) padding as initialized data.
                let CipherSlotState {cipher,frame_buf,plain_buf} = s;
                let CipherSlot {reader,write_key,write_count} = cipher;
                assert!(reader.cleared_for_test());
                assert_eq!(*write_count, 0);
                assert!(write_key.iter().chain(frame_buf.iter()).chain(plain_buf.iter()).all(|&b| b == 0));
            });
        }
        UI_SYNC.with(|u| {
            let UiSyncSlot {state,pending_key_generation,in_buf,out_buf,opack_seen} = u;
            assert!(state.cleared_for_test());
            assert_eq!(*pending_key_generation, 0);
            assert!(in_buf.iter().chain(out_buf.iter()).all(|&b| b == 0));
            assert!(opack_seen.iter().all(|&word| word == 0));
        });
        assert_eq!(mock.frames.get(), 0);
        assert!(!mock.exception.get());
    }
}
