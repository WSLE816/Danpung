    const/4 v5, -0x1

    :danpung_raw_try_start
    invoke-virtual {p0}, Lcom/tcc/iap2/Iap2NotiMsg$Iap2ObjGroup;->getItemCnt()I

    move-result v1

    const/4 v2, 0x0

    :danpung_raw_loop
    if-ge v2, v1, :danpung_raw_try_end

    invoke-virtual {p0, v2}, Lcom/tcc/iap2/Iap2NotiMsg$Iap2ObjGroup;->getObjItem(I)Lcom/tcc/iap2/Iap2NotiMsg$Iap2ObjItem;

    move-result-object v3

    if-eqz v3, :danpung_raw_next

    invoke-virtual {v3}, Lcom/tcc/iap2/Iap2NotiMsg$Iap2ObjItem;->getItemParamType()I

    move-result v4

    const/4 v8, 0x5

    if-eq v4, v8, :danpung_raw_type

    const/16 v8, 0x8

    if-ne v4, v8, :danpung_raw_next

    :danpung_raw_type
    invoke-virtual {v3}, Lcom/tcc/iap2/Iap2NotiMsg$Iap2ObjItem;->getItemIntArray()[I

    move-result-object v4

    if-eqz v4, :danpung_raw_next

    array-length v8, v4

    if-lez v8, :danpung_raw_next

    invoke-virtual {v3}, Lcom/tcc/iap2/Iap2NotiMsg$Iap2ObjItem;->getItemId()I

    move-result v8

    const/4 v3, 0x1

    if-ne v8, v3, :danpung_raw_next

    const/4 v8, 0x0

    aget v5, v4, v8

    :danpung_raw_next
    add-int/lit8 v2, v2, 0x1

    goto :danpung_raw_loop

    :danpung_raw_try_end
    .catch Ljava/lang/Throwable; {:danpung_raw_try_start .. :danpung_raw_try_end} :danpung_raw_catch

    goto :danpung_raw_done

    :danpung_raw_catch
    const/4 v5, -0x1

    :danpung_raw_done
    invoke-static {v6, v7, v5}, Lkr/danpung/DanpungCpInput;->laneData([I[II)V

    invoke-static {v0, v6, v7, v5}, Lkr/danpung/DanpungLane;->cpLane([I[I[II)[I

    move-result-object v0

