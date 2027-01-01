// SPDX-License-Identifier: GPL-3.0-or-later
use core::{
    mem::{align_of, size_of, MaybeUninit},
    ops::{Deref, DerefMut},
    ptr::{self, NonNull},
    slice,
};

/// Fixed storage for large process-local records. The explicit zero tag
/// lets the ARM linker put empty slots in .bss even when Option<T> uses
/// a nonzero sentinel. The caller's lock guards initialization and use.
#[repr(u8)]
pub enum StaticSlot<T> {
    Empty,
    Ready(T),
}

impl<T> StaticSlot<T> {
    pub fn as_ref(&self) -> Option<&T> {
        match self {
            Self::Ready(record) => Some(record),
            Self::Empty => None,
        }
    }

    pub fn as_mut(&mut self) -> Option<&mut T> {
        match self {
            Self::Ready(record) => Some(record),
            Self::Empty => None,
        }
    }

    /// Keep construction of a large inline record off the hot caller's stack.
    #[cold]
    #[inline(never)]
    pub fn initialize(&mut self, build: impl FnOnce() -> T) {
        *self = Self::Ready(build());
    }
}

impl<T> From<Option<T>> for StaticSlot<T> {
    fn from(value: Option<T>) -> Self {
        match value {
            Some(record) => Self::Ready(record),
            None => Self::Empty,
        }
    }
}

#[derive(Debug, Clone, Copy, Eq, PartialEq)]
pub struct AllocErr;

#[cfg(not(windows))]
extern "C" {
    #[cfg(target_os = "android")]
    fn memalign(align: usize, size: usize) -> *mut u8;
    #[cfg(not(target_os = "android"))]
    fn posix_memalign(ptr: *mut *mut u8, align: usize, size: usize) -> i32;
    fn free(ptr: *mut u8);
}
#[cfg(windows)]
extern "C" {
    fn _aligned_malloc(size: usize, align: usize) -> *mut u8;
    fn _aligned_free(ptr: *mut u8);
}

fn allocate<T>(count: usize) -> Result<NonNull<T>, AllocErr> {
    let bytes = count.checked_mul(size_of::<T>()).ok_or(AllocErr)?;
    if bytes > isize::MAX as usize {
        return Err(AllocErr);
    }
    if bytes == 0 {
        return Ok(NonNull::dangling());
    }
    let align = align_of::<T>().max(8);
    // align_of::<T>() and 8 are powers of two. The size is nonzero and
    // bounded by isize::MAX. Every successful allocation uses its matching free.
    #[cfg(target_os = "android")]
    // SAFETY: KitKat's memalign accepts the checked alignment and size above.
    let p = unsafe { memalign(align, bytes) };
    #[cfg(not(any(windows, target_os = "android")))]
    let p = {
        let mut p = ptr::null_mut::<u8>();
        // SAFETY: the output pointer is live, and the requested alignment is a
        // power-of-two multiple of sizeof(void*) on our 32- and 64-bit hosts.
        if unsafe { posix_memalign(&mut p, align.max(size_of::<*mut u8>()), bytes) } != 0 {
            return Err(AllocErr);
        }
        p
    };
    #[cfg(windows)]
    // SAFETY: the Windows CRT accepts the same arguments in reversed order.
    let p = unsafe { _aligned_malloc(bytes, align) };
    NonNull::new(p.cast()).ok_or(AllocErr)
}

/// # Safety
/// p must be an allocation of count elements from allocate, with no live references
/// or later users of the allocation. Zero-sized allocations have no external storage.
unsafe fn deallocate<T>(p: NonNull<T>, count: usize) {
    if size_of::<T>() != 0 && count != 0 {
        #[cfg(test)]
        tests::record_free(p.as_ptr() as usize);
        #[cfg(not(windows))]
        // SAFETY: both memalign and posix_memalign return storage owned by free.
        unsafe {
            free(p.as_ptr().cast())
        };
        #[cfg(windows)]
        // SAFETY: allocate uses _aligned_malloc on Windows.
        unsafe {
            _aligned_free(p.as_ptr().cast())
        };
    }
}

