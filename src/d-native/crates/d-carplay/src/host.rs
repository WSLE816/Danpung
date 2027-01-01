// SPDX-License-Identifier: GPL-3.0-or-later
//! Linux 64비트 C 시험 경계. 세션 소유권과 버퍼 수명은 d_carplay_host.h에 정의한다.
use crate::policy::Mode;
use crate::{
    appearance::{Appearance, CarNightTracker, Published, WireSource},
    display,
    iap2_theme::{RequestOutcome, ThemeFiles},
    link_v2::{EndCause, LinkInput, RequestFamily},
    link_worker::LinkWorker,
    policy::{Policy, SessionLatch},
    policy_mailbox::{session_policy, PolicyMailbox, PublishError, ReadError},
};
use core::{alloc::Layout, ptr, slice};
use d_danpung_cp::Catalog;
use dcp_geometry::{Millimeters, Pixels};
use std::{alloc::alloc, boxed::Box, fs::OpenOptions, io::Read, os::unix::fs::OpenOptionsExt, path::{Path, PathBuf}};

pub struct Session {
    latch: SessionLatch,
    wireless: bool,
    policy: Option<Policy>,
    appearance: Appearance,
    directory: Option<PathBuf>,
    car_night: CarNightTracker,
    wire_source: WireSource,
}

fn allocate<T>(value: T) -> *mut T {
    let layout = Layout::new::<T>();
    if layout.size() == 0 { return ptr::null_mut(); }
    // SAFETY: this non-zero layout matches Box<T>, used on the release path.
    let ptr = unsafe { alloc(layout) }.cast::<T>();
    if !ptr.is_null() {
        // SAFETY: the allocation has the alignment and exact size of T.
        unsafe { ptr.write(value) };
    }
    ptr
}

unsafe fn input<'a>(ptr: *const u8, len: usize, limit: usize) -> Option<&'a [u8]> {
    if len > limit || len > isize::MAX as usize || ptr.is_null() {
        return None;
    }
    // SAFETY: the host lends a single initialized buffer for the call.
    Some(unsafe { slice::from_raw_parts(ptr, len) })
}

#[no_mangle]
pub extern "C" fn dcp_host_new() -> *mut Session {
    allocate(Session {
        latch: SessionLatch::new(),
        wireless: false,
        policy: None,
        appearance: Appearance::default(),
        directory: None,
        car_night: CarNightTracker::new(),
        wire_source: WireSource::new(),
    })
}

#[no_mangle]
pub unsafe extern "C" fn dcp_host_free(session: *mut Session) {
    if !session.is_null() {
        // SAFETY: the host returns the sole live allocation from allocate exactly once.
        unsafe { drop(Box::from_raw(session)) };
    }
}

#[no_mangle]
pub unsafe extern "C" fn dcp_host_info(
    session: *mut Session,
    frame: *const u8,
    len: usize,
    wireless: i32,
    ready: i32,
) -> i32 {
    // SAFETY: the host exclusively lends the session and a distinct read-only frame.
    let (Some(s), Some(frame)) = (unsafe { (session.as_mut(), input(frame, len, 512)) }) else {
        return -1;
    };
    if !matches!(wireless, 0 | 1) || !matches!(ready, 0 | 1) {
        return -1;
    }
    let Ok((policy, path)) = Policy::parse(frame) else {
        return -1;
    };
    s.directory = (!path.is_empty()).then(|| PathBuf::from(path));
    s.enter(policy, wireless == 1, ready == 1) as i32
}

impl Session {
    fn enter(&mut self, policy: Policy, wireless: bool, ready: bool) -> Mode {
        let mode = self.latch.on_info(&policy, wireless, ready);
        self.wireless = wireless;
        self.policy = Some(policy);
        self.update_appearance();
        if policy.ui_sync_event == 1 && self.latch.accepts_port(7135) {
            self.appearance.stream_opened(3, true);
        }
        mode
    }

