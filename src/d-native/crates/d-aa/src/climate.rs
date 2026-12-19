// SPDX-License-Identifier: GPL-3.0-or-later
//! AA의 DCL1 연결. 공조 쓰기를 전송한 뒤 응답이 유실되어도 재송신하지 않는다.
use d_climate_wire::dcc4;
#[cfg(any(target_os = "linux", target_os = "android", test))]
use d_climate_wire::Dcl1;

type Words = [i32; dcc4::REPLY_WORDS];
// 기존 DCC4 WHY_OTHER(11) 다음 로컬 진단값. 음수 DCB1 상태와 구별한다.
const WHY_UNAVAILABLE: i32 = 12;

fn failure(why: i32) -> Words {
    let mut words = [0; dcc4::REPLY_WORDS];
    words[dcc4::word::STATUS] = 3;
    words[dcc4::word::WHY] = why;
    words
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

pub(crate) fn exchange(op: i32, expected: i32, timeout_ms: i32, build_hash: u64) -> Words {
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
    use d_projection_ipc::local::{connect_climate, now_ms, Deadline, Fd};

    const MAX_INITIAL_MS: i32 = 350;
    const MAX_REQUEST_MS: i32 = 600;
    const CLOSED: i32 = -1;
    const BORROWED: i32 = -2;
    static SOCKET: AtomicI32 = AtomicI32::new(CLOSED);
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
        fn round_trip(&self, message: Dcl1, until: Deadline) -> Option<Dcl1>;
        fn hello(&self, hash: u64, until: Deadline) -> Option<()>;
        fn request(&self, op: u8, expected: i32, until: Deadline) -> Option<Words>;
    }

    impl Climate for Fd {
        fn round_trip(&self, message: Dcl1, until: Deadline) -> Option<Dcl1> {
            // HELLO_OK는 DCL1 고정 응답 중 가장 크다 (epoch + caps_mask + 26 words).
            let mut frame = [0; HEADER_BYTES + 12 + 4 * d_climate_wire::dcc4::REPLY_WORDS];
            let n = message.encode(&mut frame).ok()?;
            self.write_all(frame.get(..n)?, until)?;
            let (header, payload) = frame.split_at_mut_checked(HEADER_BYTES)?;
            self.read_exact(header, until)?;
            let len = usize::from(Protocol::Dcl1.decode_header(header).ok()?.len);
            self.read_exact(payload.get_mut(..len)?, until)?;
            let message = Dcl1::decode(frame.get(..HEADER_BYTES.saturating_add(len))?).ok()?;
            until.remaining()?;
            Some(message)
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
    struct Lease;
    impl Drop for Lease {
        fn drop(&mut self) {
            SOCKET.store(CLOSED, Ordering::Release);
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
        let timeout = if timeout > 0 {
            timeout.min(MAX_REQUEST_MS)
        } else {
            MAX_REQUEST_MS
        };
        let until = Deadline(start.saturating_add(i64::from(timeout)));
        let cached = SOCKET.swap(BORROWED, Ordering::Acquire);
        if cached == BORROWED {
            return None;
        }
        let lease = Lease;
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
        let raw = fd.into_raw();
        core::mem::forget(lease);
        SOCKET.store(raw, Ordering::Release);
        Some(words)
    }
    pub(super) fn exchange(op: u8, expected: i32, timeout: i32, hash: u64) -> Option<Words> {
        exchange_with(op, expected, timeout, hash, connect_server)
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