/// 원소 Drop이 언와인드해도 버퍼 해제를 보장하는 스코프 가드.
struct FreeOnDrop<T> {
    ptr: NonNull<T>,
    count: usize,
}
impl<T> Drop for FreeOnDrop<T> {
    fn drop(&mut self) {
        // SAFETY: the guard has sole responsibility for releasing this allocation after element drop.
        unsafe { deallocate(self.ptr, self.count) }
    }
}

pub struct FallibleBox<T>(NonNull<T>);

impl<T> FallibleBox<T> {
    pub fn try_new(value: T) -> Result<Self, AllocErr> {
        let p = allocate(1)?;
        // SAFETY: p is aligned uninitialized storage for exactly one T, including ZSTs.
        unsafe { ptr::write(p.as_ptr(), value) };
        Ok(Self(p))
    }
}
impl<T> Deref for FallibleBox<T> {
    type Target = T;
    fn deref(&self) -> &T {
        // SAFETY: the initialized T lives as long as this shared borrow.
        unsafe { self.0.as_ref() }
    }
}
impl<T> DerefMut for FallibleBox<T> {
    fn deref_mut(&mut self) -> &mut T {
        // SAFETY: the unique owner is mutably borrowed for the entire access.
        unsafe { self.0.as_mut() }
    }
}
impl<T> Drop for FallibleBox<T> {
    fn drop(&mut self) {
        let _free = FreeOnDrop {
            ptr: self.0,
            count: 1,
        };
        // SAFETY: the contained value was initialized once and drop has exclusive access.
        unsafe { ptr::drop_in_place(self.0.as_ptr()) }
    }
}
// SAFETY: moving the unique allocation owner transfers its T, subject to T: Send.
unsafe impl<T: Send> Send for FallibleBox<T> {}
// SAFETY: shared access exposes only &T, and no shared method frees the allocation.
unsafe impl<T: Sync> Sync for FallibleBox<T> {}

pub struct FallibleVec<T> {
    ptr: NonNull<T>,
    len: usize,
    cap: usize,
}

impl FallibleVec<u8> {
    /// A fully initialized byte buffer. Allocation failure never exposes a partial span.
    pub fn try_zeroed(size: usize) -> Result<Self, AllocErr> {
        let mut out = Self::try_with_capacity(size)?;
        if size != 0 {
            // SAFETY: the checked, exclusive allocation covers exactly size bytes;
            // every bit pattern is valid for u8. Publish the length only after writing.
            unsafe { out.ptr.as_ptr().write_bytes(0, size) }
            out.len = size;
        }
        Ok(out)
    }
}

impl<T: Copy> FallibleVec<T> {
    /// Copy one bounded Java region straight into its final native allocation.
    /// The VM never lends us its heap. On a pending exception the allocation
    /// still has length zero, so no partially initialized value can escape.
    pub fn try_from_region(
        array: &crate::jni::PrimitiveArray<'_, T>,
        start: i32,
        count: i32,
        limit: usize,
    ) -> Result<Self, crate::jni::JniError> {
        use crate::jni::JniError;
        let n = usize::try_from(count).map_err(|_| JniError)?;
        if start < 0 || n > limit || start.checked_add(count).ok_or(JniError)? > array.length() {
            return Err(JniError);
        }
        let mut result = Self::try_with_capacity(n).map_err(|_| JniError)?;
        // SAFETY: try_with_capacity allocated n aligned slots checked against
        // isize::MAX (or a non-null aligned dangling pointer for zero). This
        // is their only borrow. A successful read initializes every slot.
        let dst = unsafe {
            slice::from_raw_parts_mut(result.ptr.as_ptr().cast::<MaybeUninit<T>>(), n)
        };
        array.read(start, dst)?;
        result.len = n;
        Ok(result)
    }
}

