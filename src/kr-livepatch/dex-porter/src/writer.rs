// SPDX-License-Identifier: GPL-3.0-or-later
//! DEX035 linker. Collect referenced symbols in declaration order, freeze
//! the sorted ID tables, then lay out data and backpatch the class directory.
use crate::{binary::*, model::*};
use std::collections::{HashMap, HashSet};
use std::hash::Hash;

struct Section<T> {
    order: Vec<T>,
    pos: HashMap<T, u32>,
}
impl<T> Default for Section<T> {
    fn default() -> Self {
        Self {
            order: vec![],
            pos: HashMap::new(),
        }
    }
}
impl<T: Clone + Hash + Eq> Section<T> {
    fn add(&mut self, k: T) -> bool {
        let std::collections::hash_map::Entry::Vacant(entry) = self.pos.entry(k) else {
            return false;
        };
        self.order.push(entry.key().clone());
        entry.insert(0);
        true
    }

    // Reuse the keys gathered before layout. Re-inserting a deep copy here
    // used to clone whole annotations even when only the offset changed.
    fn offset(pos: &mut HashMap<T, u32>, k: &T, off: usize) -> Result<()> {
        let slot = pos.get_mut(k).ok_or("missing section item")?;
        *slot = u32::try_from(off).map_err(|_| "section offset overflow")?;
        Ok(())
    }
    fn at(&self, k: &T) -> Result<u32> {
        self.pos.get(k).copied().ok_or_else(|| "unregistered DEX item".into())
    }
}
impl Section<Id> {
    fn freeze(&mut self, cmp: impl Fn(&Id, &Id) -> std::cmp::Ordering) {
        self.order.sort_unstable_by(cmp);
        for (i, &id) in self.order.iter().enumerate() {
            self.pos.insert(id, i as u32);
        }
    }
    fn index(&self, id: Id) -> Result<u32> {
        if id == NONE { Ok(NONE) } else { self.at(&id) }
    }
    fn plus(&self, id: Id) -> Result<u32> {
        Ok(self.index(id)?.wrapping_add(1))
    }
}

#[derive(Default)]
struct Indexes {
    strings: Section<Id>,
    types: Section<Id>,
    protos: Section<Id>,
    fields: Section<Id>,
    methods: Section<Id>,
    lists: Section<Vec<Id>>,
    shorty: HashMap<Id, Id>,
    arrays: Section<Vec<Value>>,
    initial: HashMap<Id, Vec<Value>>,
    annotations: Section<Annotation>,
    sets: Section<Anns>,
}

fn initializer(p: &Pool, fields: &[Field]) -> Vec<Value> {
    let mut v = vec![];
    for f in fields.iter().filter(|f| f.flags & STATIC != 0) {
        let value = f
            .value
            .clone()
            .unwrap_or_else(|| match p.kind(p.fields[f.id].sig) {
                b'L' | b'[' => Value::Null,
                b'Z' => Value::Bool(false),
                t => Value::Number(
                    match t {
                        b'B' => 0,
                        b'S' => 2,
                        b'C' => 3,
                        b'J' => 6,
                        b'F' => 16,
                        b'D' => 17,
                        _ => 4,
                    },
                    0,
                ),
            });
        v.push(value)
    }
    while matches!(
        v.last(),
        Some(Value::Number(_, 0) | Value::Null | Value::Bool(false))
    ) {
        v.pop();
    }
    v
}

