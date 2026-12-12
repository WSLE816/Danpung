
    invoke-static {}, Lkr/danpung/usbexisting/DanpungExistingAp;->aaOverride()Z

    move-result v0

    if-eqz v0, :danpung_existing_credentials_stock

    invoke-static {p0}, Lkr/danpung/usbexisting/DanpungExistingAp;->aaCredentials(Ljava/lang/Object;)Ljava/lang/Object;

    move-result-object v0

    check-cast v0, Lcom/google/android/projection/protocol/CarWifi$CarWifiCredentials;

    return-object v0

    :danpung_existing_credentials_stock
