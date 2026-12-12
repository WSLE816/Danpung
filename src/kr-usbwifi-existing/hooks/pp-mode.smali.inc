
    invoke-static {}, Lkr/danpung/usbexisting/DanpungExistingAp;->ppMode()I

    move-result v0

    if-ltz v0, :danpung_existing_pp_mode_stock

    return v0

    :danpung_existing_pp_mode_stock
