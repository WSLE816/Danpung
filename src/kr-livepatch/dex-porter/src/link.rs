// SPDX-License-Identifier: GPL-3.0-or-later
//! Resolve short, locally obfuscated member names in each vehicle from
//! instruction context. No model names, saved mappings or target DEX inputs.
use crate::{binary::Output, hash, model::*, roles::Roles};
use std::collections::{HashMap, HashSet};

#[derive(Debug, PartialEq, Eq)]
pub struct Anchor {
    pub shape: [u8; 32],
    // Names in reference order. Pairing uses the *same instruction* on both sides.
    pub symbols: Vec<String>,
}
pub(crate) fn blob(b: &mut Vec<u8>, v: &[u8]) {
    b.uleb(v.len() as u32);
    b.extend_from_slice(v)
}
pub(crate) fn kind(p: &Pool, id: Id, b: &mut Vec<u8>) {
    if id == NONE {
        b.uleb(0)
    } else {
        blob(b, p.bytes(id))
    }
}
pub(crate) fn short(name: &str) -> bool {
    (1..=3).contains(&name.len()) && name.bytes().all(|x| x.is_ascii_alphabetic())
}
pub(crate) fn owner(s: &str) -> &str {
    if let Some((package, part)) = s.trim_end_matches(';').rsplit_once('/') {
        if short(part) {
            return package;
        }
    }
    s
}
fn member(p: &Pool, t: Ref, id: Id) -> Member {
    if t == Ref::Field {
        p.fields[id]
    } else {
        p.methods[id]
    }
}
pub fn anchor(p: &Pool, local: &HashSet<Id>, m: &Method, roles: Option<&Roles>) -> Result<Anchor> {
    let code = roles
        .and_then(|r| r.adjustment(m.id))
        .map(|a| &a.code)
        .or(m.code.as_deref())
        .ok_or("missing code for patch target")?;
    let mut b = vec![];
    let mut symbols = vec![];
    // Preserve alias relationships before selecting a method. Two reads
    // followed by a write to the first field are different from a write
    // to the second, even if all descriptors and registers match. Number
    // by first occurrence, never by the firmware's sorted DEX index.
    let mut owners = HashMap::new();
    let mut members = HashMap::new();
    if let Some(tag) = roles.and_then(|roles| roles.tag(Ref::Method, m.id)) {
        b.extend_from_slice(&[0x50, tag]);
    }
    if let Some(roles) = roles {
        roles.context(Ref::Method, m.id, &mut b);
    }
    b.word(m.flags);
    b.push(m.virtual_ as u8);
    b.small(code.regs);
    b.small(code.ins);
    b.word(code.units.len() as u32);
    let u = &code.units;
    let mut i = 0;
    while i < u.len() {
        let n = width(u, i)?;
        let op = u[i] as u8;
        b.small(u[i] as u16);
        if let Some(t) = reference(op) {
            let id = u[i + 1];
            match t {
                Ref::Type | Ref::String => kind(p, id, &mut b),
                Ref::Field | Ref::Method => {
                    let r = member(p, t, id);
                    let (d, name) = (p.text(r.owner), p.text(r.name));
                    if let Some(tag) = roles.and_then(|roles| roles.tag(t, id)) {
                        // A proven role may have any valid member name. Keep
                        // its owner, type, access direction and call registers.
                        b.extend_from_slice(&[2, tag]);
                        kind(p, r.owner, &mut b);
                        symbols.push(p.desc(r, t == Ref::Method));
                    } else if local.contains(&r.owner) && (short(name) || owner(d) != d) {
                        b.push(1);
                        let next_owner = owners.len() as u32;
                        let next_member = members.len() as u32;
                        b.uleb(*owners.entry(r.owner).or_insert(next_owner));
                        b.uleb(*members.entry((t == Ref::Method, id)).or_insert(next_member));
                        blob(&mut b, owner(d).as_bytes());
                        blob(&mut b, if short(name) { b"" } else { name.as_bytes() });
                        symbols.push(p.desc(r, t == Ref::Method));
                    } else {
                        b.push(0);
                        kind(p, r.owner, &mut b);
                        kind(p, r.name, &mut b);
                    }
                    if let Some(roles) = roles {
                        roles.context(t, id, &mut b);
                    }
                    if t == Ref::Field {
                        kind(p, r.sig, &mut b)
                    } else {
                        blob(&mut b, p.prototype(r.sig).as_bytes())
                    }
                }
            }
            for &w in &u[i + 2..i + n] {
                b.small(w as u16)
            }
        } else {
            for &w in &u[i + 1..i + n] {
                b.small(w as u16)
            }
        }
        i += n;
    }
    for tr in &code.tries {
        b.word(tr.start);
        b.word(tr.end);
        b.word(tr.handlers.len() as u32);
        for &(ty, addr) in &tr.handlers {
            kind(p, ty, &mut b);
            b.word(addr)
        }
    }
    Ok(Anchor {
        shape: hash::sha256(&b),
        symbols,
    })
}

