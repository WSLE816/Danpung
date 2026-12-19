// SPDX-License-Identifier: GPL-3.0-or-later
//! Deoptimization for KitKat/Dalvik. Lattice elements represent reference
//! types only. The distinguished bottom element is not a class; a quick
//! access must have a concrete class after the control-flow fixpoint.
use crate::{hierarchy::Hierarchy, model::*};
use std::collections::{HashMap, VecDeque};
const NULL: Id = NONE - 1;

fn field_opcode(p: &Pool, op: u8, id: Id) -> Result<u8> {
    let kind = match p.kind(p.fields[id].sig) {
        b'I' | b'F' => 0,
        b'J' | b'D' => 1,
        b'L' | b'[' => 2,
        b'Z' => 3,
        b'B' => 4,
        b'C' => 5,
        b'S' => 6,
        _ => return Err("bad field type".into()),
    };
    let (base, group) = match op {
        0xe3 | 0xf2 => (0x52, 0),
        0xe8 | 0xf3 => (0x52, 1),
        0xe7 | 0xf4 => (0x52, 2),
        0xe4 | 0xf5 => (0x59, 0),
        0xe9 | 0xf6 => (0x59, 1),
        0xfc | 0xf7 => (0x59, 2),
        0xe5 => (0x60, 0),
        0xea => (0x60, 1),
        0xfd => (0x60, 2),
        0xe6 => (0x67, 0),
        0xeb => (0x67, 1),
        0xfe => (0x67, 2),
        _ => return Err("unknown field opcode".into()),
    };
    if group != if kind < 3 { kind } else { 0 } {
        return Err(format!("incompatible optimized field op {op:x}"));
    }
    Ok(base + kind)
}

