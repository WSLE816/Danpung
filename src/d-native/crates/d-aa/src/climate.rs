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
    (op <= dcc4::ops::SET_STEER_HEAT && (op != dcc4::ops::READ || expected == -1)).then_some(op)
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
mod unix {
    use super::{reply, Words};
    use core::{
        ffi::{c_int, c_long, c_void},
        mem::{size_of, ManuallyDrop},
        sync::atomic::{AtomicI32, AtomicU32, Ordering},
    };
    use d_climate_wire::{CallerRole, Dcl1, Protocol, HEADER_BYTES};
    use d_kitkat_rt::abi_generated::D_MICRO_ABI_VERSION;

    const AF_UNIX: i32 = 1;
    const SOCK_STREAM: i32 = 1;
    const NONBLOCK: i32 = 0o4000;
    const CLOEXEC: i32 = 0o2000000;
    const POLLIN: i16 = 1;
    const POLLOUT: i16 = 4;
    const EINTR: i32 = 4;
    const EAGAIN: i32 = 11;
    const EISCONN: i32 = 106;
    const ECONNREFUSED: i32 = 111;
    const EALREADY: i32 = 114;
    const EINPROGRESS: i32 = 115;
    const MSG_NOSIGNAL: i32 = 0x4000;
    const MAX_INITIAL_MS: i32 = 350;
    const MAX_REQUEST_MS: i32 = 600;
    const CLOSED: i32 = -1;
    const BORROWED: i32 = -2;
    static SOCKET: AtomicI32 = AtomicI32::new(CLOSED);
    static NEXT_ID: AtomicU32 = AtomicU32::new(1);

    #[repr(C)]
    struct Address {
        family: u16,
        path: [u8; 108],
    }
    #[repr(C)]
    struct PollFd {
        fd: i32,
        events: i16,
        revents: i16,
    }
    #[repr(C)]
    struct Timespec {
        sec: c_long,
        nsec: c_long,
    }
    #[repr(C)]
    #[derive(Default)]
    struct Credentials {
        pid: i32,
        uid: u32,
        gid: u32,
    }

    extern "C" {
        fn socket(domain: i32, ty: i32, protocol: i32) -> i32;
        fn connect(fd: i32, address: *const Address, len: u32) -> i32;
        fn getsockopt(fd: i32, level: i32, option: i32, val: *mut c_void, len: *mut u32) -> i32;
        fn send(fd: i32, buf: *const u8, len: usize, flags: i32) -> isize;
        fn recv(fd: i32, buf: *mut u8, len: usize, flags: i32) -> isize;
        fn poll(fds: *mut PollFd, count: usize, timeout: i32) -> i32;
        fn clock_gettime(id: i32, dest: *mut Timespec) -> i32;
        fn close(fd: i32) -> i32;
        fn access(path: *const u8, mode: i32) -> i32;
        fn open(path: *const u8, flags: i32, ...) -> i32;
        fn read(fd: i32, buf: *mut u8, count: usize) -> isize;
        #[cfg_attr(target_os = "android", link_name = "__errno")]
        #[cfg_attr(target_os = "linux", link_name = "__errno_location")]
        fn errno_ptr() -> *const c_int;
    }
    fn errno() -> i32 {
        unsafe { errno_ptr().read() }
    }

    struct Fd(i32);
    impl Drop for Fd {
        fn drop(&mut self) {
            unsafe { close(self.0) };
        }
    }

    // poll에 넘기는 모든 잔여시간은 같은 호출의 절대 CLOCK_MONOTONIC 마감에서 계산한다.
    fn now_ms() -> Option<i64> {
        let mut ts = Timespec { sec: 0, nsec: 0 };
        if unsafe { clock_gettime(1, &mut ts) } != 0 {
            return None;
        }
        Some(
            (ts.sec as i64)
                .saturating_mul(1000)
                .saturating_add((ts.nsec / 1_000_000) as i64),
        )
    }
    #[derive(Clone, Copy)]
    struct Deadline(i64);
    impl Deadline {
        fn remaining(self) -> Option<i32> {
            let left = self.0.saturating_sub(now_ms()?);
            i32::try_from(left).ok().filter(|n| *n > 0)
        }
        fn wait(self, fd: i32, events: i16) -> Option<()> {
            let mut p = PollFd {
                fd,
                events,
                revents: 0,
            };
            loop {
                let rc = unsafe { poll(&mut p, 1, self.remaining()?) };
                if rc > 0 {
                    return Some(());
                } // EOF/HUP/ERR는 이어지는 소켓 연산에서 확인한다.
                if rc == 0 || errno() != EINTR {
                    return None;
                }
            }
        }
    }