    fn published(&self) -> Option<Published> {
        let file = self.directory.as_ref()?.join("danpung-theme.appearance");
        let file = OpenOptions::new().read(true).custom_flags(0o400000 | 0o4000).open(file).ok()?;
        if !file.metadata().ok()?.is_file() { return None; }
        let mut row = std::vec::Vec::new();
        file.take(33).read_to_end(&mut row).ok()?;
        if row.len() > 32 { return None; }
        crate::appearance::published(&row, std::process::id())
    }

    fn update_appearance(&mut self) {
        let display = self.policy.map(|p| self.latch.display_policy(p));
        self.car_night.on_policy(display);
        let published = self.published();
        let (night, setting) = display
            .map_or((-1, 1), |p| self.wire_source.resolve(&p, self.car_night.current(), published));
        self.appearance.configure_policy_targets(
            display.as_ref(),
            self.latch.mode(),
            self.wireless,
            night,
            setting,
            self.latch.center_map_setting(),
        );
    }

    #[cfg(test)]
    fn night_changed(&mut self, night: i8) {
        self.car_night.on_night_callback(self.policy, night);
        self.update_appearance();
    }
}

#[no_mangle]
pub extern "C" fn dcp_policy_new() -> *mut PolicyMailbox {
    allocate(PolicyMailbox::default())
}

#[no_mangle]
pub unsafe extern "C" fn dcp_policy_free(mailbox: *mut PolicyMailbox) {
    if !mailbox.is_null() {
        // SAFETY: the host returns the sole live allocation from allocate exactly once.
        unsafe { drop(Box::from_raw(mailbox)) };
    }
}

#[no_mangle]
pub unsafe extern "C" fn dcp_policy_sync(
    mailbox: *const PolicyMailbox,
    bytes: *const u8,
    len: usize,
) -> i32 {
    // SAFETY: the shared mailbox and independent input are live through publish.
    let (Some(mailbox), Some(frame)) = (unsafe { (mailbox.as_ref(), input(bytes, len, 512)) }) else {
        return -1;
    };
    match mailbox.publish(frame) {
        Ok(()) => 0,
        Err(PublishError::Invalid(_)) => -1,
        Err(PublishError::Busy) => -2,
    }
}

#[no_mangle]
pub unsafe extern "C" fn dcp_host_info_from(
    session: *mut Session,
    mailbox: *const PolicyMailbox,
    wireless: i32,
    ready: i32,
) -> i32 {
    // SAFETY: the mutable session and read-only policy handle are distinct.
    let (Some(s), Some(mailbox)) = (unsafe { (session.as_mut(), mailbox.as_ref()) }) else {
        return -1;
    };
    if !matches!(wireless, 0 | 1) || !matches!(ready, 0 | 1) {
        return -1;
    }
    let snapshot = mailbox.latest();
    if let Ok(frame) = &snapshot {
        let Ok((policy, path)) = frame.policy() else { return -1; };
        s.directory = (!path.is_empty()).then(|| PathBuf::from(path));
        return s.enter(policy, wireless == 1, ready == 1) as i32;
    }
    if matches!(snapshot, Err(ReadError::Busy)) {
        return s.latch.mode() as i32;
    }
    // 입구에서 준비되지 않은 세션은 나중에 설정이 도착해도 중간 승격하지 않는다.
    s.latch.revoke_at_info();
    s.update_appearance();
    Mode::S0 as i32
}

#[no_mangle]
pub unsafe extern "C" fn dcp_host_setup(session: *mut Session, offer: i32) -> i32 {
    // SAFETY: the host lends a unique live session for this call.
    let Some(s) = (unsafe { session.as_mut() }) else { return -2 };
    setup(s, offer)
}

fn setup(s: &mut Session, offer: i32) -> i32 {
    let bits = match offer {
        -1 => None,
        0..=15 => Some(offer as u8),
        _ => return -2,
    };
    let approved = s.latch.on_setup(s.policy.as_ref(), true, bits);
    s.update_appearance();
    approved.map_or(-1, i32::from)
}

