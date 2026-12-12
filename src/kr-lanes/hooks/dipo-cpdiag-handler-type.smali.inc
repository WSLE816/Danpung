    # Reuse the original instanceof result; never inspect the callback object.
    # A failed instanceof alone does not distinguish absent from another type.
    const/4 v1, 0x3

    if-eqz v0, :danpung_cpdiag_handler_type_known

    const/4 v1, 0x1

    :danpung_cpdiag_handler_type_known
    const/4 v3, 0x2

    const/4 v2, 0x3

    invoke-static {v3, v1, v2}, Lkr/danpung/DanpungCpInput;->receive(III)V

    if-nez v0, :danpung_cpdiag_handler_type_done

    const/4 v1, 0x2

    invoke-static {v3, v1}, Lkr/danpung/DanpungCpInput;->stop(II)V

    :danpung_cpdiag_handler_type_done

