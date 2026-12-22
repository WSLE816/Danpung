    iget-object v0, p0, Lcom/google/android/projection/service/GalConnectionSession;->mUtils:Lcom/google/android/projection/sink/d/d;

    invoke-virtual {v0}, Lcom/google/android/projection/sink/d/d;->bO()Z

    move-result v3

    if-eqz v3, :danpung_touch_reg_video

    # Wide: only the 1080p split differs from the stock 1280x720 or 1920x720.
    invoke-static {}, Lkr/danpung/DanpungAaSide;->splitTouch()Z

    move-result v0

    if-eqz v0, :danpung_touch_reg_stock

    :danpung_touch_reg_video
    const/16 v1, 0x320

    const/16 v2, 0x1e0

    invoke-static {v1, v3}, Lkr/danpung/DanpungAaSide;->compactTouchWidth(IZ)I

    move-result v1

    invoke-static {v2, v3}, Lkr/danpung/DanpungAaSide;->compactTouchHeight(IZ)I

    move-result v2

    iget-object v0, p0, Lcom/google/android/projection/service/GalConnectionSession;->mGalReceiver:Lcom/google/android/projection/protocol/GalReceiver;

    invoke-virtual {v0, v1, v2}, Lcom/google/android/projection/protocol/GalReceiver;->registerTouchScreen(II)V

    goto/16 :goto_1d1

    :danpung_touch_reg_stock

