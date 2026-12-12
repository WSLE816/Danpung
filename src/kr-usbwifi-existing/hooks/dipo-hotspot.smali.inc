
    invoke-static {}, Lkr/danpung/usbexisting/DanpungExistingAp;->dipoOwn()Z

    move-result v0

    if-eqz v0, :danpung_existing_dipo_stock

    return-void

    :danpung_existing_dipo_stock
