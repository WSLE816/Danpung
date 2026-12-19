// SPDX-License-Identifier: GPL-3.0-or-later
//! 같은 프로세스(HKMC_DiPO)의 Java VsChannel에 데이터 스트림 키를 넘기는 메모리 링.
//!
//! r1은 `files/cpc-vs-{0,1,3}.key`에 평문 키를 썼다. r2는 RTSP SETUP 스레드가
//! `T_DERIVE_STREAM_KEYS` 결과(읽기 32 B + 쓰기 32 B)를 레인별 2-슬롯 링에 게시하고,
//! 수락 스레드가 `nativeTakeStreamKey`로 가장 최신 에포크를 한 번 복사하면서 즉시 0으로 지운다.
//! 슬롯이 두 개이므로 빠른 재연결이 아직 가져가지 않은 직전 키를 지우지 않고, 가져가는 중인
//! 슬롯은 덮어쓰지 않는다. 락·할당·파일 I/O가 없다.
use core::{
    cell::UnsafeCell,
    sync::atomic::{AtomicI32, AtomicU64, Ordering},
};

pub const KEY_BYTES: usize = 64;
const EMPTY: u64 = 0;
const WRITING: u64 = 1;
const READY: u64 = 2;
const TAKING: u64 = 3;
const CANCELLED: u64 = 4;
const PHASE: u64 = 7;

struct Slot {
    // 상위 비트는 세션 일련번호. 작성권 획득과 세션 태그 게시가 같은 CAS다.
    state: AtomicU64,
    epoch: AtomicU64,
    key: UnsafeCell<[u8; KEY_BYTES]>,
    layout: AtomicI32,
}

pub struct KeyRing {
    lanes: [[Slot; 2]; 3],
    epoch: AtomicU64,
    revoked_below: AtomicU64,
    consumed: [AtomicU64; 3],
}

/// A pending stream must not be consumable until the receiver accepts its
/// reply. Dropping a reservation after an error or teardown erases only the
/// slot claimed by that operation, even during an overlapping connection.
pub(crate) struct Pending<'a> {
    ring: &'a KeyRing,
    slot: Option<&'a Slot>,
    tag: u64,
    epoch: u64,
    consumed: &'a AtomicU64,
}

impl Pending<'_> {
    pub(crate) fn commit(mut self) -> Option<u64> {
        if self.epoch <= self.consumed.load(Ordering::Acquire) {
            return None;
        }
        let slot = self.slot.take()?;
        self.ring.finish_publish(slot, self.tag, self.epoch)
    }
}

impl Drop for Pending<'_> {
    fn drop(&mut self) {
        if let Some(slot) = self.slot.take() {
            slot.wipe_owned();
            slot.state.store(EMPTY, Ordering::Release);
        }
    }
}

// SAFETY: only the owner of WRITING/TAKING touches a key. Cancellation can
// mark a slot, but only its owner may wipe it and publish EMPTY again.
unsafe impl Sync for KeyRing {}

#[derive(Debug, Eq, PartialEq)]
pub enum TakeError {
    Lane,
}

fn lane_index(lane: i32) -> Option<usize> {
    match lane {
        0 => Some(0),
        1 => Some(1),
        3 => Some(2),
        _ => None,
    }
}

use d_common::zeroize as wipe;

impl Slot {
    /// WRITING 또는 TAKING을 소유한 스레드만 호출한다.
    fn wipe_owned(&self) {
        // SAFETY: only the operation owning WRITING or TAKING releases a slot.
        unsafe { wipe(&mut *self.key.get()) };
        self.layout.store(-1, Ordering::Relaxed);
        self.epoch.store(0, Ordering::Relaxed);
    }

