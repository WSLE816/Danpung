// SPDX-License-Identifier: GPL-3.0-or-later
use core::{
    mem::{align_of, size_of, MaybeUninit},
    ops::{Deref, DerefMut},
    ptr::{self, NonNull},
    slice,
};

#[derive(Debug, Clone, Copy, Eq, PartialEq)]
pub struct AllocErr;

#[cfg(not(windows))]
extern "C" {
    fn memalign(align: usize, size: usize) -> *mut u8;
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
    #[cfg(not(windows))]
    let p = unsafe { memalign(align, bytes) };
    #[cfg(windows)]
    let p = unsafe { _aligned_malloc(bytes, align) };
    NonNull::new(p.cast()).ok_or(AllocErr)
}

unsafe fn deallocate<T>(p: NonNull<T>, count: usize) {
    if size_of::<T>() != 0 && count != 0 {
        #[cfg(test)]
        tests::record_free(p.as_ptr() as usize);
        #[cfg(not(windows))]
        free(p.as_ptr().cast());
        #[cfg(windows)]
        _aligned_free(p.as_ptr().cast());
    }
}

/// 원소 Drop이 언와인드해도 버퍼 해제를 보장하는 스코프 가드.
struct FreeOnDrop<T> {
    ptr: NonNull<T>,
    count: usize,
}
impl<T> Drop for FreeOnDrop<T> {
    fn drop(&mut self) {
        unsafe { deallocate(self.ptr, self.count) }
    }
}

pub struct FallibleBox<T>(NonNull<T>);

impl<T> FallibleBox<T> {
    pub fn try_new(value: T) -> Result<Self, AllocErr> {
        let p = allocate(1)?;
        unsafe { ptr::write(p.as_ptr(), value) };
        Ok(Self(p))
    }
}
impl<T> Deref for FallibleBox<T> {
    type Target = T;
    fn deref(&self) -> &T {
        unsafe { self.0.as_ref() }
    }
}
impl<T> DerefMut for FallibleBox<T> {
    fn deref_mut(&mut self) -> &mut T {
        unsafe { self.0.as_mut() }
    }
}
impl<T> Drop for FallibleBox<T> {
    fn drop(&mut self) {
        let _free = FreeOnDrop {
            ptr: self.0,
            count: 1,
        };
        unsafe { ptr::drop_in_place(self.0.as_ptr()) }
    }
}
unsafe impl<T: Send> Send for FallibleBox<T> {}
unsafe impl<T: Sync> Sync for FallibleBox<T> {}

pub struct FallibleVec<T> {
    ptr: NonNull<T>,
    len: usize,
    cap: usize,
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
        unsafe { slice::from_raw_parts(self.ptr.as_ptr(), self.len) }
    }
    pub fn as_mut_slice(&mut self) -> &mut [T] {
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
        unsafe { self.ptr.as_ptr().add(self.len).write(value) };
        self.len = self.len.wrapping_add(1);
        Ok(())
    }
    pub fn try_extend_from_slice(&mut self, values: &[T]) -> Result<(), AllocErr>
    where
        T: Copy,
    {
        self.try_reserve(values.len())?;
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
        unsafe { ptr::drop_in_place(self.as_mut_slice()) }
    }
}
unsafe impl<T: Send> Send for FallibleVec<T> {}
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
        unsafe { slice::from_raw_parts(self.slots.as_ptr().cast(), self.len) }
    }
    pub fn as_mut_slice(&mut self) -> &mut [T] {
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
        if values.len() > N.saturating_sub(self.len) {
            return Err(AllocErr);
        }
        unsafe {
            ptr::copy_nonoverlapping(
                values.as_ptr(),
                self.slots.as_mut_ptr().cast::<T>().add(self.len),
                values.len(),
            )
        };
        self.len = self.len.wrapping_add(values.len());
        Ok(())
    }
    pub fn pop(&mut self) -> Option<T> {
        self.len = self.len.checked_sub(1)?;
        Some(unsafe { self.slots.as_ptr().add(self.len).read().assume_init() })
    }
    pub fn clear(&mut self) {
        let live = self.as_mut_slice() as *mut [T];
        // 원소 Drop이 패닉해도 이중 해제가 없도록 길이를 먼저 비운다.
        self.len = 0;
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
        unsafe {
            ptr::drop_in_place(self.as_mut_slice());
        }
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
