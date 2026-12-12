    invoke-static {p0, p1}, Lkr/danpung/DanpungStandard;->hudMsgStock(I[I)V

    invoke-static {p0, p1}, Lkr/danpung/DanpungJunction;->stockKeep(I[I)Z

    move-result v0

    if-nez v0, :danpung_junction_stock_keep

    return-void

    :danpung_junction_stock_keep

