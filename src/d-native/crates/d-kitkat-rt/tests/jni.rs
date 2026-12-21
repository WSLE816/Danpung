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
    register_natives, ByteArray, IntArray, JniEnv, JniError, JniLocalFrameGuard, NativeMethod,
};
use std::{cell::Cell, ffi::c_void, mem::MaybeUninit, ptr};

std::thread_local! {
    static BAD_CALL: Cell<Option<&'static str>> = const { Cell::new(None) };
    static FAIL: Cell<bool> = const { Cell::new(false) };
    static REG_RC: Cell<i32> = const { Cell::new(0) };
    static PENDING: Cell<bool> = const { Cell::new(false) };
    static LOG: Cell<[u32; 4]> = const { Cell::new([0; 4]) };
}
fn fault(reason: &'static str) {
    BAD_CALL.set(Some(reason));
    PENDING.set(true);
}

// Assert on the Rust side only. Unwinding inside extern "system" would abort
// the entire test process and obscure the first invalid call.
#[must_use]
struct CallbackCheck;
impl Drop for CallbackCheck {
    fn drop(&mut self) {
        if !std::thread::panicking() {
            assert_eq!(BAD_CALL.get(), None);
        }
    }
}
fn reset() -> CallbackCheck {
    BAD_CALL.set(None);
    FAIL.with(|f| f.set(false));
    REG_RC.with(|r| r.set(0));
    PENDING.with(|p| p.set(false));
    LOG.with(|l| l.set([0; 4]));
    CallbackCheck
}
fn bump(i: usize) {
    LOG.with(|l| {
        let mut v = l.get();
        let Some(n) = v.get_mut(i) else {
            return fault("invalid JNI operation");
        };
        *n = n.saturating_add(1);
        l.set(v);
    });
}
unsafe extern "system" fn clear(_: JniEnv) {
    if !PENDING.get() {
        return fault("ExceptionClear without pending exception");
    }
    PENDING.with(|p| p.set(false));
    bump(0);
}
unsafe extern "system" fn push(_: JniEnv, capacity: i32) -> i32 {
    if capacity != 16 || PENDING.get() {
        fault("PushLocalFrame contract");
        return -1;
    }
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
    bump(2);
    if !result.is_null() {
        if PENDING.get() {
            fault("publishing a result with a pending exception");
        }
        RETURNED.set(true);
        if POP_FAILS.get() {
            PENDING.set(true);
            return ptr::null_mut();
        }
    }
    result
}
unsafe extern "system" fn register(
    _: JniEnv,
    class: *mut c_void,
    methods: *const NativeMethod,
    count: i32,
) -> i32 {
    if PENDING.get() || class.is_null() || methods.is_null() || count != 1 {
        fault("RegisterNatives contract");
        return -1;
    }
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
    slots[228] = check_exception as *const c_void;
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
    let _check = reset();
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
    let _check = reset();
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
    let _check = reset();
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
    let _check = reset();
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
    let _check = reset();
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

mod registry {
    use super::*;
    use std::{cell::RefCell, ffi::CStr};

    extern "system" fn first(_: JniEnv, _: *mut c_void) -> i32 {
        1
    }
    extern "system" fn second(_: JniEnv, _: *mut c_void, sent: i32) {
        SENT.with(|s| s.set(sent));
    }
    extern "system" fn last(_: JniEnv, _: *mut c_void) -> i32 {
        2
    }

    d_kitkat_rt::jni_registry! {
        "a/Owner", a_methods, A_COUNT => [
            (first, "sample", "()I"),
            (second, "send", "(I)V"),
        ],
        "b/Peer", b_methods, B_COUNT => [
            (last, "sample", "()I"),
        ],
    }

    #[test]
    fn exact_packed_bytes_and_registration_pointers() {
        let bytes = b"La/Owner;\0sample\0()I\0La/Owner;\0send\0(I)V\0Lb/Peer;\0sample\0()I\0";
        assert_eq!(TABLE.magic, *b"DPJNI01\0");
        assert_eq!(TABLE.count, 3);
        assert_eq!(TABLE.size as usize, bytes.len());
        assert_eq!(std::mem::align_of::<Table>(), 4);
        assert_eq!(std::mem::offset_of!(Table, first), 16);
        // Only the initialized byte fields, never the alignment padding after the last row.
        let base = std::ptr::from_ref(&TABLE).cast::<u8>();
        let stored = unsafe { std::slice::from_raw_parts(base.add(16), bytes.len()) };
        assert_eq!(stored, bytes);
        for (method, name, proto) in [
            (&a_methods()[0], c"sample", c"()I"),
            (&a_methods()[1], c"send", c"(I)V"),
            (&b_methods()[0], c"sample", c"()I"),
        ] {
            assert!(!method.function.is_null());
            for (p, field) in [(method.name, name), (method.signature, proto)] {
                assert!(stored.as_ptr_range().contains(&p.cast()));
                assert_eq!(unsafe { CStr::from_ptr(p) }, field);
            }
        }
        // Identical Rust functions can have different addresses in different
        // codegen units. Check the actual JNI signature and behavior instead.
        // SAFETY: these are the three fixed mock callbacks declared above.
        // They neither read the env/class nor retain either pointer.
        unsafe {
            let invoke: extern "system" fn(JniEnv, *mut c_void, i32) =
                std::mem::transmute(a_methods()[1].function);
            invoke(ptr::null_mut(), ptr::null_mut(), 57);
        }
        assert_eq!(SENT.with(Cell::get), 57);
        assert_eq!(sample(&a_methods()[0]), 1);
        assert_eq!(sample(&b_methods()[0]), 2);
    }

    fn sample(method: &NativeMethod) -> i32 {
        if method.function.is_null() {
            return -1;
        }
        // SAFETY: both test owners register a static ()I at slot 0. The
        // mock callee ignores its two object pointers and returns a marker.
        let invoke: extern "system" fn(JniEnv, *mut c_void) -> i32 =
            unsafe { std::mem::transmute(method.function) };
        invoke(ptr::null_mut(), ptr::null_mut())
    }

    std::thread_local! {
        static SENT: Cell<i32> = const { Cell::new(0) };
        static BAD_REGISTRATION: Cell<bool> = const { Cell::new(false) };
        static LOOKUPS: RefCell<Vec<String>> = const { RefCell::new(Vec::new()) };
        static PRESENT: Cell<u8> = const { Cell::new(0) };
    }

    unsafe extern "system" fn find(_: JniEnv, name: *const std::ffi::c_char) -> *mut c_void {
        if name.is_null() || PENDING.get() {
            fault("FindClass contract");
            return ptr::null_mut();
        }
        // SAFETY: FindClass receives a live terminated class name.
        let Ok(name) = (unsafe { CStr::from_ptr(name) }).to_str() else {
            fault("invalid owner name");
            return ptr::null_mut();
        };
        LOOKUPS.with(|l| match l.try_borrow_mut() {
            Ok(mut list) => list.push(name.to_owned()),
            Err(_) => fault("reentrant owner lookup"),
        });
        // The first class exists but has no matching natives. The other owner
        // lives only under the last rename supported by the device porter.
        let present = PRESENT.with(Cell::get);
        let class = match name {
            "a/Owner" => 1,
            "a/Owner$nms1" if present & 1 != 0 => 2,
            "b/Peer$nms8" if present & 2 != 0 => 3,
            _ => 0,
        };
        if class == 0 {
            PENDING.with(|p| p.set(true));
        }
        std::ptr::without_provenance_mut(class)
    }

    unsafe extern "system" fn bind_one(
        _: JniEnv,
        class: *mut c_void,
        methods: *const NativeMethod,
        count: i32,
    ) -> i32 {
        let peer = class.addr() == 3;
        if methods.is_null() || PENDING.with(Cell::get)
            || count != (if peer { 1 } else { 2 })
            // SAFETY: RegisterNatives receives a nonempty mock table. Its
            // first entry has the ()I signature for either class.
            || sample(unsafe { &*methods }) != (if peer { 2 } else { 1 })
        {
            // Keep test failures on the Rust side of the non-unwinding ABI.
            BAD_REGISTRATION.with(|p| p.set(true));
            PENDING.with(|p| p.set(true));
            return -1;
        }
        if class.addr() == 1 {
            PENDING.with(|p| p.set(true));
            return -1;
        }
        bump(3);
        0
    }

    #[test]
    fn renamed_owners_register_independently_after_a_collision() {
        let mut slots = table();
        slots[6] = find as *const c_void;
        slots[215] = bind_one as *const c_void;
        let mut functions = slots.as_ptr();
        let env: JniEnv = &mut functions;
        for present in 0u8..4 {
            let _check = reset();
            LOOKUPS.with(|l| l.borrow_mut().clear());
            BAD_REGISTRATION.with(|p| p.set(false));
            PRESENT.with(|p| p.set(present));
            let result = unsafe {
                let _frame = JniLocalFrameGuard::push(env).unwrap();
                register_bridges(env)
            };
            assert!(!BAD_REGISTRATION.with(Cell::get));
            assert_eq!(result.is_ok(), present != 0);
            let mut expected = vec!["a/Owner".to_string()];
            let last = if present & 1 == 0 { 8 } else { 1 };
            expected.extend((1..=last).map(|i| format!("a/Owner$nms{i}")));
            expected.push("b/Peer".to_string());
            expected.extend((1..=8).map(|i| format!("b/Peer$nms{i}")));
            LOOKUPS.with(|l| assert_eq!(*l.borrow(), expected));
            let registered = present.count_ones();
            assert_eq!(
                LOG.with(Cell::get),
                [expected.len() as u32 - registered, 1, 1, registered]
            );
            assert!(!PENDING.with(Cell::get));
        }
    }
}

#[repr(C)]
struct Fake<T> {
    len: i32,
    data: [T; 64],
}
type FakeBytes = Fake<u8>;

std::thread_local! {
    static ARR_FAIL_LEN: Cell<bool> = const { Cell::new(false) };
    static ARR_FAIL_GET: Cell<bool> = const { Cell::new(false) };
    static ARR_FAIL_SET: Cell<bool> = const { Cell::new(false) };
    static ARR_LOG: Cell<[u32; 3]> = const { Cell::new([0; 3]) };
    static RESULT: Cell<*mut c_void> = const { Cell::new(ptr::null_mut()) };
    static NEW_FAILS: Cell<bool> = const { Cell::new(false) };
    static NEW_SIZE: Cell<i32> = const { Cell::new(-1) };
    static POP_FAILS: Cell<bool> = const { Cell::new(false) };
    static RETURNED: Cell<bool> = const { Cell::new(false) };
}

fn reset_array() -> CallbackCheck {
    let guard = reset();
    ARR_FAIL_LEN.set(false);
    ARR_FAIL_GET.set(false);
    ARR_FAIL_SET.set(false);
    ARR_LOG.set([0; 3]);
    RESULT.set(ptr::null_mut());
    NEW_FAILS.set(false);
    NEW_SIZE.set(-1);
    POP_FAILS.set(false);
    RETURNED.set(false);
    guard
}

fn bump_arr(i: usize) {
    let mut v = ARR_LOG.get();
    if let Some(cell) = v.get_mut(i) {
        *cell = cell.saturating_add(1);
        ARR_LOG.set(v);
    } else {
        fault("unexpected region operation");
    }
}

unsafe extern "system" fn check_exception(_: JniEnv) -> u8 {
    u8::from(PENDING.get())
}

unsafe extern "system" fn bad_get(_: JniEnv, _: *mut c_void, _: i32, _: i32, _: *mut u8) {
    fault("GetBooleanArrayRegion instead of GetByteArrayRegion");
}

unsafe extern "system" fn bad_set(_: JniEnv, _: *mut c_void, _: i32, _: i32, _: *const u8) {
    fault("SetBooleanArrayRegion instead of SetByteArrayRegion");
}

unsafe extern "system" fn allocate(_: JniEnv, size: i32) -> *mut c_void {
    if PENDING.get() || !(0..=64).contains(&size) {
        fault("invalid array allocation");
        return ptr::null_mut();
    }
    NEW_SIZE.set(size);
    if NEW_FAILS.get() {
        PENDING.set(true);
    }
    RESULT.get()
}

unsafe extern "system" fn array_length(_: JniEnv, array: *mut c_void) -> i32 {
    if PENDING.get() || array.is_null() {
        fault("GetArrayLength with pending exception or null array");
        return -1;
    }
    bump_arr(0);
    if ARR_FAIL_LEN.get() {
        PENDING.set(true);
        return -1;
    }
    // SAFETY: all mock arrays start with the same repr(C) length field.
    unsafe { array.cast::<i32>().read() }
}

fn bounds(start: i32, len: i32, capacity: i32) -> Option<core::ops::Range<usize>> {
    let end = start.checked_add(len)?;
    (0 <= start && start <= end && end <= capacity && capacity <= 64)
        .then_some(start as usize..end as usize)
}

unsafe extern "system" fn get_region<T: Copy>(
    _: JniEnv,
    array: *mut c_void,
    start: i32,
    len: i32,
    dst: *mut T,
) {
    if PENDING.get() || array.is_null() || dst.is_null() {
        return fault("GetArrayRegion invalid inputs");
    }
    bump_arr(1);
    if ARR_FAIL_GET.get() {
        PENDING.set(true);
        return;
    }
    // SAFETY: each fixture supplies the exact array type corresponding to its slot.
    let arr = unsafe { &*array.cast::<Fake<T>>() };
    let Some(items) = bounds(start, len, arr.len).and_then(|r| arr.data.get(r)) else {
        return fault("GetArrayRegion outside the input");
    };
    // SAFETY: dst is a distinct caller-provided buffer of len elements.
    unsafe { ptr::copy_nonoverlapping(items.as_ptr(), dst, items.len()) };
}

unsafe extern "system" fn set_region<T: Copy>(
    _: JniEnv,
    array: *mut c_void,
    start: i32,
    len: i32,
    src: *const T,
) {
    if PENDING.get() || array.is_null() || src.is_null() {
        return fault("SetArrayRegion invalid inputs");
    }
    bump_arr(2);
    if ARR_FAIL_SET.get() {
        PENDING.set(true);
        return;
    }
    // SAFETY: the destination fixture stays exclusively owned during the setter.
    let arr = unsafe { &mut *array.cast::<Fake<T>>() };
    let Some(items) = bounds(start, len, arr.len).and_then(|r| arr.data.get_mut(r)) else {
        return fault("SetArrayRegion outside the output");
    };
    // SAFETY: src holds len elements disjoint from the mock array.
    unsafe { ptr::copy_nonoverlapping(src, items.as_mut_ptr(), items.len()) };
}

fn byte_array_table() -> [*const c_void; 229] {
    let mut slots = table();
    slots[171] = array_length as *const c_void;
    slots[176] = allocate as *const c_void;
    slots[199] = bad_get as *const c_void;
    slots[200] = get_region::<u8> as *const c_void;
    slots[207] = bad_set as *const c_void;
    slots[208] = set_region::<u8> as *const c_void;
    slots
}

fn int_array_table() -> [*const c_void; 229] {
    let mut slots = table();
    slots[171] = array_length as *const c_void;
    slots[179] = allocate as *const c_void;
    slots[203] = get_region::<i32> as *const c_void;
    slots[211] = set_region::<i32> as *const c_void;
    slots
}

#[test]
fn byte_array_uses_slots_200_and_208_not_boolean_199_207() {
    let _check = reset_array();
    let slots = byte_array_table();
    let mut functions = slots.as_ptr();
    let env: JniEnv = &mut functions;
    let mut backing = FakeBytes {
        len: 16,
        data: [0; 64],
    };
    backing.data[..4].copy_from_slice(&[0xf1, 0x02, 0x03, 0x04]);
    let arr = (&mut backing as *mut FakeBytes).cast::<c_void>();

    let view = unsafe { ByteArray::open(&env, arr) }.unwrap();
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
    let _check = reset_array();
    let slots = byte_array_table();
    let mut functions = slots.as_ptr();
    let env: JniEnv = &mut functions;
    let mut backing = FakeBytes {
        len: 16,
        data: [0; 64],
    };
    let arr = (&mut backing as *mut FakeBytes).cast::<c_void>();

    PENDING.with(|p| p.set(true));
    assert_eq!(unsafe { ByteArray::open(&env, arr) }.err(), Some(JniError));
    assert!(PENDING.with(Cell::get), "호출자의 기존 보류 예외 보존");
    assert_eq!(LOG.with(Cell::get)[0], 0, "기존 예외는 지우지 않는다");
    assert_eq!(ARR_LOG.with(Cell::get), [0, 0, 0]);

    PENDING.with(|p| p.set(false));
    let view = unsafe { ByteArray::open(&env, arr) }.unwrap();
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
    let _check = reset_array();
    let slots = byte_array_table();
    let mut functions = slots.as_ptr();
    let env: JniEnv = &mut functions;
    let mut backing = FakeBytes {
        len: 16,
        data: [0x5a; 64],
    };
    let arr = (&mut backing as *mut FakeBytes).cast::<c_void>();

    ARR_FAIL_LEN.with(|f| f.set(true));
    assert_eq!(unsafe { ByteArray::open(&env, arr) }.err(), Some(JniError));
    assert!(!PENDING.with(Cell::get));
    assert_eq!(LOG.with(Cell::get)[0], 1);

    ARR_FAIL_LEN.with(|f| f.set(false));
    let view = unsafe { ByteArray::open(&env, arr) }.unwrap();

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
        let _check = reset_array();
        let mut slots = byte_array_table();
        slots[missing] = ptr::null();
        let mut functions = slots.as_ptr();
        let env: JniEnv = &mut functions;
        let mut backing = FakeBytes {
            len: 16,
            data: [0; 64],
        };
        let arr = (&mut backing as *mut FakeBytes).cast::<c_void>();
        assert_eq!(unsafe { ByteArray::open(&env, arr) }.err(), Some(JniError));
        assert_eq!(ARR_LOG.with(Cell::get), [0, 0, 0]);
    }
}

