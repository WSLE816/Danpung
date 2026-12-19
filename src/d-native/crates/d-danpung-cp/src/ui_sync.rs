// SPDX-License-Identifier: GPL-3.0-or-later
// Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI)
//! 포트 7135 `UiSync` 프로토콜 상태기(`UiSync.java` / LIVI `ui_sync.rs` 1:1 무할당 구현).
//!
//! 한 7135 채널에 `displayUUID`별 봉투가 섞여 온다. `Cluster_Display`는 r6 협상(RESET·ACK·
//! `allowLayoutChange`·`giveFocus`)을 그대로 유지한다. `Center_Display`는 독립된 session·ssn/psn/asn·
//! reset/ready·ACK·원 패널 봉투로 협상하되 클러스터용 allow/focus와 레이아웃을 복제하지 않는다.
//! 폰이 센터 봉투로 알린 `layoutID`·`paletteID`·`activeComponents`가 검증된 경우에만 DDP
//! `RequestLayout`(내부 command `type=5`)의 `data`에 형제 정수 키 `rawAppearanceMode`·`appearanceMode`를
//! 함께 기록해 보낸다(라이트 `(0,0)`, 다크 `(1,1)`). 그 밖의 디스플레이는 숫자로 세기만 한다.

use crate::{
    bplist::{
        self, BplistDoc, BplistEncode, BplistError, BplistStr, BplistValue, ObjRef,
        DEFAULT_BUDGET_BYTES,
    },
    opack::{self, OpackDocRef, OpackError},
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

/// `cpuisync v=2` `disp=` 코드: 봉투의 `displayUUID` 분류(원문 문자열은 기록하지 않는다).
pub const DISP_MISSING: u8 = 0;
pub const DISP_CLUSTER: u8 = 1;
pub const DISP_CENTER: u8 = 2;
pub const DISP_OTHER: u8 = 3;

pub const CLUSTER_UUID: &str = "Cluster_Display";
pub const CENTER_UUID: &str = "Center_Display";

/// `ack=` 코드: 0 없음/대기, 1 `asn`이 요청 psn 이상, 2 `asn` 없는 ACK, 3 재시도 소진, 4 이전 세대·이전 psn ACK(무시).
pub const ACK_NONE: u8 = 0;
pub const ACK_ASN: u8 = 1;
pub const ACK_NO_ASN: u8 = 2;
pub const ACK_TIMEOUT: u8 = 3;
pub const ACK_STALE: u8 = 4;

/// `why=` 코드(센터 `RequestLayout` 무송신 사유): 0 송신, 1 진단 프로필로 비활성, 2 목표 밝기 없음,
/// 3 센터 패널 미준비, 4 검증된 레이아웃 없음, 5 용량·인코딩 fail-closed.
pub const SKIP_NONE: u8 = 0;
pub const SKIP_DISABLED: u8 = 1;
pub const SKIP_NO_TARGET: u8 = 2;
pub const SKIP_NOT_READY: u8 = 3;
pub const SKIP_NO_LAYOUT: u8 = 4;
pub const SKIP_CAPACITY: u8 = 5;

/// 센터 DDP 외관 값: 라이트 0, 다크 1(`rawAppearanceMode`·`appearanceMode` 모두 같은 정수).
pub const APPEARANCE_LIGHT: u8 = 0;
pub const APPEARANCE_DARK: u8 = 1;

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

/// 진단 행의 디스플레이·센터 요청 숫자 확장(모두 0..99 또는 -1 범위의 작은 정수).
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct DiagExt {
    /// `DISP_*`.
    pub disp: u8,
    /// 센터 DDP 목표를 게시한 CarPlay 세션 세대(`cpinfo_appear`·`cpappear`의 `gen=`, 0 = 목표 없음).
    pub gen: u32,
    /// 해당 디스플레이 채널의 uiSync session 번호(0..99999).
    pub ssn: u32,
    /// 센터 `RequestLayout` 누적 순번(0 = 해당 없음).
    pub rq: u32,
    /// `rawAppearanceMode`(-1 해당 없음).
    pub raw: i8,
    /// `appearanceMode`(-1 해당 없음).
    pub res: i8,
    /// `ACK_*`.
    pub ack: u8,
    /// 센터 패널 협상: 0 없음, 1 RESET 수신·완료 대기, 2 준비.
    pub cneg: u8,
    /// 센터 레이아웃 검증 비트: 1 layoutID, 2 paletteID, 4 activeComponents.
    pub lay: u8,
    /// `SKIP_*`.
    pub why: u8,
    /// 진단 프로필 코드(0 기본 DDP).
    pub prof: u8,
}

impl DiagExt {
    pub const NONE: Self = Self {
        disp: DISP_CLUSTER,
        gen: 0,
        ssn: 0,
        rq: 0,
        raw: -1,
        res: -1,
        ack: ACK_NONE,
        cneg: 0,
        lay: 0,
        why: SKIP_NONE,
        prof: 0,
    };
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
    pub ext: DiagExt,
}

/// `cpuisync v=2` 한 행의 최대 길이(NUL 포함).
pub const DIAG_ROW_CAP: usize = 256;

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
            ext: DiagExt::NONE,
        }
    }

    #[must_use]
    pub const fn with_ext(mut self, ext: DiagExt) -> Self {
        self.ext = ext;
        self
    }

    /// `out`에 NUL 종료 `cpuisync v=2 ...` ASCII 문자열을 기록하고 NUL 제외 길이를 반환한다.
    pub fn format(&self, out: &mut [u8; DIAG_ROW_CAP]) -> usize {
        struct Buf<'a> {
            dst: &'a mut [u8; DIAG_ROW_CAP],
            len: usize,
        }
        impl Buf<'_> {
            fn push(&mut self, part: &[u8]) {
                for &b in part {
                    if self.len >= DIAG_ROW_CAP.saturating_sub(1) {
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
        let e = self.ext;
        buf.push(b" disp=");
        buf.push_u32(u32::from(e.disp.min(3)));
        buf.push(b" gen=");
        buf.push_u32(e.gen);
        buf.push(b" ssn=");
        buf.push_u32(e.ssn.min(99_999));
        buf.push(b" rq=");
        buf.push_u32(e.rq.min(999_999));
        buf.push(b" raw=");
        buf.push_i32(i32::from(e.raw.clamp(-1, 1)));
        buf.push(b" res=");
        buf.push_i32(i32::from(e.res.clamp(-1, 1)));
        buf.push(b" ack=");
        buf.push_u32(u32::from(e.ack.min(4)));
        buf.push(b" cneg=");
        buf.push_u32(u32::from(e.cneg.min(2)));
        buf.push(b" lay=");
        buf.push_u32(u32::from(e.lay.min(7)));
        buf.push(b" why=");
        buf.push_u32(u32::from(e.why.min(5)));
        buf.push(b" prof=");
        buf.push_u32(u32::from(e.prof.min(7)));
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
        let mut buf = [0u8; DIAG_ROW_CAP];
        let n = row.format(&mut buf);
        if n > 0 && buf.get(n) == Some(&0) {
            // SAFETY: the formatted row is explicitly terminated inside buf.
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

pub const START_LAYOUT_TRANSITION: u64 = 0x03;
pub const REQUEST_LAYOUT: u64 = 0x05;
pub const GIVE_FOCUS: u64 = 0x07;
pub const REQUEST_FOCUS: u64 = 0x08;
pub const PALETTE_CHANGE: u64 = 0x10;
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
/// 봉투 헤더 bplist 스크래치. 최대 `RequestLayout` 명령(`LAYOUT_CMD_CAP`)과 헤더 필드를 함께 담는다.
const BPLIST_SCRATCH_CAP: usize = 2048;
const CMD_SCRATCH_CAP: usize = 256;
/// 센터 `RequestLayout` 내부 명령 bplist 상한. 최악 입력(64 B 레이아웃·팔레트, 8 구역 48 B)도 들어간다.
pub const LAYOUT_CMD_CAP: usize = 1536;
/// 레이아웃·팔레트 식별자: 출력 가능한 ASCII 1..=63 B.
const LAYOUT_TEXT_CAP: usize = 64;
/// `activeComponents` 구역·구성요소 이름: 출력 가능한 ASCII 1..=47 B.
const ACTIVE_TEXT_CAP: usize = 48;
/// `activeComponents` 최대 구역 수.
pub const ACTIVE_MAX: usize = 8;
/// ACK가 없을 때 같은 값을 다시 보내기까지의 폴링 횟수(250 ms 펌프 기준 약 2 s).
pub const RETRY_POLLS: u8 = 8;
/// 같은 목표 값의 최대 송신 횟수(최초 1 + 재시도 2).
pub const MAX_ATTEMPTS: u8 = 3;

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

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
enum Which {
    Cluster,
    Center,
}

/// 디스플레이 채널 하나의 스칼라 상태(0 바이트 = 초기 상태).
#[derive(Clone, Copy, Debug)]
#[cfg_attr(not(target_os = "android"), derive(Default, PartialEq, Eq))]
struct Scalars {
    panel_len: usize,
    panel_entries: usize,
    phone_id_bits: u64,
    session: u64,
    next_tx: u64,
    last_rx: u64,
    version: u64,
    phone_id_tag: u8,
    ready: bool,
    awaiting_reset_complete: bool,
    reset_seen: bool,
}

impl Scalars {
    const NEW: Self = Self {
        panel_len: 0,
        panel_entries: 0,
        phone_id_bits: 0,
        session: 0,
        next_tx: 0,
        last_rx: 0,
        version: 0,
        phone_id_tag: PHONE_ID_NONE,
        ready: false,
        awaiting_reset_complete: false,
        reset_seen: false,
    };

    /// `cneg=` 코드.
    const fn negotiation(&self) -> u8 {
        if self.ready {
            2
        } else if self.reset_seen {
            1
        } else {
            0
        }
    }
}

/// `displayUUID` 하나의 독립 세션: 스칼라·원 패널 봉투·폰 식별자.
#[derive(Clone, Debug)]
struct Channel {
    s: Scalars,
    panel_raw: [u8; PANEL_RAW_CAP],
    phone_id_raw: [u8; PHONE_ID_CAP],
}

impl Channel {
    const NEW: Self = Self {
        s: Scalars::NEW,
        panel_raw: [0u8; PANEL_RAW_CAP],
        phone_id_raw: [0u8; PHONE_ID_CAP],
    };

    fn reopen(&mut self) {
        self.s = Scalars::NEW;
    }
}

/// 출력 가능한 ASCII 식별자(길이 0 = 미설정).
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
struct Text<const N: usize> {
    len: u8,
    bytes: [u8; N],
}

impl<const N: usize> Text<N> {
    const EMPTY: Self = Self { len: 0, bytes: [0u8; N] };

    fn valid(s: &str) -> bool {
        let b = s.as_bytes();
        !b.is_empty() && b.len() < N && b.iter().all(|c| (0x20..=0x7e).contains(c))
    }

    fn set(&mut self, s: &str) -> bool {
        if !Self::valid(s) {
            return false;
        }
        let b = s.as_bytes();
        let Ok(len) = u8::try_from(b.len()) else {
            return false;
        };
        let Some(dst) = self.bytes.get_mut(..b.len()) else {
            return false;
        };
        dst.copy_from_slice(b);
        if let Some(tail) = self.bytes.get_mut(b.len()..) {
            tail.fill(0);
        }
        self.len = len;
        true
    }

    fn as_str(&self) -> Option<&str> {
        let s = self.bytes.get(..usize::from(self.len))?;
        if s.is_empty() {
            return None;
        }
        core::str::from_utf8(s).ok()
    }

    const fn is_set(&self) -> bool {
        self.len != 0
    }
}

/// 폰이 센터 봉투의 `0x03`(layoutID/paletteID/activeComponents)·`0x10`(palette)으로 알린 현재 레이아웃.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
struct CenterLayout {
    layout: Text<LAYOUT_TEXT_CAP>,
    palette: Text<LAYOUT_TEXT_CAP>,
    zones: [Text<ACTIVE_TEXT_CAP>; ACTIVE_MAX],
    components: [Text<ACTIVE_TEXT_CAP>; ACTIVE_MAX],
    active_len: u8,
    active_known: bool,
}

impl CenterLayout {
    const EMPTY: Self = Self {
        layout: Text::EMPTY,
        palette: Text::EMPTY,
        zones: [Text::EMPTY; ACTIVE_MAX],
        components: [Text::EMPTY; ACTIVE_MAX],
        active_len: 0,
        active_known: false,
    };

    const fn bits(&self) -> u8 {
        let mut bits = 0u8;
        if self.layout.is_set() {
            bits |= 1;
        }
        if self.palette.is_set() {
            bits |= 2;
        }
        if self.active_known {
            bits |= 4;
        }
        bits
    }

    const fn complete(&self, active_optional: bool) -> bool {
        self.layout.is_set() && self.palette.is_set() && (self.active_known || active_optional)
    }

    /// activeComponents는 순서가 없는 사전이다. 폰이 키 순서만 바꿔 반송해도 새 요청을 만들지 않는다.
    fn same_configuration(&self, other: &Self) -> bool {
        self.layout == other.layout
            && self.palette == other.palette
            && self.active_known == other.active_known
            && self.active_len == other.active_len
            && self.zones.iter().zip(&self.components).take(usize::from(self.active_len)).all(|entry| {
                other.zones.iter().zip(&other.components).take(usize::from(other.active_len)).any(|e| e == entry)
            })
    }

    fn clear_active(&mut self) {
        self.zones = [Text::EMPTY; ACTIVE_MAX];
        self.components = [Text::EMPTY; ACTIVE_MAX];
        self.active_len = 0;
        self.active_known = false;
    }
}

/// 센터 `RequestLayout` 능동 송신 상태(최신 값 우선 단일 슬롯).
#[derive(Clone, Copy, Debug)]
#[cfg_attr(not(target_os = "android"), derive(Default, PartialEq, Eq))]
struct CenterRequest {
    target_valid: bool,
    target: u8,
    owner: u32,
    /// 현재 센터 세션에 마지막으로 보낸 값 + 1(0 = 아직 없음).
    sent: u8,
    pending: bool,
    pending_psn: u64,
    attempts: u8,
    wait: u8,
    ack: u8,
    seq: u32,
    /// 마지막으로 진단에 남긴 무송신 사유 + 1(0 = 없음). 같은 사유 반복 기록을 막는다.
    last_skip: u8,
}

impl CenterRequest {
    const NEW: Self = Self {
        target_valid: false,
        target: 0,
        owner: 0,
        sent: 0,
        pending: false,
        pending_psn: 0,
        attempts: 0,
        wait: 0,
        ack: ACK_NONE,
        seq: 0,
        last_skip: 0,
    };

    /// 대기 중인 송신·재시도를 취소하고 다음 기회에 다시 보내도록 한다(순번은 유지).
    fn cancel(&mut self) {
        self.sent = 0;
        self.pending = false;
        self.pending_psn = 0;
        self.attempts = 0;
        self.wait = 0;
        self.ack = ACK_NONE;
    }
}

#[derive(Clone, Copy)]
struct Saved {
    scalars: Scalars,
    phone_pref_val: i8,
    has_phone_pref: bool,
    request: CenterRequest,
}

/// 포트 7135 단일 채널의 고정 크기 `#![no_std]` `UiSync` 상태기(디스플레이별 독립 세션).
/// 모든 초기 필드가 0 바이트여서 정적 배치 시 `.data`가 아닌 `.bss`에 놓인다.
#[derive(Clone, Debug)]
pub struct UiSyncState {
    cluster: Channel,
    center: Channel,
    phone_pref_val: i8,
    has_phone_pref: bool,
    /// 진단 프로필(R/M0/M2)이 센터 참여를 끈 연결: 센터 봉투를 r6처럼 세기만 한다.
    center_off: bool,
    /// 진단 프로필(DA): 폰이 activeComponents를 알리지 않았을 때 그 키를 생략하고 보낸다.
    active_optional: bool,
    profile: u8,
    /// 이 7135 연결이 인수한 lane 3 키의 CarPlay 세션 세대(0 = 미결속: 능동 송신 없음).
    bound_gen: u32,
    layout: CenterLayout,
    staged: CenterLayout,
    staged_dirty: bool,
    request: CenterRequest,
    rx_counts: [[u16; 4]; 4],
    scratch_panel: [u8; PANEL_RAW_CAP],
    scratch_bplist: [u8; BPLIST_SCRATCH_CAP],
    scratch_cmd: [u8; LAYOUT_CMD_CAP],
}

impl Default for UiSyncState {
    fn default() -> Self {
        Self::new()
    }
}

fn display_class(frame: &OpackDocRef<'_, '_>) -> u8 {
    if !frame.is_root_dict() {
        return DISP_MISSING;
    }
    match frame.root_dict_get_str("displayUUID") {
        Some(CLUSTER_UUID) => DISP_CLUSTER,
        Some(CENTER_UUID) => DISP_CENTER,
        Some(_) => DISP_OTHER,
        None => DISP_MISSING,
    }
}

fn ascii_str<'a>(doc: &BplistDoc<'a>, obj: ObjRef) -> Option<&'a str> {
    match doc.value(obj)? {
        BplistValue::Str(BplistStr::Utf8(s)) => Some(s),
        _ => None,
    }
}

fn dict_ascii<'a>(doc: &BplistDoc<'a>, dict: ObjRef, key: &str) -> Option<&'a str> {
    match doc.dict_get_str(dict, key)? {
        BplistStr::Utf8(s) => Some(s),
        BplistStr::Utf16Be(_) => None,
    }
}

