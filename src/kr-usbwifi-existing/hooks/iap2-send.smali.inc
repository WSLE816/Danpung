
    invoke-static {p0}, Lkr/danpung/usbexisting/DanpungExistingAp;->iap2Send(Ljava/lang/Object;)Z

    move-result v0

    if-eqz v0, :danpung_existing_iap_stock

    return-void

    :danpung_existing_iap_stock
