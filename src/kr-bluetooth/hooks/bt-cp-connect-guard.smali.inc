    # an active WPP initiative, a pending 0xb8a SPP-open retry, or a non-Apple (Android) BT connection.
    :danpung_bt_g_try
    iget-object v1, p0, Lcom/broadcom/bt/service/btcmservice/t;->aM:Lcom/broadcom/bt/service/btcmservice/HfDeviceBTCMService;

    if-eqz v1, :danpung_bt_g_end

    invoke-virtual {v1}, Lcom/broadcom/bt/service/btcmservice/HfDeviceBTCMService;->dK()Z

    move-result v2

    if-nez v2, :danpung_bt_g_end

    invoke-virtual {v1}, Lcom/broadcom/bt/service/btcmservice/HfDeviceBTCMService;->dM()Z

    move-result v2

    if-nez v2, :danpung_bt_g_skip

    invoke-virtual {v1}, Lcom/broadcom/bt/service/btcmservice/HfDeviceBTCMService;->btcmGetWirelessPhoneProjectionInitiative()Z

    move-result v2

    if-nez v2, :danpung_bt_g_skip

    const/16 v2, 0xb8a

    invoke-virtual {p0, v2}, Landroid/os/Handler;->hasMessages(I)Z

    move-result v2

    if-nez v2, :danpung_bt_g_skip

    invoke-virtual {v1}, Lcom/broadcom/bt/service/btcmservice/HfDeviceBTCMService;->btcmGetCurrentState()I

    move-result v2

    const/4 v1, 0x1

    if-ne v2, v1, :danpung_bt_g_end

    iget-object v1, p0, Lcom/broadcom/bt/service/btcmservice/t;->aM:Lcom/broadcom/bt/service/btcmservice/HfDeviceBTCMService;

    invoke-virtual {v1}, Lcom/broadcom/bt/service/btcmservice/HfDeviceBTCMService;->btcmGetConnectingDevice()Landroid/bluetooth/BluetoothDevice;

    move-result-object v1

    if-eqz v1, :danpung_bt_g_end

    invoke-virtual {v1}, Landroid/bluetooth/BluetoothDevice;->getVendor()I

    move-result v1

    const/16 v2, 0x4c

    if-eq v1, v2, :danpung_bt_g_end

    :danpung_bt_g_skip
    const-string v1, "DanpungBt"

    const-string v2, "skip cp 0x834 during wpp/android connect"

    invoke-static {v1, v2}, Landroid/util/Log;->i(Ljava/lang/String;Ljava/lang/String;)I

    goto/16 :goto_9
    :danpung_bt_g_try_end
    .catch Ljava/lang/Throwable; {:danpung_bt_g_try .. :danpung_bt_g_try_end} :danpung_bt_g_end

    :danpung_bt_g_end
