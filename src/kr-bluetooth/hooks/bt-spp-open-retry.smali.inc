    # iS still holds a queued disconnect, BTCM is disconnecting (state 3), or an HFP device is still connected.
    # Carry retry count (arg1 < 8) across state 3 and terminate cleanly at cap without falling into stock arg1=0 reset.
    :danpung_bt_r_try
    iget v1, p1, Landroid/os/Message;->arg1:I

    const/16 v2, 0x8

    if-ge v1, v2, :danpung_bt_r_cap

    iget-object v1, p0, Lcom/broadcom/bt/service/btcmservice/t;->aM:Lcom/broadcom/bt/service/btcmservice/HfDeviceBTCMService;

    if-eqz v1, :danpung_bt_r_end

    invoke-virtual {v1}, Lcom/broadcom/bt/service/btcmservice/HfDeviceBTCMService;->btcmGetCurrentState()I

    move-result v2

    const/4 v1, 0x1

    if-eq v2, v1, :danpung_bt_r_requeue

    const/4 v1, 0x3

    if-eq v2, v1, :danpung_bt_r_requeue

    const/4 v1, 0x4

    if-eq v2, v1, :danpung_bt_r_requeue

    iget-object v1, p0, Lcom/broadcom/bt/service/btcmservice/t;->aM:Lcom/broadcom/bt/service/btcmservice/HfDeviceBTCMService;

    invoke-virtual {v1}, Lcom/broadcom/bt/service/btcmservice/HfDeviceBTCMService;->btcmIsBusy()Z

    move-result v2

    if-nez v2, :danpung_bt_r_requeue

    iget-object v2, v1, Lcom/broadcom/bt/service/btcmservice/HfDeviceBTCMService;->iS:Ljava/util/Queue;

    if-eqz v2, :danpung_bt_r_check_hfp

    invoke-interface {v2}, Ljava/util/Queue;->isEmpty()Z

    move-result v2

    if-eqz v2, :danpung_bt_r_requeue

    :danpung_bt_r_check_hfp
    invoke-virtual {v1}, Lcom/broadcom/bt/service/btcmservice/HfDeviceBTCMService;->btcmGetHfpConnectedDevice()Landroid/bluetooth/BluetoothDevice;

    move-result-object v2

    if-nez v2, :danpung_bt_r_requeue

    goto :danpung_bt_r_end

    :danpung_bt_r_cap
    iget-object v1, p0, Lcom/broadcom/bt/service/btcmservice/t;->aM:Lcom/broadcom/bt/service/btcmservice/HfDeviceBTCMService;

    if-eqz v1, :danpung_bt_r_end

    invoke-virtual {v1}, Lcom/broadcom/bt/service/btcmservice/HfDeviceBTCMService;->btcmGetCurrentState()I

    move-result v2

    const/4 v1, 0x3

    if-ne v2, v1, :danpung_bt_r_end

    const-string v1, "DanpungBt"

    const-string v2, "stop 0xb8a retry cap while btcm disconnecting"

    invoke-static {v1, v2}, Landroid/util/Log;->i(Ljava/lang/String;Ljava/lang/String;)I

    goto/16 :goto_9

    :danpung_bt_r_requeue
    iget v1, p1, Landroid/os/Message;->arg1:I

    add-int/lit8 v1, v1, 0x1

    new-instance v2, Landroid/os/Message;

    invoke-direct {v2}, Landroid/os/Message;-><init>()V

    const/16 v3, 0xb8a

    iput v3, v2, Landroid/os/Message;->what:I

    iput v1, v2, Landroid/os/Message;->arg1:I

    iput-object v0, v2, Landroid/os/Message;->obj:Ljava/lang/Object;

    const-wide/16 v3, 0x1f4

    invoke-virtual {p0, v2, v3, v4}, Landroid/os/Handler;->sendMessageDelayed(Landroid/os/Message;J)Z

    const-string v1, "DanpungBt"

    const-string v2, "defer 0xb8a while btcm busy or hfp disconnecting"

    invoke-static {v1, v2}, Landroid/util/Log;->i(Ljava/lang/String;Ljava/lang/String;)I

    goto/16 :goto_9
    :danpung_bt_r_try_end
    .catch Ljava/lang/Throwable; {:danpung_bt_r_try .. :danpung_bt_r_try_end} :danpung_bt_r_end

    :danpung_bt_r_end
    const-wide/16 v3, 0x1f4
