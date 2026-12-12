// SPDX-License-Identifier: GPL-3.0-or-later
// Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI)
//! 포트 7135 `UiSync` 프로토콜 상태기(`UiSync.java` / LIVI `ui_sync.rs` 1:1 무할당 구현).

use crate::{
    bplist::{
        self, BplistDoc, BplistEncode, BplistError, BplistStr, BplistValue, ObjRef,
        DEFAULT_BUDGET_BYTES,
    },
    opack::{self, OpackError},
};
use core::sync::atomic::{AtomicU32, Ordering};

pub const RESET: u64 = 0;
pub const RESET_COMPLETE: u64 = 1;
pub const COMMAND: u64 = 2;
pub const COMMAND_ACK: u64 = 3;
pub const VERSION: u64 = 2;

/// `cpuisync v=2` `pkg=` 코드: 0=reset, 1=rcomp, 2=ack, 3=cmd.
pub const DIAG_PKG_RESET: u8 = 0;
pub const DIAG_PKG_RCOMP: u8 = 1;
pub const DIAG_PKG_ACK: u8 = 2;
pub const DIAG_PKG_CMD: u8 = 3;

const KNOWN_CMD_KEYS: [(&str, u32); 16] = [
    ("preference", 1 << 0),
    ("uiAppearance", 1 << 1),
    ("appearance", 1 << 2),
    ("mapAppearance", 1 << 3),
    ("allow", 1 << 4),
    ("tokenID", 1 << 5),
    ("uiAppearanceMode", 1 << 6),
    ("mapAppearanceMode", 1 << 7),
    ("uiAppearanceSetting", 1 << 8),
    ("mapAppearanceSetting", 1 << 9),
    ("appearanceMode", 1 << 10),
    ("appearanceSetting", 1 << 11),
    ("style", 1 << 12),
    ("theme", 1 << 13),
    ("displayUUID", 1 << 14),
    ("mode", 1 << 15),
];

static DIAG_SEQ: AtomicU32 = AtomicU32::new(0);

fn next_diag_seq() -> u32 {
    loop {
        let cur = DIAG_SEQ.load(Ordering::Relaxed);
        let next = if cur >= 999_999 { 1 } else { cur.wrapping_add(1) };
        if DIAG_SEQ
            .compare_exchange_weak(cur, next, Ordering::Relaxed, Ordering::Relaxed)
            .is_ok()
        {
            return next;
        }
    }
}

#[must_use]
pub const fn diag_pkg_code(wire_type: u64) -> Option<u8> {
    match wire_type {
        RESET => Some(DIAG_PKG_RESET),
        RESET_COMPLETE => Some(DIAG_PKG_RCOMP),
        COMMAND_ACK => Some(DIAG_PKG_ACK),
        COMMAND => Some(DIAG_PKG_CMD),
        _ => None,
    }
}

/// Zero-PII `cpuisync v=2` 진단 레코드(스택 고정 포맷, 할당·패닉 없음).
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct UiSyncDiagRow {
    pub seq: u32,
    pub dir: u8,
    pub pkg: u8,
    pub cmd: i16,
    pub ui: i8,
    pub map: i8,
    pub pref: i8,
    pub keys: u32,
    pub unk: u8,
}

impl UiSyncDiagRow {
    #[allow(clippy::too_many_arguments)]
    #[must_use]
    pub const fn new(dir: u8, pkg: u8, cmd: i16, ui: i8, map: i8, pref: i8, keys: u32, unk: u8) -> Self {
        Self {
            seq: 0,
            dir: if dir == 0 { 0 } else { 1 },
            pkg: if pkg <= 3 { pkg } else { 3 },
            cmd: if cmd < -1 { -1 } else if cmd > 255 { 255 } else { cmd },
            ui: if ui < -1 { -1 } else if ui > 99 { 99 } else { ui },
            map: if map < -1 { -1 } else if map > 99 { 99 } else { map },
            pref: if pref < -1 { -1 } else if pref > 99 { 99 } else { pref },
            keys,
            unk: if unk > 99 { 99 } else { unk },
        }
    }

    /// `out`에 NUL 종료 `cpuisync v=2 ...` ASCII 문자열을 기록하고 NUL 제외 길이를 반환한다.
    pub fn format(&self, out: &mut [u8; 160]) -> usize {
        struct Buf<'a> {
            dst: &'a mut [u8; 160],
            len: usize,
        }
        impl Buf<'_> {
            fn push(&mut self, part: &[u8]) {
                for &b in part {
                    if self.len >= 159 {
                        return;
                    }
                    if let Some(slot) = self.dst.get_mut(self.len) {
                        *slot = b;
                        self.len = self.len.saturating_add(1);
                    }
                }
            }
            fn push_u32(&mut self, mut v: u32) {
                let mut digits = [0u8; 10];
                let mut at = digits.len();
                loop {
                    at = at.saturating_sub(1);
                    if let Some(slot) = digits.get_mut(at) {
                        *slot = b'0'.wrapping_add((v % 10) as u8);
                    }
                    v /= 10;
                    if v == 0 || at == 0 {
                        break;
                    }
                }
                if let Some(slice) = digits.get(at..) {
                    self.push(slice);
                }
            }
            fn push_i32(&mut self, v: i32) {
                if v < 0 {
                    self.push(b"-");
                    self.push_u32(v.unsigned_abs());
                } else {
                    self.push_u32(v as u32);
                }
            }
        }
        let mut buf = Buf { dst: out, len: 0 };
        let seq = if self.seq == 0 { 1 } else { self.seq.min(999_999) };
        buf.push(b"cpuisync v=2 seq=");
        buf.push_u32(seq);
        buf.push(b" dir=");
        buf.push_u32(u32::from(self.dir.min(1)));
        buf.push(b" pkg=");
        buf.push_u32(u32::from(self.pkg.min(3)));
        buf.push(b" cmd=");
        buf.push_i32(i32::from(self.cmd.clamp(-1, 255)));
        buf.push(b" ui=");
        buf.push_i32(i32::from(self.ui.clamp(-1, 99)));
        buf.push(b" map=");
        buf.push_i32(i32::from(self.map.clamp(-1, 99)));
        buf.push(b" pref=");
        buf.push_i32(i32::from(self.pref.clamp(-1, 99)));
        buf.push(b" keys=");
        buf.push_u32(self.keys);
        buf.push(b" unk=");
        buf.push_u32(u32::from(self.unk.min(99)));
        let end = buf.len;
        if let Some(nul) = buf.dst.get_mut(end) {
            *nul = 0;
        }
        end
    }
}

#[cfg(target_os = "android")]
extern "C" {
    fn __android_log_write(
        prio: core::ffi::c_int,
        tag: *const core::ffi::c_char,
        text: *const core::ffi::c_char,
    ) -> core::ffi::c_int;
}

fn emit_diag_row(mut row: UiSyncDiagRow) {
    row.seq = next_diag_seq();
    #[cfg(target_os = "android")]
    {
        let mut buf = [0u8; 160];
        let n = row.format(&mut buf);
        if n > 0 {
            unsafe {
                __android_log_write(4, c"DanpungTheme".as_ptr(), buf.as_ptr().cast());
            }
        }
    }
    #[cfg(not(target_os = "android"))]
    {
        let _ = row;
    }
}

fn inspect_command_keys(doc: &BplistDoc<'_>, payload: Option<ObjRef>) -> (u32, u8) {
    let Some(data_ref) = payload else {
        return (0, 0);
    };
    let Some(BplistValue::Dict { len, .. }) = doc.value(data_ref) else {
        return (0, 0);
    };
    let mut mask = 0u32;
    for (name, bit) in KNOWN_CMD_KEYS {
        if doc.dict_contains_key(data_ref, name) {
            mask |= bit;
        }
    }
    let known = mask.count_ones() as usize;
    let unk = len.saturating_sub(known).min(99) as u8;
    (mask, unk)
}

