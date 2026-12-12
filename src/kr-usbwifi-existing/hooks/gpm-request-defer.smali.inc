
    invoke-static {p0, p1}, Lkr/danpung/usbexisting/DanpungExistingAp;->aaDeferRequest(Ljava/lang/Object;Ljava/lang/String;)Z
    move-result v0
    if-eqz v0, :danpung_existing_request_ready
    return-void
    :danpung_existing_request_ready