#[test]
fn int_array_uses_jint_width_and_rejects_overflow_before_jni() {
    let _check = reset_array();
    let slots = int_array_table();
    let mut functions = slots.as_ptr();
    let env: JniEnv = &mut functions;
    let mut words = Fake::<i32> {
        len: 4,
        data: [-1; 64],
    };
    let arr = ptr::from_mut(&mut words).cast();
    // SAFETY: the active fixture owns this JNI environment and int[].
    let array = unsafe { IntArray::open(&env, arr) }.unwrap();
    let values = [i32::MIN, 0x05060708, i32::MAX];
    array.write(1, &values).unwrap();
    let mut copy = [MaybeUninit::uninit(); 3];
    assert_eq!(array.read(1, &mut copy).unwrap(), &values);
    assert_eq!(array.read(4, &mut []).unwrap().len(), 0);
    array.write(4, &[]).unwrap();
    for start in [-1, 2, i32::MAX] {
        assert_eq!(array.read(start, &mut copy), Err(JniError));
        assert_eq!(array.write(start, &values), Err(JniError));
    }
    assert_eq!(ARR_LOG.get(), [1, 1, 1]);
    assert_eq!(words.data[0], -1);
    assert_eq!(words.data[4], -1);
}

#[test]
fn result_has_exact_length_and_type_and_pops_once() {
    for n in [0, 1, 3] {
        let _check = reset_array();
        let slots = int_array_table();
        let mut functions = slots.as_ptr();
        let env: JniEnv = &mut functions;
        let mut mock = Fake::<i32> {
            len: n,
            data: [7; 64],
        };
        let destination = ptr::from_mut(&mut mock).cast();
        RESULT.set(destination);
        let words = &[i32::MIN, -56789, i32::MAX][..n as usize];
        // SAFETY: the mock supplies all frame and int[] creation slots.
        let frame = unsafe { JniLocalFrameGuard::push(env) }.unwrap();
        assert_eq!(frame.return_words(words), Ok(destination));
        assert_eq!(NEW_SIZE.get(), n);
        assert_eq!(&mock.data[..n as usize], words);
        assert_eq!(mock.data[n as usize], 7);
        assert!(RETURNED.get());
        assert_eq!(ARR_LOG.get(), [0, 0, u32::from(n > 0)]);
        assert_eq!(LOG.get(), [0, 1, 1, 0]);
        assert!(!PENDING.get());
    }
}

