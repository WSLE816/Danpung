// SPDX-License-Identifier: GPL-3.0-or-later
#![no_std]
#![forbid(unsafe_code)]
//! DCore·AA·CarPlay가 공유하는 공조 와이어 v2. 정수는 LE이며 패딩은 없다.

mod codec;
mod messages;
mod oem;
mod permission;
pub use permission::permissions;
pub mod dcc4;
pub mod aa_layout;
pub mod cp_layout;

pub use codec::{Header, Protocol, DCB1_ADDRESS, DCL1_ADDRESS, HEADER_BYTES, MAX_PAYLOAD, VERSION};
pub use d_common::contract_generated::climate_wire::{dcb1, dcl1, BUILD_HASH};
pub use messages::{CallerRole, Dcb1, Dcl1, MAX_ARGS, MAX_DEADLINE_MS};
pub use oem::{ListenerEventKind, MethodId, OemService};

/// End-to-end client limits. MAX_DEADLINE_MS is the distinct server wire bound.
pub const MAX_INITIAL_MS: i32 = 350;
pub const MAX_REQUEST_MS: i32 = 600;
const _: () = assert!(MAX_REQUEST_MS <= MAX_DEADLINE_MS as i32 && MAX_INITIAL_MS <= MAX_REQUEST_MS);

pub fn request_budget(requested: i32) -> i32 {
    if requested > 0 { requested.min(MAX_REQUEST_MS) } else { MAX_REQUEST_MS }
}

/// The initial DEV1 observation and the final Android dispatch both
/// require P, zero speed, no camera, no reverse and no regulation block.
pub fn ev_parked(values: &[i32]) -> bool {
    matches!(values, [1, 0, 0, 0, 0])
}

/// A receipt identifies only the operation the vehicle was asked to start.
/// Operation 3 returns Android's own ActivityManager status instead.
pub const EV_BLOCKED: i32 = 0x4556_4231; // EVB1
pub const EV_NEAREST: i32 = 0x4556_5231; // EVR1
pub const EV_ROUTE: i32 = 0x4556_5234; // EVR4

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