pub const GIVE_FOCUS: u64 = 0x07;
pub const REQUEST_FOCUS: u64 = 0x08;
pub const ALLOW_LAYOUT_CHANGE: u64 = 0x11;
pub const PHONE_APPEARANCE: u64 = 0x13;
pub const FOCUS_TOKEN: u64 = 4711;

pub const PREF_UNREAD_NONE: i8 = -2;
pub const PREF_NONE: i8 = -1;
pub const PREF_OTHER: i8 = 9;
pub const PREF_MALFORMED: i8 = 99;

/// `step()` 출력 버퍼 앞쪽 고정 메타데이터 헤더 길이.
pub const STEP_HEADER_BYTES: usize = 8;

const PANEL_RAW_CAP: usize = 1024;
const PHONE_ID_CAP: usize = 128;
const BPLIST_SCRATCH_CAP: usize = 1024;
const CMD_SCRATCH_CAP: usize = 256;

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum UiSyncError {
    Opack(OpackError),
    Bplist(BplistError),
    Capacity,
}

impl From<OpackError> for UiSyncError {
    fn from(err: OpackError) -> Self {
        Self::Opack(err)
    }
}

impl From<BplistError> for UiSyncError {
    fn from(err: BplistError) -> Self {
        Self::Bplist(err)
    }
}

const PHONE_ID_NONE: u8 = 0;
const PHONE_ID_BOOL: u8 = 1;
const PHONE_ID_INT: u8 = 2;
const PHONE_ID_REAL: u8 = 3;
const PHONE_ID_UTF8: u8 = 4;
const PHONE_ID_UTF16BE: u8 = 5;
const PHONE_ID_DATA: u8 = 6;

#[derive(Clone, Copy)]
struct SavedScalars {
    panel_len: usize,
    panel_entries: usize,
    phone_id_bits: u64,
    session: u64,
    next_tx: u64,
    last_rx: u64,
    version: u64,
    phone_id_tag: u8,
    phone_pref_val: i8,
    has_phone_pref: bool,
    ready: bool,
    awaiting_reset_complete: bool,
}

/// 포트 7135 단일 채널의 고정 크기 `#![no_std]` `UiSync` 상태기.
/// 모든 초기 필드가 0 바이트여서 정적 배치 시 `.data`가 아닌 `.bss`에 놓인다.
#[derive(Clone, Debug)]
pub struct UiSyncState {
    panel_raw: [u8; PANEL_RAW_CAP],
    panel_len: usize,
    panel_entries: usize,
    phone_id_raw: [u8; PHONE_ID_CAP],
    phone_id_bits: u64,
    session: u64,
    next_tx: u64,
    last_rx: u64,
    version: u64,
    phone_id_tag: u8,
    phone_pref_val: i8,
    has_phone_pref: bool,
    ready: bool,
    awaiting_reset_complete: bool,
    scratch_panel: [u8; PANEL_RAW_CAP],
    scratch_bplist: [u8; BPLIST_SCRATCH_CAP],
}

impl Default for UiSyncState {
    fn default() -> Self {
        Self::new()
    }
}

impl UiSyncState {
    #[must_use]
    pub const fn new() -> Self {
        Self {
            panel_raw: [0u8; PANEL_RAW_CAP],
            panel_len: 0,
            panel_entries: 0,
            phone_id_raw: [0u8; PHONE_ID_CAP],
            phone_id_bits: 0,
            session: 0,
            next_tx: 0,
            last_rx: 0,
            version: 0,
            phone_id_tag: PHONE_ID_NONE,
            phone_pref_val: 0,
            has_phone_pref: false,
            ready: false,
            awaiting_reset_complete: false,
            scratch_panel: [0u8; PANEL_RAW_CAP],
            scratch_bplist: [0u8; BPLIST_SCRATCH_CAP],
        }
    }

    /// 언바인드 시 모든 버퍼와 상태(구조체 패딩 포함)를 `write_volatile`로 0 소거한다.
    pub fn clear(&mut self) {
        *self = Self::new();
        let ptr = core::ptr::from_mut(self).cast::<u8>();
        let len = core::mem::size_of::<Self>();
        for i in 0..len {
            unsafe { core::ptr::write_volatile(ptr.add(i), 0) };
        }
        core::sync::atomic::compiler_fence(core::sync::atomic::Ordering::SeqCst);
    }

    /// 채널 재연결 시 세션·시퀀스·패널·식별자를 초기화한다(`phone_pref`는 `UiSync.java::reopen`과 동일하게 유지).
    pub fn reopen(&mut self) {
        self.session = 0;
        self.next_tx = 0;
        self.last_rx = 0;
        self.version = 0;
        self.ready = false;
        self.awaiting_reset_complete = false;
        self.panel_len = 0;
        self.panel_entries = 0;
        self.phone_id_tag = PHONE_ID_NONE;
        self.phone_id_bits = 0;
    }

    #[must_use]
    pub const fn session(&self) -> u64 {
        self.session
    }

    #[must_use]
    pub const fn next_tx(&self) -> u64 {
        self.next_tx
    }

    #[must_use]
    pub const fn last_rx(&self) -> u64 {
        self.last_rx
    }

    #[must_use]
    pub const fn version(&self) -> u64 {
        self.version
    }

    #[must_use]
    pub const fn phone_pref(&self) -> i8 {
        if self.has_phone_pref {
            self.phone_pref_val
        } else {
            PREF_NONE
        }
    }

    #[must_use]
    pub const fn is_ready(&self) -> bool {
        self.ready
    }

    #[must_use]
    pub const fn is_awaiting_reset_complete(&self) -> bool {
        self.awaiting_reset_complete
    }

    fn save_phone_id(&mut self, doc: &BplistDoc<'_>, header: ObjRef) -> Result<(), UiSyncError> {
        let Some(val) = doc.dict_get_value(header, "id") else {
            self.phone_id_tag = PHONE_ID_NONE;
            self.phone_id_bits = 0;
            return Ok(());
        };
        match val {
            BplistValue::Null | BplistValue::Array { .. } | BplistValue::Dict { .. } => {
                self.phone_id_tag = PHONE_ID_NONE;
                self.phone_id_bits = 0;
            }
            BplistValue::Bool(b) => {
                self.phone_id_tag = PHONE_ID_BOOL;
                self.phone_id_bits = u64::from(b);
            }
            BplistValue::Int(n) => {
                self.phone_id_tag = PHONE_ID_INT;
                self.phone_id_bits = n as u64;
            }
            BplistValue::Real(r) => {
                self.phone_id_tag = PHONE_ID_REAL;
                self.phone_id_bits = r.to_bits();
            }
            BplistValue::Str(BplistStr::Utf8(s)) => {
                let bytes = s.as_bytes();
                let dst = self
                    .phone_id_raw
                    .get_mut(..bytes.len())
                    .ok_or(UiSyncError::Capacity)?;
                dst.copy_from_slice(bytes);
                self.phone_id_tag = PHONE_ID_UTF8;
                self.phone_id_bits = bytes.len() as u64;
            }
            BplistValue::Str(BplistStr::Utf16Be(raw)) => {
                let dst = self
                    .phone_id_raw
                    .get_mut(..raw.len())
                    .ok_or(UiSyncError::Capacity)?;
                dst.copy_from_slice(raw);
                self.phone_id_tag = PHONE_ID_UTF16BE;
                self.phone_id_bits = raw.len() as u64;
            }
            BplistValue::Data(raw) => {
                let dst = self
                    .phone_id_raw
                    .get_mut(..raw.len())
                    .ok_or(UiSyncError::Capacity)?;
                dst.copy_from_slice(raw);
                self.phone_id_tag = PHONE_ID_DATA;
                self.phone_id_bits = raw.len() as u64;
            }
        }
        Ok(())
    }

