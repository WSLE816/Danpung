// SPDX-License-Identifier: GPL-3.0-or-later
//! AA 원문 전송. C++ 객체의 수명과 표현은 호출자에게 속한다.
#![deny(unsafe_op_in_unsafe_fn)]
use core::{ffi::c_void, slice};
use d_common::crc32;
use d_kitkat_rt::jni::{JniEnv, JniLocalFrameGuard};

const MAX_BYTES: i32 = 16_384;
const CHUNK_BYTES: usize = 256;
const BEGIN: i32 = 0x70;
const CHUNK: i32 = 0x71;
const COMMIT: i32 = 0x72;
const END: i32 = 0x73;
const INVALID: i32 = 0x74;

/// 본문은 콜백이 반환할 때까지만 유효한 소문자 16진 ASCII 바이트 범위다.
pub type Emit = unsafe extern "C" fn(*mut c_void, i32, i32, u32, *const u8, u32);
pub type Original = unsafe extern "C" fn(*mut c_void) -> i32;
struct Receiver {
    env: JniEnv,
    opaque: *mut c_void,
    emit: Emit,
}

impl Receiver {
    fn send(&self, event: i32, at: i32, number: u32, hex: &[u8]) -> bool {
        // SAFETY: dispatch keeps this thread attached through every event.
        let Ok(frame) = (unsafe { JniLocalFrameGuard::push(self.env) }) else {
            return false;
        };
        // SAFETY: Receiver is private to dispatch and emit uses the caller's
        // live opaque object. The event buffer is borrowed only during emit.
        unsafe {
            (self.emit)(
                self.opaque,
                event,
                at,
                number,
                hex.as_ptr(),
                hex.len() as u32,
            )
        };
        frame.finish_callback().is_ok()
    }

    fn send_body(&self, body: &[u8], length: i32, crc: u32) -> bool {
        if !self.send(BEGIN, length, crc, &[]) {
            return false;
        }
        let mut offset = 0i32;
        let mut encoded = [0u8; CHUNK_BYTES * 2];
        for chunk in body.chunks(CHUNK_BYTES) {
            for (pair, byte) in encoded.as_chunks_mut::<2>().0.iter_mut().zip(chunk) {
                *pair = [digit(byte >> 4), digit(byte & 15)];
            }
            let size = chunk.len().saturating_mul(2);
            let Some(hex) = encoded.get(..size) else {
                return false;
            };
            if !self.send(CHUNK, offset, crc, hex) {
                return false;
            }
            offset = offset.saturating_add(chunk.len() as i32);
        }
        self.send(COMMIT, length, crc, &[])
    }
}

fn digit(n: u8) -> u8 {
    if n < 10 {
        b'0'.wrapping_add(n)
    } else {
        (b'a' - 10).wrapping_add(n)
    }
}

/// 내비 수신기 스레드에서 원문 이벤트와 원래 콜백을 동기 실행한다.
/// 반환값 보정은 호출자가 원래 거부 통계를 기록한 뒤 `nav_result`로 수행한다.
///
/// # Safety
/// env는 현재 스레드의 JNIEnv 또는 null이다. opaque와 두 콜백은 이 호출 동안
/// 유효해야 한다. 0..=MAX_BYTES 길이의 비-null payload는 그만큼 읽을 수 있고
/// END 시점까지 어떠한 콜백도 그 바이트를 변경하지 않아야 한다.
#[allow(clippy::too_many_arguments)]
pub unsafe extern "C" fn dispatch(
    env: JniEnv,
    kind: i32,
    payload: *const u8,
    length: i32,
    distance_available: i32,
    opaque: *mut c_void,
    emit: Option<Emit>,
    original: Original,
) -> i32 {
    // SAFETY: the OEM callback and object outlive this synchronous call.
    let stock = || unsafe { original(opaque) };
    // SAFETY: the trampoline supplies either this thread's env or null.
    let Ok(original_frame) = (unsafe { JniLocalFrameGuard::push(env) }) else {
        return stock();
    };
    let Some(emit) = emit.filter(|_| matches!(kind, 0x8006 | 0x8007)) else {
        return stock();
    };
    let rx = Receiver { env, opaque, emit };
    let mut crc = 0;
    let reason = if distance_available == 0 {
        4
    } else if payload.is_null() {
        1
    } else if length < 0 {
        2
    } else if length > MAX_BYTES {
        3
    } else {
        // SAFETY: the non-null input has a checked 0..16 KiB length and
        // the caller pins these bytes unchanged through the transfer.
        let body = unsafe { slice::from_raw_parts(payload, length as usize) };
        let sum = crc32(body);
        // The independent input comparison never changes the Java transfer or OEM result.
        crate::tbt_tap::publish(kind, body);
        if rx.send_body(body, length, sum) {
            crc = sum;
            0
        } else {
            // JNI 메모리 부족 등으로 일부 이벤트만 전달되었으면 조립을 폐기한다.
            5
        }
    };
    if reason != 0 {
        rx.send(INVALID, length, reason, &[]);
    }
    let result = stock();
    // 순정 콜백의 예외는 그 소유자에게 그대로 돌려준다.
    if !original_frame.exception_pending() {
        rx.send(END, length, crc, &[]);
    }
    result
}