    fn discard(&self, session: Option<u32>) {
        let mut state = self.state.load(Ordering::Acquire);
        loop {
            if session.is_some_and(|tag| u64::from(tag) != state >> 3) { return; }
            let phase = state & PHASE;
            let next = match phase {
                READY => TAKING,
                WRITING | TAKING => CANCELLED,
                _ => return,
            };
            match self.state.compare_exchange(state, (state & !PHASE) | next, Ordering::AcqRel, Ordering::Acquire) {
                Err(changed) => state = changed,
                Ok(_) => {
                    if phase == READY {
                        self.wipe_owned();
                        self.state.store(EMPTY, Ordering::Release);
                    }
                    return;
                }
            }
        }
    }
}

impl KeyRing {
    pub const fn new() -> Self {
        // 각 슬롯은 배열 초기화마다 새로 만들어진다(공유 상수 아님).
        #[allow(clippy::declare_interior_mutable_const)]
        const SLOT: Slot = Slot {
            state: AtomicU64::new(EMPTY),
            epoch: AtomicU64::new(0),
            key: UnsafeCell::new([0; KEY_BYTES]),
            layout: AtomicI32::new(-1),
        };
        Self {
            lanes: [[SLOT, SLOT], [SLOT, SLOT], [SLOT, SLOT]],
            epoch: AtomicU64::new(0),
            revoked_below: AtomicU64::new(0),
            consumed: [const { AtomicU64::new(0) }; 3],
        }
    }

    /// 읽기·쓰기 키를 게시하고 에포크를 반환한다. 두 슬롯이 모두 가져가는 중이면 None.
    pub fn publish(&self, lane: i32, read: &[u8; 32], write: &[u8; 32]) -> Option<u64> {
        self.publish_with_layout(lane, read, write, 0)
    }

    pub fn publish_with_layout(&self, lane: i32, read: &[u8; 32], write: &[u8; 32], layout: i32) -> Option<u64> {
        self.publish_session(0, lane, read, write, layout)
    }

    pub fn publish_session(&self, session: u32, lane: i32, read: &[u8; 32], write: &[u8; 32], layout: i32) -> Option<u64> {
        self.prepare_session(session, lane, read, write, layout)?.commit()
    }

