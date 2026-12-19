// SPDX-License-Identifier: GPL-3.0-or-later
use core::{
    cell::UnsafeCell,
    hint,
    mem::MaybeUninit,
    sync::atomic::{fence, AtomicBool, AtomicU32, AtomicUsize, Ordering},
};

/// SeqLock 스냅숏 저장 형식.
///
/// # Safety
/// `Storage`는 원자 슬롯만으로 구성되어야 하고 `store`/`load`는 그 슬롯을
/// `Ordering::Relaxed` 원자 연산으로만 접근해야 한다. 순서 보장은 SeqLock의 시퀀스와
/// 펜스가 전담하며, 일반 메모리 접근이나 부수 효과가 있으면 데이터 경쟁 또는 찢어진 값이 된다.
pub unsafe trait SeqValue: Sized {
    type Storage: Sync;
    fn init(self) -> Self::Storage;
    fn store(self, storage: &Self::Storage);
    fn load(storage: &Self::Storage) -> Self;
}
// SAFETY: both directions access only the fixed array of relaxed atomic words.
unsafe impl<const N: usize> SeqValue for [u32; N] {
    type Storage = [AtomicU32; N];
    fn init(self) -> Self::Storage {
        self.map(AtomicU32::new)
    }
    fn store(self, storage: &Self::Storage) {
        for (slot, value) in storage.iter().zip(self) {
            slot.store(value, Ordering::Relaxed);
        }
    }
    fn load(storage: &Self::Storage) -> Self {
        storage.each_ref().map(|slot| slot.load(Ordering::Relaxed))
    }
}

/// 비차단 단일 게시 스냅숏. ARMv7 SMP에서는 시퀀스 Acquire/Release와 명시 펜스가
/// 각각 `dmb ish`로 내려가 Relaxed 데이터 슬롯의 앞뒤 순서를 고정한다.
pub struct SeqLock<T: SeqValue> {
    seq: AtomicU32,
    value: T::Storage,
}
impl<T: SeqValue> SeqLock<T> {
    pub fn new(value: T) -> Self {
        Self {
            seq: AtomicU32::new(0),
            value: value.init(),
        }
    }
    /// 다른 게시자가 진행 중이거나 시대 번호가 고갈되면 기다리지 않고 false를 반환한다.
    pub fn try_publish(&self, value: T) -> bool {
        let n = self.seq.load(Ordering::Relaxed);
        // 시대 번호의 재사용을 막아 대기했던 독자가 두 게시를 혼동하지 않게 한다.
        if n & 1 != 0 || n.checked_add(2).is_none() {
            return false;
        }
        if self
            .seq
            .compare_exchange(n, n.wrapping_add(1), Ordering::Acquire, Ordering::Relaxed)
            .is_err()
        {
            return false;
        }
        // 홀수 시퀀스가 뒤따르는 Relaxed 데이터 기록보다 먼저 보이게 한다.
        fence(Ordering::Release);
        value.store(&self.value);
        self.seq.store(n.wrapping_add(2), Ordering::Release);
        true
    }
    /// 게시 중이거나 읽는 도중 게시가 끼어들면 None.
    pub fn try_read(&self) -> Option<T> {
        let before = self.seq.load(Ordering::Acquire);
        if before & 1 != 0 {
            return None;
        }
        let value = T::load(&self.value);
        // 데이터 읽기가 두 번째 시퀀스 읽기보다 뒤로 밀리지 않게 한다.
        fence(Ordering::Acquire);
        (before == self.seq.load(Ordering::Relaxed)).then_some(value)
    }
    /// 최초 1회와 재시도 `max_retries`회 안에 일관된 스냅숏을 얻지 못하면 None.
    pub fn read_bounded(&self, max_retries: usize) -> Option<T> {
        for attempt in 0..=max_retries {
            if let Some(value) = self.try_read() {
                return Some(value);
            }
            if attempt != max_retries {
                hint::spin_loop();
            }
        }
        None
    }
}

const PRODUCER: u32 = 1;
const CONSUMER: u32 = 2;

