    invoke-static {p0, p1}, Lkr/danpung/usbexisting/DanpungExistingAp;->aaDeferInfo(Ljava/lang/Object;Ljava/lang/String;)Z
    move-result v0
    if-eqz v0, :danpung_existing_info_ready
    return-void
    :danpung_existing_info_ready
    invoke-static {p0}, Lkr/danpung/usbexisting/DanpungExistingAp;->aaFill(Ljava/lang/Object;)Z

