    if-eqz p1, :danpung_cpdiag_guard1_done

    iget v3, p1, Landroid/os/Message;->what:I

    if-ne v3, v2, :danpung_cpdiag_guard1_done

    iget v3, p1, Landroid/os/Message;->arg1:I

    const/16 v1, 0x7a

    if-ne v3, v1, :danpung_cpdiag_guard1_restore

    const/4 v1, 0x1

    const/4 v3, 0x3

    invoke-static {v1, v3, v0}, Lkr/danpung/DanpungCpInput;->presence(IILjava/lang/Object;)V

    :danpung_cpdiag_guard1_restore
    const/4 v1, 0x0

    :danpung_cpdiag_guard1_done

