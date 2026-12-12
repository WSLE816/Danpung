    const/4 v5, 0x0

    :danpung_bt_q_try
    iget-object v3, p0, Lcom/broadcom/bt/service/btcmservice/HfDeviceBTCMService;->iS:Ljava/util/Queue;

    if-eqz v3, :danpung_bt_q_end

    invoke-interface {v3}, Ljava/util/Queue;->size()I

    move-result v5
    :danpung_bt_q_try_end
    .catch Ljava/lang/Throwable; {:danpung_bt_q_try .. :danpung_bt_q_try_end} :danpung_bt_q_end

    :danpung_bt_q_end
