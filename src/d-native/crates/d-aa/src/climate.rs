// SPDX-License-Identifier: GPL-3.0-or-later
//! AA의 DCL1 연결. 공조 쓰기를 전송한 뒤 응답이 유실되어도 재송신하지 않는다.
use d_climate_wire::dcc4;
#[cfg(any(target_os = "linux", target_os = "android", test))]
use d_climate_wire::Dcl1;

type Words = [i32; dcc4::REPLY_WORDS];
// 기존 DCC4 WHY_OTHER(11) 다음 로컬 진단값. 음수 DCB1 상태와 구별한다.
const WHY_UNAVAILABLE: i32 = 12;
// READ의 expected 자리에만 쓰는 앱 내부 값이다. DCL1로 보내지 않으며, 이 값을 모르는
// 이전 libDAA는 WHY_REQUEST로 거절한다.
const WAIT_CHANGE: i32 = -2;
const STOP_WAIT: i32 = -3;

fn failure(why: i32) -> Words {
    let mut words = [0; dcc4::REPLY_WORDS];
    words[dcc4::word::STATUS] = 3;
    words[dcc4::word::WHY] = why;
    words
}

// The Java adapter supplies the raw setting and ignition stop flag. Both
// a write and a subscription have to be admitted before opening a socket.
// -1 belongs to the JNI error path. -2 is a malformed public request.
pub(super) fn admission(data: &[i32], op: i64, expected: i64) -> Option<i32> {
    let &[setting, stopped, listener] = data else {
        return None;
    };
    let op = i32::try_from(op).ok()?;
    let expected = i32::try_from(expected).ok()?;
    let valid = match listener {
        0 => request_op(op, expected).is_some(),
        1 => op == i32::from(dcc4::ops::READ) && expected == WAIT_CHANGE,
        _ => false,
    };
    Some(if !valid {
        -2
    } else {
        i32::from(setting == 1 && stopped != 1)
    })
}

// Never interpret an unknown status, truncated reply or stray refusal as
// a change. A request refusal disables notices, not ordinary polling.
pub(super) fn observation(words: &[i32], notice: bool) -> i32 {
    let Ok(row) = <&Words>::try_from(words) else {
        return if notice { -1 } else { 0 };
    };
    let status = row[dcc4::word::STATUS];
    if !notice {
        return i32::from((0..=2).contains(&status));
    }
    match (status, row[dcc4::word::WHY]) {
        (0..=2, _) => 1,
        (3, dcc4::WHY_TIMEOUT) => 0,
        (3, dcc4::WHY_REQUEST) => -2,
        _ => -1,
    }
}

fn request_op(op: i32, expected: i32) -> Option<u8> {
    let op = u8::try_from(op).ok()?;
    (op <= dcc4::ops::SET_STEER_HEAT
        && (op != dcc4::ops::AUTO_TOGGLE || matches!(expected, 0 | 1))
        && (op != dcc4::ops::READ || expected == -1))
        .then_some(op)
}

#[cfg(any(target_os = "linux", target_os = "android", test))]
fn reply(frame: Dcl1, id: u32) -> Option<Words> {
    match frame {
        Dcl1::Rep {
            req_id,
            why,
            mut words,
        } if req_id == id => {
            if why != dcc4::ANSWERED {
                words[dcc4::word::STATUS] = 3;
                words[dcc4::word::WHY] = why;
            }
            Some(words)
        }
        _ => None,
    }
}

/// 상태 0은 다시 읽을 때, WHY_TIMEOUT은 기한 안에 변화가 없었다는 뜻이다. 값은 싣지 않는다.
fn notice(expected: i32, timeout_ms: i32, build_hash: u64) -> Words {
    #[cfg(any(target_os = "linux", target_os = "android"))]
    if expected == STOP_WAIT {
        unix::stop_notices();
    } else if let Some(changed) = unix::wait_notice(timeout_ms, build_hash) {
        return if changed {
            [0; dcc4::REPLY_WORDS]
        } else {
            failure(dcc4::WHY_TIMEOUT)
        };
    }
    #[cfg(not(any(target_os = "linux", target_os = "android")))]
    let _ = (expected, timeout_ms, build_hash);
    failure(WHY_UNAVAILABLE)
}

