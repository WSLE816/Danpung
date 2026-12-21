    invoke-static {}, Lkr/danpung/DanpungAaSide;->needsTouchMapping()Z

    move-result v0

    if-eqz v0, :danpung_compact_touch_stock

    move-object/from16 v0, p0

    invoke-virtual {v0}, Landroid/content/ContextWrapper;->getResources()Landroid/content/res/Resources;

    move-result-object v1

    invoke-virtual {v1}, Landroid/content/res/Resources;->getDisplayMetrics()Landroid/util/DisplayMetrics;

    move-result-object v1

    iget v2, v1, Landroid/util/DisplayMetrics;->widthPixels:I

    iget v3, v1, Landroid/util/DisplayMetrics;->heightPixels:I

    const/4 v4, 0x0

    iget-boolean v5, v0, Lcom/google/android/projection/service/GalReceiverService;->mShouldRelease:Z

    move-object/from16 v1, p1

    invoke-static {v1, v2, v3, v4, v5}, Lkr/danpung/DanpungAaSide;->scaleCompactMotion(Landroid/view/MotionEvent;IIZZ)Landroid/view/MotionEvent;

    move-result-object v1

    if-eqz v1, :danpung_compact_touch_stock

    return-object v1

    :danpung_compact_touch_stock

