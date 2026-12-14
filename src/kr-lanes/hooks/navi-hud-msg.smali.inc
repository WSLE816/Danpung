    sget-object v0, Lcom/mnsoft/navi/message/a;->bq:Lcom/hkmc/cluster/NavigationCluster;

    invoke-static {v0, p0, p1}, Lkr/danpung/DanpungStockJunction;->keep(Ljava/lang/Object;I[I)Z

    move-result v0

    if-nez v0, :danpung_junction_stock_keep

    return-void

    :danpung_junction_stock_keep

