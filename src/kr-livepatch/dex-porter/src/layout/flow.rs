// SPDX-License-Identifier: GPL-3.0-or-later
//! Two uses of the same source-PC map: project stock into reference
//! coordinates, then restore a stock trace in the patched method.
use crate::model::*;
use std::collections::HashSet;

const MISSING: usize = usize::MAX;
pub(super) struct Flow<'a> {
    original: &'a Code,
    positions: Vec<usize>,
    folded: HashSet<usize>,
    pub units: Vec<u32>,
}

fn pair(words: &[u32], pc: usize) -> Result<i32> {
    let [lo, hi] = words.get(pc..pc + 2).ok_or("truncated offset")? else {
        return Err("invalid offset".into());
    };
    if *lo > 0xffff || *hi > 0xffff {
        return Err("invalid offset words".into());
    }
    Ok((*lo | (*hi << 16)) as i32)
}

fn write_pair(words: &mut [u32], pc: usize, offset: i32) -> Result<()> {
    words
        .get_mut(pc..pc + 2)
        .ok_or("missing branch displacement")?
        .copy_from_slice(&[offset as u16 as u32, (offset as u32) >> 16]);
    Ok(())
}

impl<'a> Flow<'a> {
    pub fn new(code: &'a Code) -> Self {
        Self {
            original: code,
            positions: vec![MISSING; code.units.len() + 1],
            folded: HashSet::new(),
            units: Vec::with_capacity(code.units.len()),
        }
    }
    pub fn mark(&mut self, old: usize) {
        self.positions[old] = self.units.len();
    }
    fn mapped(&self, old: usize) -> Result<usize> {
        self.positions
            .get(old)
            .copied()
            .filter(|x| *x != MISSING)
            .ok_or_else(|| "edge enters a removed or split instruction".into())
    }
    fn target(&self, pc: usize, off: i32, data: bool) -> Result<usize> {
        let dest = pc
            .checked_add_signed(off as isize)
            .ok_or("out of scope edge")?;
        let w = self
            .original
            .units
            .get(dest)
            .ok_or("missing branch target")?;
        if (*w != 0 && *w as u8 == 0) != data {
            return Err("code and data edge mismatch".into());
        }
        self.mapped(dest)?;
        Ok(dest)
    }
    fn delta(&self, pc: usize, dest: usize) -> Result<i32> {
        let to = i32::try_from(self.mapped(dest)?).map_err(|_| "edge overflow")?;
        let from = i32::try_from(self.mapped(pc)?).map_err(|_| "edge overflow")?;
        Ok(to - from)
    }
    // if !condition -> NEXT, goto TARGET, NEXT ... is exactly
    // if condition -> TARGET, NEXT ... ONLY if no edge enters that goto.
    // Defer both target checks until every instruction boundary is known.
    pub fn fold_condition(&mut self, pc: usize) -> Result<usize> {
        let w = &self.original.units;
        let skip = pc + 2;
        let n = width(w, skip)?;
        if !matches!(w[skip] as u8, 0x28..=0x2a)
            || n > 1 && w[skip] > 0xff
            || w[pc + 1] != (n + 2) as u32
        {
            return Err("unproven inverse condition".into());
        }
        self.mark(pc);
        self.folded.insert(skip);
        self.units.extend([w[pc] ^ 1, 0]);
        Ok(n + 2)
    }
    fn edge(&mut self, pc: usize, op: u8) -> Result<()> {
        if self.folded.contains(&pc) {
            return Ok(());
        }
        let w = &self.original.units;
        let at = if (0x32..=0x3d).contains(&op) && self.folded.contains(&(pc + 2)) {
            // fold_condition proved that this edge goes immediately past
            // the goto. It becomes fall-through, including a whole trace
            // restored there. Do not make that trace a *general* target.
            let next = *w
                .get(pc + w[pc + 1] as usize)
                .ok_or("missing fall-through")?;
            let projected = *self
                .units
                .get(self.mapped(pc)? + 2)
                .ok_or("lost fall-through")?;
            if (next != 0 && next as u8 == 0) || (projected != 0 && projected as u8 == 0) {
                return Err("fall-through into data".into());
            }
            pc + 2
        } else {
            pc
        };
        let d = match w[at] as u8 {
            0x28 => (w[at] >> 8) as i8 as i32,
            0x2a => pair(w, at + 1)?,
            _ => w[at + 1] as i16 as i32,
        };
        let displacement = self.delta(pc, self.target(at, d, false)?)?;
        if displacement == 0 && self.units[self.mapped(pc)?] as u8 != 0x2a {
            return Err("zero branch displacement".into());
        }
        let out = self.mapped(pc)?;
        match self.units[out] as u8 {
            0x28 => {
                let short = i8::try_from(displacement).map_err(|_| "short branch overflow")?;
                self.units[out] = 0x28 | ((short as u8 as u32) << 8);
            }
            0x2a => write_pair(&mut self.units, out + 1, displacement)?,
            0x29 | 0x32..=0x3d => {
                self.units[out + 1] =
                    i16::try_from(displacement).map_err(|_| "branch overflow")? as u16 as u32;
            }
            _ => return Err("branch form changed".into()),
        }
        Ok(())
    }
    fn payload(&mut self, pc: usize, op: u8, used: &mut HashSet<usize>) -> Result<()> {
        let w = &self.original.units;
        let old = self.target(pc, pair(w, pc + 1)?, true)?;
        let pos = self.mapped(old)?;
        let kind = match op {
            0x26 => 0x300,
            0x2b => 0x100,
            _ => 0x200,
        };
        if old % 2 != 0 || pos % 2 != 0 || w[old] != kind || self.units.get(pos) != Some(&kind) {
            return Err("misaligned or mismatched payload".into());
        }
        let off = self.delta(pc, old)?;
        let at = self.mapped(pc)?;
        write_pair(&mut self.units, at + 1, off)?;
        if op == 0x26 {
            return Ok(());
        }
        // A table of branch targets is relative to its owning switch.
        if !used.insert(old) {
            return Err("shared switch payload".into());
        }
        let n = w[old + 1] as usize;
        let start = if op == 0x2b { 4 } else { 2 + n * 2 };
        for i in 0..n {
            let index = start + 2 * i;
            let to = self.target(pc, pair(w, old + index)?, false)?;
            let moved = self.delta(pc, to)?;
            write_pair(&mut self.units, pos + index, moved)?;
        }
        Ok(())
    }