    const fn snapshot_scalars(&self) -> SavedScalars {
        SavedScalars {
            panel_len: self.panel_len,
            panel_entries: self.panel_entries,
            phone_id_bits: self.phone_id_bits,
            session: self.session,
            next_tx: self.next_tx,
            last_rx: self.last_rx,
            version: self.version,
            phone_id_tag: self.phone_id_tag,
            phone_pref_val: self.phone_pref_val,
            has_phone_pref: self.has_phone_pref,
            ready: self.ready,
            awaiting_reset_complete: self.awaiting_reset_complete,
        }
    }

    fn restore_scalars(&mut self, s: SavedScalars) {
        self.panel_len = s.panel_len;
        self.panel_entries = s.panel_entries;
        self.phone_id_bits = s.phone_id_bits;
        self.session = s.session;
        self.next_tx = s.next_tx;
        self.last_rx = s.last_rx;
        self.version = s.version;
        self.phone_id_tag = s.phone_id_tag;
        self.phone_pref_val = s.phone_pref_val;
        self.has_phone_pref = s.has_phone_pref;
        self.ready = s.ready;
        self.awaiting_reset_complete = s.awaiting_reset_complete;
    }

    fn phone_id_encode_from(
        tag: u8,
        bits: u64,
        raw: &[u8; PHONE_ID_CAP],
    ) -> Option<BplistEncode<'_>> {
        match tag {
            PHONE_ID_NONE => None,
            PHONE_ID_BOOL => Some(BplistEncode::Bool(bits != 0)),
            PHONE_ID_INT => Some(BplistEncode::Int(bits as i64)),
            PHONE_ID_REAL => Some(BplistEncode::Real(f64::from_bits(bits))),
            PHONE_ID_UTF8 => {
                let len = usize::try_from(bits).ok()?;
                let slice = raw.get(..len)?;
                let s = core::str::from_utf8(slice).ok()?;
                Some(BplistEncode::Str(s))
            }
            PHONE_ID_UTF16BE => {
                let len = usize::try_from(bits).ok()?;
                let slice = raw.get(..len)?;
                Some(BplistEncode::Utf16Be(slice))
            }
            PHONE_ID_DATA => {
                let len = usize::try_from(bits).ok()?;
                let slice = raw.get(..len)?;
                Some(BplistEncode::Data(slice))
            }
            _ => None,
        }
    }

    #[allow(clippy::too_many_arguments)]
    fn write_reply_frame(
        &mut self,
        kind: u64,
        with_version: Option<u64>,
        include_id: bool,
        cmd_data: Option<&[u8]>,
        staged_panel_len: usize,
        staged_panel_entries: usize,
        out: &mut [u8],
        cursor: &mut usize,
    ) -> Result<(), UiSyncError> {
        let session = self.session;
        let next_tx = self.next_tx;
        let last_rx = self.last_rx;
        let phone_id_tag = self.phone_id_tag;
        let phone_id_bits = self.phone_id_bits;
        let phone_id_raw = &self.phone_id_raw;
        let scratch_bplist = &mut self.scratch_bplist;
        let scratch_panel = &self.scratch_panel;

        let mut entries = [("", BplistEncode::Null); 7];
        let mut count = 4usize;
        entries[0] = ("type", BplistEncode::Int(kind as i64));
        entries[1] = ("ssn", BplistEncode::Int(session as i64));
        entries[2] = ("psn", BplistEncode::Int(next_tx as i64));
        entries[3] = ("asn", BplistEncode::Int(last_rx as i64));

        if let Some(ver) = with_version {
            if let Some(slot) = entries.get_mut(count) {
                *slot = ("version", BplistEncode::Int(ver as i64));
                count = count.saturating_add(1);
            }
        }
        if include_id {
            if let Some(id_val) =
                Self::phone_id_encode_from(phone_id_tag, phone_id_bits, phone_id_raw)
            {
                if let Some(slot) = entries.get_mut(count) {
                    *slot = ("id", id_val);
                    count = count.saturating_add(1);
                }
            }
        }
        if let Some(data_bytes) = cmd_data {
            if let Some(slot) = entries.get_mut(count) {
                *slot = ("data", BplistEncode::Data(data_bytes));
                count = count.saturating_add(1);
            }
        }

        let active_entries = entries.get(..count).ok_or(UiSyncError::Capacity)?;
        let header_len = bplist::encode(&BplistEncode::Dict(active_entries), scratch_bplist)
            .map_err(|e| match e {
                BplistError::Capacity => UiSyncError::Capacity,
                other => UiSyncError::Bplist(other),
            })?;
        let header_bytes = scratch_bplist.get(..header_len).ok_or(UiSyncError::Capacity)?;

        self.next_tx = next_tx.wrapping_add(1);

        let len_pos = *cursor;
        let payload_pos = len_pos.checked_add(4).ok_or(UiSyncError::Capacity)?;
        let panel_slice = scratch_panel
            .get(..staged_panel_len)
            .ok_or(UiSyncError::Capacity)?;
        let frame_out = out.get_mut(payload_pos..).ok_or(UiSyncError::Capacity)?;
        let frame_len = opack::encode_dict_with_data_tail(
            staged_panel_entries,
            panel_slice,
            "data",
            header_bytes,
            frame_out,
        )
        .map_err(|e| match e {
            OpackError::Capacity => UiSyncError::Capacity,
            other => UiSyncError::Opack(other),
        })?;
        let frame_len_u32 = u32::try_from(frame_len).map_err(|_| UiSyncError::Capacity)?;
        out.get_mut(len_pos..payload_pos)
            .ok_or(UiSyncError::Capacity)?
            .copy_from_slice(&frame_len_u32.to_le_bytes());
        *cursor = payload_pos
            .checked_add(frame_len)
            .ok_or(UiSyncError::Capacity)?;
        Ok(())
    }

    fn encode_inner_command(
        cmd_type: u64,
        key: &str,
        val: BplistEncode<'_>,
        buf: &mut [u8; CMD_SCRATCH_CAP],
    ) -> Result<usize, UiSyncError> {
        let inner = [(key, val)];
        let top = [
            ("type", BplistEncode::Int(cmd_type as i64)),
            ("data", BplistEncode::Dict(&inner)),
        ];
        bplist::encode(&BplistEncode::Dict(&top), buf).map_err(|e| match e {
            BplistError::Capacity => UiSyncError::Capacity,
            other => UiSyncError::Bplist(other),
        })
    }

    fn write_meta_header(&self, meta: StepMeta, out: &mut [u8]) -> Result<(), UiSyncError> {
        let header = out
            .get_mut(..STEP_HEADER_BYTES)
            .ok_or(UiSyncError::Capacity)?;
        let session_clamped = self.session.min(99) as u8;
        header.copy_from_slice(&[
            meta.taken_pref as u8,
            u8::from(self.ready),
            session_clamped,
            u8::from(meta.saw_cmd_19),
            meta.ui_code as u8,
            meta.map_code as u8,
            meta.reply_count,
            meta.cmd_code,
        ]);
        Ok(())
    }

    /// 외부 `.bss` OPACK 역참조 스크래치(`&mut [u32; 4096]`)를 사용해 대용량 스택 배열 없이
    /// 단일 `uiSync` OPACK 메시지를 처리한다(KitKat 128 KiB Dalvik 스택 보호).
    pub fn step_with_scratch(
        &mut self,
        message: &[u8],
        out: &mut [u8],
        opack_seen: &mut [u32; opack::MAX_REMEMBERED],
    ) -> Result<usize, UiSyncError> {
        if out.len() < STEP_HEADER_BYTES {
            return Err(UiSyncError::Capacity);
        }
        let mut meta = StepMeta::default();

        let frame = opack::validate_with_scratch(message, opack_seen)?;
        if !frame.is_root_dict() || frame.root_dict_get_str("displayUUID") != Some("Cluster_Display")
        {
            self.write_meta_header(meta, out)?;
            return Ok(STEP_HEADER_BYTES);
        }
        let Some(data_bytes) = frame.root_dict_get_data("data") else {
            self.write_meta_header(meta, out)?;
            return Ok(STEP_HEADER_BYTES);
        };
        let header_doc = bplist::decode_validate(data_bytes, DEFAULT_BUDGET_BYTES)?;
        let header = header_doc.root();
        if !header_doc.is_dict(header) {
            self.write_meta_header(meta, out)?;
            return Ok(STEP_HEADER_BYTES);
        }

        // 출력 버퍼 용량 부족 등 사후 오류 시에도 self.panel_raw와 스칼라 상태를 오염시키지 않도록
        // self.scratch_panel에 먼저 기록하고 스칼라 스냅숏으로 원자적 롤백을 보장한다.
        let (panel_len, panel_entries) = frame
            .copy_root_dict_without_key("data", &mut self.scratch_panel)
            .map_err(|e| match e {
                OpackError::Capacity => UiSyncError::Capacity,
                other => UiSyncError::Opack(other),
            })?;

        let msg_type = header_doc
            .dict_get_i64(header, "type")
            .and_then(|v| u64::try_from(v).ok());
        let ssn = header_doc
            .dict_get_i64(header, "ssn")
            .and_then(|v| u64::try_from(v).ok());
        let psn = header_doc.dict_get_i64(header, "psn").map(|v| v as u64);

        let saved = self.snapshot_scalars();
        let saved_id = if msg_type == Some(RESET) {
            Some(self.phone_id_raw)
        } else {
            None
        };

        let result = self.apply_validated_step(
            &header_doc,
            header,
            msg_type,
            ssn,
            psn,
            panel_len,
            panel_entries,
            &mut meta,
            out,
        );
        let cursor = match result {
            Ok(c) => c,
            Err(err) => {
                self.restore_scalars(saved);
                if let Some(prev_id) = saved_id {
                    self.phone_id_raw = prev_id;
                }
                return Err(err);
            }
        };

        if let Err(err) = self.write_meta_header(meta, out) {
            self.restore_scalars(saved);
            if let Some(prev_id) = saved_id {
                self.phone_id_raw = prev_id;
            }
            return Err(err);
        }
        for (d, &s) in self
            .panel_raw
            .iter_mut()
            .zip(self.scratch_panel.iter())
            .take(panel_len)
        {
            *d = s;
        }
        self.panel_len = panel_len;
        self.panel_entries = panel_entries;
        for row in meta.diag_rows.into_iter().flatten() {
            emit_diag_row(row);
        }
        Ok(cursor)
    }

    #[allow(clippy::too_many_arguments)]
    fn apply_validated_step(
        &mut self,
        header_doc: &BplistDoc<'_>,
        header: ObjRef,
        msg_type: Option<u64>,
        ssn: Option<u64>,
        psn: Option<u64>,
        panel_len: usize,
        panel_entries: usize,
        meta: &mut StepMeta,
        out: &mut [u8],
    ) -> Result<usize, UiSyncError> {
        let mut cursor = STEP_HEADER_BYTES;

        if msg_type == Some(RESET) {
            meta.push_diag(UiSyncDiagRow::new(0, DIAG_PKG_RESET, -1, -1, -1, -1, 0, 0));
            if !(self.awaiting_reset_complete && self.next_tx == 2) {
                self.session = self.session.wrapping_add(1);
                self.next_tx = 1;
                self.last_rx = 0;
                self.ready = false;
                self.awaiting_reset_complete = true;
                self.save_phone_id(header_doc, header)?;
                self.write_reply_frame(
                    RESET,
                    Some(VERSION),
                    true,
                    None,
                    panel_len,
                    panel_entries,
                    out,
                    &mut cursor,
                )?;
                meta.push_diag(UiSyncDiagRow::new(1, DIAG_PKG_RESET, -1, -1, -1, -1, 0, 0));
                meta.reply_count = 1;
            }
        } else if ssn != Some(self.session) {
            // 다른 세션 번호의 패킷은 무시한다(패널 키 갱신만 유지, UiSync.java와 동일).
        } else if msg_type == Some(RESET_COMPLETE) && self.awaiting_reset_complete {
            meta.push_diag(UiSyncDiagRow::new(0, DIAG_PKG_RCOMP, -1, -1, -1, -1, 0, 0));
            self.awaiting_reset_complete = false;
            self.ready = true;
            let raw_ver = header_doc.dict_get_i64(header, "version").unwrap_or(1);
            let negotiated = if raw_ver <= 0 {
                0u64
            } else {
                (raw_ver as u64).min(VERSION)
            };
            self.version = negotiated;
            if let Some(p) = psn {
                self.last_rx = p;
            }

            let include_id = negotiated >= 2;
            self.write_reply_frame(
                RESET_COMPLETE,
                Some(negotiated),
                include_id,
                None,
                panel_len,
                panel_entries,
                out,
                &mut cursor,
            )?;
            meta.push_diag(UiSyncDiagRow::new(1, DIAG_PKG_RCOMP, -1, -1, -1, -1, 0, 0));

            let mut cmd_buf = [0u8; CMD_SCRATCH_CAP];
            let allow_len = Self::encode_inner_command(
                ALLOW_LAYOUT_CHANGE,
                "allow",
                BplistEncode::Bool(true),
                &mut cmd_buf,
            )?;
            let allow_slice = cmd_buf.get(..allow_len).ok_or(UiSyncError::Capacity)?;
            self.write_reply_frame(
                COMMAND,
                None,
                false,
                Some(allow_slice),
                panel_len,
                panel_entries,
                out,
                &mut cursor,
            )?;
            meta.push_diag(UiSyncDiagRow::new(
                1,
                DIAG_PKG_CMD,
                ALLOW_LAYOUT_CHANGE as i16,
                -1,
                -1,
                -1,
                1 << 4,
                0,
            ));

            let focus_len = Self::encode_inner_command(
                GIVE_FOCUS,
                "tokenID",
                BplistEncode::Int(FOCUS_TOKEN as i64),
                &mut cmd_buf,
            )?;
            let focus_slice = cmd_buf.get(..focus_len).ok_or(UiSyncError::Capacity)?;
            self.write_reply_frame(
                COMMAND,
                None,
                false,
                Some(focus_slice),
                panel_len,
                panel_entries,
                out,
                &mut cursor,
            )?;
            meta.push_diag(UiSyncDiagRow::new(
                1,
                DIAG_PKG_CMD,
                GIVE_FOCUS as i16,
                -1,
                -1,
                -1,
                1 << 5,
                0,
            ));

            meta.reply_count = 3;
        } else if msg_type == Some(COMMAND) && self.ready {
            if let Some(p) = psn {
                self.last_rx = p;
            }
            let wants_focus = self.inspect_inner_command(header_doc, header, meta);
            let rx_cmd = if meta.cmd_code == 0 { -1i16 } else { i16::from(meta.cmd_code) };
            let rx_pref = if meta.taken_pref < -1 { -1 } else { meta.taken_pref };
            meta.push_diag(UiSyncDiagRow::new(
                0,
                DIAG_PKG_CMD,
                rx_cmd,
                meta.ui_code,
                meta.map_code,
                rx_pref,
                meta.cmd_keys,
                meta.cmd_unk,
            ));
            let no_ack = header_doc.dict_get_bool(header, "noAck") == Some(true);
            if !no_ack {
                self.write_reply_frame(
                    COMMAND_ACK,
                    None,
                    false,
                    None,
                    panel_len,
                    panel_entries,
                    out,
                    &mut cursor,
                )?;
                meta.push_diag(UiSyncDiagRow::new(1, DIAG_PKG_ACK, -1, -1, -1, -1, 0, 0));
                meta.reply_count = meta.reply_count.saturating_add(1);
            }
            if wants_focus {
                let mut cmd_buf = [0u8; CMD_SCRATCH_CAP];
                let focus_len = Self::encode_inner_command(
                    GIVE_FOCUS,
                    "tokenID",
                    BplistEncode::Int(FOCUS_TOKEN as i64),
                    &mut cmd_buf,
                )?;
                let focus_slice = cmd_buf.get(..focus_len).ok_or(UiSyncError::Capacity)?;
                self.write_reply_frame(
                    COMMAND,
                    None,
                    false,
                    Some(focus_slice),
                    panel_len,
                    panel_entries,
                    out,
                    &mut cursor,
                )?;
                meta.push_diag(UiSyncDiagRow::new(
                    1,
                    DIAG_PKG_CMD,
                    GIVE_FOCUS as i16,
                    -1,
                    -1,
                    -1,
                    1 << 5,
                    0,
                ));
                meta.reply_count = meta.reply_count.saturating_add(1);
            }
        } else if msg_type == Some(COMMAND_ACK) {
            meta.push_diag(UiSyncDiagRow::new(0, DIAG_PKG_ACK, -1, -1, -1, -1, 0, 0));
            if let Some(p) = psn {
                self.last_rx = p;
            }
        }

        Ok(cursor)
    }

    /// 폰이 보낸 단일 `uiSync` OPACK 메시지를 처리하고 `out[0..8]` 메타데이터 헤더 +
    /// `out[8..]` 길이 접두(`[u32 LE len][opack_bytes]`) 응답 프레임을 기록한 뒤 총 바이트 수를 반환한다.
    /// JNI 경로에서는 스택 보호를 위해 반드시 [`Self::step_with_scratch`]를 사용한다.
    pub fn step(&mut self, message: &[u8], out: &mut [u8]) -> Result<usize, UiSyncError> {
        let mut seen = [0u32; opack::MAX_REMEMBERED];
        self.step_with_scratch(message, out, &mut seen)
    }

    fn inspect_inner_command(
        &mut self,
        header_doc: &BplistDoc<'_>,
        header: ObjRef,
        meta: &mut StepMeta,
    ) -> bool {
        let Some(cmd_bytes) = header_doc.dict_get_data(header, "data") else {
            return false;
        };
        let Ok(cmd_doc) = bplist::decode_validate(cmd_bytes, DEFAULT_BUDGET_BYTES) else {
            return false;
        };
        let cmd_root = cmd_doc.root();
        if !cmd_doc.is_dict(cmd_root) {
            return false;
        }
        let Some(cmd_type) = cmd_doc.dict_get_i64(cmd_root, "type") else {
            return false;
        };
        meta.cmd_code = cmd_type.clamp(1, 255) as u8;
        let payload = cmd_doc.dict_get(cmd_root, "data");
        let (keys, unk) = inspect_command_keys(&cmd_doc, payload);
        meta.cmd_keys = keys;
        meta.cmd_unk = unk;
        if cmd_type == PHONE_APPEARANCE as i64 {
            meta.saw_cmd_19 = true;
            let pref = preference_code(&cmd_doc, payload);
            if pref != PREF_NONE {
                self.phone_pref_val = pref;
                self.has_phone_pref = true;
                meta.taken_pref = pref;
            }
            if let Some(data_ref) = payload.filter(|&r| cmd_doc.is_dict(r)) {
                let ui = appearance_code(&cmd_doc, data_ref, "uiAppearance");
                meta.ui_code = if ui == -1 {
                    appearance_code(&cmd_doc, data_ref, "appearance")
                } else {
                    ui
                };
                meta.map_code = appearance_code(&cmd_doc, data_ref, "mapAppearance");
            }
        }
        cmd_type == REQUEST_FOCUS as i64
    }
}

