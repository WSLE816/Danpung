"""승인된 AA 소스 단계와 주소 0에 링크한 transport에서 구조 지문을 생성한다."""
import argparse
import json
import struct
from pathlib import Path
from aa_pic import pack_feature, word, bind_transport
from build_cp_fingerprints import Elf, digest, arm_branch

HERE = Path(__file__).resolve().parents[1]
SONAME = "libautoreceiver_infobank.so"
NAV = "_ZN24NavigationStatusEndpoint12routeMessageEhtRK10shared_ptrI8IoBufferE"
TURN = "_ZN24NavigationStatusEndpoint29handleNavigationNextTurnEventERK23NavigationNextTurnEvent"
NAV_STATUS_ENUM = "_Z45NavigationStatus_NavigationStatusEnum_IsValidi"

# Relative to the named worker. The four call sites and the original
# destinations are checked on both the source builder and the device.
MEDIA = {
    "video-input": ("_ZN17DecodeInputThread3runEv", 0xe6, "video_queue"),
    "video-output": ("_ZN18DecodeOutputThread3runEv", 0x58, "video_release"),
    "aac-output": ("_ZN13AacPlayThread3runEv", 0x1b2, "track_write_plt"),
    "pcm-output": ("_ZN13PcmPlayThread3runEv", 0xcc, "track_write_plt"),
}
NAMES = ("version-request", "send-priority", "format-default", "upstream-nav-route", "send-clear",
         "send-protected", "control-channel", "message-route", "upstream-maneuver-enum", *MEDIA)
ANCHOR_IDS = {
    "version-request": "VersionRequest", "send-priority": "SendPriority",
    "format-default": "SinkDefault", "upstream-nav-route": "UpstreamNav",
    "send-clear": "SendClear", "send-protected": "SendProtected",
    "control-channel": "ControlChannel", "message-route": "MessageRoute",
    "upstream-maneuver-enum": "ManeuverEnum",
    "video-input": "VideoInput", "video-output": "VideoOutput",
    "aac-output": "AacOutput", "pcm-output": "PcmOutput",
}
ALIAS = {"track_write_plt":"_ZN7android10AudioTrack5writeEPKvj", "log_plt":"__android_log_buf_print", "errno_plt":"__errno"}
SYM = {"video_queue":"_ZN7android13GalMediaCodec16queueInputBufferEjjjxjPNS_7AStringE",
       "video_release":"_ZN7android13GalMediaCodec19releaseOutputBufferEjb",
       "route_original":"_ZN13MessageRouter12routeMessageEhRK10shared_ptrI8IoBufferE",
       "phone_status_route":"_ZN19PhoneStatusEndpoint12routeMessageEhtRK10shared_ptrI8IoBufferE",
       "nav_status_route":NAV, "queue_outgoing":"_ZN14ChannelManager13queueOutgoingEibPvjb",
       "route_channel_control":"_ZN13MessageRouter22routeChannelControlMsgERK10shared_ptrI5FrameEPvj"}
CB = ["_ZThn16_N25NavigationStatusCallbacks26navigationNextTurnCallbackERKSsiiS1_ii",
      "_ZThn16_N25NavigationStatusCallbacks34navigationNextTurnDistanceCallbackEiii45NavigationNextTurnDistanceEvent_DistanceUnits"]


def media_sites(data):
    e = Elf(data)
    locations, addresses = {}, {}
    for label,(owner, offset, role) in MEDIA.items():
        start,size,kind = e.sym[owner]
        if kind != 2 or not start & 1 or offset+4>size:
            raise ValueError("AA media worker signature changed")
        pc = (start & ~1) + offset
        code = data[pc:pc+4]
        hi, lo = struct.unpack("<HH", code)
        actual = arm_branch(code, pc)
        if role in ALIAS:
            addr = e.bindings["plt:"+ALIAS[role]]
            valid = lo & 0xd001 == 0xc000 and actual-((pc+4)&3) == addr
        else:
            addr = e.sym[SYM[role]][0]
            valid = lo & 0xd000 == 0xd000 and addr == actual | 1
        if not valid or hi & 0xf800 != 0xf000:
            raise ValueError("incorrect AA media destination " + label)
        locations[label], addresses[role] = pc, addr
    return locations, addresses


