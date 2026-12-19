// SPDX-License-Identifier: GPL-3.0-or-later
// Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI)
//! DiPO가 게시한 iAP2 게이트와 S2(테마 애셋 포함) CarPlayStartSession 프레임만 묶는다.
//! S1(무자산 VSP)은 0x4301을 보내지 않고 순정 무선 파라미터 4행을 그대로 쓴다(0.9.7-r4).

pub(super) const MAX_REPLY: usize = 512;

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

#[derive(Clone, Copy, PartialEq, Eq)]
pub(super) enum ReplyMode {
    Ultra,
}

impl ReplyMode {
    pub(super) fn from_gate(theme: bool, gate: [u32; 5], now: u32) -> Option<Self> {
        let [version, 1, 0, stamp, sequence] = gate else { return None };
        if sequence == 0 || now.checked_sub(stamp)? > 20 {
            return None;
        }
        // 버전 2(구 S1 무자산 게이트)와 테마 표식 없는 게이트는 거부한다.
        match (theme, version) {
            (true, 1) => Some(Self::Ultra),
            _ => None,
        }
    }

    pub(super) fn accepts(self, bytes: &[u8]) -> bool {
        let [0x40, 0x40, hi, lo, 0x43, 0x01, params @ ..] = bytes else { return false };
        if bytes.len() != usize::from(u16::from_be_bytes([*hi, *lo])) || bytes.len() > MAX_REPLY {
            return false;
        }
        let Self::Ultra = self;
        let mask = 0xfe;
        let mut seen = 0u16;
        fields(params, |id, value| {
            if !(1..=7).contains(&id) {
                return false;
            }
            let bit = 1u16.wrapping_shl(u32::from(id));
            if mask & bit == 0 || seen & bit != 0 {
                return false;
            }
            seen |= bit;
            match id {
                1 | 7 => fields(value, |_, _| true),
                6 => value == b"19.0\0",
                _ => true,
            }
        }) && seen == mask
    }
}

pub(super) fn fields(mut bytes: &[u8], mut field: impl FnMut(u16, &[u8]) -> bool) -> bool {
    while let [hi, lo, key_hi, key_lo, rest @ ..] = bytes {
        let size = usize::from(u16::from_be_bytes([*hi, *lo]));
        let Some((value, next)) = size.checked_sub(4).and_then(|n| rest.split_at_checked(n)) else {
            return false;
        };
        if !field(u16::from_be_bytes([*key_hi, *key_lo]), value) {
            return false;
        }
        bytes = next;
    }
    bytes.is_empty()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn valid_reply() -> [u8; 47] {
        let mut out = [0u8; 47];
        out[0..6].copy_from_slice(&[0x40, 0x40, 0, 47, 0x43, 1]);
        let mut at = 6usize;
        for id in 1u8..=7 {
            let chunk: &[u8] = match id {
                1 | 7 => &[0, 8, 0, id, 0, 4, 0, 0],
                6 => &[0, 9, 0, id, b'1', b'9', b'.', b'0', 0],
                _ => &[0, 4, 0, id],
            };
            if let Some(dst) = out.get_mut(at..at.saturating_add(chunk.len())) {
                dst.copy_from_slice(chunk);
            }
            at = at.saturating_add(chunk.len());
        }
        out
    }

    #[test]
    fn gate_enforces_exact_v1_ok_why0_seq_and_20s_window() {
        assert!(ReplyMode::from_gate(true, [1, 1, 0, 100, 1], 100).is_some());
        assert!(ReplyMode::from_gate(true, [1, 1, 0, 100, 1], 120).is_some());
        // Reject bogus ok=2 / why=10 fixture, expired (>20s), future, seq=0, v2 S1, or theme=false.
        assert!(ReplyMode::from_gate(true, [1, 2, 10, 20, 30], 25).is_none());
        assert!(ReplyMode::from_gate(true, [1, 1, 0, 100, 1], 121).is_none());
        assert!(ReplyMode::from_gate(true, [1, 1, 0, 100, 1], 99).is_none());
        assert!(ReplyMode::from_gate(true, [1, 1, 0, 100, 0], 105).is_none());
        assert!(ReplyMode::from_gate(true, [2, 1, 0, 100, 1], 105).is_none());
        assert!(ReplyMode::from_gate(false, [1, 1, 0, 100, 1], 105).is_none());
        assert!(ReplyMode::Ultra.accepts(&valid_reply()));
        assert!(!ReplyMode::Ultra.accepts(b"x"));
    }
}
