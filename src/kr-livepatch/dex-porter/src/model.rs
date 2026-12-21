// SPDX-License-Identifier: GPL-3.0-or-later
//! References are interned independently of the input/output order. Code uses
//! DEX code-unit offsets; a reference operand holds a symbol until final layout.
use std::cmp::Ordering;
use std::collections::HashMap;
use std::hash::Hash;
use std::ops::Index;
use std::rc::Rc;
pub type Id = u32;
pub const NONE: Id = u32::MAX;
pub type Result<T> = std::result::Result<T, String>;

#[derive(Default)]
pub struct Symbols<T> {
    pub items: Vec<T>,
    index: HashMap<T, Id>,
}
impl<T: Hash + Eq + Clone> Symbols<T> {
    fn rollback(&mut self, len: usize) {
        for added in self.items.drain(len..) {
            self.index.remove(&added);
        }
    }

    pub fn intern(&mut self, v: T) -> Id {
        if let Some(&i) = self.index.get(&v) {
            return i;
        }
        let i = self.items.len() as Id;
        self.items.push(v.clone());
        self.index.insert(v, i);
        i
    }
}
impl<T> Index<Id> for Symbols<T> {
    type Output = T;
    fn index(&self, i: Id) -> &T {
        &self.items[i as usize]
    }
}
#[derive(Clone, Debug, Eq, PartialEq, Hash, Default)]
pub struct Proto {
    pub ret: Id,
    pub args: Vec<Id>,
}
#[derive(Clone, Copy, Debug, Eq, PartialEq, Hash, Default)]
pub struct Member {
    pub owner: Id,
    pub name: Id,
    pub sig: Id,
}
#[derive(Default)]
pub struct Pool {
    pub strings: Symbols<Rc<[u8]>>,
    pub protos: Symbols<Proto>,
    pub fields: Symbols<Member>,
    pub methods: Symbols<Member>,
}
impl Pool {
    // Preparation interns names and references but never rewrites an existing
    // symbol. An unsuccessful probe cannot leave its imports for the next one.
    pub fn try_extend<T>(&mut self, f: impl FnOnce(&mut Self) -> Result<T>) -> Result<T> {
        let mark = (
            self.strings.items.len(),
            self.protos.items.len(),
            self.fields.items.len(),
            self.methods.items.len(),
        );
        let result = f(self);
        if result.is_err() {
            self.methods.rollback(mark.3);
            self.fields.rollback(mark.2);
            self.protos.rollback(mark.1);
            self.strings.rollback(mark.0);
        }
        result
    }