#[derive(Default)]
pub struct Bindings {
    next: HashMap<String, String>,
    prev: HashMap<String, String>,
}
impl Bindings {
    // A call from an added method may refer to an OEM declaration outside
    // every edited method. Check the imports against the *vehicle* class
    // definitions, including the calling convention and access flags.
    pub fn require_imports(
        &self,
        p: &Pool,
        classes: &[Class],
        imports: &[(String, u32)],
    ) -> Result<()> {
        let mut wanted = HashMap::new();
        for (name, flags) in imports {
            let bound = self.next.get(name).unwrap_or(name);
            if wanted.insert(bound.as_str(), *flags).is_some() {
                return Err("duplicate import".into());
            }
        }
        let owners: HashSet<_> = wanted
            .keys()
            .filter_map(|s| s.split_once("->").map(|x| x.0))
            .collect();
        for c in classes {
            if !owners.contains(p.text(c.ty)) {
                continue;
            }
            for m in &c.methods {
                if let Some(f) = wanted.remove(p.desc(p.methods[m.id], true).as_str()) {
                    if f != method_abi(m) {
                        return Err("method access changed".into());
                    }
                }
            }
            for f in &c.fields {
                if let Some(flags) = wanted.remove(p.desc(p.fields[f.id], false).as_str()) {
                    if flags != f.flags {
                        return Err("field access changed".into());
                    }
                }
            }
        }
        match wanted.into_keys().next() {
            Some(name) => Err(format!("missing stock import {name}")),
            None => Ok(()),
        }
    }
    fn pair(&mut self, src: &str, dest: &str) -> Result<()> {
        if self
            .next
            .insert(src.into(), dest.into())
            .is_some_and(|x| x != dest)
            || self
                .prev
                .insert(dest.into(), src.into())
                .is_some_and(|x| x != src)
        {
            return Err(format!("ambiguous binding {src} -> {dest}"));
        }
        Ok(())
    }
    pub fn resolve(
        &mut self,
        p: &Pool,
        local: &HashSet<Id>,
        class: &Class,
        id: Id,
        expected: &Anchor,
        roles: Option<&Roles>,
    ) -> Result<Id> {
        let r = p.methods[id];
        let mut found = None;
        let same = class.methods.iter().filter(|m| m.id == id);
        for m in same.chain(class.methods.iter().filter(|m| m.id != id)) {
            let candidate = p.methods[m.id];
            if candidate.sig != r.sig
                || m.code.is_none()
                || (r.name != candidate.name
                    && !(short(p.text(r.name)) && short(p.text(candidate.name)))
                    && roles
                        .and_then(|roles| roles.tag(Ref::Method, m.id))
                        .is_none())
            {
                continue;
            }
            let got = anchor(p, local, m, roles)?;
            if got.shape != expected.shape {
                continue;
            }
            // Short local names can be reused. For these applications check
            // the remaining candidates even if the spelling happened to match.
            let check_peers = matches!(roles, Some(Roles::App(_))) && short(p.text(r.name));
            if !check_peers && m.id == id && got == *expected {
                found = Some((m.id, got));
                break;
            }
            if found.is_some() {
                return Err(format!("ambiguous method {}", p.desc(r, true)));
            }
            found = Some((m.id, got))
        }
        let (target, got) = found.ok_or_else(|| format!("context changed {}", p.desc(r, true)))?;
        if got.symbols.len() != expected.symbols.len() {
            return Err("inconsistent reference count".into());
        }
        self.pair(&p.desc(r, true), &p.desc(p.methods[target], true))?;
        for (src, dest) in expected.symbols.iter().zip(got.symbols) {
            let a = src.split_once("->").ok_or("missing owner")?.0;
            let b = dest.split_once("->").ok_or("missing owner")?.0;
            self.pair(a, b)?;
            self.pair(src, &dest)?;
        }
        Ok(target)
    }

