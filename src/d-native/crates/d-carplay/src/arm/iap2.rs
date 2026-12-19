// SPDX-License-Identifier: GPL-3.0-or-later
// Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI)
//! Iap2ServerApp: 무선 식별 행 확장과 0x4300 테마 세션 응답(0x4301).
//! DiPO가 쓴 danpung-theme.{ready,reply,gate}를 읽기 전후로 같은 소유자·게이트인지 확인한다.
//! 패킷 바이트·자격 증명·수신자 식별은 기록하지 않는다. 기록은 숫자 한 줄(danpung-theme.req)뿐이다.
use super::{cf, sys};
use core::{
    ffi::{c_char, c_void},
    ptr,
};
use d_kitkat_rt::abi_generated::DIap2CtxV2;

use crate::iap2_gate::{fields, Reply, ReplyMode, MAX_REPLY};
const T_PACKET_CREATE: usize = 0;
const T_PACKET_DESTROY: usize = 1;
const T_SESSION_MALLOC: usize = 2;
const T_SEND_PACKET: usize = 3;
pub(super) const T_WIRELESS_ROWS: usize = 6;
pub(super) const WIRELESS_BYTES: usize = core::mem::size_of::<[Param; 4]>();
const T_SET_FEATURE: usize = 8;
const T_LANE_GUIDANCE_ORIG: usize = 9;

#[repr(C)]
struct Param {
    used: u16,
    id: u16,
    kind: u16,
    reserved: u16,
    init: u32,
    length: u32,
    done: u32,
    children: u32,
}
const _: () = assert!(core::mem::size_of::<Param>() == 24);
const fn row(id: u16, kind: u16) -> Param {
    Param {
        used: 1,
        id,
        kind,
        reserved: 0,
        init: 0,
        length: 0,
        done: 0,
        children: 0,
    }
}
const WIRELESS_TEMPLATE: [Param; 6] = [
    row(0, 5),
    row(1, 10),
    row(2, 12),
    row(4, 12),
    row(5, 12),
    row(6, 10),
];
// OEM에 넘긴 사본은 OEM이 소유하며 Rust는 이후 내용을 읽지 않는다.
static mut WIRELESS: [Param; 6] = WIRELESS_TEMPLATE;
static PRESENT: u8 = 0;
static ASSET: &[u8; 20] = b"44C9FA31EC:985:19.0\0";

const FILES: &[u8] = b"/data/data/com.daudio.app.dipo/files";
const CONTROL: &[u8] = b"/data/nemesis/danpung-control";

fn path(dir: &[u8], name: &[u8]) -> Option<sys::Path> {
    sys::Path::join(dir, name)
}

fn read(dir: &[u8], name: &[u8], out: &mut [u8]) -> Option<usize> {
    let p = path(dir, name)?;
    p.read_small(out)
}

fn flag(name: &[u8]) -> bool {
    path(CONTROL, name).is_some_and(|p| p.open_read().is_ok())
}

fn number(bytes: &[u8], digits: usize) -> Option<u32> {
    if bytes.is_empty() || bytes.len() > digits {
        return None;
    }
    bytes.iter().try_fold(0u32, |acc, b| {
        b.is_ascii_digit().then(|| {
            acc.wrapping_mul(10)
                .wrapping_add(u32::from(b.wrapping_sub(b'0')))
        })
    })
}

pub(super) fn numbers<const N: usize>(row: &[u8], digits: usize) -> Option<[u32; N]> {
    let mut cols = row.strip_suffix(b"\n")?.split(|&b| b == b' ');
    let mut out = [0; N];
    for value in &mut out {
        *value = number(cols.next()?, digits)?;
    }
    cols.next().is_none().then_some(out)
}

fn monotonic_secs() -> u32 {
    let mut t = sys::Timespec { sec: 0, nsec: 0 };
    // SAFETY: this initialized timespec uses the API 19 native long layout.
    if unsafe { sys::clock_gettime(1, &mut t) } != 0 {
        return 0;
    }
    t.sec as u32
}

type FileId = (u64, u64);

#[derive(PartialEq, Eq)]
struct Markers {
    owner: u32,
    mode: ReplyMode,
    gate: [u32; 5],
    climate: FileId,
    theme: Option<FileId>,
    ready: FileId,
    gate_file: FileId,
    reply: FileId,
}

