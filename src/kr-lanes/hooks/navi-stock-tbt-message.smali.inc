    invoke-static {v2}, Lkr/danpung/DanpungStockArrival;->allow(I)Z
    move-result v0
    if-nez v0, :danpung_stock_turn
    return-void

    :danpung_stock_turn
    invoke-static/range {v2 .. v10}, Lkr/danpung/DanpungStandard;->tbtStockMessage(IIFFIIIII)V

