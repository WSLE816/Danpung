// SPDX-License-Identifier: GPL-3.0-or-later
// 시험 코드는 출고 --lib 린트(-F) 대상이 아니다. 단언 실패는 패닉이 의도다.
#![allow(
    clippy::unwrap_used,
    clippy::expect_used,
    clippy::indexing_slicing,
    clippy::arithmetic_side_effects,
    clippy::panic
)]
use d_kitkat_rt::jni::{
    register_natives, ByteArray, JniEnv, JniError, JniLocalFrameGuard, NativeMethod,
};
use std::{cell::Cell, ffi::c_void, mem::MaybeUninit, ptr};

std::thread_local! {
    static FAIL: Cell<bool> = const { Cell::new(false) };
    static REG_RC: Cell<i32> = const { Cell::new(0) };
    static PENDING: Cell<bool> = const { Cell::new(false) };
    static LOG: Cell<[u32; 4]> = const { Cell::new([0; 4]) };
}
fn reset() {
    FAIL.with(|f| f.set(false));
    REG_RC.with(|r| r.set(0));
    PENDING.with(|p| p.set(false));
    LOG.with(|l| l.set([0; 4]));
}
fn bump(i: usize) {
    LOG.with(|l| {
        let mut v = l.get();
        v[i] += 1;
        l.set(v);
    });
}
unsafe extern "system" fn clear(_: JniEnv) {
    assert!(PENDING.with(Cell::get), "보류 예외 없는 ExceptionClear");
    PENDING.with(|p| p.set(false));
    bump(0);
}
unsafe extern "system" fn push(_: JniEnv, capacity: i32) -> i32 {
    assert_eq!(capacity, 16);
    bump(1);
    if FAIL.with(Cell::get) {
        // Dalvik: 실패 시 OutOfMemoryError를 보류하고 JNI_ERR.
        PENDING.with(|p| p.set(true));
        -1
    } else {
        0
    }
}
unsafe extern "system" fn pop(_: JniEnv, result: *mut c_void) -> *mut c_void {
    assert!(!PENDING.with(Cell::get));
    bump(2);
    result
}
unsafe extern "system" fn register(
    _: JniEnv,
    class: *mut c_void,
    methods: *const NativeMethod,
    count: i32,
) -> i32 {
    assert!(!PENDING.with(Cell::get));
    assert!(!class.is_null() && !methods.is_null() && count == 1);
    bump(3);
    let rc = REG_RC.with(Cell::get);
    if rc < 0 {
        // Dalvik(dvmRegisterJNIMethod): 실패 시 NoSuchMethodError/OutOfMemoryError 보류 후 -1.
        PENDING.with(|p| p.set(true));
    }
    rc
}

fn table() -> [*const c_void; 229] {
    let mut slots = [ptr::null::<c_void>(); 229];
    slots[17] = clear as *const c_void;
    slots[19] = push as *const c_void;
    slots[20] = pop as *const c_void;
    slots[215] = register as *const c_void;
    slots
}

fn sample_method() -> NativeMethod {
    NativeMethod {
        name: c"tick".as_ptr(),
        signature: c"()V".as_ptr(),
        function: (clear as *const c_void).cast_mut(),
    }
}

#[test]
fn failed_push_clears_pending_oom_and_never_pops() {
    reset();
    let slots = table();
    let mut functions = slots.as_ptr();
    let env: JniEnv = &mut functions;

    let frame = unsafe { JniLocalFrameGuard::push(env) };
    assert!(frame.is_ok());
    drop(frame);
    assert_eq!(LOG.with(Cell::get), [0, 1, 1, 0], "정상 경로: Push·Pop만");

    FAIL.with(|f| f.set(true));
    let frame = unsafe { JniLocalFrameGuard::push(env) };
    assert_eq!(frame.err(), Some(JniError));
    assert!(
        !PENDING.with(Cell::get),
        "OutOfMemoryError가 보류된 채 남음"
    );
    assert_eq!(
        LOG.with(Cell::get),
        [1, 2, 1, 0],
        "실패 경로: Clear 1회, Pop 없음"
    );
}

