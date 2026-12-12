.method public leafiaRestartRouteGuidance()V
    .registers 6

    invoke-direct {p0}, Lcom/daudio/app/dipo/e/b;->Y()Lcom/tcc/iap2/IIap2Service;

    move-result-object v0

    if-eqz v0, :cond_1a

    const/4 v1, 0x1

    new-array v1, v1, [Ljava/lang/String;

    const/4 v2, 0x0

    const-string v3, "RouteGuidanceComponent0"

    aput-object v3, v1, v2

    :try_start_e
    invoke-interface {v0, v1}, Lcom/tcc/iap2/IIap2Service;->Iap2SvcStopRouteGuidanceUpdate([Ljava/lang/String;)Z

    const-wide/16 v2, 0xc8

    invoke-static {v2, v3}, Ljava/lang/Thread;->sleep(J)V

    const/4 v2, 0x1

    invoke-interface {v0, v1, v2, v2}, Lcom/tcc/iap2/IIap2Service;->Iap2SvcStartRouteGuidanceUpdate([Ljava/lang/String;ZZ)Z
    :try_end_1a
    .catch Ljava/lang/Exception; {:try_start_e .. :try_end_1a} :catch_1b

    :cond_1a
    return-void

    :catch_1b
    move-exception v0

    return-void
.end method