impl UiSyncState {
    #[must_use]
    pub const fn new() -> Self {
        Self {
            cluster: Channel::NEW,
            center: Channel::NEW,
            phone_pref_val: 0,
            has_phone_pref: false,
            center_off: false,
            active_optional: false,
            profile: 0,
            bound_gen: 0,
            layout: CenterLayout::EMPTY,
            staged: CenterLayout::EMPTY,
            staged_dirty: false,
            request: CenterRequest::NEW,
            rx_counts: [[0u16; 4]; 4],
            scratch_panel: [0u8; PANEL_RAW_CAP],
            scratch_bplist: [0u8; BPLIST_SCRATCH_CAP],
            scratch_cmd: [0u8; LAYOUT_CMD_CAP],
        }
    }

    /// Check the fields individually. Rust may leave padding uninitialized
    /// even in a value whose fields are all zero, or after moving that value.
    #[cfg(not(target_os = "android"))]
    #[doc(hidden)]
    pub fn cleared_for_test(&self) -> bool {
        let Self {
            cluster, center, phone_pref_val, has_phone_pref, center_off, active_optional,
            profile, bound_gen, layout, staged, staged_dirty, request, rx_counts,
            scratch_panel, scratch_bplist, scratch_cmd,
        } = self;
        [cluster, center].into_iter().all(|Channel { s, panel_raw, phone_id_raw }| {
            *s == Scalars::default() && panel_raw.iter().chain(phone_id_raw).all(|&b| b == 0)
        }) && *phone_pref_val == 0 && !has_phone_pref && !center_off && !active_optional
            && *profile == 0 && *bound_gen == 0 && *layout == CenterLayout::EMPTY
            && *staged == CenterLayout::EMPTY && !staged_dirty
            && *request == CenterRequest::default() && *rx_counts == [[0; 4]; 4]
            && scratch_panel.iter().chain(scratch_bplist).chain(scratch_cmd).all(|&b| b == 0)
    }

    /// 언바인드 시 모든 버퍼와 상태(구조체 패딩 포함)를 `write_volatile`로 0 소거한다.
    pub fn clear(&mut self) {
        *self = Self::new();
        let ptr = core::ptr::from_mut(self).cast::<u8>();
        let len = core::mem::size_of::<Self>();
        for i in 0..len {
            // SAFETY: i is inside the exclusive object. All fields are integers,
            // bools or arrays thereof, and zero is their valid initial state.
            // The wipe writes every byte without ever reading padding.
            unsafe { core::ptr::write_volatile(ptr.add(i), 0) };
        }
        core::sync::atomic::compiler_fence(core::sync::atomic::Ordering::SeqCst);
    }

    /// 채널 재연결 시 두 디스플레이의 세션·시퀀스·패널·식별자와 센터 레이아웃·송신 대기열을 초기화한다
    /// (`phone_pref`는 `UiSync.java::reopen`과 동일하게 유지). 센터 참여 설정은 기본(참여)으로 돌아간다.
    pub fn reopen(&mut self) {
        self.cluster.reopen();
        self.center.reopen();
        self.center_off = false;
        self.active_optional = false;
        self.profile = 0;
        self.bound_gen = 0;
        self.layout = CenterLayout::EMPTY;
        self.staged = CenterLayout::EMPTY;
        self.staged_dirty = false;
        let seq = self.request.seq;
        self.request = CenterRequest::NEW;
        self.request.seq = seq;
        self.rx_counts = [[0u16; 4]; 4];
    }

    /// 연결 단위로 고정한 진단 프로필을 적용한다. `join=false`이면 센터 봉투를 r6처럼 응답 없이 세기만 하고
    /// 대기 중인 센터 송신을 취소한다. `active_optional`은 activeComponents 없이도 보내는 DA 비교 프로필이다.
    pub fn configure_center(&mut self, profile: u8, join: bool, active_optional: bool) {
        self.profile = profile.min(7);
        self.active_optional = active_optional;
        if self.center_off != !join {
            self.center_off = !join;
            self.center.reopen();
            self.layout = CenterLayout::EMPTY;
            self.staged = CenterLayout::EMPTY;
            self.request.cancel();
        }
    }

    /// 이 연결이 인수한 lane 3 키의 세션 세대로 결속한다(연결 재개 직후 1회). 0이면 능동 송신이 없다.
    pub fn bind_generation(&mut self, generation: u32) {
        if self.bound_gen != generation {
            self.bound_gen = generation;
            self.request.cancel();
            self.request.target_valid = false;
        }
    }

    /// 결속된 세션 세대(0 = 미결속).
    #[must_use]
    pub const fn bound_generation(&self) -> u32 {
        self.bound_gen
    }

    /// 세션 외관 해석기가 게시한 센터 DDP 목표(0 라이트, 1 다크)와 게시소의 최신 세션 세대. `None`은 S2가 아니거나
    /// 밝기를 모르는 상태다: 대기 중인 송신과 재시도를 즉시 취소하고 다음 유효 값에서 다시 보낸다. 게시 세대가 이
    /// 연결이 인수한 키의 세대와 다르면(이전 세션의 연결·세션 봉투·레이아웃) 목표가 없는 것으로 다룬다.
    pub fn set_center_target(&mut self, target: Option<u8>, generation: u32) {
        let current = generation != 0 && generation == self.bound_gen;
        match target {
            Some(appearance) if appearance <= APPEARANCE_DARK && current => {
                if !self.request.target_valid || self.request.owner != generation {
                    self.request.cancel();
                }
                self.request.target_valid = true;
                self.request.target = appearance;
                self.request.owner = generation;
            }
            _ => {
                if self.request.target_valid || self.request.pending {
                    self.request.cancel();
                }
                self.request.target_valid = false;
            }
        }
    }

    #[must_use]
    pub const fn session(&self) -> u64 {
        self.cluster.s.session
    }

    #[must_use]
    pub const fn next_tx(&self) -> u64 {
        self.cluster.s.next_tx
    }

    #[must_use]
    pub const fn last_rx(&self) -> u64 {
        self.cluster.s.last_rx
    }

    #[must_use]
    pub const fn version(&self) -> u64 {
        self.cluster.s.version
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
        self.cluster.s.ready
    }

    #[must_use]
    pub const fn is_awaiting_reset_complete(&self) -> bool {
        self.cluster.s.awaiting_reset_complete
    }

    #[must_use]
    pub const fn center_session(&self) -> u64 {
        self.center.s.session
    }

    #[must_use]
    pub const fn center_next_tx(&self) -> u64 {
        self.center.s.next_tx
    }

    #[must_use]
    pub const fn center_last_rx(&self) -> u64 {
        self.center.s.last_rx
    }

    #[must_use]
    pub const fn center_ready(&self) -> bool {
        self.center.s.ready
    }

    /// 센터 패널 협상 코드(`cneg=`): 0 없음, 1 RESET 수신, 2 준비.
    #[must_use]
    pub const fn center_negotiation(&self) -> u8 {
        self.center.s.negotiation()
    }

    /// 센터 레이아웃 검증 비트(`lay=`).
    #[must_use]
    pub const fn center_layout_bits(&self) -> u8 {
        self.layout.bits()
    }

    /// 마지막으로 보낸 센터 DDP 값(0 라이트, 1 다크), 없으면 `None`.
    #[must_use]
    pub const fn center_sent(&self) -> Option<u8> {
        match self.request.sent {
            1 => Some(APPEARANCE_LIGHT),
            2 => Some(APPEARANCE_DARK),
            _ => None,
        }
    }

    #[must_use]
    pub const fn center_pending(&self) -> bool {
        self.request.pending
    }

    #[must_use]
    pub const fn center_ack(&self) -> u8 {
        self.request.ack
    }

    #[must_use]
    pub const fn center_requests(&self) -> u32 {
        self.request.seq
    }

    /// 디스플레이 분류(`DISP_*`)·와이어 종류(`DIAG_PKG_*`)별 수신 수(포화 카운터).
    #[must_use]
    pub fn rx_count(&self, disp: u8, pkg: u8) -> u16 {
        self.rx_counts
            .get(usize::from(disp))
            .and_then(|row| row.get(usize::from(pkg)))
            .copied()
            .unwrap_or(0)
    }

    fn channel(&self, which: Which) -> &Channel {
        match which {
            Which::Cluster => &self.cluster,
            Which::Center => &self.center,
        }
    }

    fn channel_mut(&mut self, which: Which) -> &mut Channel {
        match which {
            Which::Cluster => &mut self.cluster,
            Which::Center => &mut self.center,
        }
    }

    fn ext(&self, which: Which) -> DiagExt {
        let ch = self.channel(which);
        DiagExt {
            disp: match which {
                Which::Cluster => DISP_CLUSTER,
                Which::Center => DISP_CENTER,
            },
            gen: if self.request.target_valid { self.request.owner } else { 0 },
            ssn: u32::try_from(ch.s.session).unwrap_or(u32::MAX),
            rq: 0,
            raw: -1,
            res: -1,
            ack: ACK_NONE,
            cneg: self.center.s.negotiation(),
            lay: if which == Which::Center && self.staged_dirty {
                self.staged.bits()
            } else {
                self.layout.bits()
            },
            why: SKIP_NONE,
            prof: self.profile,
        }
    }

    fn count_rx(&mut self, disp: u8, pkg: Option<u8>) {
        let Some(pkg) = pkg else { return };
        if let Some(slot) = self
            .rx_counts
            .get_mut(usize::from(disp))
            .and_then(|row| row.get_mut(usize::from(pkg)))
        {
            *slot = slot.saturating_add(1);
        }
    }

    fn save_phone_id(&mut self, which: Which, doc: &BplistDoc<'_>, header: ObjRef) -> Result<(), UiSyncError> {
        let ch = self.channel_mut(which);
        let Some(val) = doc.dict_get_value(header, "id") else {
            ch.s.phone_id_tag = PHONE_ID_NONE;
            ch.s.phone_id_bits = 0;
            return Ok(());
        };
        match val {
            BplistValue::Null | BplistValue::Array { .. } | BplistValue::Dict { .. } => {
                ch.s.phone_id_tag = PHONE_ID_NONE;
                ch.s.phone_id_bits = 0;
            }
            BplistValue::Bool(b) => {
                ch.s.phone_id_tag = PHONE_ID_BOOL;
                ch.s.phone_id_bits = u64::from(b);
            }
            BplistValue::Int(n) => {
                ch.s.phone_id_tag = PHONE_ID_INT;
                ch.s.phone_id_bits = n as u64;
            }
            BplistValue::Real(r) => {
                ch.s.phone_id_tag = PHONE_ID_REAL;
                ch.s.phone_id_bits = r.to_bits();
            }
            BplistValue::Str(BplistStr::Utf8(s)) => {
                let bytes = s.as_bytes();
                let dst = ch
                    .phone_id_raw
                    .get_mut(..bytes.len())
                    .ok_or(UiSyncError::Capacity)?;
                dst.copy_from_slice(bytes);
                ch.s.phone_id_tag = PHONE_ID_UTF8;
                ch.s.phone_id_bits = bytes.len() as u64;
            }
            BplistValue::Str(BplistStr::Utf16Be(raw)) => {
                let dst = ch
                    .phone_id_raw
                    .get_mut(..raw.len())
                    .ok_or(UiSyncError::Capacity)?;
                dst.copy_from_slice(raw);
                ch.s.phone_id_tag = PHONE_ID_UTF16BE;
                ch.s.phone_id_bits = raw.len() as u64;
            }
            BplistValue::Data(raw) => {
                let dst = ch
                    .phone_id_raw
                    .get_mut(..raw.len())
                    .ok_or(UiSyncError::Capacity)?;
                dst.copy_from_slice(raw);
                ch.s.phone_id_tag = PHONE_ID_DATA;
                ch.s.phone_id_bits = raw.len() as u64;
            }
        }
        Ok(())
    }

    const fn snapshot(&self, which: Which) -> Saved {
        Saved {
            scalars: match which {
                Which::Cluster => self.cluster.s,
                Which::Center => self.center.s,
            },
            phone_pref_val: self.phone_pref_val,
            has_phone_pref: self.has_phone_pref,
            request: self.request,
        }
    }

