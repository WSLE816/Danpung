// SPDX-License-Identifier: GPL-3.0-or-later
//! The stock DiPO logger has short names. Only accept the two-String
//! adapters which forward to a self-contained level switch, plus stock
//! class initialization of lock objects. In particular a synchronized
//! wrapper with its own observable effects is not an ignorable trace.
use crate::model::*;
use std::collections::HashSet;

const OWNER: &str = "Lcom/daudio/app/dipo/a/a;";
const BUILDER: &str = "Ljava/lang/StringBuilder;";
const OBJECT: &str = "Ljava/lang/Object;";
const TEXT: &str = "(Ljava/lang/String;Ljava/lang/String;)I";

pub(crate) fn platform(p: &Pool, m: Member) -> bool {
    matches!(
        p.text(m.owner),
        "Landroid/util/Log;" | "Landroid/util/Slog;"
    ) && matches!(p.text(m.name), "d" | "i" | "v" | "w" | "e")
        && p.prototype(m.sig) == TEXT
}

fn initializer(p: &Pool, c: &Class, code: &Code) -> bool {
    if !code.tries.is_empty() || code.ins != 0 || code.regs != 1 {
        return false;
    }
    let Some((&0xe, body)) = code.units.split_last() else {
        return false;
    };
    let mut fields = HashSet::new();
    for group in body.chunks(7) {
        let [0x22, ty, 0x1070, init, 0, 0x69, field] = group else {
            return false;
        };
        let m = p.methods[*init];
        let f = p.fields[*field];
        if p.text(*ty) != OBJECT
            || m.owner != *ty
            || p.text(m.name) != "<init>"
            || p.prototype(m.sig) != "()V"
            || f.owner != c.ty
            || f.sig != *ty
            || !c
                .fields
                .iter()
                .any(|x| x.id == *field && x.flags & STATIC != 0)
            || !fields.insert(*field)
        {
            return false;
        }
    }
    true
}

// A dispatcher can only format String arguments and call framework logging
// methods. No arbitrary accessors, writes, monitor operations or callbacks.
// Its six switch arms must end at the same return and cannot form a cycle.
fn dispatch(p: &Pool, code: &Code) -> Option<()> {
    if !code.tries.is_empty() || code.ins != 3 || code.regs != 6 {
        return None;
    }
    let u = &code.units;
    let [0x12, 0x32b, payload, 0, 0x3b, 2, 0xe, ..] = u.as_slice() else {
        return None;
    };
    let table = 1 + *payload as usize;
    if !table.is_multiple_of(2)
        || u.get(table..table + 4)? != [0x100, 6, 0, 0]
        || table + 16 != u.len()
    {
        return None;
    }
    let mut starts = HashSet::new();
    for chunk in u[table + 4..].as_chunks::<2>().0 {
        if chunk[1] != 0 || !starts.insert(1 + chunk[0] as usize) {
            return None;
        }
    }
    let mut pc = 7;
    while pc < table {
        if !starts.remove(&pc) {
            return None;
        }
        let mut outputs = 0;
        loop {
            let n = width(u, pc).ok()?;
            let op = u[pc] as u8;
            match op {
                0x1a | 0x0a | 0x0c => {}
                0x22 if p.text(u[pc + 1]) == BUILDER => {}
                0x6e | 0x70 | 0x71 => {
                    let m = p.methods[u[pc + 1]];
                    if op == 0x71 && platform(p, m) {
                        outputs += 1;
                    } else if p.text(m.owner) != BUILDER
                        || !matches!(
                            (op, p.text(m.name), p.prototype(m.sig).as_str()),
                            (0x70, "<init>", "()V")
                                | (
                                    0x6e,
                                    "append",
                                    "(Ljava/lang/String;)Ljava/lang/StringBuilder;"
                                )
                                | (0x6e, "toString", "()Ljava/lang/String;")
                        )
                    {
                        return None;
                    }
                }
                0x28 | 0x29 => {
                    let delta = if op == 0x28 {
                        (u[pc] >> 8) as i8 as isize
                    } else {
                        u[pc + 1] as i16 as isize
                    };
                    if pc.checked_add_signed(delta) != Some(4) || outputs != 1 {
                        return None;
                    }
                    pc += n;
                    break;
                }
                _ => return None,
            }
            pc += n;
            if pc >= table {
                return None;
            }
        }
    }
    (pc == table && starts.is_empty()).then_some(())
}

#[derive(Default)]
pub(crate) struct Loggers(HashSet<Id>);
impl Loggers {
    pub(crate) fn contains(&self, id: Id) -> bool {
        self.0.contains(&id)
    }
    pub(crate) fn find(p: &Pool, classes: &[Class]) -> Self {
        let Some(c) = classes.iter().find(|c| p.text(c.ty) == OWNER) else {
            return Self::default();
        };
        if c.parent == NONE || p.text(c.parent) != OBJECT || !c.interfaces.is_empty() {
            return Self::default();
        }
        let mut sinks = HashSet::new();
        for method in &c.methods {
            let m = p.methods[method.id];
            if p.text(m.name) == "<clinit>"
                && !method.code.as_deref().is_some_and(|b| initializer(p, c, b))
            {
                return Self::default();
            }
            if simple(method)
                && p.prototype(m.sig) == "(ILjava/lang/String;Ljava/lang/String;)V"
                && method
                    .code
                    .as_deref()
                    .and_then(|b| dispatch(p, b))
                    .is_some()
            {
                sinks.insert(method.id);
            }
        }
        let mut accepted = HashSet::new();
        for m in &c.methods {
            if !simple(m)
                || p.prototype(p.methods[m.id].sig) != "(Ljava/lang/String;Ljava/lang/String;)V"
            {
                continue;
            }
            let Some(code) = m.code.as_deref() else {
                continue;
            };
            if !code.tries.is_empty() || code.regs != 3 || code.ins != 2 {
                continue;
            }
            // Both nullable arguments are guarded, then passed in order with
            // a literal level in v0. No return value can be consumed.
            if let [0x138, 8, 0x238, 6, level, 0x3071, target, 0x210, 0xe] = code.units.as_slice() {
                if level & 0x0fff == 0x12 && level >> 12 < 6 && sinks.contains(target) {
                    accepted.insert(m.id);
                }
            }
        }
        Self(accepted)
    }
}
fn simple(m: &Method) -> bool {
    // Reject synchronized, native, abstract and declared-synchronized.
    m.flags & (STATIC | 0x20 | 0x100 | 0x400 | 0x20000) == STATIC
}
