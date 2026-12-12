    # listener, arm 0xb8a only when af(v2) actually grew iS.size(), and cycle same-device HFP only when not in a call
    # (!dQ()) and SPP is not already open (!btcmIsSppConnectedDevice(p1)).
    move v4, v5

    const/16 v5, 0x1f4

    :danpung_bt_a_try
    sget-object v3, Lcom/broadcom/bt/service/btcmservice/HfDeviceBTCMService;->hX:Lcom/broadcom/bt/service/btcmservice/J;

    if-eqz v3, :danpung_bt_a_after_eq

    invoke-virtual {v3}, Lcom/broadcom/bt/service/btcmservice/J;->eQ()V

    :danpung_bt_a_after_eq
    if-nez v1, :danpung_bt_a_check_hfp

    iget-object v3, p0, Lcom/broadcom/bt/service/btcmservice/HfDeviceBTCMService;->iS:Ljava/util/Queue;

    if-eqz v3, :danpung_bt_a_check_hfp

    invoke-interface {v3}, Ljava/util/Queue;->size()I

    move-result v3

    if-le v3, v4, :danpung_bt_a_check_hfp

    const/4 v1, 0x1

    const-string v3, "DanpungBt"

    const-string v4, "spp connect armed 0xb8a for queued iS disconnect"

    invoke-static {v3, v4}, Landroid/util/Log;->i(Ljava/lang/String;Ljava/lang/String;)I

    :danpung_bt_a_check_hfp
    invoke-virtual {p0}, Lcom/broadcom/bt/service/btcmservice/HfDeviceBTCMService;->btcmGetHfpConnectedDevice()Landroid/bluetooth/BluetoothDevice;

    move-result-object v3

    if-eqz v3, :danpung_bt_a_end

    invoke-virtual {v2, v3}, Landroid/bluetooth/BluetoothDevice;->equals(Ljava/lang/Object;)Z

    move-result v3

    if-eqz v3, :danpung_bt_a_end

    invoke-virtual {p0}, Lcom/broadcom/bt/service/btcmservice/HfDeviceBTCMService;->dQ()Z

    move-result v3

    if-nez v3, :danpung_bt_a_end

    invoke-virtual {p0, p1}, Lcom/broadcom/bt/service/btcmservice/HfDeviceBTCMService;->btcmIsSppConnectedDevice(Ljava/lang/String;)Z

    move-result v3

    if-nez v3, :danpung_bt_a_end

    const/4 v4, 0x0

    iget-object v3, p0, Lcom/broadcom/bt/service/btcmservice/HfDeviceBTCMService;->iS:Ljava/util/Queue;

    if-eqz v3, :danpung_bt_a_disc

    invoke-interface {v3}, Ljava/util/Queue;->size()I

    move-result v4

    :danpung_bt_a_disc
    invoke-virtual {p0, p1}, Lcom/broadcom/bt/service/btcmservice/HfDeviceBTCMService;->btcmOnlyHfpDisconnect(Ljava/lang/String;)Z

    move-result v3

    if-nez v3, :danpung_bt_a_schedule

    iget-object v3, p0, Lcom/broadcom/bt/service/btcmservice/HfDeviceBTCMService;->iS:Ljava/util/Queue;

    if-eqz v3, :danpung_bt_a_end

    invoke-interface {v3}, Ljava/util/Queue;->size()I

    move-result v3

    if-le v3, v4, :danpung_bt_a_end

    :danpung_bt_a_schedule
    const/16 v5, 0x1f4

    invoke-direct {p0, v2, v5}, Lcom/broadcom/bt/service/btcmservice/HfDeviceBTCMService;->o(Landroid/bluetooth/BluetoothDevice;I)V

    const-string v3, "DanpungBt"

    const-string v4, "spp connect retriggered hfp for connected android"

    invoke-static {v3, v4}, Landroid/util/Log;->i(Ljava/lang/String;Ljava/lang/String;)I

    const/4 v0, 0x1

    goto :goto_5
    :danpung_bt_a_try_end
    .catch Ljava/lang/Throwable; {:danpung_bt_a_try .. :danpung_bt_a_try_end} :danpung_bt_a_end

    :danpung_bt_a_end
    const/16 v5, 0x1f4
