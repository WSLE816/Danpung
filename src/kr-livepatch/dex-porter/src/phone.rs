// SPDX-License-Identifier: GPL-3.0-or-later
//! Bind service operations from actual producers and consumers in stock
//! code. A role must agree with the full hook context and imports as well.
mod flow;
use crate::model::*;
use std::collections::HashMap;

#[cfg(test)]
mod tests;

pub const SERVICE: &str =
    "Lcom/daudio/app/phoneprojection/wireless/service/WirelessPhoneProjectionService;";
const STATUS: &str = "Lcom/daudio/app/phoneprojection/wireless/info/WPPDeviceStatusInfo;";
const HANDLER: &str = "Lcom/daudio/app/phoneprojection/wireless/service/l;";
const BTCM: &str = "Lcom/daudio/app/phoneprojection/c/b;";
const MANAGER: &str = "Lcom/broadcom/bt/hfdevice/hfbtcm/HfDeviceBTCMManager;";
const SWITCH: &str = "Lkr/danpung/usbexisting/DanpungPendingSwitch;";
const RUNTIME: &str = "Lkr/danpung/usbexisting/DanpungPendingSwitch$ReflectRuntime;";
const ROLES: [&str; 4] = ["mPPType", "mTransferType", "mDeviceStatus", "mReadyStatus"];
const LEGACY: [&str; 4] = ["jN", "iU", "jO", "jP"];
const RECENT: [&str; 4] = ["jP", "iW", "jQ", "jR"];

fn unique<T>(mut items: impl Iterator<Item = T>) -> Option<T> {
    let first = items.next()?;
    items.next().is_none().then_some(first)
}

// Reflection selects a no-arg method by name, without a return descriptor.
// A second such declaration (even one returning void) is ambiguous.
fn no_args<'a>(p: &Pool, class: &'a Class, name: Id) -> Option<&'a Method> {
    unique(class.methods.iter().filter(|m| {
        let r = p.methods[m.id];
        r.name == name && p.protos[r.sig].args.is_empty()
    }))
}

fn field(p: &Pool, class: &Class, name: &str, ty: &str) -> Option<Id> {
    let id = p.lookup(name)?;
    let f = unique(class.fields.iter().filter(|f| p.fields[f.id].name == id))?;
    let r = p.fields[f.id];
    (f.flags & STATIC == 0 && r.owner == class.ty && p.text(r.sig) == ty).then_some(f.id)
}

fn reader(p: &Pool, class: &Class, m: &Method) -> Option<Id> {
    let r = p.methods[m.id];
    let proto = &p.protos[r.sig];
    let code = m.code.as_deref()?;
    // Keep the public final no-argument contract. Only a proven trace
    // and a bounded chain of integer moves may surround the direct read.
    if !m.virtual_
        || r.owner != class.ty
        || m.flags & !0x10 != PUBLIC
        || (m.flags | class.flags) & 0x10 == 0
        || !proto.args.is_empty()
        || p.bytes(proto.ret) != b"I"
        || code.ins != 1
        || !code.tries.is_empty()
    {
        return None;
    }
    let loggers = crate::layout::Loggers::default();
    let words = crate::layout::entry(p, class, code, &loggers)?;
    let [get, field_id, tail @ ..] = words else {
        return None;
    };
    let this = u32::from(code.regs.checked_sub(1)?);
    let mut value = (get >> 8) & 15;
    if get & 255 != 0x52 || get >> 12 != this || value > this {
        return None;
    }
    let mut rest = tail;
    for _ in 0..=8 {
        if let [ret] = rest {
            return (*ret == value << 8 | 0x0f).then_some(*field_id);
        }
        // Logging after iget is legal only while the returned value
        // survives and the parameter register remains untouched.
        if let Some((size, slots)) = crate::layout::diagnostic(p, class, rest, &loggers) {
            if slots.iter().any(|&r| r >= this || r == value) {
                return None;
            }
            rest = &rest[size..];
            if rest.first() == Some(&0) {
                rest = &rest[1..];
            }
            continue;
        }
        let (&op, args) = rest.split_first()?;
        let (dst, src, tail) = match (op as u8, args) {
            (0x01, _) => ((op >> 8) & 15, op >> 12, args),
            (0x02, [from, tail @ ..]) => (op >> 8, *from, tail),
            (0x03, [to, from, tail @ ..]) if op == 3 => (*to, *from, tail),
            _ => return None,
        };
        if src != value || dst >= this {
            return None;
        }
        value = dst;
        rest = tail;
    }
    None
}

