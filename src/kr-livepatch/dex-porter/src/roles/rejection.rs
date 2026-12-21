// SPDX-License-Identifier: GPL-3.0-or-later
//! V039 and V040 both dispatch native event 0xc8 to a parcel reader. Do
//! not confuse its wrapper with the four same-shaped device notifications.
use super::*;

const REJECTED: i32 = 0xc8;
const MESSAGE: &str = "Lcom/tcc/iap2/Iap2NotiMsg;";
const EVENT: &str = "(IIILjava/lang/Object;)V";
const PARSER: &str = "(Ljava/lang/Object;)V";
const SET: &str = "(Lcom/tcc/iap2/Iap2NotiMsg;)V";
const GET: &str = "()Lcom/tcc/iap2/Iap2NotiMsg;";

fn pair(words: &[u32], pc: usize) -> Option<i32> {
    let lo = u16::try_from(*words.get(pc)?).ok()?;
    let hi = u16::try_from(*words.get(pc + 1)?).ok()?;
    Some((u32::from(lo) | (u32::from(hi) << 16)) as i32)
}

/// The native event number is the first argument. Only accept a real
/// instruction offset from that switch, never an offset into a payload.
fn branch(code: &Code) -> Result<usize> {
    let words = &code.units;
    let start = *words.first().ok_or("empty iAP2 dispatcher")?;
    if code.ins != 4
        || code.regs.checked_sub(4).map(u32::from) != Some(start >> 8)
        || !matches!(start as u8, 0x2b | 0x2c)
    {
        return Err("iAP2 event register".into());
    }
    let table = pair(words, 1)
        .and_then(|v| usize::try_from(v).ok())
        .ok_or("iAP2 event table")?;
    let mut payload = false;
    walk(code, |pc, _| payload |= pc == table)?;
    let sparse = start as u8 == 0x2c;
    if !payload || table % 2 != 0 || words[table] != if sparse { 0x200 } else { 0x100 } {
        return Err("iAP2 switch payload".into());
    }
    // walk/width already bounds the table size and all of its entries.
    let n = words[table + 1] as usize;
    let mut offset = None;
    let mut prior = None;
    for index in 0..n {
        let key = if sparse {
            pair(words, table + 2 + 2 * index)
        } else {
            pair(words, table + 2).and_then(|k| k.checked_add(index as i32))
        }
        .ok_or("invalid iAP2 event key")?;
        if prior.is_some_and(|v| v >= key) {
            return Err("unordered iAP2 events".into());
        }
        prior = Some(key);
        if key == REJECTED {
            let targets = if sparse { table + 2 + 2 * n } else { table + 4 };
            offset = pair(words, targets + 2 * index).and_then(|v| usize::try_from(v).ok());
        }
    }
    offset.ok_or_else(|| "missing iAP2 rejection event".into())
}

fn parser(p: &Pool, c: &Class, dispatch: &Method) -> Result<Id> {
    let code = dispatch.code.as_deref().ok_or("missing iAP2 dispatcher")?;
    let at = branch(code)?;
    let mut handler = None;
    walk(code, |pc, ins| {
        if pc == at && ins[0] == 0x1071 && ins[2] == u32::from(code.regs) - 1 {
            let call = p.methods[ins[1]];
            if call.owner == c.ty && p.prototype(call.sig) == PARSER {
                handler = Some(ins[1]);
            }
        }
    })?;
    handler.ok_or_else(|| "iAP2 event does not forward the original parcel".into())
}

fn constructor(p: &Pool, id: Id, proto: &str) -> bool {
    let m = p.methods[id];
    p.text(m.owner) == MESSAGE && p.text(m.name) == "<init>" && p.prototype(m.sig) == proto
}

// new msg; cast parcel; new Message(parcel); store(msg)
fn store(p: &Pool, c: &Class, m: &Method) -> Option<Id> {
    let code = m.code.as_ref()?;
    if !code.tries.is_empty() {
        return None;
    }
    let rest = crate::layout::entry(p, c, code, &crate::layout::Loggers::default())?;
    let compact = crate::layout::fold_calls(rest, code.regs).ok()?;
    let [new, ty, cast, parcel, init, ctor, args, call, set, reg, ret] = *compact else {
        return None;
    };
    if m.flags & STATIC == 0
        || code.ins != 1
        || new & 255 != 0x22
        || cast & 255 != 0x1f
        || init != 0x2070
        || call != 0x1071
        || ret != 0x0e
    {
        return None;
    }
    let obj = new >> 8;
    let src = cast >> 8;
    if obj >= src
        || src + 1 != u32::from(code.regs)
        || src > 15
        || args != (obj | (src << 4))
        || reg != obj
        || p.text(ty) != MESSAGE
        || p.text(parcel) != "Landroid/os/Parcel;"
        || !constructor(p, ctor, "(Landroid/os/Parcel;)V")
    {
        return None;
    }
    let target = p.methods[set];
    (target.owner == c.ty && p.prototype(target.sig) == SET).then_some(set)
}

