
    invoke-static {}, Lkr/danpung/usbexisting/DanpungExistingAp;->ppOwn()Z

    move-result v0

    if-eqz v0, :danpung_existing_pp_key_stock

    const/4 v0, 0x0

    return v0

    :danpung_existing_pp_key_stock
