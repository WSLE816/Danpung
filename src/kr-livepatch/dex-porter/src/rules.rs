// SPDX-License-Identifier: GPL-3.0-or-later
//! A plan is built once for a firmware generation. Its DEX contains only
//! additions and the inserted parts of edited methods. Retained instructions
//! (including reference operands) must come from the running car's ODEX.
use crate::{binary::*, hash, link::*, model::*, reader, writer};
use std::collections::{HashMap, HashSet};

const MAGIC: &[u8] = b"DNP1";
#[derive(Debug)]
struct Edit {
    signature: String,
    anchor: Anchor,
    spans: Vec<(u32, u32, u32)>,
    fixups: Vec<(u32, u16)>,
}
type Rules = HashMap<String, Vec<Edit>>;

#[cfg(feature = "tools")]
fn text(b: &mut Vec<u8>, v: &[u8]) {
    b.uleb(v.len() as u32);
    b.extend_from_slice(v)
}
fn string(r: &mut Reader) -> Result<String> {
    let n = r.count()?;
    String::from_utf8(r.get(n)?.to_vec()).map_err(|_| "invalid text in edit description".into())
}
fn key(p: &Pool, id: Id) -> String {
    let m = p.methods[id];
    format!("{}{}", p.text(m.name), p.prototype(m.sig))
}

#[cfg(feature = "tools")]
fn strip(p: &Pool, local: &HashSet<Id>, original: &Method, patched: &mut Method) -> Result<Edit> {
    let mut edit = Edit {
        signature: key(p, original.id),
        anchor: anchor(p, local, original)?,
        spans: vec![],
        fixups: vec![],
    };
    let base = &original.code.as_ref().ok_or("missing source")?.units;
    let dst = patched.code.as_mut().ok_or("missing fragment")?;
    let mut last = (0, 0);
    for (pc, event) in std::mem::take(&mut dst.debug).events {
        let DebugOp::Line(line) = event else {
            return Err("unexpected metadata in hook".into());
        };
        if line < 1 {
            return Err("bad provenance".into());
        }
        let old = (line - 1) as usize;
        let new = pc as usize;
        if old >= base.len() || new >= dst.units.len() || old < last.0 || new < last.1 {
            return Err("out of order source locations".into());
        }
        let len = width(base, old)?;
        let op = base[old] as u8;
        if len != width(&dst.units, new)? || op != dst.units[new] as u8 {
            return Err(format!(
                "compiler changed opcode at {old}->{new} ({op:02x} -> {:02x})",
                dst.units[new] as u8
            ));
        }
        for j in 0..len {
            let v = dst.units[new + j];
            if base[old + j] != v {
                if j == 1 && reference(op).is_some() {
                    return Err("unexpected reference in unmodified instruction".into());
                }
                edit.fixups.push((
                    (new + j) as u32,
                    u16::try_from(v).map_err(|_| "non-scalar relocation")?,
                ));
            }
            dst.units[new + j] = 0; // no OEM operation or operand in installed data
        }
        if let Some(previous) = edit.spans.last_mut().filter(|_| last == (old, new)) {
            previous.2 = previous.2.checked_add(len as u32).ok_or("span overflow")?;
        } else {
            edit.spans.push((old as u32, pc, len as u32))
        }
        last = (old + len, new + len);
    }
    Ok(edit)
}

