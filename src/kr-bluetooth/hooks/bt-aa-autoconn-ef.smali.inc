    # (dM() == true) and at least one BT device is already connected.
    :danpung_bt_ef_try
    invoke-virtual {p0}, Lcom/broadcom/bt/service/btcmservice/HfDeviceBTCMService;->dM()Z

    move-result v2

    if-eqz v2, :danpung_bt_ef_end

    invoke-virtual {p0}, Lcom/broadcom/bt/service/btcmservice/HfDeviceBTCMService;->btcmGetCountConnectedDevices()I

    move-result v2

    if-lt v2, v1, :danpung_bt_ef_end

    goto :goto_e
    :danpung_bt_ef_try_end
    .catch Ljava/lang/Throwable; {:danpung_bt_ef_try .. :danpung_bt_ef_try_end} :danpung_bt_ef_end

    :danpung_bt_ef_end
