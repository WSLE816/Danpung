    invoke-static {p0, p1}, Lkr/danpung/usbexisting/DanpungPendingSwitch;->beforeMessage(Ljava/lang/Object;Landroid/os/Message;)Z

    move-result v0

    if-nez v0, :danpung_switch_message_allowed

    return-void

    :danpung_switch_message_allowed