#[no_mangle]
pub unsafe extern "C" fn dcp_host_setup_from(session: *mut Session, mailbox: *const PolicyMailbox, offer: i32) -> i32 {
    // SAFETY: the mutable session and read-only policy handle are distinct.
    let (Some(s), Some(m)) = (unsafe { (session.as_mut(), mailbox.as_ref()) }) else { return -2 };
    s.policy = session_policy(m.policy(), s.policy);
    setup(s, offer)
}

#[no_mangle]
pub unsafe extern "C" fn dcp_host_session_caps(session: *const Session) -> i32 {
    // SAFETY: the host lends live read-only session state.
    unsafe { session.as_ref() }.and_then(|s| s.latch.caps()).unwrap_or(-1)
}

#[no_mangle]
pub unsafe extern "C" fn dcp_host_accepts_port(session: *const Session, port: u16) -> i32 {
    // SAFETY: no mutable session calls may overlap this read.
    unsafe { session.as_ref() }.map_or(-1, |s| i32::from(s.latch.accepts_port(port)))
}

#[no_mangle]
pub unsafe extern "C" fn dcp_host_catalog(
    session: *const Session,
    out: *mut u8,
    capacity: usize,
) -> i32 {
    // SAFETY: read-only borrow of the session until return.
    let Some(s) = (unsafe { session.as_ref() }) else { return -1 };
    let catalog = match s.latch.mode() {
        Mode::S0 => return 0,
        Mode::S1 => Catalog::Standard,
        Mode::S2 => Catalog::Ultra,
    };
    let Some(caps) = s.latch.caps() else { return -1 };
    let needed = catalog.wire_len();
    if out.is_null() && capacity == 0 {
        return needed as i32;
    }
    if out.is_null() || capacity < needed {
        return -1;
    }
    // SAFETY: the independent C output may be uninitialized. Initialize
    // exactly the checked prefix before constructing a mutable Rust slice.
    let bytes = unsafe {
        out.write_bytes(0, needed);
        slice::from_raw_parts_mut(out, needed)
    };
    let Ok(mut scratch) = d_kitkat_rt::FallibleVec::try_zeroed(catalog.scratch_len()) else { return -1 };
    catalog.write_compact(caps, bytes, &mut scratch).map_or(-1, |n| n as i32)
}

#[no_mangle]
pub unsafe extern "C" fn dcp_host_stream_opened(session: *mut Session, port: u16) -> i32 {
    // SAFETY: the host lends a unique live session for this call.
    let Some(s) = (unsafe { session.as_mut() }) else { return -1 };
    if !s.latch.accepts_port(port) {
        return 0;
    }
    match port {
        7135 => s.appearance.stream_opened(3, true),
        7130 => s.appearance.stream_opened(0, s.latch.accepts_port(7135)),
        _ => (),
    }
    1
}

#[repr(C)]
pub struct Dimensions {
    width: i32,
    height: i32,
}

#[no_mangle]
pub unsafe extern "C" fn dcp_host_display_overlay(
    session: *const Session,
    stock: *const u8,
    len: usize,
    maximum: Dimensions,
    out: *mut u8,
    capacity: usize,
) -> i32 {
    // SAFETY: read-only borrow of the session until return.
    let Some(s) = (unsafe { session.as_ref() }) else { return -1 };
    if s.latch.mode() == Mode::S0 {
        return 0;
    }
    // SAFETY: the host lends this stock payload, distinct from the output buffer.
    let (Some(p), Some(bytes)) = (unsafe { (s.policy, input(stock, len, dcp_bplist::MAX_PAYLOAD_BYTES)) })
    else {
        return -1;
    };
    let max = Pixels {
        width: maximum.width,
        height: maximum.height,
    };
    let mut source = s.wire_source;
    let p = s.latch.display_policy(p);
    let mut tracker = s.car_night;
    tracker.on_policy(Some(p));
    let appearance = source.resolve(&p, tracker.current(), s.published());
    let Ok(Some(overlay)) = display::overlay_with_profile(
        s.latch.mode(),
        &p,
        bytes,
        max,
        s.latch.features(),
        Some(appearance),
        s.latch.diag_profile(),
    ) else {
        return -1;
    };
    let Ok(length) = i32::try_from(overlay.len()) else {
        return -1;
    };
    if out.is_null() && capacity == 0 {
        return length;
    }
    if out.is_null() || capacity < overlay.len() {
        return -1;
    }
    // SAFETY: the caller owns capacity writable bytes disjoint from the new overlay.
    unsafe { ptr::copy_nonoverlapping(overlay.as_ptr(), out, overlay.len()) };
    length
}

