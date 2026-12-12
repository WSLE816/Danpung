    invoke-static {}, Lcom/mnsoft/navi/b/i;->projectionRoute()Z

    move-result v1

    invoke-static {v0, p0, v1}, Lkr/danpung/DanpungLane;->naviParserGate(Ljava/lang/Object;[BZ)[B

    move-result-object p0

    if-nez p0, :danpung_go_np

    goto/32 :goto_4e

    :danpung_go_np
