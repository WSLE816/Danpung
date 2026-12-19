// SPDX-License-Identifier: GPL-3.0-or-later
#![no_std]
#![cfg_attr(not(test), deny(unsafe_op_in_unsafe_fn, clippy::undocumented_unsafe_blocks))]
#![allow(non_snake_case)]

#[cfg(not(target_os = "android"))]
extern crate std;

#[no_mangle]
pub extern "C" fn d_probe_abi() -> u32 {
    d_kitkat_rt::abi_generated::D_MICRO_ABI_VERSION
}

/// 0은 maps 판독과 시퀀스 게시·판독 모두 성공, 1과 2는 각 단계의 실패다.
#[cfg(target_os = "android")]
#[no_mangle]
pub extern "C" fn d_probe_rehearse() -> i32 {
    if !d_kitkat_rt::binding::rehearse_maps_read() {
        return 1;
    }
    let snapshot = d_kitkat_rt::SeqLock::new([0u32; 2]);
    let words = [0x4450_5242, d_probe_abi()];
    if snapshot.try_publish(words) && snapshot.try_read() == Some(words) {
        0
    } else {
        2
    }
}
