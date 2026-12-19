// SPDX-License-Identifier: GPL-3.0-or-later
// Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI)
//! CarPlay 안내음(스트림 101) 지터 버퍼 보정. r1 `hooks.c` cpc_nav_* 동작을 그대로 옮겼다.
//!
//! 트램펄린 `cpc_stub_nav_alloc`이 바인딩과 무관하게 OEM 풀(1504 B × count) 끝에 0으로 채운
//! 72 B 꼬리를 붙인다. `initialized`만 꼬리 +0에 DNAV를 게시하고, 나머지 훅은 DNAV를 확인한
//! 뒤 스트림 로컬 필드와 원자 연산만 쓴다. OEM 세마포어/뮤텍스 안에서 실행되므로 락·할당이 없다.
#![deny(unsafe_op_in_unsafe_fn)]
use core::{
    ptr::{self, NonNull},
    sync::atomic::{AtomicU32, Ordering},
};
use d_kitkat_rt::abi_generated::{D_CP_DNAV_MAGIC, D_CP_NAV_TAIL_BYTES};

const NODE: usize = 1504;
const LIMIT: u32 = 999_999;
// state[] 순서. r1 struct nav_audio의 active는 DNAV 표식이 대신한다.
const PENDING_WAKE: usize = 0;
const CODEC: usize = 1;
const HZ: usize = 2;
const CHANNELS: usize = 3;
const END: usize = 4;
const REQUESTED: usize = 5;
const COPIED: usize = 6;
const PRIOR_FULL: usize = 7;
const POLICY: usize = 8;
const REBUFFERS: usize = 9;
const GRACES: usize = 10;
const SAVED_WAKES: usize = 11;
const ORIG_TARGET_MS: usize = 12;
const INIT_MS: usize = 13;
const TARGET_RESTORED: usize = 14;
const SHORT_PART: usize = 15;
const SHORT_FULL: usize = 16;
const _: () = assert!(core::mem::size_of::<Tail>() == D_CP_NAV_TAIL_BYTES as usize);

/// 0, -3, -6, -9, -12 dB 안내음 감쇠에 대응하는 Q15 고정소수점 이득(32768 = 0 dB).
pub const Q15_GAINS: [i32; 5] = [32_768, 23_198, 16_423, 11_627, 8_231];

/// 16비트 리틀엔디언 부호 있는 PCM 버퍼를 `nav_db_code`(`0..=4`)에 맞춰 제자리 감쇠한다.
/// `nav_db_code == 0`이면 바이트 단위 무변경 즉시 반환한다.
pub fn attenuate_pcm16_le(pcm: &mut [u8], nav_db_code: u8) {
    if nav_db_code == 0 {
        return;
    }
    let Some(&gain) = Q15_GAINS.get(usize::from(nav_db_code)) else {
        return;
    };
    let (samples, _) = pcm.as_chunks_mut::<2>();
    for pair in samples {
        let sample = i32::from(i16::from_le_bytes(*pair));
        let scaled = sample
            .saturating_mul(gain)
            .wrapping_shr(15)
            .clamp(i32::from(i16::MIN), i32::from(i16::MAX)) as i16;
        *pair = scaled.to_le_bytes();
    }
}

/// 한 지터 객체의 꼬리. 모든 접근은 같은 OEM 락 아래의 같은 스트림에서만 일어난다.
#[repr(C)]
pub struct Tail {
    magic: AtomicU32,
    fields: [AtomicU32; 17],
}

/// # Safety
/// The caller supplies a live OEM object with an initialized 4-byte field at offset.
unsafe fn word(base: *const u8, offset: usize) -> u32 {
    // SAFETY: the field is in the caller's live object. Do not assume natural alignment.
    unsafe { ptr::read_unaligned(base.wrapping_add(offset).cast::<u32>()) }
}

/// # Safety
/// The requested field must contain a native pointer, possibly null.
unsafe fn pointer(base: *const u8, offset: usize) -> *mut u8 {
    // SAFETY: read the pointer as a pointer, without an integer round trip.
    unsafe { ptr::read_unaligned(base.wrapping_add(offset).cast::<*mut u8>()) }
}

