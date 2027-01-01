// SPDX-License-Identifier: GPL-3.0-or-later
#![no_std]
#![cfg_attr(not(test), deny(unsafe_op_in_unsafe_fn, clippy::undocumented_unsafe_blocks))]
#![allow(non_snake_case)]

#[cfg(not(target_os = "android"))]
extern crate std;

pub mod admit;
pub mod appearance;
mod cell;
pub use cell::Spin;
use cell::Once;
#[cfg(test)]
mod catalog;
pub mod ddp;
pub mod display;
#[cfg(any(target_os = "android", all(target_os = "linux", test)))]
mod frame_handoff;
#[cfg(any(target_os = "linux", target_os = "android"))]
pub mod grace;
#[cfg(all(feature = "host-ffi", target_os = "linux", target_pointer_width = "64"))]
mod host;
#[cfg(any(target_os = "android", all(target_os = "linux", any(feature = "host-ffi", test))))]
mod iap2_gate;
#[cfg(any(target_os = "android", test))]
mod lane_input;
#[cfg(all(target_os = "linux", any(feature = "host-ffi", test)))]
pub mod iap2_theme;
pub mod link_v2;
#[cfg(all(target_os = "linux", any(feature = "host-ffi", test)))]
pub mod link_worker;
#[cfg(target_os = "android")]
mod arm;
pub mod nav_audio;
#[cfg(any(target_os = "android", test))]
mod panel;
pub mod policy;
pub mod policy_mailbox;
#[cfg(any(target_os = "android", test))]
mod session_order;
pub mod stream_keys;
mod climate_frame;
use climate_frame::native_climate_frame;
use vehicle::frame::native_vehicle_frame;
mod vehicle;
mod vehicle_codec;
use vehicle_codec::{native_opack_decode, native_opack_encode, view::native_opack_view};

use core::{
    ffi::c_void,
    mem::MaybeUninit,
    ptr::write_volatile,
    sync::atomic::{compiler_fence, Ordering},
};
use d_climate_wire::{CallerRole, Dcb1, Dcl1, Protocol, HEADER_BYTES, MAX_PAYLOAD};
use d_kitkat_rt::jni::{
    ByteArray, JavaVm, JniEnv, JniError, JniLocalFrameGuard,
};
use d_projection_ipc::tbt::carplay as native_primary_tbt;
const ABI: u32 = d_kitkat_rt::abi_generated::D_MICRO_ABI_VERSION;
const MAX_FRAME: usize = HEADER_BYTES + MAX_PAYLOAD;

#[cfg(any(target_os = "android", target_os = "linux"))]
mod socket;
#[cfg(not(any(target_os = "android", target_os = "linux")))]
mod socket {
    use super::Protocol;
    pub fn open(_: Protocol) -> i32 {
        -1
    }
    pub fn send_frame(_: i32, _: &[u8], _: i32) -> i32 {
        -1
    }
    pub fn recv_frame(_: Protocol, _: i32, _: &mut [u8], _: i32) -> i32 {
        -1
    }
    pub unsafe fn close_fd(_: i32) {}
}

fn channel(id: i32) -> Option<Protocol> {
    match id {
        1 => Some(Protocol::Dcl1),
        2 => Some(Protocol::Dcb1),
        _ => None,
    }
}

fn valid_frame(proto: Protocol, bytes: &[u8], outgoing: bool) -> bool {
    match proto {
        Protocol::Dcl1 => match Dcl1::decode(bytes) {
            Ok(
                Dcl1::Hello {
                    role: CallerRole::Cp,
                    abi_ver: ABI,
                    ..
                }
                | Dcl1::Sub { .. },
            ) => outgoing,
            Ok(Dcl1::Req {
                deadline_ms: 1..=600,
                ..
            }) => outgoing,
            Ok(Dcl1::Rep { .. } | Dcl1::Evt { .. } | Dcl1::HelloOk { .. }) => !outgoing,
            Ok(Dcl1::Ping { .. } | Dcl1::Pong { .. } | Dcl1::Bye) => true,
            _ => false,
        },
        Protocol::Dcb1 => match Dcb1::decode(bytes) {
            Ok(Dcb1::Call { .. }) => !outgoing,
            Ok(Dcb1::Hello { .. } | Dcb1::Ret { .. } | Dcb1::Lsn { .. }) => outgoing,
            Err(_) => false,
        },
    }
}

extern "system" fn native_abi_version(_: JniEnv, _: *mut c_void) -> i32 {
    ABI as i32
}
extern "system" fn native_open(_: JniEnv, _: *mut c_void, id: i32) -> i32 {
    channel(id).map_or(-1, socket::open)
}
// The connection belongs to the Java worker from native_open through finally.
unsafe extern "system" fn native_close(_: JniEnv, _: *mut c_void, fd: i32) {
    // SAFETY: the registering bridge closes the fd returned by nativeOpen once,
    // on the owning worker, after its last synchronous send/receive.
    unsafe { socket::close_fd(fd) };
}

