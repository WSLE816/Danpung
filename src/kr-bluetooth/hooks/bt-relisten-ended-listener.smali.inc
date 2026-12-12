    # Danpung #36: clear only a TERMINATED listener left in lc so stock eQ() can start a new listener.
    # Starting (NEW) or running listeners are preserved, and stock adapter-off / user-change guards above stay intact.
    :danpung_bt_s_try
    iget-object v0, p0, Lcom/broadcom/bt/service/btcmservice/J;->lc:Lcom/broadcom/bt/service/btcmservice/u;

    if-eqz v0, :danpung_bt_s_end

    invoke-virtual {v0}, Ljava/lang/Thread;->getState()Ljava/lang/Thread$State;

    move-result-object v0

    sget-object v1, Ljava/lang/Thread$State;->TERMINATED:Ljava/lang/Thread$State;

    if-ne v0, v1, :danpung_bt_s_end

    const/4 v0, 0x0

    iput-object v0, p0, Lcom/broadcom/bt/service/btcmservice/J;->lc:Lcom/broadcom/bt/service/btcmservice/u;

    const-string v0, "DanpungBt"

    const-string v1, "relisten ended listener cleared"

    invoke-static {v0, v1}, Landroid/util/Log;->i(Ljava/lang/String;Ljava/lang/String;)I
    :danpung_bt_s_try_end
    .catch Ljava/lang/Throwable; {:danpung_bt_s_try .. :danpung_bt_s_try_end} :danpung_bt_s_end

    :danpung_bt_s_end