#[cfg(feature = "tools")]
pub fn compile(
    p: &mut Pool,
    reference: &[Class],
    fragments: &mut [Class],
    spec: &str,
) -> Result<Vec<u8>> {
    let mut requested = std::collections::BTreeMap::<String, Vec<String>>::new();
    let mut current = None;
    let mut new_classes = HashSet::new();
    for row in spec.lines() {
        let (tag, s) = row.split_once(' ').ok_or("malformed edit key")?;
        match tag {
            "C" => {
                if requested.insert(s.to_owned(), vec![]).is_some() {
                    return Err("duplicate class".into());
                }
                current = Some(s);
            }
            "N" => {
                new_classes.insert(s);
                current = None
            }
            "K" => requested
                .get_mut(current.ok_or("orphan edit")?)
                .ok_or("missing edit class")?
                .push(s.to_owned()),
            _ => return Err("unknown edit".into()),
        }
    }
    let local = reference.iter().map(|c| c.ty).collect();
    let mut plan = Vec::new();
    plan.uleb(requested.len() as u32);
    if fragments.len() != requested.len() + new_classes.len() {
        return Err("incomplete fragment".into());
    }
    for (name, list) in requested {
        let ty = p.lookup(&name).ok_or("missing descriptor")?;
        let old = reference
            .iter()
            .find(|c| c.ty == ty)
            .ok_or("absent class")?;
        let class = fragments
            .iter_mut()
            .find(|c| c.ty == ty)
            .ok_or("absent fragment")?;
        text(&mut plan, name.as_bytes());
        plan.uleb(list.len() as u32);
        for name in list {
            let original = old
                .methods
                .iter()
                .find(|m| key(p, m.id) == name)
                .ok_or("missing target")?;
            let patch = class
                .methods
                .iter_mut()
                .find(|m| m.id == original.id)
                .ok_or("signature change")?;
            let e = strip(p, &local, original, patch)
                .map_err(|e| format!("{}: {e}", p.desc(p.methods[original.id], true)))?;
            text(&mut plan, e.signature.as_bytes());
            plan.extend_from_slice(&e.anchor.shape);
            plan.uleb(e.anchor.symbols.len() as u32);
            for s in e.anchor.symbols {
                text(&mut plan, s.as_bytes())
            }
            plan.uleb(e.spans.len() as u32);
            for (a, b, n) in e.spans {
                plan.uleb(a);
                plan.uleb(b);
                plan.uleb(n)
            }
            plan.uleb(e.fixups.len() as u32);
            for (i, x) in e.fixups {
                plan.uleb(i);
                plan.small(x)
            }
        }
    }
    let dependencies = imports(p, reference, fragments)?;
    plan.uleb(dependencies.len() as u32);
    for (name, flags) in dependencies {
        text(&mut plan, name.as_bytes());
        plan.word(flags);
    }
    let dex = writer::build(p, fragments)?;
    plan.word(dex.len() as u32);
    plan.extend_from_slice(&dex);
    let mut bytes = MAGIC.to_vec();
    bytes.word(plan.len() as u32);
    bytes.extend_from_slice(&hash::sha256(&plan));
    bytes.extend(miniz_oxide::deflate::compress_to_vec(&plan, 9));
    Ok(bytes)
}
struct Plan {
    rules: Rules,
    imports: Vec<(String, u32)>,
    fragments: Vec<Class>,
}
fn decode(p: &mut Pool, data: &[u8]) -> Result<Plan> {
    if !data.starts_with(MAGIC) || uint(data, 4)? > MAX || data.len() <= 40 {
        return Err("native format header".into());
    }
    let size = uint(data, 4)?;
    let bytes = miniz_oxide::inflate::decompress_to_vec_with_limit(&data[40..], size)
        .map_err(|_| "invalid deflate")?;
    if bytes.len() != size || hash::sha256(&bytes) != data[8..40] {
        return Err("corrupt native recipe".into());
    }
    let mut r = Reader::new(&bytes, 0)?;
    let mut rules = Rules::new();
    for _ in 0..r.count()? {
        let name = string(&mut r)?;
        let mut edits = vec![];
        for _ in 0..r.count()? {
            let mut e = Edit {
                signature: string(&mut r)?,
                anchor: Anchor {
                    shape: r.array()?,
                    symbols: vec![],
                },
                spans: vec![],
                fixups: vec![],
            };
            for _ in 0..r.count()? {
                e.anchor.symbols.push(string(&mut r)?)
            }
            for _ in 0..r.count()? {
                e.spans.push((r.uleb()?, r.uleb()?, r.uleb()?))
            }
            for _ in 0..r.count()? {
                e.fixups.push((r.uleb()?, r.small()?))
            }
            edits.push(e)
        }
        if rules.insert(name, edits).is_some() {
            return Err("duplicate edit group".into());
        }
    }
    let mut imports = Vec::new();
    for _ in 0..r.count()? {
        imports.push((string(&mut r)?, r.le()?))
    }
    let len = r.le()? as usize;
    let dex = r.get(len)?;
    if r.at != bytes.len() {
        return Err("trailing data".into());
    }
    dex_header(dex, false)?;
    Ok(Plan {
        rules,
        imports,
        fragments: reader::parse(p, dex)?,
    })
}