unsafe extern "system" fn native_send(
    env: JniEnv,
    _: *mut c_void,
    id: i32,
    fd: i32,
    bytes: *mut c_void,
    timeout: i32,
) -> i32 {
    let Some(proto) = channel(id) else { return -1 };
    // SAFETY: bytes is the current byte[] argument on this JNI thread.
    let Ok((_frame, array)) = (unsafe { JniLocalFrameGuard::with_bytes(&env, bytes) }) else {
        return -1;
    };
    let mut buf = [MaybeUninit::<u8>::uninit(); MAX_FRAME];
    let Some(dst) = buf.get_mut(..array.length() as usize) else {
        return -1;
    };
    let Ok(frame) = array.read(0, dst) else {
        return -1;
    };
    if !valid_frame(proto, frame, true) {
        return -1;
    }
    socket::send_frame(fd, frame, timeout)
}

unsafe extern "system" fn native_recv(
    env: JniEnv,
    _: *mut c_void,
    id: i32,
    fd: i32,
    bytes: *mut c_void,
    timeout: i32,
) -> i32 {
    let Some(proto) = channel(id) else { return -1 };
    // SAFETY: bytes is the current byte[] argument on this JNI thread.
    let Ok((_frame, array)) = (unsafe { JniLocalFrameGuard::with_bytes(&env, bytes) }) else {
        return -1;
    };
    let mut buf = [0u8; MAX_FRAME];
    let size = socket::recv_frame(proto, fd, &mut buf, timeout);
    if size <= 0 {
        return size;
    }
    let Some(frame) = buf.get(..size as usize) else {
        return -1;
    };
    if valid_frame(proto, frame, false) && array.write(0, frame).is_ok() {
        size
    } else {
        -1
    }
}

#[cfg(test)]
mod tests;

/// `d_danpung_cp::StreamCipher` 수신기와 무패닉 단일 청크 송신 봉인기를 묶은 슬롯 상태.
struct CipherSlot {
    reader: d_danpung_cp::StreamCipher,
    write_key: [u8; 32],
    write_count: u64,
}

impl CipherSlot {
    const fn new() -> Self {
        Self {
            reader: d_danpung_cp::StreamCipher::new(),
            write_key: [0u8; 32],
            write_count: 0,
        }
    }

    fn init(&mut self, keys64: &[u8; 64]) {
        self.clear();
        self.reader.init(keys64);
        if let Some((_, wk)) = keys64.split_first_chunk::<32>() {
            if let Some(wk32) = wk.first_chunk::<32>() {
                self.write_key = *wk32;
            }
        }
        self.write_count = 0;
    }

    fn clear(&mut self) {
        self.reader.clear();
        volatile_zero_bytes(&mut self.write_key);
        // SAFETY: the current lock owner has unique write access to the counter.
        unsafe {
            write_volatile(&mut self.write_count, 0);
        }
        compiler_fence(Ordering::SeqCst);
    }

    fn can_seal(&self, frames: usize) -> bool {
        self.reader.is_active()
            && u64::try_from(frames)
                .ok()
                .and_then(|n| self.write_count.checked_add(n))
                .is_some()
    }

    fn seal_frame(&mut self, chunk: &[u8], out: &mut [u8; STREAM_MAX_FRAME]) -> Option<usize> {
        if !self.reader.is_active() || chunk.len() > STREAM_MAX_PAYLOAD {
            return None;
        }
        let n = chunk.len();
        let n_u16 = u16::try_from(n).ok()?;
        let next_count = self.write_count.checked_add(1)?;
        let head = n_u16.to_le_bytes();
        *out.first_chunk_mut::<2>()? = head;
        let after_head = out.get_mut(d_danpung_cp::chacha_poly::HEADER_BYTES..)?;
        let (body, tail) = after_head.split_at_mut_checked(n)?;
        for (d, &s) in body.iter_mut().zip(chunk) {
            *d = s;
        }
        let tag =
            d_danpung_cp::chacha_poly::seal_in_place(&self.write_key, self.write_count, &head, body);
        *tail.first_chunk_mut::<{ d_danpung_cp::chacha_poly::TAG_BYTES }>()? = tag;
        self.write_count = next_count;
        n.checked_add(STREAM_FRAME_OVERHEAD)
    }

    fn open_frame(&mut self, frame: &[u8], out: &mut [u8]) -> Option<usize> {
        self.reader.open_frame(frame, out)
    }
}

/// 각 스트림 레인(0, 1, 3)의 암호 상태기와 대용량 프레임·평문 스크래치를 `.bss`에 함께 묶는다.
/// KitKat 128 KiB Dalvik 스레드 스택에 16 KiB 배열을 올리지 않는다.
struct CipherSlotState {
    cipher: CipherSlot,
    frame_buf: [u8; STREAM_MAX_FRAME],
    plain_buf: [u8; STREAM_MAX_PAYLOAD],
}

impl CipherSlotState {
    const fn new() -> Self {
        Self {
            cipher: CipherSlot::new(),
            frame_buf: [0u8; STREAM_MAX_FRAME],
            plain_buf: [0u8; STREAM_MAX_PAYLOAD],
        }
    }

