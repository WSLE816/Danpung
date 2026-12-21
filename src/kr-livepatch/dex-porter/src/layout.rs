// SPDX-License-Identifier: GPL-3.0-or-later
//! Optional, versioned width hints for a method whose role was proven.
//! A hint never stores stock instructions, operands, literals or offsets.
//! Conversion is accepted only after the unmodified anchor, import,
//! relocation and span checks all succeed in reference coordinates.
#[cfg(feature = "tools")]
use crate::binary::Output;
use crate::{binary::Reader, model::*};
use std::collections::{BTreeMap, HashMap};
mod evidence;
mod flow;
mod forms;
mod registers;
pub(crate) use evidence::{
    arguments, copied_receiver, entry, fold_calls, narrow_literal, straight_line,
};
mod loggers;
pub(crate) use loggers::Loggers;
mod trace;
use flow::Flow;
use forms::{format, DATA, IF, NOP, NOT_IF};
pub(crate) use trace::recognize as diagnostic;
use trace::Trace;
#[cfg(test)]
mod tests;

const EXT: &[u8] = b"DW03";
const FORM: u8 = 0x0f;
const TRACE: u8 = 0x10;
const ASC: u8 = 0x20;
const DESC: u8 = 0x40;
const ORDER: u8 = ASC | DESC;
const MAX_INSNS: usize = 16_384;
const MAX_LOGS: usize = 8;
const MAX_UNITS: usize = 65_535;
#[derive(Default)]
pub struct Layouts(BTreeMap<u8, Shape>);
struct Shape {
    locals: u16,
    forms: Vec<u8>,
    // One identity for each existing trace start, in instruction order.
    // The complete method anchor remains mandatory after alignment.
    diagnostics: Vec<[u8; 32]>,
}
pub(crate) type Views = HashMap<Id, Adjusted>;
pub struct Adjusted {
    pub code: Code,
    logs: Vec<Trace>,
    expanded: bool,
}
impl Adjusted {
    pub fn restore(&self, dst: &mut Code, spans: &[(u32, u32, u32)]) -> Result<()> {
        if self.expanded {
            registers::rebase(dst, true)?;
        }
        trace::restore(dst, spans, &self.logs)
    }
}
impl Layouts {
    pub fn len(&self) -> usize {
        self.0.len()
    }

    #[cfg(feature = "tools")]
    pub fn capture(
        &mut self,
        p: &Pool,
        c: &Class,
        m: &Method,
        role: u8,
        loggers: &Loggers,
    ) -> Result<()> {
        let code = m.code.as_deref().ok_or("missing role body")?;
        let hint = describe(p, c, code, loggers)?;
        let u = &code.units;
        if hint.forms.is_empty()
            || hint.forms.len() > MAX_INSNS
            || u.len() > MAX_UNITS
            || self.0.insert(role, hint).is_some()
        {
            return Err("invalid role layout".into());
        }
        Ok(())
    }

    #[cfg(feature = "tools")]
    pub fn encode(&self, out: &mut Vec<u8>) {
        if self.0.is_empty() {
            return;
        }
        out.extend_from_slice(EXT);
        out.uleb(self.0.len() as u32);
        for (&role, hints) in &self.0 {
            out.push(role);
            out.uleb(u32::from(hints.locals));
            out.uleb(hints.forms.len() as u32);
            out.extend_from_slice(&hints.forms);
            for key in &hints.diagnostics {
                out.extend_from_slice(key);
            }
        }
    }
    pub fn decode(r: &mut Reader<'_>, limit: usize) -> Result<Self> {
        let mut layouts = Self::default();
        if r.at == limit {
            return Ok(layouts);
        }
        if r.get(4)? != EXT {
            return Err("unknown layout extension".into());
        }
        let count = r.count()?;
        if !(1..=64).contains(&count) {
            return Err("invalid layout count".into());
        }
        for _ in 0..count {
            let role = r.byte()?;
            let locals = u16::try_from(r.uleb()?).map_err(|_| "invalid local count")?;
            let len = r.count()?;
            if !(1..=MAX_INSNS).contains(&len) {
                return Err("invalid instruction count".into());
            }
            let hints = r.get(len)?;
            if !valid_hints(hints) {
                return Err("invalid method layout".into());
            }
            let mut diagnostics = vec![];
            for _ in hints.iter().filter(|&&h| h & TRACE != 0) {
                diagnostics.push(r.array()?);
            }
            let shape = Shape {
                locals,
                forms: hints.to_vec(),
                diagnostics,
            };
            if layouts.0.insert(role, shape).is_some() {
                return Err("invalid or duplicate role layout".into());
            }
        }
        if r.at != limit {
            return Err("trailing layout bytes".into());
        }
        Ok(layouts)
    }
    pub fn align(
        &self,
        p: &Pool,
        c: &Class,
        m: &Method,
        role: u8,
        loggers: &Loggers,
    ) -> Result<Option<Adjusted>> {
        let expected = self.0.get(&role).ok_or("missing role layout")?;
        let code = m.code.as_deref().ok_or("missing stock role code")?;
        align(p, c, code, expected, loggers)
    }
}

