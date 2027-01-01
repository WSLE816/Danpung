// SPDX-License-Identifier: GPL-3.0-or-later
//! The indices and native prototypes form one contract. Callers select a
//! named method, never an arbitrary index or a caller-supplied transmute type.
//! https://docs.oracle.com/en/java/javase/25/docs/specs/jni/functions.html

use super::{JavaVm, JniEnv, JniError, NativeMethod};
use core::ffi::{c_char, c_void};

pub(super) type Clear = unsafe extern "system" fn(JniEnv);
pub(super) type Pop = unsafe extern "system" fn(JniEnv, *mut c_void) -> *mut c_void;
pub(super) type NewArray = unsafe extern "system" fn(JniEnv, i32) -> *mut c_void;
pub(super) type GetRegion<T> = unsafe extern "system" fn(JniEnv, *mut c_void, i32, i32, *mut T);
pub(super) type SetRegion<T> = unsafe extern "system" fn(JniEnv, *mut c_void, i32, i32, *const T);
pub(super) type ExceptionCheck = unsafe extern "system" fn(JniEnv) -> u8;
pub(super) type Detach = unsafe extern "system" fn(JavaVm) -> i32;
type GetEnv = unsafe extern "system" fn(JavaVm, *mut JniEnv, i32) -> i32;
type Attach = unsafe extern "system" fn(JavaVm, *mut JniEnv, *mut c_void) -> i32;
type FindClass = unsafe extern "system" fn(JniEnv, *const c_char) -> *mut c_void;
type Push = unsafe extern "system" fn(JniEnv, i32) -> i32;
type Register = unsafe extern "system" fn(JniEnv, *mut c_void, *const NativeMethod, i32) -> i32;
type Length = unsafe extern "system" fn(JniEnv, *mut c_void) -> i32;
type Lookup =
    unsafe extern "system" fn(JniEnv, *mut c_void, *const c_char, *const c_char) -> *mut c_void;
type Invoke = unsafe extern "system" fn(JniEnv, *mut c_void, *mut c_void, *const c_void) -> u8;

pub(super) type EnvTable = Slots<229>;
pub(super) type VmTable = Slots<7>;

#[derive(Clone, Copy)]
pub(super) struct Slots<const N: usize>(*const *const c_void);

impl<const N: usize> Slots<N> {
    /// The thread must own a live JNI 1.6 interface with the matching ABI
    /// and at least N entries until all uses of this table have finished.
    pub(super) unsafe fn open(handle: *mut *const *const c_void) -> Result<Self, JniError> {
        if handle.is_null() || !handle.is_aligned() {
            return Err(JniError);
        }
        // SAFETY: the caller provides the current thread's JNI interface.
        let table = unsafe { handle.read() };
        if table.is_null() || !table.is_aligned() {
            return Err(JniError);
        }
        Ok(Self(table))
    }

    fn entry(self, index: usize) -> Result<*const c_void, JniError> {
        if index >= N {
            return Err(JniError);
        }
        // SAFETY: open requires N accessible function slots. Only the named
        // entries below are read. Check for null before constructing a fn.
        let p = unsafe { self.0.add(index).read() };
        if p.is_null() {
            Err(JniError)
        } else {
            Ok(p)
        }
    }
}

macro_rules! methods {
    ($table:ty, $($name:ident: $ty:ty = $index:literal;)+) => {
        impl $table {
            $(pub(super) fn $name(self) -> Result<$ty, JniError> {
                let entry = self.entry($index)?;
                // SAFETY: each pair below specifies the JNI 1.6 signature of
                // its own slot. Null is rejected before pointer conversion.
                Ok(unsafe { core::mem::transmute::<*const c_void, $ty>(entry) })
            })+
        }
    };
}

methods!(VmTable,
    attach: Attach = 4;
    detach: Detach = 5;
    get_env: GetEnv = 6;
);

methods!(EnvTable,
    find_class: FindClass = 6;
    clear: Clear = 17;
    push: Push = 19;
    pop: Pop = 20;
    lookup: Lookup = 113;
    invoke: Invoke = 119;
    string_len: Length = 164;
    len: Length = 171;
    new_byte: NewArray = 176;
    new_int: NewArray = 179;
    get_byte: GetRegion<u8> = 200;
    get_char: GetRegion<u16> = 201;
    get_int: GetRegion<i32> = 203;
    set_byte: SetRegion<u8> = 208;
    set_char: SetRegion<u16> = 209;
    set_int: SetRegion<i32> = 211;
    register: Register = 215;
    string_region: GetRegion<u16> = 220;
    check: ExceptionCheck = 228;
);