fn markers(now: u32) -> Option<Markers> {
    let identity = |dir, name| super::link::regular_identity(&path(dir, name)?).ok();
    let climate = identity(CONTROL, b"cpclimate.on")??;
    let theme = identity(CONTROL, b"cptheme.on")?;
    let ready = identity(FILES, b"danpung-theme.ready")??;
    let gate_file = identity(FILES, b"danpung-theme.gate")??;
    let reply = identity(FILES, b"danpung-theme.reply")??;
    let mut pid = [0u8; 16];
    let n = read(FILES, b"danpung-theme.ready", &mut pid)?;
    let pid = pid.get(..n)?;
    let pid = pid.strip_suffix(b"\n").unwrap_or(pid);
    if pid.starts_with(b"0") {
        return None;
    }
    let owner = number(pid, 7)?;
    // /proc/<pid>/cmdline can contain more arguments. Inspect only argv[0]
    // including its terminator, with one bounded open and no whole-file retry.
    let mut proc = [0u8; 16];
    let tail = b"/cmdline";
    let total = pid.len().checked_add(tail.len())?;
    for (dst, src) in proc.iter_mut().zip(pid.iter().chain(tail)) {
        *dst = *src;
    }
    let cmdline = path(b"/proc", proc.get(..total)?)?.open_read().ok()?;
    let expected = b"com.daudio.app.dipo\0";
    let mut name = [0u8; 20];
    if sys::read_prefix(&cmdline, &mut name)? != name.len() || &name != expected {
        return None;
    }
    drop(cmdline);
    let mut row = [0u8; 64];
    let n = read(FILES, b"danpung-theme.gate", &mut row)?;
    let gate = numbers::<5>(row.get(..n)?, 7)?;
    let mode = ReplyMode::from_gate(theme.is_some(), gate, now)?;
    Some(Markers {
        owner,
        mode,
        gate,
        climate,
        theme,
        ready,
        gate_file,
        reply,
    })
}

fn load_reply(reply: &mut Reply) -> Option<(usize, ReplyMode)> {
    let before = markers(monotonic_secs())?;
    let n = read(FILES, b"danpung-theme.reply", &mut reply.0)?;
    if !before.mode.accepts(reply.0.get(..n)?) || markers(monotonic_secs())? != before {
        return None;
    }
    Some((n, before.mode))
}

fn ready() -> Option<ReplyMode> {
    let mut reply = Reply::empty();
    load_reply(&mut reply).map(|(_, mode)| mode)
}

/// # Safety
/// The callback receives a bound iAP2 context for the duration of the call.
unsafe fn host<'a>(ctx: *const DIap2CtxV2) -> Option<&'a DIap2CtxV2> {
    if !ctx.is_aligned() {
        return None;
    }
    // SAFETY: only the current callback borrows the validated context.
    unsafe { ctx.as_ref() }
}

/// Feature 80은 Java CarPlay 훅만 켠다. OEM InitFeatures가 세션 목록을 다시 만드는 사이
/// 설정이나 준비된 응답이 철회됐을 수 있으므로 여기서 다시 확인한다.
pub unsafe extern "C" fn features(
    ctx: *const DIap2CtxV2,
    id: u16,
    kind: u16,
    key: *mut c_void,
) -> u32 {
    // SAFETY: the entry trampoline pins this context and provides the OEM key.
    let Some(c) = (unsafe { host(ctx) }) else {
        return 0;
    };
    if !key.is_null() && ready().is_none() {
        // SAFETY: T_SET_FEATURE is a validated executable row with this C ABI.
        unsafe {
            let set: unsafe extern "C" fn(*mut c_void, i32, i32) =
                core::mem::transmute::<usize, _>(cf::target(c.host.relative_table, T_SET_FEATURE));
            set(key, 80, 0);
        }
    }
    // SAFETY: forward the original arguments synchronously to the verified target.
    unsafe { (c.host.original_features)(id, kind, key) }
}

/// 원래 네 행이 모두 같을 때만 고정 확장을 쓴다. 예기치 못한 표 상태는 원래 표를 유지한다.
unsafe fn wireless_matches(c: &DIap2CtxV2) -> bool {
    // SAFETY: bind checked this entire data span. Param consists of four
    // u16s and four u32s with no padding. Compare the immutable template,
    // never the six-row table already handed to the OEM.
    unsafe {
        let stock = cf::target(c.host.relative_table, T_WIRELESS_ROWS) as *const u8;
        let template = WIRELESS_TEMPLATE;
        let expected = template.as_ptr().cast::<u8>();
        core::slice::from_raw_parts(stock, WIRELESS_BYTES)
            == core::slice::from_raw_parts(expected, WIRELESS_BYTES)
    }
}

