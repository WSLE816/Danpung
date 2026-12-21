// SPDX-License-Identifier: GPL-3.0-or-later
//! PC-only regression. Move method definitions and the DEX operands that
//! refer to them together. Neither an edited system image nor a patch file
//! is written. The probe exercises the shipping planner, not an imitation.
use crate::{binary, link, model::*, reader, rules, writer};
use std::collections::{HashMap, HashSet};
use std::fmt::Write;
use std::path::Path;
pub(crate) mod drift;

struct Rename {
    source: Id,
    renamed: Id,
    owner: usize,
    method: usize,
    // Only real instruction boundaries in the original methods.
    uses: Vec<(usize, usize, usize)>,
}

impl Rename {
    fn switch(&self, classes: &mut [Class], forward: bool) -> Result<()> {
        let (from, to) = if forward {
            (self.source, self.renamed)
        } else {
            (self.renamed, self.source)
        };
        let id = &mut classes[self.owner].methods[self.method].id;
        if *id != from {
            return Err("definition changed during replay".into());
        }
        *id = to;
        for &(c, m, pc) in &self.uses {
            let code = classes[c].methods[m]
                .code
                .as_mut()
                .ok_or("missing replay caller")?;
            let id = &mut code.units[pc + 1];
            if *id != from {
                return Err("caller changed during replay".into());
            }
            *id = to;
        }
        Ok(())
    }
}

fn changes(p: &mut Pool, classes: &[Class], targets: &HashMap<Id, Id>) -> Result<Vec<Rename>> {
    let selected: HashSet<_> = targets
        .values()
        .copied()
        .filter(|id| link::short(p.text(p.methods[*id].name)))
        .collect();
    let mut index = HashMap::new();
    let mut result = Vec::new();
    let mut aliases = (b'A'..=b'Z')
        .flat_map(|a| (b'a'..=b'z').map(move |b| format!("z{}{}", a as char, b as char)));
    for (i, c) in classes.iter().enumerate() {
        for (j, m) in c.methods.iter().enumerate() {
            if !selected.contains(&m.id) {
                continue;
            }
            // Reserve a previously unused symbol so a change cannot be a no-op.
            let name = aliases
                .find(|s| p.lookup(s).is_none())
                .ok_or("not enough synthetic names")?;
            let name = p.sid(name.as_bytes());
            let renamed = p.methods.intern(Member {
                name,
                ..p.methods[m.id]
            });
            if index.insert(m.id, result.len()).is_some() {
                return Err("duplicate replay source".into());
            }
            result.push(Rename {
                source: m.id,
                renamed,
                owner: i,
                method: j,
                uses: vec![],
            });
        }
    }
    if result.len() != selected.len() {
        return Err("missing replay targets".into());
    }
    for (i, c) in classes.iter().enumerate() {
        for (j, m) in c.methods.iter().enumerate() {
            let Some(code) = &m.code else { continue };
            let mut pc = 0;
            while pc < code.units.len() {
                let n = width(&code.units, pc)?;
                if reference(code.units[pc] as u8) == Some(Ref::Method) {
                    if let Some(&slot) = index.get(&code.units[pc + 1]) {
                        result[slot].uses.push((i, j, pc));
                    }
                }
                pc += n;
            }
        }
    }
    Ok(result)
}

fn check(
    p: &mut Pool,
    classes: &[Class],
    plan: &[u8],
    expected: &HashMap<Id, Id>,
    moved: &[Rename],
) -> Result<()> {
    let actual = rules::prepare(p, classes, plan)?;
    if actual.targets.len() != expected.len() {
        return Err("replay target count changed".into());
    }
    for (&id, &old) in expected {
        let wanted = moved
            .iter()
            .find(|r| r.source == old)
            .map_or(old, |r| r.renamed);
        if actual.targets.get(&id) != Some(&wanted) {
            return Err(format!(
                "incorrect binding: {}",
                p.desc(p.methods[id], true)
            ));
        }
    }
    Ok(())
}

pub(super) fn replay(plan: &Path, file: &Path) -> Result<String> {
    let mut p = Pool::default();
    let stock = binary::read(file)?;
    binary::dex_header(&stock, false)?;
    let mut classes = reader::parse(&mut p, &stock)?;
    let plan = binary::read(plan)?;
    let targets = rules::prepare(&mut p, &classes, &plan)?.targets;
    let changes = changes(&mut p, &classes, &targets)?;
    let mut report = String::new();
    let mut refs = 0;
    for one in &changes {
        one.switch(&mut classes, true)?;
        check(&mut p, &classes, &plan, &targets, std::slice::from_ref(one))
            .map_err(|e| format!("{}: {e}", p.desc(p.methods[one.source], true)))?;
        one.switch(&mut classes, false)?;
        refs += one.uses.len();
        writeln!(
            report,
            "rename\t{}\t{}\t{}",
            p.desc(p.methods[one.source], true),
            p.text(p.methods[one.renamed].name),
            one.uses.len()
        )
        .map_err(|e| e.to_string())?;
    }
    check(&mut p, &classes, &plan, &targets, &[])?;
    for one in &changes {
        one.switch(&mut classes, true)?;
    }
    check(&mut p, &classes, &plan, &targets, &changes)?;
    // Finish the combined pass through the real graft and DEX writer.
    rules::apply(&mut p, &mut classes, &plan)?;
    let output = writer::build(&mut p, &mut classes)?;
    binary::dex_header(&output, false)?;
    let mut roundtrip = Pool::default();
    let restored = reader::parse(&mut roundtrip, &output)?;
    let stale: HashSet<_> = changes
        .iter()
        .map(|r| p.desc(p.methods[r.source], true))
        .collect();
    let mut wanted: HashSet<_> = changes
        .iter()
        .map(|r| p.desc(p.methods[r.renamed], true))
        .collect();
    // A stale invoke (including one from an inserted fragment) can survive
    // a correctly renamed definition. Check the entire emitted method table.
    for &member in &roundtrip.methods.items {
        if stale.contains(&roundtrip.desc(member, true)) {
            return Err("old method reference retained".into());
        }
    }
    for c in &restored {
        for method in &c.methods {
            let descriptor = roundtrip.desc(roundtrip.methods[method.id], true);
            wanted.remove(&descriptor);
        }
    }
    if !wanted.is_empty() {
        return Err("lost replay method in output".into());
    }
    writeln!(
        report,
        "verified\t{}\t{}\t{}\t{}",
        targets.len(),
        changes.len(),
        refs,
        binary::sha(&output)
    )
    .map_err(|e| e.to_string())?;
    Ok(report)
}
