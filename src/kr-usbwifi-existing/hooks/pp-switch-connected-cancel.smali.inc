    invoke-static {v0, p1, v4}, Lkr/danpung/usbexisting/DanpungPendingSwitch;->allowConnectedTimeoutCancel(Ljava/lang/Object;Ljava/lang/Object;I)Z
    move-result v1
    if-eqz v1, :danpung_keep_timeout
