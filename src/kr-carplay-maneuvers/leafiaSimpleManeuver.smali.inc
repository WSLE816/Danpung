.method private static leafiaSimpleManeuver(ILcom/daudio/app/dipo/e/v;)I
    .registers 4

    # Keep every existing successful OEM mapping.
    if-nez p0, :return_original
    if-eqz p1, :return_original

    # DrivingSide.Right (0), SingleIntersection (0), no exit angle (0) only.
    invoke-static {p1}, Lcom/daudio/app/dipo/e/v;->b(Lcom/daudio/app/dipo/e/v;)I
    move-result v0
    if-nez v0, :return_original
    invoke-static {p1}, Lcom/daudio/app/dipo/e/v;->c(Lcom/daudio/app/dipo/e/v;)I
    move-result v0
    if-nez v0, :return_original
    invoke-static {p1}, Lcom/daudio/app/dipo/e/v;->d(Lcom/daudio/app/dipo/e/v;)I
    move-result v0
    if-nez v0, :return_original

    # Named iAP2 simple maneuver types; no synthetic angle or roundabout rule.
    invoke-static {p1}, Lcom/daudio/app/dipo/e/v;->a(Lcom/daudio/app/dipo/e/v;)I
    move-result v0
    sparse-switch v0, :simple_types

    :return_original
    return p0

    :left
    const/16 p0, 0x46
    return p0

    :right
    const/16 p0, 0x43
    return p0

    :slight_left
    const/16 p0, 0x47
    return p0

    :slight_right
    const/16 p0, 0x42
    return p0

    :simple_types
    .sparse-switch
        0x1 -> :left
        0x2 -> :right
        0x31 -> :slight_left
        0x32 -> :slight_right
    .end sparse-switch
.end method
