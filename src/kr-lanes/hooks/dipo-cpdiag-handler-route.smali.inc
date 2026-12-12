    # Original controller result in v0; v1 is dead until the next switch arm.
    const/4 v1, 0x2

    const/4 v3, 0x3

    invoke-static {v1, v3, v0}, Lkr/danpung/DanpungCpInput;->presence(IILjava/lang/Object;)V

