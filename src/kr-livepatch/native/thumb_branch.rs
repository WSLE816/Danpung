//! ARMv7 Thumb-2 immediate branches used by the signed assembly fragments.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub(crate) enum Kind {
    Jump,
    Call,
    ArmCall,
}

/// Source and target are code addresses without the ELF Thumb symbol flag.
pub(crate) fn encode(kind: Kind, source: u32, target: u32) -> Option<[u8; 4]> {
    let pc = source.checked_add(4)?;
    let arm = kind == Kind::ArmCall;
    if source & 1 != 0 || target & (if arm { 3 } else { 1 }) != 0 {
        return None;
    }
    let base = if arm { pc & !3 } else { pc };
    let displacement = i64::from(target) - i64::from(base);
    if !(-(1 << 24)..(1 << 24)).contains(&displacement) {
        return None;
    }
    let bits = displacement as u32;
    let sign = (bits >> 24) & 1;
    let j1 = 1 ^ sign ^ ((bits >> 23) & 1);
    let j2 = 1 ^ sign ^ ((bits >> 22) & 1);
    let high = (0xf000 | sign << 10 | ((bits >> 12) & 0x3ff)) as u16;
    let opcode = match kind {
        Kind::Jump => 0x9000,
        Kind::Call => 0xd000,
        Kind::ArmCall => 0xc000,
    };
    let low = (opcode | j1 << 13 | j2 << 11 | ((bits >> 1) & 0x7ff)) as u16;
    let [a, b] = high.to_le_bytes();
    let [c, d] = low.to_le_bytes();
    Some([a, b, c, d])
}

pub(crate) fn decode(source: u32, bytes: [u8; 4]) -> Option<(Kind, u32)> {
    let high = u16::from_le_bytes([bytes[0], bytes[1]]) as u32;
    let low = u16::from_le_bytes([bytes[2], bytes[3]]) as u32;
    if source & 1 != 0 || high & 0xf800 != 0xf000 {
        return None;
    }
    let kind = match low & 0xd000 {
        0x9000 => Kind::Jump,
        0xd000 => Kind::Call,
        0xc000 if low & 1 == 0 => Kind::ArmCall,
        _ => return None,
    };
    let sign = (high >> 10) & 1;
    let i1 = 1 ^ sign ^ ((low >> 13) & 1);
    let i2 = 1 ^ sign ^ ((low >> 11) & 1);
    let raw = sign << 24 | i1 << 23 | i2 << 22 | (high & 0x3ff) << 12 | (low & 0x7ff) << 1;
    let displacement = ((raw << 7) as i32) >> 7;
    let pc = source.checked_add(4)?;
    let base = if kind == Kind::ArmCall { pc & !3 } else { pc };
    Some((kind, base.checked_add_signed(displacement)?))
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn instruction_range_alignment_and_round_trip() {
        let src = 0x2000002;
        for kind in [Kind::Jump, Kind::Call, Kind::ArmCall] {
            let pc = if kind == Kind::ArmCall {
                (src + 4) & !3
            } else {
                src + 4
            };
            let align = if kind == Kind::ArmCall { 4 } else { 2 };
            for target in [
                pc - 0x1000000,
                pc - 0x600000,
                pc - align,
                pc,
                pc + 0x1000000 - align,
            ] {
                assert_eq!(
                    decode(src, encode(kind, src, target).unwrap()),
                    Some((kind, target))
                );
            }
            assert!(encode(kind, src, pc + 0x1000000).is_none());
            assert!(encode(kind, src, pc - 0x1000000 - align).is_none());
            assert!(encode(kind, src, pc + 1).is_none());
            assert!(encode(kind, src + 1, pc).is_none());
        }
        assert_eq!(
            decode(0x455e, [0xfe, 0xf7, 0x48, 0xef]),
            Some((Kind::ArmCall, 0x33f0))
        );
    }
}
