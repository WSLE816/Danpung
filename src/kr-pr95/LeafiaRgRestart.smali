.class final Lcom/daudio/app/dipo/e/LeafiaRgRestart;
.super Ljava/lang/Object;

# interfaces
.implements Ljava/lang/Runnable;

# instance fields
.field private final owner:Lcom/daudio/app/dipo/e/b;

# direct methods
.method constructor <init>(Lcom/daudio/app/dipo/e/b;)V
    .registers 2

    invoke-direct {p0}, Ljava/lang/Object;-><init>()V

    iput-object p1, p0, Lcom/daudio/app/dipo/e/LeafiaRgRestart;->owner:Lcom/daudio/app/dipo/e/b;

    return-void
.end method

# virtual methods
.method public run()V
    .registers 2

    iget-object v0, p0, Lcom/daudio/app/dipo/e/LeafiaRgRestart;->owner:Lcom/daudio/app/dipo/e/b;

    invoke-virtual {v0}, Lcom/daudio/app/dipo/e/b;->leafiaRestartRouteGuidance()V

    return-void
.end method