    fn sockopt<T: Default>(fd: i32, opt: i32) -> Option<T> {
        let mut out = T::default();
        let size = size_of::<T>() as u32;
        let mut len = size;
        let rc = unsafe { getsockopt(fd, 1, opt, (&mut out as *mut T).cast(), &mut len) };
        (rc == 0 && len == size).then_some(out)
    }
    fn trusted(c: &Credentials) -> bool {
        c.pid > 0 && c.uid == 0 && c.gid == 0
    }

    fn boot_id(out: &mut [u8; 64]) -> Option<&str> {
        let fd = unsafe {
            open(
                c"/proc/sys/kernel/random/boot_id".as_ptr().cast(),
                CLOEXEC | NONBLOCK,
            )
        };
        if fd < 0 {
            return None;
        }
        let fd = Fd(fd);
        let n = unsafe { read(fd.0, out.as_mut_ptr(), out.len()) };
        let bytes = out.get(..usize::try_from(n).ok()?)?;
        let text = core::str::from_utf8(bytes.strip_suffix(b"\n").unwrap_or(bytes)).ok()?;
        (text.len() == 36).then_some(text)
    }
    fn dial(id: Option<&str>, until: Deadline) -> Result<Fd, i32> {
        let mut addr = Address {
            family: AF_UNIX as u16,
            path: [0; 108],
        };
        let len = Protocol::Dcl1.address(id, &mut addr.path).map_err(|_| -1)?;
        let len = u32::try_from(core::mem::offset_of!(Address, path).saturating_add(len))
            .map_err(|_| -1)?;
        until.remaining().ok_or(-1)?;
        let raw = unsafe { socket(AF_UNIX, SOCK_STREAM | NONBLOCK | CLOEXEC, 0) };
        if raw < 0 {
            return Err(errno());
        }
        let fd = Fd(raw);
        loop {
            until.remaining().ok_or(-1)?;
            if unsafe { connect(raw, &addr, len) } == 0 {
                break;
            }
            match errno() {
                EISCONN => break,
                // 중단되거나 listen 큐가 찬 AF_UNIX 연결은 같은 마감 안에서 재시도한다.
                EINTR | EAGAIN => {
                    let wake = Deadline(until.0.min(now_ms().ok_or(-1)?.saturating_add(5)));
                    while let Some(delay) = wake.remaining() {
                        if unsafe { poll(core::ptr::null_mut(), 0, delay) } >= 0 {
                            break;
                        }
                        if errno() != EINTR {
                            return Err(-1);
                        }
                    }
                }
                EINPROGRESS | EALREADY => {
                    until.wait(raw, POLLOUT).ok_or(-1)?;
                    let error = sockopt::<i32>(raw, 4).ok_or(-1)?; // SO_ERROR
                    if error == 0 {
                        break;
                    }
                    return Err(error);
                }
                err => return Err(err),
            }
        }
        if !trusted(&sockopt::<Credentials>(raw, 17).ok_or(-1)?) {
            return Err(-1);
        } // SO_PEERCRED
        until.remaining().ok_or(-1)?;
        Ok(fd)
    }
    fn connect_server_with<F>(marker_exists: bool, until: Deadline, mut dial_fn: F) -> Option<Fd>
    where
        F: FnMut(Option<&str>, Deadline) -> Result<Fd, i32>,
    {
        let mut boot = [0; 64];
        if marker_exists {
            if let Some(id) = boot_id(&mut boot) {
                if let Ok(fd) = dial_fn(Some(id), until) {
                    return Some(fd);
                }
            }
            return dial_fn(None, until).ok();
        }
        match dial_fn(None, until) {
            Err(ECONNREFUSED) => dial_fn(Some(boot_id(&mut boot)?), until).ok(),
            result => result.ok(),
        }
    }
    fn connect_server(until: Deadline) -> Option<Fd> {
        let marker = b"/data/nemesis/danpung-control/d_climate.addr\0";
        connect_server_with(unsafe { access(marker.as_ptr(), 0) } == 0, until, dial)
    }