    fn clear(&mut self) {
        self.cipher.clear();
        volatile_zero_bytes(&mut self.frame_buf);
        volatile_zero_bytes(&mut self.plain_buf);
    }
}

/// 포트 7135 `UiSyncState`와 입출력·OPACK 역참조 스크래치를 `.bss`에 함께 묶는다.
struct UiSyncSlot {
    state: d_danpung_cp::UiSyncState,
    // REOPEN이 아직 소비하지 않은 lane 3 키의 CarPlay 세션 세대(0 = 미결속).
    pending_key_generation: u32,
    in_buf: [u8; STREAM_MAX_PAYLOAD],
    out_buf: [u8; UI_SYNC_OUT_MAX],
    opack_seen: [u32; d_danpung_cp::opack::MAX_REMEMBERED],
}

impl UiSyncSlot {
    const fn new() -> Self {
        Self {
            state: d_danpung_cp::UiSyncState::new(),
            pending_key_generation: 0,
            in_buf: [0u8; STREAM_MAX_PAYLOAD],
            out_buf: [0u8; UI_SYNC_OUT_MAX],
            opack_seen: [0u32; d_danpung_cp::opack::MAX_REMEMBERED],
        }
    }

    fn clear(&mut self) {
        self.state.clear();
        self.pending_key_generation = 0;
        volatile_zero_bytes(&mut self.in_buf);
        volatile_zero_bytes(&mut self.out_buf);
        for slot in &mut self.opack_seen {
            // SAFETY: each u32 belongs to this exclusive OPACK workspace.
            unsafe { write_volatile(slot, 0) };
        }
        compiler_fence(Ordering::SeqCst);
    }
}

static MAILBOX: Once<policy_mailbox::PolicyMailbox> = Once::new();
/// 같은 프로세스 VsChannel에 넘기는 데이터 스트림 키(레인별 2-슬롯).
pub static KEYS: stream_keys::KeyRing = stream_keys::KeyRing::new();
static CIPHERS: [Spin<CipherSlotState>; 3] = [
    Spin::new(CipherSlotState::new()),
    Spin::new(CipherSlotState::new()),
    Spin::new(CipherSlotState::new()),
];
static UI_SYNC: Spin<UiSyncSlot> = Spin::new(UiSyncSlot::new());

fn cipher_slot(slot: i32) -> Option<&'static Spin<CipherSlotState>> {
    let index = match slot {
        0 => 0usize,
        1 => 1usize,
        3 => 2usize,
        _ => return None,
    };
    CIPHERS.get(index)
}

use d_common::zeroize as volatile_zero_bytes;

#[inline]
fn volatile_zero_uninit(buf: &mut [MaybeUninit<u8>]) {
    for b in buf.iter_mut() {
        // SAFETY: initialize this writable byte without reading its old contents.
        unsafe { write_volatile(b.as_mut_ptr(), 0) };
    }
    compiler_fence(Ordering::SeqCst);
}

/// `ByteArray::read`는 JNI `GetByteArrayRegion`만 호출해 바이트를 복사하며 미초기화 값을 쓰거나 재진입하지 않는다.
#[inline]
fn read_bytes_into<'a>(
    array: &ByteArray,
    start: i32,
    dst: &'a mut [u8],
) -> Result<&'a mut [u8], JniError> {
    // SAFETY: MaybeUninit<u8> has byte layout. GetByteArrayRegion only writes
    // initialized bytes and leaves the other bytes intact on exception.
    let uninit = unsafe {
        core::slice::from_raw_parts_mut(dst.as_mut_ptr().cast::<MaybeUninit<u8>>(), dst.len())
    };
    array.read(start, uninit)
}

pub(crate) fn clear_streams_and_ui_sync() {
    for slot in &CIPHERS {
        slot.with(CipherSlotState::clear);
    }
    UI_SYNC.with(UiSyncSlot::clear);
    ddp::BOARD.clear();
}

/// DiPO Java가 게시한 최신 DCP2 정책 게시소(JNI_OnLoad 이후 존재).
pub fn mailbox() -> Option<&'static policy_mailbox::PolicyMailbox> {
    MAILBOX.get()
}

extern "system" fn native_bind_carplay_core(_: JniEnv, _: *mut c_void) -> i32 {
    #[cfg(target_os = "android")]
    {
        arm::bind_carplay_core()
    }
    #[cfg(not(target_os = "android"))]
    {
        1
    }
}
extern "system" fn native_unbind_carplay_core(_: JniEnv, _: *mut c_void) {
    clear_streams_and_ui_sync();
    #[cfg(target_os = "android")]
    arm::unbind_carplay_core();
}

extern "system" fn native_display_flags(_: JniEnv, _: *mut c_void) -> i32 {
    #[cfg(target_os = "android")]
    { i32::from(arm::display_flags()) }
    #[cfg(not(target_os = "android"))]
    { 0 }
}

extern "system" fn native_projection_width(
    _: JniEnv, _: *mut c_void, panel: i32, current: i32, full: i32, split: i32,
) -> i32 {
    policy::projection_width(panel, current, full, split)
}

const POLICY_MAX: usize = 24 + 480;