/// Dalvik 036 uses the argument word count to distinguish overloaded inline slots.
fn inline(p: &mut Pool, index: u32, argc: u32) -> Result<(u8, Id)> {
    let lib = match index {
        0 => "Lorg/apache/harmony/dalvik/NativeTestTarget;",
        1..=6 => "Ljava/lang/String;",
        7..=15 => "Ljava/lang/Math;",
        16..=18 => "Ljava/lang/Float;",
        19..=21 => "Ljava/lang/Double;",
        22..=28 => "Ljava/lang/StrictMath;",
        _ => return Err("unknown inline index".into()),
    };
    let (name, params, ret) = match index {
        0 => ("emptyInlineMethod", "", "V"),
        1 => ("charAt", "I", "C"),
        2 => ("compareTo", "L", "I"),
        3 => ("equals", "O", "Z"),
        4 if argc == 2 => ("indexOf", "I", "I"),
        4 if argc == 3 => ("fastIndexOf", "II", "I"),
        5 if argc == 3 => ("indexOf", "II", "I"),
        5 if argc == 1 => ("isEmpty", "", "Z"),
        6 => ("length", "", "I"),
        7 | 22 => ("abs", "I", "I"),
        8 | 23 => ("abs", "J", "J"),
        9 | 24 => ("abs", "F", "F"),
        10 | 25 => ("abs", "D", "D"),
        11 | 26 => ("min", "II", "I"),
        12 | 27 => ("max", "II", "I"),
        13 | 28 => ("sqrt", "D", "D"),
        14 => ("cos", "D", "D"),
        15 => ("sin", "D", "D"),
        16 => ("floatToIntBits", "F", "I"),
        17 => ("floatToRawIntBits", "F", "I"),
        18 => ("intBitsToFloat", "I", "F"),
        19 => ("doubleToLongBits", "D", "J"),
        20 => ("doubleToRawLongBits", "D", "J"),
        21 => ("longBitsToDouble", "J", "D"),
        _ => return Err("unexpected inline shape".into()),
    };
    let op = if name == "fastIndexOf" {
        0x70
    } else if (1..=6).contains(&index) {
        0x6e
    } else {
        0x71
    };
    let args = params
        .bytes()
        .map(|c| match c {
            b'L' => p.sid(b"Ljava/lang/String;"),
            b'O' => p.sid(b"Ljava/lang/Object;"),
            _ => p.sid(&[c]),
        })
        .collect();
    let ret = p.sid(ret.as_bytes());
    let sig = p.protos.intern(Proto { ret, args });
    if p.words(sig) + u32::from(op != 0x71) != argc {
        return Err("bad inline argument count".into());
    }
    let (owner, name) = (p.sid(lib.as_bytes()), p.sid(name.as_bytes()));
    Ok((op, p.methods.intern(Member { owner, name, sig })))
}
fn simple(p: &mut Pool, u: &mut [u32], i: usize) -> Result<()> {
    let op = u[i] as u8;
    let high = u[i] & 0xff00;
    match op {
        0xe3..=0xeb | 0xfc..=0xfe => u[i] = high | u32::from(field_opcode(p, op, u[i + 1])?),
        0xee | 0xef => {
            let range = op == 0xef;
            let (opc, id) = inline(p, u[i + 1], high >> if range { 8 } else { 12 })?;
            u[i] = high | u32::from(opc + if range { 6 } else { 0 });
            u[i + 1] = id;
        }
        0xf0 => u[i] = if u[i + 2] < 16 { 0x1070 } else { 0x0176 },
        0xf1 => u[i] = 0x0e,
        _ => (),
    }
    Ok(())
}
fn can_throw(op: u8) -> bool {
    matches!(op,0x1a..=0x27|0x44..=0x72|0x74..=0x78|0x93|0x94|0x9e|0x9f|0xb3|0xb4|0xbe|0xbf|0xd3|0xd4|0xdb|0xdc|0xf2..=0xfb)
}
fn resolve(
    p: &mut Pool,
    env: &mut Hierarchy,
    owner: Id,
    u: &[u32],
    pc: usize,
    regs: &[Id],
) -> Result<Option<(u8, Id)>> {
    let op = u[pc] as u8;
    let reg = match op {
        0xf2..=0xf7 => u[pc] >> 12,
        0xf8 | 0xfa => u[pc + 2] & 15,
        0xf9 | 0xfb => u[pc + 2],
        _ => return Err("expected quick reference".into()),
    } as usize;
    let receiver = *regs.get(reg).ok_or("quick receiver out of bounds")?;
    if receiver == NONE || receiver == NULL {
        return Ok(None);
    }
    let slot = u[pc + 1];
    if op <= 0xf7 {
        let field = env.field(p, owner, receiver, slot)?;
        Ok(Some((field_opcode(p, op, field)?, field)))
    } else {
        let id = env.method(p, owner, receiver, slot, op >= 0xfa)?;
        let normal = if op >= 0xfa { 0x6f } else { 0x6e };
        Ok(Some((normal + if op & 1 != 0 { 6 } else { 0 }, id)))
    }
}

struct Flow {
    regs: Vec<Option<Box<[Id]>>>,
    queue: VecDeque<usize>,
    queued: Vec<bool>,
    starts: Vec<bool>,
    left: usize,
}
impl Flow {
    fn send(&mut self, p: &mut Pool, h: &mut Hierarchy, idx: i64, src: &[Id]) -> Result<()> {
        if idx < 0 || self.starts.get(idx as usize) != Some(&true) {
            return Err(format!("invalid edge to {idx}"));
        }
        let i = idx as usize;
        let changed = match &mut self.regs[i] {
            None => {
                self.regs[i] = Some(src.into());
                true
            }
            Some(old) => {
                let mut any = false;
                for (x, &y) in old.iter_mut().zip(src) {
                    if *x != y {
                        let v = if *x == NULL {
                            y
                        } else if y == NULL {
                            *x
                        } else {
                            h.merge(p, *x, y)
                        };
                        if v != *x {
                            *x = v;
                            any = true;
                        }
                    }
                }
                any
            }
        };
        if changed && !self.queued[i] {
            self.queue.push_back(i);
            self.queued[i] = true;
        }
        Ok(())
    }
}