impl Indexes {
    fn string(&mut self, id: Id) {
        if id != NONE {
            self.strings.add(id);
        }
    }
    fn ty(&mut self, t: Id) {
        if t != NONE && self.types.add(t) {
            self.string(t)
        }
    }
    fn list(&mut self, types: &[Id]) {
        if !types.is_empty() && self.lists.add(types.to_vec()) {
            for &t in types {
                self.ty(t)
            }
        }
    }
    fn field(&mut self, p: &Pool, id: Id) {
        if self.fields.add(id) {
            let f = p.fields[id];
            self.ty(f.owner);
            self.string(f.name);
            self.ty(f.sig)
        }
    }
    fn method(&mut self, p: &mut Pool, id: Id) {
        if self.methods.add(id) {
            let m = p.methods[id];
            self.ty(m.owner);
            self.string(m.name);
            if self.protos.add(m.sig) {
                let short = p.shorty(m.sig);
                self.shorty.insert(m.sig, short);
                self.string(short);
                let proto = &p.protos[m.sig];
                self.ty(proto.ret);
                self.list(&proto.args);
            }
        }
    }
    fn annotation(&mut self, p: &mut Pool, a: &Annotation) {
        self.ty(a.ty);
        for (name, value) in &a.elements {
            self.string(*name);
            self.value(p, value)
        }
    }
    fn value(&mut self, p: &mut Pool, v: &Value) {
        match v {
            Value::Index(t, id) => match t {
                0x17 => self.string(*id),
                0x18 => self.ty(*id),
                0x1a => self.method(p, *id),
                _ => self.field(p, *id),
            },
            Value::Array(list) => {
                for v in list {
                    self.value(p, v)
                }
            }
            Value::Nested(a) => self.annotation(p, a),
            _ => (),
        }
    }
    fn set(&mut self, p: &mut Pool, anns: &Anns) {
        if !anns.is_empty() && self.sets.add(anns.clone()) {
            for ann in anns {
                if self.annotations.add(ann.clone()) {
                    self.annotation(p, ann)
                }
            }
        }
    }
    fn set_index(&self, anns: &Anns) -> Result<u32> {
        if anns.is_empty() {
            Ok(0)
        } else {
            self.sets.at(anns)
        }
    }
    fn list_index(&self, list: &Vec<Id>) -> Result<u32> {
        if list.is_empty() {
            Ok(0)
        } else {
            self.lists.at(list)
        }
    }
    fn gather(&mut self, p: &mut Pool, c: &Class) -> Result<()> {
        self.ty(c.ty);
        self.ty(c.parent);
        self.list(&c.interfaces);
        self.string(c.file);
        let arr = initializer(p, &c.fields);
        if !arr.is_empty() {
            self.arrays.add(arr.clone());
            for val in &arr {
                self.value(p, val)
            }
            self.initial.insert(c.ty, arr);
        }
        for f in &c.fields {
            self.field(p, f.id);
            self.set(p, &f.anns);
        }
        for m in &c.methods {
            self.method(p, m.id);
            if let Some(code) = &m.code {
                let u = &code.units;
                let mut i = 0;
                while i < u.len() {
                    let n = width(u, i)?;
                    let op = u[i] as u8;
                    if op >= 0xe3 {
                        return Err("optimized instruction in output".into());
                    }
                    if let Some(k) = reference(op) {
                        let id = u[i + 1];
                        match k {
                            Ref::String => self.string(id),
                            Ref::Type => self.ty(id),
                            Ref::Field => self.field(p, id),
                            Ref::Method => self.method(p, id),
                        }
                    }
                    i += n;
                }
                for item in &code.tries {
                    for &(t, _) in &item.handlers {
                        self.ty(t)
                    }
                }
                for &name in &code.debug.names {
                    self.string(name)
                }
                for (_, event) in &code.debug.events {
                    match *event {
                        DebugOp::Local(_, name, ty, sig) => {
                            self.string(name);
                            self.ty(ty);
                            self.string(sig)
                        }
                        DebugOp::File(f) => self.string(f),
                        _ => (),
                    }
                }
            }
            self.set(p, &m.anns);
            for a in &m.params {
                self.set(p, a)
            }
        }
        self.set(p, &c.anns);
        Ok(())
    }
    fn freeze(&mut self, p: &Pool) -> Result<()> {
        self.strings.freeze(|&a, &b| p.cmp_str(a, b));
        self.types.freeze(|&a, &b| p.cmp_str(a, b));
        self.protos.freeze(|&a, &b| p.cmp_proto(a, b));
        self.fields.freeze(|&a, &b| p.cmp_field(a, b));
        self.methods.freeze(|&a, &b| p.cmp_method(a, b));
        if [&self.types, &self.protos, &self.fields, &self.methods]
            .iter()
            .any(|s| s.order.len() > 65535)
        {
            return Err("DEX ID table overflow".into());
        }
        Ok(())
    }
    fn annotation_bytes(&self, b: &mut Vec<u8>, a: &Annotation) -> Result<()> {
        b.uleb(self.types.index(a.ty)?);
        b.uleb(a.elements.len() as u32);
        let mut fields = Vec::with_capacity(a.elements.len());
        for (k, v) in &a.elements {
            fields.push((self.strings.index(*k)?, v));
        }
        fields.sort_by_key(|x| x.0);
        for (k, v) in fields {
            b.uleb(k);
            self.encode(b, v)?;
        }
        Ok(())
    }
    fn encode(&self, b: &mut Vec<u8>, v: &Value) -> Result<()> {
        match v {
            Value::Number(t, bits) => {
                let (n, raw) = match *t {
                    0x10 | 0x11 => {
                        let bytes = if *t == 0x10 { 4 } else { 8 };
                        let shift = (bits.trailing_zeros() / 8).min(bytes - 1);
                        (bytes - shift, *bits >> (shift * 8))
                    }
                    3 => (if *bits > 255 { 2 } else { 1 }, *bits),
                    _ => {
                        let sign = if *bits >> 63 != 0 { !*bits } else { *bits };
                        ((65 - sign.leading_zeros()).div_ceil(8), *bits)
                    }
                };
                b.push(*t | (((n - 1) as u8) << 5));
                b.extend_from_slice(&raw.to_le_bytes()[..n as usize]);
            }
            Value::Index(t, id) => {
                let raw = match t {
                    0x17 => self.strings.index(*id)?,
                    0x18 => self.types.index(*id)?,
                    0x1a => self.methods.index(*id)?,
                    _ => self.fields.index(*id)?,
                };
                let n = 4 - raw.leading_zeros().min(31) / 8;
                b.push(*t | (((n - 1) as u8) << 5));
                b.extend_from_slice(&raw.to_le_bytes()[..n as usize]);
            }
            Value::Array(list) => {
                b.push(0x1c);
                b.uleb(list.len() as u32);
                for x in list {
                    self.encode(b, x)?;
                }
            }
            Value::Nested(a) => {
                b.push(0x1d);
                self.annotation_bytes(b, a)?;
            }
            Value::Bool(v) => b.push(0x1f | ((*v as u8) << 5)),
            Value::Null => b.push(0x1e),
        }
        Ok(())
    }
    fn debug(&self, b: &mut Vec<u8>, debug: &Debug) -> Result<()> {
        let mut line = debug
            .events
            .iter()
            .find_map(|(_, x)| {
                if let DebugOp::Line(l) = x {
                    Some(*l)
                } else {
                    None
                }
            })
            .unwrap_or(0);
        b.uleb(line as u32);
        b.uleb(debug.names.len() as u32);
        for &i in &debug.names {
            b.uleb(self.strings.plus(i)?)
        }
        let mut pc = 0;
        for &(pos, ref item) in &debug.events {
            if pos < pc {
                return Err("debug address reversed".into());
            }
            let mut delta = pos - pc;
            pc = pos;
            if delta != 0 && !matches!(item, DebugOp::Line(_)) {
                b.push(1);
                b.uleb(delta)
            }
            match *item {
                DebugOp::Local(reg, name, ty, sig) => {
                    b.push(if sig == NONE { 3 } else { 4 });
                    b.uleb(reg);
                    b.uleb(self.strings.plus(name)?);
                    b.uleb(self.types.plus(ty)?);
                    if sig != NONE {
                        b.uleb(self.strings.plus(sig)?)
                    }
                }
                DebugOp::End(r) => {
                    b.push(5);
                    b.uleb(r)
                }
                DebugOp::Restart(r) => {
                    b.push(6);
                    b.uleb(r)
                }
                DebugOp::Prologue => b.push(7),
                DebugOp::Epilogue => b.push(8),
                DebugOp::File(name) => {
                    b.push(9);
                    b.uleb(self.strings.plus(name)?)
                }
                DebugOp::Line(target) => {
                    let mut change = target.wrapping_sub(line);
                    line = target;
                    if !(-4..=10).contains(&change) {
                        b.push(2);
                        b.sleb(change);
                        change = 0
                    }
                    if delta > if change < 2 { 16 } else { 15 } {
                        b.push(1);
                        b.uleb(delta);
                        delta = 0
                    }
                    b.push((14 + delta as i32 * 15 + change) as u8);
                }
            }
        }
        b.push(0);
        Ok(())
    }
    fn code(&self, b: &mut Vec<u8>, p: &Pool, code: &Code, debug: u32) -> Result<()> {
        b.small(code.regs);
        b.small(code.ins);
        let header = b.len();
        b.small(0);
        b.small(code.tries.len() as u16);
        b.word(debug);
        let u = &code.units;
        b.word(u.len() as u32);
        let mut outs = 0;
        let mut i = 0;
        while i < u.len() {
            let n = width(u, i)?;
            let op = u[i] as u8;
            b.small(u[i] as u16);
            let mut written = 1;
            if let Some(kind) = reference(op) {
                let id = u[i + 1];
                let v = match kind {
                    Ref::Method => {
                        let count =
                            p.words(p.methods[id].sig) + u32::from(!matches!(op, 0x71 | 0x77));
                        outs = outs.max(count);
                        self.methods.index(id)?
                    }
                    Ref::Field => self.fields.index(id)?,
                    Ref::String => self.strings.index(id)?,
                    Ref::Type => self.types.index(id)?,
                };
                if op == 0x1b {
                    b.word(v);
                    written = 3
                } else {
                    b.small(u16::try_from(v).map_err(|_| "reference requires jumbo")?);
                    written = 2
                }
            }
            for &unit in &u[i + written..i + n] {
                b.small(unit as u16)
            }
            i += n;
        }
        b[header..header + 2].copy_from_slice(&(outs as u16).to_le_bytes());
        if !code.tries.is_empty() {
            b.align();
            let mut handlers = Section::default();
            for tr in &code.tries {
                handlers.add(&tr.handlers);
            }
            let mut contents = Vec::new();
            contents.uleb(handlers.order.len() as u32);
            for n in 0..handlers.order.len() {
                let list = handlers.order[n];
                Section::offset(&mut handlers.pos, &list, contents.len())?;
                let count = list.len() as i32;
                contents.sleb(if list.last().ok_or("no handlers")?.0 == NONE {
                    1 - count
                } else {
                    count
                });
                for &(t, addr) in list {
                    if t != NONE {
                        contents.uleb(self.types.index(t)?)
                    }
                    contents.uleb(addr);
                }
            }
            for tr in &code.tries {
                b.word(tr.start);
                b.small(u16::try_from(tr.end - tr.start).map_err(|_| "try range overflow")?);
                b.small(
                    u16::try_from(handlers.at(&&tr.handlers)?)
                        .map_err(|_| "catch offset overflow")?,
                );
            }
            b.extend(contents)
        }
        Ok(())
    }
}
#[derive(Default)]
struct Map(Vec<(u16, usize, usize)>);
impl Map {
    fn add(&mut self, kind: u16, offset: usize, count: usize) {
        if count != 0 {
            self.0.push((kind, offset, count))
        }
    }
    fn write(mut self, b: &mut Vec<u8>, start: usize) {
        b.align();
        b.put(52, b.len() as u32);
        self.add(0x1000, b.len(), 1);
        b.word(self.0.len() as u32);
        for (kind, off, count) in self.0 {
            b.small(kind);
            b.small(0);
            b.word(count as u32);
            b.word(off as u32);
        }
        b.put(104, (b.len() - start) as u32);
        b.put(108, start as u32);
        b.put(32, b.len() as u32);
        let sig = signature(&b[32..]);
        b[12..32].copy_from_slice(&sig);
        b.put(8, adler2::adler32_slice(&b[12..]));
    }
}