    impl Fd {
        fn read_exact(&self, mut dst: &mut [u8], until: Deadline) -> Option<()> {
            while !dst.is_empty() {
                until.remaining()?;
                let n = unsafe { recv(self.0, dst.as_mut_ptr(), dst.len(), 0) };
                if n > 0 {
                    dst = dst.get_mut(n as usize..)?;
                } else if n == 0 {
                    return None;
                } else {
                    match errno() {
                        EINTR => continue,
                        EAGAIN => until.wait(self.0, POLLIN)?,
                        _ => return None,
                    }
                }
            }
            Some(())
        }
        fn write_all(&self, mut src: &[u8], until: Deadline) -> Option<()> {
            while !src.is_empty() {
                until.remaining()?;
                let n = unsafe { send(self.0, src.as_ptr(), src.len(), MSG_NOSIGNAL) };
                if n > 0 {
                    src = src.get(n as usize..)?;
                } else if n == 0 {
                    return None;
                } else {
                    match errno() {
                        EINTR => continue,
                        EAGAIN => until.wait(self.0, POLLOUT)?,
                        _ => return None,
                    }
                }
            }
            Some(())
        }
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
            let cached_fd = Fd(cached);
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
        let raw = ManuallyDrop::new(fd).0;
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
            os::fd::{AsRawFd, IntoRawFd},
            os::linux::net::SocketAddrExt,
            os::unix::net::{SocketAddr, UnixListener, UnixStream},
            thread,
        };

        fn deadline(ms: i64) -> Deadline {
            Deadline(now_ms().unwrap().saturating_add(ms))
        }
        fn next_frame(sock: &mut UnixStream) -> io::Result<Dcl1> {
            let mut bytes = [0; 256];
            sock.read_exact(&mut bytes[..HEADER_BYTES])?;
            let header = Protocol::Dcl1.decode_header(&bytes).unwrap();
            let size = HEADER_BYTES + usize::from(header.len);
            sock.read_exact(&mut bytes[HEADER_BYTES..size])?;
            Ok(Dcl1::decode(&bytes[..size]).unwrap())
        }
        fn send_frame(sock: &mut UnixStream, msg: Dcl1) -> io::Result<()> {
            let mut buf = [0; 256];
            let n = msg.encode(&mut buf).unwrap();
            // 수신자가 짧게 읽어도 같은 프레임으로 복원한다.
            for part in buf[..n].chunks(7) {
                sock.write_all(part)?;
            }
            Ok(())
        }

        #[test]
        fn actual_nonblocking_stream_hello_requests_and_eof() {
            let (client, mut daemon) = UnixStream::pair().unwrap();
            client.set_nonblocking(true).unwrap();
            let fd = Fd(client.into_raw_fd());
            let peer = thread::spawn(move || {
                assert_eq!(
                    next_frame(&mut daemon).unwrap(),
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
                )
                .unwrap();
                for expected in 0..128 {
                    let req = next_frame(&mut daemon).unwrap();
                    let Dcl1::Req {
                        req_id,
                        dcc4_op,
                        expected: value,
                        deadline_ms,
                    } = req
                    else {
                        panic!()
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
                    )
                    .unwrap();
                }
            });
            fd.hello(73, deadline(350)).unwrap();
            for expected in 0..128 {
                assert_eq!(
                    fd.request(22, expected, deadline(600)),
                    Some([expected; 26])
                );
            }
            peer.join().unwrap();
            // MSG_NOSIGNAL: 서버 종료 시 AA 프로세스에 SIGPIPE가 전달되면 안 된다.
            assert!(fd.request(22, 1, deadline(600)).is_none());
        }