    pub fn sid(&mut self, b: &[u8]) -> Id {
        self.strings
            .index
            .get(b)
            .copied()
            .unwrap_or_else(|| self.strings.intern(Rc::from(b)))
    }
    pub fn element(&mut self, id: Id, dimensions: usize) -> Id {
        let s = self.strings[id].clone();
        self.sid(&s[dimensions..])
    }
    pub fn lookup(&self, s: &str) -> Option<Id> {
        self.strings.index.get(s.as_bytes()).copied()
    }
    pub fn bytes(&self, i: Id) -> &[u8] {
        &self.strings[i]
    }
    pub fn text(&self, i: Id) -> &str {
        std::str::from_utf8(self.bytes(i)).unwrap_or("<mutf8>")
    }
    pub fn desc(&self, m: Member, method: bool) -> String {
        let prefix = format!("{}->{}", self.text(m.owner), self.text(m.name));
        if method {
            format!("{prefix}{}", self.prototype(m.sig))
        } else {
            format!("{prefix}:{}", self.text(m.sig))
        }
    }
    pub fn prototype(&self, id: Id) -> String {
        let p = &self.protos[id];
        let mut out = String::from("(");
        for &t in &p.args {
            out.push_str(self.text(t))
        }
        out.push(')');
        out.push_str(self.text(p.ret));
        out
    }
    pub fn kind(&self, ty: Id) -> u8 {
        self.bytes(ty).first().copied().unwrap_or(0)
    }
    pub fn wide(&self, ty: Id) -> bool {
        matches!(self.kind(ty), b'D' | b'J')
    }
    pub fn reference(&self, ty: Id) -> bool {
        matches!(self.kind(ty), b'[' | b'L')
    }
    pub fn words(&self, proto: Id) -> u32 {
        self.protos[proto]
            .args
            .iter()
            .map(|&t| 1 + self.wide(t) as u32)
            .sum()
    }
    pub fn shorty(&mut self, proto: Id) -> Id {
        let p = &self.protos[proto];
        let types = std::iter::once(&p.ret).chain(&p.args);
        let s: Vec<_> = types
            .map(|&t| {
                if self.reference(t) {
                    b'L'
                } else {
                    self.kind(t)
                }
            })
            .collect();
        self.sid(&s)
    }
    pub fn cmp_str(&self, a: Id, b: Id) -> Ordering {
        if a == b {
            return Ordering::Equal;
        }
        let (a, b) = (self.bytes(a), self.bytes(b));
        // MUTF-8 preserves UTF-16 code-unit order, except its two-byte U+0000.
        if a.contains(&0xc0) || b.contains(&0xc0) {
            let rank = |&x: &u8| if x == 0xc0 { 0 } else { x };
            return a.iter().map(rank).cmp(b.iter().map(rank));
        }
        a.cmp(b)
    }
    pub fn cmp_types(&self, ta: &[Id], tb: &[Id]) -> Ordering {
        for (&a, &b) in ta.iter().zip(tb) {
            if a != b {
                return self.cmp_str(a, b);
            }
        }
        ta.len().cmp(&tb.len())
    }
    pub fn cmp_proto(&self, a: Id, b: Id) -> Ordering {
        if a == b {
            return Ordering::Equal;
        }
        let (x, y) = (&self.protos[a], &self.protos[b]);
        self.cmp_str(x.ret, y.ret)
            .then_with(|| self.cmp_types(&x.args, &y.args))
    }
    pub fn cmp_method(&self, a: Id, b: Id) -> Ordering {
        let (a, b) = (self.methods[a], self.methods[b]);
        self.cmp_str(a.owner, b.owner)
            .then_with(|| self.cmp_str(a.name, b.name))
            .then_with(|| self.cmp_proto(a.sig, b.sig))
    }
    pub fn cmp_field(&self, a: Id, b: Id) -> Ordering {
        let (a, b) = (self.fields[a], self.fields[b]);
        self.cmp_str(a.owner, b.owner)
            .then_with(|| self.cmp_str(a.name, b.name))
            .then_with(|| self.cmp_str(a.sig, b.sig))
    }
}
#[derive(Clone, Debug, Eq, PartialEq, Hash)]
pub enum Value {
    Number(u8, u64),
    Index(u8, Id),
    Array(Vec<Value>),
    Nested(Annotation),
    Null,
    Bool(bool),
}
#[derive(Clone, Debug, Eq, PartialEq, Hash)]
pub struct Annotation {
    pub visibility: u8,
    pub ty: Id,
    pub elements: Vec<(Id, Value)>,
}
pub type Anns = Vec<Annotation>;
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct Field {
    pub id: Id,
    pub flags: u32,
    pub value: Option<Value>,
    pub anns: Anns,
}
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct Method {
    pub id: Id,
    pub flags: u32,
    pub virtual_: bool,
    pub code: Option<Box<Code>>,
    pub anns: Anns,
    pub params: Vec<Anns>,
}
#[derive(Clone, Debug, Eq, PartialEq, Hash)]
pub struct Try {
    pub start: u32,
    pub end: u32,
    pub handlers: Vec<(Id, u32)>,
}
#[derive(Clone, Debug, Eq, PartialEq)]
pub enum DebugOp {
    Line(i32),
    Local(u32, Id, Id, Id),
    End(u32),
    Restart(u32),
    Prologue,
    Epilogue,
    File(Id),
}
#[derive(Clone, Debug, Eq, PartialEq, Default)]
pub struct Debug {
    pub names: Vec<Id>,
    pub events: Vec<(u32, DebugOp)>,
}
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct Code {
    pub regs: u16,
    pub ins: u16,
    pub units: Vec<u32>,
    pub tries: Vec<Try>,
    pub debug: Debug,
}
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct Class {
    pub ty: Id,
    pub flags: u32,
    pub parent: Id,
    pub interfaces: Vec<Id>,
    pub file: Id,
    pub fields: Vec<Field>,
    pub methods: Vec<Method>,
    pub anns: Anns,
}
pub const STATIC: u32 = 8;
pub const INTERFACE: u32 = 0x200;
pub const PUBLIC: u32 = 1;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Ref {
    String,
    Type,
    Field,
    Method,
}
pub fn reference(op: u8) -> Option<Ref> {
    Some(match op {
        0x1a | 0x1b => Ref::String,
        0x1c | 0x1f | 0x20 | 0x22..=0x25 => Ref::Type,
        0x52..=0x6d | 0xe3..=0xeb | 0xfc..=0xfe => Ref::Field,
        0x6e..=0x72 | 0x74..=0x78 | 0xf0 => Ref::Method,
        _ => return None,
    })
}
pub fn width(u: &[u32], p: usize) -> Result<usize> {
    let word = *u.get(p).ok_or("missing instruction")?;
    let n = match word as u8 {
        0 if word != 0 => {
            // A payload count is a 16-bit Dalvik code unit even after
            // references in the same buffer have been widened for linking.
            let size = *u.get(p + 1).ok_or("missing payload size")?;
            let size = usize::from(u16::try_from(size).map_err(|_| "invalid payload size")?);
            match word {
                0x100 => 4 + size * 2,
                0x200 => 2 + size * 4,
                0x300 if matches!(size, 1 | 2 | 4 | 8) && p + 4 <= u.len() => {
                    let bytes = u64::from(u[p + 2] | u[p + 3] << 16) * size as u64;
                    if bytes > 32 << 20 {
                        return Err("array payload too large".into());
                    }
                    4 + (bytes as usize).div_ceil(2)
                }
                _ => return Err("invalid payload".into()),
            }
        }
        0
        | 0x01
        | 0x04
        | 0x07
        | 0x0a..=0x12
        | 0x1d
        | 0x1e
        | 0x21
        | 0x27
        | 0x28
        | 0x7b..=0x8f
        | 0xb0..=0xcf
        | 0xf1 => 1,
        0x02
        | 0x05
        | 0x08
        | 0x13
        | 0x15
        | 0x16
        | 0x19
        | 0x1a
        | 0x1c
        | 0x1f
        | 0x20
        | 0x22
        | 0x23
        | 0x29
        | 0x2d..=0x3d
        | 0x44..=0x6d
        | 0x90..=0xaf
        | 0xd0..=0xeb
        | 0xf2..=0xf7
        | 0xfc..=0xfe => 2,
        0x03
        | 0x06
        | 0x09
        | 0x14
        | 0x17
        | 0x1b
        | 0x24..=0x26
        | 0x2a..=0x2c
        | 0x6e..=0x72
        | 0x74..=0x78
        | 0xee..=0xf0
        | 0xf8..=0xfb => 3,
        0x18 => 5,
        op => return Err(format!("unsupported opcode {op:02x} at {p}")),
    };
    if n > u.len() - p {
        return Err("instruction overrun".into());
    }
    Ok(n)
}

