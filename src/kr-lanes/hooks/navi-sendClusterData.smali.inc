    invoke-static {}, Lcom/mnsoft/navi/b/i;->projectionRoute()Z

    move-result v2

    invoke-static {v1, v0, v2}, Lkr/danpung/DanpungLane;->naviDataGate(Ljava/lang/Object;[BZ)[B

    move-result-object v0

    if-nez v0, :danpung_go_nd

    goto/32 :goto_1d

    :danpung_go_nd