#[test]
fn missing_exception_clear_slot_fails_closed() {
    reset();
    let mut slots = table();
    slots[17] = ptr::null();
    let mut functions = slots.as_ptr();
    let env: JniEnv = &mut functions;
    assert_eq!(
        unsafe { JniLocalFrameGuard::push(env) }.err(),
        Some(JniError)
    );
    assert_eq!(LOG.with(Cell::get), [0, 0, 0, 0], "Push 전에 거부");
}

#[test]
fn preexisting_pending_exception_rejects_push_without_clearing() {
    reset();
    let mut slots = table();
    slots[228] = check_exception as *const c_void;
    let mut functions = slots.as_ptr();
    let env: JniEnv = &mut functions;
    PENDING.with(|p| p.set(true));
    assert_eq!(
        unsafe { JniLocalFrameGuard::push(env) }.err(),
        Some(JniError)
    );
    assert!(
        PENDING.with(Cell::get),
        "호출자의 기존 보류 예외를 지우면 안 된다"
    );
    assert_eq!(LOG.with(Cell::get), [0, 0, 0, 0], "Push·Clear 모두 미호출");
}

#[test]
fn failed_register_natives_clears_pending_exception_inside_local_frame() {
    reset();
    let slots = table();
    let mut functions = slots.as_ptr();
    let env: JniEnv = &mut functions;
    let mut fake_class = 0u8;
    let class = (&mut fake_class as *mut u8).cast::<c_void>();
    let methods = [sample_method()];

    // 정상 경로: RegisterNatives 0 반환 시 ExceptionClear 호출 없음.
    assert_eq!(unsafe { register_natives(env, class, &methods) }, Ok(()));
    assert!(!PENDING.with(Cell::get));
    assert_eq!(LOG.with(Cell::get), [0, 0, 0, 1]);

    // 실패 경로(-1): JniLocalFrameGuard 스코프 안에서도 보류 예외를 즉시 지워
    // Drop의 PopLocalFrame이 보류 예외 없이 안전하게 실행된다.
    REG_RC.with(|r| r.set(-1));
    {
        let _frame = unsafe { JniLocalFrameGuard::push(env) }.unwrap();
        assert_eq!(
            unsafe { register_natives(env, class, &methods) },
            Err(JniError)
        );
        assert!(
            !PENDING.with(Cell::get),
            "RegisterNatives 실패 후 NoSuchMethodError가 보류된 채 남음"
        );
    }
    assert_eq!(
        LOG.with(Cell::get),
        [1, 1, 1, 2],
        "실패 시 Clear 1회 후 PopLocalFrame 정상 실행"
    );

    // 비정상 양수 반환값은 예외 보류 없이 오류로 거부한다.
    REG_RC.with(|r| r.set(1));
    assert_eq!(
        unsafe { register_natives(env, class, &methods) },
        Err(JniError)
    );
    assert_eq!(LOG.with(Cell::get), [1, 1, 1, 3]);
}

#[test]
fn register_natives_missing_exception_clear_slot_fails_closed() {
    reset();
    let mut slots = table();
    slots[17] = ptr::null();
    let mut functions = slots.as_ptr();
    let env: JniEnv = &mut functions;
    let mut fake_class = 0u8;
    let class = (&mut fake_class as *mut u8).cast::<c_void>();
    let methods = [sample_method()];
    assert_eq!(
        unsafe { register_natives(env, class, &methods) },
        Err(JniError)
    );
    assert_eq!(
        LOG.with(Cell::get),
        [0, 0, 0, 0],
        "ExceptionClear 슬롯 부재 시 RegisterNatives 호출 전에 거부"
    );
}

#[repr(C)]
struct FakeBytes {
    len: i32,
    data: [u8; 64],
}

std::thread_local! {
    static ARR_FAIL_LEN: Cell<bool> = const { Cell::new(false) };
    static ARR_FAIL_GET: Cell<bool> = const { Cell::new(false) };
    static ARR_FAIL_SET: Cell<bool> = const { Cell::new(false) };
    static ARR_LOG: Cell<[u32; 3]> = const { Cell::new([0; 3]) };
}

