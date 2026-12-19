// SPDX-License-Identifier: GPL-3.0-or-later
//! G-ELF5 전용. 출고 크레이트는 guest-check 기능을 켜지 않는다.
use crate::{
    jni::{register_natives, JniEnv, JniLocalFrameGuard, NativeMethod},
    FallibleVec,
};
use core::{
    ffi::c_void,
    mem::{align_of, size_of},
};

fn check_align<T: Copy + Eq>(first: T, second: T) -> i32 {
    let Ok(mut v) = FallibleVec::try_with_capacity(1) else {
        return 30;
    };
    if v.try_push(first).is_err() {
        return 30;
    }
    let initial = v.as_ptr();
    if !(initial as usize).is_multiple_of(align_of::<T>())
        || v.try_push(second).is_err()
        || initial == v.as_ptr()
        || !(v.as_ptr() as usize).is_multiple_of(align_of::<T>())
        || v.as_slice() != [first, second]
    {
        return 31;
    }
    let grown = v.as_ptr();
    if v.pop() != Some(second)
        || v.try_shrink_to_fit().is_err()
        || grown == v.as_ptr()
        || !(v.as_ptr() as usize).is_multiple_of(align_of::<T>())
    {
        return 32;
    }
    let prior = v.as_ptr();
    // ARM32에서 표현 가능한 실제 요청. 오버플로 경로와 강제 OOM을 구분한다.
    let Some(huge) = (isize::MAX as usize).checked_div(size_of::<T>()) else {
        return 33;
    };
    if v.try_set_capacity(huge).is_ok() {
        return 35;
    }
    if prior != v.as_ptr() || v.capacity() != 1 || v.as_slice() != [first] {
        return 36;
    }
    0
}
pub fn alloc_check() -> i32 {
    macro_rules! sample {
        ($align:literal) => {{
            #[repr(align($align))]
            #[derive(Clone, Copy, PartialEq, Eq)]
            struct Value(u32);
            let rc = check_align(Value(0x12345678), Value(0x90abcdef));
            if rc != 0 {
                return rc;
            }
        }};
    }
    sample!(8);
    sample!(16);
    sample!(32);
    sample!(64);
    sample!(128);
    sample!(256);
    sample!(512);
    sample!(1024);
    sample!(2048);
    sample!(4096);
    0
}
unsafe extern "system" fn probe(_env: JniEnv, _class: *mut c_void) -> i32 {
    97
}
/// # Safety
/// 실제 JNI 함수표 또는 동일 호출 규약의 게스트 모의 함수표가 필요하다.
pub unsafe fn jni_check(env: JniEnv, class: *mut c_void) -> i32 {
    // SAFETY: the KitKat test supplies its current JNI function table.
    let Ok(_frame) = (unsafe { JniLocalFrameGuard::push(env) }) else {
        return 41;
    };
    let method = NativeMethod {
        name: c"probe".as_ptr(),
        signature: c"()I".as_ptr(),
        function: probe as *mut c_void,
    };
    // SAFETY: class is local to the current frame. Probe has exactly the declared ()I ABI.
    if unsafe { register_natives(env, class, &[method]) }.is_err() {
        return 42;
    }
    0
}
/// PushLocalFrame 실패(보류 OutOfMemoryError) 시 ExceptionClear(슬롯 17) 후 거부하는지 검사한다.
///
/// # Safety
/// 실패하도록 설정된 게스트 모의 함수표가 필요하다.
pub unsafe fn jni_oom_check(env: JniEnv) -> i32 {
    // SAFETY: use the test VM thread that simulates the pending OOM.
    match unsafe { JniLocalFrameGuard::push(env) } {
        Ok(_) => 43,
        Err(_) => 0,
    }
}
#[cfg(target_os = "android")]
/// 실물 KitKat 링커에서 바인딩과 [`crate::binding::BoundModule`] 계약을 검사한다.
/// dep가 있으면 대상 모듈의 DT_NEEDED 폐포 심볼(예: CFLite)마다 직접 `dlopen`한 결과와 같아야 한다.
///
/// # Safety
/// bind_with_table의 모듈 수명 및 ctx 전제조건이 적용된다.
pub unsafe fn bind_check(
    name: &core::ffi::CStr,
    symbol: &core::ffi::CStr,
    target: u32,
    build: u64,
    ctx: u32,
    dep: Option<(&core::ffi::CStr, &[&core::ffi::CStr])>,
) -> i32 {
    use crate::binding::{bind_with_table, BindStatus, BoundModule};
    use core::ffi::{c_char, c_int};
    extern "C" {
        fn dlopen(name: *const c_char, flags: c_int) -> *mut c_void;
        fn dlsym(handle: *mut c_void, name: *const c_char) -> *mut c_void;
        fn dlclose(handle: *mut c_void) -> c_int;
    }
    if ctx == 0 || !ctx.is_multiple_of(4) {
        return 2;
    }
    let mut contract = true;
    let prepare = |module: &BoundModule<'_>| {
        let own = module.symbol(symbol) as usize;
        contract = own != 0
            && own & !1 >= module.load_bias()
            && !module.handle().is_null()
            && module.symbol(c"dp_absent_symbol").is_null()
            && module.table_words::<2>() == Some(&[2, 1]);
        if let Some((lib, syms)) = dep {
            contract = contract && !syms.is_empty();
            for sym in syms {
                // SAFETY: lib is terminated. This probe owns the temporary handle.
                let handle = unsafe { dlopen(lib.as_ptr(), 0) };
                let direct = if handle.is_null() {
                    core::ptr::null_mut()
                } else {
                    // SAFETY: lookup before closing this handle. The comparison uses
                    // only its numeric result and the module holds its own reference.
                    let found = unsafe {
                        let address = dlsym(handle, sym.as_ptr());
                        dlclose(handle);
                        address
                    };
                    found
                };
                contract =
                    contract && !direct.is_null() && module.symbol(sym) == direct.cast_const();
            }
        }
        contract.then_some(ctx)
    };
    // SAFETY: the fixture pins the module and its four-byte-aligned context.
    match unsafe { bind_with_table(name, symbol, target, build, prepare) } {
        BindStatus::Bound => 0,
        BindStatus::Deferred => 1,
        BindStatus::Rejected if !contract => 3,
        BindStatus::Rejected => 2,
    }
}

