// SPDX-License-Identifier: GPL-3.0-or-later
//! 부분 수신한 화면 프레임의 헤더·본문이 한 번의 유예 마감을 공유한다.

use core::mem::MaybeUninit;

pub const DEFAULT_CAP_MS: u32 = 1500;
const MAX_CAP_MS: u32 = 10_000;
const HEADER_BYTES: u32 = 128;
const TIMEOUT: i32 = -6722;
const CANCEL: i32 = -6723;
const EOF: i32 = -6753;
const INVALID: i32 = -22;
const INTR: i32 = -4;
const AGAIN: i32 = -11;

/// V039 송신자 무활동 타이머의 남은 나노초를 내림하고 10초로 제한한다.
#[cfg(any(target_os = "android", test))]
#[inline(always)]
pub(crate) fn sender_budget_ms(last: u64, interval: u64, now: u64) -> u32 {
    if now < last || now.wrapping_sub(last) >= interval {
        return 0;
    }
    let left = interval.wrapping_sub(now.wrapping_sub(last));
    if left >= 10_000_000_000 {
        MAX_CAP_MS
    } else {
        ((left >> 6) as u32) / 15_625
    }
}

/// 헤더 처리 직전에 0으로 초기화하고 본문 처리까지 같은 레코드를 사용한다.
#[repr(C)]
#[derive(Default)]
pub struct FrameGrace {
    pub deadline_ms: u32,
    pub cap_ms: u32,
    pub header_done: u32,
    pub used: u32,
    pub expected: u32,
    pub got: u32,
}

trait FrameIo {
    fn now_ms(&self) -> Result<u32, i32>;
    fn ready(&mut self, timeout_ms: i32) -> Result<(), i32>;
    fn receive(&mut self, dst: &mut [MaybeUninit<u8>]) -> Result<usize, i32>;
}

impl FrameGrace {
    fn remaining(&self, io: &impl FrameIo) -> Result<i32, i32> {
        let left = self.deadline_ms.wrapping_sub(io.now_ms()?);
        if left == 0 || left > self.cap_ms {
            return Err(TIMEOUT);
        }
        Ok(left as i32)
    }

    #[allow(clippy::too_many_arguments)]
    fn read_part(
        &mut self,
        io: &mut impl FrameIo,
        phase: u32,
        dst: &mut [MaybeUninit<u8>],
        initial_got: u32,
        status: i32,
        sender_left_ms: u32,
        cap_ms: u32,
    ) -> Result<(), i32> {
        let prefix: u32 = match phase {
            1 if dst.len() == HEADER_BYTES as usize => 0,
            2 if self.header_done == 1 => HEADER_BYTES,
            _ => return Err(INVALID),
        };
        if !(1..=MAX_CAP_MS).contains(&cap_ms)
            || self.used > 1
            || (self.used == 1 && !(1..=MAX_CAP_MS).contains(&self.cap_ms))
        {
            return Err(INVALID);
        }
        let len = u32::try_from(dst.len()).map_err(|_| INVALID)?;
        let expected = prefix.checked_add(len).ok_or(INVALID)?;
        if expected > i32::MAX as u32 || initial_got > len {
            return Err(INVALID);
        }
        self.expected = expected;
        self.got = prefix.saturating_add(initial_got);
        if status == 0 {
            if initial_got != len {
                return Err(INVALID);
            }
        } else {
            // 헤더를 한 바이트도 받지 못했거나 EOF·취소·오류라면 원래 결과를 보존한다.
            if status != TIMEOUT || self.got == 0 || initial_got == len {
                return Err(status);
            }
            if self.used == 0 {
                let budget = sender_left_ms.min(cap_ms);
                if budget == 0 {
                    return Err(TIMEOUT);
                }
                self.deadline_ms = io.now_ms()?.wrapping_add(budget);
                self.cap_ms = budget;
                self.used = 1;
            }
            let mut rest = dst.get_mut(initial_got as usize..).ok_or(INVALID)?;
            while !rest.is_empty() {
                let left = self.remaining(io)?;
                match io.ready(left) {
                    Err(INTR | AGAIN) => continue,
                    result => result?,
                }
                self.remaining(io)?;
                match io.receive(rest) {
                    Ok(0) => return Err(EOF),
                    Ok(n) => {
                        rest = rest.get_mut(n..).ok_or(INVALID)?;
                        self.got = self.got.saturating_add(n as u32);
                    }
                    Err(INTR | AGAIN) => continue,
                    Err(e) => return Err(e),
                }
            }
        }
        if self.used != 0 {
            self.remaining(io)?;
        }
        if phase == 1 {
            self.header_done = 1;
        }
        Ok(())
    }
}

