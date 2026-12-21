// SPDX-License-Identifier: GPL-3.0-or-later
//! Separate private service operations from their static callback bridges.
use super::*;

fn broadcast(b: &Body) -> bool {
    b.call(
        "Landroid/content/Intent;",
        "<init>",
        "(Ljava/lang/String;)V",
    ) && b.call(WRAPPER, "sendBroadcast", "(Landroid/content/Intent;)V")
}
fn navigation(b: &Body, app: &Catalog) -> bool {
    b.invokes(app, RouteStart)
        && b.invokes(app, RouteStop)
        && broadcast(b)
        && b.call(SPLIT, "setSSViewShow", "(ZILjava/lang/String;)Z")
}
fn usb_reset(b: &Body) -> bool {
    b.literal("com.hkmc.micom.system")
        && b.call(
            "Landroid/os/ServiceManager;",
            "getService",
            "(Ljava/lang/String;)Landroid/os/IBinder;",
        )
        && b.call(
            "Lcom/hkmc/micom/ISystemService$Stub;",
            "asInterface",
            "(Landroid/os/IBinder;)Lcom/hkmc/micom/ISystemService;",
        )
        && b.call("Lcom/hkmc/micom/ISystemService;", "requestVBusOffOn", "()V")
}
fn initial(b: &Body) -> bool {
    let ty = "Lcom/daudio/app/dipo/telechips/CarPlayTransferType;";
    b.field(ty, "Borrow", ty, false)
        && b.call(MODE, "isRearViewOn", "()Z")
        && b.call(UTILS, "isSupportWirelessCarPlay", "()Z")
        && b.call(
            "Lcom/daudio/app/dipo/telechips/CarPlaySpeechMode;",
            "getValue",
            "()I",
        )
}
fn bridge(b: &Body, app: &Catalog) -> Option<Role> {
    if b.proto(BRIDGE) {
        if navigation(b, app) {
            return Some(NavigationModeBridge);
        }
        if usb_reset(b) {
            return Some(UsbBridge);
        }
        if b.call(
            "Landroid/phoneprojection/PPManager;",
            "setPhoneProjectionAVState",
            "(IZZZ)V",
        ) && b.call(SPLIT, "setSSViewShow", "(ZILjava/lang/String;)Z")
            && b.call("Lcom/hkmc/power/MicomPowerManager;", "setScreenOn", "(Z)V")
        {
            return Some(ScreenModeBridge);
        }
    }
    if b.proto("(Lcom/daudio/app/dipo/service/DipoService;I)V") {
        let ty = "Lcom/daudio/app/dipo/telechips/CarPlayConsumer;";
        return (["Pause", "Play", "ScanNextTrack", "ScanPreviousTrack"]
            .iter()
            .all(|f| b.field(ty, f, ty, false))
            && b.call("Ljava/lang/Thread;", "sleep", "(J)V"))
        .then_some(MediaCommand);
    }
    if b.proto("(Lcom/daudio/app/dipo/service/DipoService;Z)V") {
        let put = b.own("Z", true).next()?;
        let send = b.refs.iter().find(|x| {
            !x.field()
                && b.p.text(x.member.owner) == PLAYER
                && b.p.text(x.member.name) == "setNightMode"
                && prototype(b.p, x.member.sig, "(Z)V")
        })?;
        let param = b.param(1)?;
        return (put.op == 0x5c
            && b.code.units[put.pc] >> 12 == b.param(0)?
            && (b.code.units[put.pc] >> 8) & 15 == param
            && b.argument(*send, 1) == Some(param)
            && send.pc < put.pc
            && b.own("Z", false)
                .any(|get| get.id == put.id && get.pc < send.pc))
        .then_some(ApplyNight);
    }
    (b.proto("(Lcom/daudio/app/dipo/service/DipoService;II)V")
        && b.call(MODE, "isRearViewOn", "()Z")
        && b.call("Lcom/hkmc/pgs/PgsManager;", "isFrontViewOn", "()Z")
        && b.call(
            "Lcom/hkmc/userprofile/UserProfileManager;",
            "getUserProfileStatus",
            "()I",
        ))
    .then_some(PhoneKey)
}