    pub fn finish(mut self) -> Result<Code> {
        self.mark(self.original.units.len());
        let mut pc = 0;
        let mut tables = HashSet::new();
        while pc < self.original.units.len() {
            let n = width(&self.original.units, pc)?;
            let op = self.original.units[pc] as u8;
            match op {
                0x28..=0x2a | 0x32..=0x3d => self.edge(pc, op)?,
                0x26 | 0x2b | 0x2c => self.payload(pc, op, &mut tables)?,
                _ => {}
            }
            pc += n;
        }
        let mut tries = self.original.tries.clone();
        for tr in &mut tries {
            tr.start = self.mapped(tr.start as usize)? as u32;
            tr.end = self.mapped(tr.end as usize)? as u32;
            if tr.end <= tr.start || tr.end - tr.start > u32::from(u16::MAX) {
                return Err("invalid relocated try".into());
            }
            for (_, address) in &mut tr.handlers {
                let start = self.target(*address as usize, 0, false)?;
                *address = self.mapped(start)? as u32;
            }
        }
        // Edited methods use the fragment's new line table. The stock debug
        // stream may mention a diagnostic instruction that no longer has a
        // reference PC. It is never installed from this intermediate view.
        Ok(Code {
            units: self.units,
            ins: self.original.ins,
            regs: self.original.regs,
            tries,
            debug: Debug::default(),
        })
    }
}
