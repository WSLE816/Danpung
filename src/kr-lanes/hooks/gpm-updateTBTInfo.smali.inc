    invoke-static {p0, v4, v7}, Lkr/danpung/DanpungNavBridge;->mainDistance(Ljava/lang/Object;FI)F
    move-result v4

    invoke-static {v0, v1, v4, v7}, Lkr/danpung/DanpungGuide;->aaTbt(Ljava/lang/Object;IFI)V

    # Preserve raw Guide metadata. Only the visible distance and its gauge change.
    invoke-static {p0, v1, v3, v7, v9}, Lkr/danpung/DanpungNavBridge;->tunnelDistance(Ljava/lang/Object;IFII)I
    move-result v5
    if-ltz v5, :danpung_tunnel_done
    int-to-float v4, v5
    const/4 v7, 0x0
    :danpung_tunnel_done

    # v5/v6 are both zero at this exact anchor; restore them before the OEM call.
    # Only argument registers change. OEM fields and HUD list icons stay intact.
    invoke-static {v1, v3, v4, v7}, Lkr/danpung/DanpungTurn;->standard(IFFI)[I

    move-result-object v5

    if-eqz v5, :danpung_standard_done

    const/4 v6, 0x0
    aget v1, v5, v6
    const/4 v6, 0x1
    aget v3, v5, v6
    int-to-float v3, v3
    const/4 v6, 0x2
    aget v8, v5, v6
    const/4 v6, 0x3
    aget v2, v5, v6

    :danpung_standard_done
    # already read the phone's value; GPM's own fields and HUD distance keep it.
    invoke-static {v4, v7}, Lkr/danpung/DanpungStandard;->shownDistance(FI)F

    move-result v5

    invoke-static {v4, v7}, Lkr/danpung/DanpungStandard;->shownUnit(FI)I

    move-result v7

    move v4, v5

    const/4 v5, 0x0
    const/4 v6, 0x0

    invoke-static/range {v1 .. v9}, Lkr/danpung/DanpungStandard;->tbtAa(IIFFIIIII)V

