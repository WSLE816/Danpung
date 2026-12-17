// SPDX-License-Identifier: GPL-3.0-or-later
// DEX035 reader. Only references needed after parsing are interned.
use crate::binary::*;
use crate::model::*;
use std::collections::{HashMap, HashSet};

fn get<T: Copy>(table: &[T], idx: u32) -> Result<T> {
    table
        .get(idx as usize)
        .copied()
        .ok_or_else(|| format!("index {idx} outside table ({})", table.len()))
}
fn nullable(table: &[Id], idx: u32) -> Result<Id> {
    if idx == NONE {
        Ok(NONE)
    } else {
        get(table, idx)
    }
}
#[derive(Default)]
struct Image<'a> {
    data: &'a [u8],
    strings: Vec<Id>,
    types: Vec<Id>,
    protos: Vec<Id>,
    fields: Vec<Id>,
    methods: Vec<Id>,
}

pub fn parse(p: &mut Pool, b: &[u8]) -> Result<Vec<Class>> {
    let mut img = Image {
        data: b,
        ..Default::default()
    };
    img.types_and_protos(p, false)?;
    for off in img.table(80, 8)?.step_by(8) {
        let (owner, sig, name) = img.member(off, false)?;
        img.fields.push(p.fields.intern(Member {
            owner,
            name: get(&img.strings, name)?,
            sig,
        }));
    }
    for off in img.table(88, 8)?.step_by(8) {
        let (owner, sig, name) = img.member(off, true)?;
        img.methods.push(p.methods.intern(Member {
            owner,
            name: get(&img.strings, name)?,
            sig,
        }));
    }
    img.classes(p)
}

// Class data uses deltas within each of the four independently sorted member groups.
fn next_member(r: &mut Reader, previous: u32, first: bool) -> Result<u32> {
    let diff = r.uleb()?;
    if !first && diff == 0 {
        return Err("duplicate member".into());
    }
    previous
        .checked_add(diff)
        .ok_or_else(|| "bad member index".into())
}

pub struct Definition {
    pub flags: u32,
    pub parent: Id,
    pub interfaces: Vec<Id>,
    pub instance: Vec<Id>,
    pub virtuals: Vec<Id>,
}

// Boot files only supply the layout of instances and virtual dispatch. Validate even
// the unused rows, but keep their names borrowed until a layout needs them. No view
// or reference into a boot file survives this call.
pub fn boot(p: &mut Pool, b: &[u8], mut declare: impl FnMut(Id, Definition)) -> Result<()> {
    let mut img = Image {
        data: b,
        ..Default::default()
    };
    let names = img.types_and_protos(p, true)?;
    let members = |method| -> Result<Vec<_>> {
        img.table(if method { 88 } else { 80 }, 8)?
            .step_by(8)
            .map(|off| {
                let (owner, sig, name) = img.member(off, method)?;
                Ok((owner, sig, get(&names, name)?))
            })
            .collect()
    };
    let fields = members(false)?;
    let methods = members(true)?;
    let mut seen = HashSet::new();
    for off in img.table(96, 32)?.step_by(32) {
        let ty = get(&img.types, int(b, off)?)?;
        if !seen.insert(ty) {
            return Err("duplicate class".into());
        }
        let mut def = Definition {
            flags: int(b, off + 4)?,
            parent: nullable(&img.types, int(b, off + 8)?)?,
            interfaces: img.list(uint(b, off + 12)?)?,
            instance: vec![],
            virtuals: vec![],
        };
        let file = int(b, off + 16)?;
        if file != NONE {
            get(&names, file)?;
        }
        let data = uint(b, off + 24)?;
        if data != 0 {
            let mut r = Reader::new(b, data)?;
            let sizes = [r.count()?, r.count()?, r.count()?, r.count()?];
            Reader::new(b, uint(b, off + 28)?)?;
            for (k, n) in sizes.into_iter().enumerate() {
                let mut idx = 0;
                for j in 0..n {
                    idx = next_member(&mut r, idx, j == 0)?;
                    let flags = r.uleb()?;
                    if k < 2 {
                        let (owner, sig, name) = get(&fields, idx)?;
                        if owner != ty || (flags & STATIC != 0) != (k == 0) {
                            return Err("invalid field definition".into());
                        }
                        if k == 1 {
                            let name = p.sid(name);
                            def.instance
                                .push(p.fields.intern(Member { owner, name, sig }));
                        }
                    } else {
                        let (owner, sig, name) = get(&methods, idx)?;
                        if owner != ty {
                            return Err("invalid method definition".into());
                        }
                        r.uleb()?; // code_off, not loaded for layout
                        if k == 3 {
                            let name = p.sid(name);
                            def.virtuals
                                .push(p.methods.intern(Member { owner, name, sig }));
                        }
                    }
                }
            }
        }
        declare(ty, def);
    }
    Ok(())
}

