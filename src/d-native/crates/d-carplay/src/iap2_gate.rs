// SPDX-License-Identifier: GPL-3.0-or-later
// Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI)
//! DiPO가 게시한 iAP2 게이트와 S2(테마 애셋 포함) CarPlayStartSession 프레임만 묶는다.
//! S1(무자산 VSP)은 0x4301을 보내지 않고 순정 무선 파라미터 4행을 그대로 쓴다(0.9.7-r4).

pub(super) use d_common::iap2_gate::{fields, ReplyMode, MAX_REPLY};

/// One extra byte distinguishes an oversized reply from a full valid one.
pub(super) struct Reply(pub(super) [u8; MAX_REPLY + 1]);

impl Reply {
    pub(super) fn empty() -> Self {
        Self([0; MAX_REPLY + 1])
    }
}

impl Drop for Reply {
    fn drop(&mut self) {
        d_common::zeroize(&mut self.0);
    }
}
