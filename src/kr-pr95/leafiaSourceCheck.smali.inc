.method private leafiaSourceCheck(Ljava/lang/Object;)V
    .registers 10

    instance-of v0, p1, Lcom/tcc/iap2/Iap2NotiMsg;

    if-eqz v0, :cond_86

    check-cast p1, Lcom/tcc/iap2/Iap2NotiMsg;

    invoke-virtual {p1}, Lcom/tcc/iap2/Iap2NotiMsg;->getItemGroup()Lcom/tcc/iap2/Iap2NotiMsg$Iap2ObjGroup;

    move-result-object v0

    if-eqz v0, :cond_86

    invoke-virtual {v0}, Lcom/tcc/iap2/Iap2NotiMsg$Iap2ObjGroup;->getItemCnt()I

    move-result v1

    const/4 v2, 0x0

    :goto_11
    if-ge v2, v1, :cond_86

    invoke-virtual {v0, v2}, Lcom/tcc/iap2/Iap2NotiMsg$Iap2ObjGroup;->getObjItem(I)Lcom/tcc/iap2/Iap2NotiMsg$Iap2ObjItem;

    move-result-object v3

    if-eqz v3, :cond_87

    invoke-virtual {v3}, Lcom/tcc/iap2/Iap2NotiMsg$Iap2ObjItem;->getItemId()I

    move-result v4

    const/16 v5, 0x13

    if-ne v4, v5, :cond_87

    invoke-virtual {v3}, Lcom/tcc/iap2/Iap2NotiMsg$Iap2ObjItem;->getItemParamType()I

    move-result v4

    const/16 v5, 0xa

    if-ne v4, v5, :cond_87

    invoke-virtual {v3}, Lcom/tcc/iap2/Iap2NotiMsg$Iap2ObjItem;->getItemObjCount()I

    move-result v4

    if-lez v4, :cond_87

    invoke-virtual {v3}, Lcom/tcc/iap2/Iap2NotiMsg$Iap2ObjItem;->getItemStringArray()[Ljava/lang/String;

    move-result-object v4

    if-eqz v4, :cond_87

    array-length v5, v4

    if-lez v5, :cond_87

    const/4 v5, 0x0

    aget-object v4, v4, v5

    if-eqz v4, :cond_87

    invoke-virtual {v4}, Ljava/lang/String;->length()I

    move-result v5

    if-eqz v5, :cond_87

    iget-object v5, p0, Lcom/daudio/app/dipo/e/u;->leafiaSource:Ljava/lang/String;

    iput-object v4, p0, Lcom/daudio/app/dipo/e/u;->leafiaSource:Ljava/lang/String;

    if-eqz v5, :cond_86

    invoke-virtual {v5, v4}, Ljava/lang/String;->equals(Ljava/lang/Object;)Z

    move-result v6

    if-nez v6, :cond_86

    sget-object v6, Lcom/daudio/app/dipo/e/u;->LOG_TAG:Ljava/lang/String;

    new-instance v7, Ljava/lang/StringBuilder;

    const-string v0, "Leafia: route guidance source changed from "

    invoke-direct {v7, v0}, Ljava/lang/StringBuilder;-><init>(Ljava/lang/String;)V

    invoke-virtual {v7, v5}, Ljava/lang/StringBuilder;->append(Ljava/lang/String;)Ljava/lang/StringBuilder;

    const-string v0, " to "

    invoke-virtual {v7, v0}, Ljava/lang/StringBuilder;->append(Ljava/lang/String;)Ljava/lang/StringBuilder;

    invoke-virtual {v7, v4}, Ljava/lang/StringBuilder;->append(Ljava/lang/String;)Ljava/lang/StringBuilder;

    const-string v0, ", clearing turn-by-turn"

    invoke-virtual {v7, v0}, Ljava/lang/StringBuilder;->append(Ljava/lang/String;)Ljava/lang/StringBuilder;

    invoke-virtual {v7}, Ljava/lang/StringBuilder;->toString()Ljava/lang/String;

    move-result-object v0

    invoke-static {v6, v0}, Lcom/daudio/app/dipo/a/a;->i(Ljava/lang/String;Ljava/lang/String;)V

    invoke-direct {p0}, Lcom/daudio/app/dipo/e/u;->nT()V

    invoke-direct {p0}, Lcom/daudio/app/dipo/e/u;->sendHudBlank()V

    sget-object v0, Lcom/daudio/app/dipo/e/u;->leafiaOwner:Lcom/daudio/app/dipo/e/b;

    if-eqz v0, :cond_86

    new-instance v1, Ljava/lang/Thread;

    new-instance v2, Lcom/daudio/app/dipo/e/LeafiaRgRestart;

    invoke-direct {v2, v0}, Lcom/daudio/app/dipo/e/LeafiaRgRestart;-><init>(Lcom/daudio/app/dipo/e/b;)V

    invoke-direct {v1, v2}, Ljava/lang/Thread;-><init>(Ljava/lang/Runnable;)V

    invoke-virtual {v1}, Ljava/lang/Thread;->start()V

    :cond_86
    return-void

    :cond_87
    add-int/lit8 v2, v2, 0x1

    goto :goto_11
.end method
