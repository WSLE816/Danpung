// SPDX-License-Identifier: GPL-3.0-or-later
#![no_std]
#![cfg_attr(not(test), deny(unsafe_op_in_unsafe_fn, clippy::undocumented_unsafe_blocks))]
#![allow(non_snake_case)]

#[cfg(target_os = "android")]
mod android {
    use core::ffi::{c_void, CStr};
    use d_kitkat_rt::guest;

    #[no_mangle]
    pub extern "C" fn dp_check_alloc() -> i32 {
        guest::alloc_check()
    }

    #[no_mangle]
    pub unsafe extern "C" fn dp_check_jni(
        env: *mut *const *const c_void,
        class: *mut c_void,
    ) -> i32 {
        // SAFETY: this guest probe receives a matched class and JNI table.
        unsafe { guest::jni_check(env, class) }
    }

    #[no_mangle]
    pub extern "C" fn dp_check_maps() -> i32 {
        if !d_kitkat_rt::binding::rehearse_maps_read() {
            return 20;
        }
        let snapshot = d_kitkat_rt::SeqLock::new([0u32; 2]);
        let words = [0x4450_5242, d_kitkat_rt::abi_generated::D_MICRO_ABI_VERSION];
        if !snapshot.try_publish(words) || snapshot.try_read() != Some(words) {
            return 21;
        }
        guest::maps_check()
    }

    #[no_mangle]
    pub unsafe extern "C" fn dp_check_jni_oom(env: *mut *const *const c_void) -> i32 {
        // SAFETY: the host provides the failure-injecting VM table for this call.
        unsafe { guest::jni_oom_check(env) }
    }

    /// dep_lib·dep_syms가 null이 아니면 BoundModule의 DT_NEEDED 폐포 해석도 대조한다.
    /// dep_syms는 null로 끝나는 심볼 이름 배열이며 최대 8개를 본다.
    #[no_mangle]
    pub unsafe extern "C" fn dp_check_bind(
        name: *const i8,
        sym: *const i8,
        ctx: u32,
        dep_lib: *const i8,
        dep_syms: *const *const i8,
    ) -> i32 {
        if name.is_null() || sym.is_null() || !dep_syms.is_aligned() {
            return 2;
        }
        // SAFETY: the fixture supplies terminated names and either a null or
        // a terminated pointer list. It pins the module and its context.
        unsafe {
            let mut names: [&CStr; 8] = [c""; 8];
            let mut count = 0usize;
            if !dep_syms.is_null() {
                for slot in names.iter_mut() {
                    let p = dep_syms.add(count).read();
                    if p.is_null() {
                        break;
                    }
                    *slot = CStr::from_ptr(p.cast());
                    count = count.wrapping_add(1);
                }
            }
            let dep = match (dep_lib.is_null(), names.get(..count)) {
                (false, Some(syms)) if !syms.is_empty() => {
                    Some((CStr::from_ptr(dep_lib.cast()), syms))
                }
                _ => None,
            };
            guest::bind_check(
                CStr::from_ptr(name.cast()),
                CStr::from_ptr(sym.cast()),
                1,
                0x1234,
                ctx,
                dep,
            )
        }
    }
}

#[cfg(not(target_os = "android"))]
extern crate std;