/// 성공 0, 입력 오류 -1, 게시 경합 -2.
unsafe extern "system" fn native_sync_carplay_policy(
    env: JniEnv,
    _: *mut c_void,
    frame: *mut c_void,
) -> i32 {
    let Some(mailbox) = mailbox() else { return -1 };
    // SAFETY: frame is the current byte[] argument on this JNI thread.
    let Ok((_frame, array)) = (unsafe { JniLocalFrameGuard::with_bytes(&env, frame) }) else {
        return -1;
    };
    let mut buf = [MaybeUninit::<u8>::uninit(); POLICY_MAX];
    let Some(dst) = usize::try_from(array.length())
        .ok()
        .and_then(|n| buf.get_mut(..n))
    else {
        return -1;
    };
    let Ok(bytes) = array.read(0, dst) else {
        return -1;
    };
    match mailbox.publish(bytes) {
        Ok(()) => {
            // Java가 7135 송신기를 깨우기 전에 S2 세션의 센터 DDP 목표를 새 정책으로 다시 해석한다.
            #[cfg(target_os = "android")]
            arm::policy_published();
            0
        }
        Err(policy_mailbox::PublishError::Invalid(_)) => -1,
        Err(policy_mailbox::PublishError::Busy) => -2,
    }
}

/// 키가 있으면 64(읽기 32 B + 쓰기 32 B)를 복사하고 네이티브 슬롯을 지운다. 없으면 0, 인자 오류는 -1.
unsafe extern "system" fn native_take_stream_key(
    env: JniEnv,
    _: *mut c_void,
    lane: i32,
    out: *mut c_void,
) -> i32 {
    // SAFETY: out is the current byte[] argument on this JNI thread.
    let Ok((_frame, array)) = (unsafe { JniLocalFrameGuard::with_bytes(&env, out) }) else {
        return -1;
    };
    // VS selectors may add the optional demo grant and, independently, the
    // session number for the panel. The original layout + 1 stays unchanged.
    let with_generation = array.length() == (stream_keys::KEY_BYTES + 8) as i32;
    let extended = matches!(lane, 4 | 5)
        && (with_generation || array.length() == (stream_keys::KEY_BYTES + 4) as i32);
    if !extended && array.length() != stream_keys::KEY_BYTES as i32 {
        return -1;
    }
    let mut key = [0u8; stream_keys::KEY_BYTES];
    let mut take = || match KEYS.take_result_tagged(lane, &mut key) {
        Ok((0, _)) => (0, 0),
        Ok((result, generation)) if array.write(0, &key).is_ok() => (result, generation),
        _ => (-1, 0),
    };
    let result = if lane == 3 {
        // ThemeChannels serializes key take, cipher installation and REOPEN for one socket.
        // The same native lock covers taking a lane 3 key and handing its tag to REOPEN.
        UI_SYNC.with(|u| {
            let (result, generation) = take();
            u.pending_key_generation = generation;
            result
        })
    } else {
        let (result, generation) = take();
        if extended && result != 0 && result != -1 {
            #[cfg(target_os = "android")]
            let grant = arm::demo_tag(generation);
            #[cfg(not(target_os = "android"))]
            let grant = 0u32;
            let at = stream_keys::KEY_BYTES as i32;
            let written = if with_generation {
                let pair = (u64::from(grant) << 32) | u64::from(generation);
                array.write(at, &pair.to_be_bytes())
            } else {
                array.write(at, &grant.to_be_bytes())
            };
            if written.is_ok() {
                result
            } else {
                0
            }
        } else {
            result
        }
    };
    volatile_zero_bytes(&mut key);
    result
}

/// Pure selection on a bounded record, shared with DCore's backup and
/// diagnostic readers. Null means the default layout. A JNI failure cannot
/// supply a capability row. Never use a previous session's selection.
unsafe extern "system" fn native_climate_layout(
    env: JniEnv,
    _: *mut c_void,
    row: *mut c_void,
    packed: i32,
    hints: i32,
) -> i32 {
    use d_climate_wire::cp_layout::{Spec, MAX_RECORD_BYTES};

    if packed < 0 {
        return -1;
    }
    if row.is_null() {
        return Spec::DEFAULT.selected_caps(packed, 0);
    }
    // SAFETY: row is the current byte[] argument. Only this JNI frame
    // accesses it, and the local copy is bounded by the storage format.
    let Ok((_frame, array)) = (unsafe { JniLocalFrameGuard::with_bytes(&env, row) }) else {
        return -1;
    };
    let mut buf = [MaybeUninit::uninit(); MAX_RECORD_BYTES];
    let Some(dst) = usize::try_from(array.length()).ok().and_then(|n| buf.get_mut(..n)) else {
        return -1;
    };
    let Ok(bytes) = array.read(0, dst) else { return -1 };
    Spec::record(bytes).unwrap_or(Spec::DEFAULT).selected_caps(packed, hints)
}

