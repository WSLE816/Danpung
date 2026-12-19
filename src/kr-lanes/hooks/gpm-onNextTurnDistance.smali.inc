    invoke-static {p0, p1, p2, p3}, Lkr/danpung/DanpungNavBridge;->distance(Ljava/lang/Object;III)Z

    move-result v0

    if-nez v0, :danpung_rich_go_d

    return-void

    :danpung_rich_go_d
    invoke-static {p0, p1, p2, p3}, Lkr/danpung/DanpungTurn;->dist(Ljava/lang/Object;III)Z

    move-result v0

    if-nez v0, :danpung_go_d

    return-void

    :danpung_go_d
