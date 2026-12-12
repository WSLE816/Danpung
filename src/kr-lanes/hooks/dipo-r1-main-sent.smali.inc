    # Only a successful original main write establishes CP main ownership.
    invoke-static {p0, p1, p2, v10, v11}, Lkr/danpung/DanpungCpTurn;->sent(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;I[I)V

    invoke-static {p0}, Lcom/ev6/cpwl/DanpungProjectionOwner;->routeWritten(Ljava/lang/Object;)V

    invoke-static {}, Lkr/danpung/DanpungStandard;->rawDistance()F

    move-result v4

    invoke-static {}, Lkr/danpung/DanpungStandard;->rawUnit()I

    move-result v7

