// SPDX-License-Identifier: GPL-3.0-or-later
#![no_std]
#![cfg_attr(
    not(test),
    deny(unsafe_op_in_unsafe_fn, clippy::undocumented_unsafe_blocks)
)]

#[cfg(test)]
extern crate std;

pub mod abi_generated;
// 순수 해석 계층은 호스트 단위 시험에서도 컴파일한다. dl*/open 호출은 Android 전용이다.
#[cfg(any(target_os = "android", test))]
pub mod binding;
pub mod containers;
pub mod digits;
pub mod log_level;
pub mod map_observation;
pub mod numeric_line;
#[cfg(feature = "guest-check")]
pub mod guest;
pub mod jni;
pub mod sync;
pub mod words;

pub use containers::{AllocErr, FallibleBox, FallibleVec, FixedVec};
pub use sync::{DiagRing, MultiChannelRing, MultiReader, SeqLock, SeqValue, SpscRing};

#[cfg(all(target_os = "android", not(test)))]
#[panic_handler]
fn panic(_: &core::panic::PanicInfo<'_>) -> ! {
    extern "C" {
        fn d_unreachable_panic() -> !;
    }
    // SAFETY: this deliberately undefined diverging symbol forces a link
    // failure if the optimized shipping DSO contains a reachable panic path.
    unsafe { d_unreachable_panic() }
}
