// SPDX-License-Identifier: GPL-3.0-or-later
use core::{
    ffi::{c_char, c_void, CStr},
    marker::PhantomData,
    mem::MaybeUninit,
    ptr, slice,
};

pub type JniEnv = *mut *const *const c_void;
pub type JavaVm = *mut *const *const c_void;
pub const JNI_VERSION_1_6: i32 = 0x0001_0006;
type GetEnv = unsafe extern "system" fn(JavaVm, *mut JniEnv, i32) -> i32;
type FindClass = unsafe extern "system" fn(JniEnv, *const c_char) -> *mut c_void;
type Clear = unsafe extern "system" fn(JniEnv);
type Push = unsafe extern "system" fn(JniEnv, i32) -> i32;
type Pop = unsafe extern "system" fn(JniEnv, *mut c_void) -> *mut c_void;
type Register = unsafe extern "system" fn(JniEnv, *mut c_void, *const NativeMethod, i32) -> i32;
type ArrayLength = unsafe extern "system" fn(JniEnv, *mut c_void) -> i32;
type GetRegion = unsafe extern "system" fn(JniEnv, *mut c_void, i32, i32, *mut u8);
type SetRegion = unsafe extern "system" fn(JniEnv, *mut c_void, i32, i32, *const u8);
type ExceptionCheck = unsafe extern "system" fn(JniEnv) -> u8;

#[repr(C)]
pub struct NativeMethod {
    pub name: *const c_char,
    pub signature: *const c_char,
    pub function: *mut c_void,
}
#[derive(Debug, Clone, Copy, Eq, PartialEq)]
pub struct JniError;

unsafe fn slot(env: JniEnv, index: usize) -> Result<*const c_void, JniError> {
    if env.is_null() || (*env).is_null() {
        return Err(JniError);
    }
    let f = (*env).add(index).read();
    if f.is_null() {
        Err(JniError)
    } else {
        Ok(f)
    }
}

/// # Safety
/// vm은 JNI_OnLoad의 현재 JavaVM이어야 한다.
pub unsafe fn get_env(vm: JavaVm) -> Result<JniEnv, JniError> {
    // JNIInvokeInterface의 슬롯 6은 GetEnv다.
    let get: GetEnv = core::mem::transmute(slot(vm, 6)?);
    let mut env: JniEnv = ptr::null_mut();
    if get(vm, &mut env, JNI_VERSION_1_6) != 0 || env.is_null() {
        return Err(JniError);
    }
    Ok(env)
}

