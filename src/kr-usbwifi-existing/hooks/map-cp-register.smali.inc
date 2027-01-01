
    invoke-static/range {p0 .. p0}, Lkr/danpung/usbexisting/MapActions;->knob(Ljava/lang/Object;)I
    move-result v0
    if-eqz v0, :danpung_map_keep_input
    # Rust returns 1 for focus/select and 3 for developer input tests.
    # Preserve OEM Home/Back on the ordinary path. Never change the primary
    # device, touch service or consumer controls.
    shr-int/lit8 v0, v0, 0x1
    if-eqz v0, :danpung_map_focus_only
    # shr-int/lit8 produces Integer even when the value is 1. Dalvik
    # requires a boolean-compatible constant for both OEM Z parameters.
    const/4 v0, 0x1
    move/16 v33, v0
    move/16 v34, v0
    :danpung_map_focus_only
    const/4 v0, 0x1
    move/16 v20, v0
    :danpung_map_keep_input