// The service copies the message under a per-notification lock. Check the
// constructor input and that the new object, not the parameter, is stored.
fn storage(p: &Pool, c: &Class, m: &Method) -> Result<(Id, Id)> {
    let code = m.code.as_ref().ok_or("missing iAP2 setter")?;
    let [get, lock, enter, new, ty, init, ctor, args, put, field, ..] = *code.units.as_slice()
    else {
        return Err("short iAP2 setter".into());
    };
    let obj = new >> 8;
    if m.flags & STATIC == 0
        || code.ins != 1
        || code.regs == 0
        || code.regs > 16
        || get & 255 != 0x62
        || enter & 255 != 0x1d
        || get >> 8 != enter >> 8
        || get >> 8 >= u32::from(code.regs) - 1
        || new & 255 != 0x22
        || init != 0x2070
        || obj >= u32::from(code.regs) - 1
        || obj == get >> 8
        || args != (obj | ((u32::from(code.regs) - 1) << 4))
        || put & 255 != 0x69
        || put >> 8 != obj
        || p.text(ty) != MESSAGE
        || !constructor(p, ctor, SET)
    {
        return Err("iAP2 rejection copy flow".into());
    }
    let data = p.fields[field];
    let guard = p.fields[lock];
    if data.owner != c.ty
        || guard.owner != c.ty
        || p.text(data.sig) != MESSAGE
        || p.text(guard.sig) != "Ljava/lang/Object;"
        || ![field, lock].iter().all(|id| {
            c.fields
                .iter()
                .any(|f| f.id == *id && f.flags & STATIC != 0)
        })
    {
        return Err("iAP2 rejection storage".into());
    }
    // Cross-check the event independently against the original field or
    // its stock diagnostic. A selector redirected to a UUID is not a match.
    let mut named = p.text(data.name) == "mRejectedParameterMsg";
    let mut writes = 0;
    walk(code, |_, ins| match ins[0] as u8 {
        0x1a | 0x1b => {
            named |= p
                .text(ins[1])
                .split_ascii_whitespace()
                .any(|s| s == "mRejectedParameterMsg")
        }
        0x69 => writes += 1,
        _ => {}
    })?;
    if !named || writes != 1 {
        return Err("iAP2 rejection identity".into());
    }
    Ok((lock, field))
}

// Both generations return a copy under the setter's lock. V039 uses
// move-object before returning; V040 constructs directly in the result.
fn reads(p: &Pool, m: &Method, lock: Id, field: Id) -> bool {
    if m.flags & STATIC != 0 || !signature(p, m, GET) {
        return false;
    }
    let Some(code) = m.code.as_ref() else {
        return false;
    };
    let [null, acquire, guard, enter, first, slot, branch, jump, allocate, ty, load, source, init, ctor, args, rest @ ..] =
        code.units.as_slice()
    else {
        return false;
    };
    let result = null >> 8;
    let monitor = acquire >> 8;
    let object = allocate >> 8;
    let input = load >> 8;
    if code.ins != 1
        || [result, monitor, first >> 8, object, input]
            .iter()
            .any(|&r| r >= u32::from(code.regs))
        || monitor == first >> 8
        || null & 0xf0ff != 0x12
        || acquire & 255 != 0x62
        || *guard != lock
        || *enter != (0x1d | (monitor << 8))
        || first & 255 != 0x62
        || *slot != field
        || *branch != (0x38 | (first & 0xff00))
        || allocate & 255 != 0x22
        || p.text(*ty) != MESSAGE
        || load & 255 != 0x62
        || *source != field
        || *init != 0x2070
        || *args != (object | (input << 4))
        || !constructor(p, *ctor, SET)
        || object == input
        || [object, input, result].contains(&monitor)
    {
        return false;
    }
    let moved = usize::from(object != result);
    if moved != 0 && rest.first() != Some(&(0x07 | (result << 8) | (object << 12))) {
        return false;
    }
    // The null branch must land on the same monitor-exit as the copy.
    *jump == 9 + moved as u32
        && rest.get(moved) == Some(&(0x1e | (monitor << 8)))
        && rest.get(moved + 1) == Some(&(0x11 | (result << 8)))
}

pub(super) fn discover(p: &Pool, c: &Class, app: &mut Catalog) -> Result<()> {
    let dispatch = c
        .methods
        .iter()
        .find(|m| {
            m.flags & STATIC != 0
                && p.text(p.methods[m.id].name) == "postEventFromNative"
                && signature(p, m, EVENT)
        })
        .ok_or("missing iAP2 event dispatch")?;
    let id = parser(p, c, dispatch)?;
    let set = method_by_id(c, id)
        .and_then(|m| store(p, c, m))
        .ok_or("missing iAP2 rejection path")?;
    let (lock, data) = storage(p, c, method_by_id(c, set).ok_or("iAP2 setter")?)?;
    let mut n = 0;
    for m in &c.methods {
        if reads(p, m, lock, data) {
            n += 1;
        }
    }
    if n != 1 {
        return Err("missing or ambiguous iAP2 rejection reader".into());
    }
    app.label(id, Role::Rejected)
}
