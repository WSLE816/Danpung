    const/4 v0, 0x1
    invoke-static {p0, p1, v0}, Lkr/danpung/usbexisting/DanpungExistingAp;->aaSendSuccess(Ljava/lang/Object;Ljava/lang/String;I)Z
    move-result v0
    if-nez v0, :danpung_existing_version_sent
    goto :goto_84
    :danpung_existing_version_sent
