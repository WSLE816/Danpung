// SPDX-License-Identifier: GPL-3.0-or-later
//! Dalvik 036 field and virtual dispatch layout from the stock boot dependency list.
//! No ART layout heuristics or unrelated application classes enter this table.
use crate::{binary, model::*, reader};
use std::collections::HashMap;
use std::path::Path;
use std::rc::Rc;

struct Def {
    flags: u32,
    parent: Id,
    interfaces: Vec<Id>,
    instance: Vec<Id>,
    virtuals: Vec<Id>,
}
#[derive(Default, Clone)]
struct Layout {
    fields: Vec<(u32, Id)>,
    vtable: Vec<Id>,
    size: u32,
}

pub struct Hierarchy {
    defs: HashMap<Id, Def>,
    cache: HashMap<Id, Rc<Layout>>,
    merged: HashMap<(Id, Id), Id>,
    pub object: Id,
}
fn package(s: &[u8]) -> &[u8] {
    match s.iter().rposition(|x| *x == b'/') {
        Some(i) => &s[..i],
        None => &[],
    }
}
fn field_size(p: &Pool, id: Id) -> u32 {
    if p.wide(p.fields[id].sig) {
        8
    } else {
        4
    }
}

impl Hierarchy {
    pub fn load(
        p: &mut Pool,
        stock: &binary::Odex,
        framework: &Path,
        app: &[Class],
    ) -> Result<Self> {
        let mut env = Self {
            defs: HashMap::new(),
            cache: HashMap::new(),
            merged: HashMap::new(),
            object: p.sid(b"Ljava/lang/Object;"),
        };
        if stock.deps.iter().map(|(name, _)| *name).ne([
            "core.odex",
            "conscrypt.odex",
            "okhttp.odex",
            "core-junit.odex",
            "bouncycastle.odex",
            "ext.odex",
            "framework.odex",
            "framework2.odex",
            "telephony-common.odex",
            "voip-common.odex",
            "mms-common.odex",
            "android.policy.odex",
            "services.odex",
            "apache-xml.odex",
            "webviewchromium.odex",
            "automotive.odex",
        ]) {
            return Err("unexpected KitKat boot path".into());
        }
        for &(name, hash) in &stock.deps {
            let raw = binary::read(&framework.join(name))?;
            let boot = binary::odex(&raw).map_err(|e| format!("{name}: {e}"))?;
            if &boot.dex[12..32] != hash {
                return Err(format!("boot signature mismatch: {name}"));
            }
            let classes = reader::parse(p, boot.dex, true).map_err(|e| format!("{name}: {e}"))?;
            env.declare(&classes, false)?;
        }
        if !env.defs.contains_key(&env.object) {
            return Err("missing Object".into());
        }
        env.declare(app, true)?;
        Ok(env)
    }
    fn declare(&mut self, classes: &[Class], app: bool) -> Result<()> {
        for c in classes {
            if self.defs.contains_key(&c.ty) {
                if app {
                    return Err("app shadows a boot class".into());
                }
                continue;
            }
            self.defs.insert(
                c.ty,
                Def {
                    flags: c.flags,
                    parent: c.parent,
                    interfaces: c.interfaces.clone(),
                    instance: c
                        .fields
                        .iter()
                        .filter(|f| f.flags & STATIC == 0)
                        .map(|f| f.id)
                        .collect(),
                    virtuals: c
                        .methods
                        .iter()
                        .filter(|m| m.virtual_)
                        .map(|m| m.id)
                        .collect(),
                },
            );
        }
        Ok(())
    }
    pub fn parent(&self, t: Id) -> Id {
        self.defs.get(&t).map_or(NONE, |d| d.parent)
    }
    fn interface(&self, t: Id) -> bool {
        self.defs.get(&t).is_some_and(|d| d.flags & INTERFACE != 0)
    }
    fn accessible(&self, p: &Pool, caller: Id, t: Id) -> bool {
        self.defs.get(&t).is_some_and(|d| d.flags & PUBLIC != 0)
            || package(p.bytes(caller)) == package(p.bytes(t))
    }
    fn visible_owner(&self, p: &Pool, caller: Id, mut t: Id) -> Result<Id> {
        for _ in 0..256 {
            if t == NONE {
                break;
            }
            if self.accessible(p, caller, t) {
                return Ok(t);
            }
            t = self.parent(t);
        }
        Err("no visible class for optimized access".into())
    }
    fn interfaces(&self, ty: Id, out: &mut Vec<Id>, depth: u32) -> Result<()> {
        if depth > 128 {
            return Err("interface cycle".into());
        }
        if let Some(c) = self.defs.get(&ty) {
            for &i in &c.interfaces {
                if out.contains(&i) {
                    continue;
                }
                out.push(i);
                self.interfaces(i, out, depth + 1)?;
            }
        }
        Ok(())
    }
    fn implements(&self, p: &Pool, mut ty: Id, interface: Id) -> bool {
        if p.kind(ty) == b'[' {
            return matches!(
                p.text(interface),
                "Ljava/lang/Cloneable;" | "Ljava/io/Serializable;"
            );
        }
        let mut v = vec![];
        for _ in 0..256 {
            if ty == NONE {
                break;
            }
            if ty == interface {
                return true;
            }
            if self.interfaces(ty, &mut v, 0).is_err() {
                return false;
            }
            if v.contains(&interface) {
                return true;
            }
            ty = self.parent(ty);
        }
        false
    }
    pub fn merge(&mut self, p: &mut Pool, a: Id, b: Id) -> Id {
        if a == b || b == NONE {
            return a;
        }
        if a == NONE {
            return b;
        }
        if a == self.object || b == self.object {
            return self.object;
        }
        let key = (a.min(b), a.max(b));
        if let Some(&t) = self.merged.get(&key) {
            return t;
        }
        let t = self.common(p, a, b);
        self.merged.insert(key, t);
        t
    }
    fn common(&mut self, p: &mut Pool, a: Id, b: Id) -> Id {
        if self.interface(a) && self.implements(p, b, a) {
            return a;
        }
        if self.interface(b) && self.implements(p, a, b) {
            return b;
        }
        if p.kind(a) == b'[' && p.kind(b) == b'[' {
            let split = |t| p.bytes(t).iter().take_while(|&&c| c == b'[').count();
            let (na, nb) = (split(a), split(b));
            if !matches!(p.bytes(a).get(na), Some(b'L'))
                || !matches!(p.bytes(b).get(nb), Some(b'L'))
            {
                return self.object;
            }
            let elt = if na == nb {
                let e1 = p.element(a, na);
                let e2 = p.element(b, nb);
                self.merge(p, e1, e2)
            } else {
                self.object
            };
            let mut key = vec![b'['; na.min(nb)];
            key.extend_from_slice(p.bytes(elt));
            return p.sid(&key);
        }
        let mut chain = Vec::new();
        let mut x = a;
        for _ in 0..256 {
            if x == NONE {
                break;
            }
            chain.push(x);
            x = self.parent(x)
        }
        x = b;
        for _ in 0..256 {
            if x == NONE {
                break;
            }
            if chain.contains(&x) {
                return x;
            }
            x = self.parent(x);
        }
        self.object
    }
    fn layout(&mut self, p: &mut Pool, t: Id, depth: u32) -> Result<Rc<Layout>> {
        if depth > 128 {
            return Err("invalid superclass chain".into());
        }
        let ty = if p.kind(t) == b'[' { self.object } else { t };
        if let Some(v) = self.cache.get(&ty) {
            return Ok(v.clone());
        }
        let sup = self.parent(ty);
        let mut table = if sup == NONE {
            Layout {
                size: 8,
                ..Layout::default()
            }
        } else {
            (*self.layout(p, sup, depth + 1)?).clone()
        };
        let def = self
            .defs
            .get(&ty)
            .ok_or_else(|| format!("missing class {}", p.text(ty)))?;
        // The VM partitions references to the front using reverse swaps. Fill
        // an alignment gap with a narrow value before partitioning the wides.
        let mut fields = def.instance.clone();
        fields.sort_by(|&a, &b| p.cmp_field(a, b));
        let wide = |i| field_size(p, i) == 8;
        let mut i = partition(&mut fields, 0, |id| p.reference(p.fields[id].sig));
        if i < fields.len() && !(i + table.size as usize / 4).is_multiple_of(2) {
            if !wide(fields[i]) {
                i += 1
            } else if let Some(j) = (i + 1..fields.len()).rev().find(|&j| !wide(fields[j])) {
                fields.swap(i, j);
                i += 1
            }
        }
        partition(&mut fields, i, wide);
        for id in fields {
            if wide(id) {
                table.size = table.size.next_multiple_of(8)
            }
            table.fields.push((table.size, id));
            table.size += field_size(p, id)
        }
        if !self.interface(ty) {
            let mut list = vec![ty];
            self.interfaces(ty, &mut list, 0)?;
            let mut slots = HashMap::new();
            for (pos, &idx) in table.vtable.iter().enumerate() {
                let m = p.methods[idx];
                slots.insert((m.name, m.sig), pos);
            }
            for owner in list {
                let Some(item) = self.defs.get(&owner) else {
                    continue;
                };
                let mut methods = item.virtuals.clone();
                methods.sort_by(|&a, &b| p.cmp_method(a, b));
                for idx in methods {
                    let m = p.methods[idx];
                    let key = (m.name, m.sig);
                    if let Some(&pos) = slots.get(&key) {
                        if owner == ty {
                            table.vtable[pos] = idx
                        }
                    } else {
                        slots.insert(key, table.vtable.len());
                        table
                            .vtable
                            .push(p.methods.intern(Member { owner: ty, ..m }));
                    }
                }
            }
        }
        let result = Rc::new(table);
        self.cache.insert(ty, result.clone());
        Ok(result)
    }
    pub fn field(&mut self, p: &mut Pool, caller: Id, receiver: Id, off: u32) -> Result<Id> {
        let table = self.layout(p, receiver, 0)?;
        let i = table
            .fields
            .binary_search_by_key(&off, |v| v.0)
            .map_err(|_| format!("no field {}@{off}", p.text(receiver)))?;
        let field = table.fields[i].1;
        let f = p.fields[field];
        if self.accessible(p, caller, f.owner) {
            Ok(field)
        } else {
            Ok(p.fields.intern(Member {
                owner: self.visible_owner(p, caller, receiver)?,
                ..f
            }))
        }
    }
    pub fn method(
        &mut self,
        p: &mut Pool,
        caller: Id,
        receiver: Id,
        index: u32,
        sup: bool,
    ) -> Result<Id> {
        let ty = if sup { self.parent(caller) } else { receiver };
        if ty == NONE {
            return Err("no superclass".into());
        }
        let method = *self
            .layout(p, ty, 0)?
            .vtable
            .get(index as usize)
            .ok_or_else(|| format!("no slot {}@{index}", p.text(ty)))?;
        let m = p.methods[method];
        if self.interface(m.owner) {
            return Ok(p.methods.intern(Member {
                owner: receiver,
                ..m
            }));
        }
        if sup || self.accessible(p, caller, m.owner) {
            return Ok(method);
        }
        let owner = self.visible_owner(p, caller, receiver)?;
        Ok(p.methods.intern(Member { owner, ..m }))
    }
}
fn partition(s: &mut [Id], mut front: usize, test: impl Fn(Id) -> bool) -> usize {
    let mut end = s.len();
    while front < end {
        if !test(s[front]) {
            while end > front && !test(s[end - 1]) {
                end -= 1
            }
            if end == front {
                break;
            }
            end -= 1;
            s.swap(front, end);
        }
        front += 1;
    }
    front
}
