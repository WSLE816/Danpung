
    invoke-static {}, Lkr/danpung/usbexisting/DanpungExistingAp;->aaMessageAllowed()Z

    move-result v0

    if-nez v0, :danpung_existing_message_send

    return-void

    :danpung_existing_message_send
