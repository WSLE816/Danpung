    const-string v2, "persist.danpung.cp.lanes"

    const/4 v3, 0x1

    invoke-static {v2, v3}, Landroid/os/SystemProperties;->getInt(Ljava/lang/String;I)I

    move-result v2

    if-eqz v2, :danpung_cp_lanes_off

    const/4 v2, 0x7

    new-array v3, v5, [I

    const/16 v4, 0x40

    aput v4, v3, v6

    invoke-virtual {v0, v2, v7, v3}, Lcom/tcc/iap2/Iap2NotiMsg$Iap2ObjGroup;->addObject(II[I)V

    const/16 v2, 0x8

    new-array v3, v5, [I

    aput v5, v3, v6

    invoke-virtual {v0, v2, v7, v3}, Lcom/tcc/iap2/Iap2NotiMsg$Iap2ObjGroup;->addObject(II[I)V

    invoke-static {v5}, Lkr/danpung/DanpungCpInput;->capBuilt(I)V

    const-string v2, "persist.danpung.log"

    const/4 v3, -0x1

    invoke-static {v2, v3}, Landroid/os/SystemProperties;->getInt(Ljava/lang/String;I)I

    move-result v2

    if-gez v2, :danpung_log_1

    const-string v2, "persist.danpung.lane.log"

    const/4 v3, 0x0

    invoke-static {v2, v3}, Landroid/os/SystemProperties;->getInt(Ljava/lang/String;I)I

    move-result v2

    :danpung_log_1
    const/4 v3, 0x1

    if-ne v2, v3, :danpung_cp_lanes_done

    const-string v2, "DanpungCpLanes"

    const-string v3, "RouteGuidanceComponent adds 7 MaxLaneGuidanceDescriptionLength=64, 8 MaxLaneGuidanceStorageCapacity=1"

    invoke-static {v2, v3}, Landroid/util/Log;->i(Ljava/lang/String;Ljava/lang/String;)I

    goto :danpung_cp_lanes_done

    :danpung_cp_lanes_off
    invoke-static {}, Lkr/danpung/DanpungCpInput;->capOff()V

    const-string v2, "persist.danpung.log"

    const/4 v3, -0x1

    invoke-static {v2, v3}, Landroid/os/SystemProperties;->getInt(Ljava/lang/String;I)I

    move-result v2

    if-gez v2, :danpung_log_2

    const-string v2, "persist.danpung.lane.log"

    const/4 v3, 0x0

    invoke-static {v2, v3}, Landroid/os/SystemProperties;->getInt(Ljava/lang/String;I)I

    move-result v2

    :danpung_log_2
    const/4 v3, 0x1

    if-ne v2, v3, :danpung_cp_lanes_done

    const-string v2, "DanpungCpLanes"

    const-string v3, "RouteGuidanceComponent without lane guidance (persist.danpung.cp.lanes=0, compatibility identification)"

    invoke-static {v2, v3}, Landroid/util/Log;->i(Ljava/lang/String;Ljava/lang/String;)I

    :danpung_cp_lanes_done

