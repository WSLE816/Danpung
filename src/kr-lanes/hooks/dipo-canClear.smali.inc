    iget-object v0, p0, Lcom/daudio/app/dipo/e/u;->Ak:Lcom/hkmc/cluster/NavigationCluster;

    invoke-static {v0}, Lkr/danpung/DanpungLane;->cpCanClear(Ljava/lang/Object;)Z

    move-result v1

    if-nez v1, :danpung_cp_display_clear_allowed

    return-void

    :danpung_cp_display_clear_allowed

