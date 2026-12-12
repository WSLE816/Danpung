    # Protect a newer main writer even when that writer has no phone lanes.
    invoke-static {p0}, Lkr/danpung/DanpungCpTurn;->release(Ljava/lang/Object;)Z

    move-result v0

    if-nez v0, :danpung_cp_r1_release_allowed

    return-void

    :danpung_cp_r1_release_allowed