fn topo<'a>(sorted: &[&'a Class]) -> Result<Vec<&'a Class>> {
    fn visit<'a>(
        c: &'a Class,
        by_id: &HashMap<Id, &'a Class>,
        done: &mut HashSet<Id>,
        stack: &mut HashSet<Id>,
        out: &mut Vec<&'a Class>,
    ) -> Result<()> {
        if done.contains(&c.ty) {
            return Ok(());
        }
        if !stack.insert(c.ty) || stack.len() > 256 {
            return Err("class hierarchy cycle".into());
        }
        for key in std::iter::once(&c.parent).chain(&c.interfaces) {
            if let Some(item) = by_id.get(key) {
                visit(item, by_id, done, stack, out)?;
            }
        }
        stack.remove(&c.ty);
        done.insert(c.ty);
        out.push(c);
        Ok(())
    }
    let by_id: HashMap<_, _> = sorted.iter().map(|c| (c.ty, *c)).collect();
    if by_id.len() != sorted.len() {
        return Err("duplicate output class".into());
    }
    let (mut out, mut done, mut stack) = (vec![], HashSet::new(), HashSet::new());
    for c in sorted {
        visit(c, &by_id, &mut done, &mut stack, &mut out)?
    }
    Ok(out)
}

pub fn class_order(p: &Pool, classes: &[Class]) -> Result<Vec<Id>> {
    let mut sorted: Vec<_> = classes.iter().collect();
    sorted.sort_unstable_by(|a, b| p.cmp_str(a.ty, b.ty));
    Ok(topo(&sorted)?.iter().map(|c| c.ty).collect())
}