        #[test]
        fn deadline_expires_on_partial_reply_without_resending() {
            let (client, mut daemon) = UnixStream::pair().unwrap();
            client.set_nonblocking(true).unwrap();
            let fd = Fd(client.into_raw_fd());
            let peer = thread::spawn(move || {
                assert!(matches!(
                    next_frame(&mut daemon).unwrap(),
                    Dcl1::Req { dcc4_op: 22, .. }
                ));
                daemon.write_all(b"DCL1").unwrap();
                let mut b = [0];
                assert_eq!(daemon.read(&mut b).unwrap(), 0);
            });
            let until = deadline(60);
            assert!(fd.request(22, 3, until).is_none());
            assert!(now_ms().unwrap() >= until.0);
            drop(fd);
            peer.join().unwrap();
        }

        #[test]
        fn abstract_socket_uses_kernel_credentials_and_creation_flags() {
            let suffix = std::format!("test-{}", std::process::id());
            let mut path = [0; 108];
            let n = Protocol::Dcl1.address(Some(&suffix), &mut path).unwrap();
            let addr = SocketAddr::from_abstract_name(&path[1..n]).unwrap();
            let _listener = UnixListener::bind_addr(&addr).unwrap();
            extern "C" {
                fn geteuid() -> u32;
                fn getegid() -> u32;
                fn fcntl(fd: i32, cmd: i32, ...) -> i32;
            }
            let result = dial(Some(&suffix), deadline(350));
            if unsafe { geteuid() == 0 && getegid() == 0 } {
                let fd = result.unwrap();
                assert_ne!(unsafe { fcntl(fd.0, 3) } & NONBLOCK, 0);
                assert_ne!(unsafe { fcntl(fd.0, 1) } & 1, 0);
            } else {
                assert!(result.is_err());
            }
            for (uid, gid, allowed) in [(0, 0, true), (1000, 0, false), (0, 1000, false)] {
                assert_eq!(trusted(&Credentials { pid: 1, uid, gid }), allowed);
            }
        }

        #[test]
        fn full_listen_queue_retries_only_until_connect_deadline() {
            extern "C" {
                fn listen(fd: i32, backlog: i32) -> i32;
            }
            let suffix = std::format!("congested-{}", std::process::id());
            let mut path = [0; 108];
            let n = Protocol::Dcl1.address(Some(&suffix), &mut path).unwrap();
            let addr = SocketAddr::from_abstract_name(&path[1..n]).unwrap();
            let listener = UnixListener::bind_addr(&addr).unwrap();
            assert_eq!(unsafe { listen(listener.as_raw_fd(), 0) }, 0);
            let _queued = UnixStream::connect_addr(&addr).unwrap();
            let until = deadline(35);
            assert!(dial(Some(&suffix), until).is_err());
            assert!(now_ms().unwrap() >= until.0);
        }

        static SOCKET_TEST_LOCK: std::sync::Mutex<()> = std::sync::Mutex::new(());

        fn clear_cached_socket() {
            let prev = SOCKET.swap(CLOSED, Ordering::AcqRel);
            if prev >= 0 {
                drop(Fd(prev));
            }
        }

