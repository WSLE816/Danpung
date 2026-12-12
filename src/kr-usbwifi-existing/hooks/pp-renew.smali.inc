
    invoke-static {}, Lkr/danpung/usbexisting/DanpungExistingAp;->ppOwn()Z

    move-result v0

    if-eqz v0, :danpung_existing_pp_renew_stock

    return-void

    :danpung_existing_pp_renew_stock