#[test]
fn no_partial_result_when_new_copy_or_pop_fails() {
    for failed in [
        "none",
        "new",
        "null",
        "set",
        "pop",
        "preexisting",
        "no-new-slot",
        "no-set-slot",
    ] {
        let _check = reset_array();
        let mut slots = byte_array_table();
        if failed == "no-new-slot" {
            slots[176] = ptr::null();
        }
        if failed == "no-set-slot" {
            slots[208] = ptr::null();
        }
        let mut functions = slots.as_ptr();
        let env: JniEnv = &mut functions;
        let mut mock = FakeBytes {
            len: 3,
            data: [0x5a; 64],
        };
        let destination = ptr::from_mut(&mut mock).cast();
        if failed != "null" {
            RESULT.set(destination);
        }
        // SAFETY: slots and destination are local and live through return_bytes.
        let frame = unsafe { JniLocalFrameGuard::push(env) }.unwrap();
        PENDING.set(failed == "preexisting");
        NEW_FAILS.set(failed == "new"); // even a non-null provisional array must be discarded
        ARR_FAIL_SET.set(failed == "set");
        POP_FAILS.set(failed == "pop");
        let result = frame.return_bytes(&[0, 0xf1, 0xff]);
        if failed == "none" {
            assert_eq!(result, Ok(destination));
            assert_eq!(&mock.data[..4], &[0, 0xf1, 0xff, 0x5a]);
        } else {
            assert_eq!(result, Err(JniError), "{failed}");
        }
        assert_eq!(RETURNED.get(), matches!(failed, "none" | "pop"), "{failed}");
        assert_eq!(PENDING.get(), failed == "preexisting", "{failed}");
        assert_eq!(
            LOG.get(),
            [u32::from(matches!(failed, "new" | "set" | "pop")), 1, 1, 0],
            "{failed}"
        );
        assert_eq!(
            ARR_LOG.get(),
            [0, 0, u32::from(matches!(failed, "none" | "set" | "pop"))],
            "{failed}"
        );
    }
}

