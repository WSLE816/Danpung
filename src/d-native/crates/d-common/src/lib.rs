// SPDX-License-Identifier: GPL-3.0-or-later
#![no_std]
#![cfg_attr(
    not(test),
    deny(unsafe_op_in_unsafe_fn, clippy::undocumented_unsafe_blocks)
)]
/// danpung_contract.toml에서 생성한 설정·공조 통신·CarPlay 계약 상수.
pub mod contract_generated;
pub mod aa_view;
pub mod firmware;
mod hash;
pub mod hub;
pub mod iap2_gate;
pub mod lane_signal;
pub mod pp_delete;
pub mod screen;
pub mod voice;

/// Exact names from the AP discovery contract. Hardware and hostapd
/// ownership are checked separately. Only explicitly listed prefixes
/// accept a suffix of one to three ASCII digits.
pub fn wireless_iface(name: &[u8]) -> bool {
    // Match bytes in place. Neither Android text codecs nor libc are
    // needed when the same predicate runs in the no_std wireless DSO.
    let tail = match name {
        [b't', b'e', b't', b'h', b'e', b'r'] | [b'd', b'l', b'3', b'a', b'p', b'0'] => return true,
        [b'w', b'l', b'a', b'n', rest @ ..]
        | [b'r', b't', b'w', b'l', b'a', b'n', rest @ ..]
        | [b'a', b'p', rest @ ..]
        | [b'u', b'a', b'p', rest @ ..]
        | [b's', b'o', b'f', b't', b'a', b'p', rest @ ..]
        | [b'r', b'a', rest @ ..]
        | [b'a', b't', b'h', rest @ ..] => rest,
        _ => return false,
    };
    (1..=3).contains(&tail.len()) && tail.iter().all(u8::is_ascii_digit)
}

pub use hash::{crc32, sha256, Sha256Blocks};

/// Developer recording only. One numeric AA observation per short-lived local connection.
pub const TBT_OBSERVER: &[u8] = b"danpung.tbt.shadow.v1";
pub const TBT_SAMPLE_BYTES: usize = 104;

/// Single-shot primary turn transfer. A request is never sent until READY.
pub const TBT_PRIMARY: &str = "danpung.tbt.primary.v1";
pub const TBT_READY: [u8; 4] = *b"DTR1";
pub const TBT_REQUEST: [u8; 4] = *b"DTP1";
pub const TBT_FRAME_BYTES: usize = 40;
/// DCore discarded the entire stale frame before touching the OEM bridge.
/// No local replay, success receipt, or post-submission cooldown is warranted.
pub const TBT_SUPERSEDED: u8 = 4;

/// One build flag for the initial wireless transport and its diagnostic.
/// The mirrored legacy property is never a fallback source of policy.
pub const CP_STABILITY: bool = matches!(
    contract_generated::settings::CP_STABILITY
        .default
        .as_bytes(),
    b"on"
);

/// Immutable, explicitly confirmed model/firmware pairs. Used by the wireless
/// CarPlay transport and developer controls. A generic install match is not
/// evidence that a particular vehicle is the current projection owner.
pub fn projection_vehicle(product: &[u8], target: &[u8], onebin: &[u8]) -> bool {
    // DLanes also uses this table. Slice equality on the ARM freestanding
    // target can introduce an external libc memcmp import.
    fn same(a: &[u8], b: &[u8]) -> bool {
        a.len() == b.len() && a.iter().zip(b).all(|(x, y)| x == y)
    }
    fn without_suffix<'a>(s: &'a [u8], suffix: &[u8]) -> Option<&'a [u8]> {
        let (prefix, end) = s.split_at_checked(s.len().checked_sub(suffix.len())?)?;
        same(end, suffix).then_some(prefix)
    }
    let (prefix, v040) = if let Some(s) = without_suffix(product, b".V039.001.260902") {
        (s, false)
    } else if let Some(s) = without_suffix(product, b".V040.001.261103") {
        (s, true)
    } else {
        return false;
    };
    let Some(head) =
        without_suffix(prefix, b".KOR.0000").or_else(|| without_suffix(prefix, b".KOR.S5W_M"))
    else {
        return false;
    };
    fn model(value: &[u8]) -> &[u8] {
        const ROOT: &[u8] = b"/system/onebin/";
        if let Some((root, path)) = value.split_at_checked(ROOT.len()) {
            if same(root, ROOT) {
                return path.strip_suffix(b"/").unwrap_or(path);
            }
        }
        value
    }
    let active = model(if target.is_empty() { onebin } else { target });
    if !onebin.is_empty() && !same(model(onebin), active) {
        return false;
    }
    if same(head, b"NEEV") || same(head, b"ECOHMC") {
        same(active, b"neev_kr")
    } else if same(head, b"CEEV") || same(head, b"ECOHMCSE") {
        same(active, b"ceev_kr")
    } else if same(head, b"CVEV") || same(head, b"ECOKMC") {
        v040 && same(active, b"cvev_kr")
    } else if same(head, b"AX1") {
        same(active, b"ax1_kr")
    } else if same(head, b"NX4") {
        same(active, b"nx4_kr")
    } else {
        same(head, b"HYUNDAI") && (same(active, b"ax1_kr") || same(active, b"nx4_kr"))
    }
}

