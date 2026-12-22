// SPDX-License-Identifier: GPL-3.0-or-later
#![no_std]
#![forbid(unsafe_code)]
//! DCore·AA·CarPlay가 공유하는 공조 와이어 v2. 정수는 LE이며 패딩은 없다.

mod codec;
mod messages;
mod oem;
pub mod dcc4;
pub mod aa_layout;
pub mod cp_layout;

pub use codec::{Header, Protocol, DCB1_ADDRESS, DCL1_ADDRESS, HEADER_BYTES, MAX_PAYLOAD, VERSION};
pub use d_common::contract_generated::climate_wire::{dcb1, dcl1, BUILD_HASH};
pub use messages::{CallerRole, Dcb1, Dcl1, MAX_ARGS, MAX_DEADLINE_MS};
pub use oem::{ListenerEventKind, MethodId, OemService};

/// DCB1 RET의 상태. 음수는 브리지 오류이며 DCC4 WHY 코드와 별도로 해석한다.
pub mod status {
    pub const OK: i32 = 0;
    pub const LOCKED: i32 = 1;
    pub const ERR_UNAVAILABLE: i32 = -1;
    pub const ERR_ARGS: i32 = -2;
    pub const ERR_BINDER: i32 = -3;
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum Error {
    Magic,
    Version,
    Length,
    ShortBuffer,
    Opcode,
    InvalidField,
}
