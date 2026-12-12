
    invoke-static {}, Lkr/danpung/usbexisting/DanpungExistingAp;->aaOverride()Z

    move-result v0

    if-eqz v0, :danpung_existing_ip_stock

    invoke-static {}, Lkr/danpung/usbexisting/DanpungExistingAp;->aaHostIp()Ljava/lang/String;

    move-result-object v0

    return-object v0

    :danpung_existing_ip_stock
