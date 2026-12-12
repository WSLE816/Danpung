    iget-object v0, p0, Lcom/google/android/projection/protocol/WirelessExplorer;->mService:Lcom/google/android/projection/service/GalReceiverService;

    if-eqz v0, :danpung_skip_ver_disc

    const/4 v1, 0x0

    invoke-virtual {v0, v1}, Lcom/google/android/projection/service/GalReceiverService;->getGpmStatus(Z)I

    move-result v0

    const/4 v1, 0x2

    if-lt v0, v1, :danpung_skip_ver_disc