pub(crate) fn exchange(op: i32, expected: i32, timeout_ms: i32, build_hash: u64) -> Words {
    if op == i32::from(dcc4::ops::READ) && matches!(expected, WAIT_CHANGE | STOP_WAIT) {
        return notice(expected, timeout_ms, build_hash);
    }
    let Some(op) = request_op(op, expected) else {
        return failure(dcc4::WHY_REQUEST);
    };
    #[cfg(any(target_os = "linux", target_os = "android"))]
    if let Some(words) = unix::exchange(op, expected, timeout_ms, build_hash) {
        return words;
    }
    #[cfg(not(any(target_os = "linux", target_os = "android")))]
    let _ = (op, timeout_ms, build_hash);
    failure(WHY_UNAVAILABLE)
}

#[cfg(any(target_os = "linux", target_os = "android"))]
pub(crate) mod unix {
    use super::{reply, Words};
    use core::sync::atomic::{AtomicI32, AtomicU32, Ordering};
    use d_climate_wire::{CallerRole, Dcl1, Protocol, HEADER_BYTES};
    use d_kitkat_rt::abi_generated::D_MICRO_ABI_VERSION;
    use d_projection_ipc::local::{connect_climate, fill, now_ms, Deadline, Fd};

    use d_climate_wire::{MAX_INITIAL_MS, MAX_REQUEST_MS};
    const CLOSED: i32 = -1;
    const BORROWED: i32 = -2;
    // DCL1 응답 중 가장 큰 HELLO_OK와 EVT의 크기다 (번호 + caps_mask + 26 words).
    const FRAME: usize = HEADER_BYTES + 12 + 4 * d_climate_wire::dcc4::REPLY_WORDS;
    static SOCKET: AtomicI32 = AtomicI32::new(CLOSED);
    // 알림 전용 연결. 요청 연결로 EVT가 오면 쓰기 응답 자리를 차지하므로 나눈다.
    static NOTICES: AtomicI32 = AtomicI32::new(CLOSED);
    static NEXT_ID: AtomicU32 = AtomicU32::new(1);

    // The observer owns no persistent descriptor and never queues a retry.
    #[cfg(target_os = "android")]
    pub(crate) fn observe_tbt(encode: impl FnOnce() -> [u8; d_common::TBT_SAMPLE_BYTES]) {
        use d_projection_ipc::local::present;
        if present(c"/data/nemesis/danpung-control/aaraw.on")
            && present(c"/data/nemesis/danpung-control/dev.mode")
        {
            Fd::observe(d_common::TBT_OBSERVER, encode);
        }
    }

    fn connect_server(until: Deadline) -> Option<Fd> {
        connect_climate(Protocol::Dcl1, until)
    }

    trait Climate {
        fn payload(&self, frame: &mut [u8; FRAME], until: Deadline) -> Option<Dcl1>;
        fn round_trip(&self, message: Dcl1, until: Deadline) -> Option<Dcl1>;
        fn changed(&self, idle: Deadline) -> Option<bool>;
        fn hello(&self, hash: u64, until: Deadline) -> Option<()>;
        fn request(&self, op: u8, expected: i32, until: Deadline) -> Option<Words>;
    }

    impl Climate for Fd {
        /// 이미 받은 헤더의 나머지를 읽는다.
        fn payload(&self, frame: &mut [u8; FRAME], until: Deadline) -> Option<Dcl1> {
            let (header, payload) = frame.split_at_mut_checked(HEADER_BYTES)?;
            let len = usize::from(Protocol::Dcl1.decode_header(header).ok()?.len);
            self.read_exact(payload.get_mut(..len)?, until)?;
            let message = Dcl1::decode(frame.get(..HEADER_BYTES.saturating_add(len))?).ok()?;
            until.remaining()?;
            Some(message)
        }
        fn round_trip(&self, message: Dcl1, until: Deadline) -> Option<Dcl1> {
            let mut frame = [0; FRAME];
            let n = message.encode(&mut frame).ok()?;
            self.write_all(frame.get(..n)?, until)?;
            self.read_exact(frame.get_mut(..HEADER_BYTES)?, until)?;
            self.payload(&mut frame, until)
        }
        /// 첫 바이트 전에 기한이 끝나면 연결은 그대로 쓸 수 있다. 잘린 프레임과 다른 메시지는 오류다.
        fn changed(&self, idle: Deadline) -> Option<bool> {
            let mut frame = [0; FRAME];
            if !fill(self.raw(), frame.get_mut(..HEADER_BYTES)?, idle).ok()? {
                return Some(false);
            }
            let message = self.payload(&mut frame, Deadline::after(MAX_INITIAL_MS)?)?;
            matches!(message, Dcl1::Evt { .. }).then_some(true)
        }
        fn hello(&self, hash: u64, until: Deadline) -> Option<()> {
            let hello = Dcl1::Hello {
                role: CallerRole::Aa,
                abi_ver: D_MICRO_ABI_VERSION,
                build_hash: hash,
            };
            matches!(self.round_trip(hello, until)?, Dcl1::HelloOk { .. }).then_some(())
        }
        fn request(&self, op: u8, expected: i32, until: Deadline) -> Option<Words> {
            let id = NEXT_ID.fetch_add(1, Ordering::Relaxed);
            let request = Dcl1::Req {
                req_id: id,
                dcc4_op: op,
                expected,
                deadline_ms: u16::try_from(until.remaining()?).ok()?,
            };
            reply(self.round_trip(request, until)?, id)
        }
    }

