    invoke-static {p0}, Lkr/danpung/DanpungNavBridge;->canClear(Ljava/lang/Object;)Z

    move-result v0

    if-nez v0, :danpung_display_clear_allowed

    return-void

    :danpung_display_clear_allowed