/// 인바운드 `uiSync` OPACK 패킷 1건을 무부작용으로 해석해 `cpuisync v=2` 진단 행(dir=0)을 생성한다.
#[must_use]
pub fn inspect_packet_diag(message: &[u8]) -> Option<UiSyncDiagRow> {
    let mut seen = [0u32; opack::MAX_REMEMBERED];
    let frame = opack::validate_with_scratch(message, &mut seen).ok()?;
    if !frame.is_root_dict() || frame.root_dict_get_str("displayUUID") != Some("Cluster_Display") {
        return None;
    }
    let data_bytes = frame.root_dict_get_data("data")?;
    let header_doc = bplist::decode_validate(data_bytes, DEFAULT_BUDGET_BYTES).ok()?;
    let header = header_doc.root();
    if !header_doc.is_dict(header) {
        return None;
    }
    let msg_type = header_doc
        .dict_get_i64(header, "type")
        .and_then(|v| u64::try_from(v).ok())?;
    let pkg = diag_pkg_code(msg_type)?;
    if msg_type != COMMAND {
        return Some(UiSyncDiagRow::new(0, pkg, -1, -1, -1, -1, 0, 0));
    }
    let Some(cmd_bytes) = header_doc.dict_get_data(header, "data") else {
        return Some(UiSyncDiagRow::new(0, pkg, -1, -1, -1, -1, 0, 0));
    };
    let Ok(cmd_doc) = bplist::decode_validate(cmd_bytes, DEFAULT_BUDGET_BYTES) else {
        return Some(UiSyncDiagRow::new(0, pkg, -1, -1, -1, -1, 0, 0));
    };
    let cmd_root = cmd_doc.root();
    if !cmd_doc.is_dict(cmd_root) {
        return Some(UiSyncDiagRow::new(0, pkg, -1, -1, -1, -1, 0, 0));
    }
    let cmd_type = cmd_doc.dict_get_i64(cmd_root, "type").unwrap_or(-1).clamp(-1, 255) as i16;
    let payload = cmd_doc.dict_get(cmd_root, "data");
    let (keys, unk) = inspect_command_keys(&cmd_doc, payload);
    let mut ui = -1i8;
    let mut map = -1i8;
    let mut pref = -1i8;
    if cmd_type == PHONE_APPEARANCE as i16 {
        pref = preference_code(&cmd_doc, payload);
        if let Some(data_ref) = payload.filter(|&r| cmd_doc.is_dict(r)) {
            let u = appearance_code(&cmd_doc, data_ref, "uiAppearance");
            ui = if u == -1 {
                appearance_code(&cmd_doc, data_ref, "appearance")
            } else {
                u
            };
            map = appearance_code(&cmd_doc, data_ref, "mapAppearance");
        }
    }
    Some(UiSyncDiagRow::new(0, pkg, cmd_type, ui, map, pref, keys, unk))
}