/// The existing 16 IONIQ 5 views, ordered and licensed by
/// toolchain/native-features/cp_demo.py. Expand each verified 4 KiB page
/// into the response only on demand, without a full-size temporary or file I/O.
unsafe extern "system" fn native_demo_archive(
    env: JniEnv, _: *mut c_void, generation: i32, out: *mut c_void,
) -> i32 {
    if generation == 0 {
        return -1;
    }
    #[cfg(target_os = "android")]
    if arm::demo_tag(generation as u32) == 0 {
        return -1;
    }
    // SAFETY: out is the current JNI byte[] argument, used only on this thread.
    let Ok((_frame, array)) = (unsafe { JniLocalFrameGuard::with_bytes(&env, out) }) else {
        return -1;
    };
    vehicle::images(&array).unwrap_or(-1)
}

/// The consumer runs on a Java daemon. OEM callbacks never call into the VM.
extern "system" fn native_panel_event(_: JniEnv, _: *mut c_void, op: i32, generation: i32) -> i32 {
    #[cfg(target_os = "android")]
    { panel::event(op, generation as u32) }
    #[cfg(not(target_os = "android"))]
    { let _ = (op, generation); -1 }
}

const STREAM_MAX_PAYLOAD: usize = d_danpung_cp::chacha_poly::MAX_PAYLOAD;
const STREAM_MAX_FRAME: usize = d_danpung_cp::chacha_poly::MAX_FRAME;
const STREAM_FRAME_OVERHEAD: usize =
    d_danpung_cp::chacha_poly::HEADER_BYTES + d_danpung_cp::chacha_poly::TAG_BYTES;
const UI_SYNC_OUT_MAX: usize = 8192;

unsafe extern "system" fn native_stream_cipher_init(
    env: JniEnv,
    _: *mut c_void,
    slot: i32,
    keys64: *mut c_void,
) -> i32 {
    let Some(cipher) = cipher_slot(slot) else {
        return -1;
    };
    if keys64.is_null() {
        cipher.with(CipherSlotState::clear);
        return 0;
    }
    // SAFETY: keys64 is the current byte[] argument on this JNI thread.
    let Ok((_frame, array)) = (unsafe { JniLocalFrameGuard::with_bytes(&env, keys64) }) else {
        return -1;
    };
    if array.length() != stream_keys::KEY_BYTES as i32 {
        return -1;
    }
    let mut raw = [MaybeUninit::<u8>::uninit(); stream_keys::KEY_BYTES];
    let rc = if let Ok(bytes) = array.read(0, &mut raw) {
        if let Some(pair) = bytes.first_chunk::<{ stream_keys::KEY_BYTES }>() {
            cipher.with(|s| {
                s.clear();
                s.cipher.init(pair);
            });
            0
        } else {
            -1
        }
    } else {
        -1
    };
    volatile_zero_uninit(&mut raw);
    rc
}

unsafe extern "system" fn native_stream_seal(
    env: JniEnv,
    _: *mut c_void,
    slot: i32,
    plain: *mut c_void,
    plain_off: i32,
    plain_len: i32,
    out: *mut c_void,
    out_off: i32,
) -> i32 {
    let Some(cipher) = cipher_slot(slot) else {
        return -1;
    };
    if plain_off < 0 || plain_len < 0 || out_off < 0 {
        return -1;
    }
    let Ok(plain_usize) = usize::try_from(plain_len) else {
        return -1;
    };
    // SAFETY: plain and out are the two byte[] arguments of this call.
    let Ok((_frame, plain_arr, out_arr)) = (unsafe { JniLocalFrameGuard::with_pair(&env, plain, out) }) else {
        return -1;
    };
    let Some(plain_end) = plain_off.checked_add(plain_len) else {
        return -1;
    };
    if plain_end > plain_arr.length() {
        return -1;
    }
    let chunks = if plain_usize == 0 {
        1usize
    } else {
        plain_usize.div_ceil(STREAM_MAX_PAYLOAD)
    };
    let Some(total_out_usize) = chunks
        .checked_mul(STREAM_FRAME_OVERHEAD)
        .and_then(|ov| ov.checked_add(plain_usize))
    else {
        return -1;
    };
    let Ok(total_out_i32) = i32::try_from(total_out_usize) else {
        return -1;
    };
    let Some(out_end) = out_off.checked_add(total_out_i32) else {
        return -1;
    };
    if out_end > out_arr.length() {
        return -1;
    }

    cipher.with(|s| {
        if !s.cipher.can_seal(chunks) {
            return -1;
        }
        if plain_usize == 0 {
            let Some(written) = s.cipher.seal_frame(&[], &mut s.frame_buf) else {
                return -1;
            };
            let Some(frame_slice) = s.frame_buf.get(..written) else {
                return -1;
            };
            return if out_arr.write(out_off, frame_slice).is_ok() {
                total_out_i32
            } else {
                -1
            };
        }

        let mut rem = plain_usize;
        let mut r_off = plain_off;
        let mut w_off = out_off;
        while rem > 0 {
            let take = rem.min(STREAM_MAX_PAYLOAD);
            let Ok(take_i32) = i32::try_from(take) else {
                return -1;
            };
            let Some(plain_dst) = s.plain_buf.get_mut(..take) else {
                return -1;
            };
            let Ok(plain_slice) = read_bytes_into(&plain_arr, r_off, plain_dst) else {
                volatile_zero_bytes(plain_dst);
                return -1;
            };
            let sealed_len = s.cipher.seal_frame(plain_slice, &mut s.frame_buf);
            volatile_zero_bytes(plain_slice);
            let Some(written) = sealed_len else {
                return -1;
            };
            let (Ok(written_i32), Some(frame_slice)) =
                (i32::try_from(written), s.frame_buf.get(..written))
            else {
                return -1;
            };
            if out_arr.write(w_off, frame_slice).is_err() {
                return -1;
            }
            let (Some(next_r), Some(next_w), Some(next_rem)) = (
                r_off.checked_add(take_i32),
                w_off.checked_add(written_i32),
                rem.checked_sub(take),
            ) else {
                return -1;
            };
            r_off = next_r;
            w_off = next_w;
            rem = next_rem;
        }
        total_out_i32
    })
}

