
    invoke-static {}, Lkr/danpung/usbexisting/DanpungExistingAp;->aaOverride()Z

    move-result v0

    if-eqz v0, :danpung_existing_bssid_stock

    invoke-static {}, Lkr/danpung/usbexisting/DanpungExistingAp;->aaBssid()Ljava/lang/String;

    move-result-object v0

    return-object v0

    :danpung_existing_bssid_stock