    pub(crate) fn prepare_session(
        &self, session: u32, lane: i32, read: &[u8; 32], write: &[u8; 32], layout: i32,
    ) -> Option<Pending<'_>> {
        if layout < 0 { return None; }
        let index = lane_index(lane)?;
        let slots = self.lanes.get(index)?;
        let consumed = self.consumed.get(index)?;
        let tag = u64::from(session) << 3;
        let epoch = self.epoch.fetch_update(Ordering::SeqCst, Ordering::Relaxed, |n| n.checked_add(1)).ok()?.wrapping_add(1);
        // 오래된(작은 에포크) 또는 빈 슬롯을 먼저 쓴다. 가져가는 중인 슬롯은 건너뛴다.
        let [a, b] = slots;
        let order = if a.epoch.load(Ordering::Relaxed) <= b.epoch.load(Ordering::Relaxed) {
            [a, b]
        } else {
            [b, a]
        };
        for slot in order {
            let current = slot.state.load(Ordering::Acquire);
            if !matches!(current & PHASE, EMPTY | READY) {
                continue;
            }
            if slot
                .state
                .compare_exchange(current, tag | WRITING, Ordering::AcqRel, Ordering::Relaxed)
                .is_err()
            {
                continue;
            }
            // SAFETY: the successful CAS grants this producer exclusive access until commit or drop.
            unsafe {
                if let ([r, w], _) = (*slot.key.get()).as_chunks_mut::<32>() {
                    *r = *read;
                    *w = *write;
                }
            }
            slot.layout.store(layout, Ordering::Relaxed);
            slot.epoch.store(epoch, Ordering::Relaxed);
            return Some(Pending { ring: self, slot: Some(slot), tag, epoch, consumed });
        }
        None
    }

    fn finish_publish(&self, slot: &Slot, tag: u64, epoch: u64) -> Option<u64> {
        if epoch > self.revoked_below.load(Ordering::SeqCst) &&
            slot.state.compare_exchange(tag | WRITING, tag | READY, Ordering::AcqRel, Ordering::Acquire).is_ok() {
            return Some(epoch);
        }
        slot.wipe_owned();
        slot.state.store(EMPTY, Ordering::Release);
        None
    }

    /// 가장 최신 키를 out에 복사하고 슬롯을 지운다. 키가 없으면 Ok(false).
    pub fn take(&self, lane: i32, out: &mut [u8; KEY_BYTES]) -> Result<bool, TakeError> {
        if lane_index(lane).is_none() { return Err(TakeError::Lane); }
        self.take_result(lane,out).map(|result| result != 0)
    }

    /// 0/1/3은 종전 64 B 계약, 4/5는 동일한 0/1 슬롯을 소비하며 세션 레이아웃+1을 돌려준다.
    pub fn take_result(&self, selector: i32, out: &mut [u8; KEY_BYTES]) -> Result<i32, TakeError> {
        self.take_result_tagged(selector, out).map(|(result, _)| result)
    }

    /// [`Self::take_result`]와 같고, 가져간 키를 게시한 세션 일련번호(`publish_session`의 `session`, 키가 없거나
    /// 세션 없이 게시된 키는 0)를 함께 돌려준다. 7135 연결은 이 값으로 자기 CarPlay 세션 세대에 결속한다.
    pub fn take_result_tagged(&self, selector: i32, out: &mut [u8; KEY_BYTES]) -> Result<(i32, u32), TakeError> {
        let (lane, metadata) = match selector { 4 => (0,true), 5 => (1,true), lane => (lane,false) };
        let index = lane_index(lane).ok_or(TakeError::Lane)?;
        let slots = self.lanes.get(index).ok_or(TakeError::Lane)?;
        let consumed = self.consumed.get(index).ok_or(TakeError::Lane)?;
        loop {
            let newest = slots
                .iter()
                .filter_map(|s| {
                    let state = s.state.load(Ordering::Acquire);
                    (state & PHASE == READY).then_some((s, state))
                })
                .max_by_key(|(s, _)| s.epoch.load(Ordering::Relaxed));
            let Some((slot, ready)) = newest else {
                return Ok((0, 0));
            };
            let tag = u32::try_from(ready >> 3).unwrap_or(0);
            let taking = (ready & !PHASE) | TAKING;
            if slot
                .state
                .compare_exchange(ready, taking, Ordering::AcqRel, Ordering::Relaxed)
                .is_err()
            {
                continue;
            }
            let epoch = slot.epoch.load(Ordering::Relaxed);
            let layout = slot.layout.load(Ordering::Relaxed);
            // SAFETY: the successful transition to TAKING excludes all other key accesses.
            unsafe { *out = *slot.key.get(); }
            slot.wipe_owned();
            if slot.state.compare_exchange(taking, EMPTY, Ordering::AcqRel, Ordering::Relaxed).is_err() {
                slot.state.store(EMPTY, Ordering::Release);
                wipe(out);
                return Ok((0, 0));
            }
            if epoch <= self.revoked_below.load(Ordering::SeqCst) {
                wipe(out);
                return Ok((0, 0));
            }
            // A slow older reply can finish after a newer key was taken.
            // Never hand it out on a later connection, even for the same lane.
            if epoch <= consumed.fetch_max(epoch, Ordering::AcqRel) {
                wipe(out);
                continue;
            }
            // 같은 레인의 더 오래된 미수령 키는 다음 세션에 쓰이지 않도록 함께 지운다.
            for other in slots {
                let ready = other.state.load(Ordering::Acquire);
                let taking = (ready & !PHASE) | TAKING;
                if ready & PHASE == READY && other
                    .state
                    .compare_exchange(ready, taking, Ordering::AcqRel, Ordering::Relaxed)
                    .is_ok()
                {
                    // 소비 중 새로 도착한 에포크는 다음 수락자에게 그대로 남긴다.
                    if other.epoch.load(Ordering::Relaxed) > epoch &&
                        other.state.compare_exchange(taking, ready, Ordering::AcqRel, Ordering::Acquire).is_ok() {
                        continue;
                    }
                    other.wipe_owned();
                    other.state.store(EMPTY, Ordering::Release);
                }
            }
            // VS metadata is unsigned layout + 1 in a jint. All 31 bits
            // set must reach Java as i32::MIN, distinct from 0 and -1.
            return Ok((if metadata { layout.wrapping_add(1) } else { KEY_BYTES as i32 }, tag));
        }
    }

    /// 종료된 세션만 철회한다. 겹쳐 있는 다른 세션의 키는 보존한다.
    pub fn clear_session(&self, tag: u32) {
        for slot in self.lanes.iter().flatten() {
            slot.discard(Some(tag));
        }
    }

    /// 언바인드는 이미 에포크를 받은 작성자가 이후 슬롯을 차지해도 게시할 수 없게 한다.
    pub fn clear(&self) {
        self.revoked_below.fetch_max(self.epoch.load(Ordering::SeqCst), Ordering::SeqCst);
        for slot in self.lanes.iter().flatten() {
            slot.discard(None);
        }
    }
}

