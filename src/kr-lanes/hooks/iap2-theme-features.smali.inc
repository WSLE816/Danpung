    invoke-virtual {p0}, Lcom/tcc/iap2server/Iap2InitInformationMsg;->getWithCarplay()Z

    move-result v1

    if-eqz v1, :danpung_theme_features_done

    invoke-static {}, Lkr/danpung/DanpungThemeGate;->supported()Z

    move-result v1

    if-eqz v1, :danpung_theme_features_done

    const/16 v1, 0x50

    invoke-virtual {v0, v1}, Lcom/tcc/iap2/Iap2NotiMsg$Iap2ObjGroup;->addObject(I)V

    :danpung_theme_features_done

