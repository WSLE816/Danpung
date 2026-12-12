
    invoke-static {p0, p1, p2}, Lkr/danpung/usbexisting/DanpungExistingAp;->aaDeferVersion(Ljava/lang/Object;Ljava/lang/String;Z)Z
    move-result v0
    if-eqz v0, :danpung_existing_version_ready
    return-void
    :danpung_existing_version_ready