impl Tail {
    /// # Safety
    /// q is null or a live OEM RTPJitterBuffer. Its pool must be allocated by
    /// cpc_stub_nav_alloc using its immutable node count, with a zeroed 72-byte
    /// tail. Keep it alive for the whole borrow and access the tail atomically.
    unsafe fn slot<'a>(q: *const u8) -> Option<&'a Self> {
        if q.is_null() {
            return None;
        }
        // SAFETY: +32 and +60 are the pointer and node count of the live OEM object.
        let (pool, count) = unsafe { (pointer(q, 32), word(q, 60)) };
        let pool = NonNull::new(pool)?;
        let offset = count.checked_mul(NODE as u32)?;
        let end = offset.checked_add(D_CP_NAV_TAIL_BYTES)?;
        if end > i32::MAX as u32 || pool.as_ptr().addr().checked_add(end as usize).is_none() {
            return None;
        }
        let data = NonNull::new(pool.as_ptr().wrapping_add(offset as usize))?.cast::<Self>();
        if !data.is_aligned() {
            return None;
        }
        // SAFETY: the checked offset uses the same 32-bit arithmetic as the
        // allocation stub. The initialized tail is exclusively atomic, naturally
        // aligned and borrowed only while the caller retains the stream.
        Some(unsafe { data.as_ref() })
    }

    /// DNAV가 게시된 꼬리만 돌려준다.
    ///
    /// # Safety
    /// The allocation and lifetime requirements of slot apply until the borrow ends.
    pub unsafe fn of<'a>(q: *const u8) -> Option<&'a Self> {
        // SAFETY: the caller retains the zeroed tail for this stream.
        let t = unsafe { Self::slot(q) }?;
        (t.magic.load(Ordering::Acquire) == D_CP_DNAV_MAGIC).then_some(t)
    }

    fn get(&self, i: usize) -> u32 {
        self.fields.get(i).map_or(0, |v| v.load(Ordering::Relaxed))
    }
    fn set(&self, i: usize, v: u32) {
        if let Some(slot) = self.fields.get(i) {
            slot.store(v, Ordering::Relaxed);
        }
    }
    fn bump(&self, i: usize) {
        let v = self.get(i);
        if v < LIMIT {
            self.set(i, v.saturating_add(1));
        }
    }
    pub fn policy(&self) -> u32 {
        self.fields[POLICY].load(Ordering::Acquire)
    }
    /// 진단 요약: policy, codec, hz, channels, rebuffers, graces, saved_wakes, short_part, short_full, init_ms.
    pub fn summary(&self) -> [u32; 10] {
        [
            POLICY,
            CODEC,
            HZ,
            CHANNELS,
            REBUFFERS,
            GRACES,
            SAVED_WAKES,
            SHORT_PART,
            SHORT_FULL,
            INIT_MS,
        ]
        .map(|i| self.get(i))
    }
}

/// # Safety
/// stream은 초기화를 성공한 OEM 오디오 스트림이고 같은 스레드가 소유한다.
pub unsafe fn initialized(stream: *mut u8) {
    // SAFETY: stream is owned by this initializer. Offset +4 is the stream type.
    if stream.is_null() || unsafe { word(stream, 4) } != 101 {
        return;
    }
    let q = stream.wrapping_add(40);
    // SAFETY: init succeeded after the OEM allocated the pool and before its
    // publication. The fields below are fixed in the verified 32-bit layout.
    let (t, hz, channels, codec, sample_bytes, target) = unsafe {
        let Some(t) = Tail::slot(q) else { return };
        if pointer(q, 8) != q.wrapping_add(4)
            || pointer(q, 16) != q.wrapping_add(12)
            || pointer(q, 24) != q.wrapping_add(20)
        {
            return;
        }
        let codec = match word(q, 72) {
            0x6f70_7573 => 1, // Opus
            0x6c70_636d => 2, // LPCM
            _ => 0,
        };
        (
            t,
            word(q, 68),
            word(q, 92),
            codec,
            word(q, 124),
            word(q, 164),
        )
    };
    let mut policy = u32::from(codec != 0);
    if codec == 1 && hz == 48_000 && channels == 1 && sample_bytes == 2 {
        policy = 2;
    }
    let mut init = target;
    for i in 0..17 {
        t.set(i, 0);
    }
    t.set(CODEC, codec);
    t.set(HZ, hz);
    t.set(CHANNELS, channels);
    t.set(ORIG_TARGET_MS, target);
    t.set(TARGET_RESTORED, u32::from(policy != 2));
    if policy == 2 {
        init = init.max(180);
        // SAFETY: the initializer still owns the OEM target field.
        unsafe { ptr::write_unaligned(q.wrapping_add(164).cast::<u32>(), init) };
    }
    t.set(INIT_MS, init);
    t.fields[POLICY].store(policy, Ordering::Release);
    t.magic.store(D_CP_DNAV_MAGIC, Ordering::Release);
}

