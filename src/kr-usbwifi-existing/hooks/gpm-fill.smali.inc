
    invoke-static {p0}, Lkr/danpung/usbexisting/DanpungExistingAp;->aaFill(Ljava/lang/Object;)Z

    move-result v0

    if-eqz v0, :danpung_existing_fill_stock

    return-void

    :danpung_existing_fill_stock
