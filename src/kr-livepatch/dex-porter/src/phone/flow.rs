// SPDX-License-Identifier: GPL-3.0-or-later
//! Read the unedited DEX. A field's declared type is only a constraint.
//! Identify its producer, its consumer and the registers joining them.
use super::*;

const LIST: &str = "Ljava/util/List;";
const DEVICE: &str = "Landroid/phoneprojection/WLDeviceInfo;";
const MESSAGE: &str = "Landroid/os/Message;";
const CONTEXT: &str = "Landroid/content/Context;";
const STRING: &str = "Ljava/lang/String;";
const PRIVATE: u32 = 2;
const FINAL: u32 = 16;

struct Body<'a> {
    p: &'a Pool,
    owner: &'a Class,
    code: &'a Code,
    words: std::borrow::Cow<'a, [u32]>,
    method: Id,
    this: u32,
    pc: Vec<usize>,
}

impl<'a> Body<'a> {
    fn new(p: &'a Pool, owner: &'a Class, m: &'a Method) -> Result<Self> {
        let code = m.code.as_deref().ok_or("missing PhoneProjection body")?;
        let this = code
            .regs
            .checked_sub(code.ins)
            .ok_or("invalid incoming registers")?;
        let words = crate::layout::fold_calls(&code.units, code.regs)?;
        let mut pc = Vec::new();
        let mut pos = 0;
        while pos < code.units.len() {
            pc.push(pos);
            pos += width(&code.units, pos)?;
        }
        Ok(Self {
            p,
            owner,
            code,
            words,
            method: m.id,
            this: u32::from(this),
            pc,
        })
    }
    fn name(&self) -> &str {
        self.p.text(self.p.methods[self.method].name)
    }
    // Only start a match at an instruction boundary. Payload words, literal
    // operands and DEX pool offsets can look exactly like field instructions.
    fn windows<const N: usize>(&self) -> impl Iterator<Item = &[u32; N]> {
        self.pc
            .iter()
            .filter_map(|i| self.words.get(*i..*i + N)?.try_into().ok())
    }
    fn call(&self, id: Id, owner: &str, name: &str, params: &[&str], ret: &str) -> bool {
        let Some(m) = self.p.methods.items.get(id as usize) else {
            return false;
        };
        self.p.text(m.owner) == owner
            && (name.is_empty() || self.p.text(m.name) == name)
            && signature(self.p, m.sig, params, ret)
    }
    fn object(&self, op: u32, id: Id, kind: u32, ty: &str) -> bool {
        let Some(f) = self.p.fields.items.get(id as usize) else {
            return false;
        };
        op & 255 == kind
            && op >> 12 == self.this
            && f.owner == self.p.methods[self.method].owner
            && self.p.text(f.sig) == ty
    }
    fn accesses(&self, op: u32, ty: &str) -> impl Iterator<Item = Id> + '_ {
        let ty = self.p.lookup(ty);
        self.windows::<2>().filter_map(move |&[ins, id]| {
            if ins & 255 != op || ins >> 12 != self.this {
                return None;
            }
            let f = self.p.fields.items.get(id as usize)?;
            (f.owner == self.p.methods[self.method].owner && Some(f.sig) == ty).then_some(id)
        })
    }
    fn invokes(&self, op: u32, owner: &str, name: &str, args: &[&str], ret: &str) -> bool {
        self.windows::<3>()
            .any(|&[ins, m, _]| ins & 255 == op && self.call(m, owner, name, args, ret))
    }
    fn consumes(
        &self,
        id: Id,
        ty: &str,
        owner: &str,
        name: &str,
        args: &[&str],
        ret: &str,
    ) -> bool {
        self.pc.iter().any(|&pc| {
            let Some([get, f, ..]) = self.words.get(pc..) else {
                return false;
            };
            if *f != id || !self.object(*get, *f, 0x54, ty) {
                return false;
            }
            self.receiver_call(pc, (get >> 8) & 15)
                .is_some_and(|m| self.call(m, owner, name, args, ret))
        })
    }

    fn receiver_call(&self, read: usize, src: u32) -> Option<Id> {
        let mut pc = read + 2;
        let mut scratch = None;
        let words = self.words.as_ref();
        if let Some((n, slots)) =
            crate::layout::diagnostic(self.p, self.owner, words.get(pc..)?, &Default::default())
        {
            if slots.contains(&src) || slots.iter().any(|&i| i >= self.this) {
                return None;
            }
            scratch = Some(slots);
            pc += n;
            if words.get(pc) == Some(&0) {
                pc += 1;
            }
        }
        let mut receiver = src;
        if let Some((tmp, size)) = crate::layout::copied_receiver(words.get(pc..)?, src, self.this)
        {
            receiver = tmp;
            pc += size;
        }
        let mut actual = crate::layout::arguments(words.get(pc..)?)?;
        if actual.next() != Some(receiver)
            || actual.any(|a| {
                (src != receiver && a == receiver) || scratch.is_some_and(|s| s.contains(&a))
            })
        {
            return None;
        }
        if pc != read + 2 && !crate::layout::straight_line(self.code, read, pc) {
            return None;
        }
        Some(words[pc + 1])
    }
}