/// 두 호출 지점 모두 q의 조건 뮤텍스를 이미 쥐고 있다. OEM 복호기는 한 번에 큐 전체를
/// 비우므로 한 번 남긴 도착 표시가 연속 도착을 덮는다.
///
/// # Safety
/// [`Tail::of`]와 같고, signal은 OEM이 넘긴 원래 pthread_cond_signal 호출이다.
pub unsafe fn signal(q: *const u8, signal: impl FnOnce() -> i32) -> i32 {
    // SAFETY: the caller holds this live jitter object for the duration of the hook.
    if let Some(t) = unsafe { Tail::of(q) } {
        if t.policy() != 0 {
            t.set(PENDING_WAKE, 1);
        }
    }
    signal()
}

/// # Safety
/// [`signal`]과 같고, wait는 원래 pthread_cond_wait 호출이다.
pub unsafe fn wait(q: *const u8, wait: impl FnOnce() -> i32) -> i32 {
    // SAFETY: the stream remains alive across the OEM wait, which reacquires its lock.
    let tail = unsafe { Tail::of(q) };
    if let Some(t) = &tail {
        if t.policy() != 0 {
            // SAFETY: the non-null queue is locked and +28 is the OEM ready byte.
            if unsafe { *q.wrapping_add(28) } != 0 {
                return 0;
            }
            if t.fields[PENDING_WAKE].swap(0, Ordering::Relaxed) != 0 {
                t.bump(SAVED_WAKES);
                return 0;
            }
        }
    }
    let err = wait();
    if err == 0 {
        if let Some(t) = &tail {
            t.set(PENDING_WAKE, 0);
        }
    }
    err
}

/// # Safety
/// [`Tail::of`]와 같다.
pub unsafe fn begin(q: *mut u8, bytes: u32) {
    // SAFETY: the caller keeps q and its tail valid and locked.
    let Some(t) = (unsafe { Tail::of(q) }) else {
        return;
    };
    if t.policy() != 2 {
        return;
    }
    // SAFETY: the queue lock protects the OEM playout state and target at +164.
    if t.get(TARGET_RESTORED) == 0 && unsafe { word(q, 176) != 0 || word(q, 180) != 0 } {
        // SAFETY: write the same field read at initialization, under the queue lock.
        unsafe { ptr::write_unaligned(q.wrapping_add(164).cast::<u32>(), t.get(ORIG_TARGET_MS)) };
        t.set(TARGET_RESTORED, 1);
    }
    // SAFETY: read the OEM sample cursor under its lock.
    let cursor = unsafe { word(q, 168) };
    let requested = t.get(REQUESTED);
    let full = requested != 0
        && t.get(COPIED) == requested
        && t.get(END) == cursor
        // SAFETY: +185 is the reset byte of the same locked queue.
        && unsafe { *q.wrapping_add(185) } == 0;
    t.set(PRIOR_FULL, u32::from(full));
    t.set(COPIED, 0);
    let next = if bytes == 256 { 128 } else { 0 };
    t.set(REQUESTED, next);
    t.set(END, cursor.wrapping_add(next));
}

/// 실제 복호 결과 memcpy(자연 무음 표본 포함)만 센다.
///
/// # Safety
/// [`Tail::of`]와 같고, copy는 원래 memcpy 호출이다.
pub unsafe fn copy(q: *const u8, bytes: u32, copy: impl FnOnce() -> *mut u8) -> *mut u8 {
    // SAFETY: identical callback contract, with attenuation disabled.
    unsafe { copy_with_gain(q, bytes, 0, copy) }
}

/// 실제 복호 결과 memcpy를 수행하고, DNAV 안내음 스트림(`policy != 0`)이면 `nav_db_code` 감쇠를 적용한다.
///
/// # Safety
/// [`Tail::of`]와 같고, copy는 원래 memcpy 호출이며 비널 반환 시 `bytes` 바이트 쓰기 가능해야 한다.
pub unsafe fn copy_with_gain(
    q: *const u8,
    bytes: u32,
    nav_db_code: u8,
    copy: impl FnOnce() -> *mut u8,
) -> *mut u8 {
    // SAFETY: the caller holds this live jitter object for the duration of the hook.
    let tail = unsafe { Tail::of(q) };
    if let Some(t) = tail {
        if t.policy() == 2 && t.get(REQUESTED) != 0 && bytes & 1 == 0 {
            t.set(COPIED, t.get(COPIED).wrapping_add(bytes >> 1));
        }
    }
    let dst = copy();
    if nav_db_code != 0
        && !dst.is_null()
        && bytes >= 2
        && bytes <= i32::MAX as u32
        && tail.is_some_and(|t| t.policy() != 0)
    {
        // SAFETY: memcpy returned exclusive initialized PCM storage for the
        // requested byte count. It is distinct from the jitter metadata.
        let pcm = unsafe { core::slice::from_raw_parts_mut(dst, bytes as usize) };
        attenuate_pcm16_le(pcm, nav_db_code);
    }
    dst
}

