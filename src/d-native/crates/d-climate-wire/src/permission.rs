// SPDX-License-Identifier: GPL-3.0-or-later
//! DCB1 writes do not carry the original DCC4 opcode. All aliases of the
//! same physical command have to be eligible. The independent Android
//! bridge runs this same Rust table a second time with fresh OEM observations.
use crate::MethodId;

const DIRECT: u8 = 0;
const SELECT: u8 = 1;
const REQUIRE: u8 = 2;
const CHANGE: u8 = 3;

// method, action, argument index, value, corresponding DCC4 operations.
// CHANGE ignores -1 and the method's unchanged marker. REQUIRE is mandatory.
#[rustfmt::skip]
const RULES: &[(u16, u8, usize, i32, &[u8])] = &[
    (0x0104, SELECT, 0, 2, &[1, 2, 20]),
    (0x0104, SELECT, 0, 5, &[3, 4, 19, 22]),
    (0x0104, SELECT, 0, 6, &[15, 27]),
    (0x0104, SELECT, 0, 8, &[12]),
    (0x0104, SELECT, 0, 9, &[11]),
    (0x0104, SELECT, 0, 10, &[13]),
    (0x0104, SELECT, 0, 11, &[14]),
    (0x0104, SELECT, 0, 22, &[16]),
    (0x0105, SELECT, 0, 24, &[17]),
    (0x0105, SELECT, 0, 28, &[1, 2, 20]),
    (0x0105, SELECT, 0, 29, &[9, 10, 21]),
    (0x0105, SELECT, 0, 31, &[9, 10, 21]),
    (0x020a, CHANGE, 0, -1, &[5, 23, 28]),
    (0x020a, CHANGE, 1, -1, &[6, 24, 29]),
    (0x020a, CHANGE, 2, -1, &[7, 25, 30]),
    (0x020a, CHANGE, 3, -1, &[8, 26, 31]),
    (0x020b, REQUIRE, 0, 3, &[]),
    (0x020b, REQUIRE, 1, 3, &[]),
    (0x020b, REQUIRE, 2, 3, &[]),
    (0x020b, REQUIRE, 7, 3, &[]),
    (0x020b, CHANGE, 3, 15, &[5, 23, 28]),
    (0x020b, CHANGE, 4, 15, &[6, 24, 29]),
    (0x020b, CHANGE, 5, 15, &[7, 25, 30]),
    (0x020b, CHANGE, 6, 15, &[8, 26, 31]),
    (0x0309, DIRECT, 0, 0, &[5, 23, 28]),
    (0x030a, DIRECT, 0, 0, &[6, 24, 29]),
    (0x030b, DIRECT, 0, 0, &[7, 25, 30]),
    (0x030c, DIRECT, 0, 0, &[8, 26, 31]),
    (0x0801, DIRECT, 0, 0, &[18]),
    (0x0802, DIRECT, 0, 0, &[32]),
    (0x0803, DIRECT, 0, 0, &[5, 23, 28]),
    (0x0804, DIRECT, 0, 0, &[6, 24, 29]),
];

pub fn permissions(method: MethodId, args: &[i32]) -> u64 {
    if !method.is_write() || args.len() != usize::from(method.argc()) {
        return 0;
    }
    let mut mask = 0;
    for &(id, action, field, expected, ops) in RULES {
        if method as u16 != id {
            continue;
        }
        let Some(&arg) = args.get(field) else {
            return 0;
        };
        match action {
            REQUIRE if arg != expected => return 0,
            SELECT if arg != expected => continue,
            CHANGE if arg == -1 || arg == expected => continue,
            DIRECT | SELECT | REQUIRE | CHANGE => {}
            _ => return 0,
        }
        for &op in ops {
            mask |= 1u64.wrapping_shl(u32::from(op));
        }
    }
    mask
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{dcc4::MOVING_OPS, MethodId as M};
    #[test]
    fn each_write_has_a_guard_and_no_read_acquires_one() {
        let mut all = 0;
        for &method in M::ALL {
            assert_eq!(
                method.is_write(),
                RULES.iter().any(|r| r.0 == method as u16)
            );
            let mut args = [0; 8];
            for arg in -1..40 {
                args[0] = arg;
                let value = permissions(method, &args[..usize::from(method.argc())]);
                if !method.is_write() {
                    assert_eq!(value, 0);
                }
                all |= value;
            }
        }
        assert_eq!(all, MOVING_OPS);
        for &(id, _, i, _, ops) in RULES {
            let Ok(m) = M::try_from(id) else {
                panic!("unknown write")
            };
            assert!(i < usize::from(m.argc()));
            assert!(ops.iter().all(|n| (1..=32).contains(n)));
        }
    }
    #[test]
    fn never_authorize_unknown_selectors_or_empty_changes() {
        for bad in [i32::MIN, -1, 0, 999, 258, 65538, i32::MAX] {
            assert_eq!(permissions(M::SetVrClimateStatus, &[bad, 1, 0]), 0);
        }
        assert_eq!(permissions(M::SetFrontClimateControl, &[24]), 0);
        assert_eq!(permissions(M::SetFrontClimateControl, &[24, 1]), 1 << 17);
        assert_eq!(
            permissions(M::SetFrontClimateControl, &[28, 40]),
            permissions(M::SetVrClimateStatus, &[2, 44, 0])
        );
        for n in 0..16 {
            let mut short = [-1; 4];
            let mut long = [3, 3, 3, 15, 15, 15, 15, 3];
            let mut want = 0;
            for i in 0..4 {
                if n & (1 << i) != 0 {
                    short[i] = 6;
                    long[3 + i] = 6;
                    want |= (1 << (5 + i)) | (1 << (23 + i)) | (1 << (28 + i));
                }
            }
            assert_eq!(permissions(M::RequestSeatHeaterVentInfo, &short), want);
            assert_eq!(permissions(M::RequestHeatingSeatProfileCmd, &long), want);
            for i in [0, 1, 2, 7] {
                let mut bad = long;
                bad[i] = 0;
                assert_eq!(permissions(M::RequestHeatingSeatProfileCmd, &bad), 0);
            }
        }
    }
}
