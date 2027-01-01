    invoke-static/range {p0 .. p5}, Lkr/danpung/DanpungNavBridge;->in(Ljava/lang/Object;Ljava/lang/String;IIII)Z

    move-result v0

    if-nez v0, :danpung_rich_go_t

    return-void

    :danpung_rich_go_t
    invoke-static/range {p0 .. p5}, Lkr/danpung/DanpungTurn;->onGpmTurn(Ljava/lang/Object;Ljava/lang/String;IIII)Z

    move-result v0

    if-nez v0, :danpung_go_t

    return-void

    :danpung_go_t
