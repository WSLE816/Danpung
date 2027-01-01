    const/4 v3, 0x7

    const/4 v4, 0x5

    invoke-static {v3, v4, v0}, Lkr/danpung/DanpungCpInput;->presence(IILjava/lang/Object;)V

    const/4 v3, -0x1

    invoke-static {v6, v10, v0, v3}, Lkr/danpung/DanpungCpLaneSet;->allowApply(Ljava/lang/Object;[ILjava/lang/Object;I)Z

    move-result v3

    if-nez v3, :danpung_cp_apply_ready

    return-void

    :danpung_cp_apply_ready