#[cfg(any(target_os = "android", target_os = "linux"))]
mod unix {
    use super::*;
    use core::ffi::{c_int, c_long};

    #[repr(C)]
    struct PollFd {
        fd: c_int,
        events: i16,
        revents: i16,
    }
    #[repr(C)]
    struct Timespec {
        sec: c_long,
        nsec: c_long,
    }
    extern "C" {
        fn poll(fds: *mut PollFd, count: usize, timeout_ms: c_int) -> c_int;
        fn recv(fd: c_int, out: *mut u8, len: usize, flags: c_int) -> isize;
        fn clock_gettime(clock: c_int, time: *mut Timespec) -> c_int;
        #[cfg_attr(target_os = "android", link_name = "__errno")]
        #[cfg_attr(target_os = "linux", link_name = "__errno_location")]
        fn errno_address() -> *mut c_int;
    }

    fn socket_error() -> i32 {
        // SAFETY: the platform libc provides a valid errno slot on this thread.
        match unsafe { *errno_address() } {
            4 => INTR,
            11 => AGAIN,
            e => e,
        }
    }

    struct Descriptors {
        data: i32,
        cancel: i32,
        command: i32,
    }

    impl FrameIo for Descriptors {
        fn now_ms(&self) -> Result<u32, i32> {
            let mut t = Timespec { sec: 0, nsec: 0 };
            // SAFETY: the native timespec is fully writable during clock_gettime.
            if unsafe { clock_gettime(1, &raw mut t) } != 0
                || t.sec < 0
                || !(0..1_000_000_000).contains(&t.nsec)
            {
                return Err(TIMEOUT);
            }
            Ok((t.sec as u32)
                .wrapping_mul(1000)
                .wrapping_add(t.nsec as u32 / 1_000_000))
        }

        fn ready(&mut self, timeout_ms: i32) -> Result<(), i32> {
            let mut fds = [self.data, self.cancel, self.command].map(|fd| PollFd {
                fd,
                events: 1,
                revents: 0,
            });
            // SAFETY: all three pollfd entries are writable and initialized.
            let result = unsafe { poll(fds.as_mut_ptr(), fds.len(), timeout_ms) };
            if result < 0 {
                return Err(socket_error());
            }
            if result == 0 {
                return Err(TIMEOUT);
            }
            let [data, cancel, command] = fds;
            // 취소·명령은 소비하지 않는다. 데이터와 동시에 깨어나더라도 소유자에게 돌려준다.
            if cancel.revents != 0 || command.revents != 0 {
                return Err(CANCEL);
            }
            if data.revents & 32 != 0 {
                return Err(9);
            } // POLLNVAL → EBADF
            if data.revents & 8 != 0 {
                return Err(5);
            } // POLLERR → EIO
            if data.revents & 1 != 0 {
                return Ok(());
            } // FIN 앞에 남은 바이트
            if data.revents & 16 != 0 {
                return Err(EOF);
            }
            Err(AGAIN)
        }

        fn receive(&mut self, dst: &mut [MaybeUninit<u8>]) -> Result<usize, i32> {
            // SAFETY: recv can initialize at most dst.len() bytes. Only the reported
            // prefix is used, and the callback owner holds the descriptor until return.
            let n = unsafe { recv(self.data, dst.as_mut_ptr().cast(), dst.len(), 0x40) };
            if n < 0 {
                Err(socket_error())
            } else {
                Ok(n as usize)
            }
        }
    }

