// SPDX-License-Identifier: GPL-3.0-or-later
//! The position, duration and playback callbacks have identical wrappers.
//! Follow the forwarded value to the service which actually consumes it.
use super::*;

const WRAPPER: &str = "(Lcom/daudio/app/dipo/service/DipoService;I)V";
const MODE: &str = "Lcom/hkmc/mode/ModeManager;";

/// static bridge(service, value) -> service.private(value, source, display)
fn delegate(p: &Pool, c: &Class, method: &Method, loggers: &crate::layout::Loggers) -> Option<Id> {
    if method.flags & STATIC == 0 || !signature(p, method, WRAPPER) {
        return None;
    }
    let code = method.code.as_ref()?;
    if !code.tries.is_empty() {
        return None;
    }
    let src = crate::layout::entry(p, c, code, loggers)?;
    let (a, rest) = crate::layout::narrow_literal(src, code.regs)?;
    let (b, tail) = crate::layout::narrow_literal(rest, code.regs)?;
    let compact = crate::layout::fold_calls(tail, code.regs).ok()?;
    let [invoke, id, regs, ret] = *compact else {
        return None;
    };
    // The two independent loads may be emitted in either order.
    let (a, b) = if (a >> 12, b >> 12) == (7, 2) {
        (b, a)
    } else {
        (a, b)
    };
    if code.ins != 2
        || code.regs != 4
        // All three service callbacks forward the same source/display
        // selectors. Playback is a witness only and has no graft anchor.
        || a >> 12 != 2
        || b >> 12 != 7
        || invoke != 0x4070
        || ret != 0x0e
        || regs & 255 != 0x32
    {
        return None;
    }
    let (x, y) = ((a >> 8) & 15, (b >> 8) & 15);
    if x == y || x >= 2 || y >= 2 || regs >> 8 != (x | (y << 4)) {
        return None;
    }
    let to = p.methods[id];
    (to.owner == c.ty && p.prototype(to.sig) == "(III)V").then_some(id)
}

fn purpose(p: &Pool, service: &Class, method: &Method) -> Result<Option<Role>> {
    if method.flags & STATIC != 0 {
        return Ok(None);
    }
    let code = method.code.as_ref().ok_or("missing media delegate body")?;
    let mut mode = false;
    let mut power = false;
    let mut add = false;
    let mut title = false;
    let mut audio = false;
    let mut active = None;
    let mut sent = None;
    let mut int_slots = Vec::new();
    let mut bool_slots = Vec::new();
    let mut conflict = false;
    let this = code
        .regs
        .checked_sub(code.ins)
        .ok_or("invalid media parameter window")?;
    walk(code, |_, ins| {
        let op = ins[0] as u8;
        let previous = active.take();
        if op == 0x54 && ins[0] >> 12 == u32::from(this) {
            let f = p.fields[ins[1]];
            if f.owner == service.ty {
                active = Some(((ins[0] >> 8) & 15, ins[1]));
                audio |= p.text(f.sig) == "Landroid/media/AudioManager;";
            }
        } else if matches!(op, 0x12..=0x15) {
            // A constant argument may be loaded between iget and invoke.
            // Only carry the receiver if the constant did not overwrite it.
            let dst = if op == 0x12 {
                (ins[0] >> 8) & 15
            } else {
                ins[0] >> 8
            };
            active = previous.filter(|(reg, _)| *reg != dst);
        }
        if reference(op) != Some(Ref::Method) {
            return;
        }
        let call = p.methods[ins[1]];
        match (p.text(call.owner), p.text(call.name)) {
            (MODE, "getCurrentMode") if prototype(p, call.sig, "()I") => mode = true,
            (MEDIA, "isPowerOff") if prototype(p, call.sig, "()Z") => power = true,
            (_, "safeAdd") if prototype(p, call.sig, "(II)I") => add = true,
            ("Lcom/hkmc/splitaidl/ConnectivitySplitStatus;", "getSongTitle")
                if prototype(p, call.sig, "()Ljava/lang/String;") =>
            {
                title = true
            }
            _ => {}
        }
        // Match the actual receiver field, not merely another object of its type.
        let Some((reg, field)) = previous else { return };
        if ins[0] != 0x206e || ins[2] & 15 != reg || call.owner != p.fields[field].sig {
            return;
        }
        if p.text(call.name) == "send" && prototype(p, call.sig, "(I)V") {
            conflict |= sent.replace(field).is_some_and(|prior| prior != field);
        } else if prototype(p, call.sig, "(I)I") {
            int_slots.push(field);
        } else if prototype(p, call.sig, "(Z)I") {
            bool_slots.push(field);
        }
    })?;
    let Some(sink) = sent else { return Ok(None) };
    if conflict || !mode || !int_slots.contains(&sink) {
        return Ok(None);
    }
    let duration = bool_slots.contains(&sink);
    Ok(match (power, add, duration, title, audio) {
        (true, true, false, false, false) => Some(Role::Position),
        (false, false, true, false, false) => Some(Role::Duration),
        (true, false, false, true, true) => Some(Role::Playback),
        _ => None,
    })
}