fn readers(p: &Pool, status: &Class) -> Result<[Id; 4]> {
    let mut names = [NONE; 4];
    for (slot, role) in names.iter_mut().zip(ROLES) {
        let id = field(p, status, role, "I")
            .ok_or_else(|| format!("PhoneProjection: missing or ambiguous field {role}"))?;
        let method = unique(
            status
                .methods
                .iter()
                .filter(|m| reader(p, status, m) == Some(id)),
        )
        .ok_or_else(|| format!("PhoneProjection: no unique direct reader of {role}"))?;
        let name = p.methods[method.id].name;
        if no_args(p, status, name).is_none() || !valid_symbol(p.text(name)) {
            return Err(format!("PhoneProjection: invalid reader for {role}"));
        }
        *slot = name;
    }
    Ok(names)
}

const SERVICE_ROLES: [&str; 7] = [
    "apReady",
    "btManager",
    "handlerOwner",
    "devices",
    "queue",
    "current",
    "requested",
];

fn valid_symbol(name: &str) -> bool {
    !name.is_empty()
        && name.len() <= 128
        && name
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'$'))
}

/// Method and field indices are separate namespaces, even when their
/// numeric values or obfuscated names happen to agree.
#[derive(Debug, Clone, Copy)]
pub struct Roles {
    methods: [Id; 5],
    fields: [Id; 6],
    // Methods proving handler delivery, queue creation/consumption and
    // device selection. Their IDs are distinct from field reference IDs.
    evidence: [Id; 4],
    // Called directly by injected bytecode. This is not a Java reflection slot.
    spp_check: Id,
    // The helper reads this method by name with exactly two String arguments.
    record: Id,
}

impl Roles {
    pub(super) fn layout_role(&self, id: Id) -> Option<u8> {
        if self.methods[0] == id {
            return Some(1);
        }
        // Layout keys only. They do not add any names to the reflection table.
        self.evidence
            .iter()
            .position(|m| *m == id)
            .map(|i| 12 + i as u8)
    }

    /// Only internal callers can be relinked. handleMessage and onCreate
    /// have fixed Android entry points.
    fn method_tag(&self, id: Id) -> Option<u8> {
        if id == self.spp_check {
            // Separate from the table and the layout tags, with no direct edit.
            return Some(0x80);
        }
        if id == self.record {
            return Some(0x81);
        }
        if let Some(i) = self.methods.iter().position(|&m| m == id) {
            return Some(i as u8 + 1);
        }
        self.layout_role(id).filter(|tag| matches!(tag, 14 | 15))
    }

