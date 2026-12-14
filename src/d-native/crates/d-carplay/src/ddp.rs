// SPDX-License-Identifier: GPL-3.0-or-later
//! S2 센터 DDP `RequestLayout` 목표 게시소.
//!
//! 세션 외관 해석기(`/info` root `nightMode`·센터 지도 `target=1` 티켓과 같은 유효 밝기)가 값을 게시하고,
//! 같은 프로세스의 7135 `UiSync` 송신기(JNI `nativeUiSyncStep` op 1·3)가 읽는다. 값은 한 단어에 원자적으로
//! 담기며(무잠금), 가장 최근 세션 세대만 덮어쓸 수 있다. 세션이 S2를 벗어나거나 밝기를 모르면 자기 세대의
//! 값을 지워(세대 번호는 유지) 송신기가 대기 중인 요청과 재시도를 즉시 취소하게 하고, 이전 세대의 늦은 게시를 막는다.
use crate::policy::{DiagProfile, Mode};
use core::sync::atomic::{AtomicU64, Ordering};

const OWNER_SHIFT: u32 = 8;
const TARGET_VALID: u64 = 1 << 1;
const PROFILE_VALID: u64 = 1 << 7;
const PROFILE_SHIFT: u32 = 4;

/// 게시소 한 단어의 해석: 게시한 최신 세션 세대(32비트, 0 = 게시 없음), 그 세대가 입구에서 고정한 진단 프로필
/// 코드(0..=7), 센터 DDP 목표(`0` 라이트·`1` 다크). 세 값은 한 번의 원자 쓰기로 함께 바뀐다.
#[derive(Clone, Copy, Debug, Default, Eq, PartialEq)]
pub struct Snapshot {
    pub generation: u32,
    pub profile: Option<u8>,
    pub target: Option<u8>,
}

/// 원자 단어 하나의 게시소. 0 = 아무 세션도 게시하지 않음.
pub struct Board(AtomicU64);

impl Default for Board {
    fn default() -> Self {
        Self::new()
    }
}

impl Board {
    #[must_use]
    pub const fn new() -> Self {
        Self(AtomicU64::new(0))
    }

    /// `generation` 세션의 진단 프로필(0..=7)과 센터 목표(0·1)를 함께 게시한다. `None`은 그 값이 없다는 뜻이며
    /// (S2 이탈·세션 종료·밝기 모름), 이때도 게시한 세대 번호는 남는다. 게시소가 이미 더 새로운 세대를 들고
    /// 있으면 이전 세션의 늦은 게시(값·해제 모두)는 무시한다. 범위 밖 값은 `None`과 같다.
    pub fn publish(&self, generation: u32, profile: Option<u8>, target: Option<u8>) {
        if generation == 0 {
            return;
        }
        let owner = u64::from(generation) << OWNER_SHIFT;
        let mut next = owner;
        if let Some(code @ 0..=7) = profile {
            next |= PROFILE_VALID | (u64::from(code) << PROFILE_SHIFT);
        }
        if let Some(a @ 0..=1) = target {
            next |= TARGET_VALID | u64::from(a);
        }
        let mut current = self.0.load(Ordering::Acquire);
        loop {
            if current >> OWNER_SHIFT > u64::from(generation) || next == current {
                return;
            }
            match self
                .0
                .compare_exchange_weak(current, next, Ordering::AcqRel, Ordering::Acquire)
            {
                Ok(_) => return,
                Err(seen) => current = seen,
            }
        }
    }

    /// 게시된 (세대, 프로필, 목표)를 한 번의 원자 읽기로 돌려준다.
    #[must_use]
    pub fn snapshot(&self) -> Snapshot {
        let v = self.0.load(Ordering::Acquire);
        Snapshot {
            generation: (v >> OWNER_SHIFT) as u32,
            profile: (v & PROFILE_VALID != 0).then_some(((v >> PROFILE_SHIFT) & 7) as u8),
            target: (v & TARGET_VALID != 0).then_some((v & 1) as u8),
        }
    }

    /// 언바인드 전용: 세대 기록까지 지운다.
    pub fn clear(&self) {
        self.0.store(0, Ordering::Release);
    }
}

/// 프로세스 전역 게시소(HKMC_DiPO 한 프로세스에 CarPlay 세션 표와 7135 송신기가 함께 있다). S2 세션이 입구에서
/// 고정한 진단 프로필과 센터 목표를 같은 세대로 함께 싣는다. 7135 연결은 DCP2 최신값이 아니라 이 프로필을 따르고,
/// 자기가 인수한 lane 3 키의 세대와 이 세대가 같을 때만 센터 목표를 보낸다.
pub static BOARD: Board = Board::new();

/// 세션 하나의 DDP 목표. S2 무선 세션이 uiSync(7135)를 승인했고, 세션 입구에서 고정한 진단 프로필이 센터
/// 협상에 참여하며(D·DA), 유효 밝기가 0·1일 때만 `Some`이다. `/info`의 root `nightMode`와 같은 값을 쓴다.
#[must_use]
pub fn decide(mode: Mode, ui_sync: bool, wireless: bool, night: i8, profile: DiagProfile) -> Option<u8> {
    if mode != Mode::S2 || !ui_sync || !wireless || !profile.joins_center() {
        return None;
    }
    match night {
        0 => Some(0),
        1 => Some(1),
        _ => None,
    }
}

