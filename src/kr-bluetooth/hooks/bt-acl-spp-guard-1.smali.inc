    # projection is active (dM() == true). Manual btcmSppConnect (explicit user switch) is unaffected.
    :danpung_bt_acl_try
    iget-object v1, p0, Lcom/broadcom/bt/service/btcmservice/h;->aM:Lcom/broadcom/bt/service/btcmservice/HfDeviceBTCMService;

    if-eqz v1, :danpung_bt_acl_end

    invoke-virtual {v1}, Lcom/broadcom/bt/service/btcmservice/HfDeviceBTCMService;->dM()Z

    move-result v1

    if-eqz v1, :danpung_bt_acl_end

    const-string v1, "DanpungBt"

    const-string v2, "skip auto cp spp open during aa"

    invoke-static {v1, v2}, Landroid/util/Log;->i(Ljava/lang/String;Ljava/lang/String;)I

    goto :cond_287
    :danpung_bt_acl_try_end
    .catch Ljava/lang/Throwable; {:danpung_bt_acl_try .. :danpung_bt_acl_try_end} :danpung_bt_acl_end

    :danpung_bt_acl_end