pub struct SpscRing<T, const N: usize> {
    slots: [UnsafeCell<MaybeUninit<T>>; N],
    tail: AtomicUsize,
    head: AtomicUsize,
    // 공유 참조로 나눠 준 끝점은 프로세스 수명 동안 다시 발급하지 않는다.
    claims: AtomicU32,
}
/// split의 가변 대여 또는 원자적 일회성 청구로 생산자와 소비자는 각 하나만 존재한다.
pub struct Producer<'a, T, const N: usize>(&'a SpscRing<T, N>);
pub struct Consumer<'a, T, const N: usize>(&'a SpscRing<T, N>);
// SAFETY: split uses an exclusive borrow, shared claims are issued only
// once. A release of either cursor transfers one slot to the other endpoint.
unsafe impl<T: Send, const N: usize> Sync for SpscRing<T, N> {}

impl<T, const N: usize> SpscRing<T, N> {
    pub const fn new() -> Self {
        Self {
            slots: [const { UnsafeCell::new(MaybeUninit::uninit()) }; N],
            tail: AtomicUsize::new(0),
            head: AtomicUsize::new(0),
            claims: AtomicU32::new(0),
        }
    }
    pub fn split(&mut self) -> (Producer<'_, T, N>, Consumer<'_, T, N>) {
        (Producer(self), Consumer(self))
    }
    /// 불변 공유(`'static` 컨텍스트 등)에서 두 끝점을 원자적으로 한 번만 분리한다.
    /// 어느 한쪽이라도 이미 청구되었으면 None이며 이후에도 다시 발급하지 않는다.
    pub fn try_split(&self) -> Option<(Producer<'_, T, N>, Consumer<'_, T, N>)> {
        self.claims
            .compare_exchange(0, PRODUCER | CONSUMER, Ordering::AcqRel, Ordering::Relaxed)
            .ok()?;
        Some((Producer(self), Consumer(self)))
    }
    /// 생산자 끝점만 원자적으로 한 번 청구한다.
    pub fn try_producer(&self) -> Option<Producer<'_, T, N>> {
        let prior = self.claims.fetch_or(PRODUCER, Ordering::AcqRel);
        (prior & PRODUCER == 0).then_some(Producer(self))
    }
    /// 소비자 끝점만 원자적으로 한 번 청구한다.
    pub fn try_consumer(&self) -> Option<Consumer<'_, T, N>> {
        let prior = self.claims.fetch_or(CONSUMER, Ordering::AcqRel);
        (prior & CONSUMER == 0).then_some(Consumer(self))
    }
    // 0..2N 커서는 같은 슬롯이 비었는지 가득 찼는지 한 비트로 구분한다.
    fn index(cursor: usize) -> usize {
        if cursor < N {
            cursor
        } else {
            cursor.wrapping_sub(N)
        }
    }
    fn advance(cursor: usize) -> usize {
        let next = cursor.wrapping_add(1);
        if next == N.wrapping_mul(2) {
            0
        } else {
            next
        }
    }
    fn take(&self) -> Option<T> {
        let head = self.head.load(Ordering::Relaxed);
        if head == self.tail.load(Ordering::Acquire) {
            return None;
        }
        let slot = self.slots.get(Self::index(head))?;
        // SAFETY: tail Acquire observed the completed write. Only the sole
        // consumer (or Drop with exclusive access) can move this value out.
        let value = unsafe { (*slot.get()).assume_init_read() };
        self.head.store(Self::advance(head), Ordering::Release);
        Some(value)
    }
}
impl<T, const N: usize> Producer<'_, T, N> {
    pub fn try_push(&mut self, value: T) -> Result<(), T> {
        let ring = self.0;
        let tail = ring.tail.load(Ordering::Relaxed);
        let head = ring.head.load(Ordering::Acquire);
        let index = SpscRing::<T, N>::index(tail);
        if N.checked_mul(2).is_none() || (tail != head && index == SpscRing::<T, N>::index(head)) {
            return Err(value);
        }
        let Some(slot) = ring.slots.get(index) else {
            return Err(value);
        };
        // SAFETY: the sole producer observed free space after head Acquire.
        // The consumer cannot read this slot until the tail Release below.
        unsafe {
            (*slot.get()).write(value);
        }
        ring.tail
            .store(SpscRing::<T, N>::advance(tail), Ordering::Release);
        Ok(())
    }
}
impl<T, const N: usize> Consumer<'_, T, N> {
    pub fn pop(&mut self) -> Option<T> {
        self.0.take()
    }
}
impl<T, const N: usize> Default for SpscRing<T, N> {
    fn default() -> Self {
        Self::new()
    }
}
impl<T, const N: usize> Drop for SpscRing<T, N> {
    fn drop(&mut self) {
        while self.take().is_some() {}
    }
}