/// 조각 반복으로 maps 원문을 만들고 지정 주기마다 EINTR을 끼워 넣는 게시 공급자.
#[cfg(target_os = "android")]
struct Pieces<'a> {
    parts: &'a [(&'a [u8], usize)],
    part: usize,
    rep: usize,
    off: usize,
    calls: u32,
    eintr_every: u32,
    chunk: usize,
}
#[cfg(target_os = "android")]
impl<'a> Pieces<'a> {
    fn new(parts: &'a [(&'a [u8], usize)], eintr_every: u32) -> Self {
        Self {
            parts,
            part: 0,
            rep: 0,
            off: 0,
            calls: 0,
            eintr_every,
            chunk: 7,
        }
    }
}
#[cfg(target_os = "android")]
impl crate::binding::MapsSource for Pieces<'_> {
    fn fill(&mut self, buf: &mut [u8]) -> crate::binding::Chunk {
        self.calls = self.calls.wrapping_add(1);
        if self.eintr_every != 0 && self.calls.is_multiple_of(self.eintr_every) {
            return crate::binding::Chunk::Interrupted;
        }
        let limit = self.chunk.min(buf.len());
        let mut n = 0usize;
        while n < limit {
            let Some(&(bytes, reps)) = self.parts.get(self.part) else {
                break;
            };
            if self.rep >= reps {
                self.part = self.part.wrapping_add(1);
                self.rep = 0;
                self.off = 0;
                continue;
            }
            let Some(&b) = bytes.get(self.off) else {
                self.rep = self.rep.wrapping_add(1);
                self.off = 0;
                continue;
            };
            let Some(slot) = buf.get_mut(n) else {
                break;
            };
            *slot = b;
            n = n.wrapping_add(1);
            self.off = self.off.wrapping_add(1);
        }
        crate::binding::Chunk::Data(n)
    }
}
/// ARM 실기 코드 경로에서 maps 판독기의 EINTR 재시도와 4352 B 초과 줄 건너뛰기를 검사한다.
/// 실제 /proc/self/maps 줄은 PATH_MAX 때문에 4352 B를 넘지 못하므로 공급자를 주입한다.
#[cfg(target_os = "android")]
pub fn maps_check() -> i32 {
    use crate::binding::scan;
    const VALID: &[u8] = b"00010000-00011000 r--p 00000000 1f:03 9 /system/lib/libx.so\n";
    const LONG: &[u8] = b"00020000-00021000 r--p 00000000 1f:03 9 /";
    let count = |parts: &[(&[u8], usize)], eintr: u32| {
        let mut seen = 0u32;
        scan(Pieces::new(parts, eintr), |_, path| {
            if path != b"/system/lib/libx.so" {
                return None;
            }
            seen = seen.wrapping_add(1);
            Some(())
        })
        .map(|()| seen)
    };
    let skipped = [
        (VALID, 1),
        (LONG, 1),
        (b"a".as_slice(), 5000),
        (b"\n".as_slice(), 1),
        (VALID, 2),
    ];
    if count(&skipped, 3) != Some(3) {
        return 61;
    }
    if count(&skipped, 0) != Some(3) {
        return 62;
    }
    // 끝없는 EINTR은 상한 뒤 거부한다.
    if count(&[(VALID, 1)], 1).is_some() {
        return 63;
    }
    // 건너뛰던 긴 줄 안에서 EOF가 나면 잘린 판독으로 거부한다.
    if count(&[(VALID, 1), (LONG, 1), (b"a".as_slice(), 5000)], 2).is_some() {
        return 64;
    }
    syscall_check()
}