pub extern "C" fn nav_result(kind: i32, original: i32, high: i32) -> i32 {
    if kind == 0x8008 && original == -253 && high != 0 {
        0
    } else {
        original
    }
}

pub extern "C" fn sink_result(kind: i32, high: i32) -> i32 {
    if kind == 0x8015 || (kind == 0x8014 && high != 0) {
        0
    } else {
        -253
    }
}

#[cfg(test)]
#[allow(
    clippy::arithmetic_side_effects,
    clippy::indexing_slicing,
    clippy::unwrap_used
)]
mod tests {
    use super::*;
    use core::ptr;
    use std::{vec, vec::Vec};

    // JNIEnv 획득과 레퍼런스 해제를 서로 다른 모의 JNI 슬롯에서 관측한다.
    #[repr(C)]
    struct Vm {
        slots: *const *const c_void,
        frames: Vec<usize>,
        pushes: usize,
        pops: usize,
        refs: usize,
        peak: usize,
        pending: bool,
        fail_push: Option<usize>,
        bad: bool,
    }

    unsafe extern "system" fn push(env: JniEnv, capacity: i32) -> i32 {
        // SAFETY: Host supplies the entire exclusive repr(C) Vm to this callback.
        let vm = unsafe { &mut *env.cast::<Vm>() };
        vm.bad |= capacity != 16 || vm.pending;
        if vm.fail_push == Some(vm.pushes) {
            vm.fail_push = None;
            vm.pending = true;
            return -1;
        }
        vm.frames.push(vm.refs);
        vm.pushes += 1;
        0
    }

    unsafe extern "system" fn pop(env: JniEnv, result: *mut c_void) -> *mut c_void {
        // SAFETY: Host supplies the entire exclusive repr(C) Vm to this callback.
        let vm = unsafe { &mut *env.cast::<Vm>() };
        vm.bad |= !result.is_null() || vm.frames.is_empty();
        vm.refs = vm.frames.pop().unwrap_or_default();
        vm.pops += 1;
        ptr::null_mut()
    }

    unsafe extern "system" fn check(env: JniEnv) -> u8 {
        // SAFETY: the callback env points to the full Vm, including its exception state.
        u8::from(unsafe { (*env.cast::<Vm>()).pending })
    }

    unsafe extern "system" fn clear(env: JniEnv) {
        // SAFETY: the mock VM belongs exclusively to this callback.
        unsafe { (*env.cast::<Vm>()).pending = false };
    }

    #[derive(Debug)]
    struct Event(i32, i32, u32, Vec<u8>);

    struct Host {
        vm: Vm,
        events: Vec<Event>,
        throw: Option<i32>,
    }

    const ORIGINAL: i32 = -1;
    const RESULT: i32 = 183;

