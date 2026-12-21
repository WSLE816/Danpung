// SPDX-License-Identifier: GPL-3.0-or-later
#![no_std]
#![cfg_attr(not(test), deny(unsafe_op_in_unsafe_fn, clippy::undocumented_unsafe_blocks))]
/// danpung_contract.toml에서 생성한 설정·공조 통신·CarPlay 계약 상수.
pub mod contract_generated;
pub mod firmware;
pub mod hub;
mod hash;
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
pub const CP_STABILITY: bool =
    matches!(contract_generated::settings::CP_STABILITY.default.as_bytes(), b"on");

/// Immutable, explicitly confirmed model/firmware pairs. Used by the wireless
/// CarPlay transport and developer controls. A generic install match is not
/// evidence that a particular vehicle is the current projection owner.
pub fn projection_vehicle(product: &[u8], target: &[u8], onebin: &[u8]) -> bool {
    let (prefix, v040) = if let Some(s) = product.strip_suffix(b".V039.001.260902") {
        (s, false)
    } else if let Some(s) = product.strip_suffix(b".V040.001.261103") {
        (s, true)
    } else {
        return false;
    };
    let Some(head) = prefix.strip_suffix(b".KOR.0000").or_else(|| prefix.strip_suffix(b".KOR.S5W_M"))
    else {
        return false;
    };
    fn model(value: &[u8]) -> &[u8] {
        if let Some(path) = value.strip_prefix(b"/system/onebin/") {
            path.strip_suffix(b"/").unwrap_or(path)
        } else {
            value
        }
    }
    let active = model(if target.is_empty() { onebin } else { target });
    if !onebin.is_empty() && model(onebin) != active {
        return false;
    }
    match head {
        b"NEEV" | b"ECOHMC" => active == b"neev_kr",
        b"CEEV" | b"ECOHMCSE" => active == b"ceev_kr",
        b"CVEV" | b"ECOKMC" => v040 && active == b"cvev_kr",
        b"AX1" => active == b"ax1_kr",
        b"NX4" => active == b"nx4_kr",
        b"HYUNDAI" => matches!(active, b"ax1_kr" | b"nx4_kr"),
        _ => false,
    }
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