    pub fn tag(&self, kind: Ref, id: Id) -> Option<u8> {
        match kind {
            Ref::Method => self.method_tag(id),
            Ref::Field => self
                .fields
                .iter()
                .position(|&f| f == id)
                .map(|i| i as u8 + 6),
            _ => None,
        }
    }
    #[cfg(feature = "tools")]
    pub fn report<'a>(&self, p: &'a Pool) -> impl Iterator<Item = (&'static str, &'a str)> {
        ROLES
            .into_iter()
            .chain(SERVICE_ROLES)
            .zip(self.names(p).map(|i| p.text(i)))
    }
    fn names(&self, p: &Pool) -> [Id; 11] {
        let [action, kind, transport, state, ready] = self.methods.map(|i| p.methods[i].name);
        let [bt, owner, list, handler, current, next] = self.fields.map(|i| p.fields[i].name);
        [
            kind, transport, state, ready, action, bt, owner, list, handler, current, next,
        ]
    }
    // A known table is a space-saving encoding, not an input to discovery.
    // A field swap between two status objects must trigger rebinding even
    // when every declared type and every method name is unchanged.
    fn known(&self, p: &Pool, layout: u16) -> bool {
        let expected = match layout {
            39 => ["dg", "xy", "Gv", "lN", "lO", "lP", "lQ"],
            139 => ["dd", "xw", "Gv", "lL", "lM", "lN", "lO"],
            40 => ["dd", "xz", "Gw", "lL", "lM", "lN", "lO"],
            140 => ["dd", "xx", "Gw", "lL", "lM", "lN", "lO"],
            240 => ["dg", "xz", "Gw", "lN", "lO", "lP", "lQ"],
            _ => return false,
        };
        let names = self.names(p).map(|n| p.text(n));
        names[..4]
            == if matches!(layout, 39 | 139) {
                LEGACY
            } else {
                RECENT
            }
            && names[4..] == expected
    }
}

pub fn discover(p: &Pool, classes: &[Class]) -> Result<Roles> {
    let class = |name: &str| {
        let ty = p.lookup(name);
        unique(classes.iter().filter(|c| Some(c.ty) == ty))
            .ok_or_else(|| format!("PhoneProjection: missing or duplicate {name}"))
    };
    let status = class(STATUS)?;
    flow::resolve(
        p,
        class(SERVICE)?,
        class(HANDLER)?,
        class(BTCM)?,
        status,
        readers(p, status)?,
    )
}

fn service_layout(p: &Pool, service: &Class, handler: &Class, btcm: &Class) -> Result<u16> {
    let resume = |name, ret: &str, access| {
        p.lookup(name)
            .and_then(|id| no_args(p, service, id))
            .is_some_and(|m| {
                let r = p.methods[m.id];
                m.flags & 15 == access && p.text(p.protos[r.sig].ret) == ret && m.code.is_some()
            })
    };
    let old = resume("dg", "V", PUBLIC);
    let new = resume("dg", "Z", 2) && resume("dd", "V", PUBLIC);
    // A different reader name is never evidence for changing an action,
    // handler or list. CVEV V040 and CEEV V039 mix the two sets of names.
    let options = [
        (39, true, "xy", "Gv"),
        (139, false, "xw", "Gv"),
        (40, false, "xz", "Gw"),
        (140, false, "xx", "Gw"),
        (240, true, "xz", "Gw"),
    ];
    unique(
        options
            .into_iter()
            .filter_map(|(layout, legacy, bt, owner)| {
                let [list, queue, current, next] = if legacy {
                    ["lN", "lO", "lP", "lQ"]
                } else {
                    ["lL", "lM", "lN", "lO"]
                };
                ((if legacy { old } else { new })
                    && field(p, btcm, bt, MANAGER).is_some()
                    && field(p, handler, owner, SERVICE).is_some()
                    && field(p, service, list, "Ljava/util/List;").is_some()
                    && field(p, service, queue, HANDLER).is_some()
                    && field(p, service, current, STATUS).is_some()
                    && field(p, service, next, STATUS).is_some())
                .then_some(layout)
            }),
    )
    .ok_or_else(|| "PhoneProjection: missing or ambiguous service layout".into())
}

