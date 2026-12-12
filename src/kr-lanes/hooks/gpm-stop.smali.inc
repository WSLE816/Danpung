    iget v0, p0, Lcom/google/android/projection/sink/navigation/GpmNaviTBTManager;->mNavLive:I

    invoke-static {p0, v0}, Lkr/danpung/DanpungNavBridge;->stopped(Ljava/lang/Object;I)Z

    move-result v0

    if-eqz v0, :danpung_stop_released

    const/4 v0, 0x2

    invoke-virtual {p0, v0}, Lcom/google/android/projection/sink/navigation/GpmNaviTBTManager;->onStatus(I)V

    :danpung_stop_released

