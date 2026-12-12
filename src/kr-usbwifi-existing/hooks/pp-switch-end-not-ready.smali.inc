    invoke-static {p0, p1, p2}, Lkr/danpung/usbexisting/DanpungPendingSwitch;->endNotReady(Ljava/lang/Object;Ljava/lang/Object;I)Z

    move-result v0

    if-eqz v0, :danpung_switch_end_not_ready_stock

    goto/16 :goto_1db

    :danpung_switch_end_not_ready_stock