pub unsafe extern "C" fn group(
    ctx: *const DIap2CtxV2,
    id: u16,
    kind: u16,
    count: *mut u32,
    key: *mut c_void,
    more: *mut i32,
) -> *const c_void {
    // SAFETY: only the trampoline's current context is used.
    let Some(c) = (unsafe { host(ctx) }) else {
        return ptr::null();
    };
    if id == 24
        && !count.is_null()
        && !more.is_null()
        && ready().is_some()
        // SAFETY: the bound table is immutable and contains all four OEM rows.
        && unsafe { wireless_matches(c) }
    {
        // SAFETY: the OEM supplies two writable response words. Do not form
        // references to the returned storage, which the OEM can mutate.
        unsafe {
            more.write_unaligned(0);
            count.write_unaligned(WIRELESS_TEMPLATE.len() as u32);
        }
        return ptr::addr_of_mut!(WIRELESS).cast();
    }
    // SAFETY: the original callback receives the untouched arguments.
    unsafe { (c.host.original_group)(id, kind, count, key, more) }
}

pub unsafe extern "C" fn value(
    ctx: *const DIap2CtxV2,
    id: u16,
    kind: u16,
    count: *mut u32,
    key: *mut c_void,
    more: *mut i32,
) -> *mut c_void {
    // SAFETY: only the trampoline's current context is used.
    let Some(c) = (unsafe { host(ctx) }) else {
        return ptr::null_mut();
    };
    // 원래 네 행은 이 id를 묻지 않는다. 이미 고른 표는 토글이 바뀌어도 끝까지 쓴다.
    if (id == 5 || id == 6) && !more.is_null() {
        // SAFETY: the OEM provides a writable result word and borrows static response data.
        unsafe { more.write_unaligned(0) };
        return if id == 5 {
            &PRESENT as *const u8
        } else {
            ASSET.as_ptr()
        }
        .cast_mut()
        .cast();
    }
    // SAFETY: forward the untouched arguments with the original ABI.
    unsafe { (c.host.original_value)(id, kind, count, key, more) }
}

#[derive(Clone, Copy, PartialEq, Eq)]
#[repr(u32)]
enum Note {
    Sent = 1,
    Parameters = 2,
    Reply = 3,
    Packet = 4,
    Memory = 5,
    Link = 6,
}

fn decimal(out: &mut [u8; 32], at: &mut usize, v: u32) {
    let mut digits = [0u8; 4];
    let mut n = v.min(9999);
    let mut count = 0usize;
    loop {
        if let Some(d) = digits.get_mut(count) {
            *d = b'0'.wrapping_add((n % 10) as u8);
        }
        count = count.wrapping_add(1);
        n /= 10;
        if n == 0 || count >= 4 {
            break;
        }
    }
    for i in (0..count).rev() {
        if let (Some(dst), Some(src)) = (out.get_mut(*at), digits.get(i)) {
            *dst = *src;
        }
        *at = at.wrapping_add(1);
    }
}

/// "1 rx tx last" 한 줄. 설정 표식이 없으면 아무것도 쓰지 않는다. 실패는 호출자에 전파하지 않는다.
fn note(outcome: Note) {
    if !flag(b"cpclimate.on") || !flag(b"cptheme.on") {
        return;
    }
    let mut old = [0u8; 18];
    let (rx, tx) = read(FILES, b"danpung-theme.req", &mut old)
        .and_then(|n| numbers::<4>(old.get(..n)?, 4))
        .and_then(|[v, rx, tx, _]| (v == 1).then_some((rx, tx)))
        .unwrap_or((0, 0));
    let rx = rx.saturating_add(1).min(9999);
    let tx = tx
        .saturating_add(u32::from(outcome == Note::Sent))
        .min(9999);
    let mut out = [0u8; 32];
    let mut at = 0usize;
    for (i, v) in [1, rx, tx, outcome as u32].into_iter().enumerate() {
        decimal(&mut out, &mut at, v);
        if let Some(b) = out.get_mut(at) {
            *b = if i == 3 { b'\n' } else { b' ' };
        }
        at = at.wrapping_add(1);
    }
    if let Some(row) = out.get(..at) {
        sys::replace(FILES, b"danpung-theme.req", b".danpung-theme.req.tmp", row);
    }
}

