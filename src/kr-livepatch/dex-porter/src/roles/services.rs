// SPDX-License-Identifier: GPL-3.0-or-later
//! Recognize a service by the typed endpoints it consumes. Short OEM
//! wrapper names are deliberately absent from these rules.
use super::{Role::*, *};

const CLUSTER: &str = "Lcom/hkmc/cluster/NavigationCluster;";
const ADAPTER: &str = "Lcom/broadcom/bt/hfdevice/hfbtcm/HfDeviceBTCMManager;";
const WIFI: &str = "Lcom/google/android/projection/sink/wireless/WifiData;";
const IAP_SERVICE: &str = "Lcom/tcc/iap2/IIap2Service;";
const TURN: Endpoint = Call(CLUSTER, "updateTBTInfo", "(IIFFIIIII)V");
const TRAP: Endpoint = Call(
    CLUSTER,
    "updateTBTTrapInfoNew",
    "(Lcom/hkmc/cluster/NavigationCluster$NaviTbtTrapInfo;)V",
);
const ADDRESS: Endpoint = Call(
    "Landroid/bluetooth/BluetoothDevice;",
    "getAddress",
    "()Ljava/lang/String;",
);

#[derive(Clone, Copy)]
enum Endpoint {
    Call(&'static str, &'static str, &'static str),
    Read(&'static str, &'static str, &'static str),
}
use Endpoint::*;

impl Endpoint {
    fn found(self, p: &Pool, ins: &[u32]) -> bool {
        let op = ins[0] as u8;
        match self {
            Call(owner, name, proto) if reference(op) == Some(Ref::Method) => {
                let call = p.methods[ins[1]];
                p.text(call.owner) == owner
                    && p.text(call.name) == name
                    && prototype(p, call.sig, proto)
            }
            Read(owner, name, ty) if matches!(op,0x52..=0x58|0x60..=0x66) => {
                let f = p.fields[ins[1]];
                p.text(f.owner) == owner && p.text(f.name) == name && p.text(f.sig) == ty
            }
            _ => false,
        }
    }
}

struct Contract(Role, &'static str, &'static [Endpoint]);

// The hook's class and prototype remain mandatory. These witnesses
// distinguish operations within a class, including width versus height
// and a navigation instruction versus a camera warning.
const BT_ROLES: &[Contract] = &[
    Contract(
        DeviceCount,
        "()Z",
        &[Call(BT, "btcmGetCountConnectedDevices", "()I")],
    ),
    Contract(
        ConnectedDevice,
        "()I",
        &[
            Call(
                BT,
                "btcmGetConnectedDevice1",
                "()Landroid/bluetooth/BluetoothDevice;",
            ),
            Call(
                BT,
                "btcmGetConnectedDevice2",
                "()Landroid/bluetooth/BluetoothDevice;",
            ),
            ADDRESS,
        ],
    ),
    Contract(
        SppListener,
        "()V",
        &[
            Call("Landroid/bluetooth/BluetoothAdapter;", "getState", "()I"),
            Call("Ljava/lang/Thread;", "start", "()V"),
        ],
    ),
    Contract(
        SocketRemoval,
        "(Landroid/bluetooth/BluetoothDevice;Landroid/bluetooth/BluetoothSocket;)Z",
        &[
            ADDRESS,
            Call("Landroid/bluetooth/BluetoothSocket;", "close", "()V"),
            Call(
                "Ljava/util/HashMap;",
                "remove",
                "(Ljava/lang/Object;)Ljava/lang/Object;",
            ),
        ],
    ),
];
const SETTINGS_ROLES: &[Contract] = &[
    Contract(
        SettingsMenu,
        "(I)V",
        &[
            Call(ADAPTER, "IbtcmIsReady", "()Z"),
            Call(
                "Landroid/content/Context;",
                "startActivity",
                "(Landroid/content/Intent;)V",
            ),
        ],
    ),
    Contract(
        DeviceDeletion,
        "(Ljava/lang/String;)Z",
        &[Call(
            "Landroid/phoneprojection/PPManager;",
            "onWLDeviceDeleteDB",
            "(Ljava/lang/String;Ljava/lang/String;I)Z",
        )],
    ),
];
const AA_ROLES: &[Contract] = &[
    Contract(
        SppWrite,
        "(Ljava/lang/String;[B)V",
        &[Call(
            ADAPTER,
            "IbtcmSppOutPutStreamWrite",
            "(Ljava/lang/String;[B)Z",
        )],
    ),
    Contract(
        TouchSurface,
        "()V",
        &[
            Call(
                "Landroid/view/SurfaceView;",
                "getHolder",
                "()Landroid/view/SurfaceHolder;",
            ),
            Call(
                "Landroid/view/SurfaceHolder;",
                "addCallback",
                "(Landroid/view/SurfaceHolder$Callback;)V",
            ),
            Call(
                "Landroid/view/View;",
                "setOnTouchListener",
                "(Landroid/view/View$OnTouchListener;)V",
            ),
        ],
    ),
    Contract(
        WifiInfo,
        "()V",
        &[
            Call(WIFI, "setWifiBssid", "(Ljava/lang/String;)V"),
            Call(WIFI, "setHostIP", "(Ljava/lang/String;)V"),
        ],
    ),
];
const NAV_ROLES: &[Contract] = &[
    Contract(ArrayTurn, "([I)V", &[TURN]),
    Contract(ArrayTrap, "([I)V", &[TRAP]),
    Contract(PacketTurn, "([B)V", &[TURN]),
    Contract(PacketTrap, "([B)V", &[TRAP]),
    Contract(
        WarningDistance,
        "(I[I[D[Ljava/lang/String;)V",
        &[Call(CLUSTER, "updateNaviWarnDist2", "(IIIIIIIIII)V")],
    ),
];
const CP_ROLES: &[Contract] = &[
    Contract(
        RouteStart,
        "()V",
        &[Call(
            IAP_SERVICE,
            "Iap2SvcStartRouteGuidanceUpdate",
            "([Ljava/lang/String;ZZ)Z",
        )],
    ),
    Contract(
        RouteStop,
        "()V",
        &[Call(
            IAP_SERVICE,
            "Iap2SvcStopRouteGuidanceUpdate",
            "([Ljava/lang/String;)Z",
        )],
    ),
    Contract(
        DisplayWidth,
        "()I",
        &[
            Call(
                "Landroid/view/Display;",
                "getMetrics",
                "(Landroid/util/DisplayMetrics;)V",
            ),
            Read("Landroid/util/DisplayMetrics;", "widthPixels", "I"),
        ],
    ),
];
const IAP_ROLES: &[Contract] = &[Contract(
    SubmitParcel,
    "(I)Z",
    &[Call(IAP, "Iap2Main", "(Landroid/os/Parcel;I)J")],
)];

fn contracts(marker: &str) -> &'static [Contract] {
    match marker {
        BT => BT_ROLES,
        SETTINGS => SETTINGS_ROLES,
        GPM => AA_ROLES,
        NAV => NAV_ROLES,
        MEDIA => CP_ROLES,
        IAP => IAP_ROLES,
        _ => &[],
    }
}

pub(super) fn require(marker: &str, app: &Catalog) -> Result<()> {
    let checks = contracts(marker);
    if checks.is_empty() {
        return Err("unknown stock service".into());
    }
    for check in checks {
        app.require(&[check.0])?;
    }
    match marker {
        MEDIA => app.require(&[Position, Duration, Playback]),
        IAP => app.require(&[Rejected]),
        _ => Ok(()),
    }
}

pub(super) fn inspect(marker: &str, p: &Pool, c: &Class, app: &mut Catalog) -> Result<()> {
    let checks = contracts(marker);
    for m in &c.methods {
        let Some(code) = &m.code else { continue };
        if p.text(p.methods[m.id].name).starts_with('<') {
            continue;
        }
        for &Contract(role, proto, required) in checks {
            if !signature(p, m, proto) {
                continue;
            }
            let mut missing = (1u32 << required.len()) - 1;
            walk(code, |_, ins| {
                for (k, signal) in required.iter().enumerate() {
                    if missing & (1 << k) != 0 && signal.found(p, ins) {
                        missing &= !(1 << k);
                    }
                }
            })?;
            if missing == 0 {
                app.label(m.id, role)?;
            }
        }
    }
    Ok(())
}