impl<T> FallibleVec<T> {
    pub fn try_new() -> Result<Self, AllocErr> {
        Self::try_with_capacity(0)
    }
    pub fn try_with_capacity(cap: usize) -> Result<Self, AllocErr> {
        Ok(Self {
            ptr: allocate(cap)?,
            len: 0,
            cap,
        })
    }
    pub fn len(&self) -> usize {
        self.len
    }
    pub fn is_empty(&self) -> bool {
        self.len == 0
    }
    pub fn capacity(&self) -> usize {
        self.cap
    }
    pub fn as_slice(&self) -> &[T] {
        // SAFETY: only the initialized prefix is exposed. Its size fits in isize.
        unsafe { slice::from_raw_parts(self.ptr.as_ptr(), self.len) }
    }
    pub fn as_mut_slice(&mut self) -> &mut [T] {
        // SAFETY: the initialized prefix is exclusively borrowed until this slice expires.
        unsafe { slice::from_raw_parts_mut(self.ptr.as_ptr(), self.len) }
    }

    pub fn try_set_capacity(&mut self, cap: usize) -> Result<(), AllocErr> {
        // 할당 실패 전에는 소유권이나 길이, 포인터를 갱신하지 않는다.
        if cap < self.len {
            return Err(AllocErr);
        }
        if cap == self.cap {
            return Ok(());
        }
        let next = allocate::<T>(cap)?;
        // SAFETY: len <= cap, and a nonempty new allocation is distinct. Ownership of
        // the initialized prefix moves to next. The old storage is then freed without drop.
        unsafe {
            if self.len != 0 && size_of::<T>() != 0 {
                ptr::copy_nonoverlapping(self.ptr.as_ptr(), next.as_ptr(), self.len);
            }
            deallocate(self.ptr, self.cap);
        }
        self.ptr = next;
        self.cap = cap;
        Ok(())
    }
    pub fn try_reserve(&mut self, additional: usize) -> Result<(), AllocErr> {
        let need = self.len.checked_add(additional).ok_or(AllocErr)?;
        if need <= self.cap {
            return Ok(());
        }
        let limit = if size_of::<T>() == 0 {
            usize::MAX
        } else {
            (isize::MAX as usize)
                .checked_div(size_of::<T>())
                .ok_or(AllocErr)?
        };
        let cap = self.cap.saturating_mul(2).max(1).min(limit).max(need);
        self.try_set_capacity(cap)
    }
    pub fn try_push(&mut self, value: T) -> Result<(), AllocErr> {
        self.try_reserve(1)?;
        // SAFETY: reserve checked len + 1, and this slot is not initialized yet.
        unsafe { self.ptr.as_ptr().add(self.len).write(value) };
        self.len = self.len.wrapping_add(1);
        Ok(())
    }
    pub fn try_extend_from_slice(&mut self, values: &[T]) -> Result<(), AllocErr>
    where
        T: Copy,
    {
        self.try_reserve(values.len())?;
        // SAFETY: &mut self excludes aliases, reserve covered the entire tail and T is Copy.
        unsafe {
            ptr::copy_nonoverlapping(
                values.as_ptr(),
                self.ptr.as_ptr().add(self.len),
                values.len(),
            )
        };
        self.len = self.len.wrapping_add(values.len());
        Ok(())
    }
    pub fn pop(&mut self) -> Option<T> {
        self.len = self.len.checked_sub(1)?;
        // SAFETY: the last initialized element leaves the prefix before being moved out.
        Some(unsafe { self.ptr.as_ptr().add(self.len).read() })
    }
    pub fn try_shrink_to_fit(&mut self) -> Result<(), AllocErr> {
        self.try_set_capacity(self.len)
    }
}
impl<T> Deref for FallibleVec<T> {
    type Target = [T];
    fn deref(&self) -> &[T] {
        self.as_slice()
    }
}
impl<T> DerefMut for FallibleVec<T> {
    fn deref_mut(&mut self) -> &mut [T] {
        self.as_mut_slice()
    }
}
impl<T> Drop for FallibleVec<T> {
    fn drop(&mut self) {
        // 슬라이스 drop_in_place는 한 원소가 패닉해도 나머지 원소를 계속 해제한다.
        let _free = FreeOnDrop {
            ptr: self.ptr,
            count: self.cap,
        };
        // SAFETY: exactly len initialized values are dropped before _free releases the storage.
        unsafe { ptr::drop_in_place(self.as_mut_slice()) }
    }
}
// SAFETY: ownership of every initialized T and the whole allocation move together.
unsafe impl<T: Send> Send for FallibleVec<T> {}
// SAFETY: shared borrows only expose the initialized prefix as &[T].
unsafe impl<T: Sync> Sync for FallibleVec<T> {}

