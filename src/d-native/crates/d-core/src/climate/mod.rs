// SPDX-License-Identifier: GPL-3.0-or-later
mod domain;
#[cfg(any(target_os = "linux", test))]
const REPORT_MAX: usize = 2048;
#[cfg(target_os = "linux")]
pub(crate) mod identity;
#[cfg(target_os = "linux")]
pub(crate) mod platform;
#[cfg(target_os = "linux")]
mod server;
#[cfg(target_os = "linux")]
pub(crate) fn diagnostic() -> String {
    let mut text = server::diagnostic();
    if let Some(views) = crate::hub::button_report() {
        let (aa, cp) = crate::ctl::saved_rails();
        domain::buttons::explain(&mut text, &views, &aa, &cp);
    }
    text
}
#[cfg(target_os = "linux")]
pub(crate) use storage::alog;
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