/// 1이면 OEM 플래그 기록 뒤로 건너뛴다(유예), 0이면 순정 재버퍼링 마감.
///
/// # Safety
/// [`Tail::of`]와 같다.
pub unsafe fn short(q: *const u8, missing: u32, first_missing: u32) -> i32 {
    // SAFETY: called on a live, locked OEM queue as required by Tail::of.
    let Some(t) = (unsafe { Tail::of(q) }) else {
        return 0;
    };
    let requested = t.get(REQUESTED);
    let partial = missing > 0 && missing < requested;
    let full = requested != 0 && missing >= requested;
    if partial {
        t.bump(SHORT_PART);
    }
    if full {
        t.bump(SHORT_FULL);
    }
    let copied = t.get(COPIED);
    if t.policy() == 2
        && t.get(PRIOR_FULL) != 0
        && first_missing.wrapping_add(missing) == t.get(END)
        && ((partial
            && copied == requested.wrapping_sub(missing)
            // SAFETY: +84 holds the locked queue depth, read only for partial loss.
            && unsafe { word(q, 84) } >= requested)
            || (missing == 128 && requested == missing && copied == 0))
    {
        // SAFETY: the held queue lock pins the optional pending node at +52.
        let pending = unsafe { pointer(q, 52) };
        // SAFETY: a non-null pending node contains an initialized timestamp at +12.
        if !pending.is_null() && unsafe { word(pending, 12) } == first_missing {
            t.set(PRIOR_FULL, 0);
            t.bump(GRACES);
            return 1;
        }
    }
    t.bump(REBUFFERS);
    0
}

/// # Safety
/// [`Tail::of`]와 같다.
pub unsafe fn reset(q: *const u8) {
    // SAFETY: the caller holds this live jitter object for the duration of the hook.
    if let Some(t) = unsafe { Tail::of(q) } {
        t.set(REQUESTED, 0);
        t.set(PRIOR_FULL, 0);
        t.set(COPIED, 0);
    }
}

#[cfg(test)]
#[allow(
    clippy::indexing_slicing,
    clippy::unwrap_used,
    clippy::arithmetic_side_effects
)]
mod tests {
    use super::*;
    use std::vec;

    struct Fixture {
        stream: vec::Vec<u8>,
        pool: vec::Vec<u32>,
    }
    impl Fixture {
        fn new(count: u32) -> Self {
            let mut f = Self {
                stream: vec![0; 40 + 256],
                pool: vec![0; (count as usize * NODE + D_CP_NAV_TAIL_BYTES as usize) / 4],
            };
            let put = |s: &mut vec::Vec<u8>, off: usize, v: u32| {
                s[off..off + 4].copy_from_slice(&v.to_le_bytes());
            };
            put(&mut f.stream, 4, 101);
            put(&mut f.stream, 40 + 60, count);
            put(&mut f.stream, 40 + 68, 48_000);
            put(&mut f.stream, 40 + 72, 0x6f70_7573);
            put(&mut f.stream, 40 + 92, 1);
            put(&mut f.stream, 40 + 124, 2);
            put(&mut f.stream, 40 + 164, 100);
            // Use pointers rather than serializing addresses as integers. The
            // fixture must preserve the allocation provenance of the OEM pool.
            let q = f.q();
            let pool = f.pool.as_mut_ptr().cast::<u8>();
            // SAFETY: the backing vector has 256 bytes from q. Slots are
            // disjoint even on a host with eight-byte pointers.
            unsafe {
                for (field, at) in [(8, 4), (16, 12), (24, 20)] {
                    ptr::write_unaligned(q.add(field).cast::<*mut u8>(), q.add(at));
                }
                ptr::write_unaligned(q.add(32).cast::<*mut u8>(), pool);
            }
            f
        }
        fn q(&mut self) -> *mut u8 {
            self.stream.as_mut_ptr().wrapping_add(40)
        }
        #[cfg(target_pointer_width = "32")]
        fn read(&mut self, off: usize) -> u32 {
            unsafe { word(self.q(), off) }
        }
    }

