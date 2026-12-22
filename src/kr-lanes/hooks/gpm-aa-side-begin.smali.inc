    invoke-static {}, Lkr/danpung/DanpungAaSide;->begin()V

    # Receiver.init announces CarControl before VideoSink receives the tuple.
    # Use the same stock split selection and user profile as initGalReceiver.
    invoke-static {}, Lkr/danpung/DanpungAaSide;->splitLayoutRequested()Z

    move-result v0

    if-eqz v0, :danpung_split_ready

    invoke-static {}, Lcom/google/android/projection/sink/d/d;->bs()Z

    move-result v0

    if-eqz v0, :danpung_split_ready

    iget-object v0, p0, Lcom/google/android/projection/service/GalConnectionSession;->mUtils:Lcom/google/android/projection/sink/d/d;

    if-eqz v0, :danpung_split_ready

    invoke-virtual {v0}, Lcom/google/android/projection/sink/d/d;->bO()Z

    move-result v1

    if-eqz v1, :danpung_split_ready

    invoke-virtual {v0}, Lcom/google/android/projection/sink/d/d;->by()Z

    move-result v0

    invoke-static {v0}, Lkr/danpung/DanpungAaSide;->selectSplitLayout(Z)V

    :danpung_split_ready

