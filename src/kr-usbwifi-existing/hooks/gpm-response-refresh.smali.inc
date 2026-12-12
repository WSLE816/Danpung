    invoke-static {p0, p1, p2}, Lkr/danpung/usbexisting/DanpungExistingAp;->aaDeferResponse(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/Object;)Z
    move-result v0
    if-eqz v0, :danpung_existing_response_ready
    return-void
    :danpung_existing_response_ready
    invoke-static {p0, p1, p2}, Lkr/danpung/usbexisting/DanpungExistingAp;->aaFillResponse(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/Object;)Z