// Only disjoint pairs of narrow, independent literal writes can commute.
// The rule carries one ordering bit. Values and register numbers still
// come from the vehicle and must match the original anchor after ordering.
fn order(code: &Code, pc: usize) -> u8 {
    let Some([a, b]) = code.units.get(pc..pc + 2) else {
        return 0;
    };
    if *a as u8 != 0x12 || *b as u8 != 0x12 {
        return 0;
    }
    let (x, y) = ((a >> 8) & 15, (b >> 8) & 15);
    if x == y || x.max(y) >= u32::from(code.regs.saturating_sub(code.ins)) {
        return 0;
    }
    if x < y {
        ASC
    } else {
        DESC
    }
}

#[cfg(any(test, feature = "tools"))]
fn describe(p: &Pool, c: &Class, code: &Code, loggers: &Loggers) -> Result<Shape> {
    let mut diagnostics = vec![];
    let mut hint = Vec::<u8>::new();
    let u = &code.units;
    let mut pc = 0;
    while pc < u.len() {
        let n = width(u, pc)?;
        let fixed = if let Some((size, _)) = diagnostic(p, c, &u[pc..], loggers) {
            diagnostics.push(trace::identity(p, &u[pc..pc + size])?);
            TRACE
        } else if hint.last().is_some_and(|h| h & ORDER != 0) {
            0
        } else {
            order(code, pc)
        };
        hint.push(format(u[pc], n) | fixed);
        pc += n;
    }
    Ok(Shape {
        locals: code
            .regs
            .checked_sub(code.ins)
            .ok_or("invalid reference register count")?,
        forms: hint,
        diagnostics,
    })
}

fn valid_hints(hints: &[u8]) -> bool {
    hints.iter().enumerate().all(|(i, &h)| {
        let form = h & FORM;
        match h & !FORM {
            0 => form <= NOT_IF,
            TRACE => matches!(form, forms::EXACT | 2 | 3),
            ASC | DESC => form == 1 && hints.get(i + 1) == Some(&1),
            _ => false,
        }
    })
}

fn same_layout(code: &Code, expected: &[u8]) -> Result<bool> {
    let mut pc = 0;
    for &hint in expected {
        let Some(&word) = code.units.get(pc) else {
            return Ok(false);
        };
        let n = width(&code.units, pc)?;
        if format(word, n) != hint & FORM || hint & ORDER != 0 && hint & ORDER != order(code, pc) {
            return Ok(false);
        }
        pc += n;
    }
    Ok(pc == code.units.len())
}