unsafe fn directory<'a>(path: *const u8, len: usize) -> Option<&'a Path> {
    // SAFETY: the caller supplies a directory buffer live for this borrow.
    let name = core::str::from_utf8(unsafe { input(path, len, 4096) }?).ok()?;
    Some(Path::new(name))
}

#[no_mangle]
pub unsafe extern "C" fn dcp_theme_open(
    files: *const u8,
    files_len: usize,
    control: *const u8,
    control_len: usize,
) -> *mut ThemeFiles {
    // SAFETY: both bounded directory inputs are borrowed only until open returns.
    let (Some(files), Some(control)) =
        (unsafe { (directory(files, files_len), directory(control, control_len)) })
    else {
        return ptr::null_mut();
    };
    ThemeFiles::open(files, control).map_or(ptr::null_mut(), allocate)
}

#[no_mangle]
pub unsafe extern "C" fn dcp_theme_validate(
    theme: *const ThemeFiles,
    params: *const u8,
    len: usize,
    monotonic_secs: u32,
) -> i32 {
    // SAFETY: the theme handle remains live for this operation.
    let Some(t) = (unsafe { theme.as_ref() }) else { return -1 };
    let params = if len == 0 {
        &[]
    // SAFETY: a nonempty parameter block contains len readable bytes.
    } else if let Some(p) = unsafe { input(params, len, 512) } {
        p
    } else {
        return -1;
    };
    t.validate(params, monotonic_secs).map_or(-1, |n| n as i32)
}

#[no_mangle]
pub unsafe extern "C" fn dcp_theme_note(theme: *const ThemeFiles, outcome: i32) -> i32 {
    // SAFETY: the theme handle remains live for this operation.
    let Some(t) = (unsafe { theme.as_ref() }) else { return -1 };
    let kind = match outcome {
        1 => RequestOutcome::Sent,
        2 => RequestOutcome::Parameters,
        3 => RequestOutcome::Reply,
        4 => RequestOutcome::Packet,
        5 => RequestOutcome::Memory,
        6 => RequestOutcome::Link,
        _ => return -1,
    };
    t.note(kind).map_or(-1, |()| 0)
}

#[no_mangle]
pub unsafe extern "C" fn dcp_theme_close(theme: *mut ThemeFiles) {
    if !theme.is_null() {
        // SAFETY: the host returns the sole live allocation from allocate exactly once.
        unsafe { drop(Box::from_raw(theme)) };
    }
}

#[no_mangle]
pub unsafe extern "C" fn dcp_host_ax1_physical(
    session: *const Session,
    current: Dimensions,
    maximum: Dimensions,
    stock_mm: Dimensions,
    display_mm: *mut Dimensions,
    panel_mm: *mut Dimensions,
) -> i32 {
    // SAFETY: read-only borrow of the session until return.
    let Some(s) = (unsafe { session.as_ref() }) else { return -1 };
    let Some(p) = s.policy else { return -1 };
    if display_mm.is_null() || panel_mm.is_null() {
        return -1;
    }
    let result = p.ax1_physical(
        s.latch.mode(),
        Pixels {
            width: current.width,
            height: current.height,
        },
        Pixels {
            width: maximum.width,
            height: maximum.height,
        },
        Millimeters {
            width: stock_mm.width,
            height: stock_mm.height,
        },
    );
    match result {
        Ok(Some(mm)) => {
            // SAFETY: the caller supplies two independent writable outputs.
            // Neither is read before writing its complete representation.
            unsafe {
                display_mm.write(Dimensions { width: mm.width, height: mm.height });
                panel_mm.write(Dimensions { width: mm.width, height: mm.height });
            }
            1
        }
        Ok(None) => 0,
        Err(_) => -1,
    }
}