#[cfg(test)]
#[allow(clippy::unwrap_used, clippy::indexing_slicing, clippy::arithmetic_side_effects)]
mod tests {
    use super::*;

    fn snap(generation: u32, profile: Option<u8>, target: Option<u8>) -> Snapshot {
        Snapshot { generation, profile, target }
    }

    #[test]
    fn newest_generation_owns_the_board_and_older_publishes_are_refused() {
        let b = Board::new();
        assert_eq!(b.snapshot(), Snapshot::default());
        b.publish(0, Some(0), Some(1));
        assert_eq!(b.snapshot(), Snapshot::default(), "generation 0 is never a session");
        b.publish(5, Some(0), Some(1));
        assert_eq!(b.snapshot(), snap(5, Some(0), Some(1)));
        // An older session's late tick never overwrites or clears the newer one.
        b.publish(4, Some(3), Some(0));
        b.publish(4, None, None);
        assert_eq!(b.snapshot(), snap(5, Some(0), Some(1)));
        // The owner changes its value freely (light <-> dark), profile and target in one word.
        b.publish(5, Some(4), Some(0));
        assert_eq!(b.snapshot(), snap(5, Some(4), Some(0)));
        // Out-of-range values publish as "none" but keep the generation.
        b.publish(5, Some(8), Some(2));
        assert_eq!(b.snapshot(), snap(5, None, None));
        b.clear();
        assert_eq!(b.snapshot(), Snapshot::default());
    }

    #[test]
    fn p1_1_clearing_keeps_the_newest_generation_so_older_owners_cannot_republish() {
        let b = Board::new();
        // publish(5, Some(0)) -> publish(6, None): owner 5's target must not survive.
        b.publish(5, Some(0), Some(0));
        b.publish(6, None, None);
        assert_eq!(b.snapshot(), snap(6, None, None));
        // ... and owner 5 cannot put it back after the newest owner cleared it.
        b.publish(5, Some(0), Some(0));
        assert_eq!(b.snapshot(), snap(6, None, None));
        // The newest owner's own clear keeps its generation too.
        b.publish(7, Some(0), Some(1));
        b.publish(7, None, None);
        b.publish(6, Some(0), Some(1));
        assert_eq!(b.snapshot(), snap(7, None, None));
        // Profile and target always come from the same generation (no mixed reads).
        b.publish(8, Some(2), None);
        assert_eq!(b.snapshot(), snap(8, Some(2), None));
    }

    #[test]
    fn publication_crosses_the_old_22_bit_limit_and_keeps_all_owner_bits() {
        let b = Board::new();
        let old = 0x003f_ffff;
        let new = 0x0040_0000;
        b.publish(old, Some(0), Some(0));
        assert_eq!(b.snapshot(), snap(old, Some(0), Some(0)));
        b.publish(new, Some(1), Some(1));
        b.publish(old, None, None);
        b.publish(old, Some(0), Some(0));
        assert_eq!(b.snapshot(), snap(new, Some(1), Some(1)));
        b.publish(u32::MAX, Some(7), Some(0));
        b.publish(new, None, None);
        assert_eq!(b.snapshot(), snap(u32::MAX, Some(7), Some(0)));
        b.publish(u32::MAX, None, None);
        assert_eq!(b.snapshot(), snap(u32::MAX, None, None));
    }

    #[test]
    fn decide_matches_the_s2_ui_sync_contract() {
        for profile in [DiagProfile::Ddp, DiagProfile::DdpLoose] {
            assert_eq!(decide(Mode::S2, true, true, 0, profile), Some(0));
            assert_eq!(decide(Mode::S2, true, true, 1, profile), Some(1));
            assert_eq!(decide(Mode::S2, true, true, -1, profile), None);
            assert_eq!(decide(Mode::S2, false, true, 1, profile), None);
            assert_eq!(decide(Mode::S2, true, false, 1, profile), None);
            assert_eq!(decide(Mode::S1, true, true, 1, profile), None);
            assert_eq!(decide(Mode::S0, true, true, 0, profile), None);
        }
        for profile in [DiagProfile::Reference, DiagProfile::MapAutomatic, DiagProfile::MapAlways,
            DiagProfile::SignalOnly, DiagProfile::CenterAppearance] {
            assert_eq!(decide(Mode::S2, true, true, 1, profile), None);
        }
    }

    #[test]
    fn concurrent_publishers_converge_to_the_newest_generation() {
        let b = std::sync::Arc::new(Board::new());
        let handles: std::vec::Vec<_> = (1..=8u32)
            .map(|g| {
                let b = b.clone();
                std::thread::spawn(move || {
                    for i in 0..2000u32 {
                        b.publish(g, Some((g & 7) as u8), Some((i & 1) as u8));
                        if i % 7 == 0 {
                            b.publish(g, None, None);
                        }
                        let s = b.snapshot();
                        if let Some(p) = s.profile {
                            assert_eq!(u32::from(p), s.generation & 7, "profile from another generation");
                        }
                    }
                    b.publish(g, Some((g & 7) as u8), Some(1));
                })
            })
            .collect();
        for h in handles {
            h.join().unwrap();
        }
        assert_eq!(b.snapshot(), snap(8, Some(0), Some(1)));
    }
}
