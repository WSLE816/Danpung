    const/4 v0, 0x3
    invoke-static {p0, p1, v0}, Lkr/danpung/usbexisting/DanpungExistingAp;->aaSendSuccess(Ljava/lang/Object;Ljava/lang/String;I)Z
    move-result v0
    if-nez v0, :danpung_existing_response_sent
    goto :goto_6f
    :danpung_existing_response_sent
