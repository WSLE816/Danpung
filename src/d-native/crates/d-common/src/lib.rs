// SPDX-License-Identifier: GPL-3.0-or-later
#![no_std]
/// danpung_contract.toml에서 생성한 설정·공조 통신·CarPlay 계약 상수.
pub mod contract_generated;
mod hash;
pub use hash::{crc32, sha256};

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
        unsafe { ptr::write_volatile(byte, 0) }
    }
    compiler_fence(Ordering::SeqCst);
}
