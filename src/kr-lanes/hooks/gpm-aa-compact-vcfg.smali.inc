    iget-object v0, p0, Lcom/google/android/projection/service/GalConnectionSession$5;->this$0:Lcom/google/android/projection/service/GalConnectionSession;

    # getter for: Lcom/google/android/projection/service/GalConnectionSession;->mUtils:Lcom/google/android/projection/sink/d/d;
    invoke-static {v0}, Lcom/google/android/projection/service/GalConnectionSession;->access$300(Lcom/google/android/projection/service/GalConnectionSession;)Lcom/google/android/projection/sink/d/d;

    move-result-object v0

    invoke-virtual {v0}, Lcom/google/android/projection/sink/d/d;->bO()Z

    move-result v2

    invoke-virtual {p3}, Lcom/google/android/projection/proto/Protos$VideoConfiguration;->getWidthMargin()I

    move-result v0

    invoke-virtual {p3}, Lcom/google/android/projection/proto/Protos$VideoConfiguration;->getHeightMargin()I

    move-result v1

    invoke-static {p1, p2, v0, v1, v2}, Lkr/danpung/DanpungAaSide;->onCompactVideoConfig(IIIIZ)V

    if-nez v2, :danpung_vcfg_wide

    return-void

    :danpung_vcfg_wide