pub unsafe extern "C" fn theme_notify(
    ctx: *const DIap2CtxV2,
    link: u32,
    session: u32,
    params: *const u8,
    length: u32,
) -> u32 {
    // SAFETY: the request trampoline supplies the live host and a readable
    // parameter block. Do not form a slice for a null or oversize block.
    let Some(c) = (unsafe { host(ctx) }) else {
        return 0;
    };
    let len = length as usize;
    let valid = len == 0
        || (len <= MAX_REPLY && !params.is_null() && {
            // SAFETY: the OEM request owns all len bytes until this callback returns.
            fields(
                unsafe { core::slice::from_raw_parts(params, len) },
                |_, _| true,
            )
        });
    if !valid {
        note(Note::Parameters);
        return 0;
    }
    let mut reply = Reply::empty();
    let Some((n, ReplyMode::Ultra)) = load_reply(&mut reply) else {
        note(Note::Reply);
        return 0;
    };
    // SAFETY: the host has verified the packet ABI. The payload size came
    // from load_reply, and the reply stays live through the synchronous copy.
    note(unsafe { send_reply(c, link, session, reply, n) });
    0
}

unsafe fn send_reply(c: &DIap2CtxV2, link: u32, session: u32, reply: Reply, n: usize) -> Note {
    let table = c.host.relative_table;
    let Some(bytes) = reply.0.get(..n).filter(|data| !data.is_empty()) else {
        return Note::Reply;
    };
    type Create = unsafe extern "C" fn(u32, u32) -> *mut u32;
    type Destroy = unsafe extern "C" fn(*mut u32);
    type Alloc = unsafe extern "C" fn(u32, *const c_char, u32) -> *mut u8;
    type SendPacket = unsafe extern "C" fn(*mut u32) -> i32;
    // SAFETY: bind checked these four executable rows. All four functions
    // belong to the same pinned iAP2 module and use its packet allocator.
    let (create, destroy, malloc, send) = unsafe {
        (
            core::mem::transmute::<usize, Create>(cf::target(table, T_PACKET_CREATE)),
            core::mem::transmute::<usize, Destroy>(cf::target(table, T_PACKET_DESTROY)),
            core::mem::transmute::<usize, Alloc>(cf::target(table, T_SESSION_MALLOC)),
            core::mem::transmute::<usize, SendPacket>(cf::target(table, T_SEND_PACKET)),
        )
    };
    // SAFETY: the OEM owns the synchronous link and session arguments.
    let packet = unsafe { create(link, session) };
    if packet.is_null() {
        return Note::Packet;
    }
    // SAFETY: bytes.len() is positive and bounded by MAX_REPLY + 1.
    let payload = unsafe { malloc(bytes.len() as u32, c"danpung-theme".as_ptr(), 1) };
    if payload.is_null() {
        // SAFETY: creation succeeded and ownership has not been transferred.
        unsafe { destroy(packet) };
        return Note::Memory;
    }
    // SAFETY: the allocation does not alias our stack. Slots 1 and 2 of
    // the ARMv7 packet are the owned payload pointer and its byte length.
    unsafe {
        ptr::copy_nonoverlapping(bytes.as_ptr(), payload, bytes.len());
        packet.add(1).write(payload as u32);
        packet.add(2).write(bytes.len() as u32);
    }
    drop(reply);
    // SAFETY: on success the completion callback owns both objects. Zero
    // means rejection before the callback, so only then do we destroy them.
    unsafe {
        if send(packet) == 0 {
            destroy(packet);
            return Note::Link;
        }
    }
    Note::Sent
}

/// 트램펄린이 dp_validate_lane_guidance를 이미 통과시켰다. 원래 처리기로 넘긴다.
pub unsafe extern "C" fn lane_guidance(
    ctx: *const DIap2CtxV2,
    link: u32,
    session: u32,
    params: *const u8,
    length: i32,
) -> u32 {
    // SAFETY: the lane trampoline validated the input and holds the context
    // and bytes until the original synchronous callback returns.
    let Some(c) = (unsafe { host(ctx) }) else {
        return 0;
    };
    // SAFETY: T_LANE_GUIDANCE_ORIG was checked as executable at binding.
    unsafe {
        let original: unsafe extern "C" fn(u32, u32, *const u8, i32) -> u32 =
            core::mem::transmute::<usize, _>(cf::target(
                c.host.relative_table,
                T_LANE_GUIDANCE_ORIG,
            ));
        super::diag::lane_input(params, length);
        original(link, session, params, length)
    }
}
