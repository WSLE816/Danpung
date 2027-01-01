// SPDX-License-Identifier: GPL-3.0-or-later
//! KitKat JNI 1.6 interfaces. Every native entry owns its thread and its
//! incoming argument references for the duration of the call.
#![deny(unsafe_op_in_unsafe_fn)]

use core::{
    ffi::{c_char, c_void, CStr},
    marker::PhantomData,
    mem::MaybeUninit,
    ptr, slice,
};

mod registration;
mod slots;
mod vm;
#[doc(hidden)]
pub use registration::register_owner;
use slots::{Clear, EnvTable, ExceptionCheck, GetRegion, NewArray, Pop, SetRegion};
pub use vm::{get_env, ThreadEnv};

pub type JniEnv = *mut *const *const c_void;
pub type JavaVm = *mut *const *const c_void;
pub const JNI_VERSION_1_6: i32 = 0x0001_0006;

#[repr(C)]
pub struct NativeMethod {
    pub name: *const c_char,
    pub signature: *const c_char,
    pub function: *mut c_void,
}
#[derive(Debug, Clone, Copy, Eq, PartialEq)]
pub struct JniError;

/// Register one DSO's current class-loader owners in a bounded local frame.
///
/// # Safety
/// JNI_OnLoad must supply its live VM and a registration function matching
/// the native method table of this DSO.
pub unsafe fn on_load(vm: JavaVm, register: unsafe fn(JniEnv) -> Result<(), JniError>) -> i32 {
    // SAFETY: this is the VM's loading thread. Keep the frame alive until
    // registration returns, including every error and renamed-owner path.
    let bind = || unsafe {
        let env = get_env(vm)?;
        let _frame = JniLocalFrameGuard::push(env)?;
        register(env)
    };
    if bind().is_ok() {
        JNI_VERSION_1_6
    } else {
        -1
    }
}

#[derive(Clone, Copy)]
struct Exceptions {
    env: JniEnv,
    check: ExceptionCheck,
    clear: Clear,
}

impl Exceptions {
    /// Start with no pending exception. Only a later exception raised by our
    /// own operation may be cleared by complete.
    fn begin(env: JniEnv, table: EnvTable) -> Result<Self, JniError> {
        let state = Self {
            env,
            check: table.check()?,
            clear: table.clear()?,
        };
        state.ready()?;
        Ok(state)
    }

    fn pending(self) -> bool {
        // SAFETY: the environment and its function pointers belong to the
        // current thread, for the lifetime of the frame or argument view.
        unsafe { (self.check)(self.env) != 0 }
    }

    fn ready(self) -> Result<(), JniError> {
        if self.pending() {
            Err(JniError)
        } else {
            Ok(())
        }
    }

    fn complete(self) -> Result<(), JniError> {
        if self.pending() {
            // SAFETY: the immediately preceding JNI call ran with no pending
            // exception. Handle its exception before any further JNI work.
            unsafe { (self.clear)(self.env) };
            Err(JniError)
        } else {
            Ok(())
        }
    }
}

/// # Safety
/// env is the current thread's JNI 1.6 environment. The caller owns the
/// local frame in which the returned class is valid.
pub unsafe fn find_class(env: JniEnv, name: &CStr) -> Result<Option<*mut c_void>, JniError> {
    // SAFETY: this thread owns the supplied JNI interface.
    let table = unsafe { EnvTable::open(env) }?;
    let state = Exceptions::begin(env, table)?;
    let find = table.find_class()?;
    // SAFETY: the name is terminated and the caller keeps the local frame.
    let class = unsafe { find(env, name.as_ptr()) };
    if state.complete().is_err() || class.is_null() {
        return Ok(None);
    }
    Ok(Some(class))
}