#[cfg(target_os = "android")]
mod flaky {
    //! 실제 `/proc/self/maps` open/read를 감싸 Bionic errno로 EINTR 등을 내는 시스템 호출.
    use crate::binding::os;
    use core::{
        ffi::c_int,
        sync::atomic::{AtomicI32, AtomicU32, Ordering},
    };
    pub(super) static OPEN_FAILS: AtomicU32 = AtomicU32::new(0);
    pub(super) static OPEN_ERRNO: AtomicI32 = AtomicI32::new(0);
    pub(super) static READ_ERRNO: AtomicI32 = AtomicI32::new(0);
    pub(super) static READS: AtomicU32 = AtomicU32::new(0);
    pub(super) static FAILED_READS: AtomicU32 = AtomicU32::new(0);
    pub(super) unsafe fn open() -> c_int {
        let fail = OPEN_FAILS
            .fetch_update(Ordering::Relaxed, Ordering::Relaxed, |n| n.checked_sub(1))
            .is_ok();
        if fail {
            // SAFETY: update only this probe thread’s Bionic errno.
            unsafe { *os::__errno() = OPEN_ERRNO.load(Ordering::Relaxed) };
            return -1;
        }
        // SAFETY: the probe caller takes sole ownership of a successful open.
        unsafe { os::open_maps() }
    }
    /// 짝수 번째 호출은 errno를 남기고 -1, 나머지는 97 B 이하로 실제 read.
    pub(super) unsafe fn read(fd: c_int, data: *mut u8, len: usize) -> isize {
        let n = READS.fetch_add(1, Ordering::Relaxed).wrapping_add(1);
        if n.is_multiple_of(2) {
            FAILED_READS.fetch_add(1, Ordering::Relaxed);
            // SAFETY: update only this probe thread’s Bionic errno.
            unsafe { *os::__errno() = READ_ERRNO.load(Ordering::Relaxed) };
            return -1;
        }
        // SAFETY: the reader lent len writable bytes. Further limit the short read.
        unsafe { os::read_fd(fd, data, len.min(97)) }
    }
}

/// 실제 maps 판독 경로(`ProcMaps::open_with` → `open_retrying`, `fill` → `read` 음수 반환 →
/// Bionic `__errno()` → `read_chunk`)에서 EINTR 재시도와 그 밖의 errno 거부를 검사한다(65..70).
#[cfg(target_os = "android")]
fn syscall_check() -> i32 {
    use crate::binding::{os, scan};
    use core::sync::atomic::Ordering::Relaxed;
    let census = |maps: Option<os::ProcMaps>| {
        let (mut lines, mut guest) = (0u32, 0u32);
        scan(maps?, |_, path| {
            lines = lines.wrapping_add(1);
            if crate::binding::basename(path) == b"libDGuest.so" {
                guest = guest.wrapping_add(1);
            }
            Some(())
        })
        .map(|()| (lines, guest))
    };
    let sys = os::Sys {
        open: flaky::open,
        read: flaky::read,
    };
    let Some(baseline) = census(os::ProcMaps::open()) else {
        return 65;
    };
    if baseline.1 == 0 {
        return 65;
    }
    flaky::OPEN_FAILS.store(2, Relaxed);
    flaky::OPEN_ERRNO.store(4, Relaxed);
    flaky::READ_ERRNO.store(4, Relaxed);
    let interrupted = census(os::ProcMaps::open_with(sys));
    if interrupted != Some(baseline)
        || flaky::OPEN_FAILS.load(Relaxed) != 0
        || flaky::FAILED_READS.load(Relaxed) == 0
    {
        return 66;
    }
    // EINTR가 아닌 read 오류(EIO)는 판독 실패다.
    flaky::READ_ERRNO.store(5, Relaxed);
    if census(os::ProcMaps::open_with(sys)).is_some() {
        return 67;
    }
    // EINTR가 아닌 open 오류(EACCES)는 재시도하지 않는다.
    flaky::OPEN_FAILS.store(2, Relaxed);
    flaky::OPEN_ERRNO.store(13, Relaxed);
    if os::ProcMaps::open_with(sys).is_some() || flaky::OPEN_FAILS.load(Relaxed) != 1 {
        return 68;
    }
    // 끝없는 open EINTR은 상한 뒤 거부한다.
    flaky::OPEN_FAILS.store(u32::MAX, Relaxed);
    flaky::OPEN_ERRNO.store(4, Relaxed);
    let endless = os::ProcMaps::open_with(sys).is_some();
    let used = u32::MAX.wrapping_sub(flaky::OPEN_FAILS.swap(0, Relaxed));
    if endless || used != crate::binding::MAX_EINTR.wrapping_add(1) {
        return 69;
    }
    0
}