        #[test]
        fn stale_cached_fd_reconnects_once_for_read_and_caches_new_fd() {
            let _guard = SOCKET_TEST_LOCK.lock().unwrap();
            clear_cached_socket();

            // 이전 데몬이 종료되어 EOF 상태인 스테일 캐시 소켓을 SOCKET에 주입한다.
            let (stale_client, stale_daemon) = UnixStream::pair().unwrap();
            stale_client.set_nonblocking(true).unwrap();
            drop(stale_daemon);
            SOCKET.store(stale_client.into_raw_fd(), Ordering::Release);

            let (new_client, mut new_daemon) = UnixStream::pair().unwrap();
            new_client.set_nonblocking(true).unwrap();
            let new_raw = new_client.into_raw_fd();
            let mut pending_fd = Some(Fd(new_raw));
            let mut connects = 0usize;

            let expected_words = core::array::from_fn(|i| 100 + i as i32);
            let peer = thread::spawn(move || {
                assert_eq!(
                    next_frame(&mut new_daemon).unwrap(),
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
                )
                .unwrap();
                for _ in 0..2 {
                    let Dcl1::Req {
                        req_id,
                        dcc4_op,
                        expected,
                        ..
                    } = next_frame(&mut new_daemon).unwrap()
                    else {
                        panic!("expected Dcl1::Req");
                    };
                    assert_eq!((dcc4_op, expected), (d_climate_wire::dcc4::ops::READ, -1));
                    send_frame(
                        &mut new_daemon,
                        Dcl1::Rep {
                            req_id,
                            why: d_climate_wire::dcc4::ANSWERED,
                            words: expected_words,
                        },
                    )
                    .unwrap();
                }
            });

            let first = exchange_with(d_climate_wire::dcc4::ops::READ, -1, 600, 99, |_| {
                connects += 1;
                pending_fd.take()
            });
            assert_eq!(first, Some(expected_words));
            assert_eq!(connects, 1);
            assert_eq!(SOCKET.load(Ordering::Acquire), new_raw);

            // 두 번째 READ는 재연결 없이 새로 캐시된 FD를 그대로 재사용한다.
            let second = exchange_with(d_climate_wire::dcc4::ops::READ, -1, 600, 99, |_| {
                connects += 1;
                None
            });
            assert_eq!(second, Some(expected_words));
            assert_eq!(connects, 1);

            clear_cached_socket();
            peer.join().unwrap();
        }

        #[test]
        fn stale_cached_fd_never_reconnects_or_resends_write_command() {
            let _guard = SOCKET_TEST_LOCK.lock().unwrap();
            clear_cached_socket();

            let (stale_client, stale_daemon) = UnixStream::pair().unwrap();
            stale_client.set_nonblocking(true).unwrap();
            drop(stale_daemon);
            SOCKET.store(stale_client.into_raw_fd(), Ordering::Release);

            let (unused_client, unused_daemon) = UnixStream::pair().unwrap();
            unused_client.set_nonblocking(true).unwrap();
            unused_daemon.set_nonblocking(true).unwrap();
            let mut connects = 0usize;

            let result = exchange_with(22, 1, 600, 99, |_| {
                connects += 1;
                Some(Fd(unused_client.try_clone().unwrap().into_raw_fd()))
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
            let err = (&unused_daemon).read(&mut peek).unwrap_err();
            assert_eq!(err.kind(), io::ErrorKind::WouldBlock);
            clear_cached_socket();
        }

        #[test]
        fn marker_falls_back_to_primary_address_when_boot_id_dial_fails() {
            let mut attempts = std::vec::Vec::new();
            let (client, _daemon) = UnixStream::pair().unwrap();
            let raw = client.into_raw_fd();
            let mut primary_fd = Some(Fd(raw));

            let connected = connect_server_with(true, deadline(350), |id, _| {
                attempts.push(id.is_some());
                if id.is_some() {
                    Err(ECONNREFUSED)
                } else {
                    primary_fd.take().ok_or(ECONNREFUSED)
                }
            });
            let fd = connected.unwrap();
            assert_eq!(fd.0, raw);
            assert_eq!(attempts, std::vec![true, false]);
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
        for op in [-1, 33, 256] {
            assert_eq!(exchange(op, 0, 350, 1), failure(dcc4::WHY_REQUEST));
        }
        let words = failure(WHY_UNAVAILABLE);
        assert_eq!((words.len(), words[0], words[1]), (26, 3, 12));
        assert!(words[2..].iter().all(|v| *v == 0));
    }

    #[test]
    fn only_matching_reply_can_update_dcc4() {
        let words = core::array::from_fn(|n| n as i32 - 8);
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
        let denied = reply(locked, 11).unwrap();
        assert_eq!((denied[0], denied[1]), (3, dcc4::WHY_FOREGROUND));
        assert_eq!(&denied[2..], &words[2..]);
    }
}
