// SPDX-License-Identifier: GPL-3.0-or-later
//! The compiler and the ARM porter use this same pass on **unmodified** classes.
//! Never infer a member's function from its DEX index, model, or short name.
use crate::{model::*, phone};
use std::collections::{HashMap, HashSet};

mod behavior;
mod effects;
mod media;
mod rejection;
mod services;
#[cfg(test)]
mod tests;

const MEDIA: &str = "Lcom/daudio/app/dipo/service/DipoService;";
const IAP: &str = "Lcom/tcc/iap2server/Iap2Service;";
const NAV: &str = "Lcom/mnsoft/navi/NativeCall;";
const GPM: &str = "Lcom/google/android/projection/protocol/WirelessExplorer;";
const BT: &str = "Lcom/broadcom/bt/service/btcmservice/HfDeviceBTCMService;";
const SETTINGS: &str = "Lcom/android/settings2/bluetooth/BluetoothSettings;";

/// Tags 1..11 are reserved for PhoneProjection. Give an entry a tag only
/// after proving both the endpoint and its use. A secondary candidate must
/// not silently displace a primary role even if it has the old spelling.
#[repr(u8)]
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
enum Role {
    Position = 16,
    Duration = 17,
    Playback = 18,
    Rejected = 19,
    SppWrite = 20,
    TouchSurface = 21,
    DeviceCount = 22,
    SocketRemoval = 23,
    SppListener = 24,
    ConnectedDevice = 25,
    DeviceDeletion = 26,
    SettingsMenu = 27,
    ArrayTurn = 28,
    ArrayTrap = 29,
    PacketTurn = 30,
    PacketTrap = 31,
    WarningDistance = 32,
    RouteStart = 33,
    RouteStop = 34,
    DisplayWidth = 35,
    SubmitParcel = 36,
    WifiInfo = 37,
    // Actions with separately proven effects and a layout check.
    CreateProjection = 38,
    RouteFields = 39,
    ResetRoute = 40,
    TelephonyFields = 41,
    PublishGuidance = 42,
    ClearGuidance = 43,
    RoutePacket = 44,
    ManeuverPacket = 45,
    ClusterStart = 46,
    ClusterStop = 47,
    ManeuverFields = 48,
    ResetManeuver = 49,
    StepOfSpec = 50,
    ConnectedName = 51,
    PhoneKey = 52,
    ApplyNight = 53,
    MediaTitle = 54,
    UsbBridge = 55,
    MediaStatus = 56,
    NavigationMode = 57,
    ScreenModeBridge = 58,
    NavigationModeBridge = 59,
    UsbIfConnected = 60,
    UsbReset = 61,
    InitialState = 62,
    MediaCommand = 63,
    InitialStateWithScreen = 64,
    ActivateProjection = 65,
    ConnectStatus = 66,
    CloseProjection = 67,
    FinalizeProjection = 68,
    SessionDetails = 69,
    ConsumerCommand = 70,
    ActivityMode = 71,
    ClusterDispatch = 72,
    TrafficDispatch = 73,
    SendWifi = 74,
    ReadFeatures = 75,
    EncodeFeatures = 76,
    NotifyParcel = 77,
    RouteComponent = 78,
    VoiceState = 79,
}

pub(crate) enum Roles {
    Phone(Box<PhonePlan>),
    App(Box<Catalog>),
}

pub(crate) struct PhonePlan {
    pub table: phone::Roles,
    loggers: crate::layout::Loggers,
    views: crate::layout::Views,
}

#[derive(Default)]
pub(crate) struct Catalog {
    labels: HashMap<Id, Role>,
    name_from_connection: Option<Id>,
    loggers: crate::layout::Loggers,
    effects: effects::Graph,
    views: crate::layout::Views,
}

impl Catalog {
    fn label(&mut self, id: Id, role: Role) -> Result<()> {
        if self.labels.contains_key(&id) || self.labels.values().any(|r| *r == role) {
            return Err(format!("ambiguous stock role {role:?}"));
        }
        self.labels.insert(id, role);
        Ok(())
    }

    fn require(&self, required: &[Role]) -> Result<()> {
        for role in required {
            if !self.labels.values().any(|r| r == role) {
                return Err(format!("missing stock role {role:?}"));
            }
        }
        Ok(())
    }
}

impl Roles {
    pub(crate) fn loggers(&self) -> &crate::layout::Loggers {
        match self {
            Self::App(app) => &app.loggers,
            Self::Phone(phone) => &phone.loggers,
        }
    }
    // Layouts belong to edited methods. An unedited reader or a field may
    // still prove a role without any permission to rewrite its declaration.
    pub(crate) fn layout_role(&self, id: Id) -> Option<u8> {
        match self {
            Self::Phone(phone) => phone.table.layout_role(id),
            Self::App(app) => app
                .labels
                .get(&id)
                .filter(|&&role| role != Role::Playback)
                .map(|&role| role as u8),
        }
    }

    pub(crate) fn adjustment(&self, id: Id) -> Option<&crate::layout::Adjusted> {
        match self {
            Self::App(app) => app.views.get(&id),
            Self::Phone(phone) => phone.views.get(&id),
        }
    }