#[test]
fn missing_exception_check_and_preexisting_registration_error_are_preserved() {
    let _check = reset();
    let mut slots = table();
    slots[228] = ptr::null();
    let mut functions = slots.as_ptr();
    let env: JniEnv = &mut functions;
    // SAFETY: deliberately missing function pointers live in a full table.
    assert!(unsafe { JniLocalFrameGuard::push(env) }.is_err());
    assert_eq!(LOG.get(), [0; 4]);
    let slots = table();
    let mut functions = slots.as_ptr();
    let env: JniEnv = &mut functions;
    let mut object = 1;
    PENDING.set(true);
    // SAFETY: the registration callback is a test double that never calls a supplied method.
    let result =
        unsafe { register_natives(env, ptr::from_mut(&mut object).cast(), &[sample_method()]) };
    assert_eq!(result, Err(JniError));
    assert!(PENDING.get());
    assert_eq!(LOG.get(), [0; 4]);
}

mod attachment {
    use super::*;
    use d_kitkat_rt::jni::{get_env, JavaVm, ThreadEnv, JNI_VERSION_1_6};

    std::thread_local! {
        static STATUS: Cell<i32> = const { Cell::new(0) };
        static ATTACH_RC: Cell<i32> = const { Cell::new(0) };
        static ENV: Cell<JniEnv> = const { Cell::new(ptr::null_mut()) };
        static ATTACH: Cell<u32> = const { Cell::new(0) };
        static DETACH: Cell<u32> = const { Cell::new(0) };
    }

