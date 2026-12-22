"""Attach playback observations to the V039 AA and CarPlay cluster writers."""
import hashlib

from common import parse_methods, require


MEDIA = "Lkr/danpung/DanpungMediaPopup;"
DIPO = "Lcom/daudio/app/dipo/service/DipoService;"
AA = "Lcom/google/android/projection/sink/audio/MediaPlaybackInfo;"


def call(args, method):
    return f"    invoke-static {{{args}}}, {MEDIA}->{method}\n\n"


def substitute(body, old, new, count=1):
    require(body.count(old) == count, "media: unexpected stock hook " + old[:85])
    return body.replace(old, new)


def entry(body, instructions):
    regs = next(row for row in body.splitlines(True) if row.startswith("    .registers "))
    return substitute(body, regs, regs + "\n" + instructions)


def cp_title(body):
    body = entry(body, call("p2", "cpIngress(I)V"))
    for anchor, why in (("    if-eqz v0, :cond_115", 13),
                        (f"    invoke-virtual {{p0}}, {DIPO}->dW()Z\n\n    move-result v0\n\n    if-nez v0, :cond_115", 14),
                        (f"    invoke-virtual {{p0}}, {DIPO}->isPowerOff()Z\n\n    move-result v0\n\n    if-nez v0, :cond_115", 15)):
        # Preserve each stock skip, retaining only the numeric rejection reason.
        before, _, branch = anchor.rpartition("    if-")
        positive = "nez" if branch.startswith("eqz") else "eqz"
        label = f":danpung_media_gate_{why}"
        body = substitute(body, anchor, before + f"    if-{positive} v0, {label}\n\n"
                          + f"    const/16 v0, {why}\n\n" + call("v0", "cpGate(I)V")
                          + f"    goto/16 :cond_115\n\n    {label}")
    original = f"    iget-boolean v1, p0, {DIPO}->iE:Z\n\n    or-int/2addr v1, v5\n"
    # dW() and isPowerOff() have already passed at this point. The cluster service also
    # applies its own power, AV and call gates. v5 is the confirmed single-NEXT result.
    active = (
        "    const/4 v4, 0x0\n\n"
        f"    invoke-direct {{p0}}, {DIPO}->ci()Z\n\n    move-result v1\n\n"
        "    if-eqz v1, :danpung_media_cp_focus\n\n"
        f"    invoke-direct {{p0}}, {DIPO}->fL()Lcom/hkmc/mode/ModeManager;\n\n    move-result-object v1\n\n"
        "    if-eqz v1, :danpung_media_cp_mode\n\n"
        "    invoke-virtual {v1}, Lcom/hkmc/mode/ModeManager;->getCurrentMode()I\n\n    move-result v1\n\n"
        "    const/16 v3, 0x73\n\n    if-ne v1, v3, :danpung_media_cp_mode\n\n"
        f"    invoke-virtual {{p0}}, {DIPO}->fM()Lcom/daudio/app/dipo/service/i;\n\n    move-result-object v1\n\n"
        "    if-eqz v1, :danpung_media_cp_call\n\n"
        "    invoke-virtual {v1}, Lcom/daudio/app/dipo/service/i;->getPhoneCall()I\n\n    move-result v1\n\n"
        "    const/4 v3, 0x1\n\n    if-eq v1, v3, :danpung_media_cp_call\n\n"
        "    const/4 v4, 0x1\n\n    goto :danpung_media_cp_decide\n\n"
    )
    for gate, why in (("focus", 16), ("mode", 17), ("call", 18)):
        active += f"    :danpung_media_cp_{gate}\n    const/16 v3, {why}\n\n"
        active += call("v3", "cpGate(I)V") + "    goto :danpung_media_cp_decide\n\n"
    active += "    :danpung_media_cp_decide\n"
    return substitute(body, original, active
                      + f"    iget v3, p0, {DIPO}->ih:I\n\n"
                      + call("p1, p2, v5, v4, v3", "cpTitle(Ljava/lang/String;IZZI)Z")
                      + "    move-result v1\n")


def cp_keys(body):
    consumer = "Lcom/daudio/app/dipo/telechips/CarPlayConsumer;"
    for name, previous in (("ScanNextTrack", 0), ("ScanPreviousTrack", 1)):
        # The accepted DOWN path precedes both the 0x80 path and the stock br() latch.
        # Send is asynchronous. Arm before dispatch so an early title still matches.
        anchor = f"    sget-object v1, {consumer}->{name}:{consumer}\n\n    const/4 v2, 0x1\n"
        body = substitute(body, anchor, f"    const/4 v2, 0x{previous:x}\n\n"
                          + call("v2", "cpPhysicalKey(Z)V") + anchor)
    # Preserve the stock release's non-popup update and its other UI side effects.
    old = "    const/4 v1, 0x1\n\n    invoke-virtual {v0, v1}, Lcom/daudio/app/dipo/b/c;->ag(Z)V"
    return substitute(body, old, old.replace("const/4 v1, 0x1", "const/4 v1, 0x0"))


