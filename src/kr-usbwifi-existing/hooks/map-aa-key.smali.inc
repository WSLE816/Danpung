
    iget-object v0, p0, Lcom/google/android/projection/service/GalReceiverService$6;->this$0:Lcom/google/android/projection/service/GalReceiverService;

    invoke-static {v0, p1, p2, p4, p8}, Lkr/danpung/usbexisting/MapActions;->key(Ljava/lang/Object;IIIZ)Z
    move-result v0
    if-eqz v0, :danpung_map_stock
    return-void
    :danpung_map_stock
