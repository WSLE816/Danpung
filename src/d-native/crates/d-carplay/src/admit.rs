// SPDX-License-Identifier: GPL-3.0-or-later
//! `danpung-cpc.admit` v1: CarPlay 세션 입구 승인 한 줄 진단. 숫자·열거값만 담는다(PII 없음).
//!
//! 필드 순서: `v order hook policy_state caps_sign wireless admitted latched offer approved publish_stage`.
//! - `order`: 0 미정, 1 기능 SETUP → /info(실차·LIVI·CPUL 순서), 2 /info → 기능 SETUP.
//! - `hook`: 1 /info, 2 기능 SETUP, 3 세션 생성 전 /info.
//! - `policy_state`: 0 최신 DCP2 스냅숏, 1 미게시·빈 정책, 2 게시 경합(이전 세션 정책 유지), 3 경합(이전 정책 없음).
//! - `caps_sign`: 0 정책 없음, 1 caps ≥ 0, 2 caps < 0(공조 준비 전).
//! - `wireless`: 0 유선, 1 무선, 2 알 수 없음(세션 생성 전).
//! - `admitted`: 이번 호출의 최신 정책 입구 판정(S0..S2). `latched`: 처리 직후 세션 래치 모드(S0..S2).
//! - `offer`·`approved`: 기능 비트 0..15, 없으면 16.
//! - `publish_stage`: [`Stage`] 값. 실패 단계면 그 단계에서 세션을 순정(S0)으로 되돌렸다.
use crate::policy::{Policy, SessionLatch};
use crate::policy_mailbox::ReadError;

pub const VERSION: u32 = 1;
pub const FIELDS: usize = 11;
/// offer·approved가 없을 때의 값. 기능 비트는 0..15다.
pub const ABSENT: u32 = 16;

#[repr(u8)]
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum Hook {
    Info = 1,
    Setup = 2,
    PreSessionInfo = 3,
}