#[no_mangle]
pub unsafe extern "C" fn dcp_host_appearance_tick(
    session: *mut Session,
    foreground: i32,
    tickets: *mut [u32; 4],
) -> i32 {
    if tickets.is_null() || !matches!(foreground, 0 | 1) { return -1; }
    // SAFETY: the session is uniquely borrowed; ticket storage is output-only.
    let Some(s) = (unsafe { session.as_mut() }) else { return -1 };
    s.update_appearance();
    let out = s.appearance.tick(foreground == 1);
    // SAFETY: the caller provides space for four words, possibly uninitialized.
    unsafe { tickets.write(out) };
    out.iter().filter(|&&t| t != 0).count() as i32
}

#[no_mangle]
pub unsafe extern "C" fn dcp_host_appearance_dispatch(
    session: *mut Session, foreground: i32, tickets: *mut [u32; 4]
) -> i32 {
    // SAFETY: dispatch takes a live session and the four initialized tickets from tick.
    let (Some(s), Some(tickets)) = (unsafe { (session.as_mut(), tickets.as_mut()) }) else { return -1 };
    if !matches!(foreground, 0 | 1) { return -1; }
    s.update_appearance();
    *tickets = s.appearance.dispatch(*tickets, foreground == 1);
    tickets.iter().filter(|&&ticket| ticket != 0).count() as i32
}

#[no_mangle]
pub unsafe extern "C" fn dcp_host_appearance_complete(
    session: *mut Session,
    ticket: u32,
    status: i32,
    http: u32,
) {
    // SAFETY: completion has exclusive access to this live session.
    if let Some(s) = unsafe { session.as_mut() } {
        s.appearance.complete(ticket, status, http);
    }
}

#[no_mangle]
pub unsafe extern "C" fn dcp_link_start(
    dir: *const u8,
    len: usize,
    generation: i32,
) -> *mut LinkWorker {
    // SAFETY: the supplied directory bytes are borrowed for this call.
    let Some(bytes) = (unsafe { input(dir, len, 4096) }) else {
        return ptr::null_mut();
    };
    let Ok(dir) = core::str::from_utf8(bytes) else {
        return ptr::null_mut();
    };
    LinkWorker::start(Path::new(dir), generation).map_or(ptr::null_mut(), allocate)
}

#[repr(C)]
pub struct LinkEvent {
    kind: u32,
    at_ms: u32,
    a: i32,
    b: i32,
    c: i32,
    d: i32,
}

impl LinkEvent {
    fn decode(&self) -> Option<LinkInput> {
        Some(match self.kind {
            1 => LinkInput::MainAudio,
            2 => LinkInput::Frame,
            3 if (1..=3).contains(&self.a) => LinkInput::Keepalive {
                profile: self.a as u8,
                error: self.b,
            },
            4 if matches!(self.a, 0 | 1) => LinkInput::LowPower(self.a == 1),
            5 if (1..=5).contains(&self.a) => LinkInput::Screen {
                phase: self.a as u8,
                expected: self.b.try_into().ok()?,
                received: self.c.try_into().ok()?,
                error: self.d,
            },
            6 if (1..=4).contains(&self.a) => LinkInput::Grace(self.a as u8),
            7 => LinkInput::End {
                cause: match self.a {
                    1 => EndCause::Disconnect,
                    2 => EndCause::SessionDied,
                    3 => EndCause::WholeTeardown,
                    4 => EndCause::StreamTeardown,
                    _ => return None,
                },
                error: self.b,
            },
            _ => return None,
        })
    }
}