    impl Host {
        fn new(slots: &mut [*const c_void; 229]) -> Self {
            slots[17] = clear as *const c_void;
            slots[19] = push as *const c_void;
            slots[20] = pop as *const c_void;
            slots[228] = check as *const c_void;
            Self {
                vm: Vm {
                    slots: slots.as_ptr(),
                    frames: Vec::new(),
                    pushes: 0,
                    pops: 0,
                    refs: 0,
                    peak: 0,
                    pending: false,
                    fail_push: None,
                    bad: false,
                },
                events: Vec::new(),
                throw: None,
            }
        }

        fn local(&mut self) {
            self.vm.bad |= self.vm.frames.is_empty() || self.vm.pending;
            self.vm.refs += 1;
            self.vm.peak = self.vm.refs.max(self.vm.peak);
        }

        fn run(&mut self, ptr: *const u8, len: i32, distance: i32) {
            let host = ptr::from_mut(self);
            let opaque = host.cast();
            // SAFETY: both pointers are derived from the same complete object.
            // The mock JNIEnv accesses Vm fields beyond the first slot pointer.
            let env = unsafe { ptr::addr_of_mut!((*host).vm) }.cast();
            assert_eq!(
                unsafe {
                    dispatch(
                        env,
                        0x8007,
                        ptr,
                        len,
                        distance,
                        opaque,
                        Some(emit),
                        original,
                    )
                },
                RESULT
            );
        }

        fn ids(&self) -> Vec<i32> {
            self.events.iter().map(|event| event.0).collect()
        }

        fn balanced(&self) {
            assert!(!self.vm.bad && !self.vm.pending && self.vm.frames.is_empty());
            assert_eq!(self.vm.refs, 0);
            assert_eq!(self.vm.pushes, self.vm.pops);
        }
    }

    unsafe extern "C" fn emit(
        opaque: *mut c_void,
        event: i32,
        at: i32,
        number: u32,
        buf: *const u8,
        size: u32,
    ) {
        // SAFETY: dispatch borrows the entire fixture, one callback at a time.
        let host = unsafe { &mut *opaque.cast::<Host>() };
        host.local();
        host.vm.bad |= host.vm.frames.len() != 2;
        host.events.push(Event(
            event,
            at,
            number,
            // SAFETY: the sender borrows exactly size bytes during emit.
            unsafe { slice::from_raw_parts(buf, size as usize) }.to_vec(),
        ));
        if host.throw == Some(event) {
            host.vm.pending = true;
        }
    }

    unsafe extern "C" fn original(opaque: *mut c_void) -> i32 {
        // SAFETY: dispatch borrows the entire fixture, one callback at a time.
        let host = unsafe { &mut *opaque.cast::<Host>() };
        if !host.vm.frames.is_empty() {
            host.local();
            host.vm.bad |= host.vm.frames.len() != 1;
        }
        host.events.push(Event(ORIGINAL, 0, 0, Vec::new()));
        RESULT
    }

    #[test]
    fn lengths_hex_offsets_and_commit_scope() {
        let mut slots = [ptr::null(); 229];
        let mut host = Host::new(&mut slots);
        for len in [0usize, 1, 256, 257, 16_384] {
            let data: Vec<u8> = (0..len).map(|i| (i as u8).wrapping_add(0xa0)).collect();
            host.run(data.as_ptr(), len as i32, 1);
            let observed = &host.events;
            let mut expected = vec![BEGIN];
            expected.extend(core::iter::repeat_n(CHUNK, len.div_ceil(256)));
            expected.extend([COMMIT, ORIGINAL, END]);
            assert_eq!(host.ids(), expected);
            let sum = crc32(&data);
            for (chunk_no, chunk) in data.chunks(256).enumerate() {
                let event = &observed[chunk_no + 1];
                assert_eq!((event.1 as usize, event.2), (chunk_no * 256, sum));
                let hex: std::string::String =
                    chunk.iter().map(|v| std::format!("{v:02x}")).collect();
                assert_eq!(event.3, hex.as_bytes());
            }
            for event in observed
                .iter()
                .filter(|evt| matches!(evt.0, BEGIN | COMMIT | END))
            {
                assert_eq!((event.1, event.2), (len as i32, sum));
                assert!(event.3.is_empty());
            }
            host.balanced();
            host.events.clear();
        }
    }