    /// Only rewrite the inserted instructions. Original operands are recovered
    /// from the selected vehicle after this pass.
    pub fn relocate(&self, p: &Pool, fragments: &mut [Class]) -> Result<()> {
        let wanted: HashSet<_> = self
            .next
            .iter()
            .filter(|(a, b)| a != b && a.contains("->"))
            .map(|(_, b)| b)
            .collect();
        if wanted.is_empty() {
            return Ok(());
        }
        // Boot symbols greatly outnumber the few relocated application
        // symbols. Avoid formatting all boot member descriptors on ARM.
        let owners: HashSet<_> = wanted
            .iter()
            .filter_map(|name| p.lookup(name.split_once("->")?.0))
            .collect();
        let mut resolved = HashMap::new();
        for (method, table) in [(true, &p.methods), (false, &p.fields)] {
            for (i, &r) in table.items.iter().enumerate() {
                if !owners.contains(&r.owner) {
                    continue;
                }
                let d = p.desc(r, method);
                if wanted.contains(&d) {
                    resolved.insert(d, i as Id);
                }
            }
        }
        for c in fragments {
            for m in &mut c.methods {
                let Some(code) = &mut m.code else { continue };
                let u = &mut code.units;
                let mut pc = 0;
                while pc < u.len() {
                    let size = width(u, pc)?;
                    if let Some(t @ (Ref::Method | Ref::Field)) = reference(u[pc] as u8) {
                        let src = p.desc(member(p, t, u[pc + 1]), t == Ref::Method);
                        if let Some(dest) = self.next.get(&src).filter(|d| **d != src) {
                            u[pc + 1] = *resolved.get(dest).ok_or("missing relocated operand")?;
                        }
                    }
                    pc += size;
                }
            }
        }
        Ok(())
    }
}

fn method_abi(m: &Method) -> u32 {
    m.flags | (u32::from(m.virtual_) << 31)
}

#[cfg(feature = "tools")]
pub fn imports(
    p: &Pool,
    stock: &[Class],
    fragments: &[Class],
) -> Result<std::collections::BTreeMap<String, u32>> {
    let (mut methods, mut fields) = (HashSet::new(), HashSet::new());
    for m in fragments.iter().flat_map(|c| &c.methods) {
        let Some(code) = &m.code else { continue };
        let u = &code.units;
        let mut i = 0;
        while i < u.len() {
            let n = width(u, i)?;
            match reference(u[i] as u8) {
                Some(Ref::Method) => {
                    methods.insert(u[i + 1]);
                }
                Some(Ref::Field) => {
                    fields.insert(u[i + 1]);
                }
                _ => {}
            }
            i += n;
        }
    }
    let mut result = std::collections::BTreeMap::new();
    for c in stock {
        for m in &c.methods {
            if methods.contains(&m.id) {
                result.insert(p.desc(p.methods[m.id], true), method_abi(m));
            }
        }
        for f in &c.fields {
            if fields.contains(&f.id) {
                result.insert(p.desc(p.fields[f.id], false), f.flags);
            }
        }
    }
    Ok(result)
}
