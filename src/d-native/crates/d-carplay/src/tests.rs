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
    use std::vec::Vec;

    struct MockArray {
        data: Vec<u8>,
    }

    #[repr(C)]
    struct MockEnvState {
        table_ptr: *const *const c_void,
        table: [*const c_void; 229],
        exception: bool,
        frames: i32,
    }

    unsafe extern "system" fn mock_clear(env: JniEnv) {
        let st = &mut *(env as *mut MockEnvState);
        st.exception = false;
    }

    unsafe extern "system" fn mock_push(env: JniEnv, cap: i32) -> i32 {
        let st = &mut *(env as *mut MockEnvState);
        if cap <= 0 {
            st.exception = true;
            return -1;
        }
        st.frames += 1;
        0
    }

    unsafe extern "system" fn mock_pop(env: JniEnv, res: *mut c_void) -> *mut c_void {
        let st = &mut *(env as *mut MockEnvState);
        st.frames -= 1;
        res
    }

    unsafe extern "system" fn mock_len(_: JniEnv, arr: *mut c_void) -> i32 {
        let a = &*(arr as *const MockArray);
        i32::try_from(a.data.len()).unwrap()
    }

    unsafe extern "system" fn mock_get(
        env: JniEnv,
        arr: *mut c_void,
        start: i32,
        len: i32,
        dst: *mut u8,
    ) {
        let st = &mut *(env as *mut MockEnvState);
        let a = &*(arr as *const MockArray);
        let s = usize::try_from(start).unwrap();
        let n = usize::try_from(len).unwrap();
        if s + n > a.data.len() {
            st.exception = true;
            return;
        }
        core::ptr::copy_nonoverlapping(a.data.as_ptr().add(s), dst, n);
    }

    unsafe extern "system" fn mock_set(
        env: JniEnv,
        arr: *mut c_void,
        start: i32,
        len: i32,
        src: *const u8,
    ) {
        let st = &mut *(env as *mut MockEnvState);
        let a = &mut *(arr as *mut MockArray);
        let s = usize::try_from(start).unwrap();
        let n = usize::try_from(len).unwrap();
        if s + n > a.data.len() {
            st.exception = true;
            return;
        }
        core::ptr::copy_nonoverlapping(src, a.data.as_mut_ptr().add(s), n);
    }

    unsafe extern "system" fn mock_check(env: JniEnv) -> u8 {
        let st = &*(env as *const MockEnvState);
        u8::from(st.exception)
    }

    impl MockEnvState {
        fn new() -> std::boxed::Box<Self> {
            let mut st = std::boxed::Box::new(Self {
                table: [core::ptr::null(); 229],
                table_ptr: core::ptr::null(),
                exception: false,
                frames: 0,
            });
            st.table[17] = mock_clear as *const c_void;
            st.table[19] = mock_push as *const c_void;
            st.table[20] = mock_pop as *const c_void;
            st.table[171] = mock_len as *const c_void;
            st.table[200] = mock_get as *const c_void;
            st.table[208] = mock_set as *const c_void;
            st.table[228] = mock_check as *const c_void;
            st.table_ptr = st.table.as_ptr();
            st
        }

        fn env(&mut self) -> JniEnv {
            core::ptr::addr_of_mut!(self.table_ptr)
        }
    }

    #[test]
    fn dpjni01_table_has_sixteen_rows_matching_contract() {
        assert_eq!(&TABLE.magic, b"DPJNI01\0");
        assert_eq!(TABLE.count, 16);
        assert_eq!(CP_ROWS, 13);
        assert_eq!(IAP2_ROWS, 3);
        let cp = carplay_methods();
        let expected_cp: [(&[u8], &[u8]); 13] = [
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
    fn jni_stream_cipher_multi_frame_and_ui_sync_roundtrip() {
        let mut mock = MockEnvState::new();
        let env = mock.env();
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
                let bytes = unsafe {
                    core::slice::from_raw_parts(
                        core::ptr::from_ref(s).cast::<u8>(),
                        core::mem::size_of_val(s),
                    )
                };
                assert!(bytes.iter().all(|&b| b == 0));
            });
        }
        UI_SYNC.with(|u| {
            let bytes = unsafe {
                core::slice::from_raw_parts(
                    core::ptr::from_ref(u).cast::<u8>(),
                    core::mem::size_of_val(u),
                )
            };
            assert!(bytes.iter().all(|&b| b == 0));
        });
        assert_eq!(mock.frames, 0);
    }
}
