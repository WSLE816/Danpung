    invoke-static {p0, v0, p1}, Lkr/danpung/usbexisting/DanpungPendingSwitch;->selected(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/String;)Z

    move-result v1

    if-eqz v1, :danpung_switch_selected_stock

    return-void

    :danpung_switch_selected_stock