    impl FrameGrace {
        /// 호출자는 세 FD의 생존과 데이터 소켓의 단독 읽기 소유권을 유지한다.
        #[allow(clippy::too_many_arguments)]
        pub fn read_fds(
            &mut self,
            data: i32,
            cancel: i32,
            command: i32,
            phase: u32,
            dst: &mut [MaybeUninit<u8>],
            got: u32,
            status: i32,
            sender_left_ms: u32,
            cap_ms: u32,
        ) -> i32 {
            if data < 0
                || cancel < 0
                || command < 0
                || data == cancel
                || data == command
                || cancel == command
            {
                return CANCEL;
            }
            let mut io = Descriptors {
                data,
                cancel,
                command,
            };
            match self.read_part(&mut io, phase, dst, got, status, sender_left_ms, cap_ms) {
                Ok(()) => 0,
                Err(e) => e,
            }
        }
    }
}

/// # Safety
/// 호출 동안 frame은 초기화된 레코드이고 dst의 len바이트는 쓰기 가능해야 한다.
/// 두 구간은 겹치지 않고 이 호출에서 독점한다. len이 0이면 dst는 NULL이어도 된다.
#[cfg(all(target_os = "linux", feature = "host-ffi"))]
#[no_mangle]
pub unsafe extern "C" fn dcp_read_frame_part(
    frame: *mut FrameGrace,
    data_fd: i32,
    cancel_fd: i32,
    command_fd: i32,
    phase: u32,
    dst: *mut u8,
    len: usize,
    got: u32,
    initial_status: i32,
    sender_left_ms: u32,
    cap_ms: u32,
) -> i32 {
    if frame.is_null() || !frame.is_aligned() || len > i32::MAX as usize {
        return INVALID;
    }
    let Some(frame_end) = frame.addr().checked_add(core::mem::size_of::<FrameGrace>()) else {
        return INVALID;
    };
    let bytes = if len == 0 {
        &mut []
    } else {
        let Some(dst_end) = dst.addr().checked_add(len) else {
            return INVALID;
        };
        if dst.is_null() || (dst.addr() < frame_end && frame.addr() < dst_end) {
            return INVALID;
        }
        // SAFETY: the host lends len writable bytes disjoint from the checked frame.
        // The destination need not be initialized.
        unsafe { core::slice::from_raw_parts_mut(dst.cast::<MaybeUninit<u8>>(), len) }
    };
    // SAFETY: the host lends this aligned, initialized record exclusively.
    unsafe { &mut *frame }.read_fds(
        data_fd,
        cancel_fd,
        command_fd,
        phase,
        bytes,
        got,
        initial_status,
        sender_left_ms,
        cap_ms,
    )
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::VecDeque;

    #[test]
    fn sender_budget_rounds_down_without_overflow() {
        for ms in [0_u32, 5, 599, 600, 700, 1200, 1500, 9999, 10_000, 30_000] {
            let start = 11;
            let elapsed = 7;
            let remainder = u64::from(ms) * 1_000_000 + 999_999;
            assert_eq!(sender_budget_ms(start, remainder + elapsed, start + elapsed), ms.min(MAX_CAP_MS));
        }
        assert_eq!(sender_budget_ms(1, 1_000_000, 1), 1);
        assert_eq!(sender_budget_ms(0, u64::MAX, 0), MAX_CAP_MS);
        assert_eq!(sender_budget_ms(10, 0, 10), 0);
        assert_eq!(sender_budget_ms(10, 2, 12), 0);
        assert_eq!(sender_budget_ms(10, u64::MAX, 9), 0);
    }

    // 대기 시간, poll 반환값, recv 반환값
    type ClockEvent = (u32, Result<(), i32>, Result<usize, i32>);
    struct Clock {
        now: u32,
        events: VecDeque<ClockEvent>,
        next_read: Result<usize, i32>,
        reads: u32,
    }

    impl Clock {
        fn new(now: u32) -> Self {
            Self {
                now,
                events: VecDeque::new(),
                next_read: Err(INVALID),
                reads: 0,
            }
        }
        fn header(&mut self) -> FrameGrace {
            let mut frame = FrameGrace::default();
            assert_eq!(
                frame.read_part(
                    self,
                    1,
                    &mut [MaybeUninit::new(0); 128],
                    128,
                    0,
                    0,
                    DEFAULT_CAP_MS
                ),
                Ok(())
            );
            frame
        }
    }

    impl FrameIo for Clock {
        fn now_ms(&self) -> Result<u32, i32> {
            Ok(self.now)
        }
        fn ready(&mut self, timeout_ms: i32) -> Result<(), i32> {
            let (delay, signal, result) = self.events.pop_front().ok_or(INVALID)?;
            let elapsed = delay.min(timeout_ms as u32);
            self.now = self.now.wrapping_add(elapsed);
            if elapsed >= timeout_ms as u32 {
                return Err(TIMEOUT);
            }
            self.next_read = result;
            signal
        }
        fn receive(&mut self, dst: &mut [MaybeUninit<u8>]) -> Result<usize, i32> {
            self.reads = self.reads.saturating_add(1);
            let count = self.next_read?;
            for v in dst.get_mut(..count).ok_or(INVALID)? {
                v.write(0xA5);
            }
            Ok(count)
        }
    }

    #[test]
    fn caps_and_sender_deadline() {
        for cap in [600, 1200, DEFAULT_CAP_MS, 10_000] {
            for gap in [450u32, 804, 874, 3000, 11_000] {
                let mut io = Clock::new(200); // 순정 200 ms 뒤 이어읽기
                let mut frame = io.header();
                io.events
                    .push_back((gap.saturating_sub(200), Ok(()), Ok(8)));
                let status = frame.read_part(
                    &mut io,
                    2,
                    &mut [MaybeUninit::new(0); 16],
                    8,
                    TIMEOUT,
                    45_000,
                    cap,
                );
                let stop = 200u32.saturating_add(cap);
                assert_eq!(status, if gap < stop { Ok(()) } else { Err(TIMEOUT) });
                assert_eq!(io.now, gap.min(stop));
                assert_eq!(frame.got, if gap < stop { 144 } else { 136 });
            }
            let mut io = Clock::new(u32::MAX - 2);
            let mut frame = io.header();
            io.events.extend([(1, Ok(()), Ok(1)), (40, Ok(()), Ok(15))]);
            assert_eq!(
                frame.read_part(
                    &mut io,
                    2,
                    &mut [MaybeUninit::uninit(); 16],
                    0,
                    TIMEOUT,
                    5,
                    cap
                ),
                Err(TIMEOUT)
            );
            assert_eq!((io.now, frame.got), (2, 129));
        }
    }

    #[test]
    fn partial_header_and_body_share_one_deadline() {
        let mut io = Clock::new(1000);
        let mut frame = FrameGrace::default();
        io.events.extend([
            (2, Err(INTR), Ok(0)),
            (3, Ok(()), Err(AGAIN)),
            (95, Ok(()), Ok(8)),
            (49, Ok(()), Ok(2)),
            (1, Ok(()), Ok(1)),
        ]);
        let mut header = [MaybeUninit::new(0x11); 128];
        let mut body = [MaybeUninit::new(0x11); 3];
        assert_eq!(
            frame.read_part(&mut io, 1, &mut header, 120, TIMEOUT, 150, DEFAULT_CAP_MS),
            Ok(())
        );
        assert_eq!(
            frame.read_part(&mut io, 2, &mut body, 0, TIMEOUT, 45_000, 10_000),
            Err(TIMEOUT)
        );
        assert_eq!((io.now, frame.got, frame.expected), (1150, 130, 131));
        // 두 배열의 모든 바이트는 이미 0x11로 초기화했다.
        let head = header.map(|v| unsafe { v.assume_init() });
        let tail = body.map(|v| unsafe { v.assume_init() });
        assert!(head.iter().take(120).all(|v| *v == 0x11));
        assert!(head.iter().skip(120).all(|v| *v == 0xA5));
        assert_eq!(tail, [0xA5, 0xA5, 0x11]);
    }

    #[test]
    fn no_progress_or_terminal_error_keeps_original_result() {
        let mut io = Clock::new(0);
        let mut frame = FrameGrace::default();
        let mut header = [MaybeUninit::uninit(); 128];
        for (count, error) in [(0, TIMEOUT), (47, EOF), (47, CANCEL), (68, 104)] {
            assert_eq!(
                frame.read_part(&mut io, 1, &mut header, count, error, 1500, 1500),
                Err(error)
            );
            assert_eq!(frame.used, 0);
        }
        assert_eq!(
            frame.read_part(&mut io, 1, &mut header, 1, 0, 1500, 1500),
            Err(INVALID)
        );
        assert_eq!(
            frame.read_part(&mut io, 2, &mut [], 0, 0, 1500, 1500),
            Err(INVALID)
        );
        assert_eq!(
            frame.read_part(&mut io, 1, &mut header, 1, TIMEOUT, 0, 1500),
            Err(TIMEOUT)
        );
        assert_eq!(frame.used, 0);
        assert_eq!(
            frame.read_part(&mut io, 1, &mut header, 128, 0, 0, 1500),
            Ok(())
        );
        assert_eq!(frame.read_part(&mut io, 2, &mut [], 0, 0, 0, 1500), Ok(()));
    }

    #[test]
    fn cancel_wakes_at_signal_for_all_caps() {
        for cap in [600, 1200, DEFAULT_CAP_MS, 10_000] {
            let mut io = Clock::new(0);
            let mut frame = io.header();
            io.events.push_back((4, Err(CANCEL), Ok(1)));
            assert_eq!(
                frame.read_part(
                    &mut io,
                    2,
                    &mut [MaybeUninit::uninit(); 1],
                    0,
                    TIMEOUT,
                    45_000,
                    cap
                ),
                Err(CANCEL)
            );
            assert_eq!((io.now, io.reads), (4, 0));
        }
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn poll_prioritizes_cancel_and_command_and_preserves_bytes() -> std::io::Result<()> {
        use std::{
            io::{Read, Write},
            os::{fd::AsRawFd, unix::net::UnixStream},
        };
        for signal_cancel in [true, false] {
            let (mut data, mut producer) = UnixStream::pair()?;
            let (mut cancel, mut cancel_tx) = UnixStream::pair()?;
            let (mut command, mut command_tx) = UnixStream::pair()?;
            producer.write_all(b"d")?;
            if signal_cancel {
                cancel_tx.write_all(b"x")?;
            } else {
                command_tx.write_all(b"x")?;
            }
            let mut frame = Clock::new(0).header();
            let rc = frame.read_fds(
                data.as_raw_fd(),
                cancel.as_raw_fd(),
                command.as_raw_fd(),
                2,
                &mut [MaybeUninit::uninit()],
                0,
                TIMEOUT,
                45_000,
                DEFAULT_CAP_MS,
            );
            assert_eq!(rc, CANCEL);
            let mut byte = [0; 1];
            (if signal_cancel {
                &mut cancel
            } else {
                &mut command
            })
            .read_exact(&mut byte)?;
            assert_eq!(&byte, b"x");
            data.read_exact(&mut byte)?;
            assert_eq!(&byte, b"d");
        }
        Ok(())
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn signal_wakes_a_waiting_reader() -> std::io::Result<()> {
        use std::{
            io::Write,
            os::{fd::AsRawFd, unix::net::UnixStream},
            thread,
            time::{Duration, Instant},
        };
        for signal_cancel in [true, false] {
            let (data, _producer) = UnixStream::pair()?;
            let (cancel, mut cancel_tx) = UnixStream::pair()?;
            let (command, mut command_tx) = UnixStream::pair()?;
            let mut frame = Clock::new(0).header();
            thread::scope(|scope| -> std::io::Result<()> {
                let worker = scope.spawn(|| -> std::io::Result<_> {
                    thread::sleep(Duration::from_millis(12));
                    let posted = Instant::now();
                    (if signal_cancel {
                        &mut cancel_tx
                    } else {
                        &mut command_tx
                    })
                    .write_all(b"x")?;
                    Ok(posted)
                });
                let rc = frame.read_fds(
                    data.as_raw_fd(),
                    cancel.as_raw_fd(),
                    command.as_raw_fd(),
                    2,
                    &mut [MaybeUninit::uninit()],
                    0,
                    TIMEOUT,
                    45_000,
                    10_000,
                );
                let returned = Instant::now();
                let posted = worker
                    .join()
                    .map_err(|_| std::io::Error::other("신호 스레드"))??;
                assert_eq!(rc, CANCEL);
                assert_eq!(frame.got, HEADER_BYTES);
                // 스케줄러 지연을 포함한 관측값. 위의 가상 시계 시험은 4 ms 경계를 전수 검사한다.
                std::eprintln!(
                    "{} signal → return {} µs",
                    if signal_cancel { "cancel" } else { "command" },
                    returned.saturating_duration_since(posted).as_micros()
                );
                Ok(())
            })?;
        }
        Ok(())
    }
}
