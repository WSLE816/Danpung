// SPDX-License-Identifier: GPL-3.0-or-later
use core::slice::{Iter, IterMut};

// Fixed width, little word first. No Rust layout or invalid bool/enum tags
// exposed through JNI. Unused tail words allow changes within the same APK ABI.
pub trait Record: Sized {
    fn get(src: &mut Iter<i32>) -> Option<Self>;
    fn put(&self, dst: &mut IterMut<i32>) -> Option<()>;
}
impl Record for i32 {
    fn get(src: &mut Iter<i32>) -> Option<Self> {
        src.next().copied()
    }
    fn put(&self, dst: &mut IterMut<i32>) -> Option<()> {
        *dst.next()? = *self;
        Some(())
    }
}
impl<T: Record + Copy + Default, const N: usize> Record for [T; N] {
    fn get(src: &mut Iter<i32>) -> Option<Self> {
        let mut values = [T::default(); N];
        for word in &mut values {
            *word = T::get(src)?
        }
        Some(values)
    }
    fn put(&self, dst: &mut IterMut<i32>) -> Option<()> {
        for word in self {
            word.put(dst)?;
        }
        Some(())
    }
}
// Expose the pair of word accesses and checked bit conversion to the
// enclosing record. LLVM can then combine adjacent bounds checks on ARMv7.
impl Record for i64 {
    #[inline(always)]
    fn get(src: &mut Iter<i32>) -> Option<Self> {
        let lo = i32::get(src)? as u32;
        Some(i64::from(lo) | (i64::from(i32::get(src)?) << 32))
    }
    #[inline(always)]
    fn put(&self, dst: &mut IterMut<i32>) -> Option<()> {
        (*self as i32).put(dst)?;
        ((*self >> 32) as i32).put(dst)
    }
}
impl Record for bool {
    #[inline(always)]
    fn get(src: &mut Iter<i32>) -> Option<Self> {
        match i32::get(src)? {
            0 => Some(false),
            1 => Some(true),
            _ => None,
        }
    }
    #[inline(always)]
    fn put(&self, dst: &mut IterMut<i32>) -> Option<()> {
        i32::from(*self).put(dst)
    }
}
/// Declare a process-local numeric record with a checked JNI word encoding.
#[macro_export]
macro_rules! record {
    ($name:ident { $($field:ident : $ty:ty),* $(,)? }) => {
        #[derive(Default, Clone, Copy)]
        struct $name { $($field:$ty,)* }
        impl $crate::words::Record for $name {
            fn get(src: &mut core::slice::Iter<i32>) -> Option<Self> {
                Some(Self { $($field: <$ty as $crate::words::Record>::get(src)?,)* })
            }
            fn put(&self, dst: &mut core::slice::IterMut<i32>) -> Option<()> {
                $(<$ty as $crate::words::Record>::put(&self.$field, dst)?;)*
                Some(())
            }
        }
    };
}