#[cfg(test)]
mod symbol_tests {
    use super::*;

    #[test]
    fn failed_rule_discards_only_its_imports_and_reuses_ids() {
        let mut pool = Pool::default();
        let owner = pool.sid(b"LStock;");
        let counts = |p: &Pool| {
            [
                p.strings.items.len(),
                p.protos.items.len(),
                p.fields.items.len(),
                p.methods.items.len(),
            ]
        };
        let extend = |p: &mut Pool, name: &[u8]| {
            let name = p.sid(name);
            let sig = p.protos.intern(Proto {
                ret: owner,
                args: vec![owner],
            });
            let field = p.fields.intern(Member {
                owner,
                name,
                sig: owner,
            });
            let method = p.methods.intern(Member { owner, name, sig });
            (name, sig, field, method)
        };
        let existing = extend(&mut pool, b"saved");
        let before = counts(&pool);
        let failed = pool.try_extend(|p| {
            assert_eq!(existing, extend(p, b"saved"));
            let temp = p.sid(b"LRejected;");
            p.protos.intern(Proto {
                ret: temp,
                args: vec![],
            });
            extend(p, b"rejected");
            Err::<(), _>("role mismatch".to_owned())
        });
        assert!(failed.is_err());
        assert_eq!(counts(&pool), before);
        assert_eq!(pool.lookup("LRejected;"), None);
        assert_eq!(pool.lookup("rejected"), None);
        assert_eq!(existing, extend(&mut pool, b"saved"));
        let accepted = pool.try_extend(|p| Ok(extend(p, b"accepted"))).unwrap();
        assert_eq!(accepted, (2, existing.1, 1, 1));
        assert_eq!(pool.text(pool.methods[accepted.3].name), "accepted");
        assert_eq!(pool.text(pool.fields[accepted.2].name), "accepted");
        assert_eq!(extend(&mut pool, b"rejected"), (3, existing.1, 2, 2));
    }
}

#[cfg(test)]
mod width_tests {
    use super::width;

    #[test]
    fn empty_and_out_of_range_pc_are_errors() {
        for (code, pc) in [(&[][..], 0), (&[0][..], 1), (&[0][..], usize::MAX)] {
            assert!(width(code, pc).is_err());
        }
    }

    #[test]
    fn only_complete_dalvik_payloads_are_accepted() {
        for payload in [
            &[0x100, 1, 0, 0, 4, 0][..],
            &[0x200, 1, 3, 0, 6, 0][..],
            &[0x300, 1, 3, 0, 1, 2][..],
        ] {
            assert_eq!(width(payload, 0), Ok(payload.len()));
            for end in 1..payload.len() {
                assert!(width(&payload[..end], 0).is_err());
            }
        }
        assert!(width(&[0x200, u32::MAX], 0).is_err());
        assert!(width(&[0x300, 8, 0xffff, 0xffff], 0).is_err());
    }
}