#[derive(Clone, Copy)]
struct StepMeta {
    taken_pref: i8,
    saw_cmd_19: bool,
    ui_code: i8,
    map_code: i8,
    reply_count: u8,
    cmd_code: u8,
    cmd_keys: u32,
    cmd_unk: u8,
    diag_rows: [Option<UiSyncDiagRow>; 4],
    diag_len: usize,
}

impl StepMeta {
    fn push_diag(&mut self, row: UiSyncDiagRow) {
        if let Some(slot) = self.diag_rows.get_mut(self.diag_len) {
            *slot = Some(row);
            self.diag_len = self.diag_len.saturating_add(1);
        }
    }
}

impl Default for StepMeta {
    fn default() -> Self {
        Self {
            taken_pref: PREF_UNREAD_NONE,
            saw_cmd_19: false,
            ui_code: -1,
            map_code: -1,
            reply_count: 0,
            cmd_code: 0,
            cmd_keys: 0,
            cmd_unk: 0,
            diag_rows: [None; 4],
            diag_len: 0,
        }
    }
}

/// `0x13` 페이로드의 `"preference"` 코드(`0..=2 -> 그대로`, 그 외 정수 `9`, 비정수 `99`, 부재 `-1`).
#[must_use]
pub fn preference_code(doc: &BplistDoc<'_>, payload: Option<ObjRef>) -> i8 {
    let Some(dict) = payload.filter(|&r| doc.is_dict(r)) else {
        return PREF_NONE;
    };
    let Some(val) = doc.dict_get_value(dict, "preference") else {
        return PREF_NONE;
    };
    match val {
        BplistValue::Int(n) => {
            if (0..=2).contains(&n) {
                n as i8
            } else {
                PREF_OTHER
            }
        }
        _ => PREF_MALFORMED,
    }
}

