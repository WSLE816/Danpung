    invoke-static {p0, p1}, Lkr/danpung/usbexisting/DanpungExistingAp;->aaDeferStart(Ljava/lang/Object;Ljava/lang/String;)Z
    move-result v0
    if-eqz v0, :danpung_existing_start_ready
    return-void
    :danpung_existing_start_ready
    invoke-static {p0}, Lkr/danpung/usbexisting/DanpungExistingAp;->aaFill(Ljava/lang/Object;)Z

