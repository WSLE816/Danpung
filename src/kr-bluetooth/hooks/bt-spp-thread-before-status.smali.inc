    # Danpung #4: start ConnectedThread (J.b) before broadcasting SPP status=2 (J.p)
    # so immediate GPM IbtcmSppOutPutStreamWrite sees a populated ld/le socket.
    invoke-virtual {p0, p2}, Lcom/broadcom/bt/service/btcmservice/J;->b(Landroid/bluetooth/BluetoothSocket;)V

    const/4 v0, 0x2

    invoke-direct {p0, p1, v0}, Lcom/broadcom/bt/service/btcmservice/J;->p(Landroid/bluetooth/BluetoothDevice;I)V

    const/4 v0, 0x1

    return v0