fn appearance_code(doc: &BplistDoc<'_>, dict: ObjRef, key: &str) -> i8 {
    let Some(val) = doc.dict_get_value(dict, key) else {
        return -1;
    };
    match val {
        BplistValue::Bool(b) => i8::from(b),
        BplistValue::Int(n) if (0..=9).contains(&n) => n as i8,
        _ => 99,
    }
}

#[cfg(test)]
#[allow(
    clippy::unwrap_used,
    clippy::expect_used,
    clippy::indexing_slicing,
    clippy::arithmetic_side_effects,
    clippy::panic
)]
mod tests {
    extern crate std;

    use super::*;
    use crate::opack::{OpackValue, OpackWriter};
    use std::vec::Vec;

    fn make_envelope(
        uuid: Option<&str>,
        msg_type: u64,
        ssn: u64,
        psn: u64,
        version: Option<u64>,
        id: Option<&str>,
        no_ack: bool,
        cmd_bplist: Option<&[u8]>,
        extra_panel_key: Option<(&str, i64)>,
    ) -> Vec<u8> {
        let mut h_entries: Vec<(&str, BplistEncode<'_>)> = std::vec![
            ("type", BplistEncode::Int(msg_type as i64)),
            ("ssn", BplistEncode::Int(ssn as i64)),
            ("psn", BplistEncode::Int(psn as i64)),
        ];
        if let Some(v) = version {
            h_entries.push(("version", BplistEncode::Int(v as i64)));
        }
        if let Some(id_str) = id {
            h_entries.push(("id", BplistEncode::Str(id_str)));
        }
        if no_ack {
            h_entries.push(("noAck", BplistEncode::Bool(true)));
        }
        if let Some(cmd) = cmd_bplist {
            h_entries.push(("data", BplistEncode::Data(cmd)));
        }
        let mut h_buf = [0u8; 1024];
        let h_len = bplist::encode(&BplistEncode::Dict(&h_entries), &mut h_buf).unwrap();

        let mut count = 1usize;
        if uuid.is_some() {
            count += 1;
        }
        if extra_panel_key.is_some() {
            count += 1;
        }
        let mut out = [0u8; 2048];
        let mut w = OpackWriter::new(&mut out);
        let open = w.begin_container(0xe0, count).unwrap();
        if let Some(u) = uuid {
            w.write_str("displayUUID").unwrap();
            w.write_str(u).unwrap();
        }
        if let Some((k, v)) = extra_panel_key {
            w.write_str(k).unwrap();
            w.write_int(v).unwrap();
        }
        w.write_str("data").unwrap();
        w.write_data(&h_buf[..h_len]).unwrap();
        w.end_container(open).unwrap();
        let len = w.position();
        out[..len].to_vec()
    }

    fn parse_replies(step_out: &[u8]) -> ([u8; 8], Vec<Vec<u8>>) {
        assert!(step_out.len() >= 8);
        let mut meta = [0u8; 8];
        meta.copy_from_slice(&step_out[..8]);
        let count = usize::from(meta[6]);
        let mut at = 8usize;
        let mut frames = Vec::with_capacity(count);
        for _ in 0..count {
            let flen =
                u32::from_le_bytes(step_out[at..at + 4].try_into().unwrap()) as usize;
            at += 4;
            frames.push(step_out[at..at + flen].to_vec());
            at += flen;
        }
        assert_eq!(at, step_out.len());
        (meta, frames)
    }