/// 고정 C채널 SPSC 묶음. 불변 공유 컨텍스트 위에서 OEM 스레드마다(예: Rtsp/Screen/
/// Audio/KeepAlive) 채널 하나를 원자적으로 청구해 기록하고, 단일 소비자가 모두 비운다.
///
/// 채널 끝점은 일회성 청구가 아니라 채널별 원자 가드로 빌려 준다. 같은 채널에 두 스레드가
/// 동시에 기록하려 하거나 OEM 스레드가 재생성되면 UB나 영구 잠금 대신 해당 기록만
/// 거절(`Err(value)`)된다.
pub struct MultiChannelRing<T, const N: usize, const C: usize> {
    rings: [SpscRing<T, N>; C],
    writers: [AtomicBool; C],
    reader: AtomicBool,
    drops: AtomicU32,
}
/// 진단 링 기본 구성: 4채널(Rtsp/Screen/Audio/KeepAlive).
pub type DiagRing<T, const N: usize> = MultiChannelRing<T, N, 4>;

impl<T, const N: usize, const C: usize> MultiChannelRing<T, N, C> {
    pub const fn new() -> Self {
        Self {
            rings: [const { SpscRing::new() }; C],
            writers: [const { AtomicBool::new(false) }; C],
            reader: AtomicBool::new(false),
            drops: AtomicU32::new(0),
        }
    }
    pub const fn channels(&self) -> usize {
        C
    }
    /// 채널 범위를 벗어나거나, 다른 기록자가 같은 채널을 쓰는 중이거나, 채널이 가득 차면
    /// 값을 돌려주고 누락 계수를 올린다.
    pub fn try_push(&self, channel: usize, value: T) -> Result<(), T> {
        let result = self.push_inner(channel, value);
        if result.is_err() {
            self.drops.fetch_add(1, Ordering::Relaxed);
        }
        result
    }
    fn push_inner(&self, channel: usize, value: T) -> Result<(), T> {
        let (Some(ring), Some(guard)) = (self.rings.get(channel), self.writers.get(channel)) else {
            return Err(value);
        };
        if guard
            .compare_exchange(false, true, Ordering::Acquire, Ordering::Relaxed)
            .is_err()
        {
            return Err(value);
        }
        // 가드를 쥔 동안에만 이 채널의 유일한 생산자다.
        let result = Producer(ring).try_push(value);
        guard.store(false, Ordering::Release);
        result
    }
    /// 거절된 기록 수(32비트 순환).
    pub fn drops(&self) -> u32 {
        self.drops.load(Ordering::Relaxed)
    }
    /// 단일 소비자 가드. 다른 소비자가 쥐고 있으면 None.
    pub fn try_reader(&self) -> Option<MultiReader<'_, T, N, C>> {
        self.reader
            .compare_exchange(false, true, Ordering::Acquire, Ordering::Relaxed)
            .ok()?;
        Some(MultiReader {
            owner: self,
            next: 0,
        })
    }
}
impl<T, const N: usize, const C: usize> Default for MultiChannelRing<T, N, C> {
    fn default() -> Self {
        Self::new()
    }
}