fn align(
    p: &Pool,
    c: &Class,
    source: &Code,
    shape: &Shape,
    loggers: &Loggers,
) -> Result<Option<Adjusted>> {
    let u = &source.units;
    if u.len() > MAX_UNITS {
        return Err("role code too large".into());
    }
    let expected = &shape.forms;
    let locals = source
        .regs
        .checked_sub(source.ins)
        .ok_or("invalid parameter window")?;
    let expanded = shape.locals == 1 && locals == 2;
    if !expanded && locals != shape.locals {
        return Err("changed local register count".into());
    }
    if !expanded && same_layout(source, expected)? {
        return Ok(None);
    }
    let mut graph = Flow::new(source);
    let mut logs = vec![];
    let mut existing = shape.diagnostics.iter();
    let mut cursor = 0;
    let mut pc = 0;
    let mut padding = 0;
    let mut receiver = None;
    let mut copies = Vec::new();
    while pc < u.len() {
        let n = width(u, pc)?;
        let hint = expected.get(cursor).copied();
        // A reference diagnostic stays in the ordinary instruction stream:
        // its strings, registers and arguments still participate in the anchor.
        if let Some((size, locals)) = diagnostic(p, c, &u[pc..], loggers) {
            let end = pc + size;
            let matches = hint.is_some_and(|v| v & TRACE != 0)
                && existing.as_slice().first() == Some(&trace::identity(p, &u[pc..end])?);
            if matches {
                existing.next();
            } else {
                if logs.len() >= MAX_LOGS
                    || source
                        .tries
                        .iter()
                        .any(|t| pc < (t.end as usize) && end > t.start as usize)
                {
                    return Err("unsupported diagnostic site".into());
                }
                logs.push(Trace {
                    pc: graph.units.len(),
                    words: u[pc..end].to_vec(),
                    locals,
                });
                pc = end;
                continue;
            }
        }
        if u[pc] == 0 && hint != Some(NOP) {
            padding += 1;
            if padding > 64 {
                return Err("excess stock padding".into());
            }
            pc += 1;
            continue;
        }
        // Width changes can add or remove one alignment word before data.
        if format(u[pc], n) == DATA && hint == Some(NOP) && expected.get(cursor + 1) == Some(&DATA)
        {
            graph.units.push(0);
            cursor += 1;
        }
        let wanted = *expected.get(cursor).ok_or("unexpected stock operation")?;
        let form = wanted & FORM;
        // Allow a short-lived local receiver between iget-object and its
        // consumer. Leave both old PCs unmapped to exclude alternate entry.
        // Any extra operand, liveness or control-flow change still fails.
        if let Some(src) = receiver.take() {
            if form == forms::LIST && matches!(u[pc] as u8, 0x07..=0x09) {
                let (tmp, size) = copied_receiver(&u[pc..], src, u32::from(locals))
                    .ok_or("unproven object copy")?;
                let call = pc + size;
                let mut list = Vec::new();
                let len = width(u, call)?;
                forms::emit(&u[call..call + len], forms::LIST, source.regs, &mut list)?;
                let mut args = arguments(&list).ok_or("invalid receiver call")?;
                if copies.len() >= MAX_LOGS
                    || args.next() != Some(tmp)
                    || args.any(|arg| arg == tmp)
                {
                    return Err("receiver copy changes arguments".into());
                }
                copies.push((graph.units.len(), tmp));
                list[2] = (list[2] & !15) | src;
                graph.units.extend(list);
                cursor += 1;
                pc = call + len;
                continue;
            }
        }
        if u[pc] as u8 == 0x54 {
            receiver = Some((u[pc] >> 8) & 15);
        }
        if matches!(form, IF | NOT_IF) && format(u[pc], n) == form ^ 1 {
            pc += graph.fold_condition(pc)?;
            cursor += 1;
            continue;
        }
        if wanted & ORDER != 0 {
            let actual = order(source, pc);
            if actual != 0 && actual != wanted & ORDER {
                // Deliberately leave the second PC unmapped. Any branch,
                // handler, or protected-range boundary there rejects the edit.
                graph.mark(pc);
                graph.units.extend([u[pc + 1], u[pc]]);
                cursor += 2;
                pc += 2;
                continue;
            }
        }
        graph.mark(pc);
        forms::emit(&u[pc..pc + n], form, source.regs, &mut graph.units)?;
        cursor += 1;
        pc += n;
    }
    if cursor != expected.len() || existing.next().is_some() {
        return Err("missing stock operations".into());
    }
    let mut code = graph.finish()?;
    for (start, reg) in copies {
        trace::scratch(&code, start, [reg; 2])?;
    }
    for log in &logs {
        log.check(&code)?
    }
    if expanded {
        if logs.is_empty() || logs.iter().any(|t| t.pc != 0) {
            return Err("extra local without an entry trace".into());
        }
        registers::rebase(&mut code, false)?;
    }
    Ok(Some(Adjusted {
        code,
        logs,
        expanded,
    }))
}