    #[test]
    fn full_reset_handshake_focus_and_foreign_display_isolation() {
        let mut s = UiSyncState::new();
        let mut out = [0u8; 4096];

        // 1. RESET from Cluster_Display with id="iphone-uuid" and extra panel key ("panelSlot", 111).
        let reset_msg = make_envelope(
            Some("Cluster_Display"),
            RESET,
            0,
            1,
            Some(2),
            Some("iphone-uuid"),
            false,
            None,
            Some(("panelSlot", 111)),
        );
        let n = s.step(&reset_msg, &mut out).unwrap();
        let (meta, replies) = parse_replies(&out[..n]);
        assert_eq!(meta, [PREF_UNREAD_NONE as u8, 0, 1, 0, 0xff, 0xff, 1, 0]);
        assert_eq!(s.session(), 1);
        assert_eq!(s.next_tx(), 2);
        assert!(!s.is_ready());
        assert!(s.is_awaiting_reset_complete());

        let r0_opack = opack::validate(&replies[0]).unwrap();
        assert_eq!(
            r0_opack.root_dict_get_str("displayUUID"),
            Some("Cluster_Display")
        );
        assert_eq!(
            r0_opack.root_dict_get("panelSlot"),
            Some(OpackValue::Int(111))
        );
        let r0_hdr =
            bplist::decode_validate(r0_opack.root_dict_get_data("data").unwrap(), DEFAULT_BUDGET_BYTES)
                .unwrap();
        assert_eq!(r0_hdr.dict_get_i64(r0_hdr.root(), "type"), Some(0));
        assert_eq!(r0_hdr.dict_get_i64(r0_hdr.root(), "ssn"), Some(1));
        assert_eq!(r0_hdr.dict_get_i64(r0_hdr.root(), "psn"), Some(1));
        assert_eq!(r0_hdr.dict_get_i64(r0_hdr.root(), "version"), Some(2));
        assert!(r0_hdr
            .dict_get_str(r0_hdr.root(), "id")
            .unwrap()
            .eq_str("iphone-uuid"));

        // Duplicate RESET while awaiting_reset_complete && next_tx == 2 is ignored!
        let dup_n = s.step(&reset_msg, &mut out).unwrap();
        assert_eq!(dup_n, 8);
        assert_eq!(out[6], 0);
        assert_eq!(s.session(), 1);

        // 2. RESET_COMPLETE -> emits 3 replies: RESET_COMPLETE, COMMAND 0x11 allow=true, COMMAND 0x07 tokenID=4711.
        let rc_msg = make_envelope(
            Some("Cluster_Display"),
            RESET_COMPLETE,
            1,
            2,
            Some(2),
            None,
            false,
            None,
            Some(("panelSlot", 111)),
        );
        let n = s.step(&rc_msg, &mut out).unwrap();
        let (meta, replies) = parse_replies(&out[..n]);
        assert_eq!(meta, [PREF_UNREAD_NONE as u8, 1, 1, 0, 0xff, 0xff, 3, 0]);
        assert!(s.is_ready());
        assert_eq!(s.last_rx(), 2);
        assert_eq!(s.next_tx(), 5);

        // Verify reply #1 (0x11 allow=true) and reply #2 (0x07 tokenID=4711).
        let r1_opack = opack::validate(&replies[1]).unwrap();
        let r1_hdr =
            bplist::decode_validate(r1_opack.root_dict_get_data("data").unwrap(), DEFAULT_BUDGET_BYTES)
                .unwrap();
        assert_eq!(r1_hdr.dict_get_i64(r1_hdr.root(), "type"), Some(COMMAND as i64));
        let r1_cmd = bplist::decode_validate(
            r1_hdr.dict_get_data(r1_hdr.root(), "data").unwrap(),
            DEFAULT_BUDGET_BYTES,
        )
        .unwrap();
        assert_eq!(
            r1_cmd.dict_get_i64(r1_cmd.root(), "type"),
            Some(ALLOW_LAYOUT_CHANGE as i64)
        );
        let r1_data = r1_cmd.dict_get(r1_cmd.root(), "data").unwrap();
        assert_eq!(r1_cmd.dict_get_bool(r1_data, "allow"), Some(true));

        let r2_opack = opack::validate(&replies[2]).unwrap();
        let r2_hdr =
            bplist::decode_validate(r2_opack.root_dict_get_data("data").unwrap(), DEFAULT_BUDGET_BYTES)
                .unwrap();
        let r2_cmd = bplist::decode_validate(
            r2_hdr.dict_get_data(r2_hdr.root(), "data").unwrap(),
            DEFAULT_BUDGET_BYTES,
        )
        .unwrap();
        assert_eq!(
            r2_cmd.dict_get_i64(r2_cmd.root(), "type"),
            Some(GIVE_FOCUS as i64)
        );
        let r2_data = r2_cmd.dict_get(r2_cmd.root(), "data").unwrap();
        assert_eq!(
            r2_cmd.dict_get_i64(r2_data, "tokenID"),
            Some(FOCUS_TOKEN as i64)
        );

        // 3. Foreign display ("Center_Display" or missing UUID) must NOT touch state or panel!
        for foreign in [Some("Center_Display"), None, Some("unknown")] {
            for t in [RESET, RESET_COMPLETE, COMMAND, COMMAND_ACK] {
                let f_msg = make_envelope(foreign, t, 1, 999, Some(2), None, false, None, None);
                let fn_len = s.step(&f_msg, &mut out).unwrap();
                assert_eq!(fn_len, 8);
                assert_eq!(out[6], 0);
                assert_eq!(s.session(), 1);
                assert_eq!(s.last_rx(), 2);
                assert_eq!(s.next_tx(), 5);
            }
        }

        // 4. REQUEST_FOCUS (0x08) command -> emits COMMAND_ACK + GIVE_FOCUS (2 replies) and cmd_code = 8!
        let mut focus_req_buf = [0u8; 256];
        let focus_req_len = bplist::encode(
            &BplistEncode::Dict(&[("type", BplistEncode::Int(REQUEST_FOCUS as i64))]),
            &mut focus_req_buf,
        )
        .unwrap();
        let cmd_focus = make_envelope(
            Some("Cluster_Display"),
            COMMAND,
            1,
            3,
            Some(2),
            None,
            false,
            Some(&focus_req_buf[..focus_req_len]),
            Some(("panelSlot", 111)),
        );
        let n = s.step(&cmd_focus, &mut out).unwrap();
        let (meta, replies) = parse_replies(&out[..n]);
        assert_eq!(meta[6], 2);
        assert_eq!(meta[7], REQUEST_FOCUS as u8);
        assert_eq!(replies.len(), 2);

        // 5. Malformed inner command bplist still ACKs (unless noAck=true) without returning Err!
        let bad_inner = make_envelope(
            Some("Cluster_Display"),
            COMMAND,
            1,
            4,
            Some(2),
            None,
            false,
            Some(b"not-a-bplist"),
            None,
        );
        let n = s.step(&bad_inner, &mut out).unwrap();
        let (meta, replies) = parse_replies(&out[..n]);
        assert_eq!(meta[6], 1);
        assert_eq!(meta[7], 0);
        assert_eq!(replies.len(), 1);
        assert_eq!(s.last_rx(), 4);

        // Outer malformed OPACK or outer malformed header bplist DOES return Err!
        assert!(s.step(b"\xff\x00", &mut out).is_err());
    }

    #[test]
    fn phone_appearance_0x13_preference_and_ui_map_codes_match_java() {
        let mut s = UiSyncState::new();
        s.reopen();
        let mut out = [0u8; 4096];

        // Handshake
        let r = make_envelope(Some("Cluster_Display"), RESET, 0, 1, Some(2), None, false, None, None);
        s.step(&r, &mut out).unwrap();
        let rc = make_envelope(
            Some("Cluster_Display"),
            RESET_COMPLETE,
            1,
            2,
            Some(2),
            None,
            false,
            None,
            None,
        );
        s.step(&rc, &mut out).unwrap();

        let mut psn = 2u64;
        let mut send_0x13 = |s: &mut UiSyncState,
                             payload: Option<BplistEncode<'_>>,
                             no_ack: bool|
         -> ([u8; 8], usize) {
            psn += 1;
            let mut entries = Vec::new();
            entries.push(("type", BplistEncode::Int(19)));
            if let Some(p) = payload {
                entries.push(("data", p));
            }
            let mut cbuf = [0u8; 512];
            let clen = bplist::encode(&BplistEncode::Dict(&entries), &mut cbuf).unwrap();
            let env = make_envelope(
                Some("Cluster_Display"),
                COMMAND,
                1,
                psn,
                Some(2),
                None,
                no_ack,
                Some(&cbuf[..clen]),
                None,
            );
            let n = s.step(&env, &mut out).unwrap();
            let (meta, replies) = parse_replies(&out[..n]);
            (meta, replies.len())
        };

        // preference 0, 1, 2
        for expected in [0i8, 1, 2] {
            let d = [("preference", BplistEncode::Int(i64::from(expected)))];
            let (meta, rcnt) = send_0x13(&mut s, Some(BplistEncode::Dict(&d)), false);
            assert_eq!(rcnt, 1);
            assert_eq!(meta[0] as i8, expected);
            assert_eq!(meta[3], 1); // saw_cmd_19
            assert_eq!(meta[7], 19); // cmd_code
        }

        // other integer -> 9 (PREF_OTHER)
        for other in [5i64, -1i64] {
            let d = [("preference", BplistEncode::Int(other))];
            let (meta, _) = send_0x13(&mut s, Some(BplistEncode::Dict(&d)), false);
            assert_eq!(meta[0] as i8, PREF_OTHER);
        }

        // string / bool / real -> 99 (PREF_MALFORMED)
        for bad in [
            BplistEncode::Str("dark"),
            BplistEncode::Bool(true),
            BplistEncode::Real(1.5),
        ] {
            let d = [("preference", bad)];
            let (meta, _) = send_0x13(&mut s, Some(BplistEncode::Dict(&d)), false);
            assert_eq!(meta[0] as i8, PREF_MALFORMED);
        }

        // uiAppearance / appearance fallback / mapAppearance + no preference key -> taken_pref = -2, phone_pref stays 99!
        let legacy = [
            ("uiAppearance", BplistEncode::Bool(false)),
            ("appearance", BplistEncode::Int(7)),
            ("mapAppearance", BplistEncode::Bool(true)),
        ];
        let (meta, rcnt) = send_0x13(&mut s, Some(BplistEncode::Dict(&legacy)), true);
        assert_eq!(rcnt, 0); // noAck = true!
        assert_eq!(meta[0] as i8, PREF_UNREAD_NONE);
        assert_eq!(s.phone_pref(), 99);
        assert_eq!(meta[3], 1);
        assert_eq!(meta[4], 0); // uiAppearance=false -> 0 (takes precedence over appearance=7)
        assert_eq!(meta[5], 1); // mapAppearance=true -> 1

        // When uiAppearance is absent, falls back to "appearance"
        let fb = [("appearance", BplistEncode::Int(9))];
        let (meta, _) = send_0x13(&mut s, Some(BplistEncode::Dict(&fb)), false);
        assert_eq!(meta[4], 9);
        assert_eq!(meta[5] as i8, -1);

        // When uiAppearance is present but malformed, returns 99 (does NOT fall back to "appearance"!)
        let malformed_ui = [
            ("appearance", BplistEncode::Int(9)),
            ("uiAppearance", BplistEncode::Str("bad")),
            ("mapAppearance", BplistEncode::Int(10)),
        ];
        let (meta, _) = send_0x13(&mut s, Some(BplistEncode::Dict(&malformed_ui)), false);
        assert_eq!(meta[4], 99);
        assert_eq!(meta[5], 99);
    }