/// 소비자 가드. 해제하면 다른 스레드가 다시 소비자가 될 수 있다.
pub struct MultiReader<'a, T, const N: usize, const C: usize> {
    owner: &'a MultiChannelRing<T, N, C>,
    next: usize,
}
impl<T, const N: usize, const C: usize> MultiReader<'_, T, N, C> {
    /// 지정 채널에서 하나 꺼낸다.
    pub fn pop_channel(&mut self, channel: usize) -> Option<T> {
        self.owner.rings.get(channel)?.take()
    }
    /// 채널을 돌아가며 공정하게 하나 꺼낸다. 반환값은 (채널, 값).
    pub fn pop(&mut self) -> Option<(usize, T)> {
        for _ in 0..C {
            let channel = self.next;
            self.next = if channel.wrapping_add(1) >= C {
                0
            } else {
                channel.wrapping_add(1)
            };
            if let Some(value) = self.pop_channel(channel) {
                return Some((channel, value));
            }
        }
        None
    }
}
impl<T, const N: usize, const C: usize> Drop for MultiReader<'_, T, N, C> {
    fn drop(&mut self) {
        self.owner.reader.store(false, Ordering::Release);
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
    use super::{SeqLock, SeqValue, SpscRing};
    use core::sync::atomic::{AtomicBool, AtomicU32, Ordering};

    #[test]
    fn odd_sequence_blocks_bounded_read_and_publish() {
        let s = SeqLock::new([7u32, 7]);
        assert_eq!(s.read_bounded(0), Some([7, 7]));
        s.seq.store(3, Ordering::Relaxed);
        assert_eq!(s.try_read(), None);
        assert_eq!(s.read_bounded(5), None);
        assert!(!s.try_publish([1, 1]));
        s.seq.store(u32::MAX - 1, Ordering::Relaxed);
        assert!(!s.try_publish([1, 1]), "시대 번호 고갈");
        assert_eq!(s.try_read(), Some([7, 7]));
    }

    /// 첫 load()가 같은 잠금에 게시 한 번을 끼워 넣는 시험 전용 값.
    #[derive(Debug, PartialEq)]
    struct Racing(u32);
    static LOCK: std::sync::OnceLock<SeqLock<Racing>> = std::sync::OnceLock::new();
    static ARMED: AtomicBool = AtomicBool::new(false);
    // Relaxed 원자 슬롯 하나만 쓴다. 끼어드는 게시는 시퀀스 판정 시험용이다.
    unsafe impl SeqValue for Racing {
        type Storage = AtomicU32;
        fn init(self) -> AtomicU32 {
            AtomicU32::new(self.0)
        }
        fn store(self, storage: &AtomicU32) {
            storage.store(self.0, Ordering::Relaxed);
        }
        fn load(storage: &AtomicU32) -> Self {
            let value = storage.load(Ordering::Relaxed);
            if ARMED.swap(false, Ordering::Relaxed) {
                assert!(LOCK.get().unwrap().try_publish(Racing(value + 1)));
            }
            Racing(value)
        }
    }

    #[test]
    fn bounded_read_retries_after_interleaved_publish() {
        let s = LOCK.get_or_init(|| SeqLock::new(Racing(10)));
        ARMED.store(true, Ordering::Relaxed);
        assert_eq!(s.try_read(), None, "읽는 도중 게시가 끼면 거부");
        ARMED.store(true, Ordering::Relaxed);
        assert_eq!(s.read_bounded(0), None, "재시도 0회");
        ARMED.store(true, Ordering::Relaxed);
        assert_eq!(
            s.read_bounded(1),
            Some(Racing(13)),
            "재시도 1회로 새 스냅숏"
        );
        assert_eq!(s.read_bounded(0), Some(Racing(13)));
    }

    #[test]
    fn shared_split_is_one_shot() {
        let ring = SpscRing::<u8, 2>::new();
        assert!(ring.try_producer().is_some());
        assert!(ring.try_producer().is_none());
        assert!(ring.try_split().is_none());
        assert!(ring.try_consumer().is_some());
        assert!(ring.try_consumer().is_none());
    }
}
