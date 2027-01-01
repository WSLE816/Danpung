    invoke-static {v2, v10, v11, v12, v13}, Lkr/danpung/DanpungLane;->packCarPlayLanes([B[I[I[I[I)V

    const/4 v3, -0x1

    invoke-static {v2, v3}, Lkr/danpung/DanpungCpInput;->frameBytes([BI)V

    move-object v14, v2

    invoke-static {v0, v2}, Lkr/danpung/DanpungLane;->cpGate(Ljava/lang/Object;[B)[B

    move-result-object v2

    const/4 v3, 0x0

    if-eqz v2, :danpung_cpdiag_gate_done

    const/4 v3, 0x1

    :danpung_cpdiag_gate_done
    invoke-static {v14, v3}, Lkr/danpung/DanpungCpInput;->frameBytes([BI)V

    invoke-static {v6, v10, v0, v3}, Lkr/danpung/DanpungCpLaneSet;->allowApply(Ljava/lang/Object;[ILjava/lang/Object;I)Z

    move-result v3

    if-eqz v3, :danpung_drop_cp

    if-nez v2, :danpung_go_cp

    :danpung_drop_cp
    return-void

    :danpung_go_cp