pub(super) fn discover(p: &Pool, c: &Class, app: &mut Catalog) -> Result<()> {
    for wrapper in &c.methods {
        let Some(id) = delegate(p, c, wrapper, &app.loggers) else {
            continue;
        };
        let Some(callee) = method_by_id(c, id) else {
            continue;
        };
        if let Some(role) = purpose(p, c, callee)? {
            app.label(wrapper.id, role)?;
        }
    }
    Ok(())
}

// DiPO has several indistinguishable boolean setters. The service observer
// reads it() directly, so bind only the field returned by that exact API.
// An unedited Micom listener must call the same writer at both transitions.
fn vui_writer(p: &Pool, state: &Class) -> Result<Id> {
    let reader = state
        .methods
        .iter()
        .find(|m| {
            p.text(p.methods[m.id].name) == "it" && signature(p, m, "()Z") && m.flags & STATIC == 0
        })
        .and_then(|m| m.code.as_deref())
        .ok_or("missing VUI reader")?;
    let [load, field, ret] = *reader.units.as_slice() else {
        return Err("unexpected VUI reader".into());
    };
    if load as u8 != 0x55
        || ret as u8 != 0x0f
        || (load >> 12) + 1 != u32::from(reader.regs)
        || (load >> 8) & 15 != ret >> 8
        || p.fields[field].owner != state.ty
        || p.text(p.fields[field].sig) != "Z"
    {
        return Err("VUI reader does not return its own boolean".into());
    }
    let mut result = None;
    for m in &state.methods {
        if m.flags & STATIC != 0 || !signature(p, m, "(Z)V") {
            continue;
        }
        let Some(code) = m.code.as_deref() else {
            continue;
        };
        let mut stored = false;
        walk(code, |_, ins| {
            if ins[0] as u8 == 0x5c
                && ins[1] == field
                && (ins[0] >> 12) + 2 == u32::from(code.regs)
                && ((ins[0] >> 8) & 15) + 1 == u32::from(code.regs)
            {
                stored = true;
            }
        })?;
        if stored && result.replace(m.id).is_some() {
            return Err("ambiguous VUI writer".into());
        }
    }
    result.ok_or_else(|| "missing VUI writer".into())
}

pub(super) fn vui(p: &Pool, classes: &[Class], app: &mut Catalog) -> Result<()> {
    let state = classes
        .iter()
        .find(|c| p.text(c.ty) == "Lcom/daudio/app/dipo/i/e;")
        .ok_or("missing DiPO VUI state")?;
    let writer = vui_writer(p, state)?;
    let mut listener = None;
    let mut kakao = false;
    for c in classes {
        let service = p.text(c.ty) == MEDIA;
        if !service
            && (c.parent == NONE
                || p.text(c.parent) != "Lcom/hkmc/media/MicomAudioStateChangeListener;")
        {
            continue;
        }
        let mut seen = 0;
        for m in &c.methods {
            let event = match p.text(p.methods[m.id].name) {
                _ if service && signature(p, m, "(I)V") => 4,
                "onVuiStart" if !service && signature(p, m, "()V") => 1,
                "onVuiEnd" if !service && signature(p, m, "()V") => 2,
                _ => continue,
            };
            let Some(code) = m.code.as_deref() else {
                continue;
            };
            walk(code, |_, ins| {
                if matches!(ins[0] as u8, 0x6e | 0x74) && ins[1] == writer {
                    seen |= event;
                }
            })?;
        }
        if service {
            kakao = seen == 4;
        } else if seen == 3 && listener.replace(c.ty).is_some() {
            return Err("ambiguous VUI listener".into());
        }
    }
    if listener.is_none() || !kakao {
        return Err("incomplete VUI state transitions".into());
    }
    app.label(writer, Role::VoiceState)
}