    // 영구 소켓의 단일 소유자. 동시 호출은 내부 큐에서 UI를 대기시키지 않는다.
    struct Lease(&'static AtomicI32);
    impl Drop for Lease {
        fn drop(&mut self) {
            self.0.store(CLOSED, Ordering::Release);
        }
    }
    impl Lease {
        fn keep(self, fd: Fd) {
            self.0.store(fd.into_raw(), Ordering::Release);
            core::mem::forget(self);
        }
    }
    fn exchange_with<F>(
        op: u8,
        expected: i32,
        timeout: i32,
        hash: u64,
        mut open_socket: F,
    ) -> Option<Words>
    where
        F: FnMut(Deadline) -> Option<Fd>,
    {
        let start = now_ms()?;
        let timeout = d_climate_wire::request_budget(timeout);
        let until = Deadline(start.saturating_add(i64::from(timeout)));
        let cached = SOCKET.swap(BORROWED, Ordering::Acquire);
        if cached == BORROWED {
            return None;
        }
        let lease = Lease(&SOCKET);
        let (fd, words) = if cached == CLOSED {
            let handshake = Deadline(until.0.min(start.saturating_add(i64::from(MAX_INITIAL_MS))));
            let fd = open_socket(handshake)?;
            fd.hello(hash, handshake)?;
            let words = fd.request(op, expected, until)?;
            (fd, words)
        } else {
            // SAFETY: the swap above transferred the sole cached descriptor to this lease.
            let cached_fd = unsafe { Fd::from_raw(cached) };
            if let Some(words) = cached_fd.request(op, expected, until) {
                (cached_fd, words)
            } else {
                drop(cached_fd);
                if op != d_climate_wire::dcc4::ops::READ || until.remaining().is_none() {
                    return None;
                }
                let handshake = Deadline(
                    until
                        .0
                        .min(now_ms()?.saturating_add(i64::from(MAX_INITIAL_MS))),
                );
                let fd = open_socket(handshake)?;
                fd.hello(hash, handshake)?;
                let words = fd.request(op, expected, until)?;
                (fd, words)
            }
        };
        lease.keep(fd);
        Some(words)
    }
    pub(super) fn exchange(op: u8, expected: i32, timeout: i32, hash: u64) -> Option<Words> {
        exchange_with(op, expected, timeout, hash, connect_server)
    }

    /// 연결한 직후에는 그 사이의 변화를 놓치지 않도록 바로 한 번 읽게 한다.
    fn wait_with<F>(timeout: i32, hash: u64, open_socket: F) -> Option<bool>
    where
        F: FnOnce(Deadline) -> Option<Fd>,
    {
        let cached = NOTICES.swap(BORROWED, Ordering::Acquire);
        if cached == BORROWED {
            return None;
        }
        let lease = Lease(&NOTICES);
        let (fd, changed) = if cached == CLOSED {
            let until = Deadline::after(MAX_INITIAL_MS)?;
            let fd = open_socket(until)?;
            fd.hello(hash, until)?;
            let mut frame = [0; FRAME];
            let n = Dcl1::Sub { mask: u32::MAX }.encode(&mut frame).ok()?;
            fd.write_all(frame.get(..n)?, until)?;
            (fd, true)
        } else {
            // SAFETY: the swap above transferred the sole cached descriptor to this lease.
            let fd = unsafe { Fd::from_raw(cached) };
            let changed = fd.changed(Deadline::after(timeout.clamp(1, MAX_REQUEST_MS))?)?;
            (fd, changed)
        };
        lease.keep(fd);
        Some(changed)
    }
    pub(super) fn wait_notice(timeout: i32, hash: u64) -> Option<bool> {
        wait_with(timeout, hash, connect_server)
    }
    /// 다른 스레드가 기다리는 중이면 그 연결은 건드리지 않는다.
    pub(super) fn stop_notices() {
        let cached = NOTICES.swap(BORROWED, Ordering::Acquire);
        if cached != BORROWED {
            let _lease = Lease(&NOTICES);
            // SAFETY: the swap above transferred the sole cached descriptor, or CLOSED.
            drop(unsafe { Fd::from_raw(cached) });
        }
    }

    #[cfg(all(test, target_os = "linux"))]
    mod tests {
        use super::*;
        use std::{
            io::{self, Read, Write},
            os::fd::IntoRawFd,
            os::unix::net::UnixStream,
            thread,
        };

        fn invalid() -> io::Error {
            io::ErrorKind::InvalidData.into()
        }

        fn deadline(ms: i64) -> io::Result<Deadline> {
            Ok(Deadline(now_ms().ok_or_else(invalid)?.saturating_add(ms)))
        }

        fn next_frame(sock: &mut UnixStream) -> io::Result<Dcl1> {
            let mut bytes = [0; 256];
            sock.read_exact(bytes.get_mut(..HEADER_BYTES).ok_or_else(invalid)?)?;
            let header = Protocol::Dcl1
                .decode_header(&bytes)
                .map_err(|_| invalid())?;
            let size = HEADER_BYTES
                .checked_add(usize::from(header.len))
                .ok_or_else(invalid)?;
            sock.read_exact(bytes.get_mut(HEADER_BYTES..size).ok_or_else(invalid)?)?;
            Dcl1::decode(bytes.get(..size).ok_or_else(invalid)?).map_err(|_| invalid())
        }

        fn send_frame(sock: &mut UnixStream, msg: Dcl1) -> io::Result<()> {
            let mut buf = [0; 256];
            let n = msg.encode(&mut buf).map_err(|_| invalid())?;
            // 수신자가 짧게 읽어도 같은 프레임으로 복원한다.
            for part in buf.get(..n).ok_or_else(invalid)?.chunks(7) {
                sock.write_all(part)?;
            }
            Ok(())
        }

        fn join(peer: thread::JoinHandle<io::Result<()>>) -> io::Result<()> {
            peer.join()
                .map_err(|_| io::Error::other("mock daemon failed"))?
        }

        #[test]
        fn actual_nonblocking_stream_hello_requests_and_eof() -> io::Result<()> {
            let (client, mut daemon) = UnixStream::pair()?;
            client.set_nonblocking(true)?;
            let fd = unsafe { Fd::from_raw(client.into_raw_fd()) };
            let peer = thread::spawn(move || -> io::Result<()> {
                assert_eq!(
                    next_frame(&mut daemon)?,
                    Dcl1::Hello {
                        role: CallerRole::Aa,
                        abi_ver: D_MICRO_ABI_VERSION,
                        build_hash: 73
                    }
                );
                send_frame(
                    &mut daemon,
                    Dcl1::HelloOk {
                        epoch: 20,
                        caps_mask: 1,
                        words: [0; 26],
                    },
                )?;
                for expected in 0..128 {
                    let req = next_frame(&mut daemon)?;
                    let Dcl1::Req {
                        req_id,
                        dcc4_op,
                        expected: value,
                        deadline_ms,
                    } = req
                    else {
                        return Err(invalid());
                    };
                    assert_eq!((dcc4_op, value), (22, expected));
                    assert!((1..=600).contains(&deadline_ms));
                    send_frame(
                        &mut daemon,
                        Dcl1::Rep {
                            req_id,
                            why: 0,
                            words: [expected; 26],
                        },
                    )?;
                }
                Ok(())
            });
            assert_eq!(fd.hello(73, deadline(350)?), Some(()));
            for expected in 0..128 {
                assert_eq!(
                    fd.request(22, expected, deadline(600)?),
                    Some([expected; 26])
                );
            }
            join(peer)?;
            // MSG_NOSIGNAL: 서버 종료 시 AA 프로세스에 SIGPIPE가 전달되면 안 된다.
            assert!(fd.request(22, 1, deadline(600)?).is_none());
            Ok(())
        }

        #[test]
        fn deadline_expires_on_partial_reply_without_resending() -> io::Result<()> {
            let (client, mut daemon) = UnixStream::pair()?;
            client.set_nonblocking(true)?;
            let fd = unsafe { Fd::from_raw(client.into_raw_fd()) };
            let peer = thread::spawn(move || -> io::Result<()> {
                assert!(matches!(
                    next_frame(&mut daemon)?,
                    Dcl1::Req { dcc4_op: 22, .. }
                ));
                daemon.write_all(b"DCL1")?;
                let mut b = [0];
                assert_eq!(daemon.read(&mut b)?, 0);
                Ok(())
            });
            let until = deadline(60)?;
            assert!(fd.request(22, 3, until).is_none());
            assert!(now_ms().ok_or_else(invalid)? >= until.0);
            drop(fd);
            join(peer)?;
            Ok(())
        }

        fn event(seq: u32) -> Dcl1 {
            Dcl1::Evt {
                seq,
                caps_mask: 1,
                words: [seq as i32; 26],
            }
        }

        fn subscriber() -> io::Result<(Fd, UnixStream)> {
            let (client, daemon) = UnixStream::pair()?;
            client.set_nonblocking(true)?;
            Ok((unsafe { Fd::from_raw(client.into_raw_fd()) }, daemon))
        }

        fn subscribed(daemon: &mut UnixStream) -> io::Result<()> {
            assert!(matches!(
                next_frame(daemon)?,
                Dcl1::Hello {
                    role: CallerRole::Aa,
                    build_hash: 73,
                    ..
                }
            ));
            send_frame(
                daemon,
                Dcl1::HelloOk {
                    epoch: 1,
                    caps_mask: 1,
                    words: [0; 26],
                },
            )?;
            assert!(matches!(next_frame(daemon)?, Dcl1::Sub { mask } if mask != 0));
            Ok(())
        }

        /// 시험은 동시에 돌므로 NOTICES를 쓰거나 닫는 확인은 모두 여기에 둔다.
        /// 이미 온 프레임만 쓰므로 경과 시간에 기대지 않는다.
        #[test]
        fn notices_use_their_own_connection_and_survive_an_idle_wait() -> io::Result<()> {
            let (fd, mut daemon) = subscriber()?;
            let peer = thread::spawn(move || subscribed(&mut daemon).map(|()| daemon));
            assert_eq!(
                wait_with(600, 73, |_| Some(fd)),
                Some(true),
                "read once after connecting"
            );
            let mut daemon = peer.join().map_err(|_| invalid())??;
            let again = |timeout| wait_with(timeout, 73, |_| None); // Some only on the kept connection
            assert_eq!(again(1), Some(false));
            for seq in 1..4 {
                send_frame(&mut daemon, event(seq))?;
            }
            for _ in 1..4 {
                assert_eq!(again(600), Some(true));
            }
            assert_eq!(again(1), Some(false), "each notice is taken once");
            // 다른 스레드가 기다리는 중에는 두 번째 호출도, 닫기도 끼어들지 않는다.
            let raw = NOTICES.swap(BORROWED, Ordering::AcqRel);
            assert_eq!(again(600), None);
            stop_notices();
            assert_eq!(NOTICES.swap(raw, Ordering::AcqRel), BORROWED);

            // 알림이 아닌 메시지와 잘린 프레임은 연결을 버린다. 다음 호출이 새로 연결한다.
            send_frame(&mut daemon, Dcl1::Pong { nonce: 1 })?;
            assert_eq!(again(600), None);
            assert_eq!(NOTICES.load(Ordering::Acquire), CLOSED);
            assert_eq!(daemon.read(&mut [0])?, 0);
            assert_eq!(wait_with(600, 73, |_| None), None, "no daemon");
            let (fd, mut daemon) = subscriber()?;
            let peer = thread::spawn(move || subscribed(&mut daemon).map(|()| daemon));
            assert_eq!(wait_with(600, 73, |_| Some(fd)), Some(true));
            let mut daemon = peer.join().map_err(|_| invalid())??;
            daemon.write_all(b"DCL1")?;
            daemon.shutdown(std::net::Shutdown::Write)?;
            let mut dialed = false;
            assert_eq!(
                wait_with(600, 73, |_| {
                    dialed = true;
                    None
                }),
                None
            );
            assert!(
                !dialed,
                "a broken connection is not replaced within the same call"
            );
            assert_eq!(NOTICES.load(Ordering::Acquire), CLOSED);

            let (fd, mut daemon) = subscriber()?;
            let peer = thread::spawn(move || subscribed(&mut daemon).map(|()| daemon));
            assert_eq!(wait_with(600, 73, |_| Some(fd)), Some(true));
            let mut daemon = peer.join().map_err(|_| invalid())??;
            assert_eq!(
                super::super::exchange(0, super::super::STOP_WAIT, 350, 1),
                super::super::failure(super::super::WHY_UNAVAILABLE)
            );
            assert_eq!(
                (daemon.read(&mut [0])?, NOTICES.load(Ordering::Acquire)),
                (0, CLOSED)
            );
            Ok(())
        }

        static SOCKET_TEST_LOCK: std::sync::Mutex<()> = std::sync::Mutex::new(());

        fn clear_cached_socket() {
            let prev = SOCKET.swap(CLOSED, Ordering::AcqRel);
            if prev >= 0 {
                drop(unsafe { Fd::from_raw(prev) });
            }
        }

        #[test]
        fn stale_cached_fd_reconnects_once_for_read_and_caches_new_fd() -> io::Result<()> {
            let _guard = SOCKET_TEST_LOCK.lock().map_err(|_| invalid())?;
            clear_cached_socket();

            // 이전 데몬이 종료되어 EOF 상태인 스테일 캐시 소켓을 SOCKET에 주입한다.
            let (stale_client, stale_daemon) = UnixStream::pair()?;
            stale_client.set_nonblocking(true)?;
            drop(stale_daemon);
            SOCKET.store(stale_client.into_raw_fd(), Ordering::Release);

            let (new_client, mut new_daemon) = UnixStream::pair()?;
            new_client.set_nonblocking(true)?;
            let new_raw = new_client.into_raw_fd();
            let mut pending_fd = Some(unsafe { Fd::from_raw(new_raw) });
            let mut connects = 0usize;

            let expected_words = core::array::from_fn(|i| 100_i32.saturating_add(i as i32));
            let peer = thread::spawn(move || -> io::Result<()> {
                assert_eq!(
                    next_frame(&mut new_daemon)?,
                    Dcl1::Hello {
                        role: CallerRole::Aa,
                        abi_ver: D_MICRO_ABI_VERSION,
                        build_hash: 99,
                    }
                );
                send_frame(
                    &mut new_daemon,
                    Dcl1::HelloOk {
                        epoch: 2,
                        caps_mask: 7,
                        words: [0; 26],
                    },
                )?;
                for _ in 0..2 {
                    let Dcl1::Req {
                        req_id,
                        dcc4_op,
                        expected,
                        ..
                    } = next_frame(&mut new_daemon)?
                    else {
                        return Err(invalid());
                    };
                    assert_eq!((dcc4_op, expected), (d_climate_wire::dcc4::ops::READ, -1));
                    send_frame(
                        &mut new_daemon,
                        Dcl1::Rep {
                            req_id,
                            why: d_climate_wire::dcc4::ANSWERED,
                            words: expected_words,
                        },
                    )?;
                }
                Ok(())
            });

            let first = exchange_with(d_climate_wire::dcc4::ops::READ, -1, 600, 99, |_| {
                connects = connects.saturating_add(1);
                pending_fd.take()
            });
            assert_eq!(first, Some(expected_words));
            assert_eq!(connects, 1);
            assert_eq!(SOCKET.load(Ordering::Acquire), new_raw);

            // 두 번째 READ는 재연결 없이 새로 캐시된 FD를 그대로 재사용한다.
            let second = exchange_with(d_climate_wire::dcc4::ops::READ, -1, 600, 99, |_| {
                connects = connects.saturating_add(1);
                None
            });
            assert_eq!(second, Some(expected_words));
            assert_eq!(connects, 1);

            clear_cached_socket();
            join(peer)?;
            Ok(())
        }

        #[test]
        fn stale_cached_fd_never_reconnects_or_resends_write_command() -> io::Result<()> {
            let _guard = SOCKET_TEST_LOCK.lock().map_err(|_| invalid())?;
            clear_cached_socket();

            let (stale_client, stale_daemon) = UnixStream::pair()?;
            stale_client.set_nonblocking(true)?;
            drop(stale_daemon);
            SOCKET.store(stale_client.into_raw_fd(), Ordering::Release);

            let (unused_client, unused_daemon) = UnixStream::pair()?;
            unused_client.set_nonblocking(true)?;
            unused_daemon.set_nonblocking(true)?;
            let mut connects = 0usize;

            let result = exchange_with(22, 1, 600, 99, |_| {
                connects = connects.saturating_add(1);
                Some(unsafe { Fd::from_raw(unused_client.try_clone().ok()?.into_raw_fd()) })
            });
            assert_eq!(result, None);
            assert_eq!(
                super::super::failure(super::super::WHY_UNAVAILABLE)[1],
                super::super::WHY_UNAVAILABLE
            );
            assert_eq!(connects, 0);
            assert_eq!(SOCKET.load(Ordering::Acquire), CLOSED);

            // 새 데몬에는 어떠한 프레임도 도달하지 않아야 한다.
            let mut peek = [0u8; 1];
            let err = (&unused_daemon).read(&mut peek).err().ok_or_else(invalid)?;
            assert_eq!(err.kind(), io::ErrorKind::WouldBlock);
            clear_cached_socket();
            Ok(())
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn listener_and_public_requests_keep_distinct_access() {
        for op in -1..=33 {
            for value in [-3, -2, -1, 0, 1, 2] {
                let allow = request_op(op, value).is_some();
                assert_eq!(
                    admission(&[1, 0, 0], op.into(), value.into()),
                    Some(if allow { 1 } else { -2 })
                );
                for flags in [[1, 1, 0], [0, 0, 0]] {
                    assert_ne!(admission(&flags, op.into(), value.into()), Some(1));
                }
                assert_eq!(
                    admission(&[1, 0, 1], op.into(), value.into()) == Some(1),
                    op == 0 && value == -2
                );
            }
        }
        let mut words = [0; dcc4::REPLY_WORDS];
        for status in [-1, 0, 1, 2, 3, 4, i32::MAX] {
            words[0] = status;
            let ok = (0..=2).contains(&status);
            assert_eq!(observation(&words, false), i32::from(ok));
            assert_eq!(observation(&words, true), if ok { 1 } else { -1 });
            assert_eq!(observation(&words[..25], true), -1);
            assert_eq!(observation(&words[..25], false), 0);
        }
        assert_eq!(observation(&failure(dcc4::WHY_TIMEOUT), true), 0);
        assert_eq!(observation(&failure(dcc4::WHY_REQUEST), true), -2);
    }

    #[test]
    fn request_bounds_and_unavailable_words() {
        assert_eq!(request_op(0, -1), Some(0));
        assert!(request_op(0, 0).is_none());
        assert_eq!(request_op(32, i32::MAX), Some(32));
        let auto = dcc4::ops::AUTO_TOGGLE;
        for state in [0, 1] {
            assert_eq!(request_op(i32::from(auto), state), Some(auto));
        }
        for state in [-1, 2, 256] {
            assert!(request_op(i32::from(auto), state).is_none());
        }
        for op in [-1, 33, 256] {
            assert_eq!(exchange(op, 0, 350, 1), failure(dcc4::WHY_REQUEST));
        }
        // 알림용 내부 값은 READ에서만 통한다. 쓰기의 비교값으로는 그대로 전달된다.
        assert!([WAIT_CHANGE, STOP_WAIT]
            .iter()
            .all(|v| request_op(0, *v).is_none()));
        assert_eq!(request_op(22, WAIT_CHANGE), Some(22));
        assert_eq!(exchange(0, -4, 350, 1), failure(dcc4::WHY_REQUEST));
        let words = failure(WHY_UNAVAILABLE);
        assert_eq!((words.len(), words[0], words[1]), (26, 3, 12));
        assert!(words[2..].iter().all(|v| *v == 0));
    }

    #[test]
    fn only_matching_reply_can_update_dcc4() {
        let words = core::array::from_fn(|n| (n as i32).saturating_sub(8));
        let ok = Dcl1::Rep {
            req_id: 11,
            why: dcc4::ANSWERED,
            words,
        };
        assert_eq!(reply(ok, 11), Some(words));
        assert!(reply(ok, 12).is_none());
        assert!(reply(Dcl1::Bye, 11).is_none());
        let locked = Dcl1::Rep {
            req_id: 11,
            why: dcc4::WHY_FOREGROUND,
            words,
        };
        let mut denied = words;
        denied[0] = 3;
        denied[1] = dcc4::WHY_FOREGROUND;
        assert_eq!(reply(locked, 11), Some(denied));
    }
}