#[no_mangle]
pub unsafe extern "C" fn dcp_link_event(worker: *const LinkWorker, event: *const LinkEvent) -> i32 {
    // SAFETY: the worker and initialized event remain live during submission.
    let (Some(w), Some(ev)) = (unsafe { (worker.as_ref(), event.as_ref()) }) else {
        return -1;
    };
    ev.decode()
        .map_or(-1, |value| i32::from(w.submit(value, ev.at_ms)))
}

#[no_mangle]
pub unsafe extern "C" fn dcp_link_request(
    worker: *const LinkWorker,
    protocol: *const u8,
    len: usize,
    at_ms: u32,
) -> i32 {
    // SAFETY: worker and protocol are borrowed only for request decoding.
    let (Some(w), Some(bytes)) = (unsafe { (worker.as_ref(), input(protocol, len, 8)) }) else {
        return -1;
    };
    RequestFamily::parse(bytes).map_or(-1, |f| i32::from(w.submit(LinkInput::Request(f), at_ms)))
}

#[no_mangle]
pub unsafe extern "C" fn dcp_link_finish(worker: *mut LinkWorker, drops: *mut u32) -> i32 {
    if worker.is_null() || drops.is_null() {
        return -1;
    }
    // SAFETY: finalization takes the unique allocation back from the caller.
    let worker = unsafe { *Box::from_raw(worker) };
    // SAFETY: the independent destination is a writable u32, even on shutdown error.
    unsafe { drops.write(worker.drops()) };
    worker.shutdown().map_or(-1, |()| 0)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::policy::{BENCH_WIRE_SHIFT, FLAG_SYNC_MAIN_MAP};
    use dcp_bplist::{decode, encode, Decoded, Value};
    use std::fs;

    fn make_frame(mode: u8, appearance_byte: u8, car_night: i8, flags: u16, dir: &str) -> std::vec::Vec<u8> {
        let dir_bytes = dir.as_bytes();
        let mut frame = std::vec::Vec::with_capacity(24usize.saturating_add(dir_bytes.len()));
        frame.extend_from_slice(&0x4443_5032u32.to_le_bytes());
        frame.push(2); // version
        frame.push(mode);
        frame.push(appearance_byte);
        frame.push(car_night as u8);
        frame.extend_from_slice(&0i32.to_le_bytes()); // caps_mask
        frame.extend_from_slice(&1920u16.to_le_bytes());
        frame.extend_from_slice(&flags.to_le_bytes());
        frame.extend_from_slice(&0u16.to_le_bytes());
        frame.extend_from_slice(&0u16.to_le_bytes());
        frame.push(0); // ui_sync_event
        frame.push(255); // phone_ui_pref = -1
        frame.extend_from_slice(&(dir_bytes.len() as u16).to_le_bytes());
        frame.extend_from_slice(dir_bytes);
        frame
    }

    fn stock_info() -> Result<d_kitkat_rt::FallibleVec<u8>, &'static str> {
        let main = [
            ("uuid", Value::Ascii("Stock-Main")),
            ("widthPixels", Value::Unsigned(1920)),
            ("heightPixels", Value::Unsigned(720)),
            ("widthPhysical", Value::Unsigned(292)),
            ("heightPhysical", Value::Unsigned(110)),
            ("features", Value::Unsigned(8)),
        ];
        let displays = [Value::Dict(&main)];
        encode(&Value::Dict(&[("displays", Value::Array(&displays))])).map_err(|_| "encode stock displays")
    }

    fn decode_overlay(session: &Session, stock: &[u8]) -> std::vec::Vec<u8> {
        let mut out = std::vec![0u8; 8192];
        let max = Dimensions { width: 1920, height: 720 };
        let len = unsafe {
            dcp_host_display_overlay(session, stock.as_ptr(), stock.len(), max, out.as_mut_ptr(), out.len())
        };
        assert!(len > 0, "overlay failed: {len}");
        out.truncate(len as usize);
        out
    }

    #[test]
    fn host_outputs_can_be_fresh_uninitialized_c_storage() {
        use core::mem::MaybeUninit;
        let session = dcp_host_new();
        assert!(!session.is_null());
        let frame = make_frame(2, 0, 1, (1 << 1) | (1 << 2) | FLAG_SYNC_MAIN_MAP, "");
        let mut tickets = MaybeUninit::<[u32; 4]>::uninit();
        // SAFETY: a live, unique session, disjoint host buffers and a single free.
        unsafe {
            let count = dcp_host_appearance_tick(session, 1, tickets.as_mut_ptr());
            let initialized = tickets.assume_init();
            assert_eq!(initialized.iter().filter(|&&v| v != 0).count() as i32, count);
            assert_eq!(dcp_host_info(session, frame.as_ptr(), frame.len(), 1, 1), 2);
            let needed = dcp_host_catalog(session, ptr::null_mut(), 0);
            assert!(needed > 0);
            let mut space = std::vec![MaybeUninit::<u8>::uninit(); needed as usize + 1];
            let dest = space.as_mut_ptr().cast::<u8>();
            dest.add(needed as usize).write(0xa5);
            assert_eq!(dcp_host_catalog(session, dest, needed as usize - 1), -1);
            let n = dcp_host_catalog(session, dest, needed as usize);
            assert!(n > 0 && n <= needed);
            assert_eq!(dest.add(needed as usize).read(), 0xa5);
            assert_eq!(slice::from_raw_parts(dest, 8), b"bplist00");
            dcp_host_free(session);
        }
    }

    #[test]
    fn host_p0_s2_auto_bench_zero_cleared_and_deleted_reverts_info_and_uisync_to_user() -> Result<(), &'static str> {
        let dir = std::env::temp_dir().join(std::format!("dcp-host-p0-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).map_err(|_| "create appearance directory")?;
        let dir_str = dir.to_str().ok_or("non-UTF8 appearance directory")?;
        let appear_file = dir.join("danpung-theme.appearance");
        let stock = stock_info()?;
        let flags = (1 << 1) | (1 << 2) | FLAG_SYNC_MAIN_MAP;

        let s = dcp_host_new();
        assert!(!s.is_null());
        unsafe {
            // 1. S2 auto with bench override 0 published in both DCP2 and appearance file.
            fs::write(&appear_file, std::format!("3 {} 1 0 0\n", std::process::id()))
                .map_err(|_| "write appearance")?;
            let f_bench = make_frame(2, 1 << BENCH_WIRE_SHIFT, 1, flags, dir_str);
            assert_eq!(dcp_host_info(s, f_bench.as_ptr(), f_bench.len(), 1, 1), 2);
            assert_eq!(dcp_host_setup(s, 15), 15);
            let mut tickets = [0u32; 4];
            assert_eq!(dcp_host_appearance_tick(s, 1, &mut tickets), 4);
            for t in tickets {
                assert_eq!((t >> 3) & 3, 0, "bench=0 must emit setting=0");
                dcp_host_appearance_complete(s, t, 0, 200);
            }

            // 2. Bench override cleared and appearance file deleted (sensor unknown).
            fs::remove_file(&appear_file).map_err(|_| "remove appearance")?;
            let f_clear = make_frame(2, 0, 1, flags, dir_str);
            assert_eq!(dcp_host_info(s, f_clear.as_ptr(), f_clear.len(), 1, 1), 2);

            // 3. /info overlay MUST carry setting=1 on both Center and Cluster displays.
            let overlay_bytes = decode_overlay(&*s, &stock);
            let patch = decode(&overlay_bytes).map_err(|_| "decode display overlay")?;
            let Some(Decoded::Array(displays)) = patch.get("displays") else {
                return Err("missing displays");
            };
            assert_eq!(displays.len(), 2);
            for d in displays.as_slice() {
                assert!(matches!(d.get("uiAppearanceSetting"), Some(Decoded::Unsigned(1))));
                assert!(matches!(d.get("mapAppearanceSetting"), Some(Decoded::Unsigned(1))));
            }

            // 4. Policy change / uiSync resync tickets MUST also emit setting=1 (never stale 0).
            assert_eq!(dcp_host_appearance_tick(s, 1, &mut tickets), 4);
            for t in tickets {
                assert_eq!(((t >> 2) & 1, (t >> 3) & 3), (1, 1));
                dcp_host_appearance_complete(s, t, 0, 200);
            }
            assert_eq!(dcp_host_stream_opened(s, 7135), 1);
            assert_eq!(dcp_host_appearance_tick(s, 1, &mut tickets), 0);
            assert_eq!(dcp_host_appearance_tick(s, 1, &mut tickets), 4);
            for t in tickets {
                assert_eq!(((t >> 2) & 1, (t >> 3) & 3), (1, 1));
                dcp_host_appearance_complete(s, t, 0, 200);
            }
            dcp_host_free(s);
        }
        fs::remove_dir(&dir).map_err(|_| "remove appearance directory")
    }

    #[test]
    fn host_p1_1_light_to_auto_callback_before_policy_converges_all_three_channels_to_night() -> Result<(), &'static str> {
        let stock = stock_info()?;
        let flags = (1 << 1) | (1 << 2) | FLAG_SYNC_MAIN_MAP;
        let f_auto_day = make_frame(2, 0, 0, flags, "");
        let f_light = make_frame(2, 1, 0, flags, "");
        let f_auto_night = make_frame(2, 0, 1, flags, "");

        let s = dcp_host_new();
        assert!(!s.is_null());
        unsafe {
            // 1. Start in S2 auto (day): raw_car_night = 0.
            assert_eq!(dcp_host_info(s, f_auto_day.as_ptr(), f_auto_day.len(), 1, 1), 2);
            assert_eq!(dcp_host_setup(s, 15), 15);
            (*s).night_changed(0);
            let mut tickets = [0u32; 4];
            assert_eq!(dcp_host_appearance_tick(s, 1, &mut tickets), 4);
            for t in tickets {
                assert_eq!((t >> 2) & 1, 0);
                dcp_host_appearance_complete(s, t, 0, 200);
            }

            // 2. Switch to light; car enters tunnel (forced light still passes 0).
            assert_eq!(dcp_host_info(s, f_light.as_ptr(), f_light.len(), 1, 1), 2);
            (*s).night_changed(0);

            // 3. Switch light -> auto: SetNightMode(1) arrives FIRST (channel 1: OEM gets night=1),
            //    while native policy is still light!
            (*s).night_changed(1);

            // 4. Policy DCP2(auto, car_night=1) arrives SECOND, with NO subsequent sensor event.
            assert_eq!(dcp_host_info(s, f_auto_night.as_ptr(), f_auto_night.len(), 1, 1), 2);

            // Channel 2: /info overlay MUST report nightMode=true and mode=1 on Center + Cluster.
            let overlay_bytes = decode_overlay(&*s, &stock);
            let patch = decode(&overlay_bytes).map_err(|_| "decode display overlay")?;
            assert!(matches!(patch.get("nightMode"), Some(Decoded::Bool(true))));
            let Some(Decoded::Array(displays)) = patch.get("displays") else {
                return Err("missing displays");
            };
            assert_eq!(displays.len(), 2);
            for d in displays.as_slice() {
                assert!(matches!(d.get("uiAppearanceMode"), Some(Decoded::Unsigned(1))));
                assert!(matches!(d.get("mapAppearanceMode"), Some(Decoded::Unsigned(1))));
                assert!(matches!(d.get("uiAppearanceSetting"), Some(Decoded::Unsigned(1))));
                assert!(matches!(d.get("mapAppearanceSetting"), Some(Decoded::Unsigned(1))));
            }

            // Channel 3: UpdateUIAppearance tickets MUST converge to night=1, setting=1 on all 4 targets.
            assert_eq!(dcp_host_appearance_tick(s, 1, &mut tickets), 4);
            for t in tickets {
                assert_ne!(t, 0);
                assert_eq!(((t >> 2) & 1, (t >> 3) & 3), (1, 1));
                dcp_host_appearance_complete(s, t, 0, 200);
            }
            dcp_host_free(s);
        }
        Ok(())
    }
}