pub fn pair(u: &[u32], at: usize) -> i32 {
    (u[at] | u[at + 1] << 16) as i32
}

fn analyze(p: &mut Pool, h: &mut Hierarchy, m: Member, flags: u32, c: &mut Code) -> Result<bool> {
    let u = &mut c.units;
    let mut i = 0;
    let mut quick = vec![];
    let mut starts = vec![false; u.len()];
    while i < u.len() {
        let w = width(u, i)?;
        starts[i] = true;
        match u[i] as u8 {
            0xf2..=0xfb => quick.push(i),
            0xe3..=0xff => simple(p, u, i)?,
            _ => {}
        }
        i += w;
    }
    if quick.is_empty() {
        return Ok(false);
    }
    let n = c.regs as usize;
    if (n + 1).saturating_mul(u.len()) > 8_000_000 {
        return Err("large flow graph".into());
    }
    let mut flow = Flow {
        regs: vec![None; u.len()],
        queue: VecDeque::new(),
        queued: vec![false; u.len()],
        starts,
        left: u.len() * 64,
    };
    let mut entry = vec![NONE; n + 1];
    let mut slot = n.checked_sub(c.ins as usize).ok_or("invalid parameter count")?;
    if flags & STATIC == 0 {
        *entry.get_mut(slot).ok_or("missing receiver register")? = m.owner;
        slot += 1
    }
    for &t in &p.protos[m.sig].args {
        if p.reference(t) {
            *entry.get_mut(slot).ok_or("invalid parameter register")? = t;
        }
        slot += 1 + usize::from(p.wide(t));
    }
    if slot != n {
        return Err("inconsistent parameter words".into());
    }
    let mut exceptions = HashMap::new();
    let throwable = p.sid(b"Ljava/lang/Throwable;");
    for t in &c.tries {
        for &(mut ty, pc) in &t.handlers {
            if ty == NONE {
                ty = throwable
            }
            let current = exceptions.entry(pc as usize).or_insert(NONE);
            *current = h.merge(p, *current, ty)
        }
    }
    flow.send(p, h, 0, &entry)?;
    let mut r = entry;
    while let Some(pc) = flow.queue.pop_front() {
        if flow.left == 0 {
            return Err("non-converging analysis".into());
        }
        flow.left -= 1;
        *flow.queued.get_mut(pc).ok_or("invalid queued pc")? = false;
        let state = flow.regs.get(pc).and_then(Option::as_deref)
            .filter(|regs| regs.len() == r.len()).ok_or("missing flow state")?;
        r.copy_from_slice(state);
        let word = u[pc];
        let op = word as u8;
        let next = pc + width(u, pc)?;
        if can_throw(op) {
            for t in &c.tries {
                if t.start as usize <= pc && pc < (t.end as usize) {
                    for &(_, handler) in &t.handlers {
                        flow.send(p, h, handler.into(), &r)?
                    }
                }
            }
        }
        let a = (word >> 8) as usize;
        let lo = a & 15;
        let hi = a >> 4;
        let result = r[n];
        r[n] = NONE;
        let (op, id) = if (0xf2..=0xfb).contains(&op) {
            match resolve(p, h, m.owner, u, pc, &r) {
                Ok(Some(v)) => v,
                Ok(None) => continue, // re-evaluate after the next join
                Err(msg) => return Err(format!("{msg}, pc={pc}")),
            }
        } else if reference(op).is_some() {
            (op, u[pc + 1])
        } else {
            (op, NONE)
        };
        let assign = match op {
            0x07 => Some((lo, *r.get(hi).ok_or("bad move-object")?)),
            0x08 => Some((a, *r.get(u[pc + 1] as usize).ok_or("bad move/from16")?)),
            0x09 => Some((
                u[pc + 1] as usize,
                *r.get(u[pc + 2] as usize).ok_or("bad move/16")?,
            )),
            0x0c => Some((a, result)),
            0x0d => Some((a, *exceptions.get(&pc).ok_or("missing exception")?)),
            0x1a | 0x1b => Some((a, p.sid(b"Ljava/lang/String;"))),
            0x1c => Some((a, p.sid(b"Ljava/lang/Class;"))),
            0x1f | 0x22 => Some((a, id)),
            0x23 => Some((lo, id)),
            0x24 | 0x25 => {
                r[n] = id;
                None
            }
            0x46 => {
                let array = *r.get((u[pc + 1] & 255) as usize).ok_or("array register")?;
                let v = if array < NULL && p.kind(array) == b'[' {
                    let s = p.bytes(array);
                    if s.len() < 2 {
                        return Err("bad array type".into());
                    }
                    p.element(array, 1)
                } else {
                    NONE
                };
                Some((a, v))
            }
            0x54 => Some((lo, p.fields[id].sig)),
            0x62 => Some((a, p.fields[id].sig)),
            0x6e..=0x72 | 0x74..=0x78 => {
                let ty = p.protos[p.methods[id].sig].ret;
                if p.reference(ty) {
                    r[n] = ty
                }
                None
            }
            0x12 if hi == 0 => Some((lo, NULL)),
            0x13 if u[pc + 1] == 0 => Some((a, NULL)),
            0x01
            | 0x04
            | 0x12
            | 0x20
            | 0x21
            | 0x52..=0x58
            | 0x7b..=0x8f
            | 0xb0..=0xcf
            | 0xd0..=0xd7 => Some((lo, NONE)),
            0x02
            | 0x05
            | 0x0a
            | 0x0b
            | 0x13..=0x19
            | 0x2d..=0x31
            | 0x44..=0x4a
            | 0x60..=0x66
            | 0x90..=0xaf
            | 0xd8..=0xe2 => Some((a, NONE)),
            0x03 | 0x06 => Some((u[pc + 1] as usize, NONE)),
            _ => None,
        };
        if let Some((reg, value)) = assign {
            if reg >= n {
                return Err("invalid destination register".into());
            }
            r[reg] = value;
        }
        if matches!(op, 0x0e..=0x11 | 0x27) {
            continue;
        }
        let target = match op {
            0x28 => Some((a as i8) as i32),
            0x29 | 0x32..=0x3d => Some(u[pc + 1] as i16 as i32),
            0x2a => Some(pair(u, pc + 1)),
            _ => None,
        };
        if let Some(rel) = target {
            flow.send(p, h, pc as i64 + rel as i64, &r)?;
            if (0x28..=0x2a).contains(&op) {
                continue;
            }
        }
        if op == 0x2b || op == 0x2c {
            let data = (pc as i64 + i64::from(pair(u, pc + 1))) as usize;
            let tag = if op == 0x2b { 0x100 } else { 0x200 };
            if u.get(data) != Some(&tag) {
                return Err("missing switch table".into());
            }
            width(u, data)?;
            let count = u[data + 1] as usize;
            let table = data + if op == 0x2b { 4 } else { 2 + 2 * count };
            for j in 0..count {
                flow.send(p, h, pc as i64 + i64::from(pair(u, table + 2 * j)), &r)?;
            }
        }
        if next < u.len() {
            flow.send(p, h, next as i64, &r)?
        }
    }
    let mut throws = vec![];
    for pos in quick {
        let regs = flow.regs[pos]
            .as_ref()
            .ok_or_else(|| format!("unreachable optimized op {pos}"))?;
        let receiver = match u[pos] as u8 {
            0xf8 | 0xfa => u[pos + 2] & 15,
            0xf9 | 0xfb => u[pos + 2],
            _ => u[pos] >> 12,
        };
        if regs.get(receiver as usize) == Some(&NULL) {
            // A provably null receiver throws NPE before the slot can be used.
            // A missing class, unknown type or unknown slot is never handled here.
            if receiver > 255 {
                return Err("null receiver not encodable".into());
            }
            throws.push((pos, receiver));
            continue;
        }
        let (opcode, idx) = resolve(p, h, m.owner, u, pos, regs)?
            .ok_or_else(|| format!("unresolved optimized receiver pc={pos}"))?;
        u[pos] = u[pos] & 0xff00 | u32::from(opcode);
        u[pos + 1] = idx;
    }
    if throws.is_empty() {
        return Ok(false);
    }
    shorten_null_calls(c, &throws)?;
    Ok(true)
}