impl Default for KeyRing {
    fn default() -> Self {
        Self::new()
    }
}

#[cfg(test)]
#[allow(clippy::indexing_slicing, clippy::unwrap_used)]
mod tests {
    use super::*;

    #[test]
    fn rejected_or_cancelled_reply_is_not_visible_and_leaves_no_key() {
        for cancel in [false, true] {
            let ring = KeyRing::new();
            let mut out = [0; KEY_BYTES];
            let pending = ring.prepare_session(3, 1, &[1; 32], &[2; 32], 7).unwrap();
            assert_eq!(ring.take_result_tagged(5, &mut out), Ok((0, 0)));
            ring.publish_session(4, 1, &[3; 32], &[4; 32], 5).unwrap();
            if cancel {
                ring.clear_session(3);
                assert!(pending.commit().is_none());
            } else {
                drop(pending);
            }
            assert_eq!(ring.take_result_tagged(5, &mut out), Ok((6, 4)));
            assert_eq!(out[0], 3);
            assert_eq!(ring.take_result(5, &mut out), Ok(0));
            for slot in &ring.lanes[1] {
                assert_eq!(slot.state.load(Ordering::Acquire), EMPTY);
                // SAFETY: the ring is unique and no producer is outstanding.
                assert_eq!(unsafe { *slot.key.get() }, [0; KEY_BYTES]);
            }
        }
    }

    #[test]
    fn late_older_reply_cannot_reappear_after_newer_take() {
        let ring = KeyRing::new();
        let mut out = [0; KEY_BYTES];
        let earlier = ring.prepare_session(8, 0, &[7; 32], &[8; 32], 6).unwrap();
        ring.publish_session(9, 0, &[2; 32], &[1; 32], 1).unwrap();
        assert_eq!(ring.take_result_tagged(4, &mut out), Ok((2, 9)));
        assert!(earlier.commit().is_none());
        out.fill(0);
        assert_eq!(ring.take_result_tagged(4, &mut out), Ok((0, 0)));
        assert_eq!(out, [0; KEY_BYTES]);
        ring.publish_session(10, 0, &[4; 32], &[5; 32], 8).unwrap();
        assert_eq!(ring.take_result_tagged(4, &mut out), Ok((9, 10)));
    }

