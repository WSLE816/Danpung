// SPDX-License-Identifier: GPL-3.0-or-later
//! DiPO service and message contracts, independent of obfuscated method names.
use super::*;

const PLAYER: &str = "Lcom/daudio/app/dipo/e/b;";
const ROUTE: &str = "Lcom/daudio/app/dipo/e/c;";
const CALL: &str = "Lcom/daudio/app/dipo/e/d;";
const GUIDE: &str = "Lcom/daudio/app/dipo/e/u;";
const TURN: &str = "Lcom/daudio/app/dipo/e/v;";
const UTILS: &str = "Lcom/daudio/app/dipo/i/e;";
const LISTENER39: &str = "Lcom/daudio/app/dipo/service/q;";
const LISTENER40: &str = "Lcom/daudio/app/dipo/service/r;";
const CONSUMER: &str = "Lcom/daudio/app/dipo/telechips/CarPlayService$1OnConsumer;";
const ACTIVITY: &str = "Lcom/daudio/app/dipo/ui/a;";
const CLUSTER: &str = "Lcom/hkmc/cluster/NavigationCluster;";
const ITEM: &str = "Lcom/tcc/iap2/Iap2NotiMsg$Iap2ObjItem;";
const MESSAGE: &str = "Lcom/tcc/iap2/Iap2NotiMsg;";
const MANAGER: &str = "Landroid/dipo/DiPOManager;";
const MODE: &str = "Lcom/hkmc/mode/ModeManager;";
const WRAPPER: &str = "Landroid/content/ContextWrapper;";
const STR: &str = "Ljava/lang/String;";
const SPLIT: &str = "Lcom/hkmc/split/manager/SplitScreenManager;";
const BRIDGE: &str = "(Lcom/daudio/app/dipo/service/DipoService;)V";
const INPUT: &str = "(Ljava/lang/Object;)V";
const CREATE_GROUP: &str = "()Lcom/tcc/iap2/Iap2NotiMsg$Iap2ObjGroup;";
const GET: &str = "(Ljava/lang/Object;)Ljava/lang/Object;";

pub(super) fn eligible(owner: &str, b: &Body) -> bool {
    match owner {
        MEDIA => [
            "()V",
            "(I)V",
            "(Z)V",
            BRIDGE,
            "(III)V",
            "(Ljava/lang/String;II)V",
            "(Lcom/daudio/app/dipo/service/DipoService;I)V",
            "(Lcom/daudio/app/dipo/service/DipoService;Z)V",
            "(Lcom/daudio/app/dipo/service/DipoService;II)V",
        ]
        .iter()
        .any(|ty| b.proto(ty)),
        PLAYER => b.proto("()Z"),
        GUIDE => {
            b.proto("()V") || b.proto(INPUT) || b.proto("(Ljava/lang/Integer;Ljava/lang/Object;)V")
        }
        ROUTE => b.proto("()V") || b.proto("(ILjava/lang/Object;)V"),
        TURN => b.proto("()V") || b.proto("(IILjava/lang/Object;)V"),
        CALL => b.proto("(ILcom/tcc/iap2/Iap2NotiMsg;)V"),
        UTILS => b.proto("()Z") || b.proto("(Ljava/lang/String;)V"),
        LISTENER39 | LISTENER40 => {
            b.proto("(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V")
        }
        CONSUMER => b.proto("()V"),
        ACTIVITY => b.proto("(Z)V"),
        _ => false,
    }
}

fn fields(owner: &str, b: &Body) -> Option<Role> {
    if b.proto("()V") {
        // The two resetters have no calls. Require writes to the actual
        // instance, the full set of component fields and no other effects.
        let this = b.param(0)?;
        let mut counts = [0u8; 5];
        let mut seen = HashSet::new();
        for e in &b.refs {
            if !(0x59..=0x5f).contains(&e.op)
                || e.member.owner != b.c.ty
                || b.code.units[e.pc] >> 12 != this
                || !seen.insert(e.id)
            {
                return None;
            }
            let idx = match b.p.text(e.member.sig) {
                "[I" => 0,
                "I" => 1,
                STR => 2,
                "J" => 3,
                "Z" => 4,
                _ => return None,
            };
            counts[idx] = counts[idx].checked_add(1)?;
        }
        return match (owner, counts) {
            (ROUTE, [2, 9, 5, 2, 3]) => Some(ResetRoute),
            (TURN, [2, 8, 3, 0, 0]) => Some(ResetManeuver),
            _ => None,
        };
    }
    if !b.call(MESSAGE, "getItemGroup", CREATE_GROUP)
        || !b.call(ITEM, "getItemIntArray", "()[I")
        || !b.call(ITEM, "getItemStringArray", "()[Ljava/lang/String;")
    {
        return None;
    }
    match owner {
        ROUTE
            if b.call(ITEM, "getItemLongArray", "()[J")
                && b.own("J", true).count() >= 2
                && b.own("Z", true).next().is_some() =>
        {
            Some(RouteFields)
        }
        TURN if b.own("[I", true).count() >= 2
            && b.own(STR, true).count() >= 3
            && b.own("J", true).next().is_none() =>
        {
            Some(ManeuverFields)
        }
        CALL if b.call(ITEM, "getItemByteArray", "()[B")
            && b.field(CALL, "mCallDirection", "I", true)
            && b.field(CALL, "mCallerName", STR, true) =>
        {
            Some(TelephonyFields)
        }
        _ => None,
    }
}