unsafe extern "system" fn native_stream_open(
    env: JniEnv,
    _: *mut c_void,
    slot: i32,
    sealed: *mut c_void,
    sealed_off: i32,
    sealed_len: i32,
    out: *mut c_void,
    out_off: i32,
) -> i32 {
    let Some(cipher) = cipher_slot(slot) else {
        return -1;
    };
    if sealed_off < 0 || out_off < 0 {
        return -1;
    }
    let Ok(sealed_usize) = usize::try_from(sealed_len) else {
        return -1;
    };
    if !(STREAM_FRAME_OVERHEAD..=STREAM_MAX_FRAME).contains(&sealed_usize) {
        return -1;
    }
    // SAFETY: sealed and out are the two byte[] arguments of this call.
    let Ok((_frame, sealed_arr, out_arr)) = (unsafe { JniLocalFrameGuard::with_pair(&env, sealed, out) }) else {
        return -1;
    };
    let Some(sealed_end) = sealed_off.checked_add(sealed_len) else {
        return -1;
    };
    if sealed_end > sealed_arr.length() {
        return -1;
    }

    cipher.with(|s| {
        let Some(frame_dst) = s.frame_buf.get_mut(..sealed_usize) else {
            return -1;
        };
        let Ok(frame_bytes) = read_bytes_into(&sealed_arr, sealed_off, frame_dst) else {
            return -1;
        };
        let Some(head) = frame_bytes.first_chunk::<2>() else {
            return -1;
        };
        let n = usize::from(u16::from_le_bytes(*head));
        if n > STREAM_MAX_PAYLOAD || n.checked_add(STREAM_FRAME_OVERHEAD) != Some(sealed_usize) {
            return -1;
        }
        let Ok(n_i32) = i32::try_from(n) else {
            return -1;
        };
        let Some(out_end) = out_off.checked_add(n_i32) else {
            return -1;
        };
        if out_end > out_arr.length() {
            return -1;
        }
        let Some(plain_dst) = s.plain_buf.get_mut(..n) else {
            return -1;
        };
        let opened = s.cipher.open_frame(frame_bytes, plain_dst);
        match opened {
            Some(written) => {
                let rc = match (plain_dst.get(..written), i32::try_from(written)) {
                    (Some(src), Ok(w_i32)) if out_arr.write(out_off, src).is_ok() => w_i32,
                    _ => -1,
                };
                volatile_zero_bytes(plain_dst);
                rc
            }
            None => {
                let _ = out_arr.write(out_off, plain_dst);
                volatile_zero_bytes(plain_dst);
                -1
            }
        }
    })
}

/// `nativeUiSyncStep` op 코드. 0 연결 재개, 1 수신 패킷 처리, 3 센터 능동 송신 폴링(입력 없음).
/// op 2는 예약(항상 -1)이다.
pub(crate) const UI_SYNC_OP_REOPEN: i32 = 0;
pub(crate) const UI_SYNC_OP_STEP: i32 = 1;
pub(crate) const UI_SYNC_OP_POLL: i32 = 3;

fn mailbox_profile() -> policy::DiagProfile {
    mailbox()
        .and_then(|m| m.policy().ok())
        .map_or(policy::DiagProfile::Ddp, |p| p.diag_profile())
}

/// 7135 연결이 따를 진단 프로필: 이 연결이 결속한 세션 세대가 입구에서 고정해 게시한 값. 그 세션이 아직 게시하지
/// 않았거나(게시소가 더 오래된 세대) 프로필이 없으면 최신 DCP2(`fallback`)를 쓴다. 게시소가 이미 더 새로운 세션의
/// 것이면 이 연결은 이전 세션의 것이므로 새 세션의 프로필을 적용하지 않는다(`None`: 현재 설정 유지).
fn ui_sync_profile(
    snap: ddp::Snapshot,
    bound: u32,
    fallback: policy::DiagProfile,
) -> Option<policy::DiagProfile> {
    if bound != 0 && snap.generation > bound {
        return None;
    }
    if bound != 0 && snap.generation == bound {
        if let Some(code) = snap.profile {
            return Some(policy::DiagProfile::from_code(code).unwrap_or(policy::DiagProfile::Ddp));
        }
    }
    Some(fallback)
}