def cp_position(body):
    # The OEM position callback is on DipoService itself, so its private gates are accessible.
    anchor = f"    invoke-direct {{p0, p1, v0, v1}}, {DIPO}->a(III)V\n"
    tail = """    invoke-static {p1}, Lkr/danpung/DanpungMediaPopup;->cpPositionRewind(I)Z
    move-result v0
    if-eqz v0, :danpung_position_done
    invoke-static {}, Lcom/ev6/cpwl/DanpungProjectionOwner;->hudPlaybackActive()Z
    move-result v0
    if-eqz v0, :danpung_position_done
    invoke-virtual {p0}, DIPO->dW()Z
    move-result v0
    if-nez v0, :danpung_position_done
    invoke-virtual {p0}, DIPO->isPowerOff()Z
    move-result v0
    if-nez v0, :danpung_position_done
    invoke-direct {p0}, DIPO->ci()Z
    move-result v0
    if-eqz v0, :danpung_position_done
    invoke-direct {p0}, DIPO->fL()Lcom/hkmc/mode/ModeManager;
    move-result-object v0
    if-eqz v0, :danpung_position_done
    invoke-virtual {v0}, Lcom/hkmc/mode/ModeManager;->getCurrentMode()I
    move-result v0
    const/16 v1, 0x73
    if-ne v0, v1, :danpung_position_done
    invoke-virtual {p0}, DIPO->fM()Lcom/daudio/app/dipo/service/i;
    move-result-object v0
    if-eqz v0, :danpung_position_done
    invoke-virtual {v0}, Lcom/daudio/app/dipo/service/i;->getPhoneCall()I
    move-result v0
    const/4 v1, 0x1
    if-eq v0, v1, :danpung_position_done
    iget-object v0, p0, DIPO->gx:Lcom/daudio/app/dipo/b/c;
    if-eqz v0, :danpung_position_done
    invoke-virtual {v0, v1}, Lcom/daudio/app/dipo/b/c;->ag(Z)V
    :danpung_position_done
"""
    return substitute(body, anchor, anchor + "\n" + tail.replace("DIPO", DIPO))


PANEL_CHANGED = "    invoke-static {}, Lcom/ev6/cpwl/DanpungProjectionOwner;->panelChanged()V\n\n"


def cp_panel_receiver(body):
    # Signal only after the OEM handled SCREEN_ON, SCREEN_OFF or MODE_CHANGED.
    # The worker reads the current mode, never the broadcast's extras.
    for registers, method, extra in (("v0", "as", ""), ("v0", "bI", ""),
                                     ("v0, p2", "a", "Landroid/content/Intent;")):
        anchor = f"    invoke-static {{{registers}}}, {DIPO}->{method}({DIPO}{extra})V\n"
        body = substitute(body, anchor, anchor + "\n" + PANEL_CHANGED)
    return body


def cp_nav_mode(body):
    # DiPOMode has been stored and screen, MainAudio and speech processed
    # before this final dispatch, even when there is no navigation change.
    body = entry(body, PANEL_CHANGED)
    # Both OEM entry points read the same enum before handling ENABLE, DISABLE or SAME.
    anchor = "    invoke-virtual {v1}, Ljava/lang/Enum;->ordinal()I"
    return substitute(body, anchor,
                      "    invoke-static {v1}, Lkr/danpung/DanpungCpTurn;->guidanceMode(Ljava/lang/Enum;)V\n\n" + anchor)


def aa_title(body):
    body = substitute(body, "    .registers 7\n", "    .registers 9\n")
    anchor = f"    iget-object v0, p0, {AA}->mClusterManager:Lcom/hkmc/cluster/ClusterManager;\n"
    offset = body.index(anchor)
    body = body[:offset] + (
        f"    iget-object v6, p0, {AA}->mService:Lcom/google/android/projection/service/GalReceiverService;\n\n"
        "    invoke-static {v6}, Lkr/danpung/DanpungAutoProjection;->mediaPopupActive(Ljava/lang/Object;)Z\n\n"
        "    move-result v6\n\n"
        f"    iget v7, p0, {AA}->duration_seconds:I\n\n"
    ) + body[offset:]
    for register, signature in (("v5", "    invoke-virtual/range {v0 .. v5}"),
                                ("v4", "    invoke-virtual {v0, v1, v2, v3, v4}")):
        old = f"    move-result {register}\n\n" + signature
        body = substitute(body, old, f"    move-result {register}\n\n"
                          + call(f"v3, v7, {register}, v6", "aaTitle(Ljava/lang/String;IZZ)Z")
                          + old)
    # With no metadata the OEM still emits an empty frame. Preserve its OEM read/side
    # effects and clear only its popup argument in both variants.
    for reg, after in (("v5", "    move v2, v1"), ("v3", "    invoke-virtual {v0, v1, v1, v2, v3}")):
        old = f"    move-result {reg}\n\n" + after
        body = substitute(body, old, f"    move-result {reg}\n\n    const/4 {reg}, 0x0\n\n" + after)
    return body