fn graft(old: &Method, patch: &mut Method, e: &Edit) -> Result<()> {
    let src = &old.code.as_ref().ok_or("no source code")?.units;
    let dst = &mut patch.code.as_mut().ok_or("no fragment code")?.units;
    let mut last = (0, 0);
    let mut retained = vec![false; dst.len()];
    let mut starts = vec![false; src.len()];
    let mut pc = 0;
    while pc < src.len() {
        starts[pc] = true;
        pc += width(src, pc)?;
    }
    let mut opcodes = vec![false; dst.len()];
    for &(i, j, n) in &e.spans {
        let (i, j, n) = (i as usize, j as usize, n as usize);
        if n == 0
            || i < last.0
            || j < last.1
            || starts.get(i) != Some(&true)
            || j > dst.len()
            || n > src.len() - i
            || n > dst.len() - j
            || dst[j..j + n].iter().any(|&x| x != 0)
        {
            return Err("invalid stock span".into());
        }
        let mut gap = last.1;
        while gap < j {
            gap += width(dst, gap)?;
        }
        if gap != j {
            return Err("fragment splits an instruction".into());
        }
        dst[j..j + n].copy_from_slice(&src[i..i + n]);
        let mut at = j;
        while at < j + n {
            let size = width(dst, at)?;
            if size > j + n - at {
                return Err("split instruction".into());
            }
            retained[at..at + size].fill(true);
            opcodes[at] = true;
            if reference(dst[at] as u8).is_some() {
                retained[at + 1] = false
            }
            at += size;
        }
        last = (i + n, j + n);
    }
    for &(at, value) in &e.fixups {
        let at = at as usize;
        if retained.get(at) != Some(&true) || opcodes[at] && dst[at] as u8 != value as u8 {
            return Err("invalid relocation".into());
        }
        retained[at] = false;
        dst[at] = value as u32;
    }
    Ok(())
}

pub fn apply(p: &mut Pool, classes: &mut Vec<Class>, data: &[u8]) -> Result<()> {
    let Plan {
        mut rules,
        imports,
        mut fragments,
    } = decode(p, data)?;
    if rules.is_empty() || fragments.is_empty() {
        return Err("empty native plan".into());
    }
    let mut stock: HashMap<_, _> = classes.iter().enumerate().map(|(i, c)| (c.ty, i)).collect();
    let local = stock.keys().copied().collect();
    let mut bindings = Bindings::default();
    let mut targets = HashMap::new();
    for c in &fragments {
        let Some(edits) = rules.get(p.text(c.ty)) else {
            continue;
        };
        let old = &classes[*stock.get(&c.ty).ok_or("missing target class")?];
        for e in edits {
            let method = c
                .methods
                .iter()
                .find(|m| key(p, m.id) == e.signature)
                .ok_or("missing hook method")?;
            let target = bindings.resolve(p, &local, old, method.id, &e.anchor)?;
            if targets.insert(method.id, target).is_some() {
                return Err("duplicate method edit".into());
            }
        }
    }
    bindings.require_imports(p, classes, &imports)?;
    bindings.relocate(p, &mut fragments)?;
    let mut touched = HashSet::new();
    for c in &mut fragments {
        let Some(edits) = rules.remove(p.text(c.ty)) else {
            if stock.contains_key(&c.ty) {
                return Err(format!("new class already present: {}", p.text(c.ty)));
            }
            continue;
        };
        let pos = stock
            .remove(&c.ty)
            .ok_or_else(|| format!("target missing {}", p.text(c.ty)))?;
        let old = &classes[pos];
        let mut changed = old.clone();
        changed.flags &= !0x30000;
        for m in &mut changed.methods {
            if let Some(code) = &mut m.code {
                // The source assembler emits same-address prologue/line markers
                // before the variable declarations on an edited class.
                code.debug.events.sort_by_key(|(pc, op)| {
                    (
                        *pc,
                        match op {
                            DebugOp::Prologue => 0,
                            DebugOp::Line(_) => 1,
                            _ => 2,
                        },
                    )
                });
            }
        }
        let mut used = HashSet::new();
        let mut replaced = HashSet::new();
        for edit in edits {
            let name = &edit.signature;
            let method = c
                .methods
                .iter_mut()
                .find(|m| key(p, m.id) == *name)
                .ok_or("missing hook method")?;
            let target = *targets.get(&method.id).ok_or("unresolved hook")?;
            if !used.insert(target) {
                return Err("duplicate hook".into());
            }
            let item = changed
                .methods
                .iter_mut()
                .find(|m| m.id == target)
                .ok_or_else(|| format!("missing method {}->{name}", p.text(c.ty)))?;
            graft(item, method, &edit)?;
            let mut body = method.clone();
            body.id = target;
            *item = body;
            replaced.insert(method.id);
        }
        for m in &c.methods {
            if replaced.contains(&m.id) {
                continue;
            }
            if changed.methods.iter().any(|x| x.id == m.id) {
                return Err("added method collision".into());
            }
            changed.methods.push(m.clone());
        }
        for f in &c.fields {
            if changed.fields.iter().any(|x| x.id == f.id) {
                return Err("added field collision".into());
            }
            changed.fields.push(f.clone());
        }
        touched.insert(c.ty);
        *c = changed;
    }
    if !rules.is_empty() {
        return Err("missing edit class".into());
    }
    classes.retain(|c| !touched.contains(&c.ty));
    let order = writer::class_order(p, &fragments)?;
    let mut moved: HashMap<_, _> = fragments.into_iter().map(|c| (c.ty, c)).collect();
    for id in order {
        classes.push(moved.remove(&id).ok_or("missing edited class")?)
    }
    Ok(())
}
