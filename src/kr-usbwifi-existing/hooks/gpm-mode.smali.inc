
    invoke-static {}, Lkr/danpung/usbexisting/DanpungExistingAp;->aaMode()I

    move-result v0

    if-ltz v0, :danpung_existing_mode_stock

    if-eqz v0, :danpung_existing_mode_return

    const/4 v0, 0x1

    :danpung_existing_mode_return
    return v0

    :danpung_existing_mode_stock