    fn restore(&mut self, which: Which, saved: Saved) {
        self.channel_mut(which).s = saved.scalars;
        self.phone_pref_val = saved.phone_pref_val;
        self.has_phone_pref = saved.has_phone_pref;
        self.request = saved.request;
        self.staged_dirty = false;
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

    /// `which` 채널의 세션 번호로 응답 봉투 하나를 `out[cursor..]`에 `[u32 LE len][opack]`로 덧붙인다.
    /// 패널 봉투는 `scratch_panel[..staged_panel_len]`(그 디스플레이의 원 봉투)을 그대로 쓴다.
    #[allow(clippy::too_many_arguments)]
    fn write_reply_frame(
        &mut self,
        which: Which,
        kind: u64,
        with_version: Option<u64>,
        include_id: bool,
        cmd_data: Option<&[u8]>,
        layout_cmd_len: Option<usize>,
        staged_panel_len: usize,
        staged_panel_entries: usize,
        out: &mut [u8],
        cursor: &mut usize,
    ) -> Result<(), UiSyncError> {
        let Channel { s, phone_id_raw, .. } = match which {
            Which::Cluster => &mut self.cluster,
            Which::Center => &mut self.center,
        };
        let session = s.session;
        let next_tx = s.next_tx;
        let last_rx = s.last_rx;
        let scratch_bplist = &mut self.scratch_bplist;
        let scratch_panel = &self.scratch_panel;
        let layout_cmd = match layout_cmd_len {
            Some(n) => Some(self.scratch_cmd.get(..n).ok_or(UiSyncError::Capacity)?),
            None => cmd_data,
        };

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
            if let Some(id_val) = Self::phone_id_encode_from(s.phone_id_tag, s.phone_id_bits, phone_id_raw) {
                if let Some(slot) = entries.get_mut(count) {
                    *slot = ("id", id_val);
                    count = count.saturating_add(1);
                }
            }
        }
        if let Some(data_bytes) = layout_cmd {
            if let Some(slot) = entries.get_mut(count) {
                *slot = ("data", BplistEncode::Data(data_bytes));
                count = count.saturating_add(1);
            }
        }

        let active_entries = entries.get(..count).ok_or(UiSyncError::Capacity)?;
        let header_root = BplistEncode::Dict(active_entries);
        // 용량 사전 계산: 헤더가 스크래치를 넘으면 기록 전에 fail-closed.
        let header_need = bplist::encoded_len(&header_root).map_err(|_| UiSyncError::Capacity)?;
        if header_need > scratch_bplist.len() {
            return Err(UiSyncError::Capacity);
        }
        let header_len = bplist::encode(&header_root, scratch_bplist).map_err(|e| match e {
            BplistError::Capacity => UiSyncError::Capacity,
            other => UiSyncError::Bplist(other),
        })?;
        if header_len != header_need {
            return Err(UiSyncError::Capacity);
        }
        let header_bytes = scratch_bplist.get(..header_len).ok_or(UiSyncError::Capacity)?;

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
        s.next_tx = next_tx.wrapping_add(1);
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

    /// 센터 DDP `RequestLayout`(내부 command `type=5`)을 `buf`에 인코딩한다. `data`에는 폰이 알린
    /// `layoutID`·`paletteID`·(검증된) `activeComponents`와 형제 Swift Int 키 `rawAppearanceMode`·
    /// `appearanceMode`를 같은 정수로 기록한다. 사전 계산한 크기가 `buf`를 넘거나 레이아웃이 불완전하면 오류.
    fn encode_request_layout(
        layout: &CenterLayout,
        appearance: u8,
        active_optional: bool,
        buf: &mut [u8; LAYOUT_CMD_CAP],
    ) -> Result<usize, UiSyncError> {
        if appearance > APPEARANCE_DARK || !layout.complete(active_optional) {
            return Err(UiSyncError::Capacity);
        }
        let layout_id = layout.layout.as_str().ok_or(UiSyncError::Capacity)?;
        let palette_id = layout.palette.as_str().ok_or(UiSyncError::Capacity)?;
        let mut active = [("", BplistEncode::Null); ACTIVE_MAX];
        let active_len = usize::from(layout.active_len).min(ACTIVE_MAX);
        if layout.active_known {
            for ((slot, zone), component) in active
                .iter_mut()
                .zip(layout.zones.iter())
                .zip(layout.components.iter())
                .take(active_len)
            {
                *slot = (
                    zone.as_str().ok_or(UiSyncError::Capacity)?,
                    BplistEncode::Str(component.as_str().ok_or(UiSyncError::Capacity)?),
                );
            }
        }
        let mode = i64::from(appearance);
        let active_slice = active.get(..active_len).ok_or(UiSyncError::Capacity)?;
        let mut data = [("", BplistEncode::Null); 7];
        data[0] = ("layoutID", BplistEncode::Str(layout_id));
        data[1] = ("paletteID", BplistEncode::Str(palette_id));
        data[2] = ("rawAppearanceMode", BplistEncode::Int(mode));
        data[3] = ("appearanceMode", BplistEncode::Int(mode));
        data[4] = ("fadeInNewLayout", BplistEncode::Bool(true));
        data[5] = ("fadeOutOldLayout", BplistEncode::Bool(true));
        let mut count = 6usize;
        if layout.active_known {
            data[6] = ("activeComponents", BplistEncode::Dict(active_slice));
            count = 7;
        }
        let data_slice = data.get(..count).ok_or(UiSyncError::Capacity)?;
        let top = [
            ("type", BplistEncode::Int(REQUEST_LAYOUT as i64)),
            ("data", BplistEncode::Dict(data_slice)),
        ];
        let root = BplistEncode::Dict(&top);
        let need = bplist::encoded_len(&root).map_err(|_| UiSyncError::Capacity)?;
        if need > buf.len() {
            return Err(UiSyncError::Capacity);
        }
        let n = bplist::encode(&root, buf).map_err(|e| match e {
            BplistError::Capacity => UiSyncError::Capacity,
            other => UiSyncError::Bplist(other),
        })?;
        if n != need {
            return Err(UiSyncError::Capacity);
        }
        Ok(n)
    }

    fn write_meta_header(&self, meta: StepMeta, out: &mut [u8]) -> Result<(), UiSyncError> {
        let header = out
            .get_mut(..STEP_HEADER_BYTES)
            .ok_or(UiSyncError::Capacity)?;
        let session_clamped = self.cluster.s.session.min(99) as u8;
        header.copy_from_slice(&[
            meta.taken_pref as u8,
            u8::from(self.cluster.s.ready),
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
    ///
    /// 출력 헤더 8 B는 r6와 같이 클러스터 의미만 싣는다. 센터 봉투의 응답은 같은 길이 접두 프레임으로
    /// 뒤에 붙는다(`reply_count`에 포함). 센터 봉투의 손상·용량 오류는 채널을 끊지 않고 무응답으로 끝난다.
    pub fn step_with_scratch(
        &mut self,
        message: &[u8],
        out: &mut [u8],
        opack_seen: &mut [u32; opack::MAX_REMEMBERED],
    ) -> Result<usize, UiSyncError> {
        if out.len() < STEP_HEADER_BYTES {
            return Err(UiSyncError::Capacity);
        }
        let meta = StepMeta::default();

        let frame = opack::validate_with_scratch(message, opack_seen)?;
        let disp = display_class(&frame);
        let which = match disp {
            DISP_CLUSTER => Which::Cluster,
            DISP_CENTER if !self.center_off => Which::Center,
            _ => {
                // 그 밖의 디스플레이(또는 진단 프로필로 꺼진 센터)는 r6처럼 상태를 바꾸지 않는다. 수신 사실만 센다.
                let row = foreign_row(&frame, disp);
                self.count_rx(disp, row.map(|r| r.pkg));
                self.write_meta_header(meta, out)?;
                if let Some(mut r) = row {
                    r.ext.cneg = self.center.s.negotiation();
                    r.ext.lay = self.layout.bits();
                    r.ext.prof = self.profile;
                    r.ext.why = if disp == DISP_CENTER { SKIP_DISABLED } else { SKIP_NONE };
                    emit_diag_row(r);
                }
                return Ok(STEP_HEADER_BYTES);
            }
        };
        match which {
            Which::Cluster => self.step_channel(Which::Cluster, &frame, meta, out),
            Which::Center => {
                // 센터 처리 실패는 클러스터 차로(7135 연결)를 끊지 않는다: 원복 후 무응답.
                match self.step_channel(Which::Center, &frame, meta, out) {
                    Ok(n) => Ok(n),
                    Err(_) => {
                        self.write_meta_header(StepMeta::default(), out)?;
                        Ok(STEP_HEADER_BYTES)
                    }
                }
            }
        }
    }

    fn step_channel(
        &mut self,
        which: Which,
        frame: &OpackDocRef<'_, '_>,
        mut meta: StepMeta,
        out: &mut [u8],
    ) -> Result<usize, UiSyncError> {
        let disp = match which {
            Which::Cluster => DISP_CLUSTER,
            Which::Center => DISP_CENTER,
        };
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

        // 출력 버퍼 용량 부족 등 사후 오류 시에도 채널의 panel_raw와 스칼라 상태를 오염시키지 않도록
        // scratch_panel에 먼저 기록하고 스칼라 스냅숏으로 원자적 롤백을 보장한다.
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
        self.count_rx(disp, msg_type.and_then(diag_pkg_code));

        let saved = self.snapshot(which);
        let saved_id = if msg_type == Some(RESET) {
            Some(self.channel(which).phone_id_raw)
        } else {
            None
        };
        if which == Which::Center {
            self.staged = self.layout;
            self.staged_dirty = false;
        }

        let result = self.apply_validated_step(
            which,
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
        let cursor = match result.and_then(|c| self.write_meta_header(meta, out).map(|()| c)) {
            Ok(c) => c,
            Err(err) => {
                self.restore(which, saved);
                if let Some(prev_id) = saved_id {
                    self.channel_mut(which).phone_id_raw = prev_id;
                }
                return Err(err);
            }
        };

        if which == Which::Center && (meta.center_rejected || !self.staged_dirty) {
            // 센터 송신용 봉투는 레이아웃과 함께만 교체한다. ACK·일반 명령은 응답만 처리한다.
            self.staged_dirty = false;
            for row in meta.diag_rows.into_iter().flatten() {
                emit_diag_row(row);
            }
            return Ok(cursor);
        }
        let Channel { s, panel_raw, .. } = match which {
            Which::Cluster => &mut self.cluster,
            Which::Center => &mut self.center,
        };
        for (d, &src) in panel_raw.iter_mut().zip(self.scratch_panel.iter()).take(panel_len) {
            *d = src;
        }
        s.panel_len = panel_len;
        s.panel_entries = panel_entries;
        if which == Which::Center && self.staged_dirty {
            self.layout = self.staged;
            self.staged_dirty = false;
        }
        for row in meta.diag_rows.into_iter().flatten() {
            emit_diag_row(row);
        }
        Ok(cursor)
    }

    #[allow(clippy::too_many_arguments)]
    fn apply_validated_step(
        &mut self,
        which: Which,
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
        let session = self.channel(which).s.session;
        let ext = self.ext(which);

        if msg_type == Some(RESET) {
            meta.push_diag(UiSyncDiagRow::new(0, DIAG_PKG_RESET, -1, -1, -1, -1, 0, 0).with_ext(ext));
            let s = self.channel(which).s;
            if !(s.awaiting_reset_complete && s.next_tx == 2) {
                {
                    let ch = &mut self.channel_mut(which).s;
                    ch.session = ch.session.wrapping_add(1);
                    ch.next_tx = 1;
                    ch.last_rx = 0;
                    ch.ready = false;
                    ch.awaiting_reset_complete = true;
                    ch.reset_seen = true;
                }
                if which == Which::Center {
                    // 새 센터 세션: 이전 세션의 레이아웃과 송신·재시도는 이 세션의 근거가 아니다.
                    self.staged = CenterLayout::EMPTY;
                    self.staged_dirty = true;
                    self.request.cancel();
                }
                self.save_phone_id(which, header_doc, header)?;
                self.write_reply_frame(
                    which,
                    RESET,
                    Some(VERSION),
                    true,
                    None,
                    None,
                    panel_len,
                    panel_entries,
                    out,
                    &mut cursor,
                )?;
                meta.push_diag(UiSyncDiagRow::new(1, DIAG_PKG_RESET, -1, -1, -1, -1, 0, 0).with_ext(self.ext(which)));
                meta.reply_count = 1;
            }
        } else if which == Which::Center && !self.center_accepts(header_doc, header, msg_type, ssn) {
            // 이전 센터 세션(구 SSN)·역전 PSN·순번 없는 봉투와 명시적 version <= 0 RESET_COMPLETE: 패널 봉투·
            // last_rx·레이아웃·ready를 바꾸지 않고 진단만 남긴다.
            meta.center_rejected = true;
            let pkg = msg_type.and_then(diag_pkg_code);
            if let Some(pkg) = pkg {
                let mut e = ext;
                if pkg == DIAG_PKG_ACK {
                    e.ack = ACK_STALE;
                    e.rq = self.request.seq;
                }
                meta.push_diag(UiSyncDiagRow::new(0, pkg, -1, -1, -1, -1, 0, 0).with_ext(e));
            }
        } else if ssn != Some(session) {
            // 다른 세션 번호의 패킷은 무시한다(패널 키 갱신만 유지, UiSync.java와 동일).
        } else if msg_type == Some(RESET_COMPLETE) && self.channel(which).s.awaiting_reset_complete {
            meta.push_diag(UiSyncDiagRow::new(0, DIAG_PKG_RCOMP, -1, -1, -1, -1, 0, 0).with_ext(ext));
            let raw_ver = header_doc.dict_get_i64(header, "version").unwrap_or(1);
            let negotiated = if raw_ver <= 0 {
                0u64
            } else {
                (raw_ver as u64).min(VERSION)
            };
            {
                let ch = &mut self.channel_mut(which).s;
                ch.awaiting_reset_complete = false;
                ch.ready = true;
                ch.version = negotiated;
                if let Some(p) = psn {
                    ch.last_rx = p;
                }
            }

            let include_id = negotiated >= 2;
            self.write_reply_frame(
                which,
                RESET_COMPLETE,
                Some(negotiated),
                include_id,
                None,
                None,
                panel_len,
                panel_entries,
                out,
                &mut cursor,
            )?;
            meta.push_diag(UiSyncDiagRow::new(1, DIAG_PKG_RCOMP, -1, -1, -1, -1, 0, 0).with_ext(self.ext(which)));
            meta.reply_count = 1;

            if which == Which::Cluster {
                let mut cmd_buf = [0u8; CMD_SCRATCH_CAP];
                let allow_len = Self::encode_inner_command(
                    ALLOW_LAYOUT_CHANGE,
                    "allow",
                    BplistEncode::Bool(true),
                    &mut cmd_buf,
                )?;
                let allow_slice = cmd_buf.get(..allow_len).ok_or(UiSyncError::Capacity)?;
                self.write_reply_frame(
                    which,
                    COMMAND,
                    None,
                    false,
                    Some(allow_slice),
                    None,
                    panel_len,
                    panel_entries,
                    out,
                    &mut cursor,
                )?;
                meta.push_diag(
                    UiSyncDiagRow::new(1, DIAG_PKG_CMD, ALLOW_LAYOUT_CHANGE as i16, -1, -1, -1, 1 << 4, 0)
                        .with_ext(ext),
                );

                let focus_len = Self::encode_inner_command(
                    GIVE_FOCUS,
                    "tokenID",
                    BplistEncode::Int(FOCUS_TOKEN as i64),
                    &mut cmd_buf,
                )?;
                let focus_slice = cmd_buf.get(..focus_len).ok_or(UiSyncError::Capacity)?;
                self.write_reply_frame(
                    which,
                    COMMAND,
                    None,
                    false,
                    Some(focus_slice),
                    None,
                    panel_len,
                    panel_entries,
                    out,
                    &mut cursor,
                )?;
                meta.push_diag(
                    UiSyncDiagRow::new(1, DIAG_PKG_CMD, GIVE_FOCUS as i16, -1, -1, -1, 1 << 5, 0)
                        .with_ext(ext),
                );
                meta.reply_count = 3;
            } else {
                // 실제 센터 패널이 준비된 시점: 검증된 레이아웃과 목표가 있으면 최초 RequestLayout을 1회 보낸다.
                self.append_center_request(panel_len, panel_entries, meta, out, &mut cursor)?;
            }
        } else if msg_type == Some(COMMAND) && self.channel(which).s.ready {
            if let Some(p) = psn {
                self.channel_mut(which).s.last_rx = p;
            }
            let wants_focus = match which {
                Which::Cluster => self.inspect_inner_command(header_doc, header, meta),
                Which::Center => self.inspect_center_command(header_doc, header, meta),
            };
            let rx_cmd = if meta.cmd_code == 0 { -1i16 } else { i16::from(meta.cmd_code) };
            let rx_pref = if meta.taken_pref < -1 { -1 } else { meta.taken_pref };
            let rx_ext = self.ext(which);
            meta.push_diag(
                UiSyncDiagRow::new(
                    0,
                    DIAG_PKG_CMD,
                    rx_cmd,
                    meta.ui_code,
                    meta.map_code,
                    if which == Which::Center { meta.center_pref } else { rx_pref },
                    meta.cmd_keys,
                    meta.cmd_unk,
                )
                .with_ext(rx_ext),
            );
            if which == Which::Center {
                // 헤더 8 B는 클러스터 의미만 싣는다(센터 0x13 선호는 진단 행에만 남긴다).
                meta.ui_code = -1;
                meta.map_code = -1;
                meta.cmd_code = 0;
                meta.saw_cmd_19 = false;
            }
            let no_ack = header_doc.dict_get_bool(header, "noAck") == Some(true);
            if !no_ack {
                self.write_reply_frame(
                    which,
                    COMMAND_ACK,
                    None,
                    false,
                    None,
                    None,
                    panel_len,
                    panel_entries,
                    out,
                    &mut cursor,
                )?;
                meta.push_diag(UiSyncDiagRow::new(1, DIAG_PKG_ACK, -1, -1, -1, -1, 0, 0).with_ext(rx_ext));
                meta.reply_count = meta.reply_count.saturating_add(1);
            }
            // 센터의 REQUEST_FOCUS에는 ACK만 한다: 클러스터용 giveFocus를 센터에 복제하지 않는다.
            if wants_focus && which == Which::Cluster {
                let mut cmd_buf = [0u8; CMD_SCRATCH_CAP];
                let focus_len = Self::encode_inner_command(
                    GIVE_FOCUS,
                    "tokenID",
                    BplistEncode::Int(FOCUS_TOKEN as i64),
                    &mut cmd_buf,
                )?;
                let focus_slice = cmd_buf.get(..focus_len).ok_or(UiSyncError::Capacity)?;
                self.write_reply_frame(
                    which,
                    COMMAND,
                    None,
                    false,
                    Some(focus_slice),
                    None,
                    panel_len,
                    panel_entries,
                    out,
                    &mut cursor,
                )?;
                meta.push_diag(
                    UiSyncDiagRow::new(1, DIAG_PKG_CMD, GIVE_FOCUS as i16, -1, -1, -1, 1 << 5, 0)
                        .with_ext(rx_ext),
                );
                meta.reply_count = meta.reply_count.saturating_add(1);
            }
            if which == Which::Center && self.staged_dirty {
                self.append_center_request(panel_len, panel_entries, meta, out, &mut cursor)?;
            }
        } else if msg_type == Some(COMMAND_ACK) {
            if let Some(p) = psn {
                self.channel_mut(which).s.last_rx = p;
            }
            let mut e = ext;
            if which == Which::Center && self.request.pending {
                // 이 센터 세션에서 실제로 보낸 최신 요청 psn 이상, 마지막으로 보낸 psn 이하의 정수 asn만 완료한다.
                // asn 누락·형식 오류(ACK_NO_ASN)와 이전 요청의 지연 ACK(ACK_STALE)는 진단만 남기고 재시도를 유지한다.
                let issued = self.center.s.next_tx;
                match header_doc.dict_get_i64(header, "asn") {
                    Some(asn)
                        if u64::try_from(asn).is_ok_and(|a| a >= self.request.pending_psn && a < issued) =>
                    {
                        self.request.pending = false;
                        self.request.ack = ACK_ASN;
                        e.ack = ACK_ASN;
                    }
                    None => e.ack = ACK_NO_ASN,
                    Some(_) => e.ack = ACK_STALE,
                }
                e.rq = self.request.seq;
            }
            meta.push_diag(UiSyncDiagRow::new(0, DIAG_PKG_ACK, -1, -1, -1, -1, 0, 0).with_ext(e));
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

    /// 센터 봉투(RESET 제외) 수락 판정. 현재 활성 센터 세션 번호와 같고, `psn`이 0 이상 정수이며 마지막으로
    /// 수락한 `psn`(`last_rx`)보다 작지 않아야 한다(역전 거부, 같은 값은 재전송으로 수락). `RESET_COMPLETE`의
    /// `version` 키 생략은 v1이지만 명시적 0 이하(또는 정수가 아닌 값)는 센터를 준비 상태로 만들지 않는다.
    fn center_accepts(&self, doc: &BplistDoc<'_>, header: ObjRef, msg_type: Option<u64>, ssn: Option<u64>) -> bool {
        let s = &self.center.s;
        if s.session == 0 || ssn != Some(s.session) {
            return false;
        }
        let Some(psn) = doc.dict_get_i64(header, "psn").and_then(|v| u64::try_from(v).ok()) else {
            return false;
        };
        if psn < s.last_rx {
            return false;
        }
        match msg_type {
            Some(RESET_COMPLETE) if s.awaiting_reset_complete => match doc.dict_get_value(header, "version") {
                None => true,
                Some(_) => doc.dict_get_i64(header, "version").is_some_and(|v| v > 0),
            },
            Some(COMMAND | COMMAND_ACK) => s.ready,
            _ => false,
        }
    }

    /// 센터 송신 여부 판정: `Ok(Some(v))` 지금 보낼 값, `Ok(None)` 최신 상태(또는 ACK 대기), `Err(사유)` 무송신.
    const fn center_due(&self) -> Result<Option<u8>, u8> {
        if self.center_off {
            return Err(SKIP_DISABLED);
        }
        if !self.request.target_valid {
            return Err(SKIP_NO_TARGET);
        }
        if !self.center.s.ready {
            return Err(SKIP_NOT_READY);
        }
        let layout = if self.staged_dirty { &self.staged } else { &self.layout };
        if !layout.complete(self.active_optional) {
            return Err(SKIP_NO_LAYOUT);
        }
        if self.request.sent == self.request.target.wrapping_add(1) {
            return Ok(None);
        }
        Ok(Some(self.request.target))
    }

    /// 센터 `RequestLayout` 한 건을 센터 채널 봉투로 덧붙이고 송신 상태를 갱신한다.
    #[allow(clippy::too_many_arguments)]
    fn emit_center_request(
        &mut self,
        appearance: u8,
        retry: bool,
        panel_len: usize,
        panel_entries: usize,
        meta: &mut StepMeta,
        out: &mut [u8],
        cursor: &mut usize,
    ) -> Result<(), UiSyncError> {
        let layout = if self.staged_dirty { self.staged } else { self.layout };
        let cmd_len = Self::encode_request_layout(&layout, appearance, self.active_optional, &mut self.scratch_cmd)?;
        let psn = self.center.s.next_tx;
        self.write_reply_frame(
            Which::Center,
            COMMAND,
            None,
            false,
            None,
            Some(cmd_len),
            panel_len,
            panel_entries,
            out,
            cursor,
        )?;
        let r = &mut self.request;
        r.sent = appearance.wrapping_add(1);
        r.pending = true;
        r.pending_psn = psn;
        r.attempts = if retry { r.attempts.saturating_add(1) } else { 1 };
        r.wait = RETRY_POLLS;
        r.ack = ACK_NONE;
        r.seq = if r.seq >= 999_999 { 1 } else { r.seq.wrapping_add(1) };
        r.last_skip = 0;
        meta.reply_count = meta.reply_count.saturating_add(1);
        let mut e = self.ext(Which::Center);
        e.rq = self.request.seq;
        e.raw = appearance as i8;
        e.res = appearance as i8;
        e.lay = layout.bits();
        meta.push_diag(UiSyncDiagRow::new(1, DIAG_PKG_CMD, REQUEST_LAYOUT as i16, -1, -1, -1, 1 << 10, 0).with_ext(e));
        Ok(())
    }

    /// 수신 처리 중 센터가 송신 가능해졌으면(ready·검증 레이아웃·목표) 같은 출력에 RequestLayout을 덧붙인다.
    fn append_center_request(
        &mut self,
        panel_len: usize,
        panel_entries: usize,
        meta: &mut StepMeta,
        out: &mut [u8],
        cursor: &mut usize,
    ) -> Result<(), UiSyncError> {
        match self.center_due() {
            Ok(Some(appearance)) => {
                // 용량 부족은 수신 응답(ACK 등)을 해치지 않는다: 요청만 접고 다음 폴링에서 사유를 남긴다.
                let saved_cursor = *cursor;
                let saved_request = self.request;
                let saved_next = self.center.s.next_tx;
                let saved_reply = meta.reply_count;
                if self
                    .emit_center_request(appearance, false, panel_len, panel_entries, meta, out, cursor)
                    .is_err()
                {
                    *cursor = saved_cursor;
                    self.request = saved_request;
                    self.center.s.next_tx = saved_next;
                    meta.reply_count = saved_reply;
                    self.request.last_skip = SKIP_CAPACITY.wrapping_add(1);
                    let mut e = self.ext(Which::Center);
                    e.why = SKIP_CAPACITY;
                    meta.push_diag(UiSyncDiagRow::new(1, DIAG_PKG_CMD, REQUEST_LAYOUT as i16, -1, -1, -1, 0, 0).with_ext(e));
                }
                Ok(())
            }
            Ok(None) | Err(_) => Ok(()),
        }
    }

    /// 능동 송신 큐: 폰의 다음 7135 패킷을 기다리지 않고 현재 목표에 맞춰 센터 RequestLayout을 만든다.
    /// 출력 형식은 [`Self::step_with_scratch`]와 같다(헤더 8 B + 길이 접두 프레임). 보낼 것이 없으면 8을 반환한다.
    /// 값이 바뀌면 최신 값이 대기 중인 재시도를 대체하고, ACK가 없으면 [`RETRY_POLLS`] 폴링마다 최대
    /// [`MAX_ATTEMPTS`]회까지 같은 값을 다시 보낸다. 인코딩·용량 실패는 상태를 원복하고 무송신한다.
    pub fn poll_center(&mut self, out: &mut [u8]) -> Result<usize, UiSyncError> {
        self.poll_center_with(out, true)
    }

    /// `timer=false`는 정책·주야간 킥으로 깨어난 추가 폴링이다. 새 값은 즉시 보내되 재시도 대기 시계
    /// ([`RETRY_POLLS`])는 주기 폴링에서만 줄인다.
    pub fn poll_center_with(&mut self, out: &mut [u8], timer: bool) -> Result<usize, UiSyncError> {
        if out.len() < STEP_HEADER_BYTES {
            return Err(UiSyncError::Capacity);
        }
        let mut meta = StepMeta::default();
        let saved_request = self.request;
        let saved_scalars = self.center.s;
        let panel_len = self.center.s.panel_len.min(PANEL_RAW_CAP);
        let panel_entries = self.center.s.panel_entries;
        for (d, &src) in self.scratch_panel.iter_mut().zip(self.center.panel_raw.iter()).take(panel_len) {
            *d = src;
        }
        self.staged_dirty = false;
        let mut cursor = STEP_HEADER_BYTES;
        let result = match self.center_due() {
            Ok(Some(appearance)) => self.emit_center_request(
                appearance,
                false,
                panel_len,
                panel_entries,
                &mut meta,
                out,
                &mut cursor,
            ),
            Ok(None) if self.request.pending => {
                if timer {
                    self.request.wait = self.request.wait.saturating_sub(1);
                }
                if self.request.wait != 0 {
                    Ok(())
                } else if self.request.attempts < MAX_ATTEMPTS {
                    let appearance = self.request.target;
                    self.emit_center_request(
                        appearance,
                        true,
                        panel_len,
                        panel_entries,
                        &mut meta,
                        out,
                        &mut cursor,
                    )
                } else {
                    self.request.pending = false;
                    self.request.ack = ACK_TIMEOUT;
                    let mut e = self.ext(Which::Center);
                    e.ack = ACK_TIMEOUT;
                    e.rq = self.request.seq;
                    meta.push_diag(UiSyncDiagRow::new(1, DIAG_PKG_CMD, REQUEST_LAYOUT as i16, -1, -1, -1, 0, 0).with_ext(e));
                    Ok(())
                }
            }
            Ok(None) => Ok(()),
            Err(skip) => {
                if matches!(skip, SKIP_DISABLED | SKIP_NO_TARGET) && self.request.pending {
                    self.request.cancel();
                }
                if self.request.last_skip != skip.wrapping_add(1) {
                    self.request.last_skip = skip.wrapping_add(1);
                    let mut e = self.ext(Which::Center);
                    e.why = skip;
                    e.rq = self.request.seq;
                    meta.push_diag(UiSyncDiagRow::new(1, DIAG_PKG_CMD, REQUEST_LAYOUT as i16, -1, -1, -1, 0, 0).with_ext(e));
                }
                Ok(())
            }
        };
        let written = result.and_then(|()| self.write_meta_header(meta, out).map(|()| cursor));
        match written {
            Ok(n) => {
                for row in meta.diag_rows.into_iter().flatten() {
                    emit_diag_row(row);
                }
                Ok(n)
            }
            Err(_) => {
                // fail-closed: 시퀀스·송신 상태를 원복하고 사유만 남긴다(같은 사유는 한 번만).
                self.request = saved_request;
                self.center.s = saved_scalars;
                let first = self.request.last_skip != SKIP_CAPACITY.wrapping_add(1);
                self.request.last_skip = SKIP_CAPACITY.wrapping_add(1);
                self.write_meta_header(StepMeta::default(), out)?;
                if first {
                    let mut e = self.ext(Which::Center);
                    e.why = SKIP_CAPACITY;
                    e.rq = self.request.seq;
                    emit_diag_row(UiSyncDiagRow::new(1, DIAG_PKG_CMD, REQUEST_LAYOUT as i16, -1, -1, -1, 0, 0).with_ext(e));
                }
                Ok(STEP_HEADER_BYTES)
            }
        }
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

    /// 센터 봉투의 내부 명령: `0x03`(layoutID·paletteID·activeComponents)과 `0x10`(팔레트) 레이아웃을
    /// `staged`에 검증·기록하고, `0x13`은 진단 코드로만 남긴다(전역 phone_pref는 클러스터 전용).
    fn inspect_center_command(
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
        let payload = cmd_doc.dict_get(cmd_root, "data").filter(|&r| cmd_doc.is_dict(r));
        let (keys, unk) = inspect_command_keys(&cmd_doc, payload);
        meta.cmd_keys = keys;
        meta.cmd_unk = unk;
        match u64::try_from(cmd_type) {
            Ok(START_LAYOUT_TRANSITION) => {
                // 새 전환은 완전한 스냅숏이다. 같은 ID여도 누락·형식 오류를 직전 값으로 채우지 않는다.
                self.staged = CenterLayout::EMPTY;
                self.staged_dirty = true;
                if let Some(data) = payload {
                    self.learn_transition(&cmd_doc, data);
                }
            }
            Ok(PALETTE_CHANGE) => {
                let id = payload.and_then(|data| dict_ascii(&cmd_doc, data, "layoutIdentifier"));
                if id.is_none() || id == self.staged.layout.as_str() {
                    self.staged.palette = Text::EMPTY;
                    self.staged_dirty = true;
                    if let Some(p) = payload.and_then(|data| dict_ascii(&cmd_doc, data, "paletteIdentifier")) {
                        if id.is_some() {
                            self.staged.palette.set(p);
                        }
                    }
                }
            }
            Ok(PHONE_APPEARANCE) => {
                meta.center_pref = preference_code(&cmd_doc, payload);
                if let Some(data_ref) = payload {
                    let ui = appearance_code(&cmd_doc, data_ref, "uiAppearance");
                    meta.ui_code = if ui == -1 {
                        appearance_code(&cmd_doc, data_ref, "appearance")
                    } else {
                        ui
                    };
                    meta.map_code = appearance_code(&cmd_doc, data_ref, "mapAppearance");
                }
            }
            _ => {}
        }
        if self.staged_dirty && !self.layout.same_configuration(&self.staged) {
            // 새 조합은 같은 밝기라도 새 PSN으로 한 번 보낸다. 미완성 조합은 이전 재시도도 중지한다.
            self.request.cancel();
        }
        cmd_type == REQUEST_FOCUS as i64
    }

    /// `0x03`의 유효한 새 조합만 채택한다. DA도 activeComponents 생략만 허용하며 형식 오류는 거부한다.
    fn learn_transition(&mut self, doc: &BplistDoc<'_>, data: ObjRef) {
        let mut next = CenterLayout::EMPTY;
        if !dict_ascii(doc, data, "layoutID").is_some_and(|id| next.layout.set(id)) {
            return;
        }
        if let Some(obj) = doc.dict_get(data, "paletteID") {
            if !ascii_str(doc, obj).is_some_and(|p| next.palette.set(p)) {
                return;
            }
        }
        if let Some(obj) = doc.dict_get(data, "activeComponents") {
            if !Self::learn_active(&mut next, doc, obj) {
                return;
            }
        }
        self.staged = next;
    }

    fn learn_active(next: &mut CenterLayout, doc: &BplistDoc<'_>, obj: ObjRef) -> bool {
        let Some(len) = doc.dict_len(obj) else {
            return false;
        };
        if len > ACTIVE_MAX {
            return false;
        }
        next.clear_active();
        for i in 0..len {
            let Some((k, v)) = doc.dict_entry(obj, i) else {
                return false;
            };
            let (Some(zone), Some(component)) = (ascii_str(doc, k), ascii_str(doc, v)) else {
                return false;
            };
            if !Text::<ACTIVE_TEXT_CAP>::valid(zone) || !Text::<ACTIVE_TEXT_CAP>::valid(component) {
                return false;
            }
            let duplicate = next
                .zones
                .iter()
                .take(i)
                .any(|z| z.as_str() == Some(zone));
            if duplicate {
                return false;
            }
            let (Some(z), Some(c)) = (next.zones.get_mut(i), next.components.get_mut(i)) else {
                return false;
            };
            if !z.set(zone) || !c.set(component) {
                return false;
            }
        }
        let Ok(count) = u8::try_from(len) else {
            return false;
        };
        next.active_len = count;
        next.active_known = true;
        true
    }

}

/// 상태를 바꾸지 않는 디스플레이(타 디스플레이·누락·꺼진 센터) 봉투의 진단 행(dir=0).
fn foreign_row(frame: &OpackDocRef<'_, '_>, disp: u8) -> Option<UiSyncDiagRow> {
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
    let ssn = header_doc
        .dict_get_i64(header, "ssn")
        .and_then(|v| u32::try_from(v).ok())
        .unwrap_or(0);
    let mut ext = DiagExt::NONE;
    ext.disp = disp;
    ext.ssn = ssn;
    let mut row = command_row(&header_doc, header, msg_type, pkg);
    row.ext = ext;
    Some(row)
}

fn command_row(header_doc: &BplistDoc<'_>, header: ObjRef, msg_type: u64, pkg: u8) -> UiSyncDiagRow {
    if msg_type != COMMAND {
        return UiSyncDiagRow::new(0, pkg, -1, -1, -1, -1, 0, 0);
    }
    let Some(cmd_bytes) = header_doc.dict_get_data(header, "data") else {
        return UiSyncDiagRow::new(0, pkg, -1, -1, -1, -1, 0, 0);
    };
    let Ok(cmd_doc) = bplist::decode_validate(cmd_bytes, DEFAULT_BUDGET_BYTES) else {
        return UiSyncDiagRow::new(0, pkg, -1, -1, -1, -1, 0, 0);
    };
    let cmd_root = cmd_doc.root();
    if !cmd_doc.is_dict(cmd_root) {
        return UiSyncDiagRow::new(0, pkg, -1, -1, -1, -1, 0, 0);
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
    UiSyncDiagRow::new(0, pkg, cmd_type, ui, map, pref, keys, unk)
}

/// 내부 command bplist가 DDP `RequestLayout` 수신 계약을 만족하면 `(rawAppearanceMode, appearanceMode)`를
/// 돌려준다. 24B156 DashBoard처럼 같은 `data` 사전의 두 형제 키를 각각 정수로 읽고, 하나라도 없거나
/// 정수가 아니면(문자열 `"0"`·Bool 포함) `None`이다. 단풍은 `(0,0)`·`(1,1)`만 보낸다.
#[must_use]
pub fn request_layout_appearance(cmd: &[u8]) -> Option<(i64, i64)> {
    let doc = bplist::decode_validate(cmd, DEFAULT_BUDGET_BYTES).ok()?;
    let root = doc.root();
    if doc.dict_get_i64(root, "type")? != REQUEST_LAYOUT as i64 {
        return None;
    }
    let data = doc.dict_get(root, "data").filter(|&r| doc.is_dict(r))?;
    let raw = doc.dict_get_i64(data, "rawAppearanceMode")?;
    let resolved = doc.dict_get_i64(data, "appearanceMode")?;
    Some((raw, resolved))
}

/// 인바운드 `uiSync` OPACK 패킷 1건을 무부작용으로 해석해 `cpuisync v=2` 진단 행(dir=0)을 생성한다.
/// 모든 디스플레이를 `disp=`로 구분해 기록한다(원문 식별자는 남기지 않는다).
#[must_use]
pub fn inspect_packet_diag(message: &[u8]) -> Option<UiSyncDiagRow> {
    let mut seen = [0u32; opack::MAX_REMEMBERED];
    let frame = opack::validate_with_scratch(message, &mut seen).ok()?;
    let disp = display_class(&frame);
    if !frame.is_root_dict() {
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
    let mut row = command_row(&header_doc, header, msg_type, pkg);
    row.ext.disp = disp;
    row.ext.ssn = header_doc
        .dict_get_i64(header, "ssn")
        .and_then(|v| u32::try_from(v).ok())
        .unwrap_or(0);
    Some(row)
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
    center_pref: i8,
    /// 센터 봉투를 세션·순번 검증에서 거부했다: 패널 봉투·`last_rx`·레이아웃을 커밋하지 않는다.
    center_rejected: bool,
    diag_rows: [Option<UiSyncDiagRow>; 6],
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
            center_pref: PREF_NONE,
            center_rejected: false,
            diag_rows: [None; 6],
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

    #[allow(clippy::too_many_arguments)]
    fn make_envelope_with(
        uuid: Option<&str>,
        msg_type: u64,
        ssn: u64,
        psn: u64,
        version: Option<u64>,
        id: Option<&str>,
        no_ack: bool,
        cmd_bplist: Option<&[u8]>,
        extra_panel_key: Option<(&str, i64)>,
        asn: Option<i64>,
    ) -> Vec<u8> {
        let mut h_entries: Vec<(&str, BplistEncode<'_>)> = std::vec![
            ("type", BplistEncode::Int(msg_type as i64)),
            ("ssn", BplistEncode::Int(ssn as i64)),
            ("psn", BplistEncode::Int(psn as i64)),
        ];
        if let Some(a) = asn {
            h_entries.push(("asn", BplistEncode::Int(a)));
        }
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
        let mut h_buf = [0u8; 4096];
        let h_len = bplist::encode(&BplistEncode::Dict(&h_entries), &mut h_buf).unwrap();

        let mut count = 1usize;
        if uuid.is_some() {
            count += 1;
        }
        if extra_panel_key.is_some() {
            count += 1;
        }
        let mut out = [0u8; 8192];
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

    #[allow(clippy::too_many_arguments)]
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
        make_envelope_with(uuid, msg_type, ssn, psn, version, id, no_ack, cmd_bplist, extra_panel_key, None)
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

    type Decoded = (std::string::String, i64, i64, i64, i64, Option<Vec<u8>>);

    /// 응답 프레임 하나를 (displayUUID, 헤더 type, ssn, psn, asn, 내부 command bytes)로 푼다.
    fn decode_frame(frame: &[u8]) -> Decoded {
        let doc = opack::validate(frame).unwrap();
        let uuid = doc.root_dict_get_str("displayUUID").unwrap_or("").into();
        let hdr = bplist::decode_validate(doc.root_dict_get_data("data").unwrap(), DEFAULT_BUDGET_BYTES).unwrap();
        let root = hdr.root();
        (
            uuid,
            hdr.dict_get_i64(root, "type").unwrap(),
            hdr.dict_get_i64(root, "ssn").unwrap(),
            hdr.dict_get_i64(root, "psn").unwrap(),
            hdr.dict_get_i64(root, "asn").unwrap(),
            hdr.dict_get_data(root, "data").map(<[u8]>::to_vec),
        )
    }

    fn inner_type(cmd: &[u8]) -> i64 {
        let d = bplist::decode_validate(cmd, DEFAULT_BUDGET_BYTES).unwrap();
        d.dict_get_i64(d.root(), "type").unwrap()
    }

    fn command(cmd_type: u64, data: &[(&str, BplistEncode<'_>)]) -> Vec<u8> {
        let mut buf = [0u8; 4096];
        let n = bplist::encode(
            &BplistEncode::Dict(&[
                ("type", BplistEncode::Int(cmd_type as i64)),
                ("data", BplistEncode::Dict(data)),
            ]),
            &mut buf,
        )
        .unwrap();
        buf[..n].to_vec()
    }

    fn handshake(s: &mut UiSyncState, uuid: &str, panel: Option<(&str, i64)>) -> u64 {
        let mut out = [0u8; 8192];
        let ssn_before = if uuid == CENTER_UUID { s.center_session() } else { s.session() };
        let r = make_envelope(Some(uuid), RESET, 0, 1, Some(2), Some("phone"), false, None, panel);
        let n = s.step(&r, &mut out).unwrap();
        assert_eq!(parse_replies(&out[..n]).1.len(), 1);
        let ssn = ssn_before + 1;
        let rc = make_envelope(Some(uuid), RESET_COMPLETE, ssn, 2, Some(2), None, false, None, panel);
        s.step(&rc, &mut out).unwrap();
        ssn
    }

    fn transition(layout: &str, palette: Option<&str>, active: Option<&[(&str, BplistEncode<'_>)]>) -> Vec<u8> {
        let mut data: Vec<(&str, BplistEncode<'_>)> = std::vec![("layoutID", BplistEncode::Str(layout))];
        if let Some(p) = palette {
            data.push(("paletteID", BplistEncode::Str(p)));
        }
        if let Some(a) = active {
            data.push(("activeComponents", BplistEncode::Dict(a)));
        }
        command(START_LAYOUT_TRANSITION, &data)
    }

    const ACTIVE: [(&str, BplistEncode<'static>); 2] = [
        ("zoneA", BplistEncode::Str("maps")),
        ("zoneB", BplistEncode::Str("media")),
    ];

    /// 센터 핸드셰이크 → 0x03 레이아웃 학습까지 진행하고 마지막 step 출력의 프레임을 돌려준다.
    fn center_with_layout(s: &mut UiSyncState, active: Option<&[(&str, BplistEncode<'_>)]>) -> Vec<Vec<u8>> {
        let ssn = handshake(s, CENTER_UUID, Some(("centerSlot", 5)));
        let cmd = transition("LAYOUT-C1", Some("palette-1"), active);
        let env = make_envelope(Some(CENTER_UUID), COMMAND, ssn, 3, None, None, false, Some(&cmd), Some(("centerSlot", 5)));
        let mut out = [0u8; 8192];
        let n = s.step(&env, &mut out).unwrap();
        parse_replies(&out[..n]).1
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

        // 3. Foreign displays (missing UUID, unknown) must NOT touch state or panel, and Center_Display
        //    traffic (its own session) never moves the cluster session, sequence numbers or panel either.
        for foreign in [None, Some("unknown"), Some(CENTER_UUID)] {
            for t in [RESET, RESET_COMPLETE, COMMAND, COMMAND_ACK] {
                let f_msg = make_envelope(foreign, t, 1, 999, Some(2), None, false, None, None);
                let fn_len = s.step(&f_msg, &mut out).unwrap();
                if foreign != Some(CENTER_UUID) {
                    assert_eq!(fn_len, 8);
                    assert_eq!(out[6], 0);
                } else {
                    // header stays cluster-only
                    assert_eq!(out[1], 1);
                    assert_eq!(out[2], 1);
                }
                assert_eq!(s.session(), 1);
                assert_eq!(s.last_rx(), 2);
                assert_eq!(s.next_tx(), 5);
            }
        }
        assert_eq!(s.rx_count(DISP_MISSING, DIAG_PKG_RESET), 1);
        assert_eq!(s.rx_count(DISP_OTHER, DIAG_PKG_ACK), 1);
        assert_eq!(s.rx_count(DISP_CENTER, DIAG_PKG_RESET), 1);
        assert_eq!(s.rx_count(DISP_CLUSTER, DIAG_PKG_RCOMP), 1);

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

        // A center 0x13 never moves the global (cluster) phone preference nor the cluster-only header.
        let ssn = handshake(&mut s, CENTER_UUID, None);
        let c13 = command(PHONE_APPEARANCE, &[("preference", BplistEncode::Int(0))]);
        let env = make_envelope(Some(CENTER_UUID), COMMAND, ssn, 3, None, None, false, Some(&c13), None);
        let n = s.step(&env, &mut out).unwrap();
        let (meta, replies) = parse_replies(&out[..n]);
        assert_eq!(replies.len(), 1);
        assert_eq!(meta[0] as i8, PREF_UNREAD_NONE);
        assert_eq!(meta[3], 0);
        assert_eq!(meta[7], 0);
        assert_eq!(s.phone_pref(), 99);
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

        // A center packet that overflows the output never errors the lane and never moves the center session.
        let c_reset = make_envelope(Some(CENTER_UUID), RESET, 0, 1, Some(2), None, false, None, None);
        assert_eq!(s_scratch.step_with_scratch(&c_reset, &mut tiny_out, &mut seen), Ok(8));
        assert_eq!(s_scratch.center_session(), 0);
        assert_eq!(s_scratch.center_negotiation(), 0);
        // A malformed center header bplist is not an error either.
        let mut w_out = [0u8; 256];
        let mut w = OpackWriter::new(&mut w_out);
        let open = w.begin_container(0xe0, 2).unwrap();
        w.write_str("displayUUID").unwrap();
        w.write_str(CENTER_UUID).unwrap();
        w.write_str("data").unwrap();
        w.write_data(b"not-a-bplist").unwrap();
        w.end_container(open).unwrap();
        let end = w.position();
        let bad = w_out[..end].to_vec();
        assert_eq!(s_scratch.step_with_scratch(&bad, &mut out_scratch, &mut seen), Ok(8));
        assert!(s_scratch.is_ready());
    }

    #[test]
    fn cpuisync_v2_diag_formats_pkg_keys_mask_and_unknown_count() {
        let reset = make_envelope(Some("Cluster_Display"), RESET, 0, 1, Some(2), None, false, None, None);
        let mut row = inspect_packet_diag(&reset).unwrap();
        row.seq = 1;
        let mut buf = [0u8; DIAG_ROW_CAP];
        let n = row.format(&mut buf);
        assert_eq!(
            core::str::from_utf8(&buf[..n]).unwrap(),
            "cpuisync v=2 seq=1 dir=0 pkg=0 cmd=-1 ui=-1 map=-1 pref=-1 keys=0 unk=0 \
             disp=1 gen=0 ssn=0 rq=0 raw=-1 res=-1 ack=0 cneg=0 lay=0 why=0 prof=0"
        );

        let ack = make_envelope(Some("Cluster_Display"), COMMAND_ACK, 1, 2, Some(2), None, false, None, None);
        let mut ack_row = inspect_packet_diag(&ack).unwrap();
        ack_row.seq = 2;
        let n = ack_row.format(&mut buf);
        assert_eq!(
            core::str::from_utf8(&buf[..n]).unwrap(),
            "cpuisync v=2 seq=2 dir=0 pkg=2 cmd=-1 ui=-1 map=-1 pref=-1 keys=0 unk=0 \
             disp=1 gen=0 ssn=1 rq=0 raw=-1 res=-1 ack=0 cneg=0 lay=0 why=0 prof=0"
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
            "cpuisync v=2 seq=7 dir=0 pkg=3 cmd=19 ui=1 map=0 pref=2 keys=11 unk=2 \
             disp=1 gen=0 ssn=1 rq=0 raw=-1 res=-1 ack=0 cneg=0 lay=0 why=0 prof=0"
        );

        // Center and other displays are classified numerically, never by their identifier text.
        for (uuid, disp) in [(Some(CENTER_UUID), 2u8), (Some("Unknown_Display"), 3), (None, 0)] {
            let pkt = make_envelope(uuid, RESET, 4, 1, Some(2), None, false, None, None);
            let mut r = inspect_packet_diag(&pkt).unwrap();
            r.seq = 9;
            let n = r.format(&mut buf);
            let text = core::str::from_utf8(&buf[..n]).unwrap();
            assert!(text.contains(&std::format!(" disp={disp} gen=0 ssn=4 ")), "{text}");
            assert!(!text.contains("Display"), "{text}");
        }

        // Worst-case row still fits and keeps every numeric token (Zero-PII: digits, '-', '=', ' ' only).
        let mut wide = UiSyncDiagRow::new(1, 3, 255, 99, 99, 99, u32::MAX, 99).with_ext(DiagExt {
            disp: 3,
            gen: u32::MAX,
            ssn: u32::MAX,
            rq: u32::MAX,
            raw: 1,
            res: 1,
            ack: 9,
            cneg: 9,
            lay: 9,
            why: 9,
            prof: 9,
        });
        wide.seq = 999_999;
        let n = wide.format(&mut buf);
        let text = core::str::from_utf8(&buf[..n]).unwrap();
        assert!(text.ends_with(" prof=7"), "{text}");
        assert!(n < DIAG_ROW_CAP);
        assert!(text.bytes().all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b" =-".contains(&b)));
    }

    #[test]
    fn center_and_cluster_sessions_are_independent_with_their_own_envelopes() {
        let mut s = UiSyncState::new();
        let mut out = [0u8; 8192];
        let cl = handshake(&mut s, CLUSTER_UUID, Some(("clusterSlot", 9)));
        assert_eq!((s.session(), s.next_tx(), s.last_rx()), (1, 5, 2));

        // Center RESET: own session 1, own psn 1, own panel envelope; cluster untouched.
        let r = make_envelope(Some(CENTER_UUID), RESET, 0, 1, Some(2), Some("phone"), false, None, Some(("centerSlot", 5)));
        let n = s.step(&r, &mut out).unwrap();
        let (meta, frames) = parse_replies(&out[..n]);
        assert_eq!(meta[6], 1);
        let (uuid, kind, ssn, psn, _, _) = decode_frame(&frames[0]);
        assert_eq!((uuid.as_str(), kind, ssn, psn), (CENTER_UUID, RESET as i64, 1, 1));
        let doc = opack::validate(&frames[0]).unwrap();
        assert_eq!(doc.root_dict_get("centerSlot"), Some(OpackValue::Int(5)));
        assert_eq!(doc.root_dict_get("clusterSlot"), None);
        assert_eq!(s.center_negotiation(), 1);
        assert_eq!((s.session(), s.next_tx(), s.last_rx()), (cl, 5, 2));

        // Center RESET_COMPLETE: only RESET_COMPLETE back (no allowLayoutChange, no giveFocus copied).
        let rc = make_envelope(Some(CENTER_UUID), RESET_COMPLETE, 1, 2, Some(2), None, false, None, Some(("centerSlot", 5)));
        let n = s.step(&rc, &mut out).unwrap();
        let (meta, frames) = parse_replies(&out[..n]);
        assert_eq!(meta[6], 1);
        assert_eq!(meta[1], 1); // cluster ready flag in the header
        let (uuid, kind, ssn, psn, asn, cmd) = decode_frame(&frames[0]);
        assert_eq!((uuid.as_str(), kind, ssn, psn, asn), (CENTER_UUID, RESET_COMPLETE as i64, 1, 2, 2));
        assert!(cmd.is_none());
        assert!(s.center_ready());
        assert_eq!(s.center_negotiation(), 2);

        // Center REQUEST_FOCUS is only ACKed; the cluster still gets giveFocus for its own request.
        let focus = command(REQUEST_FOCUS, &[("tokenID", BplistEncode::Int(1))]);
        let env = make_envelope(Some(CENTER_UUID), COMMAND, 1, 3, None, None, false, Some(&focus), Some(("centerSlot", 5)));
        let n = s.step(&env, &mut out).unwrap();
        let (_, frames) = parse_replies(&out[..n]);
        assert_eq!(frames.len(), 1);
        let (uuid, kind, ssn, _, asn, _) = decode_frame(&frames[0]);
        assert_eq!((uuid.as_str(), kind, ssn, asn), (CENTER_UUID, COMMAND_ACK as i64, 1, 3));
        let env = make_envelope(Some(CLUSTER_UUID), COMMAND, cl, 3, None, None, false, Some(&focus), Some(("clusterSlot", 9)));
        let n = s.step(&env, &mut out).unwrap();
        let (_, frames) = parse_replies(&out[..n]);
        assert_eq!(frames.len(), 2);
        let (uuid, _, ssn, _, _, cmd) = decode_frame(&frames[1]);
        assert_eq!((uuid.as_str(), ssn), (CLUSTER_UUID, cl as i64));
        assert_eq!(inner_type(&cmd.unwrap()), GIVE_FOCUS as i64);

        // A new center RESET keeps the cluster ready and opens center session 2.
        let r2 = make_envelope(Some(CENTER_UUID), RESET, 0, 9, Some(2), None, false, None, None);
        s.step(&r2, &mut out).unwrap();
        assert_eq!(s.center_session(), 2);
        assert!(!s.center_ready());
        assert!(s.is_ready());
        assert_eq!(s.session(), cl);

        // reopen() drops both sessions.
        s.reopen();
        assert_eq!((s.session(), s.center_session(), s.center_negotiation()), (0, 0, 0));
    }

    #[test]
    fn request_layout_encodes_both_integer_appearance_keys_with_the_negotiated_layout() {
        let mut s = UiSyncState::new();
        handshake(&mut s, CLUSTER_UUID, None);
        s.bind_generation(7);
        s.set_center_target(Some(APPEARANCE_LIGHT), 7);
        let frames = center_with_layout(&mut s, Some(&ACTIVE));
        // ACK of the 0x03 command, then the first RequestLayout on the center envelope.
        assert_eq!(frames.len(), 2);
        let (uuid, kind, ssn, psn, _, cmd) = decode_frame(&frames[1]);
        assert_eq!((uuid.as_str(), kind, ssn), (CENTER_UUID, COMMAND as i64, 1));
        let cmd = cmd.unwrap();
        assert_eq!(request_layout_appearance(&cmd), Some((0, 0)));
        let doc = bplist::decode_validate(&cmd, DEFAULT_BUDGET_BYTES).unwrap();
        let data = doc.dict_get(doc.root(), "data").unwrap();
        assert!(doc.dict_get_str(data, "layoutID").unwrap().eq_str("LAYOUT-C1"));
        assert!(doc.dict_get_str(data, "paletteID").unwrap().eq_str("palette-1"));
        assert!(matches!(doc.dict_get_value(data, "rawAppearanceMode"), Some(BplistValue::Int(0))));
        assert!(matches!(doc.dict_get_value(data, "appearanceMode"), Some(BplistValue::Int(0))));
        assert_eq!(doc.dict_get_bool(data, "fadeInNewLayout"), Some(true));
        let active = doc.dict_get(data, "activeComponents").unwrap();
        assert_eq!(doc.dict_len(active), Some(2));
        assert!(doc.dict_get_str(active, "zoneA").unwrap().eq_str("maps"));
        assert!(doc.dict_get_str(active, "zoneB").unwrap().eq_str("media"));
        assert_eq!(s.center_sent(), Some(APPEARANCE_LIGHT));
        assert!(s.center_pending());
        assert_eq!(s.center_layout_bits(), 7);
        // Center rows carry the CarPlay session generation that published the target (links to cpappear gen=).
        let e = s.ext(Which::Center);
        assert_eq!((e.disp, e.gen, e.ssn, e.cneg, e.lay), (DISP_CENTER, 7, 1, 2, 7));

        // The phone's ACK (asn >= request psn) clears the pending request; nothing more to send.
        let ack = make_envelope_with(Some(CENTER_UUID), COMMAND_ACK, 1, 4, None, None, false, None, Some(("centerSlot", 5)), Some(psn));
        let mut out = [0u8; 8192];
        assert_eq!(s.step(&ack, &mut out).unwrap(), 8);
        assert!(!s.center_pending());
        assert_eq!(s.center_ack(), ACK_ASN);
        assert_eq!(s.poll_center(&mut out).unwrap(), 8);

        // Light -> dark is sent at once by the active queue, without waiting for the phone: (1,1).
        s.set_center_target(Some(APPEARANCE_DARK), 7);
        let n = s.poll_center(&mut out).unwrap();
        let (meta, frames) = parse_replies(&out[..n]);
        assert_eq!(meta[6], 1);
        let (uuid, _, _, psn_dark, _, cmd) = decode_frame(&frames[0]);
        assert_eq!(uuid, CENTER_UUID);
        assert_eq!(psn_dark, psn + 1);
        assert_eq!(request_layout_appearance(&cmd.unwrap()), Some((1, 1)));
        // The poll frame carries the center's own panel envelope.
        let doc = opack::validate(&frames[0]).unwrap();
        assert_eq!(doc.root_dict_get("centerSlot"), Some(OpackValue::Int(5)));
        // ... and back to light: (0,0) replaces the pending dark request immediately.
        s.set_center_target(Some(APPEARANCE_LIGHT), 7);
        let n = s.poll_center(&mut out).unwrap();
        let (_, frames) = parse_replies(&out[..n]);
        assert_eq!(request_layout_appearance(&decode_frame(&frames[0]).5.unwrap()), Some((0, 0)));
        assert_eq!(s.center_requests(), 3);
        // The cluster session never saw any of it.
        assert_eq!(s.next_tx(), 5);
    }

    #[test]
    fn request_layout_contract_rejects_missing_string_bool_and_wrong_type() {
        let ok = command(REQUEST_LAYOUT, &[
            ("rawAppearanceMode", BplistEncode::Int(1)),
            ("appearanceMode", BplistEncode::Int(1)),
        ]);
        assert_eq!(request_layout_appearance(&ok), Some((1, 1)));
        for bad in [
            command(REQUEST_LAYOUT, &[("appearanceMode", BplistEncode::Int(0))]),
            command(REQUEST_LAYOUT, &[("rawAppearanceMode", BplistEncode::Int(0))]),
            command(REQUEST_LAYOUT, &[
                ("rawAppearanceMode", BplistEncode::Str("0")),
                ("appearanceMode", BplistEncode::Int(0)),
            ]),
            command(REQUEST_LAYOUT, &[
                ("rawAppearanceMode", BplistEncode::Int(0)),
                ("appearanceMode", BplistEncode::Bool(false)),
            ]),
            command(START_LAYOUT_TRANSITION, &[
                ("rawAppearanceMode", BplistEncode::Int(0)),
                ("appearanceMode", BplistEncode::Int(0)),
            ]),
        ] {
            assert_eq!(request_layout_appearance(&bad), None);
        }

        // The encoder only ever produces the matching integer pair, and never for an invalid value.
        let mut layout = CenterLayout::EMPTY;
        assert!(layout.layout.set("L") && layout.palette.set("P"));
        let mut buf = [0u8; LAYOUT_CMD_CAP];
        for a in [APPEARANCE_LIGHT, APPEARANCE_DARK] {
            let n = UiSyncState::encode_request_layout(&layout, a, true, &mut buf).unwrap();
            assert_eq!(request_layout_appearance(&buf[..n]), Some((i64::from(a), i64::from(a))));
            let doc = bplist::decode_validate(&buf[..n], DEFAULT_BUDGET_BYTES).unwrap();
            let data = doc.dict_get(doc.root(), "data").unwrap();
            assert!(doc.dict_get(data, "activeComponents").is_none());
        }
        assert!(UiSyncState::encode_request_layout(&layout, 2, true, &mut buf).is_err());
        // activeComponents unknown and required -> refuse to encode.
        assert!(UiSyncState::encode_request_layout(&layout, 0, false, &mut buf).is_err());
    }

    #[test]
    fn worst_case_layout_fits_the_precomputed_buffers() {
        let id: std::string::String = "L".repeat(63);
        let zone: Vec<std::string::String> = (0..8).map(|i| std::format!("{i}{}", "z".repeat(46))).collect();
        let comp: std::string::String = "c".repeat(47);
        let active: Vec<(&str, BplistEncode<'_>)> =
            zone.iter().map(|z| (z.as_str(), BplistEncode::Str(comp.as_str()))).collect();
        let mut s = UiSyncState::new();
        s.bind_generation(1);
        s.set_center_target(Some(APPEARANCE_DARK), 1);
        let ssn = handshake(&mut s, CENTER_UUID, None);
        let cmd = transition(&id, Some(&id), Some(&active));
        let env = make_envelope(Some(CENTER_UUID), COMMAND, ssn, 3, None, None, false, Some(&cmd), None);
        let mut out = [0u8; 8192];
        let n = s.step(&env, &mut out).unwrap();
        let (_, frames) = parse_replies(&out[..n]);
        assert_eq!(frames.len(), 2);
        let cmd = decode_frame(&frames[1]).5.unwrap();
        assert!(cmd.len() <= LAYOUT_CMD_CAP);
        assert_eq!(request_layout_appearance(&cmd), Some((1, 1)));

        // 9 zones, a 64-byte identifier, a non-ASCII value or a non-string component is not verified.
        let mut s = UiSyncState::new();
        s.bind_generation(1);
        s.set_center_target(Some(APPEARANCE_DARK), 1);
        let ssn = handshake(&mut s, CENTER_UUID, None);
        let nine: Vec<std::string::String> = (0..9).map(|i| std::format!("z{i}")).collect();
        let nine_active: Vec<(&str, BplistEncode<'_>)> =
            nine.iter().map(|z| (z.as_str(), BplistEncode::Str("c"))).collect();
        let long = "L".repeat(64);
        for (psn, cmd) in [
            (3u64, transition("L", Some("P"), Some(&nine_active))),
            (4, transition(&long, Some("P"), Some(&ACTIVE))),
            (5, transition("L", Some("팔레트"), Some(&ACTIVE))),
            (6, transition("L", Some("P"), Some(&[("zone", BplistEncode::Int(1))]))),
        ] {
            let env = make_envelope(Some(CENTER_UUID), COMMAND, ssn, psn, None, None, false, Some(&cmd), None);
            let n = s.step(&env, &mut out).unwrap();
            assert_eq!(parse_replies(&out[..n]).1.len(), 1, "only the ACK");
            assert_eq!(s.center_sent(), None);
        }
        assert_eq!(s.center_layout_bits() & 4, 0);
    }

    #[test]
    fn no_center_negotiation_or_layout_means_no_transmission() {
        let mut out = [0u8; 8192];
        // Target known but the phone never opened a center session: nothing, ever.
        let mut s = UiSyncState::new();
        handshake(&mut s, CLUSTER_UUID, None);
        s.bind_generation(3);
        s.set_center_target(Some(APPEARANCE_DARK), 3);
        for _ in 0..20 {
            assert_eq!(s.poll_center(&mut out).unwrap(), 8);
        }
        assert_eq!(s.center_sent(), None);
        assert_eq!(s.next_tx(), 5);

        // Center ready, but no 0x03 yet.
        handshake(&mut s, CENTER_UUID, None);
        assert_eq!(s.poll_center(&mut out).unwrap(), 8);
        // Layout and palette without activeComponents: strict D refuses, DA sends without the key.
        let ssn = s.center_session();
        let cmd = transition("L1", Some("P1"), None);
        let env = make_envelope(Some(CENTER_UUID), COMMAND, ssn, 3, None, None, false, Some(&cmd), None);
        let n = s.step(&env, &mut out).unwrap();
        assert_eq!(parse_replies(&out[..n]).1.len(), 1);
        assert_eq!(s.poll_center(&mut out).unwrap(), 8);
        assert_eq!(s.center_layout_bits(), 3);
        s.configure_center(4, true, true);
        let n = s.poll_center(&mut out).unwrap();
        let (_, frames) = parse_replies(&out[..n]);
        assert_eq!(frames.len(), 1);
        let cmd = decode_frame(&frames[0]).5.unwrap();
        assert_eq!(request_layout_appearance(&cmd), Some((1, 1)));

        // Palette change for another layout is ignored; for the current one it is adopted.
        let other = command(PALETTE_CHANGE, &[
            ("layoutIdentifier", BplistEncode::Str("L9")),
            ("paletteIdentifier", BplistEncode::Str("P9")),
        ]);
        let env = make_envelope(Some(CENTER_UUID), COMMAND, ssn, 4, None, None, false, Some(&other), None);
        s.step(&env, &mut out).unwrap();
        assert_eq!(s.layout.palette.as_str(), Some("P1"));
        let same = command(PALETTE_CHANGE, &[
            ("layoutIdentifier", BplistEncode::Str("L1")),
            ("paletteIdentifier", BplistEncode::Str("P2")),
        ]);
        let env = make_envelope(Some(CENTER_UUID), COMMAND, ssn, 5, None, None, false, Some(&same), None);
        s.step(&env, &mut out).unwrap();
        assert_eq!(s.layout.palette.as_str(), Some("P2"));
        // A center RESET forgets the layout of the previous center session.
        let r = make_envelope(Some(CENTER_UUID), RESET, 0, 1, Some(2), None, false, None, None);
        s.step(&r, &mut out).unwrap();
        assert_eq!(s.center_layout_bits(), 0);
        assert_eq!(s.center_sent(), None);
    }

    #[test]
    fn stale_acks_are_ignored_and_retries_stop_after_three_attempts() {
        let mut s = UiSyncState::new();
        s.bind_generation(1);
        s.set_center_target(Some(APPEARANCE_LIGHT), 1);
        let frames = center_with_layout(&mut s, Some(&ACTIVE));
        let first_psn = decode_frame(&frames[1]).3;
        let mut out = [0u8; 8192];

        // ACK from a previous center session number, and an ACK for an older psn: both ignored.
        let old = make_envelope_with(Some(CENTER_UUID), COMMAND_ACK, 0, 4, None, None, false, None, None, Some(first_psn));
        s.step(&old, &mut out).unwrap();
        assert!(s.center_pending());
        let older = make_envelope_with(Some(CENTER_UUID), COMMAND_ACK, 1, 4, None, None, false, None, None, Some(first_psn - 1));
        s.step(&older, &mut out).unwrap();
        assert!(s.center_pending());
        // A cluster ACK never satisfies a center request.
        let cl = make_envelope_with(Some(CLUSTER_UUID), COMMAND_ACK, 0, 4, None, None, false, None, None, Some(first_psn));
        s.step(&cl, &mut out).unwrap();
        assert!(s.center_pending());

        let mut sent = std::vec![first_psn];
        for _ in 0..(RETRY_POLLS as usize * 4) {
            let n = s.poll_center(&mut out).unwrap();
            let (_, frames) = parse_replies(&out[..n]);
            for f in frames {
                let (_, _, _, psn, _, cmd) = decode_frame(&f);
                assert_eq!(request_layout_appearance(&cmd.unwrap()), Some((0, 0)));
                sent.push(psn);
            }
        }
        assert_eq!(sent.len(), usize::from(MAX_ATTEMPTS));
        assert!(sent.windows(2).all(|w| w[1] == w[0] + 1));
        assert!(!s.center_pending());
        assert_eq!(s.center_ack(), ACK_TIMEOUT);

        // Kicked (non-timer) polls never advance the retry clock.
        s.set_center_target(Some(APPEARANCE_DARK), 1);
        let n = s.poll_center(&mut out).unwrap();
        assert_eq!(parse_replies(&out[..n]).1.len(), 1);
        for _ in 0..(RETRY_POLLS as usize * 4) {
            assert_eq!(s.poll_center_with(&mut out, false).unwrap(), 8);
        }
        assert!(s.center_pending());
        for _ in 0..(RETRY_POLLS as usize - 1) {
            assert_eq!(s.poll_center(&mut out).unwrap(), 8);
        }
        let n = s.poll_center(&mut out).unwrap();
        assert_eq!(parse_replies(&out[..n]).1.len(), 1, "first retry only after RETRY_POLLS timer polls");

        // [P1-3] An ACK without asn is diagnostic only: the request stays pending and keeps its retry budget.
        s.set_center_target(Some(APPEARANCE_DARK), 1);
        s.poll_center(&mut out).unwrap();
        assert!(s.center_pending());
        let plain = make_envelope(Some(CENTER_UUID), COMMAND_ACK, 1, 5, None, None, false, None, None);
        s.step(&plain, &mut out).unwrap();
        assert!(s.center_pending());
        assert_eq!(s.center_ack(), ACK_NONE);
    }

    #[test]
    fn generation_change_and_cancellation_drop_stale_requests() {
        let mut s = UiSyncState::new();
        s.bind_generation(1);
        s.set_center_target(Some(APPEARANCE_LIGHT), 1);
        center_with_layout(&mut s, Some(&ACTIVE));
        assert!(s.center_pending());
        let mut out = [0u8; 8192];

        // S2 -> S0 (or unknown brightness): cancel pending and retries at once.
        s.set_center_target(None, 1);
        assert!(!s.center_pending());
        for _ in 0..(RETRY_POLLS as usize * 4) {
            assert_eq!(s.poll_center(&mut out).unwrap(), 8);
        }
        // Back to S2 with the same value: it is sent again.
        s.set_center_target(Some(APPEARANCE_LIGHT), 1);
        let n = s.poll_center(&mut out).unwrap();
        assert_eq!(parse_replies(&out[..n]).1.len(), 1);
        // [P1-1] A newer session generation never rides this connection (bound to generation 1): the pending
        // request is cancelled and nothing is sent with the old session's SSN, layout or panel envelope.
        s.set_center_target(Some(APPEARANCE_LIGHT), 2);
        assert!(!s.center_pending());
        for _ in 0..(RETRY_POLLS as usize * 4) {
            assert_eq!(s.poll_center(&mut out).unwrap(), 8);
        }
        assert_eq!(s.center_sent(), None);

        // Diagnostic profile turning the center off cancels and stops all center traffic (r6 behaviour).
        s.configure_center(1, false, false);
        assert_eq!(s.center_negotiation(), 0);
        assert_eq!(s.poll_center(&mut out).unwrap(), 8);
        let r = make_envelope(Some(CENTER_UUID), RESET, 0, 1, Some(2), None, false, None, None);
        assert_eq!(s.step(&r, &mut out).unwrap(), 8);
        assert_eq!(s.center_session(), 0);
        assert!(s.rx_count(DISP_CENTER, DIAG_PKG_RESET) >= 1);

        // Output too small for the frame: fail-closed, state restored, nothing pending.
        let mut s = UiSyncState::new();
        s.bind_generation(1);
        s.set_center_target(Some(APPEARANCE_LIGHT), 1);
        let ssn = handshake(&mut s, CENTER_UUID, None);
        let cmd = transition("L1", Some("P1"), Some(&ACTIVE));
        let env = make_envelope(Some(CENTER_UUID), COMMAND, ssn, 3, None, None, false, Some(&cmd), None);
        let mut small = [0u8; 200];
        let n = s.step(&env, &mut small).unwrap();
        assert_eq!(parse_replies(&small[..n]).1.len(), 1, "ACK kept, RequestLayout folded");
        assert_eq!(s.center_sent(), None);
        let next = s.center_next_tx();
        assert_eq!(s.poll_center(&mut small).unwrap(), 8);
        assert_eq!(s.center_next_tx(), next);
        assert_eq!(s.center_sent(), None);
        let n = s.poll_center(&mut out).unwrap();
        assert_eq!(parse_replies(&out[..n]).1.len(), 1);
        assert_eq!(s.center_sent(), Some(APPEARANCE_LIGHT));
    }

    #[test]
    fn state_is_all_zero_after_center_activity_and_clear() {
        let mut s = UiSyncState::new();
        s.bind_generation(4);
        s.set_center_target(Some(APPEARANCE_DARK), 4);
        center_with_layout(&mut s, Some(&ACTIVE));
        assert!(!s.cleared_for_test());
        s.clear();
        assert!(s.cleared_for_test());
    }

    /// 임의 헤더 항목으로 센터 봉투를 만든다(asn 형식 오류 등 make_envelope로 만들 수 없는 경우).
    fn raw_envelope(uuid: &str, header: &[(&str, BplistEncode<'_>)], panel: Option<(&str, i64)>) -> Vec<u8> {
        let mut h_buf = [0u8; 4096];
        let h_len = bplist::encode(&BplistEncode::Dict(header), &mut h_buf).unwrap();
        let mut out = [0u8; 8192];
        let mut w = OpackWriter::new(&mut out);
        let open = w.begin_container(0xe0, if panel.is_some() { 3 } else { 2 }).unwrap();
        w.write_str("displayUUID").unwrap();
        w.write_str(uuid).unwrap();
        if let Some((k, v)) = panel {
            w.write_str(k).unwrap();
            w.write_int(v).unwrap();
        }
        w.write_str("data").unwrap();
        w.write_data(&h_buf[..h_len]).unwrap();
        w.end_container(open).unwrap();
        let len = w.position();
        out[..len].to_vec()
    }

    fn panel_slot(frame: &[u8]) -> Option<OpackValue<'_>> {
        opack::validate(frame).unwrap().root_dict_get("centerSlot")
    }

    #[test]
    fn p1_1_connection_bound_generation_gates_center_sends() {
        let mut out = [0u8; 8192];
        // An unbound connection (no tagged lane-3 key) never sends, whatever the board says.
        let mut s = UiSyncState::new();
        s.set_center_target(Some(APPEARANCE_DARK), 1);
        center_with_layout(&mut s, Some(&ACTIVE));
        assert_eq!(s.center_sent(), None);
        assert_eq!(s.poll_center(&mut out).unwrap(), 8);

        // Bound to generation 1: owner 1 sends on its own center session.
        let mut s = UiSyncState::new();
        s.bind_generation(1);
        s.set_center_target(Some(APPEARANCE_LIGHT), 1);
        let frames = center_with_layout(&mut s, Some(&ACTIVE));
        assert_eq!(frames.len(), 2);
        assert!(s.center_pending());
        // Owner 1 -> 2 on a ready center: the old connection's SSN/layout/panel must not carry owner 2's target.
        s.set_center_target(Some(APPEARANCE_DARK), 2);
        assert!(!s.center_pending());
        for _ in 0..(RETRY_POLLS as usize * 4) {
            assert_eq!(s.poll_center(&mut out).unwrap(), 8);
        }
        // Even a fresh center RESET on this connection does not adopt the newer generation.
        let ssn = handshake(&mut s, CENTER_UUID, Some(("centerSlot", 5)));
        let cmd = transition("LAYOUT-C2", Some("palette-2"), Some(&ACTIVE));
        let env = make_envelope(Some(CENTER_UUID), COMMAND, ssn, 3, None, None, false, Some(&cmd), None);
        let n = s.step(&env, &mut out).unwrap();
        assert_eq!(parse_replies(&out[..n]).1.len(), 1, "ACK only");
        assert_eq!(s.center_sent(), None);
        // A board cleared by the newest generation (None, gen 2) is not a target either.
        s.set_center_target(None, 2);
        assert_eq!(s.poll_center(&mut out).unwrap(), 8);
        // Rebinding (a new connection's key) is the only way to accept generation 2.
        s.bind_generation(2);
        s.set_center_target(Some(APPEARANCE_DARK), 2);
        let n = s.poll_center(&mut out).unwrap();
        let (_, frames) = parse_replies(&out[..n]);
        assert_eq!(frames.len(), 1);
        assert_eq!(request_layout_appearance(&decode_frame(&frames[0]).5.unwrap()), Some((1, 1)));
    }

    #[test]
    fn p1_2_old_center_ssn_and_reversed_psn_never_touch_envelope_last_rx_or_layout() {
        let mut out = [0u8; 8192];
        let mut s = UiSyncState::new();
        s.bind_generation(1);
        // Center session 1 with centerSlot=5, then session 2 with centerSlot=9.
        handshake(&mut s, CENTER_UUID, Some(("centerSlot", 5)));
        let ssn = handshake(&mut s, CENTER_UUID, Some(("centerSlot", 9)));
        assert_eq!(ssn, 2);
        // Late session-1 packets (0x03 command, ACK, RESET_COMPLETE) carrying the old envelope: rejected, no reply.
        let old_cmd = transition("OLD", Some("old-p"), Some(&ACTIVE));
        for env in [
            make_envelope(Some(CENTER_UUID), COMMAND, 1, 40, None, None, false, Some(&old_cmd), Some(("centerSlot", 5))),
            make_envelope_with(Some(CENTER_UUID), COMMAND_ACK, 1, 41, None, None, false, None, Some(("centerSlot", 5)), Some(1)),
            make_envelope(Some(CENTER_UUID), RESET_COMPLETE, 1, 42, Some(2), None, false, None, Some(("centerSlot", 5))),
        ] {
            assert_eq!(s.step(&env, &mut out).unwrap(), 8);
        }
        assert_eq!(s.center_layout_bits(), 0);
        assert_eq!(s.center_last_rx(), 2);
        // Session 2's 0x03 (psn 5): ACK + RequestLayout, both on the session-2 envelope (centerSlot=9).
        s.set_center_target(Some(APPEARANCE_LIGHT), 1);
        let cmd = transition("L5", Some("P5"), Some(&ACTIVE));
        let env = make_envelope(Some(CENTER_UUID), COMMAND, ssn, 5, None, None, false, Some(&cmd), Some(("centerSlot", 9)));
        let n = s.step(&env, &mut out).unwrap();
        let (_, frames) = parse_replies(&out[..n]);
        assert_eq!(frames.len(), 2);
        for f in &frames {
            assert_eq!(panel_slot(f), Some(OpackValue::Int(9)));
            assert_eq!(decode_frame(f).2, 2);
        }
        let req_psn = decode_frame(&frames[1]).3;
        assert_eq!(s.center_last_rx(), 5);
        // Delayed psn 3 (0x03 and 0x10) and a delayed ACK with psn 4 in the same session: no rollback.
        let stale_cmd = transition("L3", Some("P3"), Some(&ACTIVE));
        let stale_pal = command(PALETTE_CHANGE, &[
            ("layoutIdentifier", BplistEncode::Str("L5")),
            ("paletteIdentifier", BplistEncode::Str("P-stale")),
        ]);
        for env in [
            make_envelope(Some(CENTER_UUID), COMMAND, ssn, 3, None, None, false, Some(&stale_cmd), Some(("centerSlot", 5))),
            make_envelope(Some(CENTER_UUID), COMMAND, ssn, 4, None, None, false, Some(&stale_pal), Some(("centerSlot", 5))),
            make_envelope_with(Some(CENTER_UUID), COMMAND_ACK, ssn, 4, None, None, false, None, Some(("centerSlot", 5)), Some(req_psn as i64)),
            // A negative psn is not a sequence number at all.
            make_envelope(Some(CENTER_UUID), COMMAND, ssn, u64::MAX, None, None, false, Some(&stale_cmd), Some(("centerSlot", 5))),
        ] {
            assert_eq!(s.step(&env, &mut out).unwrap(), 8, "no ACK for a rejected center packet");
        }
        assert_eq!(s.layout.layout.as_str(), Some("L5"));
        assert_eq!(s.layout.palette.as_str(), Some("P5"));
        assert_eq!(s.center_last_rx(), 5);
        assert!(s.center_pending(), "the delayed ACK was not accepted");
        // The next active send still carries session 2's envelope and asn 5.
        s.set_center_target(Some(APPEARANCE_DARK), 1);
        let n = s.poll_center(&mut out).unwrap();
        let (_, frames) = parse_replies(&out[..n]);
        assert_eq!(frames.len(), 1);
        let (_, _, fssn, _, asn, cmd) = decode_frame(&frames[0]);
        assert_eq!((fssn, asn), (2, 5));
        assert_eq!(panel_slot(&frames[0]), Some(OpackValue::Int(9)));
        assert_eq!(request_layout_appearance(&cmd.unwrap()), Some((1, 1)));
        // An equal psn is accepted and ACKed. A changed palette also needs a fresh request.
        let same = transition("L5", Some("P6"), Some(&ACTIVE));
        let env = make_envelope(Some(CENTER_UUID), COMMAND, ssn, 5, None, None, false, Some(&same), Some(("centerSlot", 9)));
        let n = s.step(&env, &mut out).unwrap();
        assert_eq!(parse_replies(&out[..n]).1.len(), 2);
        assert_eq!(s.layout.palette.as_str(), Some("P6"));

        // The cluster keeps its r6 behaviour: an old-SSN cluster packet is ignored but its panel key is kept.
        let cl = handshake(&mut s, CLUSTER_UUID, Some(("clusterSlot", 1)));
        let stale = make_envelope(Some(CLUSTER_UUID), COMMAND, cl + 7, 9, None, None, false, None, Some(("clusterSlot", 3)));
        assert_eq!(s.step(&stale, &mut out).unwrap(), 8);
        let focus = command(REQUEST_FOCUS, &[("tokenID", BplistEncode::Int(1))]);
        let env = make_envelope(Some(CLUSTER_UUID), COMMAND, cl, 3, None, None, false, Some(&focus), Some(("clusterSlot", 3)));
        let n = s.step(&env, &mut out).unwrap();
        let (_, frames) = parse_replies(&out[..n]);
        assert_eq!(opack::validate(&frames[0]).unwrap().root_dict_get("clusterSlot"), Some(OpackValue::Int(3)));
    }

    #[test]
    fn p1_3_light_dark_light_completes_only_on_the_latest_issued_psn() {
        let mut out = [0u8; 8192];
        let mut s = UiSyncState::new();
        s.bind_generation(1);
        s.set_center_target(Some(APPEARANCE_LIGHT), 1);
        let frames = center_with_layout(&mut s, Some(&ACTIVE));
        let light_psn = decode_frame(&frames[1]).3;
        let mut rx = 4u64;
        fn ack(s: &mut UiSyncState, rx: &mut u64, asn: Option<i64>) {
            let env = make_envelope_with(Some(CENTER_UUID), COMMAND_ACK, 1, *rx, None, None, false, None, None, asn);
            *rx += 1;
            assert_eq!(s.step(&env, &mut [0u8; 8192]).unwrap(), 8);
        }
        ack(&mut s, &mut rx, Some(light_psn as i64));
        assert!(!s.center_pending());
        // Dark (psn d) then the final light (psn l), both before any ACK.
        s.set_center_target(Some(APPEARANCE_DARK), 1);
        let n = s.poll_center(&mut out).unwrap();
        let dark_psn = decode_frame(&parse_replies(&out[..n]).1[0]).3;
        s.set_center_target(Some(APPEARANCE_LIGHT), 1);
        let n = s.poll_center(&mut out).unwrap();
        let final_psn = decode_frame(&parse_replies(&out[..n]).1[0]).3;
        assert_eq!(final_psn, dark_psn + 1);
        // No asn, a non-integer asn, the delayed dark ACK and an asn beyond anything issued: still pending.
        ack(&mut s, &mut rx, None);
        let bad_type = raw_envelope(CENTER_UUID, &[
            ("type", BplistEncode::Int(COMMAND_ACK as i64)),
            ("ssn", BplistEncode::Int(1)),
            ("psn", BplistEncode::Int(rx as i64)),
            ("asn", BplistEncode::Str("7")),
        ], None);
        rx += 1;
        assert_eq!(s.step(&bad_type, &mut out).unwrap(), 8);
        ack(&mut s, &mut rx, Some(dark_psn as i64));
        ack(&mut s, &mut rx, Some(final_psn as i64 + 1));
        ack(&mut s, &mut rx, Some(-1));
        assert!(s.center_pending());
        assert_eq!(s.center_ack(), ACK_NONE);
        assert_eq!(s.center_sent(), Some(APPEARANCE_LIGHT));
        // The retry of the final light still runs (the budget was not consumed by the bogus ACKs).
        for _ in 0..(RETRY_POLLS as usize - 1) {
            assert_eq!(s.poll_center(&mut out).unwrap(), 8);
        }
        let n = s.poll_center(&mut out).unwrap();
        let (_, frames) = parse_replies(&out[..n]);
        assert_eq!(frames.len(), 1);
        let (_, _, _, retry_psn, _, cmd) = decode_frame(&frames[0]);
        assert_eq!(request_layout_appearance(&cmd.unwrap()), Some((0, 0)));
        // An ACK of the earlier attempt is stale once a newer attempt was issued; the latest attempt completes it.
        ack(&mut s, &mut rx, Some(final_psn as i64));
        assert!(s.center_pending());
        ack(&mut s, &mut rx, Some(retry_psn));
        assert!(!s.center_pending());
        assert_eq!(s.center_ack(), ACK_ASN);
    }

    fn center_command(s: &mut UiSyncState, psn: u64, cmd: &[u8], slot: i64) -> Vec<Vec<u8>> {
        let mut out = [0u8; 8192];
        let env = make_envelope(Some(CENTER_UUID), COMMAND, s.center_session(), psn, None, None, false,
                                Some(cmd), Some(("centerSlot", slot)));
        let n = s.step(&env, &mut out).unwrap();
        let frames = parse_replies(&out[..n]).1;
        assert_eq!(decode_frame(&frames[0]).1, COMMAND_ACK as i64);
        frames
    }

    #[test]
    fn invalid_or_incomplete_transition_retires_the_previous_layout_and_retries() {
        let mut out = [0u8; 8192];
        let mut s = UiSyncState::new();
        s.bind_generation(1);
        s.set_center_target(Some(APPEARANCE_LIGHT), 1);
        let valid = transition("L1", Some("P1"), Some(&ACTIVE));
        let mut rx = 3;
        handshake(&mut s, CENTER_UUID, None);
        for bad in [
            transition(&"B".repeat(65), Some("P2"), Some(&ACTIVE)),
            transition("L1", Some("P2"), None),
            transition("L1", None, Some(&ACTIVE)),
            transition("L2", Some("P2"), None),
            transition("L2", Some("팔레트"), Some(&ACTIVE)),
            command(START_LAYOUT_TRANSITION, &[]),
            command(PALETTE_CHANGE, &[("layoutIdentifier", BplistEncode::Str("L1"))]),
        ] {
            assert_eq!(center_command(&mut s, rx, &valid, 5).len(), 2);
            assert!(s.center_pending());
            assert_eq!(center_command(&mut s, rx + 1, &bad, 9).len(), 1);
            assert!(!s.center_pending());
            assert_eq!(s.center_sent(), None);
            s.set_center_target(Some(APPEARANCE_DARK), 1);
            for _ in 0..(4 * RETRY_POLLS) {
                assert_eq!(s.poll_center(&mut out).unwrap(), STEP_HEADER_BYTES);
            }
            s.set_center_target(Some(APPEARANCE_LIGHT), 1);
            rx += 2;
        }
    }

    #[test]
    fn changed_layout_reissues_once_and_ack_cannot_replace_the_panel() {
        let mut out = [0u8; 8192];
        let mut s = UiSyncState::new();
        s.bind_generation(1);
        s.set_center_target(Some(APPEARANCE_LIGHT), 1);
        let first = center_with_layout(&mut s, Some(&ACTIVE));
        let old = decode_frame(&first[1]).3;
        let second = transition("L2", Some("P2"), Some(&ACTIVE));
        let frames = center_command(&mut s, 4, &second, 9);
        assert_eq!(frames.len(), 2);
        let latest = decode_frame(&frames[1]).3;
        assert!(latest > old);
        for (rx, asn, slot) in [(5, old, Some(("centerSlot", 5))), (6, latest, None)] {
            let ack = make_envelope_with(Some(CENTER_UUID), COMMAND_ACK, 1, rx, None, None, false, None, slot, Some(asn));
            s.step(&ack, &mut out).unwrap();
            assert_eq!(s.center_pending(), asn == old);
            s.set_center_target(Some(APPEARANCE_DARK), 1);
            if asn == latest {
                let n = s.poll_center(&mut out).unwrap();
                let frame = &parse_replies(&out[..n]).1[0];
                assert_eq!(panel_slot(frame), Some(OpackValue::Int(9)));
                assert_eq!(request_layout_appearance(&decode_frame(frame).5.unwrap()), Some((1, 1)));
            }
        }
        let echo = transition("L2", Some("P2"), Some(&[ACTIVE[1], ACTIVE[0]]));
        assert_eq!(center_command(&mut s, 7, &echo, 9).len(), 1);
        let palette = command(PALETTE_CHANGE, &[
            ("layoutIdentifier", BplistEncode::Str("L2")),
            ("paletteIdentifier", BplistEncode::Str("P3")),
        ]);
        let active = transition("L2", Some("P3"), Some(&ACTIVE[..1]));
        for (rx, cmd) in [(8, palette), (10, active)] {
            assert_eq!(center_command(&mut s, rx, &cmd, 9).len(), 2);
            assert_eq!(center_command(&mut s, rx + 1, &cmd, 9).len(), 1);
        }
    }

    #[test]
    fn loose_profile_allows_omission_but_not_malformed_active_components() {
        let mut s = UiSyncState::new();
        s.configure_center(4, true, true);
        s.bind_generation(1);
        s.set_center_target(Some(APPEARANCE_LIGHT), 1);
        assert_eq!(center_with_layout(&mut s, None).len(), 2);
        let bad = command(START_LAYOUT_TRANSITION, &[
            ("layoutID", BplistEncode::Str("L2")),
            ("paletteID", BplistEncode::Str("P2")),
            ("activeComponents", BplistEncode::Bool(true)),
        ]);
        assert_eq!(center_command(&mut s, 4, &bad, 9).len(), 1);
        assert!(!s.center_pending());
        assert_eq!(s.poll_center(&mut [0u8; 8192]).unwrap(), STEP_HEADER_BYTES);
        let omitted = transition("L2", Some("P2"), None);
        assert_eq!(center_command(&mut s, 5, &omitted, 9).len(), 2);
    }

    #[test]
    fn premature_ack_does_not_block_center_reset_complete() {
        let mut s = UiSyncState::new();
        let mut out = [0u8; 8192];
        for (ty, ssn, psn) in [(RESET, 0, 1), (COMMAND_ACK, 1, 5), (RESET_COMPLETE, 1, 2)] {
            let env = make_envelope(Some(CENTER_UUID), ty, ssn, psn, Some(2), None, false, None, None);
            s.step(&env, &mut out).unwrap();
        }
        assert!(s.center_ready());
        assert_eq!(s.center_last_rx(), 2);
    }

    #[test]
    fn p1_4_center_reset_complete_with_explicit_version_zero_or_less_is_never_ready() {
        let mut out = [0u8; 8192];
        for bad in [Some(0u64), Some(u64::MAX)] {
            let mut s = UiSyncState::new();
            s.bind_generation(1);
            s.set_center_target(Some(APPEARANCE_DARK), 1);
            let r = make_envelope(Some(CENTER_UUID), RESET, 0, 1, Some(2), None, false, None, None);
            let n = s.step(&r, &mut out).unwrap();
            assert_eq!(parse_replies(&out[..n]).1.len(), 1);
            let rc = make_envelope(Some(CENTER_UUID), RESET_COMPLETE, 1, 2, bad, None, false, None, None);
            assert_eq!(s.step(&rc, &mut out).unwrap(), 8, "no RESET_COMPLETE reply");
            assert!(!s.center_ready());
            assert!(s.center.s.awaiting_reset_complete);
            assert_eq!(s.center_last_rx(), 0);
            let cmd = transition("L1", Some("P1"), Some(&ACTIVE));
            let env = make_envelope(Some(CENTER_UUID), COMMAND, 1, 3, None, None, false, Some(&cmd), None);
            s.step(&env, &mut out).unwrap();
            assert_eq!(s.poll_center(&mut out).unwrap(), 8);
            assert_eq!(s.center_sent(), None);
            // An omitted version key is v1: the center becomes ready.
            let rc = make_envelope(Some(CENTER_UUID), RESET_COMPLETE, 1, 4, None, None, false, None, None);
            let n = s.step(&rc, &mut out).unwrap();
            assert_eq!(parse_replies(&out[..n]).1.len(), 1);
            assert!(s.center_ready());
            assert_eq!(s.center.s.version, 1);
        }
        // The cluster keeps r6 semantics: version 0 still negotiates (byte-identical cluster path).
        let mut s = UiSyncState::new();
        let r = make_envelope(Some(CLUSTER_UUID), RESET, 0, 1, Some(2), None, false, None, None);
        s.step(&r, &mut out).unwrap();
        let rc = make_envelope(Some(CLUSTER_UUID), RESET_COMPLETE, 1, 2, Some(0), None, false, None, None);
        let n = s.step(&rc, &mut out).unwrap();
        assert_eq!(parse_replies(&out[..n]).1.len(), 3);
        assert!(s.is_ready());
        assert_eq!(s.version(), 0);
    }
}