impl<'a> Image<'a> {
    fn table(&self, h: usize, entry: usize) -> Result<std::ops::Range<usize>> {
        let len = uint(self.data, h)?;
        let off = uint(self.data, h + 4)?;
        let limit = if h == 56 { 262144 } else { 65536 };
        if len > limit || len != 0 && (off < 112 || !off.is_multiple_of(4)) {
            return Err("invalid DEX section".into());
        }
        part(self.data, off, len * entry)?;
        Ok(off..off + len * entry)
    }
    fn member(&self, off: usize, method: bool) -> Result<(Id, Id, u32)> {
        let owner = get(&self.types, short(self.data, off)? as u32)?;
        let sigs = if method { &self.protos } else { &self.types };
        let sig = get(sigs, short(self.data, off + 2)? as u32)?;
        Ok((owner, sig, int(self.data, off + 4)?))
    }
    fn types_and_protos(&mut self, p: &mut Pool, boot: bool) -> Result<Vec<&'a [u8]>> {
        let b = self.data;
        let strings = self.table(56, 4)?;
        let mut names = vec![];
        if boot {
            names.reserve(strings.len() / 4);
        } else {
            self.strings.reserve(strings.len() / 4);
        }
        for off in strings.step_by(4) {
            let mut r = Reader::new(b, uint(b, off)?)?;
            let n = r.uleb()? as usize;
            let tail = &b[r.at..];
            let len = tail
                .iter()
                .take(1 << 20)
                .position(|&v| v == 0)
                .ok_or("unterminated MUTF-8")?;
            let s = &tail[..len];
            if s.iter().filter(|&&v| v & 0xc0 != 0x80).count() != n {
                return Err("string length mismatch".into());
            }
            if boot {
                names.push(s);
            } else {
                self.strings.push(p.sid(s));
            }
        }
        for off in self.table(64, 4)?.step_by(4) {
            let name = int(b, off)?;
            self.types.push(if boot {
                p.sid(get(&names, name)?)
            } else {
                get(&self.strings, name)?
            });
        }
        for off in self.table(72, 12)?.step_by(12) {
            let ret = get(&self.types, int(b, off + 4)?)?;
            let args = self.list(uint(b, off + 8)?)?;
            let id = p.protos.intern(Proto { ret, args });
            let name = int(b, off)?;
            let shorty = p.shorty(id);
            let matches = if boot {
                p.bytes(shorty) == get(&names, name)?
            } else {
                shorty == get(&self.strings, name)?
            };
            if !matches {
                return Err("bad method shorty".into());
            }
            self.protos.push(id);
        }
        Ok(names)
    }
    fn list(&self, off: usize) -> Result<Vec<Id>> {
        if off == 0 {
            return Ok(vec![]);
        }
        let n = uint(self.data, off)?;
        if n > 65535 {
            return Err("bad type list".into());
        }
        let mut v = Vec::with_capacity(n);
        for i in 0..n {
            v.push(get(&self.types, short(self.data, off + 4 + 2 * i)? as u32)?)
        }
        Ok(v)
    }
    fn value(&self, r: &mut Reader, depth: usize) -> Result<Value> {
        if depth > 24 {
            return Err("encoded value depth".into());
        }
        let b = r.byte()?;
        let t = b & 31;
        let n = (b >> 5) + 1;
        let limit = match t {
            0x00 => 1,
            0x02 | 0x03 => 2,
            0x04 | 0x10 | 0x17..=0x1b => 4,
            0x06 | 0x11 => 8,
            0x1c if n == 1 => {
                let mut values = vec![];
                for _ in 0..r.count()? {
                    values.push(self.value(r, depth + 1)?)
                }
                return Ok(Value::Array(values));
            }
            0x1d if n == 1 => return self.annotation(r, 255, depth + 1).map(Value::Nested),
            0x1e if n == 1 => return Ok(Value::Null),
            0x1f if n < 3 => return Ok(Value::Bool(n == 2)),
            _ => return Err("unsupported encoded value".into()),
        };
        if n > limit {
            return Err("bad encoded width".into());
        }
        let mut buf = [0u8; 8];
        buf[..n as usize].copy_from_slice(r.get(n as usize)?);
        let mut x = u64::from_le_bytes(buf);
        if t >= 0x17 {
            let table = match t {
                0x17 => &self.strings,
                0x18 => &self.types,
                0x1a => &self.methods,
                _ => &self.fields,
            };
            return Ok(Value::Index(t, get(table, x as u32)?));
        }
        if matches!(t, 0x10 | 0x11) {
            x <<= (limit - n) * 8
        } else if t != 3 && n < 8 && buf[n as usize - 1] & 0x80 != 0 {
            x |= u64::MAX << (8 * n)
        }
        Ok(Value::Number(t, x))
    }
    fn annotation(&self, r: &mut Reader, visibility: u8, depth: usize) -> Result<Annotation> {
        let ty = get(&self.types, r.uleb()?)?;
        let mut elements = Vec::new();
        for _ in 0..r.count()? {
            let name = get(&self.strings, r.uleb()?)?;
            elements.push((name, self.value(r, depth + 1)?));
        }
        Ok(Annotation {
            ty,
            visibility,
            elements,
        })
    }
    fn annotations(&self, off: usize) -> Result<Anns> {
        let mut anns = vec![];
        if off == 0 {
            return Ok(anns);
        }
        let mut r = Reader::new(self.data, off)?;
        let n = r.le()?;
        if n > 65535 {
            return Err("too many annotations".into());
        }
        for _ in 0..n {
            let mut ar = Reader::new(self.data, r.le()? as usize)?;
            let vis = ar.byte()?;
            if vis > 2 {
                return Err("bad visibility".into());
            }
            anns.push(self.annotation(&mut ar, vis, 0)?);
        }
        Ok(anns)
    }
    fn debug(&self, off: usize, params: usize, units: usize) -> Result<Debug> {
        if off == 0 {
            return Ok(Debug::default());
        }
        let mut r = Reader::new(self.data, off)?;
        let mut line = r.uleb()? as i32;
        let n = r.count()?;
        if n != params {
            return Err("wrong debug parameter count".into());
        }
        let mut info = Debug::default();
        for _ in 0..n {
            info.names
                .push(nullable(&self.strings, r.uleb()?.wrapping_sub(1))?)
        }
        let mut pc = 0u32;
        loop {
            let op = r.byte()?;
            let item = match op {
                0 => break,
                1 => {
                    pc = pc.checked_add(r.uleb()?).ok_or("debug pc overflow")?;
                    continue;
                }
                2 => {
                    line = line.wrapping_add(r.sleb()?);
                    continue;
                }
                3 | 4 => {
                    let reg = r.uleb()?;
                    let name = nullable(&self.strings, r.uleb()?.wrapping_sub(1))?;
                    let ty = nullable(&self.types, r.uleb()?.wrapping_sub(1))?;
                    let sig = if op == 4 {
                        nullable(&self.strings, r.uleb()?.wrapping_sub(1))?
                    } else {
                        NONE
                    };
                    DebugOp::Local(reg, name, ty, sig)
                }
                5 => DebugOp::End(r.uleb()?),
                6 => DebugOp::Restart(r.uleb()?),
                7 => DebugOp::Prologue,
                8 => DebugOp::Epilogue,
                9 => DebugOp::File(nullable(&self.strings, r.uleb()?.wrapping_sub(1))?),
                x => {
                    pc = pc
                        .checked_add(u32::from(x - 10) / 15)
                        .ok_or("line pc overflow")?;
                    line = line.wrapping_add(i32::from(x - 10) % 15 - 4);
                    DebugOp::Line(line)
                }
            };
            if pc as usize > units || info.events.len() > 1 << 17 {
                return Err("invalid debug position".into());
            }
            info.events.push((pc, item));
        }
        Ok(info)
    }
    fn code(&self, offset: usize, params: usize) -> Result<Code> {
        let mut r = Reader::new(self.data, offset)?;
        let regs = r.small()?;
        let ins = r.small()?;
        let _outs = r.small()?;
        let num_tries = r.small()? as usize;
        let debug_off = r.le()? as usize;
        let len = r.le()? as usize;
        if len == 0 || len > 1 << 20 || ins > regs || !offset.is_multiple_of(4) {
            return Err("invalid code header".into());
        }
        let mut units: Vec<u32> = r
            .get(len * 2)?
            .as_chunks::<2>()
            .0
            .iter()
            .map(|b| u32::from(u16::from_le_bytes(*b)))
            .collect();
        let mut i = 0;
        while i < len {
            let op = units[i] as u8;
            let n = width(&units, i)?;
            if let Some(k) = reference(op) {
                let mut id = units[i + 1];
                if op == 0x1b {
                    id |= units[i + 2] << 16;
                    units[i + 2] = 0
                }
                let table = match k {
                    Ref::String => &self.strings,
                    Ref::Type => &self.types,
                    Ref::Field => &self.fields,
                    Ref::Method => &self.methods,
                };
                units[i + 1] = get(table, id)?;
            }
            i += n;
        }
        let mut tries: Vec<Try> = vec![];
        if num_tries > 0 {
            if !len.is_multiple_of(2) {
                r.small()?;
            }
            let handlers = r.at + num_tries * 8;
            for _ in 0..num_tries {
                let start = r.le()?;
                let end = start.checked_add(r.small()? as u32).ok_or("try overflow")?;
                if start >= end || end as usize > len {
                    return Err("invalid try bounds".into());
                }
                let mut h = Reader::new(self.data, handlers + r.small()? as usize)?;
                let count = h.sleb()?;
                if count.unsigned_abs() > 65535 {
                    return Err("invalid catch count".into());
                }
                let mut list = vec![];
                for _ in 0..count.unsigned_abs() {
                    list.push((get(&self.types, h.uleb()?)?, h.uleb()?))
                }
                if count <= 0 {
                    list.push((NONE, h.uleb()?))
                }
                if list.iter().any(|x| x.1 as usize >= len) {
                    return Err("catch outside code".into());
                }
                if let Some(prev) = tries.last_mut() {
                    if prev.end > start {
                        return Err("overlapping tries".into());
                    }
                    if prev.end == start && prev.handlers == list && end - prev.start <= 65535 {
                        prev.end = end;
                        continue;
                    }
                }
                tries.push(Try {
                    start,
                    end,
                    handlers: list,
                });
            }
        }
        let debug = self.debug(debug_off, params, len)?;
        Ok(Code {
            regs,
            ins,
            units,
            tries,
            debug,
        })
    }
    fn classes(&self, p: &Pool) -> Result<Vec<Class>> {
        let b = self.data;
        let mut classes = vec![];
        let mut seen = HashSet::new();
        let mut total_units = 0usize;
        for off in self.table(96, 32)?.step_by(32) {
            let ty = get(&self.types, int(b, off)?)?;
            if !seen.insert(ty) {
                return Err("duplicate class".into());
            }
            let mut class = Class {
                ty,
                flags: int(b, off + 4)?,
                parent: nullable(&self.types, int(b, off + 8)?)?,
                interfaces: self.list(uint(b, off + 12)?)?,
                file: nullable(&self.strings, int(b, off + 16)?)?,
                fields: vec![],
                methods: vec![],
                anns: vec![],
            };
            let dir = uint(b, off + 20)?;
            let class_data = uint(b, off + 24)?;
            let initial = uint(b, off + 28)?;
            let mut annos: [HashMap<u32, usize>; 3] = Default::default();
            if dir != 0 {
                let mut r = Reader::new(b, dir)?;
                class.anns = self.annotations(r.le()? as usize)?;
                for (tab, count) in annos.iter_mut().zip([r.le()?, r.le()?, r.le()?]) {
                    if count > 65536 {
                        return Err("bad annotation directory".into());
                    }
                    for _ in 0..count {
                        let key = r.le()?;
                        if tab.insert(key, r.le()? as usize).is_some() {
                            return Err("duplicate annotation directory entry".into());
                        }
                    }
                }
            }
            if class_data != 0 {
                let mut r = Reader::new(b, class_data)?;
                let sizes = [r.count()?, r.count()?, r.count()?, r.count()?];
                let mut arr = Reader::new(b, initial)?;
                let count = if initial != 0 { arr.count()? } else { 0 };
                if count > sizes[0] {
                    return Err("too many static initializers".into());
                }
                for (k, n) in sizes.into_iter().enumerate() {
                    let mut idx = 0u32;
                    for j in 0..n {
                        idx = next_member(&mut r, idx, j == 0)?;
                        let flags = r.uleb()?;
                        if k < 2 {
                            let id = get(&self.fields, idx)?;
                            if p.fields[id].owner != ty || (flags & STATIC != 0) != (k == 0) {
                                return Err("invalid field definition".into());
                            }
                            let value = if k == 0 && j < count {
                                Some(self.value(&mut arr, 0)?)
                            } else {
                                None
                            };
                            let anns = self.annotations(annos[0].remove(&idx).unwrap_or(0))?;
                            class.fields.push(Field {
                                id,
                                flags,
                                value,
                                anns,
                            });
                        } else {
                            let id = get(&self.methods, idx)?;
                            let member = p.methods[id];
                            if member.owner != ty {
                                return Err("invalid method definition".into());
                            }
                            let num_params = p.protos[member.sig].args.len();
                            let code_off = r.uleb()? as usize;
                            let code = if code_off != 0 {
                                let c = self
                                    .code(code_off, num_params)
                                    .map_err(|e| format!("{}: {e}", p.desc(member, true)))?;
                                if c.ins as u32
                                    != p.words(member.sig) + u32::from(flags & STATIC == 0)
                                {
                                    return Err("parameter word count mismatch".into());
                                }
                                total_units += c.units.len();
                                if total_units > b.len() / 2 {
                                    return Err("excess code units".into());
                                }
                                Some(Box::new(c))
                            } else {
                                None
                            };
                            let anns = self.annotations(annos[1].remove(&idx).unwrap_or(0))?;
                            let mut params = vec![];
                            if let Some(pos) = annos[2].remove(&idx) {
                                let mut list = Reader::new(b, pos)?;
                                let n = list.le()? as usize;
                                if n > num_params {
                                    return Err("too many parameter annotations".into());
                                }
                                for _ in 0..n {
                                    params.push(self.annotations(list.le()? as usize)?)
                                }
                                params.resize(num_params, vec![]);
                            }
                            class.methods.push(Method {
                                id,
                                flags,
                                virtual_: k == 3,
                                code,
                                anns,
                                params,
                            });
                        }
                    }
                }
            }
            if annos.iter().any(|m| !m.is_empty()) {
                return Err("orphan annotations".into());
            }
            classes.push(class)
        }
        Ok(classes)
    }
}
