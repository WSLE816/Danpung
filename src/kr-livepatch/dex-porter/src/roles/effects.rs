// SPDX-License-Identifier: GPL-3.0-or-later
//! Evidence shared by the six non-PhoneProjection applications. Only scan
//! edited classes. No recursive traversal, device state, or saved stock code.
use super::*;
use crate::{binary::Output, hash, link};

#[derive(Default)]
pub(super) struct Graph {
    uses: HashMap<Id, u16>,
    inbound: HashMap<Id, u8>,
    delegates: HashMap<Id, [u8; 32]>,
}

// The same field used to initialize a listener and later queried by a
// callback is different from an output written in that callback. OR masks
// ignore definition order and repeated accesses from equivalent contexts.
fn origin(p: &Pool, m: &Method) -> u8 {
    let member = p.methods[m.id];
    let proto = &p.protos[member.sig];
    match p.text(member.name) {
        "<init>" => 1,
        "<clinit>" => 2,
        _ => {
            let query = p.text(proto.ret) != "V";
            let kind = 2 + 2 * u32::from(query) + u32::from(!proto.args.is_empty());
            (1 << kind) | if m.flags & STATIC != 0 { 64 } else { 128 }
        }
    }
}

impl Graph {
    pub(super) fn inspect(
        &mut self,
        p: &Pool,
        c: &Class,
        local: &HashSet<Id>,
        labels: &HashMap<Id, Role>,
        views: &crate::layout::Views,
    ) -> Result<()> {
        let mut evidence = vec![];
        for method in &c.methods {
            let Some(code) = views
                .get(&method.id)
                .map(|v| &v.code)
                .or(method.code.as_deref())
            else {
                continue;
            };
            let from = origin(p, method);
            let mut state = hash::Sha256Blocks::default();
            let mut flushed = false;
            evidence.clear();
            walk(code, |_, ins| {
                let op = ins[0] as u8;
                let Some(t @ (Ref::Field | Ref::Method)) = reference(op) else {
                    return;
                };
                let id = ins[1];
                let field = t == Ref::Field;
                let r = if field {
                    // A platform field can be used by many unrelated callbacks.
                    // Only its declaring class can contribute the peer-use mask.
                    if p.fields[id].owner == c.ty {
                        let write = matches!(op, 0x59..=0x5f | 0x67..=0x6d | 0xe4 | 0xe6 | 0xe9 | 0xeb | 0xfc | 0xfe);
                        *self.uses.entry(id).or_default() |=
                            u16::from(from) << if write { 8 } else { 0 };
                    }
                    p.fields[id]
                } else {
                    if p.methods[id].owner == c.ty {
                        *self.inbound.entry(id).or_default() |= from;
                    }
                    p.methods[id]
                };
                // A wrapper's own instructions can stay identical when the
                // delegated work changes. Include the typed effects one hop
                // down, excluding volatile DEX IDs, addresses and short names.
                evidence.push(op);
                let app = local.contains(&r.owner);
                let owner = p.text(r.owner);
                link::blob(
                    &mut evidence,
                    if app { link::owner(owner) } else { owner }.as_bytes(),
                );
                let role = if field { None } else { labels.get(&id) };
                evidence.push(role.map_or(0, |v| *v as u8));
                let name = p.text(r.name);
                // Never normalize short framework calls such as Map.get/put.
                link::blob(
                    &mut evidence,
                    if role.is_some() || (app && link::short(name)) {
                        b""
                    } else {
                        name.as_bytes()
                    },
                );
                if field {
                    link::kind(p, r.sig, &mut evidence);
                } else {
                    let proto = &p.protos[r.sig];
                    link::kind(p, proto.ret, &mut evidence);
                    evidence.uleb(proto.args.len() as u32);
                    for &arg in &proto.args {
                        link::kind(p, arg, &mut evidence);
                    }
                }
                // Repeated references can expand one compact instruction
                // into many descriptor bytes. Retain at most one partial
                // block between batches, even on large dispatch methods.
                if evidence.len() >= 4096 {
                    let (blocks, rest) = evidence.as_chunks::<64>();
                    state.update(blocks);
                    let n = rest.len();
                    let start = evidence.len() - n;
                    evidence.copy_within(start.., 0);
                    evidence.truncate(n);
                    flushed = true;
                }
            })?;
            if flushed || !evidence.is_empty() {
                self.delegates.insert(method.id, state.finish(&evidence));
            }
        }
        Ok(())
    }

    pub(super) fn append(&self, t: Ref, id: Id, out: &mut Vec<u8>) {
        match t {
            Ref::Field => out.small(self.uses.get(&id).copied().unwrap_or_default()),
            Ref::Method => {
                out.push(self.inbound.get(&id).copied().unwrap_or_default());
                if let Some(bytes) = self.delegates.get(&id) {
                    out.push(1);
                    out.extend_from_slice(bytes);
                } else {
                    out.push(0);
                }
            }
            _ => {}
        }
    }
}