// The two cluster transitions have identical named calls. Recover the
// actual receiver field and argument at each call. A stale constant from
// a register that was overwritten is not evidence for either transition.
#[derive(Clone, Copy)]
enum Input {
    Value(i32),
    Receiver(Id),
}

fn transition(b: &Body) -> Option<Role> {
    use Input::*;
    let this = b.param(0)?;
    let mut regs = [None; 16];
    let mut alive = None;
    let mut mode = None;
    let mut repeated = false;
    let mut bypass = None;
    walk(b.code, |pc, ins| {
        let skip = bypass.take() == Some(pc);
        let w = ins[0];
        let op = w as u8;
        let aa = (w >> 8) as usize;
        match op {
            0x12 => regs[aa & 15] = Some(Value((w as i16 >> 12) as i32)),
            0x13 | 0x14 if aa < 16 => {
                let val = if op == 0x13 {
                    ins[1] as i16 as i32
                } else {
                    (ins[1] | ins[2] << 16) as i32
                };
                regs[aa] = Some(Value(val));
            }
            0x54 => {
                let f = b.p.fields[ins[1]];
                regs[aa & 15] =
                    (w >> 12 == this && f.owner == b.c.ty && b.p.text(f.sig) == CLUSTER)
                        .then_some(Receiver(ins[1]));
            }
            0x0a | 0x0c | 0x1a | 0x1b | 0x22 | 0x62 if aa < 16 => regs[aa] = None,
            0x00 | 0x0e => {}
            0x32..=0x3d => {
                // A jump skipped by the opposite arm cannot clobber an
                // argument on this path. The layout pass verifies both
                // destinations and exclusive ownership of the goto.
                if skipped_goto(&b.code.units[pc..]).is_some() {
                    bypass = Some(pc + 2);
                }
            }
            0x28..=0x2a if skip => {}
            0x6e..=0x72 | 0x74..=0x78 => {
                let m = b.p.methods[ins[1]];
                if b.p.text(m.owner) != CLUSTER {
                    return;
                }
                let call = Access {
                    pc,
                    op,
                    id: ins[1],
                    member: m,
                };
                let input = |i| regs.get(b.argument(call, i)? as usize).copied().flatten();
                let (Some(Receiver(field)), Some(Value(val))) = (input(0), input(1)) else {
                    repeated = true;
                    return;
                };
                match b.p.text(m.name) {
                    "responseNaviAliveStatus" if prototype(b.p, m.sig, "(Z)V") => {
                        repeated |= alive.replace((field, val)).is_some();
                    }
                    "updateOperationStatus" if prototype(b.p, m.sig, "(I)V") => {
                        repeated |= mode.replace((field, val)).is_some();
                    }
                    _ => repeated = true,
                }
            }
            _ => regs.fill(None),
        }
    })
    .ok()?;
    let (a, on) = alive?;
    let (z, status) = mode?;
    match (repeated || a != z, on, status) {
        (false, 1, 1) => Some(ClusterStart),
        (false, 0, 2) => Some(ClusterStop),
        _ => None,
    }
}