fn equals(a: &[u8], b: &[u8]) -> bool {
    a.len() == b.len() && a.iter().zip(b).all(|(x, y)| x == y)
}

// The strict projection table requires an active model for all actions.
// Passive display is also permitted on these direct builds without one.
// Never infer an active model for a shared image, a switch or a control.
pub fn passive_projection_display(words: &[i32]) -> Option<i32> {
    let [product_len, target_len, text @ ..] = words else {
        return None;
    };
    let mut buf = [0u8; 91];
    let bytes = buf.get_mut(..text.len())?;
    for (dest, &ch) in bytes.iter_mut().zip(text) {
        *dest = u8::try_from(ch).ok()?;
    }
    let (product, rest) = bytes.split_at_checked(usize::try_from(*product_len).ok()?)?;
    let (target, onebin) = rest.split_at_checked(usize::try_from(*target_len).ok()?)?;
    let direct = target.is_empty() && onebin.is_empty();
    let target = if direct {
        let (head, build) = product.split_at_checked(product.iter().position(|&c| c == b'.')?)?;
        match head {
            b"AX1" => b"ax1_kr".as_slice(),
            b"NEEV" => b"neev_kr",
            b"NX4" => b"nx4_kr",
            b"CEEV"
                if equals(build, b".KOR.0000.V039.001.260902")
                    || equals(build, b".KOR.S5W_M.V039.001.260902") =>
            {
                b"ceev_kr"
            }
            _ => return Some(0),
        }
    } else {
        target
    };
    if !projection_vehicle(product, target, onebin) {
        return Some(0);
    }
    let active = if target.is_empty() { onebin } else { target };
    let ax1 = equals(active, b"ax1_kr")
        || equals(active, b"/system/onebin/ax1_kr")
        || equals(active, b"/system/onebin/ax1_kr/");
    Some(if ax1 { 2 } else { 1 })
}

use core::{
    ptr,
    sync::atomic::{compiler_fence, Ordering},
};

#[repr(i32)]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ExitCode {
    Ok = 0,
    Invalid = 2,
    WriteFailed = 74,
    Delegate = 75,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Error {
    Invalid,
    WriteFailed,
    Unavailable,
}
impl From<Error> for ExitCode {
    fn from(e: Error) -> Self {
        match e {
            Error::Invalid => Self::Invalid,
            Error::WriteFailed => Self::WriteFailed,
            Error::Unavailable => Self::Delegate,
        }
    }
}

/// 제어 문자·경로 구분자·공백 없이 한 토큰으로 기록할 수 있는 ASCII 이름.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Safe<'a>(&'a str);
impl<'a> Safe<'a> {
    pub fn new(value: &'a str) -> Result<Self, Error> {
        if value.is_empty()
            || !value
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'.' | b'_' | b'-'))
        {
            return Err(Error::Invalid);
        }
        Ok(Self(value))
    }
    pub fn as_str(self) -> &'a str {
        self.0
    }
}
pub fn zeroize(bytes: &mut [u8]) {
    for byte in bytes {
        // SAFETY: each volatile write targets exactly one exclusively borrowed byte.
        unsafe { ptr::write_volatile(byte, 0) }
    }
    compiler_fence(Ordering::SeqCst);
}
