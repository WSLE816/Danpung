// SPDX-License-Identifier: GPL-3.0-or-later
//! Host-only evidence. Use the device's resolver, then walk the unmodified
//! instruction streams. Do not serialize strings, payloads or file contents.
use crate::{model::*, rules};
use std::collections::HashMap;
use std::fmt::Write;
use std::path::Path;

pub fn inspect(plan: &Path, dex: &Path) -> Result<String> {
    let bytes = crate::binary::read(dex)?;
    crate::binary::dex_header(&bytes, false)?;
    let mut p = Pool::default();
    let classes = crate::reader::parse(&mut p, &bytes)?;
    let binding = rules::prepare(&mut p, &classes, &crate::binary::read(plan)?)?;
    let mut targets = HashMap::new();
    for (src, stock) in binding.targets {
        if targets
            .insert(stock, p.desc(p.methods[src], true))
            .is_some()
        {
            return Err("repeated audit target".into());
        }
    }
    let mut text = String::new();
    let mut totals = [0u64; 3];
    let mut methods = 0;
    let mut bodies = 0;
    let edits = targets.len();
    for c in &classes {
        for m in &c.methods {
            methods += 1;
            let Some(code) = &m.code else { continue };
            bodies += 1;
            let source = targets.remove(&m.id);
            if let Some(key) = &source {
                line(
                    &mut text,
                    format_args!("target\t{key}\t{}", p.desc(p.methods[m.id], true)),
                )?;
            }
            let u = &code.units;
            let mut pc = 0;
            while pc < u.len() {
                let n = width(u, pc)?;
                let op = u[pc] as u8;
                let effect = match op {
                    0x52..=0x58 | 0x60..=0x66 => Some((0, "read")),
                    0x59..=0x5f | 0x67..=0x6d => Some((1, "write")),
                    0x6e..=0x72 | 0x74..=0x78 => Some((2, "call")),
                    _ if matches!(reference(op), Some(Ref::Method | Ref::Field)) => {
                        return Err("audit requires normalized DEX".into())
                    }
                    _ => None,
                };
                if let Some((which, label)) = effect {
                    totals[which] += 1;
                    if source.is_some() {
                        let id = u[pc + 1];
                        let member = if which == 2 {
                            p.methods[id]
                        } else {
                            p.fields[id]
                        };
                        line(
                            &mut text,
                            format_args!("{label}\t{pc}\t{op:02x}\t{}", p.desc(member, which == 2)),
                        )?;
                    }
                }
                pc += n;
            }
        }
    }
    if !targets.is_empty() {
        return Err("missing audit body".into());
    }
    let [reads, writes, calls] = totals;
    line(
        &mut text,
        format_args!(
            "total\t{}\t{methods}\t{bodies}\t{edits}\t{reads}\t{writes}\t{calls}",
            classes.len()
        ),
    )?;
    Ok(text)
}

fn line(out: &mut String, args: std::fmt::Arguments<'_>) -> Result<()> {
    let start = out.len();
    out.write_fmt(args).map_err(|e| e.to_string())?;
    if out[start..].contains(['\n', '\r', '\0']) {
        return Err("invalid audit label".into());
    }
    out.push('\n');
    Ok(())
}