fn reset_array() {
    reset();
    ARR_FAIL_LEN.with(|f| f.set(false));
    ARR_FAIL_GET.with(|f| f.set(false));
    ARR_FAIL_SET.with(|f| f.set(false));
    ARR_LOG.with(|l| l.set([0; 3]));
}

fn bump_arr(i: usize) {
    ARR_LOG.with(|l| {
        let mut v = l.get();
        v[i] += 1;
        l.set(v);
    });
}

unsafe extern "system" fn check_exception(_: JniEnv) -> u8 {
    u8::from(PENDING.with(Cell::get))
}

unsafe extern "system" fn wrong_boolean_region_trap(
    _: JniEnv,
    _: *mut c_void,
    _: i32,
    _: i32,
    _: *mut c_void,
) {
    panic!("Get/SetBooleanArrayRegion(슬롯 199/207) 호출 금지");
}

unsafe extern "system" fn array_length(_: JniEnv, array: *mut c_void) -> i32 {
    assert!(!PENDING.with(Cell::get), "보류 예외 중 GetArrayLength 호출");
    bump_arr(0);
    if ARR_FAIL_LEN.with(Cell::get) {
        PENDING.with(|p| p.set(true));
        return -1;
    }
    (*(array.cast::<FakeBytes>())).len
}

unsafe extern "system" fn get_byte_region(
    _: JniEnv,
    array: *mut c_void,
    start: i32,
    len: i32,
    dst: *mut u8,
) {
    assert!(
        !PENDING.with(Cell::get),
        "보류 예외 중 GetByteArrayRegion 호출"
    );
    bump_arr(1);
    if ARR_FAIL_GET.with(Cell::get) {
        PENDING.with(|p| p.set(true));
        return;
    }
    let arr = &*(array.cast::<FakeBytes>());
    let s = usize::try_from(start).unwrap();
    let n = usize::try_from(len).unwrap();
    ptr::copy_nonoverlapping(arr.data.as_ptr().add(s), dst, n);
}

unsafe extern "system" fn set_byte_region(
    _: JniEnv,
    array: *mut c_void,
    start: i32,
    len: i32,
    src: *const u8,
) {
    assert!(
        !PENDING.with(Cell::get),
        "보류 예외 중 SetByteArrayRegion 호출"
    );
    bump_arr(2);
    if ARR_FAIL_SET.with(Cell::get) {
        PENDING.with(|p| p.set(true));
        return;
    }
    let arr = &mut *(array.cast::<FakeBytes>());
    let s = usize::try_from(start).unwrap();
    let n = usize::try_from(len).unwrap();
    ptr::copy_nonoverlapping(src, arr.data.as_mut_ptr().add(s), n);
}

fn byte_array_table() -> [*const c_void; 229] {
    let mut slots = [ptr::null::<c_void>(); 229];
    slots[17] = clear as *const c_void;
    slots[171] = array_length as *const c_void;
    slots[199] = wrong_boolean_region_trap as *const c_void;
    slots[200] = get_byte_region as *const c_void;
    slots[207] = wrong_boolean_region_trap as *const c_void;
    slots[208] = set_byte_region as *const c_void;
    slots[228] = check_exception as *const c_void;
    slots
}

#[test]
fn byte_array_uses_slots_200_and_208_not_boolean_199_207() {
    reset_array();
    let slots = byte_array_table();
    let mut functions = slots.as_ptr();
    let env: JniEnv = &mut functions;
    let mut backing = FakeBytes {
        len: 16,
        data: [0; 64],
    };
    backing.data[..4].copy_from_slice(&[0xf1, 0x02, 0x03, 0x04]);
    let arr = (&mut backing as *mut FakeBytes).cast::<c_void>();

    let view = unsafe { ByteArray::open(env, arr) }.unwrap();
    assert_eq!(view.length(), 16);
    let mut buf = [MaybeUninit::uninit(); 4];
    let head = view.read(0, &mut buf).unwrap();
    assert_eq!(head, &[0xf1, 0x02, 0x03, 0x04]);
    view.write(4, &[0xaa, 0xbb, 0xcc]).unwrap();
    assert_eq!(&backing.data[4..7], &[0xaa, 0xbb, 0xcc]);
    assert_eq!(ARR_LOG.with(Cell::get), [1, 1, 1]);
    assert_eq!(LOG.with(Cell::get), [0, 0, 0, 0]);
    assert!(view.read(14, &mut buf).is_err());
    assert!(view.write(15, &[1, 2]).is_err());
    assert_eq!(ARR_LOG.with(Cell::get), [1, 1, 1]);
}

