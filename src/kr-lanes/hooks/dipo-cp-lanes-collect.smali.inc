
    # v10..v13 the stock lane arrays. A positive count joins the stock frame build at :goto_6d; -1 returns
    # without any frame, so a 0x5204 alone never clears the cluster. The stock const/4 v9 below is no longer reached.
    invoke-static {v1, v10, v11, v12, v13}, Lkr/danpung/DanpungCpLaneSet;->collect(Ljava/lang/Object;[I[I[I[I)I

    move-result v9

    if-gtz v9, :goto_6d

    return-void