fn guidance(b: &Body) -> Option<Role> {
    if b.proto("()V") {
        if b.calls("Ljava/util/concurrent/Semaphore;", "acquire", "()V") >= 2
            && b.calls("Ljava/util/concurrent/Semaphore;", "release", "()V") >= 2
            && b.call("Ljava/util/HashMap;", "clear", "()V")
            && b.call("Ljava/util/LinkedHashMap;", "keySet", "()Ljava/util/Set;")
        {
            return Some(ClearGuidance);
        }
        return transition(b);
    }
    if b.proto(INPUT)
        && b.call(MESSAGE, "getItemGroup", CREATE_GROUP)
        && b.call("Ljava/util/LinkedHashMap;", "get", GET)
    {
        let route = b.call(ROUTE, "", "(ILjava/lang/Object;)V")
            && b.call(GUIDE, "", "(Ljava/lang/Integer;Ljava/lang/Object;)V");
        let turn = b.call(TURN, "", "(Lcom/daudio/app/dipo/e/v;IILjava/lang/Object;)V")
            && b.call("[I", "clone", "()Ljava/lang/Object;");
        return match (route, turn) {
            (true, false) => Some(RoutePacket),
            (false, true) => Some(ManeuverPacket),
            _ => None,
        };
    }
    (b.proto("(Ljava/lang/Integer;Ljava/lang/Object;)V")
        && b.call(CLUSTER, "updateTBTInfo", "(IIFFIIIII)V")
        && b.call(
            CLUSTER,
            "updateTPFlexibleDestinationName",
            "(Lcom/hkmc/cluster/NavigationCluster$DestinationName;)V",
        )
        && b.call("Ljava/lang/Float;", "parseFloat", "(Ljava/lang/String;)F"))
    .then_some(PublishGuidance)
}

// The named CarPlay connection callback forwards its String parameter to
// the device name setter. Several unrelated setters also write twice.
pub(crate) fn connection_input(p: &Pool, classes: &[Class]) -> Result<Id> {
    let c = classes
        .iter()
        .find(|c| p.text(c.ty) == "Lcom/daudio/app/dipo/e/g;")
        .ok_or("missing CarPlay connection callback")?;
    let m = c
        .methods
        .iter()
        .find(|m| {
            p.text(p.methods[m.id].name) == "connected"
                && signature(p, m, "(ILjava/lang/String;)V")
                && m.flags & STATIC == 0
        })
        .ok_or("connection callback prototype")?;
    let code = m.code.as_deref().ok_or("connection callback body")?;
    let mut b = Body {
        p,
        c,
        m,
        code,
        refs: Vec::new(),
        strings: Vec::new(),
    };
    b.scan(&Default::default())?;
    let param = b.param(2).ok_or("connection callback name parameter")?;
    let mut uses = b.refs.iter().filter(|x| {
        !x.field()
            && p.text(x.member.owner) == UTILS
            && prototype(p, x.member.sig, "(Ljava/lang/String;)V")
            && b.argument(**x, 1) == Some(param)
    });
    let slot = uses
        .next()
        .ok_or("connection callback does not forward name")?;
    if uses.next().is_some() {
        return Err("ambiguous connection callback name".into());
    }
    Ok(slot.id)
}
// Several utilities read the same property. This check branches on the
// returned integer falling below 999, with a false default.
// Match the local shape only. The layout projection must still revalidate
// all incoming edges and the anchor before any such candidate can be used.
fn skipped_goto(words: &[u32]) -> Option<(usize, i32)> {
    let [op, delta, jump, ..] = words else {
        return None;
    };
    if !matches!(*op as u8, 0x32..=0x3d) {
        return None;
    }
    let (size, dest) = match *jump as u8 {
        0x28 => (1, (*jump >> 8) as i8 as i32),
        0x29 if *jump == 0x29 => (2, *words.get(3)? as i16 as i32),
        0x2a if *jump == 0x2a => (3, (words.get(3)? | words.get(4)? << 16) as i32),
        _ => return None,
    };
    (*delta == 2 + size && dest != 0).then_some((size as usize, dest))
}

