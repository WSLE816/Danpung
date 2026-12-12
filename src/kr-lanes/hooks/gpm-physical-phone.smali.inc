    # Local CALL action, after GPM activation and view-handled/consumed checks.
    # v1/v2 are live in the stock listener. Only v0/v3 are scratch here.
    :danpung_phone_try
    iget-object v3, p0, Lcom/google/android/projection/service/GalReceiverService$6;->this$0:Lcom/google/android/projection/service/GalReceiverService;
    invoke-static {v3}, Lkr/danpung/DanpungPhoneKey;->hasCallMonitor(Ljava/lang/Object;)Z
    move-result v0
    if-eqz v0, :danpung_phone_busy
    invoke-virtual {v3}, Lcom/google/android/projection/service/GalReceiverService;->isGSATerminated()Z
    move-result v0
    if-eqz v0, :danpung_phone_busy
    invoke-static {v3}, Lcom/google/android/projection/service/GalReceiverService;->access$500(Lcom/google/android/projection/service/GalReceiverService;)Lcom/google/android/projection/service/GalConnectionManager;
    move-result-object v0
    if-eqz v0, :danpung_phone_busy
    invoke-virtual {v0}, Lcom/google/android/projection/service/GalConnectionManager;->getGpmConnectMode()I
    move-result v0
    if-lez v0, :danpung_phone_busy
    invoke-static {v3}, Lcom/google/android/projection/service/GalReceiverService;->access$600(Lcom/google/android/projection/service/GalReceiverService;)Lcom/google/android/projection/sink/d/d;
    move-result-object v3
    if-eqz v3, :danpung_phone_busy
    invoke-virtual {v3}, Lcom/google/android/projection/sink/d/d;->isCalling()Z
    move-result v0
    if-nez v0, :danpung_phone_busy
    invoke-virtual {v3}, Lcom/google/android/projection/sink/d/d;->cy()Z
    move-result v0
    if-nez v0, :danpung_phone_busy
    const/4 v3, 0x1
    invoke-static {p0, p1, p2, v3}, Lkr/danpung/DanpungPhoneKey;->release(Ljava/lang/Object;IIZ)Z
    move-result v0
    if-eqz v0, :danpung_phone_no_open
    iget-object v3, p0, Lcom/google/android/projection/service/GalReceiverService$6;->this$0:Lcom/google/android/projection/service/GalReceiverService;
    invoke-static {v3}, Lcom/google/android/projection/service/GalReceiverService;->access$600(Lcom/google/android/projection/service/GalReceiverService;)Lcom/google/android/projection/sink/d/d;
    move-result-object v0
    invoke-virtual {v0}, Lcom/google/android/projection/sink/d/d;->cd()Z
    move-result v0
    if-nez v0, :danpung_phone_tel
    const/4 v0, 0x0
    invoke-static {v3, v0}, Lcom/google/android/projection/service/GalReceiverService;->access$10100(Lcom/google/android/projection/service/GalReceiverService;I)V
    :danpung_phone_tel
    invoke-static {v3}, Lcom/google/android/projection/service/GalReceiverService;->access$500(Lcom/google/android/projection/service/GalReceiverService;)Lcom/google/android/projection/service/GalConnectionManager;
    move-result-object v3
    if-eqz v3, :goto_35
    const v0, 0x10004
    invoke-virtual {v3, v0}, Lcom/google/android/projection/service/GalConnectionManager;->sessionSendKeyEvent(I)V
    :danpung_phone_try_end
    .catch Ljava/lang/RuntimeException; {:danpung_phone_try .. :danpung_phone_try_end} :danpung_phone_error
    goto/16 :goto_35
    :danpung_phone_no_open
    # A clean key down is ours until the matching up. Cancel/long go back to stock.
    if-eqz p2, :goto_35
    goto :danpung_phone_stock
    :danpung_phone_error
    move-exception v0
    :danpung_phone_busy
    invoke-static {}, Lkr/danpung/DanpungPhoneKey;->clear()V
    :danpung_phone_stock
    const/4 v3, 0x0
