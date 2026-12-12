    # Preserve legacy Uint16/Enum inputs; admit the specific wire-like types
    # only for their known lane fields. No unsigned reinterpretation is done.
    const/4 v5, 0x5

    if-eq v4, v5, :cond_28

    const/16 v5, 0x8

    if-eq v4, v5, :cond_28

    const/4 v5, 0x1

    if-ne v4, v5, :danpung_cp_r1_lane_uint8

    invoke-virtual {v3}, Lcom/tcc/iap2/Iap2NotiMsg$Iap2ObjItem;->getItemId()I

    move-result v5

    const/4 v4, 0x2

    if-eq v5, v4, :cond_28

    const/4 v4, 0x3

    if-eq v5, v4, :cond_28

    goto :cond_4d

    :danpung_cp_r1_lane_uint8
    const/4 v5, 0x4

    if-ne v4, v5, :cond_4d

    invoke-virtual {v3}, Lcom/tcc/iap2/Iap2NotiMsg$Iap2ObjItem;->getItemId()I

    move-result v4

    const/4 v5, 0x1

    if-ne v4, v5, :cond_4d

