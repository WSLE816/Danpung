
    invoke-static {}, Lkr/danpung/DanpungAaSide;->consumeCompactFallbackReal()I

    move-result v4

    if-lez v4, :danpung_no_compact_fb

    iget-object v0, p0, Lcom/google/android/projection/service/GalConnectionSession;->mGalReceiver:Lcom/google/android/projection/protocol/GalReceiver;

    iget-object v0, v0, Lcom/google/android/projection/protocol/GalReceiver;->mDisplay:Lcom/google/android/projection/protocol/VideoSink;

    const/16 v1, 0x320

    const/16 v2, 0x1d1

    const/16 v3, 0xa0

    const/16 v5, 0x1e

    const/4 v6, 0x3

    invoke-virtual/range {v0 .. v6}, Lcom/google/android/projection/protocol/VideoSink;->nearestVideoConfiguration(IIIIII)V

    invoke-virtual {v0}, Lcom/google/android/projection/protocol/VideoSink;->addSupportedConfiguration()V

    :danpung_no_compact_fb
    # Keep the original 800x465 low-resolution configuration after 1080/720.
    invoke-static {}, Lkr/danpung/DanpungAaSide;->consumeSplitFallbackReal()I

    move-result v4

    if-lez v4, :danpung_no_split_fb

    iget-object v0, p0, Lcom/google/android/projection/service/GalConnectionSession;->mGalReceiver:Lcom/google/android/projection/protocol/GalReceiver;

    iget-object v0, v0, Lcom/google/android/projection/protocol/GalReceiver;->mDisplay:Lcom/google/android/projection/protocol/VideoSink;

    const/16 v1, 0x320

    const/16 v2, 0x1d1

    const/16 v3, 0xa0

    const/16 v5, 0x3c

    const/4 v6, 0x3

    invoke-virtual/range {v0 .. v6}, Lcom/google/android/projection/protocol/VideoSink;->nearestVideoConfiguration(IIIIII)V

    invoke-virtual {v0}, Lcom/google/android/projection/protocol/VideoSink;->addSupportedConfiguration()V

    :danpung_no_split_fb
