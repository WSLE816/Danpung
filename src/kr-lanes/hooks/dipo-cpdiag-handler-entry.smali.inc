    # Observe the route lane event before the original controller guards.
    # Message fields only; no additional OEM getter or callback is invoked.
    if-eqz p1, :danpung_cpdiag_handler_entry_done

    iget v0, p1, Landroid/os/Message;->what:I

    const/4 v1, 0x1

    if-ne v0, v1, :danpung_cpdiag_handler_entry_done

    iget v0, p1, Landroid/os/Message;->arg1:I

    const/16 v1, 0x7a

    if-ne v0, v1, :danpung_cpdiag_handler_entry_done

    iget-object v0, p1, Landroid/os/Message;->obj:Ljava/lang/Object;

    const/4 v2, 0x0

    if-eqz v0, :danpung_cpdiag_handler_object_done

    const/4 v2, 0x3

    :danpung_cpdiag_handler_object_done
    const/4 v0, 0x2

    const/4 v3, -0x1

    invoke-static {v0, v2, v3}, Lkr/danpung/DanpungCpInput;->receive(III)V

    :danpung_cpdiag_handler_entry_done

