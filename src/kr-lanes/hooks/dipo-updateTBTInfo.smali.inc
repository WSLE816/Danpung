    # Resolve this component's current step before the main, HUD and lane-distance taps.
    invoke-static {p0, p1, p2}, Lkr/danpung/DanpungCpStandard;->prepareDistance(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)I

    move-result v5

    if-ltz v5, :danpung_cp_keep_display

    int-to-float v4, v5

    const/4 v7, 0x0

    :danpung_cp_keep_display
    invoke-static {v0, v1, p2}, Lkr/danpung/DanpungGuide;->cpTbtRaw(Ljava/lang/Object;ILjava/lang/Object;)V

    # Preserve raw Guide metadata. Only the visible distance and its gauge change.
    invoke-static {p0, p1, p2, v7, v9}, Lkr/danpung/DanpungCpTurn;->tunnelDistance(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;II)I
    move-result v5
    if-ltz v5, :danpung_tunnel_done
    int-to-float v4, v5
    const/4 v7, 0x0
    :danpung_tunnel_done

    # Preserve the projection icon for the following sendHud call. Only the
    # main updateTBTInfo arguments receive the shared native formatting.
    move v10, v1

    invoke-static {p0, p1, p2, v1}, Lkr/danpung/DanpungCpStandard;->format(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;I)[I

    move-result-object v11

    if-eqz v11, :danpung_cp_standard_done

    const/4 v5, 0x0
    aget v1, v11, v5
    const/4 v5, 0x1
    aget v3, v11, v5
    int-to-float v3, v3
    const/4 v5, 0x2
    aget v8, v11, v5
    const/4 v5, 0x3
    aget v2, v11, v5

    :danpung_cp_standard_done
    # already read the exact meters; the main-sent hook puts v4/v7 back for sendHudDist.
    invoke-static {v4, v7}, Lkr/danpung/DanpungStandard;->shownDistance(FI)F

    move-result v5

    invoke-static {v4, v7}, Lkr/danpung/DanpungStandard;->shownUnit(FI)I

    move-result v7

    move v4, v5

    const/4 v5, 0x0
    const/4 v6, 0x0

    invoke-static/range {v1 .. v9}, Lkr/danpung/DanpungStandard;->tbtCp(IIFFIIIII)V

