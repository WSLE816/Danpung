// SPDX-License-Identifier: GPL-3.0-or-later
//! The stock SPP writer and iAP2 event adapter each have just one local.
//! A two-string entry trace needs a second one. Project only that extra slot
//! away for comparison, then put it back in the finished graft. Every operand
//! in the small supported vocabulary must be accounted for in both passes.
use crate::model::*;

pub(super) fn rebase(code: &mut Code, expand: bool) -> Result<()> {
    let before = u16::from(!expand) + 1;
    let after = u16::from(expand) + 1;
    if code.regs.checked_sub(code.ins) != Some(before)
        || !matches!(code.ins, 1 | 3)
        || !code.tries.is_empty()
        || !code.debug.events.is_empty()
    {
        return Err("unsupported entry trace register window".into());
    }
    let reg = |r: u32| -> Result<u32> {
        if r == 0 {
            return Ok(0);
        }
        if r < u32::from(before) || r >= u32::from(code.regs) {
            return Err("diagnostic register used in body".into());
        }
        Ok(r - u32::from(before) + u32::from(after))
    };
    let words = &mut code.units;
    let mut pc = 0;
    while pc < words.len() {
        let n = width(words, pc)?;
        let first = words[pc];
        let op = first & 255;
        match op {
            0x0e | 0x28..=0x2a => {}
            0x0a | 0x1f | 0x22 | 0x38 | 0x39 => {
                words[pc] = op | reg(first >> 8)? << 8;
            }
            0x54 => {
                words[pc] = op | reg((first >> 8) & 15)? << 8 | reg(first >> 12)? << 12;
            }
            0x6e | 0x70 | 0x71 => {
                let count = first >> 12;
                // Only the three narrow input words of these two adapters.
                if count > 3 || first & 0xf00 != 0 || words[pc + 2] >> (4 * count) != 0 {
                    return Err("unexpected adapter call".into());
                }
                let mut args = 0;
                for i in 0..count {
                    let r = (words[pc + 2] >> (4 * i)) & 15;
                    args |= reg(r)? << (4 * i);
                }
                words[pc + 2] = args;
            }
            _ => return Err("unproven entry trace instruction".into()),
        }
        pc += n;
    }
    code.regs = code.ins + after;
    Ok(())
}