/// /info 표시 병합의 실패 단계와 SETUP 응답 결과.
#[repr(u8)]
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum Stage {
    /// 게시를 시도하지 않았다(S0 세션·비기능 SETUP 등).
    None = 0,
    Pixels = 1,
    VspiCf = 2,
    PlistCreate = 3,
    Overlay = 4,
    Patch = 5,
    Merge = 6,
    /// /info 표시·VSPI 병합 완료.
    Published = 7,
    /// SETUP enabledFeatures 배열을 만들지 못했다.
    ReplyAlloc = 8,
    /// SETUP 응답에 enabledFeatures를 실었다.
    Reply = 9,
    /// 세션 생성 전 /info에서 식별 부트스트랩만 저장했다.
    Identity = 10,
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct Admit {
    order: u8,
    hook: Hook,
    policy_state: u8,
    caps_sign: u8,
    wireless: u8,
    admitted: u8,
    latched: u8,
    offer: Option<u8>,
    approved: Option<u8>,
    stage: Stage,
}

fn policy_state(read: &Result<Policy, ReadError>, kept: Option<&Policy>) -> u8 {
    match read {
        Ok(_) => 0,
        Err(ReadError::Empty) => 1,
        Err(ReadError::Busy) if kept.is_some() => 2,
        Err(ReadError::Busy) => 3,
    }
}

impl Admit {
    /// `policy`는 이번 호출이 세션에 적용한 정책(경합이면 이전 세션 정책)이다.
    pub fn new(
        hook: Hook,
        latch: Option<&SessionLatch>,
        read: &Result<Policy, ReadError>,
        policy: Option<&Policy>,
        wireless: Option<bool>,
    ) -> Self {
        Self {
            order: latch.map_or(0, SessionLatch::order),
            hook,
            policy_state: policy_state(read, policy),
            caps_sign: match policy {
                None => 0,
                Some(p) if p.caps_mask >= 0 => 1,
                Some(_) => 2,
            },
            wireless: wireless.map_or(2, u8::from),
            admitted: policy.map_or(0, |p| p.admission(wireless.unwrap_or(true), true) as u8),
            latched: latch.map_or(0, |l| l.mode() as u8),
            offer: latch.and_then(SessionLatch::offer),
            approved: latch.and_then(SessionLatch::approved),
            stage: Stage::None,
        }
    }

    pub fn with_stage(self, stage: Stage) -> Self {
        Self { stage, ..self }
    }

    pub fn values(&self) -> [u32; FIELDS] {
        let bits = |v: Option<u8>| v.map_or(ABSENT, u32::from);
        [
            VERSION,
            u32::from(self.order),
            self.hook as u32,
            u32::from(self.policy_state),
            u32::from(self.caps_sign),
            u32::from(self.wireless),
            u32::from(self.admitted),
            u32::from(self.latched),
            bits(self.offer),
            bits(self.approved),
            self.stage as u32,
        ]
    }
}

/// 세션 생성 전 GET /info: S1 공조 또는 S2 테마가 요청한 차량 식별만 저장한다.
pub fn presession_identity(read: &Result<Policy, ReadError>) -> bool {
    read.as_ref().is_ok_and(|p| p.session_identity_requested(true))
}

fn push_bytes(out: &mut [u8; 256], at: &mut usize, part: &[u8]) -> Option<()> {
    let end = at.checked_add(part.len())?;
    // copy_from_slice의 길이 패닉 경로를 ARM 산출물에 남기지 않는다(G-ELF1).
    for (d, &s) in out.get_mut(*at..end)?.iter_mut().zip(part) {
        *d = s;
    }
    *at = end;
    Some(())
}

fn push_u32(out: &mut [u8; 256], at: &mut usize, mut value: u32) -> Option<()> {
    let mut digits = [0u8; 10];
    let mut start = digits.len();
    loop {
        start = start.checked_sub(1)?;
        *digits.get_mut(start)? = b'0'.wrapping_add((value % 10) as u8);
        value /= 10;
        if value == 0 {
            break;
        }
    }
    push_bytes(out, at, digits.get(start..)?)
}

fn push_fields(out: &mut [u8; 256], at: &mut usize, values: &[u32; FIELDS], sep: &[u8]) -> Option<()> {
    for (i, &v) in values.iter().enumerate() {
        if i != 0 {
            push_bytes(out, at, sep)?;
        }
        push_u32(out, at, v)?;
    }
    push_bytes(out, at, b"\n")
}

/// 한 세션 내 `PreSessionInfo`(`hook=3`)·`Setup`(`hook=2`)·`Info`(`hook=1`) 이력을 누적하고
/// `danpung-cpc.admit` 다중 행 레코드(1행 최신 11개 공백 구분 정수 + `pre=`/`setup=`/`info=` 행)를 생성한다.
#[derive(Clone, Copy, Debug, Default, Eq, PartialEq)]
pub struct AdmitLog {
    hooks: [Option<[u32; FIELDS]>; 3],
    latest: Option<[u32; FIELDS]>,
    generation: u32,
    presession_rotated: bool,
}

pub type AdmitHistory = AdmitLog;

impl AdmitLog {
    #[must_use]
    pub const fn new() -> Self {
        Self {
            hooks: [None, None, None],
            latest: None,
            generation: 0,
            presession_rotated: false,
        }
    }

    pub fn reset(&mut self) {
        *self = Self::new();
    }

    /// 새 네이티브 세션 세대 진입 시 호출한다. 직전 세션 진단 파일의 `.prev` 회전이 필요하면 `true`를 반환한다.
    pub fn begin_session(&mut self, generation: u32) -> bool {
        if generation == 0 || generation == self.generation {
            return false;
        }
        let [pre, setup, info] = &mut self.hooks;
        if self.presession_rotated {
            *setup = None;
            *info = None;
            self.generation = generation;
            self.presession_rotated = false;
            let _ = pre;
            false
        } else {
            *pre = None;
            *setup = None;
            *info = None;
            self.latest = None;
            self.generation = generation;
            self.presession_rotated = false;
            true
        }
    }

    /// 훅 한 건을 기록하고, 이번 호출이 새 세션 입구여서 `.prev` 파일 회전을 수행해야 하면 `true`를 반환한다.
    pub fn record(&mut self, generation: u32, row: &Admit) -> bool {
        let vals = row.values();
        match row.hook {
            Hook::PreSessionInfo => {
                let [pre, setup, info] = &self.hooks;
                let had_session = self.generation != 0 || setup.is_some() || info.is_some();
                if had_session {
                    self.hooks = [Some(vals), None, None];
                    self.latest = Some(vals);
                    self.generation = 0;
                    self.presession_rotated = true;
                    true
                } else {
                    let rotate = !self.presession_rotated && pre.is_none();
                    if rotate {
                        self.presession_rotated = true;
                    }
                    let [pre_mut, _, _] = &mut self.hooks;
                    *pre_mut = Some(vals);
                    self.latest = Some(vals);
                    rotate
                }
            }
            Hook::Setup => {
                let rotate = if generation != 0 {
                    self.begin_session(generation)
                } else {
                    false
                };
                let [_, setup_mut, _] = &mut self.hooks;
                *setup_mut = Some(vals);
                self.latest = Some(vals);
                rotate
            }
            Hook::Info => {
                let rotate = if generation != 0 {
                    self.begin_session(generation)
                } else {
                    false
                };
                let [_, _, info_mut] = &mut self.hooks;
                *info_mut = Some(vals);
                self.latest = Some(vals);
                rotate
            }
        }
    }

    /// `out` 버퍼에 `danpung-cpc.admit` 바이트열을 기록하고 총 바이트 길이를 반환한다.
    pub fn format(&self, out: &mut [u8; 256]) -> Option<usize> {
        let latest = self.latest.as_ref()?;
        let mut at = 0usize;
        push_fields(out, &mut at, latest, b" ")?;
        let [pre, setup, info] = &self.hooks;
        for (prefix, entry) in [
            (b"pre=".as_slice(), pre),
            (b"setup=".as_slice(), setup),
            (b"info=".as_slice(), info),
        ] {
            if let Some(vals) = entry {
                push_bytes(out, &mut at, prefix)?;
                push_fields(out, &mut at, vals, b",")?;
            }
        }
        Some(at)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::policy::{Mode, ORDER_INFO_FIRST, ORDER_SETUP_FIRST};

    fn policy(flags: u16) -> Policy {
        Policy {
            mode: Mode::S2,
            appearance_setting: 0,
            car_night: -1,
            caps_mask: 0,
            screen_width_px: 1920,
            flags,
            ax1_physical_mm_w: 0,
            ax1_physical_mm_h: 0,
            ui_sync_event: 0,
            phone_ui_pref: -1,
        }
    }

    const ULTRA: u16 = 0b110; // CLIMATE | THEME
    const STANDARD: u16 = 0b010; // CLIMATE

    #[test]
    fn setup_first_offer_15_records_ultra_reply_then_info_publication() {
        let p = policy(ULTRA);
        let read = Ok(p);
        let mut latch = SessionLatch::new();
        assert_eq!(latch.on_setup(Some(&p), true, Some(15)), Some(15));
        let setup = Admit::new(Hook::Setup, Some(&latch), &read, Some(&p), Some(true));
        assert_eq!(setup.with_stage(Stage::Reply).values(), [1, 1, 2, 0, 1, 1, 2, 2, 15, 15, 9]);
        assert_eq!(latch.on_info(&p, true, true), Mode::S2);
        assert_eq!(latch.order(), ORDER_SETUP_FIRST);
        let info = Admit::new(Hook::Info, Some(&latch), &read, Some(&p), Some(true));
        assert_eq!(info.with_stage(Stage::Published).values(), [1, 1, 1, 0, 1, 1, 2, 2, 15, 15, 7]);
        // 표시 병합이 실패하면 단계 하나로 원인을 남긴다.
        for (stage, code) in [(Stage::Pixels, 1), (Stage::VspiCf, 2), (Stage::PlistCreate, 3),
                              (Stage::Overlay, 4), (Stage::Patch, 5), (Stage::Merge, 6)] {
            assert_eq!(info.with_stage(stage).values().last().copied(), Some(code));
        }
    }

    #[test]
    fn setup_first_standard_and_info_first_orders_are_distinguished() {
        let p = policy(STANDARD);
        let read = Ok(p);
        let mut latch = SessionLatch::new();
        assert_eq!(latch.on_setup(Some(&p), true, Some(15)), Some(5));
        assert_eq!(Admit::new(Hook::Setup, Some(&latch), &read, Some(&p), Some(true)).values(),
                   [1, 1, 2, 0, 1, 1, 1, 1, 15, 5, 0]);
        let u = policy(ULTRA);
        let mut legacy = SessionLatch::new();
        assert_eq!(legacy.on_info(&u, true, true), Mode::S2);
        assert_eq!(Admit::new(Hook::Info, Some(&legacy), &Ok(u), Some(&u), Some(true)).values(),
                   [1, 2, 1, 0, 1, 1, 2, 2, 16, 16, 0]);
        assert_eq!(legacy.on_setup(Some(&u), true, Some(15)), Some(15));
        assert_eq!(legacy.order(), ORDER_INFO_FIRST);
    }

    #[test]
    fn unready_wired_and_missing_policy_explain_stock_sessions() {
        let mut p = policy(ULTRA);
        p.caps_mask = -1;
        let mut latch = SessionLatch::new();
        assert_eq!(latch.on_setup(Some(&p), true, Some(15)), None);
        assert_eq!(Admit::new(Hook::Setup, Some(&latch), &Ok(p), Some(&p), Some(true)).values(),
                   [1, 1, 2, 0, 2, 1, 0, 0, 15, 16, 0]);
        let ok = policy(ULTRA);
        let mut wired = SessionLatch::new();
        assert_eq!(wired.on_setup(Some(&ok), false, Some(15)), None);
        assert_eq!(Admit::new(Hook::Setup, Some(&wired), &Ok(ok), Some(&ok), Some(false)).values(),
                   [1, 1, 2, 0, 1, 0, 0, 0, 15, 16, 0]);
        let empty = SessionLatch::new();
        assert_eq!(Admit::new(Hook::Setup, Some(&empty), &Err(ReadError::Empty), None, Some(true)).values(),
                   [1, 0, 2, 1, 0, 1, 0, 0, 16, 16, 0]);
        assert_eq!(Admit::new(Hook::Info, None, &Err(ReadError::Busy), Some(&ok), Some(true)).values()[3], 2);
        assert_eq!(Admit::new(Hook::Info, None, &Err(ReadError::Busy), None, Some(true)).values()[3], 3);
    }

    #[test]
    fn presession_identity_requires_the_corresponding_wireless_climate_policy() {
        let ultra = policy(ULTRA);
        let standard = Policy { mode: Mode::S1, ..policy(STANDARD) };
        assert!(presession_identity(&Ok(ultra)));
        // 0.9.7-r4: S1은 0x4301을 보내지 않으므로 세션 전 차량 식별을 요청하지 않는다.
        assert!(!presession_identity(&Ok(standard)));
        for p in [ultra, standard] {
            assert!(!p.session_identity_requested(false));
            assert!(!presession_identity(&Ok(Policy { mode: Mode::S0, ..p })));
            assert!(!presession_identity(&Ok(Policy { flags: p.flags | 8, ..p })));
        }
        assert!(!presession_identity(&Ok(policy(STANDARD))));
        assert!(!presession_identity(&Ok(Policy { flags: ULTRA, ..standard })));
        assert!(!presession_identity(&Ok(Policy { flags: 0, ..standard })));
        assert!(!presession_identity(&Err(ReadError::Empty)));
        assert!(!presession_identity(&Err(ReadError::Busy)));
        let row = Admit::new(Hook::PreSessionInfo, None, &Ok(ultra), Some(&ultra), None);
        assert_eq!(row.with_stage(Stage::Identity).values(), [1, 0, 3, 0, 1, 2, 2, 0, 16, 16, 10]);
    }

    #[test]
    fn admit_log_formats_three_hooks_compatible_with_cp_layout_diag_and_dcore() {
        let p = policy(ULTRA);
        let read = Ok(p);
        let mut log = AdmitLog::new();
        let mut buf = [0u8; 256];

        // 1. PreSessionInfo -> Setup -> Info in session generation 1.
        let pre = Admit::new(Hook::PreSessionInfo, None, &read, Some(&p), None)
            .with_stage(Stage::Identity);
        assert!(log.record(0, &pre));
        assert!(!log.begin_session(1));

        let mut latch = SessionLatch::new();
        assert_eq!(latch.on_setup(Some(&p), true, Some(15)), Some(15));
        let setup = Admit::new(Hook::Setup, Some(&latch), &read, Some(&p), Some(true))
            .with_stage(Stage::Reply);
        assert!(!log.record(1, &setup));

        assert_eq!(latch.on_info(&p, true, true), Mode::S2);
        let info = Admit::new(Hook::Info, Some(&latch), &read, Some(&p), Some(true))
            .with_stage(Stage::Published);
        assert!(!log.record(1, &info));

        let Some(len) = log.format(&mut buf) else {
            unreachable!();
        };
        let Ok(text) = core::str::from_utf8(buf.get(..len).unwrap_or(&[])) else {
            unreachable!();
        };
        assert_eq!(
            text,
            "1 1 1 0 1 1 2 2 15 15 7\n\
             pre=1,0,3,0,1,2,2,0,16,16,10\n\
             setup=1,1,2,0,1,1,2,2,15,15,9\n\
             info=1,1,1,0,1,1,2,2,15,15,7\n"
        );

        // Verify CpLayoutDiag.firstLineRecord contract (line 1 <= 200 B, 11 integers)
        // and d-core carplay_admit contract (first 11 whitespace tokens are ints, every token after contains '=').
        let Some((first_line, _)) = text.split_once('\n') else {
            unreachable!();
        };
        assert!(first_line.len() <= 200);
        assert_eq!(first_line.split(' ').count(), 11);
        let mut tokens = text.split_ascii_whitespace();
        for _ in 0..11 {
            let Some(tok) = tokens.next() else {
                unreachable!();
            };
            assert!(tok.parse::<u32>().is_ok());
        }
        let mut extra = 0usize;
        for tok in tokens {
            assert!(tok.contains('='));
            extra = extra.saturating_add(1);
        }
        assert_eq!(extra, 3);

        // 2. Next session starting with PreSessionInfo rotates once and clears old Setup/Info.
        assert!(log.record(0, &pre));
        let Some(len2) = log.format(&mut buf) else {
            unreachable!();
        };
        assert_eq!(
            core::str::from_utf8(buf.get(..len2).unwrap_or(&[])).ok(),
            Some("1 0 3 0 1 2 2 0 16 16 10\npre=1,0,3,0,1,2,2,0,16,16,10\n")
        );
        // Generation 2 claims that PreSessionInfo without rotating a second time.
        assert!(!log.begin_session(2));
        assert!(!log.record(2, &info));

        // 3. Direct generation 3 without PreSessionInfo rotates once and drops stale pre/info.
        assert!(log.begin_session(3));
        assert!(!log.record(3, &setup));
        let Some(len3) = log.format(&mut buf) else {
            unreachable!();
        };
        assert_eq!(
            core::str::from_utf8(buf.get(..len3).unwrap_or(&[])).ok(),
            Some("1 1 2 0 1 1 2 2 15 15 9\nsetup=1,1,2,0,1,1,2,2,15,15,9\n")
        );
    }
}