// The same incoming integer must be written to this service and delivered
// to DiPOManager. Check both the later read and the call's actual receiver.
fn connect(b: &Body) -> Option<Role> {
    let this = b.param(0)?;
    let value = b.param(1)?;
    let mut writes = b.own("I", true);
    let put = writes.next()?;
    if writes.next().is_some()
        || put.op != 0x59
        || b.code.units[put.pc] >> 12 != this
        || (b.code.units[put.pc] >> 8) & 15 != value
    {
        return None;
    }
    let mut sends = b.refs.iter().filter(|x| {
        !x.field()
            && b.p.text(x.member.owner) == MANAGER
            && b.p.text(x.member.name) == "setDiPOConnectStatus"
            && prototype(b.p, x.member.sig, "(I)V")
    });
    let (Some(send), None) = (sends.next(), sends.next()) else {
        return None;
    };
    let reg = b.argument(*send, 0)?;
    let reads = b.own("I", false).any(|get| {
        get.id == put.id
            && get.pc > put.pc
            && get.pc < send.pc
            && get.op == 0x52
            && b.code.units[get.pc] >> 12 == this
    });
    let receiver = b.own(MANAGER, false).any(|get| {
        get.op == 0x54
            && get.pc + 2 == send.pc
            && b.code.units[get.pc] >> 12 == this
            && (b.code.units[get.pc] >> 8) & 15 == reg
    });
    (reads && receiver && b.argument(*send, 1) == Some(value)).then_some(ConnectStatus)
}

pub(super) fn identify(b: &Body, app: &Catalog) -> Option<Role> {
    if b.static_() {
        return bridge(b, app);
    }
    if b.proto("(I)V") {
        let ty = "Lcom/daudio/app/dipo/telechips/CarPlayTransportType;";
        if b.field(ty, "Wired", ty, false)
            && b.field(ty, "Unknown", ty, false)
            && b.call(MANAGER, "getStatus", "(I)Ljava/lang/Object;")
            && b.call(
                "Lcom/hkmc/setup/VideoSetupManager;",
                "addListener",
                "(Lcom/hkmc/setup/VideoSetupListener;)V",
            )
        {
            return Some(ActivateProjection);
        }
        return connect(b);
    }
    if b.proto("(Ljava/lang/String;II)V")
        && b.field(MEDIA, "mTitleName", STR, true)
        && b.call(MODE, "getCurrentMode", "()I")
        && b.call(
            "Lcom/daudio/app/dipo/b/c;",
            "setArtist",
            "(Ljava/lang/String;)V",
        )
    {
        return Some(MediaTitle);
    }
    if b.proto("(III)V")
        && b.call(MODE, "getCurrentMode", "()I")
        && b.call(MEDIA, "isPowerOff", "()Z")
        && b.call(
            "Lcom/hkmc/splitaidl/ConnectivitySplitStatus;",
            "getSongTitle",
            "()Ljava/lang/String;",
        )
        && b.call("Lcom/daudio/app/dipo/g/a;", "send", "(I)V")
    {
        return Some(MediaStatus);
    }
    if b.proto("(Z)V") && initial(b) {
        return Some(InitialStateWithScreen);
    }
    if !b.proto("()V") {
        return None;
    }
    if navigation(b, app) {
        return Some(NavigationMode);
    }
    if usb_reset(b) {
        let guarded = b
            .own("Z", false)
            .any(|a| b.own("Z", false).any(|x| x.id == a.id && x.pc > a.pc));
        return Some(if guarded { UsbIfConnected } else { UsbReset });
    }
    if b.literal("com.daudio.app.dipo.close")
        && broadcast(b)
        && b.own("Z", true).any(|set| {
            b.own("Z", false)
                .any(|get| get.id == set.id && get.pc < set.pc)
        })
    {
        return Some(CloseProjection);
    }
    if b.call(MANAGER, "getStatus", "(I)Ljava/lang/Object;")
        && b.call("Ljava/util/Timer;", "cancel", "()V")
        && b.call(MODE, "setMediaAvailable", "(IZ)V")
        && b.call(MANAGER, "setDipodisableBluetooth", "(Z)V")
    {
        return Some(FinalizeProjection);
    }
    initial(b).then_some(InitialState)
}