/// # Safety
/// env는 현재 스레드의 유효한 JNIEnv이고 보류 예외가 없어야 한다.
pub unsafe fn find_class(env: JniEnv, name: &CStr) -> Result<Option<*mut c_void>, JniError> {
    let clear: Clear = core::mem::transmute(slot(env, 17)?);
    let find: FindClass = core::mem::transmute(slot(env, 6)?);
    let class = find(env, name.as_ptr());
    if class.is_null() {
        clear(env);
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
    type Lookup =
        unsafe extern "system" fn(JniEnv, *mut c_void, *const c_char, *const c_char) -> *mut c_void;
    type Invoke = unsafe extern "system" fn(JniEnv, *mut c_void, *mut c_void, *const c_void) -> u8;
    if class.is_null() {
        return Err(JniError);
    }
    // JNI function table: GetStaticMethodID 113, CallStaticBooleanMethodA 119.
    let check: ExceptionCheck = core::mem::transmute(slot(env, 228)?);
    if check(env) != 0 {
        return Err(JniError); // never clear an exception owned by the caller
    }
    let clear: Clear = core::mem::transmute(slot(env, 17)?);
    let lookup: Lookup = core::mem::transmute(slot(env, 113)?);
    let invoke: Invoke = core::mem::transmute(slot(env, 119)?);
    let method = lookup(env, class, name.as_ptr(), c"()Z".as_ptr());
    if check(env) != 0 {
        clear(env);
        return Err(JniError);
    }
    if method.is_null() {
        return Err(JniError);
    }
    let answer = invoke(env, class, method, core::ptr::null());
    if check(env) != 0 {
        clear(env);
        return Err(JniError);
    }
    Ok(answer == 1)
}

/// 길이가 고정된 Java byte[]의 범위 복사. VM의 배열 주소를 보관하지 않는다.
pub struct ByteArray {
    env: JniEnv,
    array: *mut c_void,
    length: i32,
    get: GetRegion,
    set: SetRegion,
    check: ExceptionCheck,
    clear: Clear,
}

impl ByteArray {
    /// # Safety
    /// 모든 접근이 끝날 때까지 현재 스레드의 env와 byte[] 로컬 참조가 유효해야 한다.
    /// 진입 시점에 이미 보류 예외가 있으면 JNI 호출 없이 거부한다.
    pub unsafe fn open(env: JniEnv, array: *mut c_void) -> Result<Self, JniError> {
        if array.is_null() {
            return Err(JniError);
        }
        // JNINativeInterface: 17 ExceptionClear, 171 GetArrayLength,
        // 200 GetByteArrayRegion, 208 SetByteArrayRegion, 228 ExceptionCheck.
        let clear: Clear = core::mem::transmute(slot(env, 17)?);
        let len: ArrayLength = core::mem::transmute(slot(env, 171)?);
        let get: GetRegion = core::mem::transmute(slot(env, 200)?);
        let set: SetRegion = core::mem::transmute(slot(env, 208)?);
        let check: ExceptionCheck = core::mem::transmute(slot(env, 228)?);
        if check(env) != 0 {
            return Err(JniError);
        }
        let length = len(env, array);
        if check(env) != 0 {
            clear(env);
            return Err(JniError);
        }
        if length < 0 {
            return Err(JniError);
        }
        Ok(Self {
            env,
            array,
            length,
            get,
            set,
            check,
            clear,
        })
    }

    pub fn length(&self) -> i32 {
        self.length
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
        dst: &'a mut [MaybeUninit<u8>],
    ) -> Result<&'a mut [u8], JniError> {
        let len = self.region_len(start, dst.len())?;
        let bytes = dst.as_mut_ptr().cast::<u8>();
        unsafe {
            if (self.check)(self.env) != 0 {
                return Err(JniError);
            }
            (self.get)(self.env, self.array, start, len, bytes);
            if (self.check)(self.env) != 0 {
                (self.clear)(self.env);
                return Err(JniError);
            }
            // 보류 예외 없이 GetByteArrayRegion이 성공했으므로 dst 전체가 초기화되었다.
            Ok(slice::from_raw_parts_mut(bytes, dst.len()))
        }
    }

    pub fn write(&self, start: i32, src: &[u8]) -> Result<(), JniError> {
        let len = self.region_len(start, src.len())?;
        unsafe {
            if (self.check)(self.env) != 0 {
                return Err(JniError);
            }
            (self.set)(self.env, self.array, start, len, src.as_ptr());
            if (self.check)(self.env) != 0 {
                (self.clear)(self.env);
                return Err(JniError);
            }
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
    // JNINativeInterface: 17 ExceptionClear, 215 RegisterNatives.
    let clear: Clear = core::mem::transmute(slot(env, 17)?);
    let f: Register = core::mem::transmute(slot(env, 215)?);
    let rc = f(env, class, methods.as_ptr(), count);
    if rc < 0 {
        // Android 4.4.2 Dalvik(dvmRegisterJNIMethod)은 RegisterNatives 실패 시 NoSuchMethodError
        // 또는 OutOfMemoryError를 보류시킨 채 -1을 반환한다. JniLocalFrameGuard 스코프의
        // PopLocalFrame과 이후 JNI 호출이 보류 예외 상태에서 실행되지 않도록 즉시 지운다.
        clear(env);
        return Err(JniError);
    }
    if rc != 0 {
        return Err(JniError);
    }
    Ok(())
}
#[must_use]
pub struct JniLocalFrameGuard<'a> {
    env: JniEnv,
    pop: Pop,
    _thread: PhantomData<&'a mut *mut ()>,
}
impl JniLocalFrameGuard<'_> {
    /// # Safety
    /// 같은 스레드에서 가드가 해제될 때까지 env 및 JNIEnv 함수표가 유효해야 한다.
    pub unsafe fn push(env: JniEnv) -> Result<Self, JniError> {
        // JNINativeInterface: 17 ExceptionClear, 19 PushLocalFrame, 20 PopLocalFrame,
        // 228 ExceptionCheck. 진입 시 이미 보류 예외가 있으면 Push/Clear 없이 즉시 거부한다.
        if let Ok(raw) = slot(env, 228) {
            let check: ExceptionCheck = core::mem::transmute(raw);
            if check(env) != 0 {
                return Err(JniError);
            }
        }
        let clear: Clear = core::mem::transmute(slot(env, 17)?);
        let push: Push = core::mem::transmute(slot(env, 19)?);
        let pop: Pop = core::mem::transmute(slot(env, 20)?);
        let rc = push(env, 16);
        if rc < 0 {
            // 실패한 PushLocalFrame은 OutOfMemoryError를 보류시킨다. 상주 네이티브 스레드에
            // 보류 예외가 남으면 이후 모든 JNI 호출이 금지 상태가 되므로 즉시 지운다.
            clear(env);
            return Err(JniError);
        }
        if rc != 0 {
            return Err(JniError);
        }
        Ok(Self {
            env,
            pop,
            _thread: PhantomData,
        })
    }
}
impl Drop for JniLocalFrameGuard<'_> {
    fn drop(&mut self) {
        unsafe {
            (self.pop)(self.env, ptr::null_mut());
        }
    }
}