fn shorten_null_calls(code: &mut Code, throws: &[(usize, u32)]) -> Result<()> {
    let u = &code.units;
    let mut targets = vec![NONE; u.len() + 1];
    let mut out = Vec::with_capacity(u.len());
    let mut pc = 0;
    let mut branches = Vec::new();
    while pc < u.len() {
        targets[pc] = out.len() as u32;
        let n = width(u, pc)?;
        let word = u[pc];
        if let Some((_, reg)) = throws.iter().find(|(k, _)| *k == pc) {
            out.push(0x27 | reg << 8);
        } else {
            let delta = match word as u8 {
                0x28 => Some((word >> 8) as i8 as i32),
                0x29 | 0x32..=0x3d => Some(u[pc + 1] as i16 as i32),
                0x2a | 0x26 => Some(pair(u, pc + 1)),
                0x2b | 0x2c => return Err("switch in null-call rewrite".into()),
                _ => None,
            };
            if let Some(d) = delta {
                branches.push((out.len(), pc as i64 + d as i64, n))
            }
            if word == 0x300 && out.len() % 2 != 0 {
                return Err("array alignment on null-call rewrite".into());
            }
            out.extend_from_slice(&u[pc..pc + n]);
        }
        pc += n;
    }
    targets[pc] = out.len() as u32;
    let address = |v: usize| {
        targets
            .get(v)
            .copied()
            .filter(|&x| x != NONE)
            .ok_or("invalid relocation")
    };
    for (at, dest, n) in branches {
        let rel = address(dest as usize)? as i32 - at as i32;
        match n {
            1 => {
                out[at] = 0x28
                    | u32::from(u8::from_le_bytes(
                        i8::try_from(rel)
                            .map_err(|_| "goto overflow")?
                            .to_le_bytes(),
                    )) << 8
            }
            2 => out[at + 1] = i16::try_from(rel).map_err(|_| "branch overflow")? as u16 as u32,
            _ => {
                out[at + 1] = rel as u16 as u32;
                out[at + 2] = rel as u32 >> 16;
            }
        }
    }
    for tr in &mut code.tries {
        tr.start = address(tr.start as usize)?;
        tr.end = address(tr.end as usize)?;
        for (_, addr) in &mut tr.handlers {
            *addr = address(*addr as usize)?;
        }
    }
    for (a, _) in &mut code.debug.events {
        *a = address(*a as usize)?;
    }
    code.units = out;
    Ok(())
}

pub fn normalize(p: &mut Pool, classes: &mut [Class], mut env: Hierarchy) -> Result<()> {
    let mut expanded = std::collections::HashSet::new();
    for c in classes.iter_mut() {
        for m in &mut c.methods {
            let member = p.methods[m.id];
            if let Some(code) = &mut m.code {
                if analyze(p, &mut env, member, m.flags, code)
                    .map_err(|msg| format!("{}: {msg}", p.desc(member, true)))?
                {
                    c.flags &= !0x30000;
                    expanded.insert(c.ty);
                }
            }
        }
    }
    // Materialized exception bodies are interned after untouched classes.
    // This also fixes first-use ordering of prototype parameter lists.
    classes.sort_by(
        |a, b| match (expanded.contains(&a.ty), expanded.contains(&b.ty)) {
            (true, true) => p.cmp_str(a.ty, b.ty),
            (x, y) => x.cmp(&y),
        },
    );
    Ok(())
}