pub fn build(p: &mut Pool, classes: &mut [Class]) -> Result<Vec<u8>> {
    let mut idx = Indexes::default();
    for c in classes.iter_mut() {
        c.fields.sort_by(|a, b| p.cmp_field(a.id, b.id));
        c.methods.sort_by(|a, b| p.cmp_method(a.id, b.id));
        if c.fields.windows(2).any(|w| w[0].id == w[1].id)
            || c.methods.windows(2).any(|w| w[0].id == w[1].id)
        {
            return Err("duplicate output member".into());
        }
        idx.gather(p, c)?;
    }
    idx.freeze(p)?;
    let mut sorted: Vec<_> = classes.iter().collect();
    sorted.sort_unstable_by(|a, b| p.cmp_str(a.ty, b.ty));
    let mut b = vec![0u8; 112];
    b[..8].copy_from_slice(b"dex\n035\0");
    b.put(36, 112);
    b.put(40, 0x12345678);
    let mut map = Map::default();
    map.add(0, 0, 1);
    let sizes = [
        idx.strings.order.len(),
        idx.types.order.len(),
        idx.protos.order.len(),
        idx.fields.order.len(),
        idx.methods.order.len(),
        classes.len(),
    ];
    let mut starts = [0; 6];
    for (n, (count, stride)) in sizes.into_iter().zip([4, 4, 12, 8, 8, 32]).enumerate() {
        if count == 0 {
            continue;
        }
        b.put(56 + 8 * n, count as u32);
        b.put(60 + 8 * n, b.len() as u32);
        starts[n] = b.len();
        map.add((n + 1) as u16, b.len(), count);
        b.resize(b.len() + count * stride, 0);
    }
    let start = b.len();
    map.add(0x2002, start, sizes[0]);
    for (i, &s) in idx.strings.order.iter().enumerate() {
        b.put(starts[0] + 4 * i, b.len() as u32);
        let bytes = p.bytes(s);
        b.uleb(bytes.iter().filter(|&&x| x & 0xc0 != 0x80).count() as u32);
        b.extend_from_slice(bytes);
        b.push(0);
    }
    for (i, &t) in idx.types.order.iter().enumerate() {
        b.put(starts[1] + 4 * i, idx.strings.index(t)?)
    }
    b.align();
    map.add(0x1001, b.len(), idx.lists.order.len());
    for list in &idx.lists.order {
        b.align();
        Section::offset(&mut idx.lists.pos, list, b.len())?;
        b.word(list.len() as u32);
        for &ty in list {
            b.small(idx.types.index(ty)? as u16)
        }
    }
    for (i, &id) in idx.protos.order.iter().enumerate() {
        let off = starts[2] + 12 * i;
        let proto = &p.protos[id];
        b.put(off, idx.strings.index(*idx.shorty.get(&id).ok_or("missing short descriptor")?)?);
        b.put(off + 4, idx.types.index(proto.ret)?);
        b.put(off + 8, idx.list_index(&proto.args)?);
    }
    for (i, &id) in idx.fields.order.iter().enumerate() {
        let at = starts[3] + 8 * i;
        let f = p.fields[id];
        b.put(at, idx.types.index(f.owner)? | idx.types.index(f.sig)? << 16);
        b.put(at + 4, idx.strings.index(f.name)?);
    }
    for (i, &id) in idx.methods.order.iter().enumerate() {
        let at = starts[4] + 8 * i;
        let m = p.methods[id];
        b.put(at, idx.types.index(m.owner)? | idx.protos.index(m.sig)? << 16);
        b.put(at + 4, idx.strings.index(m.name)?);
    }
    map.add(0x2005, b.len(), idx.arrays.order.len());
    for values in &idx.arrays.order {
        Section::offset(&mut idx.arrays.pos, values, b.len())?;
        b.uleb(values.len() as u32);
        for v in values {
            idx.encode(&mut b, v)?;
        }
    }
    map.add(0x2004, b.len(), idx.annotations.order.len());
    for ann in &idx.annotations.order {
        Section::offset(&mut idx.annotations.pos, ann, b.len())?;
        b.push(ann.visibility);
        idx.annotation_bytes(&mut b, ann)?;
    }
    b.align();
    map.add(0x1003, b.len(), idx.sets.order.len());
    for anns in &idx.sets.order {
        Section::offset(&mut idx.sets.pos, anns, b.len())?;
        let mut entries = Vec::with_capacity(anns.len());
        for a in anns {
            entries.push((idx.types.index(a.ty)?, idx.annotations.at(a)?));
        }
        entries.sort_by_key(|row| row.0);
        b.word(entries.len() as u32);
        for (_, off) in entries {
            b.word(off);
        }
    }
    let mut offset = b.len();
    let mut param_sets = HashMap::new();
    let mut params = HashMap::new();
    for c in &sorted {
        for m in &c.methods {
            if m.params.iter().all(|x| x.is_empty()) {
                continue;
            }
            let offsets = m.params.iter().map(|a| idx.set_index(a)).collect::<Result<Vec<_>>>()?;
            let value = param_sets.entry(offsets.clone()).or_insert_with(|| {
                let pos = b.len() as u32;
                b.word(offsets.len() as u32);
                for off in offsets {
                    b.word(off)
                }
                pos
            });
            params.insert(m.id, *value);
        }
    }
    map.add(0x1002, offset, param_sets.len());
    offset = b.len();
    let mut dirs = HashMap::new();
    let mut simple = HashMap::new();
    let mut count = 0;
    for c in &sorted {
        let ca = idx.set_index(&c.anns)?;
        let (mut fa, mut ma, mut pa) = (Vec::new(), Vec::new(), Vec::new());
        for f in c.fields.iter().filter(|f| !f.anns.is_empty()) {
            fa.push((idx.fields.index(f.id)?, idx.set_index(&f.anns)?));
        }
        for m in &c.methods {
            let param = params.get(&m.id);
            if m.anns.is_empty() && param.is_none() { continue; }
            let method = idx.methods.index(m.id)?;
            if !m.anns.is_empty() {
                ma.push((method, idx.set_index(&m.anns)?));
            }
            if let Some(&offset) = param { pa.push((method, offset)); }
        }
        if fa.is_empty() && ma.is_empty() && pa.is_empty() {
            if ca == 0 {
                continue;
            }
            if let Some(&old) = simple.get(&ca) {
                dirs.insert(c.ty, old);
                continue;
            }
            simple.insert(ca, b.len() as u32);
        }
        dirs.insert(c.ty, b.len() as u32);
        count += 1;
        b.word(ca);
        b.word(fa.len() as u32);
        b.word(ma.len() as u32);
        b.word(pa.len() as u32);
        for (i, v) in fa.into_iter().chain(ma).chain(pa) {
            b.word(i);
            b.word(v)
        }
    }
    map.add(0x2006, offset, count);
    offset = b.len();
    let mut debug = HashMap::new();
    let mut codes = vec![];
    for c in &sorted {
        for virt in [false, true] {
            for m in c.methods.iter().filter(|m| m.virtual_ == virt) {
                if let Some(code) = &m.code {
                    codes.push((m.id, code));
                    if !code.debug.events.is_empty() || code.debug.names.iter().any(|&i| i != NONE)
                    {
                        debug.insert(m.id, b.len() as u32);
                        idx.debug(&mut b, &code.debug)?;
                    }
                }
            }
        }
    }
    map.add(0x2003, offset, debug.len());
    b.align();
    map.add(0x2001, b.len(), codes.len());
    let mut locations = HashMap::new();
    for (id, code) in codes {
        b.align();
        locations.insert(id, b.len() as u32);
        idx.code(&mut b, p, code, debug.get(&id).copied().unwrap_or(0))?;
    }
    offset = b.len();
    count = 0;
    for (n, c) in topo(&sorted)?.into_iter().enumerate() {
        let at = starts[5] + n * 32;
        b.put(at, idx.types.index(c.ty)?);
        b.put(at + 4, c.flags);
        b.put(at + 8, idx.types.index(c.parent)?);
        b.put(at + 12, idx.list_index(&c.interfaces)?);
        b.put(at + 16, idx.strings.index(c.file)?);
        b.put(at + 20, dirs.get(&c.ty).copied().unwrap_or(0));
        if let Some(arr) = idx.initial.get(&c.ty) {
            b.put(at + 28, idx.arrays.at(arr)?)
        }
        if c.fields.is_empty() && c.methods.is_empty() {
            continue;
        }
        b.put(at + 24, b.len() as u32);
        count += 1;
        let sf = c.fields.iter().filter(|f| f.flags & STATIC != 0).count();
        let vm = c.methods.iter().filter(|m| m.virtual_).count();
        for x in [sf, c.fields.len() - sf, c.methods.len() - vm, vm] {
            b.uleb(x as u32)
        }
        for st in [true, false] {
            let mut last = 0;
            for f in c.fields.iter().filter(|f| (f.flags & STATIC != 0) == st) {
                let id = idx.fields.index(f.id)?;
                b.uleb(id.checked_sub(last).ok_or("unsorted DEX member")?);
                last = id;
                b.uleb(f.flags);
            }
        }
        for virt in [false, true] {
            let mut last = 0;
            for m in c.methods.iter().filter(|m| m.virtual_ == virt) {
                let id = idx.methods.index(m.id)?;
                b.uleb(id.checked_sub(last).ok_or("unsorted DEX member")?);
                last = id;
                b.uleb(m.flags);
                b.uleb(locations.get(&m.id).copied().unwrap_or(0));
            }
        }
    }
    map.add(0x2000, offset, count);
    map.write(&mut b, start);
    dex_header(&b, false)?;
    Ok(b)
}

#[cfg(test)]
mod section_tests {
    use super::*;

    #[test]
    fn missing_items_cannot_turn_into_offsets_or_symbol_ids() {
        let mut section = Section::<Id>::default();
        assert_eq!(section.index(NONE), Ok(NONE));
        assert_eq!(section.plus(NONE), Ok(0));
        assert!(section.index(3).is_err());
        assert!(Section::offset(&mut section.pos, &3, 22).is_err());
        assert!(section.add(3));
        assert!(!section.add(3));
        Section::offset(&mut section.pos, &3, 22).unwrap();
        assert_eq!(section.at(&3), Ok(22));
        assert_eq!(section.order, [3]);
    }

    #[test]
    fn unregistered_encoded_reference_returns_an_error() {
        let idx = Indexes::default();
        let mut output = Vec::new();
        for ty in [0x17, 0x18, 0x19, 0x1a, 0x1b] {
            assert!(idx.encode(&mut output, &Value::Index(ty, 3)).is_err());
            assert!(output.is_empty());
        }
    }
}