fn configure_ui_sync(state: &mut d_danpung_cp::UiSyncState, profile: Option<policy::DiagProfile>) {
    if let Some(profile) = profile {
        state.configure_center(profile.code(), profile.joins_center(), profile.active_optional());
    }
}

/// 게시소 한 번 읽기로 프로필과 센터 목표를 같은 세대에서 함께 적용한다.
fn apply_ui_sync_board(state: &mut d_danpung_cp::UiSyncState, snap: ddp::Snapshot, fallback: policy::DiagProfile) {
    configure_ui_sync(state, ui_sync_profile(snap, state.bound_generation(), fallback));
    state.set_center_target(snap.target, snap.generation);
}

/// op 3: 세션 해석기가 게시한 센터 DDP 목표로 `poll_center`를 실행한다. 출력 형식은 op 1과 같다.
/// `in_off` 1은 킥(정책·주야간 변화)으로 깨어난 폴링이며 재시도 시계를 소모하지 않는다. 0은 주기 폴링이다.
unsafe fn ui_sync_poll(env: JniEnv, out: *mut c_void, kicked: bool) -> i32 {
    // SAFETY: out is the current byte[] argument on this JNI thread.
    let Ok((_frame, out_arr)) = (unsafe { JniLocalFrameGuard::with_bytes(&env, out) }) else {
        return -1;
    };
    let Ok(out_len) = usize::try_from(out_arr.length()) else {
        return -1;
    };
    if out_len < d_danpung_cp::ui_sync::STEP_HEADER_BYTES {
        return -1;
    }
    let snap = ddp::BOARD.snapshot();
    let fallback = mailbox_profile();
    UI_SYNC.with(|u| {
        apply_ui_sync_board(&mut u.state, snap, fallback);
        let cap = out_len.min(UI_SYNC_OUT_MAX);
        let Some(out_slice) = u.out_buf.get_mut(..cap) else {
            return -1;
        };
        let Ok(written) = u.state.poll_center_with(out_slice, !kicked) else {
            volatile_zero_bytes(out_slice);
            return -1;
        };
        let rc = match (out_slice.get(..written), i32::try_from(written)) {
            (Some(bytes), Ok(written_i32)) if out_arr.write(0, bytes).is_ok() => written_i32,
            _ => -1,
        };
        volatile_zero_bytes(out_slice);
        rc
    })
}

unsafe extern "system" fn native_ui_sync_step(
    env: JniEnv,
    _: *mut c_void,
    op: i32,
    input: *mut c_void,
    in_off: i32,
    in_len: i32,
    out: *mut c_void,
) -> i32 {
    if op == UI_SYNC_OP_REOPEN {
        let fallback = mailbox_profile();
        UI_SYNC.with(|u| {
            let bound = core::mem::take(&mut u.pending_key_generation);
            u.state.reopen();
            u.state.bind_generation(bound);
            let snap = ddp::BOARD.snapshot();
            configure_ui_sync(&mut u.state, ui_sync_profile(snap, bound, fallback));
        });
        return 0;
    }
    if op == UI_SYNC_OP_POLL {
        if !matches!(in_off, 0 | 1) {
            return -1;
        }
        // SAFETY: the poll receives the same live byte[] output and JNI thread.
        return unsafe { ui_sync_poll(env, out, in_off == 1) };
    }
    if op != UI_SYNC_OP_STEP || in_off < 0 || in_len < 0 {
        return -1;
    }
    let Ok(in_usize) = usize::try_from(in_len) else {
        return -1;
    };
    if in_usize > STREAM_MAX_PAYLOAD {
        return -1;
    }
    // SAFETY: input and out are the two byte[] arguments of this call.
    let Ok((_frame, in_arr, out_arr)) = (unsafe { JniLocalFrameGuard::with_pair(&env, input, out) }) else {
        return -1;
    };
    let Some(in_end) = in_off.checked_add(in_len) else {
        return -1;
    };
    if in_end > in_arr.length() {
        return -1;
    }
    let Ok(out_len) = usize::try_from(out_arr.length()) else {
        return -1;
    };
    if out_len < d_danpung_cp::ui_sync::STEP_HEADER_BYTES {
        return -1;
    }

    let snap = ddp::BOARD.snapshot();
    let fallback = mailbox_profile();
    UI_SYNC.with(|u| {
        apply_ui_sync_board(&mut u.state, snap, fallback);
        let Some(in_dst) = u.in_buf.get_mut(..in_usize) else {
            return -1;
        };
        let Ok(in_bytes) = read_bytes_into(&in_arr, in_off, in_dst) else {
            volatile_zero_bytes(in_dst);
            return -1;
        };
        let cap = out_len.min(UI_SYNC_OUT_MAX);
        let Some(out_slice) = u.out_buf.get_mut(..cap) else {
            volatile_zero_bytes(in_bytes);
            return -1;
        };
        let step_res = u
            .state
            .step_with_scratch(in_bytes, out_slice, &mut u.opack_seen);
        volatile_zero_bytes(in_bytes);
        let Ok(written) = step_res else {
            volatile_zero_bytes(out_slice);
            return -1;
        };
        let rc = match (out_slice.get(..written), i32::try_from(written)) {
            (Some(reply_bytes), Ok(written_i32)) if out_arr.write(0, reply_bytes).is_ok() => {
                written_i32
            }
            _ => -1,
        };
        volatile_zero_bytes(out_slice);
        rc
    })
}

