// SPDX-License-Identifier: GPL-3.0-or-later
mod domain;
#[cfg(target_os = "linux")]
pub(crate) mod identity;
#[cfg(target_os = "linux")]
pub(crate) mod platform;
#[cfg(target_os = "linux")]
mod server;
#[cfg(target_os = "linux")]
mod storage;
#[cfg(target_os = "linux")]
pub(crate) mod primary;
#[cfg(target_os = "linux")]
pub(crate) mod tbt_wire;

#[cfg(target_os = "linux")]
pub(crate) use platform::install_signals;

#[cfg(target_os = "linux")]
pub(crate) fn run(args: &[String]) -> i32 {
    if !args.is_empty() {
        return 64;
    }
    match server::serve() {
        Ok(()) => 0,
        Err(e) => {
            diagnostic!("DClimate: {e}");
            1
        }
    }
}
