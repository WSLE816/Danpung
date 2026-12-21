// SPDX-License-Identifier: GPL-3.0-or-later
//! A diagnostic is an indivisible sequence, never an arbitrary invocation
//! of a method called "log". Keep the actual stock string IDs and call.
use super::flow::Flow;
use crate::model::*;

pub(super) struct Trace {
    pub pc: usize,
    pub words: Vec<u32>,
    pub locals: [u32; 2],
}

fn string_operand(p: &Pool, c: &Class, u: &[u32], tag: bool) -> Option<(u32, usize)> {
    let w = *u.first()?;
    let n = match w as u8 {
        0x1a => 2,
        0x1b if u.get(2) == Some(&0) => 3,
        // Loading a field in an unrelated class could trigger class init.
        0x62 if tag => {
            let id = *u.get(1)?;
            let f = *p.fields.items.get(id as usize)?;
            if f.owner != c.ty
                || p.text(f.sig) != "Ljava/lang/String;"
                || !matches!(p.text(f.name), "LOG_TAG" | "TAG")
                || !c
                    .fields
                    .iter()
                    .any(|x| x.id == id && x.flags & (STATIC | 0x10) == STATIC | 0x10)
            {
                return None;
            }
            2
        }
        _ => return None,
    };
    Some((w >> 8, n))
}

// Returns only the consumed length and register pair, never the contents.
pub(crate) fn recognize(
    p: &Pool,
    c: &Class,
    u: &[u32],
    loggers: &super::Loggers,
) -> Option<(usize, [u32; 2])> {
    let (a, n) = string_operand(p, c, u, true)?;
    let (b, m) = string_operand(p, c, u.get(n..)?, false)?;
    let [op, id, regs, ..] = u.get(n + m..)? else {
        return None;
    };
    if a == b
        || !match op {
            0x2071 => a < 16 && b < 16 && *regs == a | (b << 4),
            0x277 => *regs == a && b == a + 1,
            _ => false,
        }
    {
        return None;
    }
    let call = *p.methods.items.get(*id as usize)?;
    if !super::loggers::platform(p, call) && !loggers.contains(*id) {
        return None;
    }
    Some((n + m + 3, [a, b]))
}

// Only called for a complete recognized diagnostic. Identify its two
// operands and sink independently of the pool indices and encoding widths.
// This distinguishes a new trace *before* an old trace of the same form.
pub(super) fn identity(p: &Pool, words: &[u32]) -> Result<[u8; 32]> {
    let mut buf = Vec::new();
    let first = width(words, 0)?;
    if words[0] as u8 == 0x62 {
        buf.push(1);
        crate::link::blob(&mut buf, p.desc(p.fields[words[1]], false).as_bytes());
    } else {
        buf.push(0);
        crate::link::blob(&mut buf, p.bytes(words[1]));
    }
    let second = width(words, first)?;
    crate::link::blob(&mut buf, p.bytes(words[first + 1]));
    let method = p.methods[words[first + second + 1]];
    // The local sink's name may itself be obfuscated. Its declaration is
    // verified separately and the ordinary anchor checks the actual call.
    crate::link::blob(&mut buf, p.bytes(method.owner));
    if super::loggers::platform(p, method) {
        crate::link::blob(&mut buf, p.bytes(method.name));
    }
    Ok(crate::hash::sha256(&buf))
}

// Inside a method, accept only a local, straight-line proof that both
// scratch registers are dead. No branch, catch, or read may intervene.
pub(super) fn scratch(code: &Code, start: usize, locals: [u32; 2]) -> Result<()> {
    let free = code
        .regs
        .checked_sub(code.ins)
        .ok_or("invalid parameter window")?;
    if locals.iter().any(|&reg| reg >= u32::from(free)) {
        return Err("diagnostic overwrites a parameter".into());
    }
    let u = &code.units;
    let first = *u.get(start).ok_or("diagnostic has no successor")?;
    if matches!(first as u8, 0x0a..=0x0d) || first as u8 == 0 && first != 0 {
        return Err("diagnostic splits result, handler or data".into());
    }
    if start == 0 {
        return Ok(());
    }
    let mut live = 3;
    let mut pc = start;
    for _ in 0..12 {
        if code
            .tries
            .iter()
            .any(|t| (t.start..t.end).contains(&(pc as u32)))
        {
            return Err("diagnostic intersects protected flow".into());
        }
        let n = width(u, pc)?;
        let word = u[pc];
        if pc == start && matches!(word as u8, 0x6e | 0x72) {
            let mut args = super::arguments(&u[pc..]).ok_or("invalid trace successor")?;
            if args.any(|r| locals.contains(&r)) {
                return Err("trace overwrites call input".into());
            }
            pc += n;
            continue;
        }
        let dst = match word as u8 {
            0x0a | 0x0c if pc == start + 3 && matches!(first as u8, 0x6e | 0x72) => word >> 8,
            0x0e => return Ok(()),
            0x12 => (word >> 8) & 15,
            0x13..=0x15 | 0x1a..=0x1c | 0x22 | 0x60 | 0x62..=0x66 => word >> 8,
            _ => break,
        };
        for (i, &r) in locals.iter().enumerate() {
            if dst == r {
                live &= !(1 << i);
            }
        }
        if live == 0 {
            return Ok(());
        }
        pc += n;
    }
    Err("diagnostic scratch liveness not proven".into())
}

impl Trace {
    pub fn check(&self, source: &Code) -> Result<()> {
        scratch(source, self.pc, self.locals)
    }
    fn destination(&self, spans: &[(u32, u32, u32)]) -> Result<usize> {
        // Entry probes run before an inserted guard, even for a wholesale
        // replacement. Interior probes require a retained source statement
        // on both sides, not just a nearby PC.
        if self.pc == 0 {
            return Ok(0);
        }
        for &(old, new, count) in spans {
            if let Some(delta) = self.pc.checked_sub(old as usize) {
                if delta > 0 && delta < count as usize {
                    return (new as usize)
                        .checked_add(delta)
                        .ok_or_else(|| "probe offset".into());
                }
            }
        }
        Err("diagnostic outside retained stock span".into())
    }
}

pub(super) fn restore(code: &mut Code, spans: &[(u32, u32, u32)], traces: &[Trace]) -> Result<()> {
    if traces.is_empty() {
        return Ok(());
    }
    if !code.debug.events.is_empty() {
        return Err("unexpected debug positions in fragment".into());
    }
    let mut positions = Vec::with_capacity(traces.len());
    for t in traces {
        let loc = t.destination(spans)?;
        scratch(code, loc, t.locals)?;
        positions.push(loc)
    }
    let mut graph = Flow::new(code);
    let mut pc = 0;
    let mut index = 0;
    while pc < code.units.len() {
        while positions.get(index) == Some(&pc) {
            let words = &traces[index].words;
            graph.units.extend_from_slice(words);
            // Keep all existing packed and sparse switch tables aligned.
            if !words.len().is_multiple_of(2) {
                graph.units.push(0)
            }
            index += 1;
        }
        graph.mark(pc);
        let n = width(&code.units, pc)?;
        graph.units.extend_from_slice(&code.units[pc..pc + n]);
        pc += n;
    }
    if index != traces.len() {
        return Err("diagnostic not at instruction boundary".into());
    }
    *code = graph.finish()?;
    Ok(())
}