    pub(crate) fn tag(&self, kind: Ref, id: Id) -> Option<u8> {
        match self {
            Self::Phone(phone) => phone.table.tag(kind, id),
            Self::App(app) if kind == Ref::Method => app.labels.get(&id).map(|r| *r as u8),
            _ => None,
        }
    }

    pub(crate) fn context(&self, kind: Ref, id: Id, out: &mut Vec<u8>) {
        if let Self::App(app) = self {
            app.effects.append(kind, id, out);
        }
    }
}

pub(crate) fn discover(
    p: &Pool,
    classes: &[Class],
    local: &HashSet<Id>,
    edited: impl Fn(&str) -> bool,
) -> Result<Option<Roles>> {
    let mut markers = [phone::SERVICE, MEDIA, IAP, NAV, GPM, BT, SETTINGS]
        .into_iter()
        .filter(|owner| edited(owner));
    let Some(marker) = markers.next() else {
        // Small synthetic plans are also used by the format tests.
        return Ok(None);
    };
    if markers.next().is_some() {
        return Err("multiple stock applications in one recipe".into());
    }
    if marker == phone::SERVICE {
        let table = phone::discover(p, classes)?;
        return Ok(Some(Roles::Phone(Box::new(PhonePlan {
            table,
            loggers: Default::default(),
            views: Default::default(),
        }))));
    }
    let mut app = Catalog::default();
    let selected = classes.iter().filter(|c| edited(p.text(c.ty)));
    if marker == MEDIA {
        app.loggers = crate::layout::Loggers::find(p, classes);
    }
    for c in selected.clone() {
        if p.text(c.ty) == MEDIA {
            media::discover(p, c, &mut app)?;
        } else if p.text(c.ty) == IAP {
            rejection::discover(p, c, &mut app)?;
        }
        services::inspect(marker, p, c, &mut app)?;
    }
    services::require(marker, &app)?;
    if marker == MEDIA {
        app.name_from_connection = Some(behavior::connection_input(p, classes)?);
        media::vui(p, classes, &mut app)?;
    }
    for c in selected.clone() {
        behavior::inspect(marker, p, c, &mut app)?;
    }
    behavior::require(marker, &app)?;
    // Discover roles before collecting caller context so forward references
    // have the same tag regardless of DEX class or method order.
    for c in selected {
        app.effects.inspect(p, c, local, &app.labels, &app.views)?;
    }
    Ok(Some(Roles::App(Box::new(app))))
}

// Role discovery precedes all adaptation. Every supplied hint must match a
// unique, proven edit and every such edit must have a hint, including the
// PhoneProjection service methods that prove the field bindings.
pub(crate) fn align(
    roles: &mut Option<Roles>,
    p: &Pool,
    classes: &[Class],
    local: &HashSet<Id>,
    edited: impl Fn(&str) -> bool,
    layouts: &crate::layout::Layouts,
) -> Result<()> {
    let Some(roles) = roles else {
        return if layouts.len() == 0 {
            Ok(())
        } else {
            Err("layouts without application roles".into())
        };
    };
    let owners = classes.iter().filter(|c| edited(p.text(c.ty)));
    let mut checked = HashSet::new();
    let mut views = crate::layout::Views::new();
    for c in owners.clone() {
        for m in &c.methods {
            let Some(tag) = roles.layout_role(m.id) else {
                continue;
            };
            if !checked.insert(tag) {
                return Err("duplicate role layout use".into());
            }
            if let Some(view) = layouts
                .align(p, c, m, tag, roles.loggers())
                .map_err(|e| format!("stock role {tag}: {e}"))?
            {
                views.insert(m.id, view);
            }
        }
    }
    if checked.len() != layouts.len() {
        return Err("layout role coverage".into());
    }
    if !views.is_empty() {
        match roles {
            Roles::Phone(phone) => phone.views = views,
            Roles::App(app) => {
                app.views = views;
                app.effects = effects::Graph::default();
                for c in owners {
                    app.effects.inspect(p, c, local, &app.labels, &app.views)?;
                }
            }
        }
    }
    Ok(())
}

/// Visit instruction starts only. The pool is populated by the checked DEX
/// reader. Do not interpret a register, payload or literal as an instruction.
fn walk(code: &Code, mut visit: impl FnMut(usize, &[u32])) -> Result<()> {
    let units = &code.units;
    let mut pc = 0;
    while pc < units.len() {
        let n = width(units, pc)?;
        visit(pc, &units[pc..pc + n]);
        pc += n;
    }
    Ok(())
}

fn signature(p: &Pool, method: &Method, proto: &str) -> bool {
    prototype(p, p.methods[method.id].sig, proto)
}

// Avoid allocating a descriptor string for every candidate method.
fn prototype(p: &Pool, id: Id, descriptor: &str) -> bool {
    let proto = &p.protos[id];
    let Some(mut tail) = descriptor.strip_prefix('(') else {
        return false;
    };
    for &arg in &proto.args {
        let Some(rest) = tail.strip_prefix(p.text(arg)) else {
            return false;
        };
        tail = rest;
    }
    tail.strip_prefix(')') == Some(p.text(proto.ret))
}

fn method_by_id(c: &Class, id: Id) -> Option<&Method> {
    c.methods.iter().find(|m| m.id == id && m.code.is_some())
}