/// Call a no-argument static Java predicate on the current bridge. No class,
/// method ID or reference crosses a call or a class loader boundary.
///
/// # Safety
/// The current thread must own env and a valid local or global class reference.
/// The method must be a static ()Z on that class.
pub unsafe fn static_boolean(
    env: JniEnv,
    class: *mut c_void,
    name: &CStr,
) -> Result<bool, JniError> {
    if class.is_null() {
        return Err(JniError);
    }
    // SAFETY: this thread owns the supplied JNI interface.
    let table = unsafe { EnvTable::open(env) }?;
    let state = Exceptions::begin(env, table)?;
    let lookup = table.lookup()?;
    let invoke = table.invoke()?;
    // SAFETY: the live class and both strings stay valid through lookup.
    let method = unsafe { lookup(env, class, name.as_ptr(), c"()Z".as_ptr()) };
    state.complete()?;
    if method.is_null() {
        return Err(JniError);
    }
    // SAFETY: this method ID came from the same class and takes no arguments.
    let answer = unsafe { invoke(env, class, method, ptr::null()) };
    state.complete()?;
    Ok(answer == 1)
}

pub type ByteArray<'call> = PrimitiveArray<'call, u8>;
pub type CharArray<'call> = PrimitiveArray<'call, u16>;
pub type IntArray<'call> = PrimitiveArray<'call, i32>;

/// Borrow one incoming argument. Region calls copy the requested elements.
/// The view cannot outlive the entry's environment or move to a different thread.
pub struct PrimitiveArray<'call, T> {
    array: *mut c_void,
    length: i32,
    get: GetRegion<T>,
    set: SetRegion<T>,
    state: Exceptions,
    _argument: PhantomData<&'call JniEnv>,
}

impl<'call> ByteArray<'call> {
    /// # Safety
    /// env is this thread's JNIEnv. array must be a live byte[] argument of
    /// this JNI entry for the entire borrow, not a temporary of a nested frame.
    pub unsafe fn open(env: &'call JniEnv, array: *mut c_void) -> Result<Self, JniError> {
        // SAFETY: this entry owns the byte[] and the supplied environment.
        let table = unsafe { EnvTable::open(*env) }?;
        Self::from_argument(env, array, table, table.get_byte()?, table.set_byte()?)
    }
}

impl<'call> CharArray<'call> {
    /// # Safety
    /// env is this thread's JNIEnv. array must be a live char[] argument of
    /// this JNI entry for the entire borrow, not a temporary of a nested frame.
    pub unsafe fn open(env: &'call JniEnv, array: *mut c_void) -> Result<Self, JniError> {
        // SAFETY: this entry owns the char[] and the supplied environment.
        let table = unsafe { EnvTable::open(*env) }?;
        Self::from_argument(env, array, table, table.get_char()?, table.set_char()?)
    }
}

impl<'call> IntArray<'call> {
    /// # Safety
    /// env is this thread's JNIEnv. array must be a live int[] argument of
    /// this JNI entry for the entire borrow, not a temporary of a nested frame.
    pub unsafe fn open(env: &'call JniEnv, array: *mut c_void) -> Result<Self, JniError> {
        // SAFETY: this entry owns the int[] and the supplied environment.
        let table = unsafe { EnvTable::open(*env) }?;
        Self::from_argument(env, array, table, table.get_int()?, table.set_int()?)
    }
}

impl<'call, T> PrimitiveArray<'call, T> {
    // Only the typed constructors above pair the argument with its own accessors.
    // Share argument setup across ARM callers of the same array type.
    #[inline(never)]
    fn from_argument(
        env: &'call JniEnv,
        array: *mut c_void,
        table: EnvTable,
        get: GetRegion<T>,
        set: SetRegion<T>,
    ) -> Result<Self, JniError> {
        if array.is_null() {
            return Err(JniError);
        }
        let state = Exceptions::begin(*env, table)?;
        let len = table.len()?;
        // SAFETY: GetArrayLength takes the live primitive array argument.
        let length = unsafe { len(*env, array) };
        state.complete()?;
        if length < 0 {
            return Err(JniError);
        }
        Ok(Self {
            array,
            length,
            get,
            set,
            state,
            _argument: PhantomData,
        })
    }

    pub fn length(&self) -> i32 {
        self.length
    }

