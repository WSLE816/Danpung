    invoke-static {p0, p1, p2}, Lkr/danpung/usbexisting/DanpungPendingSwitch;->allowFinalTimeoutCancel(Ljava/lang/Object;Ljava/lang/String;I)Z
    move-result v0
    if-nez v0, :danpung_switch_timeout_cancel_ok
    goto :goto_8
    :danpung_switch_timeout_cancel_ok