pub(super) fn signature(p: &Pool, sig: Id, params: &[&str], ret: &str) -> bool {
    let t = &p.protos[sig];
    p.text(t.ret) == ret
        && t.args.len() == params.len()
        && t.args.iter().zip(params).all(|(&a, &b)| p.text(a) == b)
}

fn select<T>(
    p: &Pool,
    c: &Class,
    args: &[&str],
    ret: &str,
    role: &str,
    decide: impl Fn(&Body<'_>) -> Option<T>,
) -> Result<T> {
    let mut result = None;
    for m in &c.methods {
        if m.flags & STATIC != 0
            || m.code.is_none()
            || !signature(p, p.methods[m.id].sig, args, ret)
        {
            continue;
        }
        let body = Body::new(p, c, m)?;
        if let Some(value) = decide(&body) {
            if result.replace(value).is_some() {
                return Err(format!("PhoneProjection: ambiguous {role} flow"));
            }
        }
    }
    result.ok_or_else(|| format!("PhoneProjection: missing {role} flow"))
}

fn only(mut ids: impl Iterator<Item = Id>) -> Option<Id> {
    let id = ids.next()?;
    ids.all(|other| other == id).then_some(id)
}

fn private(p: &Pool, c: &Class, id: Id, ty: &str, flags: u32) -> Result<()> {
    let name = p.text(p.fields[id].name);
    if field(p, c, name, ty) == Some(id)
        && c.fields.iter().any(|m| m.id == id && m.flags == flags)
        && valid_symbol(name)
    {
        Ok(())
    } else {
        Err(format!("PhoneProjection: invalid {ty} declaration"))
    }
}

// These stock methods are used by ordinary method references. Preserve
// their calling convention even when a new name is otherwise unambiguous.
pub(super) fn check_consumer(p: &Pool, owner: &Class, id: Id) -> Result<()> {
    let reference = p.methods[id];
    if reference.owner != owner.ty
        || !valid_symbol(p.text(reference.name))
        || !unique(owner.methods.iter().filter(|m| m.id == id))
            .is_some_and(|m| m.flags == PUBLIC | FINAL && m.virtual_ && m.code.is_some())
    {
        return Err("PhoneProjection: invalid service consumer".into());
    }
    Ok(())
}

fn manager(p: &Pool, bt: &Class) -> Result<(Id, Id)> {
    let id = select(p, bt, &[CONTEXT], "V", "BTCM initialization", |b| {
        if b.name() != "init" {
            return None;
        }
        unique(b.windows::<6>().filter_map(|&[invoke,m,_,result,put,id]| {
            (invoke==0x2071 && b.call(m,MANAGER,"setServiceInstance",
                &[CONTEXT,"Lcom/broadcom/bt/hfdevice/hfbtcm/HfDeviceBTCMManager$BTCMServiceListener;"], MANAGER)
                && result&255==0x0c && (result>>8)==(put>>8)&15
                && b.object(put,id,0x5b,MANAGER)).then_some(id)
        }))
    })?;
    private(p, bt, id, MANAGER, PRIVATE)?;
    select(p, bt, &[STRING], "Z", "BTCM SPP check", |b| {
        (only(b.accesses(0x54, MANAGER)) == Some(id)
            && b.consumes(
                id,
                MANAGER,
                MANAGER,
                "IbtcmIsSppConnectedDevice",
                &[STRING],
                "Z",
            ))
        .then_some((id, b.method))
    })
}

fn handler_owner(p: &Pool, h: &Class) -> Result<(Id, Id)> {
    let id = select(p, h, &[CONTEXT], "V", "handler owner", |b| {
        if b.name() != "<init>" {
            return None;
        }
        unique(
            b.windows::<6>()
                .filter_map(|&[get, ctx, cast, ty, put, id]| {
                    (b.object(get, ctx, 0x54, CONTEXT)
                        && cast & 255 == 0x1f
                        && p.text(ty) == SERVICE
                        && cast >> 8 == (get >> 8) & 15
                        && cast >> 8 == (put >> 8) & 15
                        && b.object(put, id, 0x5b, SERVICE))
                    .then_some(id)
                }),
        )
    })?;
    private(p, h, id, SERVICE, PRIVATE | FINAL)?;
    select(p, h, &[MESSAGE], "V", "handler dispatch", |b| {
        (b.name() == "handleMessage" && only(b.accesses(0x54, SERVICE)) == Some(id))
            .then_some((id, b.method))
    })
}

fn queue(p: &Pool, svc: &Class) -> Result<(Id, Id, Id)> {
    let (id, create) = select(p, svc, &[], "V", "handler initialization", |b| {
        if b.name() != "onCreate" {
            return None;
        }
        unique(
            b.windows::<7>()
                .filter_map(|&[new, ty, call, m, regs, put, id]| {
                    (new & 255 == 0x22
                        && p.text(ty) == HANDLER
                        && call == 0x2070
                        && b.call(m, HANDLER, "<init>", &[CONTEXT], "V")
                        && new >> 8 == regs & 15
                        && regs >> 4 == b.this
                        && (put >> 8) & 15 == new >> 8
                        && b.object(put, id, 0x5b, HANDLER))
                    .then_some((id, b.method))
                }),
        )
    })?;
    private(p, svc, id, HANDLER, PRIVATE)?;
    select(p, svc, &[MESSAGE, "J"], "V", "message queue", |b| {
        (only(b.accesses(0x54, HANDLER)) == Some(id)
            && b.consumes(id, HANDLER, HANDLER, "sendMessage", &[MESSAGE], "Z")
            && b.consumes(
                id,
                HANDLER,
                HANDLER,
                "sendMessageDelayed",
                &[MESSAGE, "J"],
                "Z",
            ))
        .then_some((id, create, b.method))
    })
}

// A jump to a matching operand in the middle of another instruction is not
// evidence. Decode a single Dalvik goto, including its wider encodings.
fn jump(b: &Body<'_>, pc: usize) -> Option<usize> {
    let (&op, rest) = b.words.get(pc..)?.split_first()?;
    let off = match (op as u8, rest) {
        (0x28, _) => (op >> 8) as i8 as i32,
        (0x29, [off, ..]) if op == 0x29 => *off as i16 as i32,
        (0x2a, [lo, hi, ..]) if op == 0x2a => (*lo | (*hi << 16)) as i32,
        _ => return None,
    };
    let dest = pc.checked_add_signed(off as isize)?;
    b.pc.binary_search(&dest).ok()?;
    Some(dest)
}

// A hit must return the *copy*. The negative-index path must skip get(),
// assign the same null as the no-key path and rejoin at monitor-exit.
fn record_exits(b: &Body<'_>, start: usize, miss: u32, value: u32, copied: u32) -> Option<()> {
    let ret = start + 24;
    let exit = jump(b, ret).unwrap_or(ret);
    if b.words.get(exit) != Some(&(copied << 8 | 0x11)) {
        return None;
    }
    let absent = (start + 7).checked_add_signed(miss as i16 as isize)?;
    let miss_index = b.pc.binary_search(&absent).ok()?;
    let resume = *b.pc.get(miss_index + 1)?;
    if jump(b, resume)? != start + 17 {
        return None;
    }
    let empty = b.pc.binary_search(&exit).ok()?.checked_sub(1)?;
    let from = *b.pc.get(empty)?;
    let null = (0..b.this.min(16)).find(|&r| {
        let moves = |pc, dst| {
            crate::layout::copied_receiver(&b.words[pc..], r, b.this).is_some_and(|(d, _)| d == dst)
        };
        moves(from, copied)
            && moves(absent, value)
            && b.pc[..empty].iter().any(|&i| b.words[i] == (r << 8 | 0x12))
    })?;
    (null != value).then_some(())
}

// Distinguish a read-only record copy from other two-string service methods.
// The lookup key contains the incoming address and serial, in that order.
// indexOf must search that same List and feed the checked index to List.get.
fn record_copy(b: &Body<'_>, list: Id, pc: usize) -> Option<()> {
    const OBJECT: &str = "Ljava/lang/Object;";
    const SERIAL: &str = "Ljava/io/Serializable;";
    let words = b.words.get(pc..)?;
    let (address, a) = crate::layout::copied_receiver(words, b.this + 1, b.this)?;
    let (serial, s) = crate::layout::copied_receiver(words.get(a..)?, b.this + 2, b.this)?;
    let &[ctor, init, base, search, index_of, query, result, negative, miss, read, field, get, at, source, item, cast, ty, unlock, copy, clone, arg, copied, check, ret, ..] =
        words.get(a + s..)?
    else {
        return None;
    };
    let key = (ctor == 0x876
        && base < b.this
        && base + 8 <= b.this
        && (address, serial) == (base + 3, base + 4)
        && b.call(
            init,
            STATUS,
            "<init>",
            &["I", STRING, STRING, STRING, "I", "I", "I"],
            "V",
        ))
    .then_some(base)?;
    let index = result >> 8;
    let value = item >> 8;
    if search != 0x2072
        || query >> 4 != key
        || !b.call(index_of, LIST, "indexOf", &[OBJECT], "I")
        || result & 255 != 0x0a
        || negative != (index << 8) | 0x3a
        || field != list
        || !b.object(read, field, 0x54, LIST)
        || (read >> 8) & 15 == index
        || get != 0x2072
        || source >> 4 != index
        || source & 15 != (read >> 8) & 15
        || !b.call(at, LIST, "get", &["I"], OBJECT)
        || item & 255 != 0x0c
        || cast != (value << 8) | 0x1f
        || b.p.text(ty) != STATUS
        || unlock & 255 != 0x1e
        || copy != 0x1071
        || arg != value
        || !b.call(clone, STATUS, "", &[SERIAL], SERIAL)
        || copied & 255 != 0x0c
        || check != (copied & !255) | 0x1f
        || ret != ty
    {
        return None;
    }
    record_exits(b, pc + a + s, miss, value, copied >> 8)?;
    // Prove the monitor, search receiver and fresh key all belong to this
    // lookup. Prefix logging may move this sequence without changing it.
    let before = b.words.get(..pc)?;
    let &[.., lock_read, lock_id, lock, list_read, id, new, class, z1, z2, z5, z6, z7] = before
    else {
        return None;
    };
    let held = lock >> 8;
    let receiver = query & 15;
    (b.pc.binary_search(&pc.checked_sub(12)?).is_ok()
        && lock_id == list
        && id == list
        && b.object(lock_read, list, 0x54, LIST)
        && b.object(list_read, list, 0x54, LIST)
        && lock == ((lock_read >> 8) & 15) << 8 | 0x1d
        && unlock == lock + 1
        && held < b.this
        && receiver < b.this
        && ![receiver, index, value, (read >> 8) & 15].contains(&held)
        && !(key..key + 8).contains(&held)
        && !(key..key + 8).contains(&receiver)
        && (list_read >> 8) & 15 == receiver
        && new == (key << 8) | 0x22
        && class == ty
        && [z1, z2, z5, z6, z7] == [1, 2, 5, 6, 7].map(|n| ((key + n) << 8) | 0x12))
    .then_some(())
}

fn devices(p: &Pool, svc: &Class) -> Result<(Id, Id)> {
    let (id, method) = select(p, svc, &[STRING, STRING], STATUS, "device lookup", |b| {
        let id = only(b.accesses(0x54, LIST))?;
        unique(b.pc.iter().filter_map(|&pc| record_copy(b, id, pc)))?;
        Some((id, b.method))
    })?;
    private(p, svc, id, LIST, PRIVATE | FINAL)?;
    check_consumer(p, svc, method)?;
    let r = p.methods[method];
    // Class.getDeclaredMethod does not select by return type.
    let matches = svc.methods.iter().filter(|m| {
        let other = p.methods[m.id];
        other.name == r.name && p.protos[other.sig].args == p.protos[r.sig].args
    });
    if unique(matches).is_none() {
        return Err("PhoneProjection: ambiguous device record import".into());
    }
    Ok((id, method))
}

// The selected device is populated from WLDeviceInfo. A method that just
// mentions the same two fields is insufficient: check both argument paths
// through the stock setters and the separate reset operation.
fn writes(p: &Pool, status: &Class, method: Id, name: &str) -> bool {
    let Some(m) = status.methods.iter().find(|m| m.id == method) else {
        return false;
    };
    let Some(field) = field(p, status, name, "I") else {
        return false;
    };
    let Ok(b) = Body::new(p, status, m) else {
        return false;
    };
    let writes = b
        .windows::<2>()
        .filter(|pair| matches!(pair[0]&255,0x59..=0x5f|0x67..=0x6d));
    unique(writes).is_some_and(|&[put, id]| {
        id == field && put & 255 == 0x59 && put >> 12 == b.this && (put >> 8) & 15 == b.this + 1
    })
}

fn requested(p: &Pool, svc: &Class, status: &Class, current: Id) -> Result<(Id, Id)> {
    let (id, select_method) = select(p, svc, &[STRING, STRING], "V", "device selection", |b| {
        if !b.invokes(0x70, SERVICE, "connectPP", &["I", STRING, STRING, "I"], "V") {
            return None;
        }
        let source = |getter, field| {
            unique(b.windows::<9>().filter_map(
                |&[get, id, call, read, src, mov, invoke, write, args]| {
                    (b.object(get, id, 0x54, STATUS)
                        && call == 0x106e
                        && b.call(read, DEVICE, getter, &[], "I")
                        && mov & 255 == 0x0a
                        && invoke == 0x206e
                        && b.call(write, STATUS, "", &["I"], "V")
                        && (get >> 8) & 15 == args & 15
                        && args >> 4 == mov >> 8
                        && args & 15 != args >> 4
                        && (src & 15) != args & 15
                        && writes(p, status, write, field))
                    .then_some(id)
                },
            ))
        };
        let id = source("getWLDType", "mPPType")?;
        (id != current
            && source("getWLTransferType", "mTransferType") == Some(id)
            && b.accesses(0x54, STATUS).any(|a| a == current))
        .then_some((id, b.method))
    })?;
    private(p, svc, id, STATUS, PRIVATE | FINAL)?;
    select(p, svc, &[], "V", "request reset", |b| {
        if b.name().starts_with('<') {
            return None;
        }
        let reset = unique(b.windows::<5>().filter_map(|&[get, f, call, m, args]| {
            (id == f
                && b.object(get, id, 0x54, STATUS)
                && call == 0x106e
                && args & 15 == (get >> 8) & 15
                && b.call(m, STATUS, "", &[], "V"))
            .then_some(m)
        }))?;
        let body = Body::new(p, status, status.methods.iter().find(|m| m.id == reset)?).ok()?;
        (ROLES.iter().all(|r| {
            body.accesses(0x59, "I")
                .any(|i| p.text(p.fields[i].name) == *r)
        }))
        .then_some((id, select_method))
    })
}

fn resume(p: &Pool, svc: &Class, status_reader: Id) -> Result<(Id, Id)> {
    let (method, current) = select(p, svc, &[], "V", "AP ready", |b| {
        if !b.invokes(0x6e, SERVICE, "", &[STRING, "Z", "Z"], "V")
            || !b.invokes(0x70, SERVICE, "", &[DEVICE, "I", "Z"], "V")
            || !b.invokes(0x70, SERVICE, "", &[STRING, "I"], "V")
        {
            return None;
        }
        let id = only(b.accesses(0x54, STATUS))?;
        b.consumes(id, STATUS, STATUS, p.text(status_reader), &[], "I")
            .then_some((b.method, id))
    })?;
    private(p, svc, current, STATUS, PRIVATE | FINAL)?;
    let name = p.methods[method].name;
    if !valid_symbol(p.text(name))
        || !no_args(p, svc, name)
            .is_some_and(|m| m.id == method && m.flags == PUBLIC | FINAL && m.virtual_)
    {
        return Err(
            "PhoneProjection: AP action is not public final or has a competing declaration".into(),
        );
    }
    Ok((method, current))
}

pub(super) fn resolve(
    p: &Pool,
    svc: &Class,
    handler: &Class,
    bt: &Class,
    status: &Class,
    names: [Id; 4],
) -> Result<Roles> {
    let (action, current) = resume(p, svc, names[2])?;
    let (next, select_method) = requested(p, svc, status, current)?;
    let (list, record) = devices(p, svc)?;
    select(p, svc, &[], "V", "service initialization", |b| {
        if b.name() != "<init>" {
            return None;
        }
        let initialized = |id| {
            b.accesses(0x5b, p.text(p.fields[id].sig))
                .filter(|&n| n == id)
                .count()
                == 1
        };
        (initialized(list) && initialized(current) && initialized(next)).then_some(())
    })?;
    let mut methods = [action; 5];
    for (out, name) in methods[1..].iter_mut().zip(names) {
        *out = no_args(p, status, name)
            .ok_or("missing verified reader")?
            .id;
    }
    let (service, dispatch) = handler_owner(p, handler)?;
    let (queue, create, send) = queue(p, svc)?;
    let (manager, spp_check) = manager(p, bt)?;
    check_consumer(p, bt, spp_check)?;
    check_consumer(p, svc, send)?;
    check_consumer(p, svc, select_method)?;
    Ok(Roles {
        methods,
        evidence: [dispatch, create, send, select_method],
        spp_check,
        record,
        fields: [manager, service, list, queue, current, next],
    })
}