fn bind_slots(p: &Pool, helper: &mut Class, names: [Id; 11], rebind: bool) -> Result<()> {
    let method = unique(
        helper
            .methods
            .iter_mut()
            .filter(|m| p.bytes(p.methods[m.id].name) == b"<clinit>"),
    )
    .and_then(|m| m.code.as_deref_mut())
    .ok_or("PhoneProjection: missing role table")?;
    let mut slots = [None; 11];
    let u = &mut method.units;
    let mut pc = 0;
    while pc < u.len() {
        let size = width(u, pc)?;
        if matches!(u[pc] as u8, 0x1a | 0x1b) {
            if let Some(role) = p.text(u[pc + 1]).strip_prefix('@') {
                if let Some(i) = ROLES.iter().chain(&SERVICE_ROLES).position(|&r| r == role) {
                    if slots[i].replace(pc + 1).is_some() {
                        return Err("PhoneProjection: duplicate role slot".into());
                    }
                }
            }
        }
        pc += size;
    }
    if slots.contains(&None) {
        return Err("PhoneProjection: incomplete role table".into());
    }
    // Keep the independently assembled DEX byte identical on the stock
    // matrix. On variants bind all eleven in one pass, including swapped names.
    if rebind {
        for (at, name) in slots.into_iter().flatten().zip(names) {
            u[at] = name;
        }
    }
    Ok(())
}

/// Patch a single argument in Danpung's own helper. Replacing an interned
/// string would also retarget the unrelated j(String) Bluetooth query.
fn bind_record(p: &Pool, fragments: &mut [Class], record: Id) -> Result<()> {
    let helper = unique(fragments.iter_mut().filter(|c| p.text(c.ty) == RUNTIME))
        .ok_or("PhoneProjection: missing or ambiguous record helper")?;
    let method = unique(helper.methods.iter_mut().filter(|m| {
        let r = p.methods[m.id];
        p.text(r.name) == "oemRecord"
            && flow::signature(
                p,
                r.sig,
                &[
                    "Ljava/lang/Object;",
                    "Lkr/danpung/usbexisting/SwitchCore$Peer;",
                ],
                "[I",
            )
    }))
    .and_then(|m| m.code.as_deref_mut())
    .ok_or("PhoneProjection: missing record adapter")?;
    let u = &mut method.units;
    let mut slot = None;
    let mut pc = 0;
    while pc < u.len() {
        let size = width(u, pc)?;
        if matches!(u[pc] as u8, 0x1a | 0x1b) && p.text(u[pc + 1]) == "j" {
            let Some(&[op, callee, regs, ..]) = u.get(pc + size..) else {
                return Err("PhoneProjection: incomplete record call".into());
            };
            let name_reg = u[pc] >> 8;
            let call = match op as u8 {
                0x70 => op >> 12 == 5 && (regs >> 8) & 15 == name_reg,
                0x76 => op >> 8 == 5 && regs.checked_add(2) == Some(name_reg),
                _ => false,
            };
            let valid = call
                && p.methods.items.get(callee as usize).is_some_and(|r| {
                    r.owner == helper.ty
                        && p.text(r.name) == "call"
                        && flow::signature(
                            p,
                            r.sig,
                            &[
                                "Ljava/lang/Object;",
                                "Ljava/lang/String;",
                                "[Ljava/lang/Class;",
                                "[Ljava/lang/Object;",
                            ],
                            "Ljava/lang/Object;",
                        )
                });
            if !valid || slot.replace(pc + 1).is_some() {
                return Err("PhoneProjection: invalid or ambiguous record import".into());
            }
        }
        pc += size;
    }
    u[slot.ok_or("PhoneProjection: missing record import")?] = p.methods[record].name;
    Ok(())
}

pub fn bind(
    p: &Pool,
    classes: &[Class],
    stock: &HashMap<Id, usize>,
    fragments: &mut [Class],
    roles: &Roles,
) -> Result<()> {
    let class = |name| {
        p.lookup(name)
            .and_then(|id| stock.get(&id))
            .and_then(|&i| classes.get(i))
            .ok_or("PhoneProjection class missing")
    };
    let known = service_layout(p, class(SERVICE)?, class(HANDLER)?, class(BTCM)?)
        .is_ok_and(|layout| roles.known(p, layout));
    bind_record(p, fragments, roles.record)?;
    let helper = unique(fragments.iter_mut().filter(|c| p.text(c.ty) == SWITCH))
        .ok_or("PhoneProjection: missing or ambiguous Danpung table")?;
    bind_slots(p, helper, roles.names(p), !known)
}