    /// Read a complete bounded message. Oversized input is never truncated.
    pub fn read_all<'a>(&self, dst: &'a mut [MaybeUninit<T>]) -> Result<&'a mut [T], JniError> {
        self.read(0, dst.get_mut(..self.length as usize).ok_or(JniError)?)
    }

    /// Read the requested prefix of a buffer with an independent extension area.
    pub fn read_prefix<'a>(&self, dst: &'a mut [MaybeUninit<T>]) -> Result<&'a mut [T], JniError> {
        let n = (self.length as usize).min(dst.len());
        self.read(0, dst.get_mut(..n).ok_or(JniError)?)
    }

    fn region_len(&self, start: i32, size: usize) -> Result<i32, JniError> {
        let len = i32::try_from(size).map_err(|_| JniError)?;
        if start < 0 || start.checked_add(len).ok_or(JniError)? > self.length {
            return Err(JniError);
        }
        Ok(len)
    }

    pub fn read<'a>(
        &self,
        start: i32,
        dst: &'a mut [MaybeUninit<T>],
    ) -> Result<&'a mut [T], JniError> {
        let len = self.region_len(start, dst.len())?;
        self.state.ready()?;
        let items = dst.as_mut_ptr().cast::<T>();
        if len != 0 {
            // SAFETY: the checked region matches the supplied unique output
            // slice and this view's exact element type.
            unsafe { (self.get)(self.state.env, self.array, start, len, items) };
            self.state.complete()?;
        }
        // SAFETY: the no-exception region call initialized all requested
        // elements. On a zero-length read there are no elements to initialize.
        Ok(unsafe { slice::from_raw_parts_mut(items, dst.len()) })
    }

    pub fn write(&self, start: i32, src: &[T]) -> Result<(), JniError> {
        let len = self.region_len(start, src.len())?;
        self.state.ready()?;
        if len != 0 {
            // SAFETY: src has exactly len initialized elements of this view's
            // type, and the checked interval is inside the live argument.
            unsafe { (self.set)(self.state.env, self.array, start, len, src.as_ptr()) };
            self.state.complete()?;
        }
        Ok(())
    }
}

/// # Safety
/// env와 class는 현재 스레드의 유효한 JNI 값이어야 하며 등록 메서드의 서명과 수명이 일치해야 한다.
pub unsafe fn register_natives(
    env: JniEnv,
    class: *mut c_void,
    methods: &[NativeMethod],
) -> Result<(), JniError> {
    if class.is_null() || methods.is_empty() {
        return Err(JniError);
    }
    let count = i32::try_from(methods.len()).map_err(|_| JniError)?;
    if methods
        .iter()
        .any(|m| m.name.is_null() || m.signature.is_null() || m.function.is_null())
    {
        return Err(JniError);
    }
    // SAFETY: the loader supplied this thread's JNI interface.
    let table = unsafe { EnvTable::open(env) }?;
    let state = Exceptions::begin(env, table)?;
    let register = table.register()?;
    // SAFETY: each native address and signature has the registered class ABI.
    let rc = unsafe { register(env, class, methods.as_ptr(), count) };
    state.complete()?;
    if rc != 0 {
        return Err(JniError);
    }
    Ok(())
}

