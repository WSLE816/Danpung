// SPDX-License-Identifier: GPL-3.0-or-later
//! Stock navigation dispatchers and the iAP2 capability / parcel pipeline.
use super::*;

const MESSAGE: &str = "Lcom/tcc/iap2/Iap2NotiMsg;";
const GROUP: &str = "Lcom/tcc/iap2/Iap2NotiMsg$Iap2ObjGroup;";
const WIFI: &str = "Landroid/net/wifi/WifiConfiguration;";
const CLUSTER: &str = "Lcom/hkmc/cluster/NavigationCluster;";
const PARSER: &str = "Lcom/mnsoft/navi/message/a;";
const INIT: &str = "Lcom/tcc/iap2server/Iap2InitInformationMsg;";
const COMPONENT: &str =
    "Lcom/tcc/iap2server/Iap2InitInformationMsg$RouteGuidanceComponent$RouteGuidanceItem;";
const LISTENER: &str = "Lcom/tcc/iap2server/Iap2HandleNoti;";
const INIT40: &str = "Lcom/tcc/iap2server/c;";
const COMPONENT40: &str = "Lcom/tcc/iap2server/z;";
const LISTENER40: &str = "Lcom/tcc/iap2server/j;";
const FEATURES: &str = "(Lcom/tcc/iap2/Iap2NotiMsg;)Lcom/tcc/iap2/Iap2NotiMsg$Iap2ObjGroup;";
const CREATE: &str = "()Lcom/tcc/iap2/Iap2NotiMsg$Iap2ObjGroup;";

pub(super) fn eligible(owner: &str, b: &Body) -> bool {
    match owner {
        IAP => b.proto("()V"),
        PARSER => b.proto("([BI)V"),
        INIT | INIT40 => b.proto("()V") || b.proto(FEATURES),
        LISTENER | LISTENER40 => b.proto("(IIILjava/lang/Object;)I"),
        COMPONENT | COMPONENT40 => b.proto("(Lcom/tcc/iap2/Iap2NotiMsg;)V"),
        _ => false,
    }
}

pub(super) fn navi(b: &Body, app: &Catalog) -> Option<Role> {
    if !b.call(CLUSTER, "<init>", "(Landroid/content/Context;)V")
        || !b.call(
            "Lcom/mnsoft/navi/al;",
            "getCurrentContext",
            "()Landroid/content/Context;",
        )
    {
        return None;
    }
    // The IL dispatcher reaches both proven turn and trap packet decoders.
    // The TP dispatcher instead caches the cluster then decodes function bytes.
    if b.invokes(app, PacketTurn)
        && b.invokes(app, PacketTrap)
        && b.calls(PARSER, "", "([B)V") >= 2
        && b.call(PARSER, "", "()Lcom/hkmc/cluster/NavigationCluster;")
    {
        return Some(ClusterDispatch);
    }
    let cached = b.own(CLUSTER, true).any(|put| {
        b.own(CLUSTER, false)
            .any(|get| get.id == put.id && get.pc < put.pc)
    });
    (cached
        && b.calls("Ljava/lang/Byte;", "compareTo", "(Ljava/lang/Byte;)I") >= 2
        && b.calls(PARSER, "", "([B)V") >= 2
        && !b.invokes(app, PacketTurn)
        && !b.invokes(app, PacketTrap))
    .then_some(TrafficDispatch)
}

pub(super) fn iap(owner: &str, b: &Body) -> Option<Role> {
    match owner {
        IAP if b.call(WIFI, "getAuthType", "()I")
            && b.field(WIFI, "ConnectivitySSID", "Ljava/lang/String;", false)
            && b.field(WIFI, "ConnectivityPSK", "Ljava/lang/String;", false)
            && b.call(IAP, "", "(Ljava/lang/String;ZLjava/lang/String;ZIZI)Z")
            && b.call(
                "Ljava/lang/reflect/Method;",
                "invoke",
                "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;",
            ) =>
        {
            Some(SendWifi)
        }
        INIT | INIT40 if b.proto("()V") => {
            // The property strings are inputs, not diagnostic text.
            let pairs = b
                .own("I", true)
                .filter(|put| {
                    b.own("I", false)
                        .any(|get| get.id == put.id && get.pc < put.pc)
                })
                .take(4)
                .count();
            (pairs == 4
                && b.literal("persist.sys.iap2.eaprotocol")
                && b.literal("persist.sys.iap2.btconnection")
                && b.calls(owner, "", "(Ljava/lang/String;I)I") >= 4
                && b.call("Lcom/hkmc/Feature;", "hasFeature", "(Ljava/lang/String;)Z"))
            .then_some(ReadFeatures)
        }
        INIT | INIT40
            if b.proto(FEATURES)
                && b.call(MESSAGE, "createIap2NotiObjGroup", CREATE)
                && b.own("I", false).count() >= 4
                && b.calls(owner, "", "()Z") >= 2
                && b.calls(GROUP, "addObject", "(I)V") >= 4 =>
        {
            Some(EncodeFeatures)
        }
        LISTENER | LISTENER40
            if b.call(owner, "", "(I)Ljava/lang/String;")
                && b.calls(owner, "", "(Landroid/os/Parcel;)V") >= 2
                && b.own("Z", false).next().is_some() =>
        {
            Some(NotifyParcel)
        }
        COMPONENT | COMPONENT40
            if b.call(MESSAGE, "getItemGroup", CREATE)
                && b.call(MESSAGE, "createIap2NotiObjGroup", CREATE)
                && b.call(GROUP, "addObject", "(II[Ljava/lang/String;)V")
                && b.call(GROUP, "addObject", "(II[I)V")
                && b.own("Ljava/lang/String;", false).next().is_some()
                && b.own("I", false).count() >= 2 =>
        {
            Some(RouteComponent)
        }
        _ => None,
    }
}
