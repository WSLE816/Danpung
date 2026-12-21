// SPDX-License-Identifier: GPL-3.0-or-later
//! Read-only projection for recognizing roles before the full edit check.
//! No rewrite of the vehicle's code or of the evidence methods themselves.
use super::{diagnostic, forms, Loggers, MAX_LOGS};
use crate::model::*;
use std::borrow::Cow;

/// Only skip whole entry traces using local scratch registers. Do not admit
/// an arbitrary function called "log", a call result, or a trace in a try.
pub(crate) fn entry<'a>(
    p: &Pool,
    c: &Class,
    code: &'a Code,
    loggers: &Loggers,
) -> Option<&'a [u32]> {
    let free = u32::from(code.regs.checked_sub(code.ins)?);
    let mut input = code.units.as_slice();
    let mut count = 0;
    while let Some((size, locals)) = diagnostic(p, c, input, loggers) {
        count += 1;
        if count > MAX_LOGS || locals.iter().any(|&r| r >= free) {
            return None;
        }
        input = &input[size..];
        if input.first() == Some(&0) {
            input = &input[1..];
        }
        let end = code.units.len() - input.len();
        if code.tries.iter().any(|tr| (tr.start as usize) < end) {
            return None;
        }
    }
    Some(input)
}

/// Project only ranges with a lossless list representation. Both encodings
/// occupy three words. Keeping offsets stable lets the same register and
/// instruction-boundary checks work for producer and consumer windows.
pub(crate) fn fold_calls(words: &[u32], regs: u16) -> Result<Cow<'_, [u32]>> {
    let mut out = Cow::Borrowed(words);
    let mut compact = Vec::new();
    let mut at = 0;
    while at < words.len() {
        let size = width(words, at)?;
        if matches!(words[at] as u8, 0x74..=0x78) {
            compact.clear();
            if forms::emit(&words[at..at + size], forms::LIST, regs, &mut compact).is_ok() {
                if compact.len() != size {
                    return Err("changed range call length".into());
                }
                out.to_mut()[at..at + size].copy_from_slice(&compact);
            }
        }
        at += size;
    }
    Ok(out)
}

/// A narrow wrapper may widen a literal without changing its destination
/// or any value bits. Other operations of the same width are not literals.
pub(crate) fn narrow_literal(words: &[u32], regs: u16) -> Option<(u32, &[u32])> {
    if !matches!(*words.first()? as u8, 0x12..=0x14) {
        return None;
    }
    let n = width(words, 0).ok()?;
    let mut out = Vec::new();
    forms::emit(&words[..n], 1, regs, &mut out).ok()?;
    Some((*out.first()?, &words[n..]))
}

/// Decode a single object copy. An alias is evidence only while it
/// still carries the same value and has not replaced a parameter.
pub(crate) fn copied_receiver(words: &[u32], value: u32, free: u32) -> Option<(u32, usize)> {
    let (&op, tail) = words.split_first()?;
    let (dst, src, n) = match (op as u8, tail) {
        (0x07, _) => ((op >> 8) & 15, op >> 12, 1),
        (0x08, [a, ..]) => (op >> 8, *a, 2),
        (0x09, [a, b, ..]) if op == 9 => (*a, *b, 3),
        _ => return None,
    };
    (src == value && dst < free && dst < 16 && dst != src).then_some((dst, n))
}

/// Verify a read-only evidence chain. In addition to the exact arguments
/// reject a branch, switch arm, handler or protected boundary entering it.
/// This is needed only when an instruction separates the read and the call.
pub(crate) fn straight_line(code: &Code, read: usize, call: usize) -> bool {
    if !code.tries.is_empty() || code.units.len() > super::MAX_UNITS {
        return false;
    }
    let mut projection = super::Flow::new(code);
    let mut at = 0;
    while at < code.units.len() {
        let Ok(n) = width(&code.units, at) else {
            return false;
        };
        if at <= read || at > call {
            projection.mark(at);
        }
        projection.units.extend_from_slice(&code.units[at..at + n]);
        at += n;
    }
    projection.finish().is_ok()
}

/// A virtual/interface call carries the receiver in its first argument.
/// Remaining words include both halves of each wide parameter.
pub(crate) fn arguments(call: &[u32]) -> Option<impl Iterator<Item = u32>> {
    let [op, _, word, ..] = call else {
        return None;
    };
    let count = *op >> 12;
    let args = *word | ((*op & 0xf00) << 8);
    if !matches!(*op as u8, 0x6e | 0x72) || !(1..=5).contains(&count) || args >> (4 * count) != 0 {
        return None;
    }
    Some((0..count).map(move |i| (args >> (4 * i)) & 15))
}