extern "system" fn native_iap2_abi_version(_: JniEnv, _: *mut c_void) -> i32 {
    ABI as i32
}
extern "system" fn native_bind_iap2_session(_: JniEnv, _: *mut c_void) -> i32 {
    #[cfg(target_os = "android")]
    {
        arm::bind_iap2_session()
    }
    #[cfg(not(target_os = "android"))]
    {
        1
    }
}
extern "system" fn native_unbind_iap2_session(_: JniEnv, _: *mut c_void) {
    #[cfg(target_os = "android")]
    arm::unbind_iap2_session();
}


// The reply and request share one invocation-local int[]; Java never
// receives partially serialized commands. Every non-record op is read-only.
unsafe extern "system" fn native_vehicle(
    env: JniEnv, _: *mut c_void, op: i32, a: i32, b: i32, c: i32,
    words: *mut c_void, x: i64, y: i64,
) -> i32 {
    if words.is_null() {
        return vehicle::dispatch(op, a, b, c, &mut [], x, y).unwrap_or(-1);
    }
    // SAFETY: words is the registered int[] argument for this JNI frame.
    let Ok(array) = (unsafe { d_kitkat_rt::jni::IntArray::open(&env, words) }) else {
        return -1;
    };
    let mut scratch = [MaybeUninit::uninit(); vehicle::MAX_WORDS];
    let Ok(data) = array.read_all(&mut scratch) else { return -1 };
    let Some(result) = vehicle::dispatch(op, a, b, c, data, x, y) else { return -1 };
    if vehicle::writes(op) && array.write(0, data).is_err() { return -1; }
    result
}

d_kitkat_rt::jni_registry! {
    "kr/danpung/dnative/DCarPlayBridge", carplay_methods, CP_ROWS => [
        (native_abi_version, "nativeAbiVersion", "()I"),
        (native_open, "nativeOpen", "(I)I"),
        (native_send, "nativeSend", "(II[BI)I"),
        (native_recv, "nativeRecv", "(II[BI)I"),
        (native_close, "nativeClose", "(I)V"),
        (native_bind_carplay_core, "nativeBindCarPlayCore", "()I"),
        (native_unbind_carplay_core, "nativeUnbindCarPlayCore", "()V"),
        (native_sync_carplay_policy, "nativeSyncCarPlayPolicy", "([B)I"),
        (native_take_stream_key, "nativeTakeStreamKey", "(I[B)I"),
        (native_stream_cipher_init, "nativeStreamCipherInit", "(I[B)I"),
        (native_stream_seal, "nativeStreamSeal", "(I[BII[BI)I"),
        (native_stream_open, "nativeStreamOpen", "(I[BII[BI)I"),
        (native_ui_sync_step, "nativeUiSyncStep", "(I[BII[B)I"),
        (native_primary_tbt, "nativePrimaryTbt", "(IIIIIIIII)I"),
        (native_display_flags, "nativeDisplayFlags", "()I"),
        (native_projection_width, "nativeProjectionWidth", "(IIII)I"),
        (native_panel_event, "nativePanelEvent", "(II)I"),
        (native_demo_archive, "nativeDemoArchive", "(I[B)I"),
        (native_climate_layout, "nativeClimateLayout", "([BII)I"),
        (native_opack_decode, "nativeOpackDecode", "([B[I)[I"),
        (native_opack_encode, "nativeOpackEncode", "([I[B)[B"),
        (native_vehicle, "nativeVehicle", "(IIII[IJJ)I"),
        (native_climate_frame, "nativeClimateFrame", "(I[I[BJ)I"),
        (native_vehicle_frame, "nativeVehicleFrame", "(I[BII[IJ)I"),
        (native_opack_view, "nativeOpackView", "(I[I[B)[B"),
    ],
    "kr/danpung/dnative/DIap2Bridge", iap2_methods, IAP2_ROWS => [
        (native_iap2_abi_version, "nativeAbiVersion", "()I"),
        (native_bind_iap2_session, "nativeBindIap2Session", "()I"),
        (native_unbind_iap2_session, "nativeUnbindIap2Session", "()V"),
    ],
}
const _: () = assert!(CP_ROWS == 25 && IAP2_ROWS == 3);

/// # Safety
/// Dalvik이 호출하며 vm은 이 스레드의 JavaVM이어야 한다.
#[no_mangle]
pub unsafe extern "system" fn JNI_OnLoad(vm: JavaVm, _: *mut c_void) -> i32 {
    MAILBOX.init(policy_mailbox::PolicyMailbox::default);
    // SAFETY: the loader calls this entry on its own thread. The generated
    // registry uses this library's static names and exact signatures.
    unsafe { d_kitkat_rt::jni::on_load(vm, register_bridges) }
}
