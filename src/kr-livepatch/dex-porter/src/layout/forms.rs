// SPDX-License-Identifier: GPL-3.0-or-later
//! Encoding equivalences used for matching, not for guessing the operation.
//! All register numbers, argument order, member identities and literal bits
//! are taken from the vehicle. The reference only supplies the width choice.
use crate::model::*;

pub(super) const EXACT: u8 = 0;
pub(super) const LIST: u8 = 4;
const RANGE: u8 = 5;
pub(super) const NOP: u8 = 6;
pub(super) const DATA: u8 = 7;
pub(super) const IF: u8 = 8;
pub(super) const NOT_IF: u8 = 9;

pub(super) fn format(word: u32, size: usize) -> u8 {
    match word as u8 {
        0 if word == 0 => NOP,
        0 => DATA,
        0x01..=0x09 | 0x12..=0x14 | 0x1a..=0x1b | 0x28..=0x2a => size as u8,
        0x32..=0x3d => IF | (word & 1) as u8,
        0x6e..=0x72 => LIST,
        0x74..=0x78 => RANGE,
        _ => EXACT,
    }
}

fn convert_invoke(ins: &[u32], hint: u8, registers: u16, out: &mut Vec<u32>) -> Result<()> {
    let op = ins[0] & 255;
    let word = ins[0] >> 8;
    if hint == LIST && (0x74..=0x78).contains(&op) {
        let start = ins[2];
        if !(1..=5).contains(&word) || start + word > 16 || start + word > u32::from(registers) {
            return Err("noncompact invocation".into());
        }
        let mut packed = 0;
        for i in 0..word {
            packed |= (start + i) << (4 * i);
        }
        out.extend([
            (op - 6) | (word << 12) | ((packed >> 16) << 8),
            ins[1],
            packed & 0xffff,
        ]);
    } else if hint == RANGE && (0x6e..=0x72).contains(&op) {
        let count = word >> 4;
        let packed = ins[2] | ((word & 15) << 16);
        let start = packed & 15;
        if !(1..=5).contains(&count)
            || start + count > u32::from(registers)
            || start + count > 16
            || packed >> (4 * count) != 0
            || !(0..count).all(|i| ((packed >> (4 * i)) & 15) == start + i)
        {
            return Err("noncontiguous invocation".into());
        }
        out.extend([(op + 6) | (count << 8), ins[1], start]);
    } else {
        return Err("wrong invocation form".into());
    }
    Ok(())
}

fn convert_move(ins: &[u32], hint: u8, registers: u16, out: &mut Vec<u32>) -> Result<()> {
    let op = ins[0] & 255;
    let kind = (op - 1) / 3;
    let aa = ins[0] >> 8;
    let (dst, src) = match (op - 1) % 3 {
        0 => (aa & 15, aa >> 4),
        1 => (aa, ins[1]),
        _ if aa == 0 => (ins[1], ins[2]),
        _ => return Err("move high byte".into()),
    };
    let first = 1 + kind * 3;
    if dst.max(src) + u32::from(kind == 1) >= u32::from(registers) {
        return Err("move registers".into());
    }
    match hint {
        1 if dst < 16 && src < 16 => out.push(first | (dst << 8) | (src << 12)),
        2 if dst < 256 => out.extend([(first + 1) | (dst << 8), src]),
        3 => out.extend([first + 2, dst, src]),
        _ => return Err("incompatible move form".into()),
    }
    Ok(())
}

fn convert_constant(ins: &[u32], hint: u8, registers: u16, out: &mut Vec<u32>) -> Result<()> {
    let aa = ins[0] >> 8;
    let (dst, value) = match ins[0] & 255 {
        0x12 => (aa & 15, (ins[0] as i16 >> 12) as i32),
        0x13 => (aa, i32::from(ins[1] as i16)),
        _ => (aa, (ins[1] | ins[2] << 16) as i32),
    };
    if dst >= u32::from(registers) {
        return Err("constant register".into());
    }
    match hint {
        1 if dst < 16 && (-8..8).contains(&value) => {
            out.push(0x12 | (dst << 8) | (((value as u32) & 15) << 12))
        }
        2 if i16::try_from(value).is_ok() => out.extend([0x13 | (dst << 8), value as u16 as u32]),
        3 => out.extend([0x14 | (dst << 8), value as u16 as u32, (value as u32) >> 16]),
        _ => return Err("incompatible literal width".into()),
    }
    Ok(())
}

pub(super) fn emit(ins: &[u32], hint: u8, registers: u16, out: &mut Vec<u32>) -> Result<()> {
    if format(ins[0], ins.len()) == hint {
        out.extend_from_slice(ins);
        return Ok(());
    }
    match ins[0] as u8 {
        0x6e..=0x72 | 0x74..=0x78 => convert_invoke(ins, hint, registers, out)?,
        0x01..=0x09 => convert_move(ins, hint, registers, out)?,
        0x12..=0x14 => convert_constant(ins, hint, registers, out)?,
        // DEX pool references are already widened by the reader.
        0x1a | 0x1b if matches!(hint, 2 | 3) => {
            if ins.len() == 3 && ins[2] != 0 {
                return Err("noncanonical jumbo index".into());
            }
            out.extend([
                (ins[0] & 0xff00) | if hint == 2 { 0x1a } else { 0x1b },
                ins[1],
            ]);
            if hint == 3 {
                out.push(0)
            }
        }
        0x28..=0x2a if (1..=3).contains(&hint) => {
            if ins.len() > 1 && ins[0] >> 8 != 0 {
                return Err("goto high byte".into());
            }
            out.push(0x27 + u32::from(hint));
            out.extend(std::iter::repeat_n(0, usize::from(hint) - 1));
        }
        _ => return Err("incompatible instruction layout".into()),
    }
    Ok(())
}
