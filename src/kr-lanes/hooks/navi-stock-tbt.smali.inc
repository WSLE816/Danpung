    invoke-static {v1}, Lkr/danpung/DanpungStockArrival;->allow(I)Z
    move-result v12
    if-nez v12, :danpung_stock_turn
    return-void

    :danpung_stock_turn
    invoke-static/range {v1 .. v9}, Lkr/danpung/DanpungStandard;->tbtStock(IIFFIIIII)V