    #[test]
    #[cfg(target_pointer_width = "32")]
    fn opus_mono_raises_initial_target_and_grants_one_grace() {
        let mut f = Fixture::new(4);
        unsafe { initialized(f.stream.as_mut_ptr()) };
        assert_eq!(f.read(164), 180);
        let q = f.q();
        let t = unsafe { Tail::of(q) }.unwrap();
        assert_eq!(t.policy(), 2);
        unsafe {
            begin(q, 256);
            copy(q, 256, || ptr::null_mut());
            // OEM 소비자가 128표본을 재생하고 다음 블록에서 다시 begin을 호출한다.
            ptr::write_unaligned(q.add(168).cast::<u32>(), 128);
            begin(q, 256);
        }
        assert_eq!(t.get(PRIOR_FULL), 1);
        let pending = f.pool.as_mut_ptr().cast::<u8>();
        unsafe {
            ptr::write_unaligned(q.add(52).cast::<*mut u8>(), pending);
            ptr::write_unaligned(pending.add(12).cast::<u32>(), 128);
            assert_eq!(short(q, 128, 128), 1);
            assert_eq!(short(q, 128, 128), 0);
        }
    }

    #[test]
    fn reject_bad_tail_alignment_and_size_before_atomic_access() {
        let mut f = Fixture::new(2);
        let q = f.q();
        let pool = f.pool.as_mut_ptr().cast::<u8>();
        // SAFETY: the fixture has space for all pointer fields and the complete
        // allocation. Both malformed descriptors must fail before dereferencing.
        unsafe {
            assert!(Tail::slot(ptr::null()).is_none());
            ptr::write_unaligned(q.add(32).cast::<*mut u8>(), pool.add(1));
            assert!(Tail::slot(q).is_none());
            ptr::write_unaligned(q.add(32).cast::<*mut u8>(), pool);
            ptr::write_unaligned(q.add(60).cast::<u32>(), u32::MAX);
            assert!(Tail::slot(q).is_none());
            ptr::write_unaligned(q.add(60).cast::<u32>(), 2);
            assert!(Tail::slot(q).is_some());
            assert!(Tail::of(q).is_none());
        }
    }

    #[test]
    fn missing_tail_or_magic_is_a_no_op() {
        let mut f = Fixture::new(2);
        // A missing allocation must leave the stock calls intact.
        f.stream[40 + 32..40 + 40].fill(0);
        let q = f.q();
        assert!(unsafe { Tail::of(q) }.is_none());
        assert_eq!(unsafe { short(q, 128, 0) }, 0);
        assert_eq!(unsafe { signal(q, || 7) }, 7);
        assert_eq!(unsafe { wait(q, || 3) }, 3);
    }

    #[test]
    fn q15_pcm16_attenuation_steps_passthrough_and_non_dnav_isolation() {
        // 0 dB is a bit-exact passthrough, including odd-length buffers.
        let original: [u8; 7] = [0x10, 0x27, 0xf0, 0xd8, 0x00, 0x80, 0xa5];
        let mut buf = original;
        attenuate_pcm16_le(&mut buf, 0);
        assert_eq!(buf, original);
        // Out-of-range code (>= 5) is also a safe no-op.
        attenuate_pcm16_le(&mut buf, 5);
        assert_eq!(buf, original);

        let inputs: [i16; 5] = [0, 10_000, -10_000, i16::MAX, i16::MIN];
        for (code, &gain) in Q15_GAINS.iter().enumerate().skip(1) {
            let mut raw = vec::Vec::with_capacity(inputs.len() * 2 + 1);
            for s in inputs {
                raw.extend_from_slice(&s.to_le_bytes());
            }
            raw.push(0x5a);
            attenuate_pcm16_le(&mut raw, code as u8);
            assert_eq!(raw.last().copied(), Some(0x5a));
            for (idx, &s) in inputs.iter().enumerate() {
                let got = i16::from_le_bytes([raw[idx * 2], raw[idx * 2 + 1]]);
                let want = (i32::from(s) * gain)
                    .wrapping_shr(15)
                    .clamp(i32::from(i16::MIN), i32::from(i16::MAX))
                    as i16;
                assert_eq!(got, want, "code={code} sample={s}");
            }
        }

        // Non-DNAV stream (no D_CP_DNAV_MAGIC tail) must never be attenuated by copy_with_gain.
        let mut f = Fixture::new(2);
        f.stream[40 + 32..40 + 40].fill(0);
        let mut media_pcm = 10_000i16.to_le_bytes();
        let q = f.q();
        let ptr_out = unsafe { copy_with_gain(q, 2, 2, || media_pcm.as_mut_ptr()) };
        assert_eq!(ptr_out, media_pcm.as_mut_ptr());
        assert_eq!(i16::from_le_bytes(media_pcm), 10_000);
    }
}
