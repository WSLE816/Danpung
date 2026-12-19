    # From 1,000 m on the HUD gets the main TBT's nearest 0.1 km as {unit km, decimal, whole}, replacing the
    # OEM split whose 12-bit clamp showed 4,900 m as 4,095 m. v4..v9 are zero here; v10 is free.
    iget v4, p0, Lcom/google/android/projection/sink/navigation/GpmNaviTBTManager;->mChangedDistance:F

    iget v5, p0, Lcom/google/android/projection/sink/navigation/GpmNaviTBTManager;->mUnit:I

    invoke-static {p0, v4, v5}, Lkr/danpung/DanpungNavBridge;->hudDistance(Ljava/lang/Object;FI)[I

    move-result-object v10

    if-eqz v10, :danpung_hud_km_done

    const/4 v4, 0x0
    aget v1, v10, v4
    const/4 v4, 0x1
    aget v2, v10, v4
    const/4 v4, 0x2
    aget v3, v10, v4

    :danpung_hud_km_done
    const/4 v4, 0x0

    const/4 v5, 0x0

    invoke-static/range {v1 .. v9}, Lkr/danpung/DanpungStandard;->hud2cAa(IIIIIIIII)V

