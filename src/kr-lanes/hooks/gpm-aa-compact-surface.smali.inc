
    iget-object v1, p0, Lcom/google/android/projection/sink/ui/MainActivity;->mUtils:Lcom/google/android/projection/sink/d/d;

    if-eqz v1, :danpung_compact_surface_done

    invoke-virtual {v1}, Lcom/google/android/projection/sink/d/d;->bO()Z

    move-result v1

    iget-object v0, p0, Lcom/google/android/projection/sink/ui/MainActivity;->iS:Landroid/view/SurfaceView;

    invoke-static {v0, v1}, Lkr/danpung/DanpungAaSide;->fixCompactSurfaceLayout(Landroid/view/View;Z)V

    :danpung_compact_surface_done