    #[test]
    fn step_with_scratch_parity_rollback_and_depth_32_enforcement() {
        let mut s_plain = UiSyncState::new();
        let mut s_scratch = UiSyncState::new();
        let mut seen = [0u32; opack::MAX_REMEMBERED];
        let mut out_plain = [0u8; 4096];
        let mut out_scratch = [0u8; 4096];

        let reset = make_envelope(
            Some("Cluster_Display"),
            RESET,
            0,
            1,
            Some(2),
            Some("phone-1"),
            false,
            None,
            Some(("panelKey", 7)),
        );
        let rc = make_envelope(
            Some("Cluster_Display"),
            RESET_COMPLETE,
            1,
            2,
            Some(2),
            None,
            false,
            None,
            Some(("panelKey", 7)),
        );
        let mut focus_cmd = [0u8; 128];
        let flen = bplist::encode(
            &BplistEncode::Dict(&[("type", BplistEncode::Int(REQUEST_FOCUS as i64))]),
            &mut focus_cmd,
        )
        .unwrap();
        let focus = make_envelope(
            Some("Cluster_Display"),
            COMMAND,
            1,
            3,
            Some(2),
            None,
            false,
            Some(&focus_cmd[..flen]),
            Some(("panelKey", 7)),
        );

        for pkt in [&reset, &rc, &focus] {
            let n1 = s_plain.step(pkt, &mut out_plain).unwrap();
            let n2 = s_scratch
                .step_with_scratch(pkt, &mut out_scratch, &mut seen)
                .unwrap();
            assert_eq!(n1, n2);
            assert_eq!(&out_plain[..n1], &out_scratch[..n2]);
            assert_eq!(s_plain.session(), s_scratch.session());
            assert_eq!(s_plain.next_tx(), s_scratch.next_tx());
            assert_eq!(s_plain.last_rx(), s_scratch.last_rx());
            assert_eq!(s_plain.is_ready(), s_scratch.is_ready());
        }

        // Capacity error on too-small output buffer rolls back cleanly without corrupting state or panel_raw!
        let mut tiny_out = [0u8; 16];
        let reset2 = make_envelope(
            Some("Cluster_Display"),
            RESET,
            0,
            99,
            Some(2),
            Some("phone-2"),
            false,
            None,
            Some(("panelKey", 888)),
        );
        assert_eq!(
            s_scratch.step_with_scratch(&reset2, &mut tiny_out, &mut seen),
            Err(UiSyncError::Capacity)
        );
        assert_eq!(s_scratch.session(), 1);
        assert_eq!(s_scratch.last_rx(), 3);
        assert!(s_scratch.is_ready());
        let n_after = s_scratch
            .step_with_scratch(&focus, &mut out_scratch, &mut seen)
            .unwrap();
        let (_, replies) = parse_replies(&out_scratch[..n_after]);
        let r_doc = opack::validate_with_scratch(&replies[0], &mut seen).unwrap();
        assert_eq!(r_doc.root_dict_get("panelKey"), Some(OpackValue::Int(7)));

        // Depth 33 OPACK packet is cleanly rejected with UiSyncError::Opack(OpackError::Depth).
        let mut deep = std::vec![0xd1; 32];
        deep.push(0x01);
        assert_eq!(
            s_scratch.step_with_scratch(&deep, &mut out_scratch, &mut seen),
            Err(UiSyncError::Opack(OpackError::Depth))
        );
    }

    #[test]
    fn cpuisync_v2_diag_formats_pkg_keys_mask_and_unknown_count() {
        let reset = make_envelope(Some("Cluster_Display"), RESET, 0, 1, Some(2), None, false, None, None);
        let mut row = inspect_packet_diag(&reset).unwrap();
        row.seq = 1;
        let mut buf = [0u8; 160];
        let n = row.format(&mut buf);
        assert_eq!(
            core::str::from_utf8(&buf[..n]).unwrap(),
            "cpuisync v=2 seq=1 dir=0 pkg=0 cmd=-1 ui=-1 map=-1 pref=-1 keys=0 unk=0"
        );

        let ack = make_envelope(Some("Cluster_Display"), COMMAND_ACK, 1, 2, Some(2), None, false, None, None);
        let mut ack_row = inspect_packet_diag(&ack).unwrap();
        ack_row.seq = 2;
        let n = ack_row.format(&mut buf);
        assert_eq!(
            core::str::from_utf8(&buf[..n]).unwrap(),
            "cpuisync v=2 seq=2 dir=0 pkg=2 cmd=-1 ui=-1 map=-1 pref=-1 keys=0 unk=0"
        );

        let cmd_data = [
            ("preference", BplistEncode::Int(2)),
            ("uiAppearance", BplistEncode::Int(1)),
            ("mapAppearance", BplistEncode::Int(0)),
            ("vendorExtraA", BplistEncode::Int(42)),
            ("vendorExtraB", BplistEncode::Bool(true)),
        ];
        let mut cbuf = [0u8; 512];
        let clen = bplist::encode(
            &BplistEncode::Dict(&[
                ("type", BplistEncode::Int(PHONE_APPEARANCE as i64)),
                ("data", BplistEncode::Dict(&cmd_data)),
            ]),
            &mut cbuf,
        )
        .unwrap();
        let cmd19 = make_envelope(
            Some("Cluster_Display"),
            COMMAND,
            1,
            3,
            Some(2),
            None,
            false,
            Some(&cbuf[..clen]),
            None,
        );
        let mut c_row = inspect_packet_diag(&cmd19).unwrap();
        c_row.seq = 7;
        let n = c_row.format(&mut buf);
        // preference (1) | uiAppearance (2) | mapAppearance (8) = 11, unk = 2
        assert_eq!(
            core::str::from_utf8(&buf[..n]).unwrap(),
            "cpuisync v=2 seq=7 dir=0 pkg=3 cmd=19 ui=1 map=0 pref=2 keys=11 unk=2"
        );
    }
}
