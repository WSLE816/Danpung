// SPDX-License-Identifier: GPL-3.0-or-later
//! Shared, bounded local IPC for the projection processes. Each library owns its
//! own descriptors. No process, worker, cache or retry timer is started here.
#![no_std]

#[cfg(test)]
extern crate std;

#[cfg(any(target_os = "linux", target_os = "android"))]
pub mod local;
pub mod tbt;
