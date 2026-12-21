// SPDX-License-Identifier: GPL-3.0-or-later
//! Determine which stock actions are present *before* looking at an edit.
//! A role has a class, calling convention, and independent effects. Neither
//! the name of the proposed method nor a similarity score is a witness.
use super::{Role::*, *};

mod dipo;
pub(super) use dipo::connection_input;
mod messages;

#[derive(Clone, Copy)]
struct Access {
    pc: usize,
    op: u8,
    id: Id,
    member: Member,
}

impl Access {
    fn field(&self) -> bool {
        reference(self.op) == Some(Ref::Field)
    }

    fn write(&self) -> bool {
        matches!(self.op, 0x59..=0x5f | 0x67..=0x6d | 0xe4 | 0xe6 | 0xe9 | 0xeb | 0xfc | 0xfe)
    }
}

struct Body<'a> {
    p: &'a Pool,
    c: &'a Class,
    m: &'a Method,
    code: &'a Code,
    refs: Vec<Access>,
    strings: Vec<Id>,
}

impl Body<'_> {
    fn scan(&mut self, loggers: &crate::layout::Loggers) -> Result<()> {
        let mut diagnostic_end = 0;
        walk(self.code, |pc, ins| {
            if pc < diagnostic_end {
                return;
            }
            if let Some((n, _)) =
                crate::layout::diagnostic(self.p, self.c, &self.code.units[pc..], loggers)
            {
                diagnostic_end = pc + n;
                return;
            }
            let op = ins[0] as u8;
            let member = match reference(op) {
                Some(Ref::String) => {
                    self.strings.push(ins[1]);
                    return;
                }
                Some(Ref::Field) => self.p.fields[ins[1]],
                Some(Ref::Method) => self.p.methods[ins[1]],
                _ => return,
            };
            self.refs.push(Access {
                pc,
                op,
                id: ins[1],
                member,
            });
        })
    }
    fn proto(&self, s: &str) -> bool {
        signature(self.p, self.m, s)
    }
    fn static_(&self) -> bool {
        self.m.flags & STATIC != 0
    }
    fn literal(&self, key: &str) -> bool {
        self.strings.iter().any(|&id| self.p.text(id) == key)
    }
    // Name is optional for an obfuscated internal call, but only if both
    // the declaring type and the full prototype have been established.
    fn calls(&self, owner: &str, name: &str, sig: &str) -> usize {
        self.refs
            .iter()
            .filter(|r| {
                !r.field()
                    && self.p.text(r.member.owner) == owner
                    && (name.is_empty() || self.p.text(r.member.name) == name)
                    && prototype(self.p, r.member.sig, sig)
            })
            .count()
    }
    fn call(&self, owner: &str, name: &str, sig: &str) -> bool {
        self.calls(owner, name, sig) > 0
    }
    fn invokes(&self, app: &Catalog, role: Role) -> bool {
        self.refs
            .iter()
            .any(|r| !r.field() && app.labels.get(&r.id) == Some(&role))
    }
    fn field(&self, owner: &str, name: &str, ty: &str, write: bool) -> bool {
        self.refs.iter().any(|r| {
            r.field()
                && r.write() == write
                && self.p.text(r.member.owner) == owner
                && self.p.text(r.member.name) == name
                && self.p.text(r.member.sig) == ty
        })
    }
    fn own(&self, ty: &str, write: bool) -> impl Iterator<Item = Access> + '_ {
        let ty = self.p.lookup(ty);
        self.refs.iter().copied().filter(move |r| {
            r.field()
                && r.write() == write
                && r.member.owner == self.c.ty
                && Some(r.member.sig) == ty
        })
    }
    fn argument(&self, call: Access, index: u32) -> Option<u32> {
        let u = &self.code.units[call.pc..];
        let w = u[0];
        match call.op {
            0x6e..=0x72 if index < w >> 12 && w >> 12 <= 5 => {
                Some(((u[2] | ((w & 0xf00) << 8)) >> (index * 4)) & 15)
            }
            0x74..=0x78 if index < w >> 8 => u[2].checked_add(index),
            _ => None,
        }
        .filter(|&r| r < u32::from(self.code.regs))
    }
    fn param(&self, index: u16) -> Option<u32> {
        if index >= self.code.ins {
            return None;
        }
        self.code
            .regs
            .checked_sub(self.code.ins)
            .map(|start| u32::from(start + index))
    }
}

pub(super) fn inspect(marker: &str, p: &Pool, c: &Class, app: &mut Catalog) -> Result<()> {
    let owner = p.text(c.ty);
    if !matches!(marker, MEDIA | IAP | NAV) {
        return Ok(());
    }
    // Only the edited owners are visited. An external API with a similar
    // signature cannot satisfy a local callback contract.
    for m in &c.methods {
        let Some(code) = m.code.as_deref() else {
            continue;
        };
        if p.text(p.methods[m.id].name).starts_with('<') {
            continue;
        }
        let mut body = Body {
            p,
            c,
            m,
            code,
            refs: Vec::new(),
            strings: Vec::new(),
        };
        let eligible = match marker {
            MEDIA => dipo::eligible(owner, &body),
            IAP | NAV => messages::eligible(owner, &body),
            _ => false,
        };
        if !eligible {
            continue;
        }
        body.scan(&app.loggers)?;
        let role = match marker {
            MEDIA => dipo::identify(owner, &body, app),
            IAP => messages::iap(owner, &body),
            NAV => messages::navi(&body, app),
            _ => None,
        };
        if let Some(role) = role {
            app.label(m.id, role)?;
        }
    }
    Ok(())
}

pub(super) fn require(marker: &str, app: &Catalog) -> Result<()> {
    match marker {
        MEDIA => app.require(&[
            CreateProjection,
            RouteFields,
            ResetRoute,
            TelephonyFields,
            PublishGuidance,
            ClearGuidance,
            RoutePacket,
            ManeuverPacket,
            ClusterStart,
            ClusterStop,
            ManeuverFields,
            ResetManeuver,
            StepOfSpec,
            ConnectedName,
            PhoneKey,
            ApplyNight,
            MediaTitle,
            UsbBridge,
            MediaStatus,
            NavigationMode,
            ScreenModeBridge,
            NavigationModeBridge,
            UsbIfConnected,
            UsbReset,
            InitialState,
            MediaCommand,
            InitialStateWithScreen,
            ActivateProjection,
            ConnectStatus,
            CloseProjection,
            FinalizeProjection,
            SessionDetails,
            ConsumerCommand,
            ActivityMode,
        ]),
        NAV => app.require(&[ClusterDispatch, TrafficDispatch]),
        IAP => app.require(&[
            SendWifi,
            ReadFeatures,
            EncodeFeatures,
            NotifyParcel,
            RouteComponent,
        ]),
        _ => Ok(()),
    }
}
