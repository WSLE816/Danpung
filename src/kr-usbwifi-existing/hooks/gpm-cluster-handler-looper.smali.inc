    # Wireless connectPP can create this TBT manager on an IPC thread. Preserve
    # the OEM queue when present, otherwise deliver cluster work on the UI queue.
    invoke-static {}, Landroid/os/Looper;->myLooper()Landroid/os/Looper;
    move-result-object p2
    if-nez p2, :danpung_gpm_cluster_has_looper
    invoke-static {}, Landroid/os/Looper;->getMainLooper()Landroid/os/Looper;
    move-result-object p2
    invoke-direct {p0, p2}, Landroid/os/Handler;-><init>(Landroid/os/Looper;)V
    return-void

    :danpung_gpm_cluster_has_looper