#[test]
fn byte_array_blocks_preexisting_pending_exception_without_clearing() {
    reset_array();
    let slots = byte_array_table();
    let mut functions = slots.as_ptr();
    let env: JniEnv = &mut functions;
    let mut backing = FakeBytes {
        len: 16,
        data: [0; 64],
    };
    let arr = (&mut backing as *mut FakeBytes).cast::<c_void>();

    PENDING.with(|p| p.set(true));
    assert_eq!(unsafe { ByteArray::open(env, arr) }.err(), Some(JniError));
    assert!(PENDING.with(Cell::get), "호출자의 기존 보류 예외 보존");
    assert_eq!(LOG.with(Cell::get)[0], 0, "기존 예외는 지우지 않는다");
    assert_eq!(ARR_LOG.with(Cell::get), [0, 0, 0]);

    PENDING.with(|p| p.set(false));
    let view = unsafe { ByteArray::open(env, arr) }.unwrap();
    PENDING.with(|p| p.set(true));
    let mut buf = [MaybeUninit::uninit(); 4];
    assert_eq!(view.read(0, &mut buf), Err(JniError));
    assert_eq!(view.write(0, &[1, 2]), Err(JniError));
    assert!(PENDING.with(Cell::get));
    assert_eq!(LOG.with(Cell::get)[0], 0);
    assert_eq!(ARR_LOG.with(Cell::get), [1, 0, 0]);
}

#[test]
fn byte_array_clears_exceptions_from_len_get_and_set() {
    reset_array();
    let slots = byte_array_table();
    let mut functions = slots.as_ptr();
    let env: JniEnv = &mut functions;
    let mut backing = FakeBytes {
        len: 16,
        data: [0x5a; 64],
    };
    let arr = (&mut backing as *mut FakeBytes).cast::<c_void>();

    ARR_FAIL_LEN.with(|f| f.set(true));
    assert_eq!(unsafe { ByteArray::open(env, arr) }.err(), Some(JniError));
    assert!(!PENDING.with(Cell::get));
    assert_eq!(LOG.with(Cell::get)[0], 1);

    ARR_FAIL_LEN.with(|f| f.set(false));
    let view = unsafe { ByteArray::open(env, arr) }.unwrap();

    ARR_FAIL_GET.with(|f| f.set(true));
    let mut buf = [MaybeUninit::uninit(); 8];
    assert_eq!(view.read(0, &mut buf), Err(JniError));
    assert!(!PENDING.with(Cell::get));
    assert_eq!(LOG.with(Cell::get)[0], 2);

    ARR_FAIL_GET.with(|f| f.set(false));
    ARR_FAIL_SET.with(|f| f.set(true));
    assert_eq!(view.write(0, &[1, 2, 3]), Err(JniError));
    assert!(!PENDING.with(Cell::get));
    assert_eq!(LOG.with(Cell::get)[0], 3);
}

#[test]
fn byte_array_missing_required_slots_fail_closed() {
    for missing in [17usize, 171, 200, 208, 228] {
        reset_array();
        let mut slots = byte_array_table();
        slots[missing] = ptr::null();
        let mut functions = slots.as_ptr();
        let env: JniEnv = &mut functions;
        let mut backing = FakeBytes {
            len: 16,
            data: [0; 64],
        };
        let arr = (&mut backing as *mut FakeBytes).cast::<c_void>();
        assert_eq!(unsafe { ByteArray::open(env, arr) }.err(), Some(JniError));
        assert_eq!(ARR_LOG.with(Cell::get), [0, 0, 0]);
    }
}
