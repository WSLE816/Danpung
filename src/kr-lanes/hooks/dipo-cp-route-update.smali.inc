    invoke-static {v1}, Lkr/danpung/DanpungCpRoute;->route(Ljava/lang/Object;)V

    invoke-static {p0, v0, v1, p1}, Lcom/ev6/cpwl/DanpungProjectionOwner;->routeInput(Landroid/os/Handler;Ljava/lang/Object;Ljava/lang/Object;Landroid/os/Message;)V

    invoke-static {v0, v1}, Lcom/ev6/cpwl/DanpungProjectionOwner;->routeApproved(Ljava/lang/Object;Ljava/lang/Object;)Z

    move-result v2

    if-nez v2, :danpung_cp_route_approved

    invoke-static {v0, v1}, Lcom/ev6/cpwl/DanpungProjectionOwner;->clearRouteMessageToken(Ljava/lang/Object;Ljava/lang/Object;)V

    return-void

    :danpung_cp_route_approved

