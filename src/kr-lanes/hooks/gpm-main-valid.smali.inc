    invoke-static {p0}, Lkr/danpung/DanpungNavBridge;->allowMain(Ljava/lang/Object;)Z

    move-result v0

    if-nez v0, :danpung_main_valid

    return-void

    :danpung_main_valid