    #[test]
    fn overlapping_producers_never_publish_partial_or_cancelled_bytes() {
        let ring = KeyRing::new();
        let turns: u32 = if cfg!(miri) { 4 } else { 1000 };
        std::thread::scope(|scope| {
            for producer in [1, 2] {
                let ring = &ring;
                scope.spawn(move || {
                    for i in 0..turns {
                        let session = producer + i * 2;
                        let value = (session % 251) as u8;
                        if let Some(pending) = ring.prepare_session(session, 3, &[value; 32], &[!value; 32], 7) {
                            std::thread::yield_now();
                            if session % 3 != 0 { pending.commit(); }
                        }
                    }
                });
            }
            scope.spawn(|| {
                for id in 1..=turns * 2 {
                    ring.clear_session(id);
                    std::thread::yield_now();
                }
            });
            let mut out = [0; KEY_BYTES];
            for _ in 0..turns * 2 {
                if let (64, tag) = ring.take_result_tagged(3, &mut out).unwrap() {
                    assert_ne!(tag % 3, 0);
                    let value = (tag % 251) as u8;
                    assert_eq!(&out[..32], &[value; 32]);
                    assert_eq!(&out[32..], &[!value; 32]);
                }
                std::thread::yield_now();
            }
        });
        ring.clear();
        for slot in ring.lanes.iter().flatten() {
            assert_eq!(slot.state.load(Ordering::Acquire), EMPTY);
            // SAFETY: all producers and consumers have joined.
            assert_eq!(unsafe { *slot.key.get() }, [0; KEY_BYTES]);
        }
    }

    #[test]
    fn take_returns_newest_and_zeroizes_both_slots() {
        let ring = KeyRing::new();
        let mut out = [0xaa; KEY_BYTES];
        assert_eq!(ring.take(0, &mut out), Ok(false));
        assert_eq!(ring.take(2, &mut out), Err(TakeError::Lane));
        let e1 = ring.publish(0, &[1; 32], &[2; 32]).unwrap();
        let e2 = ring.publish(0, &[3; 32], &[4; 32]).unwrap();
        assert!(e2 > e1);
        assert!(ring.take(0, &mut out).unwrap());
        assert_eq!(&out[..32], &[3; 32]);
        assert_eq!(&out[32..], &[4; 32]);
        // 직전 키도 함께 지워졌다.
        assert_eq!(ring.take(0, &mut out), Ok(false));
        for slot in ring.lanes[0].iter() {
            assert_eq!(unsafe { *slot.key.get() }, [0; KEY_BYTES]);
        }
    }

    #[test]
    fn p1_1_taken_key_reports_the_session_that_published_it() {
        let ring = KeyRing::new();
        let mut out = [0; KEY_BYTES];
        assert_eq!(ring.take_result_tagged(3, &mut out), Ok((0, 0)));
        ring.publish_session(41, 3, &[1; 32], &[2; 32], 0).unwrap();
        ring.publish_session(42, 3, &[3; 32], &[4; 32], 0).unwrap();
        // The newest key wins and carries its own session; the older one is wiped with it.
        assert_eq!(ring.take_result_tagged(3, &mut out), Ok((64, 42)));
        assert_eq!(out[0], 3);
        assert_eq!(ring.take_result_tagged(3, &mut out), Ok((0, 0)));
        ring.publish(3, &[5; 32], &[6; 32]).unwrap();
        assert_eq!(ring.take_result_tagged(3, &mut out), Ok((64, 0)), "sessionless keys are untagged");
    }

    #[test]
    fn ended_session_wipes_every_untaken_key_and_preserves_the_other_session() {
        let ring = KeyRing::new();
        let mut out = [0; KEY_BYTES];
        for lane in [0, 1, 3] {
            ring.publish_session(20, lane, &[1; 32], &[2; 32], 7).unwrap();
        }
        ring.publish_session(21, 1, &[3; 32], &[4; 32], 7).unwrap();
        ring.clear_session(20);
        assert_eq!(ring.take_result(0, &mut out), Ok(0));
        assert_eq!(ring.take_result(3, &mut out), Ok(0));
        assert_eq!(ring.take_result(1, &mut out), Ok(64));
        assert_eq!(out[0], 3);
        for slot in ring.lanes.iter().flatten() {
            assert_eq!(unsafe { *slot.key.get() }, [0; KEY_BYTES]);
            assert_eq!(slot.state.load(Ordering::Relaxed), EMPTY);
        }
    }

