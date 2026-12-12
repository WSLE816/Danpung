
    invoke-static {}, Lkr/danpung/usbexisting/DanpungExistingAp;->ppTurnOn()Z

    move-result v0

    if-eqz v0, :danpung_existing_pp_start_stock

    return-void

    :danpung_existing_pp_start_stock