    unsafe extern "system" fn get(_: JavaVm, out: *mut JniEnv, version: i32) -> i32 {
        if out.is_null() || version != JNI_VERSION_1_6 {
            fault("invalid GetEnv");
            return -1;
        }
        // SAFETY: getter receives writable storage for exactly one JNI environment.
        unsafe { out.write(ENV.get()) };
        STATUS.get()
    }

    unsafe extern "system" fn attach(_: JavaVm, out: *mut JniEnv, args: *mut c_void) -> i32 {
        if out.is_null() || !args.is_null() || STATUS.get() != -2 {
            fault("attaching without JNI_EDETACHED");
            return -1;
        }
        ATTACH.set(ATTACH.get().saturating_add(1));
        // SAFETY: AttachCurrentThread uses an exclusive out pointer.
        unsafe { out.write(ENV.get()) };
        ATTACH_RC.get()
    }

    unsafe extern "system" fn detach(_: JavaVm) -> i32 {
        DETACH.set(DETACH.get().saturating_add(1));
        0
    }

    #[test]
    fn detach_exactly_our_own_successful_attachment() {
        let _check = reset();
        let slots = table();
        let mut functions = slots.as_ptr();
        let env: JniEnv = &mut functions;
        for (status, missing, attach_rc, null, ok, attach_count, detach_count) in [
            (0, 0, 0, false, true, 0, 0),
            (0, 5, 0, false, true, 0, 0),
            (0, 0, 0, true, false, 0, 0),
            (-2, 0, 0, false, true, 1, 1),
            (-2, 0, -1, false, false, 1, 0),
            (-2, 0, 0, true, false, 1, 1),
            (-2, 4, 0, false, false, 0, 0),
            (-2, 5, 0, false, false, 0, 0),
            (-2, 6, 0, false, false, 0, 0),
            (-3, 0, 0, false, false, 0, 0),
        ] {
            let mut vm_slots = [ptr::null(); 7];
            vm_slots[4] = attach as *const c_void;
            vm_slots[5] = detach as *const c_void;
            vm_slots[6] = get as *const c_void;
            vm_slots[missing] = ptr::null();
            let mut table = vm_slots.as_ptr();
            let vm: JavaVm = &mut table;
            STATUS.set(status);
            ENV.set(if null { ptr::null_mut() } else { env });
            ATTACH_RC.set(attach_rc);
            ATTACH.set(0);
            DETACH.set(0);
            // SAFETY: both typed tables and their backing storage live through drop.
            assert_eq!(unsafe { get_env(vm) }.is_ok(), status == 0 && !null);
            assert_eq!(ATTACH.get(), 0);
            // SAFETY: the mock operates on this test thread only.
            let thread = unsafe { ThreadEnv::current(vm) };
            assert_eq!(thread.is_some(), ok);
            if let Some(owned) = thread {
                assert_eq!(owned.env(), env);
                assert_eq!(DETACH.get(), 0);
            }
            assert_eq!((ATTACH.get(), DETACH.get()), (attach_count, detach_count));
        }
    }
}