#[must_use]
pub struct JniLocalFrameGuard<'a> {
    state: Exceptions,
    table: EnvTable,
    pop: Pop,
    _thread: PhantomData<&'a mut *mut ()>,
}
impl JniLocalFrameGuard<'_> {
    /// # Safety
    /// The thread owns env and the incoming byte[] for the entire call.
    pub unsafe fn with_bytes(
        env: &JniEnv,
        array: *mut c_void,
    ) -> Result<(Self, ByteArray<'_>), JniError> {
        // SAFETY: arguments belong to the caller's frame and outlive this nested one.
        unsafe { Ok((Self::push(*env)?, ByteArray::open(env, array)?)) }
    }

    /// # Safety
    /// Both incoming references are byte[] arguments of the same JNI call.
    pub unsafe fn with_pair(
        env: &JniEnv,
        first: *mut c_void,
        second: *mut c_void,
    ) -> Result<(Self, ByteArray<'_>, ByteArray<'_>), JniError> {
        // SAFETY: both argument views borrow the current thread for this call.
        unsafe {
            let (frame, a) = Self::with_bytes(env, first)?;
            Ok((frame, a, ByteArray::open(env, second)?))
        }
    }

    /// # Safety
    /// The thread owns env and the incoming int[] for the entire call.
    pub unsafe fn with_words(
        env: &JniEnv,
        array: *mut c_void,
    ) -> Result<(Self, IntArray<'_>), JniError> {
        // SAFETY: the incoming array remains valid throughout this nested frame.
        unsafe { Ok((Self::push(*env)?, IntArray::open(env, array)?)) }
    }

    /// # Safety
    /// 같은 스레드에서 가드가 해제될 때까지 env 및 JNIEnv 함수표가 유효해야 한다.
    pub unsafe fn push(env: JniEnv) -> Result<Self, JniError> {
        // SAFETY: this thread owns the JNI environment until drop.
        let table = unsafe { EnvTable::open(env) }?;
        let state = Exceptions::begin(env, table)?;
        let push = table.push()?;
        let pop = table.pop()?;
        // SAFETY: PushLocalFrame receives a positive local-reference capacity.
        let rc = unsafe { push(env, 16) };
        if rc != 0 {
            // A failed push owns no local frame. Consume only its own exception.
            let _ = state.complete();
            return Err(JniError);
        }
        Ok(Self {
            state,
            table,
            pop,
            _thread: PhantomData,
        })
    }

    /// Copy one bounded string without modified UTF-8 conversion or pinning.
    /// Reject oversized input before requesting any code units.
    ///
    /// # Safety
    /// The current JNI call must own `text` as a live jstring argument.
    pub unsafe fn string_units<'a>(
        &self,
        text: *mut c_void,
        target: &'a mut [u16],
    ) -> Result<&'a [u16], JniError> {
        if text.is_null() {
            return Err(JniError);
        }
        self.state.ready()?;
        let length = self.table.string_len()?;
        // SAFETY: caller supplies a live string in this thread's JNI frame.
        let n = unsafe { length(self.state.env, text) };
        self.state.complete()?;
        let dst = target.get_mut(..n as usize).ok_or(JniError)?;
        if n > 0 {
            let get = self.table.string_region()?;
            // SAFETY: the immutable source has exactly n UTF-16 code units.
            // GetStringRegion does not append a terminator.
            unsafe { get(self.state.env, text, 0, n, dst.as_mut_ptr()) };
            self.state.complete()?;
        }
        Ok(dst)
    }

    /// Keep any exception from the original receiver for its owner.
    pub fn exception_pending(&self) -> bool {
        self.state.pending()
    }

    /// Complete one Danpung callback that ran with no pre-existing exception.
    pub fn finish_callback(&self) -> Result<(), JniError> {
        self.state.complete()
    }

    pub fn return_bytes(self, body: &[u8]) -> Result<*mut c_void, JniError> {
        let table = self.table;
        self.return_array(body, table.new_byte()?, table.set_byte()?)
    }

    pub fn return_words(self, words: &[i32]) -> Result<*mut c_void, JniError> {
        let table = self.table;
        self.return_array(words, table.new_int()?, table.set_int()?)
    }

    fn return_array<T>(
        self,
        body: &[T],
        new: NewArray,
        set: SetRegion<T>,
    ) -> Result<*mut c_void, JniError> {
        let len = i32::try_from(body.len()).map_err(|_| JniError)?;
        let state = self.state;
        let env = state.env;
        state.ready()?;
        // SAFETY: the two private callers pair each allocation with the
        // corresponding SetArrayRegion and a checked, nonnegative length.
        let array = unsafe { new(env, len) };
        state.complete()?;
        if array.is_null() {
            return Err(JniError);
        }
        if len != 0 {
            // SAFETY: the array was created with exactly body.len() elements
            // and this thread exclusively owns the local result reference.
            unsafe { set(env, array, 0, len, body.as_ptr()) };
            state.complete()?;
        }
        // SAFETY: preserve only the fully initialized result in the caller's
        // frame. This pop consumes the guard even when it raises an exception.
        let result = unsafe { (self.pop)(env, array) };
        core::mem::forget(self);
        state.complete()?;
        if result.is_null() {
            Err(JniError)
        } else {
            Ok(result)
        }
    }
}

impl Drop for JniLocalFrameGuard<'_> {
    fn drop(&mut self) {
        // SAFETY: each successful push is popped exactly once by the same
        // thread. Android permits PopLocalFrame with an exception pending.
        unsafe { (self.pop)(self.state.env, ptr::null_mut()) };
    }
}