def generate(stock, folder, zero, rels):
    data = stock.read_bytes()
    plan = json.loads((folder/"source_plan.json").read_bytes())
    feature = (folder/"feature.bin").read_bytes()
    if digest(data)!=plan["stock_sha256"] or digest(feature)!=plan["payload_sha256"]:
        raise ValueError("AA reference input differs from source-stage receipt")
    e = Elf(data)
    rows = {r["name"]:r for r in plan["sites"]}
    media, _ = media_sites(data)
    if any(rows[name]["offset"]!=at for name,at in media.items()):
        raise ValueError("AA media reference site drift")
    edits = {n for key in NAMES for n in range(rows[key]["offset"],
             rows[key]["offset"]+len(bytes.fromhex(rows[key]["write_hex"])))}
    text = e.sections[".text"]
    anchors, rust, call_rules = [], [], []
    named_calls = {
        "version-request": [(-8, "_Znaj"), (28, "_ZdaPv")],
        "send-priority": [(-14, "_ZdaPv"), (6, "__android_log_buf_print")],
        "format-default": [(-4, "__android_log_buf_print")],
        "AA ABI "+SYM["video_queue"]: [
            (10, "veneer:_ZN7android10MediaCodec16queueInputBufferEjjjxjPNS_7AStringE")],
        "AA ABI "+SYM["video_release"]: [
            (4, "veneer:_ZN7android10MediaCodec28renderOutputBufferAndReleaseEj"),
            (8, "veneer:_ZN7android10MediaCodec19releaseOutputBufferEj")],
        "inline allocator entry": [(22, "_Znwj")],
        "inline deallocator entry": [(12, "veneer:_ZdlPv"), (16, "veneer:_ZNSt12__node_alloc13_M_deallocateEPvj")],
        "upstream-nav-route": [(-6, "sym:_ZN31NavigationNextTurnDistanceEventD1Ev")],
        "AA ABI _ZN10Controller18sendVersionRequestEv": [(8, "_Znaj")],
    }
    def anchor(label, at, start, end, owner):
        calls = named_calls.get(label, [])
        masked = set(edits)
        if label == "version-request":
            masked.update(range(at+22, at+26))  # Local queue function is separately verified.
        if label in ("upstream string assign", "upstream string destructor"):
            masked.update(range(at, at+4))
        for delta, name in calls:
            pc = at + delta
            start, end = min(start, pc), max(end, pc + 4)
            hi, lo = struct.unpack_from("<HH", data, pc)
            dest = arm_branch(data[pc:pc+4], pc)
            if name.startswith("sym:"):
                ok = hi & 0xf800 == 0xf000 and lo & 0xd000 == 0xd000 and dest == (e.sym[name[4:]][0] & ~1)
            elif name.startswith("veneer:"):
                stub = struct.unpack_from("<4I", data, dest)
                ok = (hi & 0xf800 == 0xf000 and lo & 0xd000 == 0x9000 and dest % 4 == 0
                      and stub[:3] == (0x46c04778, 0xe59fc000, 0xe08cf00f)
                      and (dest + 16 + stub[3]) & 0xffffffff == e.bindings["plt:" + name[7:]])
            else:
                ok = (hi & 0xf800 == 0xf000 and lo & 0xd001 == 0xc000 and
                      dest - ((pc + 4) & 3) == e.bindings["plt:" + name])
            if not ok:
                raise ValueError("original instruction disagrees with named AA destination")
            masked.update(range(pc, pc + 4))
            call_rules.append("    (%s,%s,%d,%s)," % (json.dumps(label), json.dumps(owner), delta, json.dumps(name)))
        masks = [i-start for i in range(start,end) if i in masked]
        normalized = bytes(0 if i in masked else data[i] for i in range(start,end))
        tag = next(i for i in range(len(normalized)) if i not in masks)
        d = dict(name=label, symbol=owner, section=".text", width=len(normalized), site_in_window=at-start,
                 masked_bytes=masks, sha256=digest(normalized), required_matches=1)
        if calls:
            d["imports"] = [dict(site_offset=delta, instruction=("BL" if n.startswith("sym:") else "B.W + veneer" if n.startswith("veneer:") else "BLX"), destination=n) for delta,n in calls]
        anchors.append(d)
        rust.append('    Anchor { label:%s, section:".text", owner:%s, back:%d, len:%d, mask:&%s, tag:(%d,%d), sha:%s },'
                    %(json.dumps(label), json.dumps(owner),at-start,len(normalized),masks,tag,normalized[tag],json.dumps(d["sha256"])))
    expected = []
    for key in NAMES:
        row = rows[key]
        at = row["offset"]
        n = len(bytes.fromhex(row["write_hex"]))
        owner = NAV_STATUS_ENUM if key=="upstream-maneuver-enum" else e.owner(at-text[4]+text[3],".text")
        v,size,_ = e.sym[owner]
        lo = (v&~1) - text[3]+text[4]
        if key in MEDIA:
            if owner != MEDIA[key][0] or at != lo+MEDIA[key][1] or n != 4:
                raise ValueError("AA media call outside its worker")
            anchor(key, at, at-12, at+n+8, owner)
        else:
            anchor(key,at,max(lo,at-12), min(lo+size,at+n+12),owner)
        expected.append(digest(data[at:at+n]))
    caller = (e.sym[TURN][0] & ~1) - text[3] + text[4]
    for label,offset in [("upstream string assign",66),("upstream string destructor",120)]:
        at = caller + offset
        anchor(label,at,at-8,at+10,TURN)
    # The string helpers are local. The two callback adjusting thunks are exported.
    for idx,name in enumerate(CB):
        loc,size,_ = e.sym[name]
        at = (loc&~1)-text[3]+text[4]
        anchor("upstream callback ABI "+str(idx+1),at,at,at+min(size,4),name)
    # Validate all stock entry frames used by the incoming message tap and the globals
    # it dereferences. The small forwarding wrappers are themselves complete anchors.
    for name in (*SYM.values(), e.owner(rows["version-request"]["offset"],".text"),
                 e.owner(rows["format-default"]["offset"],".text")):
        v,size,_ = e.sym[name]; at = (v&~1)-text[3]+text[4]
        anchor("AA ABI "+name,at,at,at+min(14,size),name)
    for label,(owner, _, _) in MEDIA.items():
        start=(e.sym[owner][0]&~1)-text[3]+text[4]
        anchor("AA worker "+label,start,start,start+16,owner)
    # Inline implementations also retain their original section-wide ambiguity guards.
    required = len(rust)
    for label,offset in [("inline allocator entry",66),("inline deallocator entry",120)]:
        pc = caller + offset
        function = arm_branch(data[pc:pc+4], pc)
        anchor(label,function,function,function+24,"")
    base = plan["payload_offset"]
    ref = json.loads((HERE/"profiles/hyundai/neev/kor/260902/chain-specs/native-specs.json").read_bytes())[SONAME]
    va = {k:int(v,16) for k,v in ref["addresses"].items()}
    helper = (struct.unpack_from("<H",data,44)[0]+1)*32
    helper_size = 5546
    tx = va["APPEND_OFFSET"]-base
    refs = [[o,n,word(zero,o)] for o,n in rels]
    doc = dict(schema="danpung.aa.structural/1", feature="aa-receiver", soname=SONAME,
               upstream_bytes=helper_size, transport_bytes=len(zero),
               reference_feature={"helper_offset":helper,"transport_offset":tx},
               transport_rel32=refs, anchors=anchors[:required], inline_guards=anchors[required:], original_sha256=expected,
               upstream_table={"relative_to":64,"entries":["symbol:"+n for n in CB]+
                  ["anchor:upstream string assign","anchor:upstream string destructor","site:upstream-nav-route+4"]})
    graph = json.loads((HERE/"toolchain/native-recipes/aa-receiver/helper-abi.json").read_bytes())
    doc["local_call_abi"] = graph
    packed = pack_feature(feature,doc)
    if packed[helper_size:]!=zero: raise ValueError("unbound source feature differs from zero-linked transport")
    doc["payload_sha256"]=digest(packed)
    roles = {}
    bindings = {"original_navbridge": "Binding::Helper(0x%x)"%(va["OLD_ENTRY"]+1-base-helper),
                "original_string_init":"Binding::Helper(0x%x)"%(va["STRING_INIT_ENTRY"]+1-base-helper),
                "sink_continue":"Binding::SinkContinue", "session_high":"Binding::State(0)", "raw_state":"Binding::State(4)"}
    addresses={"original_navbridge":va["OLD_ENTRY"]|1,"original_string_init":va["STRING_INIT_ENTRY"]|1,
               "sink_continue":va["SINK_CONTINUE"]|1,"session_high":va["SESSION_HIGH"],"raw_state":va["SESSION_HIGH"]+4}
    anchor = (va["SESSION_HIGH"] + 4 + int(ref["raw_state_bytes"]) + 7) & ~7
    addresses["anchor"] = anchor
    bindings["anchor"] = "Binding::AnchorV2"
    for _,n in rels:
        if n in roles: continue
        if n.endswith("_plt"):
            label=ALIAS.get(n,n[:-4])
            bindings[n]='Binding::Plt('+json.dumps(label)+')'
            addresses[n]=e.bindings["plt:"+label]
        elif n in SYM:
            bindings[n]='Binding::Symbol('+json.dumps(SYM[n])+')'
            addresses[n]=e.sym[SYM[n]][0]
        roles[n]=len(roles)
    if bind_transport(zero,rels,addresses,va["APPEND_OFFSET"])!=feature[tx:]:
        raise ValueError("reference relocation does not reproduce the previous released feature")
    doc["aanav_table"]=[dict(id=i,name=n, binding=bindings[n]) for n,i in roles.items()]
    encoded=(json.dumps(doc,indent=2)+"\n").encode()
    lines=["//! Generated from reviewed reference inputs by tools/build_aa_fingerprints.py.",
           "use super::{Anchor, AnchorId, Binding};",
           'pub(super) const RECIPE_SHA: &str = "'+digest(encoded)+'";',
           'pub(super) const PAYLOAD_SHA: &str = "'+digest(packed)+'";',
           'pub(super) const HELPER: usize = '+str(helper_size)+';',
           "pub(super) const ANCHORS: &[Anchor] = &[", *rust[:required], "];",
           "pub(super) const INLINE_GUARDS: &[Anchor] = &[", *rust[required:], "];",
           "pub(super) const ORIGINAL: &[(AnchorId, &str)] = &[",
           *["    (AnchorId::%s, %s)," % (ANCHOR_IDS[name], json.dumps(h))
             for name,h in zip(NAMES, expected)],
           "];",
           "pub(super) const CALLBACKS: &[&str] = &["+','.join(map(json.dumps,CB))+"];",
           "pub(super) const BINDINGS: &[Binding] = &[", *["    "+bindings[n]+"," for n in roles], "];",
           "pub(super) const REL32: &[(u16,usize)] = &[",
           *["    (0x%x,%d),"%(o,roles[n]) for o,n in rels], "];",
           "pub(super) const CALL_TARGETS: &[(AnchorId, &str)] = &[",
           *['    (AnchorId::%s, %s),' % (site,json.dumps(SYM[name])) for site,name in [
               ("SendClear", "queue_outgoing"), ("SendProtected", "queue_outgoing"),
               ("ControlChannel", "route_channel_control"), ("MessageRoute", "route_original"),
               ("VideoInput", "video_queue"), ("VideoOutput", "video_release")]], "];"]
    lines.append("pub(super) const AUDIO_WRITE: &str = "+json.dumps(ALIAS["track_write_plt"])+";")
    lines += ["pub(super) const WORKERS: &[(AnchorId,&str,u32)] = &[",
              *[f'    (AnchorId::{ANCHOR_IDS[key]}, "{owner}", {offset}),' for key,(owner,offset,_) in MEDIA.items()],
              "];"]
    lines += ["pub(super) const IMPORTS: &[(&str,&str,i32,&str)] = &[", *call_rules, "];"]
    lines += ["pub(super) const ABI: &[super::Shape] = &["]
    for shape in graph:
        edges = ",".join("(%d,%s,%s)" % (e["at"],json.dumps(e["kind"]),json.dumps(e["target"]))
                         for e in shape["edges"])
        lines.append("    super::Shape { name:%s, owner:%s, size:%d, sha:%s, edges:&[%s] }," %
                     (json.dumps(shape["name"]),json.dumps(shape.get("symbol", "")),shape["bytes"],json.dumps(shape["normalized_sha256"]),edges))
    lines.append("];")
    return encoded,("\n".join(lines)+"\n").encode()


if __name__=="__main__":
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("--stock",type=Path,required=True)
    p.add_argument("--plans",type=Path,required=True)
    p.add_argument("--transport",type=Path,required=True)
    p.add_argument("--relocations",type=Path,required=True)
    p.add_argument("--recipe",type=Path,required=True)
    p.add_argument("--rust",type=Path,required=True)
    a=p.parse_args()
    spec, rust=generate(a.stock/("lib/"+SONAME),a.plans/"aa-receiver",a.transport.read_bytes(),json.loads(a.relocations.read_bytes()))
    a.recipe.parent.mkdir(parents=True,exist_ok=True)
    a.recipe.write_bytes(spec)
    a.rust.write_bytes(rust)