    #[test]
    fn revocation_during_write_or_before_reservation_cannot_publish_the_key() {
        for global in [false, true] {
            let ring = KeyRing::new();
            let tag = 27 << 3;
            let slot = &ring.lanes[0][0];
            ring.epoch.store(1, Ordering::Relaxed);
            slot.state.store(tag | WRITING, Ordering::Relaxed);
            unsafe { *slot.key.get() = [99; KEY_BYTES]; }
            if global { ring.clear(); } else { ring.clear_session(27); }
            assert_eq!(ring.finish_publish(slot, tag, 1), None);
            assert_eq!(unsafe { *slot.key.get() }, [0; KEY_BYTES]);
            if global {
                // 에포크만 받은 후 정지한 다른 작성자가 clear 뒤 늦게 슬롯을 청구한 경우.
                slot.state.store(tag | WRITING, Ordering::Relaxed);
                unsafe { *slot.key.get() = [88; KEY_BYTES]; }
                assert_eq!(ring.finish_publish(slot, tag, 1), None);
                assert_eq!(unsafe { *slot.key.get() }, [0; KEY_BYTES]);
            }
            assert_eq!(ring.take_result(0, &mut [0; KEY_BYTES]), Ok(0));
        }
    }

    #[test]
    fn layout_and_legacy_selectors_consume_the_same_epoch_once() {
        let ring=KeyRing::new();
        let mut bytes=[0;KEY_BYTES];
        for (lane,selector) in [(0,4),(1,5)] {
            ring.publish_with_layout(lane,&[1;32],&[2;32],7).unwrap();
            ring.publish_with_layout(lane,&[3;32],&[4;32],0).unwrap();
            assert_eq!(ring.take_result(selector,&mut bytes),Ok(1));
            assert_eq!(bytes[0],3);
            assert_eq!(ring.take_result(lane,&mut bytes),Ok(0));
            ring.publish_with_layout(lane,&[5;32],&[6;32],12345).unwrap();
            assert_eq!(ring.take_result(selector,&mut bytes),Ok(12346));
            assert_eq!(ring.take_result(selector,&mut bytes),Ok(0));
            ring.publish_with_layout(lane,&[7;32],&[8;32],12345).unwrap();
            assert_eq!(ring.take_result(lane,&mut bytes),Ok(64));
            assert_eq!(ring.take_result(selector,&mut bytes),Ok(0));
            assert!(ring.publish_with_layout(lane, &[7;32], &[8;32], -1).is_none());
            ring.publish_with_layout(lane, &[7;32], &[8;32], i32::MAX).unwrap();
            assert_eq!(ring.take_result(selector, &mut bytes), Ok(i32::MIN));
            assert_eq!(ring.take_result(lane, &mut bytes), Ok(0));
        }
        assert_eq!(ring.take_result(6,&mut bytes),Err(TakeError::Lane));
    }

    #[test]
    fn lanes_are_independent_and_reconnect_keeps_untaken_key() {
        let ring = KeyRing::new();
        let mut out = [0; KEY_BYTES];
        ring.publish(0, &[1; 32], &[1; 32]).unwrap();
        ring.publish(1, &[2; 32], &[2; 32]).unwrap();
        ring.publish(3, &[3; 32], &[3; 32]).unwrap();
        assert!(ring.take(1, &mut out).unwrap());
        assert_eq!(out[0], 2);
        assert!(ring.take(3, &mut out).unwrap());
        assert_eq!(out[0], 3);
        // 세 번째 게시는 가장 오래된 슬롯을 덮고 최신을 보존한다.
        ring.publish(0, &[4; 32], &[4; 32]).unwrap();
        ring.publish(0, &[5; 32], &[5; 32]).unwrap();
        assert!(ring.take(0, &mut out).unwrap());
        assert_eq!(out[0], 5);
        ring.publish(0, &[6; 32], &[6; 32]).unwrap();
        ring.clear();
        assert_eq!(ring.take(0, &mut out), Ok(false));
    }
}