// The short, 16-bit and 32-bit forms carry the same signed value.
fn scalar(words: &[u32]) -> Option<(u32, i32, usize)> {
    let w = *words.first()?;
    match w as u8 {
        0x12 => Some(((w >> 8) & 15, (w as i16 >> 12) as i32, 1)),
        0x13 => Some((w >> 8, *words.get(1)? as i16 as i32, 2)),
        0x14 => Some((w >> 8, (words.get(1)? | words.get(2)? << 16) as i32, 3)),
        _ => None,
    }
}
fn step_threshold(b: &Body) -> bool {
    b.refs.iter().any(|r| {
        if r.field()
            || b.p.text(r.member.owner) != "Landroid/os/SystemProperties;"
            || b.p.text(r.member.name) != "getInt"
            || !prototype(b.p, r.member.sig, "(Ljava/lang/String;I)I")
        {
            return false;
        }
        let Some((&recv, tail)) = b.code.units.get(r.pc + 3..).and_then(|u| u.split_first()) else {
            return false;
        };
        let Some((reg, 999, n)) = scalar(tail) else {
            return false;
        };
        if recv as u8 != 0x0a || recv >> 8 >= 16 || reg >= 16 || reg == recv >> 8 {
            return false;
        }
        let words = &tail[n..];
        let [cmp, delta, ..] = words else {
            return false;
        };
        let less = 0x34 | (recv & 0xff00) | (reg << 12);
        let (skip, target) = if *cmp == less {
            (0, *delta as i16 as i32)
        } else if *cmp == less ^ 1 {
            let Some((extra, jump)) = skipped_goto(words) else {
                return false;
            };
            let Some(to) = jump.checked_add(2) else {
                return false;
            };
            (extra, to)
        } else {
            return false;
        };
        let Some((dst, 1, len)) = scalar(&words[2 + skip..]) else {
            return false;
        };
        let ret = 2 + skip + len;
        target == ret as i32
            && words.get(ret) == Some(&(0x0f | (dst << 8)))
            && b.argument(*r, 1) == Some(dst)
    })
}
fn device_name(b: &Body) -> bool {
    if !b.proto("(Ljava/lang/String;)V") || b.static_() {
        return false;
    }
    let mut it = b.own(STR, true);
    let (Some(a), Some(z), None) = (it.next(), it.next(), it.next()) else {
        return false;
    };
    let Some(this) = b.param(0) else { return false };
    let u = &b.code.units;
    a.id == z.id
        && a.op == 0x5b
        && z.op == 0x5b
        && u[a.pc] >> 12 == this
        && u[z.pc] >> 12 == this
        && Some((u[a.pc] >> 8) & 15) == b.param(1)
}

pub(super) fn identify(owner: &str, b: &Body, app: &Catalog) -> Option<Role> {
    match owner {
        MEDIA => service::identify(b, app),
        ROUTE | TURN | CALL => fields(owner, b),
        GUIDE => guidance(b),
        PLAYER => {
            let chip = "Lcom/daudio/app/dipo/telechips/CarPlayService;";
            let config = "Lcom/daudio/app/dipo/telechips/CarPlayPhoneConfig;";
            let create = b.refs.iter().any(|r| {
                !r.field()
                    && b.p.text(r.member.owner) == chip
                    && b.p.text(r.member.name) == "createCarPlay"
                    && b.p.text(b.p.protos[r.member.sig].ret)
                        == "Lcom/daudio/app/dipo/telechips/CarPlayReturn;"
            });
            (create
                && b.field(config, "HookDrop", config, false)
                && b.field(
                    "Lcom/daudio/app/dipo/telechips/CarPlayTouchFidelity;",
                    "High",
                    "Lcom/daudio/app/dipo/telechips/CarPlayTouchFidelity;",
                    false,
                ))
            .then_some(CreateProjection)
        }
        UTILS
            if b.proto("()Z")
                && b.literal("ro.product.opt.stepofspec")
                && step_threshold(b)
                && b.call(
                    "Landroid/os/SystemProperties;",
                    "getInt",
                    "(Ljava/lang/String;I)I",
                ) =>
        {
            Some(StepOfSpec)
        }
        UTILS if device_name(b) && app.name_from_connection == Some(b.m.id) => Some(ConnectedName),
        LISTENER39 | LISTENER40
            if b.own(MEDIA, false).count() >= 2
                && b.call(STR, "toUpperCase", "()Ljava/lang/String;")
                && b.call(STR, "equalsIgnoreCase", "(Ljava/lang/String;)Z")
                && b.call(MEDIA, "", "(IJ)V") =>
        {
            Some(SessionDetails)
        }
        CONSUMER
            if b.call(CONSUMER, "getValue", "()I")
                && b.call(CONSUMER, "isPress", "()Z")
                && b.call(
                    "Lcom/daudio/app/dipo/telechips/CarPlayService;",
                    "",
                    "(Lcom/daudio/app/dipo/telechips/CarPlayService;IZ)I",
                )
                && b.call(CONSUMER, "checkResult", "(I)V") =>
        {
            Some(ConsumerCommand)
        }
        ACTIVITY
            if b.call("Landroid/app/Activity;", "isResumed", "()Z")
                && b.call("Landroid/app/Activity;", "moveTaskToBack", "(Z)Z")
                && b.call(
                    "Landroid/os/Handler;",
                    "sendMessageDelayed",
                    "(Landroid/os/Message;J)Z",
                ) =>
        {
            Some(ActivityMode)
        }
        _ => None,
    }
}
mod service;
