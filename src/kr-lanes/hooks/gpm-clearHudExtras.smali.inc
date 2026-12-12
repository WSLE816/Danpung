    invoke-static {p0}, Lkr/danpung/DanpungNavBridge;->clear(Ljava/lang/Object;)Z

    move-result v0

    if-nez v0, :danpung_active_clear

    return-void

    :danpung_active_clear

