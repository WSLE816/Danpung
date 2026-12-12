    iget-object v0, p0, Lcom/daudio/app/dipo/e/u;->Ak:Lcom/hkmc/cluster/NavigationCluster;

    invoke-static {v0}, Lkr/danpung/DanpungLane;->cpClearBegin(Ljava/lang/Object;)Z

    move-result v1

    if-nez v1, :danpung_cp_active_clear

    return-void

    :danpung_cp_active_clear

