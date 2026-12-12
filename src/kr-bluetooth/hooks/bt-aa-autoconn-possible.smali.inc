    # device is already connected (:cond_e5), return -1 (AUTO_CONNECTION_NOT_AVAILABLE_AND_HIDDEN) so BTCM does not
    # auto-connect a second paired phone's HFP/A2DP over the active AA session.
    :danpung_bt_an_try
    iget-object v5, p0, Lcom/broadcom/bt/service/btcmservice/d;->an:Lcom/broadcom/bt/service/btcmservice/HfDeviceBTCMService;

    if-eqz v5, :danpung_bt_an_end

    invoke-virtual {v5}, Lcom/broadcom/bt/service/btcmservice/HfDeviceBTCMService;->dM()Z

    move-result v5

    if-eqz v5, :danpung_bt_an_end

    const-string v5, "DanpungBt"

    const-string v7, "skip 2nd bt auto-connect during aa"

    invoke-static {v5, v7}, Landroid/util/Log;->i(Ljava/lang/String;Ljava/lang/String;)I

    const/4 v0, -0x1

    goto/16 :goto_1c
    :danpung_bt_an_try_end
    .catch Ljava/lang/Throwable; {:danpung_bt_an_try .. :danpung_bt_an_try_end} :danpung_bt_an_end

    :danpung_bt_an_end
