    # From 1,000 m on the HUD gets the main TBT's nearest 0.1 km as {unit km, decimal, whole}, replacing the
    # OEM split whose 12-bit clamp showed 4,900 m as 4,095 m. p1/p2 are the phone's (distance, unit) the
    # main-sent hook restored; v4..v9 are zero here.
    invoke-static {p1, p2}, Lkr/danpung/DanpungStandard;->hud(FI)[I

    move-result-object v4

    if-eqz v4, :danpung_hud_km_done

    const/4 v5, 0x0
    aget v1, v4, v5
    const/4 v5, 0x1
    aget v2, v4, v5
    const/4 v5, 0x2
    aget v3, v4, v5

    :danpung_hud_km_done
    const/4 v4, 0x0

    const/4 v5, 0x0

    invoke-static/range {v1 .. v9}, Lkr/danpung/DanpungStandard;->hud2cCp(IIIIIIIII)V