    #[test]
    fn invalid_payloads_do_not_get_read_and_still_close() {
        let mut slots = [ptr::null(); 229];
        let mut host = Host::new(&mut slots);
        let ptr = ptr::NonNull::<u8>::dangling().as_ptr() as *const u8;
        for (buf, len, distance, reason) in [
            (ptr::null(), 1, 1, 1),
            (ptr, -3, 1, 2),
            (ptr, 16385, 1, 3),
            (ptr::null(), 16385, 0, 4),
        ] {
            host.run(buf, len, distance);
            assert_eq!(host.ids(), [INVALID, ORIGINAL, END]);
            assert_eq!((host.events[0].1, host.events[0].2), (len, reason));
            assert_eq!((host.events[2].1, host.events[2].2), (len, 0));
            host.balanced();
            host.events.clear();
        }
    }

    #[test]
    fn event_failure_discards_partial_stream_and_stock_runs_once() {
        let mut slots = [ptr::null(); 229];
        let mut host = Host::new(&mut slots);
        let body = [0u8; 300];
        host.throw = Some(CHUNK);
        host.run(body.as_ptr(), 300, 1);
        assert_eq!(host.ids(), [BEGIN, CHUNK, INVALID, ORIGINAL, END]);
        assert_eq!(host.events.last().unwrap().2, 0);
        host.balanced();
        host.events.clear();
        host.throw = None;
        host.vm.fail_push = Some(host.vm.pushes + 2);
        host.run(body.as_ptr(), 300, 1);
        assert_eq!(host.ids(), [BEGIN, INVALID, ORIGINAL, END]);
        host.balanced();
        host.events.clear();
        host.vm.fail_push = Some(host.vm.pushes);
        host.run(body.as_ptr(), 300, 1);
        assert_eq!(host.ids(), [ORIGINAL]);
        host.balanced();
    }

    #[test]
    fn persistent_thread_ten_thousand_packets() {
        let mut slots = [ptr::null(); 229];
        let mut host = Host::new(&mut slots);
        for i in 0..10_000 {
            let body = [i as u8; 1];
            host.run(body.as_ptr(), 1, 1);
            assert_eq!(host.ids(), [BEGIN, CHUNK, COMMIT, ORIGINAL, END]);
            host.balanced();
            host.events.clear();
        }
        assert_eq!(host.vm.pushes, 50_000);
        assert_eq!(host.vm.peak, 2);
    }

    #[test]
    fn unrecognized_or_detached_only_runs_original() {
        let mut slots = [ptr::null(); 229];
        let mut host = Host::new(&mut slots);
        let owner = ptr::from_mut(&mut host);
        let opaque = owner.cast();
        // SAFETY: the mock uses nonoverlapping synchronous callbacks on this fixture.
        unsafe {
            let env = ptr::addr_of_mut!((*owner).vm).cast();
            assert_eq!(
                dispatch(
                    ptr::null_mut(),
                    0x8006,
                    ptr::null(),
                    1,
                    1,
                    opaque,
                    Some(emit),
                    original
                ),
                RESULT
            );
            assert_eq!(
                dispatch(env, 0x8005, ptr::null(), 1, 1, opaque, Some(emit), original),
                RESULT
            );
            assert_eq!(
                dispatch(env, 0x8006, ptr::null(), 1, 1, opaque, None, original),
                RESULT
            );
        }
        assert_eq!(host.ids(), [ORIGINAL; 3]);
        host.balanced();
    }

    #[test]
    fn navigation_and_sink_results_are_distinct() {
        for high in [0, 1, -1] {
            for kind in [0x8006, 0x8008, 0x8014, 0x8015, 0xffff] {
                assert_eq!(nav_result(kind, 17, high), 17);
                assert_eq!(
                    nav_result(kind, -253, high),
                    if kind == 0x8008 && high != 0 { 0 } else { -253 }
                );
            }
            assert_eq!(sink_result(0x8008, high), -253);
            assert_eq!(sink_result(0x8014, high), if high == 0 { -253 } else { 0 });
            assert_eq!(sink_result(0x8015, high), 0);
            assert_eq!(sink_result(0x8016, high), -253);
        }
    }
}