pub struct FixedVec<T, const N: usize> {
    slots: [MaybeUninit<T>; N],
    len: usize,
}
impl<T, const N: usize> FixedVec<T, N> {
    pub const fn new() -> Self {
        Self {
            slots: [const { MaybeUninit::uninit() }; N],
            len: 0,
        }
    }
    pub const fn try_new() -> Result<Self, AllocErr> {
        Ok(Self::new())
    }
    pub fn try_with_capacity(cap: usize) -> Result<Self, AllocErr> {
        if cap > N {
            Err(AllocErr)
        } else {
            Self::try_new()
        }
    }
    pub fn len(&self) -> usize {
        self.len
    }
    pub fn is_empty(&self) -> bool {
        self.len == 0
    }
    pub fn capacity(&self) -> usize {
        N
    }
    pub fn as_slice(&self) -> &[T] {
        // SAFETY: len <= N and each slot below len contains a live T.
        unsafe { slice::from_raw_parts(self.slots.as_ptr().cast(), self.len) }
    }
    pub fn as_mut_slice(&mut self) -> &mut [T] {
        // SAFETY: only the initialized prefix is exposed through an exclusive borrow.
        unsafe { slice::from_raw_parts_mut(self.slots.as_mut_ptr().cast(), self.len) }
    }
    pub fn try_push(&mut self, value: T) -> Result<(), AllocErr> {
        self.slots.get_mut(self.len).ok_or(AllocErr)?.write(value);
        self.len = self.len.wrapping_add(1);
        Ok(())
    }
    pub fn try_extend_from_slice(&mut self, values: &[T]) -> Result<(), AllocErr>
    where
        T: Copy,
    {
        let end = self.len.checked_add(values.len()).ok_or(AllocErr)?;
        let tail = self.slots.get_mut(self.len..end).ok_or(AllocErr)?;
        for (slot, value) in tail.iter_mut().zip(values) {
            slot.write(*value);
        }
        self.len = end;
        Ok(())
    }
    pub fn pop(&mut self) -> Option<T> {
        self.len = self.len.checked_sub(1)?;
        let slot = self.slots.get(self.len)?;
        // SAFETY: this slot was initialized and is no longer included in Drop.
        Some(unsafe { slot.assume_init_read() })
    }
    pub fn clear(&mut self) {
        let live = self.as_mut_slice() as *mut [T];
        self.len = 0;
        // SAFETY: live spans only initialized elements. Clearing len before drop
        // prevents a second drop if an element destructor unwinds.
        unsafe { ptr::drop_in_place(live) }
    }
}
impl<T, const N: usize> Default for FixedVec<T, N> {
    fn default() -> Self {
        Self::new()
    }
}
impl<T, const N: usize> Deref for FixedVec<T, N> {
    type Target = [T];
    fn deref(&self) -> &[T] {
        self.as_slice()
    }
}
impl<T, const N: usize> Drop for FixedVec<T, N> {
    fn drop(&mut self) {
        self.clear();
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
    #[test]
    fn static_slot_distinguishes_vacant_and_replaced_inline_values() {
        use super::StaticSlot;
        let mut slot: StaticSlot<[bool; 64]> = None.into();
        assert!(slot.as_ref().is_none() && slot.as_mut().is_none());
        slot.initialize(|| [false; 64]);
        assert_eq!(slot.as_ref(), Some(&[false; 64]));
        if let Some(entry) = slot.as_mut() {
            entry.fill(true);
        }
        assert_eq!(slot.as_ref(), Some(&[true; 64]));
        slot.initialize(|| [false; 64]);
        assert_eq!(slot.as_ref(), Some(&[false; 64]));
        let another: StaticSlot<u32> = Some(31).into();
        assert_eq!(another.as_ref(), Some(&31));
    }

    use super::{FallibleBox, FallibleVec};
    use core::cell::RefCell;
    use std::{panic, vec::Vec};

    std::thread_local! {
        static FREED: RefCell<Vec<usize>> = const { RefCell::new(Vec::new()) };
    }
    pub(super) fn record_free(addr: usize) {
        FREED.with(|f| f.borrow_mut().push(addr));
    }
    fn freed(addr: usize) -> bool {
        FREED.with(|f| f.borrow().contains(&addr))
    }

    struct Bomb<'a>(bool, &'a core::cell::Cell<u32>);
    impl Drop for Bomb<'_> {
        fn drop(&mut self) {
            self.1.set(self.1.get().wrapping_add(1));
            if self.0 {
                panic!("원소 Drop 언와인드");
            }
        }
    }

    #[test]
    fn box_frees_when_element_drop_unwinds() -> Result<(), super::AllocErr> {
        let drops = core::cell::Cell::new(0);
        let b = FallibleBox::try_new(Bomb(true, &drops))?;
        let addr = &*b as *const Bomb<'_> as usize;
        let caught = panic::catch_unwind(panic::AssertUnwindSafe(move || drop(b)));
        assert!(caught.is_err());
        assert_eq!(drops.get(), 1);
        assert!(freed(addr), "FallibleBox 버퍼 free 누락");
        Ok(())
    }

    #[test]
    fn vec_frees_and_drops_rest_when_element_drop_unwinds() -> Result<(), super::AllocErr> {
        let drops = core::cell::Cell::new(0);
        let mut v = FallibleVec::try_with_capacity(4)?;
        v.try_push(Bomb(false, &drops))?;
        v.try_push(Bomb(true, &drops))?;
        v.try_push(Bomb(false, &drops))?;
        let addr = v.as_ptr() as usize;
        let caught = panic::catch_unwind(panic::AssertUnwindSafe(move || drop(v)));
        assert!(caught.is_err());
        assert_eq!(drops.get(), 3, "패닉 뒤 나머지 원소 Drop 누락");
        assert!(freed(addr), "FallibleVec 버퍼 free 누락");
        Ok(())
    }

    #[test]
    fn byte_scratch_is_bounded_and_initialized() -> Result<(), super::AllocErr> {
        for len in [0, 1, 14372, 14480, 17376] {
            let bytes = super::FallibleVec::<u8>::try_zeroed(len)?;
            assert_eq!(bytes.len(), len);
            assert_eq!(bytes.capacity(), len);
            assert!(bytes.iter().all(|x| *x == 0));
        }
        assert!(super::FallibleVec::<u8>::try_zeroed(usize::MAX).is_err());
        Ok(())
    }

    #[test]
    fn fixed_clear_drops_once() -> Result<(), super::AllocErr> {
        let drops = core::cell::Cell::new(0);
        let mut v = super::FixedVec::<_, 3>::new();
        v.try_push(Bomb(false, &drops))?;
        v.try_push(Bomb(false, &drops))?;
        v.clear();
        assert!(v.is_empty());
        assert_eq!(drops.get(), 2);
        drop(v);
        assert_eq!(drops.get(), 2);
        Ok(())
    }
}
