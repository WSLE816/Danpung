    # Saturated match count; v14 is unused by the pinned original method.
    const v7, 0xffff

    if-ge v14, v7, :danpung_cpdiag_match_done

    add-int/lit8 v14, v14, 0x1

    :danpung_cpdiag_match_done

