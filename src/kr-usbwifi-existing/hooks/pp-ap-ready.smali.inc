    iget-object v4, p0, Lcom/daudio/app/phoneprojection/wireless/service/WirelessPhoneProjectionService;->lF:Ljava/lang/String;

    if-eqz v4, :danpung_pp_ap_stock

    invoke-virtual {v4}, Ljava/lang/String;->isEmpty()Z

    move-result v0

    if-nez v0, :danpung_pp_ap_stock

    invoke-direct {p0}, Lcom/daudio/app/phoneprojection/wireless/service/WirelessPhoneProjectionService;->dj()Z

    move-result v5

    invoke-direct {p0}, Lcom/daudio/app/phoneprojection/wireless/service/WirelessPhoneProjectionService;->dk()Z

    move-result v3

    invoke-static {}, Lcom/daudio/app/phoneprojection/d;->ea()I

    move-result v2

    # Only consume the object sampled at entry.
    iget-object v0, p0, Lcom/daudio/app/phoneprojection/wireless/service/WirelessPhoneProjectionService;->lF:Ljava/lang/String;

    if-ne v0, v4, :danpung_pp_ap_done

    invoke-static {p0, v4, v2}, Lkr/danpung/usbexisting/DanpungPendingSwitch;->apWaitConsume(Ljava/lang/Object;Ljava/lang/String;I)Z

    move-result v2

    # A reentrant selection may have replaced the wait while stock callbacks ran.
    iget-object v0, p0, Lcom/daudio/app/phoneprojection/wireless/service/WirelessPhoneProjectionService;->lF:Ljava/lang/String;

    if-ne v0, v4, :danpung_pp_ap_done

    const/4 v0, 0x0

    const/4 v1, 0x0

    invoke-virtual {p0, v0, v1, v1}, Lcom/daudio/app/phoneprojection/wireless/service/WirelessPhoneProjectionService;->b(Ljava/lang/String;ZZ)V

    if-nez v2, :danpung_pp_ap_valid

    return-void

    :danpung_pp_ap_valid
    const/4 v0, 0x0

    const/4 v2, 0x0

    invoke-direct {p0, v4, v2}, Lcom/daudio/app/phoneprojection/wireless/service/WirelessPhoneProjectionService;->b(Ljava/lang/String;Ljava/lang/String;)Z

    move-result v1

    if-eqz v1, :danpung_pp_ap_nready

    const/4 v0, 0x1

    :danpung_pp_ap_nready
    new-instance v2, Ljava/lang/StringBuilder;

    invoke-direct {v2}, Ljava/lang/StringBuilder;-><init>()V

    const-string v1, "onWiFiConnectivityAP isConnectPP = "

    invoke-virtual {v2, v1}, Ljava/lang/StringBuilder;->append(Ljava/lang/String;)Ljava/lang/StringBuilder;

    move-result-object v2

    invoke-virtual {v2, v5}, Ljava/lang/StringBuilder;->append(Z)Ljava/lang/StringBuilder;

    move-result-object v2

    const-string v1, ", isPopup = "

    invoke-virtual {v2, v1}, Ljava/lang/StringBuilder;->append(Ljava/lang/String;)Ljava/lang/StringBuilder;

    move-result-object v2

    invoke-virtual {v2, v3}, Ljava/lang/StringBuilder;->append(Z)Ljava/lang/StringBuilder;

    move-result-object v2

    iget-object v3, p0, Lcom/daudio/app/phoneprojection/wireless/service/WirelessPhoneProjectionService;->lP:Lcom/daudio/app/phoneprojection/wireless/info/WPPDeviceStatusInfo;

    invoke-virtual {v3}, Lcom/daudio/app/phoneprojection/wireless/info/WPPDeviceStatusInfo;->jO()I

    move-result v3

    const-string v1, ", nReady = "

    invoke-virtual {v2, v1}, Ljava/lang/StringBuilder;->append(Ljava/lang/String;)Ljava/lang/StringBuilder;

    move-result-object v2

    invoke-virtual {v2, v0}, Ljava/lang/StringBuilder;->append(I)Ljava/lang/StringBuilder;

    move-result-object v2

    const-string v1, ", mDeviceStatus = "

    invoke-virtual {v2, v1}, Ljava/lang/StringBuilder;->append(Ljava/lang/String;)Ljava/lang/StringBuilder;

    move-result-object v2

    invoke-virtual {v2, v3}, Ljava/lang/StringBuilder;->append(I)Ljava/lang/StringBuilder;

    move-result-object v2

    invoke-virtual {v2}, Ljava/lang/StringBuilder;->toString()Ljava/lang/String;

    move-result-object v2

    sget-object v1, Lcom/daudio/app/phoneprojection/wireless/service/WirelessPhoneProjectionService;->LOG_TAG:Ljava/lang/String;

    invoke-static {v1, v2}, Lcom/daudio/app/phoneprojection/b/c;->d(Ljava/lang/String;Ljava/lang/String;)V

    iget-object v1, p0, Lcom/daudio/app/phoneprojection/wireless/service/WirelessPhoneProjectionService;->bm:Lcom/daudio/app/phoneprojection/c/b;

    invoke-virtual {v1, v4}, Lcom/daudio/app/phoneprojection/c/b;->r(Ljava/lang/String;)Z

    move-result v1

    if-eqz v1, :danpung_pp_ap_not_bt

    invoke-static {}, Lcom/daudio/app/phoneprojection/d;->dV()Z

    move-result v1

    if-nez v1, :danpung_pp_ap_not_bt

    const/4 v1, 0x2

    if-eq v3, v1, :danpung_pp_ap_not_bt

    const/4 v1, 0x3

    if-eq v3, v1, :danpung_pp_ap_not_bt

    const/4 v2, 0x0

    invoke-static {}, Lcom/daudio/app/phoneprojection/d;->ea()I

    move-result v1

    invoke-static {p0, v4, v2, v1}, Lcom/daudio/app/phoneprojection/wireless/a/f;->a(Landroid/content/Context;Ljava/lang/String;Ljava/lang/String;I)Landroid/phoneprojection/WLDeviceInfo;

    move-result-object v1

    invoke-direct {p0, v1, v0, v5}, Lcom/daudio/app/phoneprojection/wireless/service/WirelessPhoneProjectionService;->a(Landroid/phoneprojection/WLDeviceInfo;IZ)V

    return-void

    :danpung_pp_ap_not_bt
    sget-object v0, Lcom/daudio/app/phoneprojection/wireless/service/WirelessPhoneProjectionService;->LOG_TAG:Ljava/lang/String;

    const-string v1, "onWiFiConnectivityAP Init popup show Device is not Bt connected!"

    invoke-static {v0, v1}, Lcom/daudio/app/phoneprojection/b/c;->e(Ljava/lang/String;Ljava/lang/String;)V

    invoke-virtual {p0, v4}, Lcom/daudio/app/phoneprojection/wireless/service/WirelessPhoneProjectionService;->j(Ljava/lang/String;)Z

    move-result v0

    if-eqz v0, :danpung_pp_ap_done

    invoke-static {}, Lcom/daudio/app/phoneprojection/d;->ea()I

    move-result v1

    invoke-direct {p0, v4, v1}, Lcom/daudio/app/phoneprojection/wireless/service/WirelessPhoneProjectionService;->a(Ljava/lang/String;I)V

    :danpung_pp_ap_done
    return-void

    :danpung_pp_ap_stock
