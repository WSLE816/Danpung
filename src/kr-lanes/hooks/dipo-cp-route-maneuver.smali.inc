    invoke-static {v1}, Lkr/danpung/DanpungCpRoute;->maneuver(Ljava/lang/Object;)V

    invoke-static {p0, v0, v1, p1}, Lcom/ev6/cpwl/DanpungProjectionOwner;->maneuverInput(Landroid/os/Handler;Ljava/lang/Object;Ljava/lang/Object;Landroid/os/Message;)V

    invoke-static {v0, v1}, Lcom/ev6/cpwl/DanpungProjectionOwner;->maneuverApproved(Ljava/lang/Object;Ljava/lang/Object;)Z

    move-result v2

    if-nez v2, :danpung_cp_maneuver_approved

    invoke-static {v0, v1}, Lcom/ev6/cpwl/DanpungProjectionOwner;->clearManeuverMessageToken(Ljava/lang/Object;Ljava/lang/Object;)V

    return-void

    :danpung_cp_maneuver_approved
    invoke-static {v0, v1}, Lkr/danpung/DanpungCpTurn;->beforeManeuver(Ljava/lang/Object;Ljava/lang/Object;)V

    # A maneuver detail may cause a new main write, but is never a 0x5201 snapshot.