def cp_remote_keys(body):
    # Split-screen remote media key handler l(DipoService;I)V: arm cpPhysicalKey symmetrically
    # on both ScanNextTrack (false) and ScanPreviousTrack (:pswitch_a6/:pswitch_a7, true).
    # v0 is immediately overwritten by sget-object v0 on the next instruction (0 register clobber).
    consumer = "Lcom/daudio/app/dipo/telechips/CarPlayConsumer;"
    for name, previous in (("ScanNextTrack", 0), ("ScanPreviousTrack", 1)):
        anchor = (
            f"    sget-object v0, {consumer}->{name}:{consumer}\n\n"
            f"    invoke-virtual {{v0}}, {consumer}->getValue()I\n"
        )
        body = substitute(body, anchor, f"    const/4 v0, 0x{previous:x}\n\n"
                          + call("v0", "cpPhysicalKey(Z)V") + anchor)
    return body


def apply_media(app, stock, target, edits):
    def edit(path, signature, transform):
        file = target / path
        text = file.read_text(encoding="utf-8")
        current = parse_methods(text)[signature]
        changed = transform(current)
        require(changed != current, f"media: unchanged {path} {signature}")
        file.write_text(text.replace(current, changed, 1), encoding="utf-8", newline="\n")
        rows = edits.setdefault(path, [])
        row = next((r for r in rows if r["method"] == signature), None)
        if row is None:
            original = parse_methods((stock / path).read_text(encoding="utf-8"))[signature]
            row = {"method": signature, "before_sha256": hashlib.sha256(original.encode()).hexdigest()}
            rows.append(row)
        row["after_sha256"] = hashlib.sha256(changed.encode()).hexdigest()

    if app == "HKMC_GPM":
        path = AA[1:-1] + ".smali"
        edit(path, "init()V", lambda b: entry(b, call("", "aaReset()V")))
        edit(path, "setMediaStatus(ILjava/lang/String;IZZZ)V", lambda b: entry(b, call("p1, p2, p3", "aaStatus(ILjava/lang/String;I)V")))
        edit(path, "setMediaTime(I)V", lambda b: entry(b, call("p1", "aaPosition(I)V")))
        edit(path, "updateCluster()V", aa_title)
        input_source = "com/google/android/projection/protocol/InputSource"
        sent = f"    invoke-direct/range {{v0 .. v5}}, L{input_source};->nativeSendKeyEvent(JIZI)I\n"
        for sig in ("sendKeyEvent(III)V", "sendKeyEvent(Landroid/view/KeyEvent;)V"):
            edit(input_source + ".smali", sig, lambda b: substitute(
                b, sent, sent + "\n    move-result v0\n\n" + call("v3, v4, v0", "aaKey(IZI)V")))
        touch_action = (
            "    invoke-virtual {p1}, Landroid/view/MotionEvent;->getActionMasked()I\n\n"
            "    move-result v6\n"
        )
        edit(input_source + ".smali", "sendTouchEvent(Landroid/view/MotionEvent;)V",
             lambda b: substitute(b, touch_action, touch_action + "\n" + call("v6", "aaTouch(I)V")))
    if app == "HKMC_DiPO":
        path = DIPO[1:-1] + ".smali"
        edit(path, f"o({DIPO}I)V", cp_position)
        edit(path, f"p({DIPO}I)V", lambda b: entry(b, call("p1", "cpDuration(I)V")))
        edit("com/daudio/app/dipo/service/w.smali",
             "onReceive(Landroid/content/Context;Landroid/content/Intent;)V", cp_panel_receiver)
        for signature in ("cn()V", f"cs({DIPO})V"):
            edit(path, signature, cp_nav_mode)
        state_change = f"    iput p1, p0, {DIPO}->ih:I\n"
        edit(path, "c(III)V", lambda b: substitute(b, state_change, state_change + "\n" + call("p1", "cpPlaying(I)V")))
        edit(path, "a(Ljava/lang/String;II)V", cp_title)
        edit(path, f"l({DIPO}I)V", cp_remote_keys)
        cp_service = "com/daudio/app/dipo/telechips/CarPlayService.smali"
        cp_return = "Lcom/daudio/app/dipo/telechips/CarPlayReturn;"
        edit(cp_service, "onSessionCreated()V",
             lambda b: entry(b, call("", "cpReset()V") +
                             "    invoke-static {}, Lkr/danpung/DanpungCpTurn;->sessionCreated()V\n\n"))
        edit(cp_service, f"onTouchScreen(FFZ){cp_return}", lambda b: entry(b, call("p3", "cpTouch(Z)V")))
        edit(cp_service, f"onTouchPad(III){cp_return}", lambda b: entry(b, call("p1", "cpTouchPad(I)V")))
        edit("com/daudio/app/dipo/service/v.smali", "onKeyForService(IIIIIIIZ)V", cp_keys)
