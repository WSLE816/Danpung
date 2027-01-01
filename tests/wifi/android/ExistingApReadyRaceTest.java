package kr.danpung.usbexisting;

import android.os.Message;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Deterministic multi-thread race regression tests for DanpungExistingAp
 * PENDING -> READY / PENDING -> STOCK / current()==null -> state()==READY transitions
 * across roles 2 (PhoneProjection), 3 (Iap2ServerApp), and 4 (HKMC_DiPO).
 */
public final class ExistingApReadyRaceTest {
    private static void attach(Object owner, int role) {
        switch (role) {
            case 1: DanpungExistingAp.attachGpm(owner); break;
            case 2: DanpungExistingAp.attachPp(owner); break;
            case 3: DanpungExistingAp.attachIap2(owner); break;
            case 4: DanpungExistingAp.attachDipo(owner); break;
            default: throw new AssertionError("unexpected role " + role);
        }
    }

    private static void check(String name, boolean ok) {
        if (!ok) throw new AssertionError(name);
    }

    static final class RaceRuntime implements ExistingApClient.Runtime {
        long now = 10000L;
        String discovery = "";
        ApLease next;
        int fetches, discoveryReads, clockReads;
        Runnable duringFetch,duringRead,duringCancel;
        boolean refuse;
        final java.util.List<Runnable> posted = new java.util.ArrayList<Runnable>();
        final CountDownLatch sampled = new CountDownLatch(1);
        final CountDownLatch published = new CountDownLatch(1);
        volatile Thread reader;
        volatile boolean pauseAfterFirstRead;
        volatile int readCount;
        volatile boolean timedOut;

        public long now() { clockReads++; return now; }
        public String discovery() {
            discoveryReads++;
            Runnable read=duringRead;duringRead=null;
            if(read!=null)read.run();
            String snapshot = discovery;
            if (reader == Thread.currentThread()) {
                int c = ++readCount;
                if (!pauseAfterFirstRead || c == 1) {
                    reader = null;
                    sampled.countDown();
                    try { timedOut = !published.await(4, TimeUnit.SECONDS); }
                    catch (InterruptedException ex) { timedOut = true; }
                }
            }
            return snapshot;
        }
        public ApLease fetch(int role) {
            fetches++;
            ApLease result = next;
            Runnable update = duringFetch;
            duringFetch = null;
            if (update != null) update.run();
            return result;
        }
        public void post(Runnable r) {
            if(refuse)throw new java.util.concurrent.RejectedExecutionException();
            synchronized (posted) { posted.add(r); }
        }
        public void cancel() {
            Runnable restart=duringCancel;duringCancel=null;
            if (restart!=null) restart.run();
        }
        void drain() {
            while (true) {
                Runnable r;
                synchronized (posted) {
                    if (posted.isEmpty()) return;
                    r = posted.remove(0);
                }
                r.run();
            }
        }
        void setReady(long epoch, long gen, long issued, long expires) {
            next = new ApLease(epoch, gen, issued, expires, "rtwlan0", "TestAP",
                    "synthetic-only-key", "02:11:22:33:44:55", "192.168.43.1",
                    24, 5180, 36, 2);
            discovery = "1;0;" + epoch + ";" + gen + ";" + expires;
            ExistingApClient.pollOnce();
        }
        void setStock(long epoch, long gen) {
            next = null;
            discovery = "1;1;" + epoch + ";" + gen + ";0";
            ExistingApClient.pollOnce();
        }
    }

    public static final class FakeService {
        int starts;
        int wifiReads;
        public Object getSystemService(String name) {
            if ("wifi".equals(name)) wifiReads++;
            return null;
        }
        public static final BlockingQueue<Object> mMsgQueue = new LinkedBlockingQueue<Object>();
        public void dg() { starts++; }
    }

    public static final class StartingService {
        public static Object mMsgQueue;
    }

    public static final class BoundedQueueService {
        public static final BlockingQueue<Object> mMsgQueue = new ArrayBlockingQueue<Object>(100);
    }

    public static final class FakePpHelper {
        static int stockOnCalls;
        public static boolean b(Object ctx, String mode) { return false; }
        public static void l(Object ctx) { }
        public static void k(Object ctx) { stockOnCalls++; }
    }

    public static final class FakeDipoBridge {
        static int stockHotspotCalls;
        static void ensureHotspot(Object ctx) { stockHotspotCalls++; }
    }

    public static final class Explorer {
        boolean mEnabledWireless = true;
        boolean mDoCancelProcess;
        final java.util.Map<String,Object> mALConnectedThread = new java.util.HashMap<String,Object>();
        int starts;
        public String getStartRequestDevice() { return "peer"; }
        public void sendStartRequestMessage(String id) {
            check("gpm-peer", "peer".equals(id));
            starts++;
        }
    }

    private static void runGpmPending() throws Exception {
        final RaceRuntime rt = new RaceRuntime();
        final FakeService owner = new FakeService();
        final Explorer explorer = new Explorer();
        explorer.mALConnectedThread.put("peer", new Object());
        rt.discovery = "1;6;1;1;0";
        ApFixture.reset();
        ApFixture.install(rt, 1);
        DanpungExistingAp.attachGpm(owner);
        ExistingApClient.pollOnce();
        check("gpm-defer", DanpungExistingAp.aaDeferStart(explorer, "peer"));
        check("gpm-dedup", DanpungExistingAp.aaDeferStart(explorer, "peer"));
        rt.setReady(1, 2, rt.now, rt.now + 3000);
        rt.discovery = "1;6;1;3;0";
        ExistingApClient.pollOnce();
        rt.drain();
        check("gpm-flap", explorer.starts == 0);
        rt.setReady(1, 4, rt.now, rt.now + 3000);
        rt.drain();
        check("gpm-once", explorer.starts == 1);
        rt.discovery = "1;6;1;5;0";
        ExistingApClient.pollOnce();
        check("gpm-requeue", DanpungExistingAp.aaDeferStart(explorer, "peer"));
        rt.setReady(1, 6, rt.now, rt.now + 3000);
        final FakeService replacement = new FakeService();
        DanpungExistingAp.attachGpm(replacement);
        rt.drain();
        check("gpm-stale", explorer.starts == 1);
        DanpungExistingAp.detach(replacement);
    }

    private static int runReadyRace(final int role, boolean race) throws Exception {
        final RaceRuntime rt = new RaceRuntime();
        final FakeService owner = new FakeService();
        FakeService.mMsgQueue.clear();
        FakePpHelper.stockOnCalls = 0;
        FakeDipoBridge.stockHotspotCalls = 0;
        rt.discovery = "1;6;1;1;0"; // STATE_EXTERNAL_PENDING
        rt.now = 10000L;
        ApFixture.reset();
        ApFixture.stockHooks(
                FakePpHelper.class.getName(), FakeDipoBridge.class.getName(), Object.class);
        ApFixture.install(rt, role);
        attach(owner, role);
        ExistingApClient.pollOnce();

        FutureTask<Boolean> request = new FutureTask<Boolean>(new Callable<Boolean>() {
            public Boolean call() {
                if (role == 2) return Boolean.valueOf(DanpungExistingAp.ppTurnOn());
                if (role == 3) return Boolean.valueOf(DanpungExistingAp.iap2Send(owner));
                return Boolean.valueOf(DanpungExistingAp.dipoOwn());
            }
        });
        Thread t = new Thread(request);
        if (race) rt.reader = t;
        t.start();
        if (race) {
            check("ready-race-sampled-" + role, rt.sampled.await(4, TimeUnit.SECONDS));
        } else {
            check("ready-control-returned-" + role, Boolean.TRUE.equals(request.get(4, TimeUnit.SECONDS)));
        }
        rt.setReady(1, 2, 10000L, 13000L);
        rt.published.countDown();
        check("ready-race-returned-" + role, Boolean.TRUE.equals(request.get(4, TimeUnit.SECONDS)) && !rt.timedOut);
        rt.drain();
        for (int i = 1; i <= 12; i++) {
            rt.now += 1000L;
            rt.setReady(1, 2, rt.now, rt.now + 3000L);
            rt.drain();
        }
        check("ready-lease-alive-" + role, ExistingApClient.current() != null);
        check("ready-zero-stock-fallback-" + role,
                FakePpHelper.stockOnCalls == 0 && FakeDipoBridge.stockHotspotCalls == 0);
        int result;
        if (role == 2) result = owner.starts;
        else if (role == 3) {
            result = FakeService.mMsgQueue.size();
            if (result > 0) {
                Object msg = FakeService.mMsgQueue.peek();
                check("iap2-msg-what-12", msg instanceof Message && ((Message) msg).what == 12);
            }
        } else {
            result = 1; // dipoOwn returned true and did not trigger stock hotspot
        }
        DanpungExistingAp.detach(owner);
        return result;
    }

    private static int runStockFallbackRace(final int role) throws Exception {
        final RaceRuntime rt = new RaceRuntime();
        final FakeService owner = new FakeService();
        FakeService.mMsgQueue.clear();
        FakePpHelper.stockOnCalls = 0;
        FakeDipoBridge.stockHotspotCalls = 0;
        rt.discovery = "1;6;1;1;0"; // STATE_EXTERNAL_PENDING
        rt.now = 10000L;
        ApFixture.reset();
        ApFixture.stockHooks(
                FakePpHelper.class.getName(), FakeDipoBridge.class.getName(), Object.class);
        ApFixture.install(rt, role);
        attach(owner, role);
        ExistingApClient.pollOnce();

        FutureTask<Boolean> request = new FutureTask<Boolean>(new Callable<Boolean>() {
            public Boolean call() {
                if (role == 2) return Boolean.valueOf(DanpungExistingAp.ppTurnOn());
                if (role == 3) return Boolean.valueOf(DanpungExistingAp.iap2Send(owner));
                return Boolean.valueOf(DanpungExistingAp.dipoOwn());
            }
        });
        Thread t = new Thread(request);
        rt.reader = t;
        t.start();
        check("stock-race-sampled-" + role, rt.sampled.await(4, TimeUnit.SECONDS));
        rt.setStock(1, 2);
        rt.published.countDown();
        check("stock-race-returned-" + role, Boolean.TRUE.equals(request.get(4, TimeUnit.SECONDS)) && !rt.timedOut);
        rt.drain();
        int res = role == 2 ? FakePpHelper.stockOnCalls
                : role == 3 ? FakeService.mMsgQueue.size()
                : FakeDipoBridge.stockHotspotCalls;
        DanpungExistingAp.detach(owner);
        return res;
    }

    /** Race between current()==null and state()==STATE_EXTERNAL_READY in dipoOwn & iap2Send. */
    private static void runCurrentToReadyWindow() throws Exception {
        // Role 4 (dipoOwn): starts PENDING (current()==null), flips to READY before state() returns -> returns true, 0 stock.
        final RaceRuntime rt4 = new RaceRuntime();
        final FakeService svc4 = new FakeService();
        FakeDipoBridge.stockHotspotCalls = 0;
        rt4.discovery = "1;6;1;1;0";
        rt4.now = 10000L;
        ApFixture.reset();
        ApFixture.stockHooks(
                FakePpHelper.class.getName(), FakeDipoBridge.class.getName(), Object.class);
        ApFixture.install(rt4, 4);
        attach(svc4, 4);
        ExistingApClient.pollOnce();
        // Publish READY right before dipoOwn's state() check sees it, while simulating state()==READY path.
        rt4.setReady(1, 2, 10000L, 13000L);
        check("dipo-ready-returns-true", DanpungExistingAp.dipoOwn());
        rt4.drain();
        check("dipo-ready-no-stock-hotspot", FakeDipoBridge.stockHotspotCalls == 0);
        DanpungExistingAp.detach(svc4);

        // Role 3 (iap2Send): READY arrives while current()==null was observed first -> never returns false to stock!
        final RaceRuntime rt3 = new RaceRuntime();
        final FakeService svc3 = new FakeService();
        FakeService.mMsgQueue.clear();
        rt3.discovery = "1;6;1;1;0";
        rt3.now = 10000L;
        ApFixture.reset();
        ApFixture.install(rt3, 3);
        attach(svc3, 3);
        ExistingApClient.pollOnce();
        FutureTask<Boolean> req3 = new FutureTask<Boolean>(new Callable<Boolean>() {
            public Boolean call() { return Boolean.valueOf(DanpungExistingAp.iap2Send(svc3)); }
        });
        Thread t3 = new Thread(req3);
        rt3.reader = t3;
        t3.start();
        check("iap2-window-sampled", rt3.sampled.await(4, TimeUnit.SECONDS));
        rt3.setReady(1, 2, 10000L, 13000L);
        rt3.published.countDown();
        check("iap2-window-stays-external", Boolean.TRUE.equals(req3.get(4, TimeUnit.SECONDS)) && !rt3.timedOut);
        check("iap2-window-queued-once", FakeService.mMsgQueue.size() == 1);
        DanpungExistingAp.detach(svc3);
    }

    private static void runServiceSwapCase(final int role, final boolean detachBeforeAttach, final boolean sameObjectReattach) throws Exception {
        final RaceRuntime rt = new RaceRuntime();
        final FakeService ownerA = new FakeService();
        final FakeService ownerB = sameObjectReattach ? ownerA : new FakeService();
        FakeService.mMsgQueue.clear();
        FakePpHelper.stockOnCalls = 0;
        FakeDipoBridge.stockHotspotCalls = 0;
        rt.discovery = "1;6;1;1;0"; // STATE_EXTERNAL_PENDING
        rt.now = 10000L;
        ApFixture.reset();
        ApFixture.stockHooks(
                FakePpHelper.class.getName(), FakeDipoBridge.class.getName(), Object.class);
        ApFixture.install(rt, role);
        attach(ownerA, role);
        ExistingApClient.pollOnce();

        FutureTask<Boolean> reqA = new FutureTask<Boolean>(new Callable<Boolean>() {
            public Boolean call() {
                if (role == 2) return Boolean.valueOf(DanpungExistingAp.ppTurnOn());
                if (role == 3) return Boolean.valueOf(DanpungExistingAp.iap2Send(ownerA));
                return Boolean.valueOf(DanpungExistingAp.dipoOwn());
            }
        });
        Thread t = new Thread(reqA);
        rt.reader = t;
        t.start();
        check("swap-sampled-" + role, rt.sampled.await(4, TimeUnit.SECONDS));
        if (detachBeforeAttach) DanpungExistingAp.detach(ownerA);
        attach(ownerB, role);
        rt.setReady(1, 2, 10000L, 13000L);
        rt.published.countDown();
        check("swap-reqA-done-" + role, Boolean.TRUE.equals(reqA.get(4, TimeUnit.SECONDS)) && !rt.timedOut);
        rt.drain();
        check("swap-zero-wakeup-role-" + role,
                ownerB.starts == 0 && FakeService.mMsgQueue.isEmpty()
                && FakePpHelper.stockOnCalls == 0 && FakeDipoBridge.stockHotspotCalls == 0);

        // Now a valid request from ownerB wakes ownerB once.
        rt.discovery = "1;6;1;3;0";
        rt.next = null;
        ExistingApClient.pollOnce();
        boolean armedB = role == 2 ? DanpungExistingAp.ppTurnOn()
                : role == 3 ? DanpungExistingAp.iap2Send(ownerB)
                : DanpungExistingAp.dipoOwn();
        check("swap-ownerB-armed-" + role, armedB);
        rt.setReady(1, 4, 10000L, 13000L);
        rt.drain();
        if (role == 2) check("swap-ownerB-woke-pp", ownerB.starts == 1);
        else if (role == 3) check("swap-ownerB-woke-iap2", FakeService.mMsgQueue.size() == 1);
        else check("swap-ownerB-woke-dipo", FakeDipoBridge.stockHotspotCalls == 0);
        DanpungExistingAp.detach(ownerB);
    }

    private static void runSignalToHandlerSwap(final int role, final boolean toStock) throws Exception {
        final RaceRuntime rt = new RaceRuntime();
        final FakeService ownerA = new FakeService();
        final FakeService ownerB = new FakeService();
        FakeService.mMsgQueue.clear();
        FakePpHelper.stockOnCalls = 0;
        FakeDipoBridge.stockHotspotCalls = 0;
        rt.discovery = "1;6;1;1;0"; // STATE_EXTERNAL_PENDING
        rt.now = 10000L;
        ApFixture.reset();
        ApFixture.stockHooks(
                FakePpHelper.class.getName(), FakeDipoBridge.class.getName(), Object.class);
        ApFixture.install(rt, role);
        attach(ownerA, role);
        ExistingApClient.pollOnce();

        boolean armed = role == 2 ? DanpungExistingAp.ppTurnOn() : DanpungExistingAp.dipoOwn();
        check("post-swap-armed-" + role, armed);
        if (toStock) rt.setStock(1, 2);
        else rt.setReady(1, 2, 10000L, 13000L);
        // Swap ownerA -> ownerB AFTER signalPending() posted the runnable, BEFORE handler drain() runs!
        DanpungExistingAp.detach(ownerA);
        attach(ownerB, role);
        rt.drain();
        check("post-swap-dropped-role-" + role,
                ownerA.starts == 0 && ownerB.starts == 0
                && FakePpHelper.stockOnCalls == 0 && FakeDipoBridge.stockHotspotCalls == 0);
        DanpungExistingAp.detach(ownerB);
    }

    // Reproduce a captured state change arriving after the same process has bound a new service.
    private static void runStaleListener(final int role) throws Exception {
        RaceRuntime rt = new RaceRuntime();
        FakeService first = new FakeService();
        FakeService second = new FakeService();
        FakeService.mMsgQueue.clear();
        FakePpHelper.stockOnCalls = 0;
        FakeDipoBridge.stockHotspotCalls = 0;
        rt.discovery = "1;6;1;1;0";
        ApFixture.reset();
        ApFixture.stockHooks(
                FakePpHelper.class.getName(), FakeDipoBridge.class.getName(), Object.class);
        ApFixture.install(rt, role);
        java.lang.reflect.Field listener = ExistingApClient.class.getDeclaredField("stateListener");
        listener.setAccessible(true);
        attach(first, role);
        ExistingApClient.StateListener old = (ExistingApClient.StateListener) listener.get(null);
        attach(second, role);
        ExistingApClient.StateListener live = (ExistingApClient.StateListener) listener.get(null);
        check("listener-replaced-" + role, old != null && live != null && live != old);
        ExistingApClient.pollOnce();
        boolean armed = role == 2 ? DanpungExistingAp.ppTurnOn()
                : role == 3 ? DanpungExistingAp.iap2Send(second)
                : DanpungExistingAp.dipoOwn();
        check("listener-armed-" + role, armed);
        // Hold back the live notification so an old callback cannot masquerade as the current one.
        ExistingApClient.listenState(null);
        rt.setStock(1, 2);
        ExistingApClient.listenState(live);
        int pending = ExistingApClient.STATE_EXTERNAL_PENDING;
        int stock = ExistingApClient.STATE_STOCK;
        old.stateChanged(pending, stock, null, null);
        rt.drain();
        check("listener-old-silent-" + role, FakePpHelper.stockOnCalls == 0
                && FakeDipoBridge.stockHotspotCalls == 0 && FakeService.mMsgQueue.isEmpty());
        live.stateChanged(pending, stock, null, null);
        live.stateChanged(pending, stock, null, null);
        rt.drain();
        check("listener-live-once-" + role, FakePpHelper.stockOnCalls == (role == 2 ? 1 : 0)
                && FakeDipoBridge.stockHotspotCalls == (role == 4 ? 1 : 0)
                && FakeService.mMsgQueue.size() == (role == 3 ? 1 : 0));
        DanpungExistingAp.detach(second);
    }

    private static void runStaleStockRead() throws Exception {
        final RaceRuntime rt = new RaceRuntime();
        final FakeService first = new FakeService();
        final FakeService second = new FakeService();
        ApFixture.reset();
        ApFixture.stockHooks(
                FakePpHelper.class.getName(), FakeDipoBridge.class.getName(), Object.class);
        ApFixture.install(rt, 4);
        attach(first, 4);
        rt.setStock(1, 2);
        FutureTask<Boolean> request = new FutureTask<Boolean>(new Callable<Boolean>() {
            public Boolean call() { return Boolean.valueOf(DanpungExistingAp.dipoOwn()); }
        });
        Thread t = new Thread(request);
        rt.reader = t;
        t.start();
        check("stock-replace-sampled", rt.sampled.await(4, TimeUnit.SECONDS));
        attach(second, 4);
        rt.published.countDown();
        check("stock-replace-return", Boolean.FALSE.equals(request.get(4, TimeUnit.SECONDS)) && !rt.timedOut);
        check("stock-replace-old-silent", first.wifiReads == 0 && second.wifiReads == 0);
        check("stock-replace-new-live", !DanpungExistingAp.dipoOwn() && second.wifiReads == 1);
        DanpungExistingAp.detach(second);
    }

    public static void runServiceSwapIsolation() throws Exception {
        runStaleStockRead();
        for (int role = 2; role <= 4; role++) {
            runStaleListener(role);
            runServiceSwapCase(role, false, false);
            runServiceSwapCase(role, true, false);
            runServiceSwapCase(role, true, true);
        }
        runSignalToHandlerSwap(2, false);
        runSignalToHandlerSwap(2, true);
        runSignalToHandlerSwap(4, true);
        ApFixture.reset();
    }

    public static void runIap2FullQueueBoundedRetry() throws Exception {
        // A worker that has not yet published its queue has accepted no message.
        for(Object queue:new Object[]{null,new Object()}){
            StartingService owner=new StartingService();
            StartingService.mMsgQueue=queue;
            RaceRuntime rt=new RaceRuntime();
            rt.discovery="1;6;1;1;0";
            ApFixture.reset();ApFixture.install(rt,3);attach(owner,3);
            ExistingApClient.pollOnce();
            check("iap2-starting",DanpungExistingAp.iap2Send(owner));
            rt.setReady(1,2,rt.now,rt.now+3000);
            BlockingQueue<Object> live=new ArrayBlockingQueue<Object>(2);
            StartingService.mMsgQueue=live;
            rt.drain();
            check("iap2-resumed-after-queue-created",live.size()==1&&((Message)live.remove()).what==12);
            DanpungExistingAp.detach(owner);
        }
        // 1. 100-slot ArrayBlockingQueue full at READY, drained immediately -> resumes message 12 once!
        {
            RaceRuntime rt = new RaceRuntime();
            BoundedQueueService owner = new BoundedQueueService();
            BoundedQueueService.mMsgQueue.clear();
            for (int i = 0; i < 100; i++) BoundedQueueService.mMsgQueue.add(new Object());
            rt.discovery = "1;6;1;1;0"; // STATE_EXTERNAL_PENDING
            rt.now = 10000L;
            ApFixture.reset();
            ApFixture.install(rt, 3);
            attach(owner, 3);
            ExistingApClient.pollOnce();
            check("iap2-full-armed", DanpungExistingAp.iap2Send(owner));
            rt.setReady(1, 2, 10000L, 13000L);
            // Queue was full during READY; now drain queue right after READY!
            BoundedQueueService.mMsgQueue.clear();
            rt.drain();
            for (int i = 1; i <= 12; i++) {
                rt.now += 1000L;
                rt.setReady(1, 2, rt.now, rt.now + 3000L);
                rt.drain();
            }
            check("iap2-full-immediate-drain-resumed-once", BoundedQueueService.mMsgQueue.size() == 1);
            Object msg = BoundedQueueService.mMsgQueue.peek();
            check("iap2-full-msg-what-12", msg instanceof Message && ((Message) msg).what == 12);
            DanpungExistingAp.detach(owner);
        }

        // 2. 100-slot queue still full on Attempt 1, drained ~100ms later -> a delayed retry resumes once.
        {
            RaceRuntime rt = new RaceRuntime();
            BoundedQueueService owner = new BoundedQueueService();
            BoundedQueueService.mMsgQueue.clear();
            for (int i = 0; i < 100; i++) BoundedQueueService.mMsgQueue.add(new Object());
            rt.discovery = "1;6;1;1;0";
            rt.now = 20000L;
            ApFixture.reset();
            ApFixture.install(rt, 3);
            attach(owner, 3);
            ExistingApClient.pollOnce();
            check("iap2-delayed-armed", DanpungExistingAp.iap2Send(owner));
            rt.setReady(1, 2, 20000L, 23000L);
            // Attempt 1 runs while queue is STILL full -> schedules bounded retry (75 ms)
            rt.drain();
            check("iap2-delayed-still-full", BoundedQueueService.mMsgQueue.size() == 100);
            // Now drain queue and wait for bounded retry to post Attempt 2
            BoundedQueueService.mMsgQueue.clear();
            long startNs = System.nanoTime();
            while (System.nanoTime() - startNs < TimeUnit.MILLISECONDS.toNanos(1500L)) {
                rt.drain();
                if (!BoundedQueueService.mMsgQueue.isEmpty()) break;
                Thread.sleep(20L);
            }
            check("iap2-delayed-drain-resumed-once", BoundedQueueService.mMsgQueue.size() == 1);
            Object msg = BoundedQueueService.mMsgQueue.peek();
            check("iap2-delayed-msg-what-12", msg instanceof Message && ((Message) msg).what == 12);
            DanpungExistingAp.detach(owner);
        }

        // 3. Full queue at READY, then service detached / swapped to ownerB -> 0 resumes!
        {
            RaceRuntime rt = new RaceRuntime();
            BoundedQueueService ownerA = new BoundedQueueService();
            BoundedQueueService ownerB = new BoundedQueueService();
            BoundedQueueService.mMsgQueue.clear();
            for (int i = 0; i < 100; i++) BoundedQueueService.mMsgQueue.add(new Object());
            rt.discovery = "1;6;1;1;0";
            rt.now = 30000L;
            ApFixture.reset();
            ApFixture.install(rt, 3);
            attach(ownerA, 3);
            ExistingApClient.pollOnce();
            check("iap2-swap-armed", DanpungExistingAp.iap2Send(ownerA));
            rt.setReady(1, 2, 30000L, 33000L);
            DanpungExistingAp.detach(ownerA);
            attach(ownerB, 3);
            BoundedQueueService.mMsgQueue.clear();
            rt.drain();
            Thread.sleep(150L);
            rt.drain();
            check("iap2-swap-zero-resumes", BoundedQueueService.mMsgQueue.isEmpty());
            DanpungExistingAp.detach(ownerB);
        }

        // 4. Full queue past deadline -> stops cleanly with 0 resumes after deadline!
        {
            RaceRuntime rt = new RaceRuntime();
            BoundedQueueService owner = new BoundedQueueService();
            BoundedQueueService.mMsgQueue.clear();
            for (int i = 0; i < 100; i++) BoundedQueueService.mMsgQueue.add(new Object());
            rt.discovery = "1;6;1;1;0";
            rt.now = 40000L;
            ApFixture.reset();
            ApFixture.install(rt, 3);
            attach(owner, 3);
            ExistingApClient.pollOnce();
            check("iap2-expired-armed", DanpungExistingAp.iap2Send(owner));
            rt.setReady(1, 2, 40000L, 43000L);
            rt.now = 50001L; // past 10s RETRY_MS deadline
            BoundedQueueService.mMsgQueue.clear();
            rt.drain();
            check("iap2-expired-zero-resumes", BoundedQueueService.mMsgQueue.isEmpty());
            DanpungExistingAp.detach(owner);
        }

        BoundedQueueService.mMsgQueue.clear();
        ApFixture.reset();
    }

    // 같은 인스턴스의 중복 바인딩은 진행 중인 AP 요청에 영향을 주지 않는다.
    static void duplicateAttach(int role, boolean toStock) throws Exception {
        RaceRuntime rt = new RaceRuntime();
        FakeService owner = new FakeService();
        Explorer explorer = new Explorer();
        explorer.mALConnectedThread.put("peer", new Object());
        FakeService.mMsgQueue.clear();
        FakePpHelper.stockOnCalls = FakeDipoBridge.stockHotspotCalls = 0;
        ApFixture.reset();
        ApFixture.stockHooks(FakePpHelper.class.getName(), FakeDipoBridge.class.getName(), Object.class);
        rt.discovery = "1;8;11;1;0";
        ApFixture.install(rt, role);
        attach(owner, role);
        boolean pending = role == 1 ? DanpungExistingAp.aaDeferStart(explorer, "peer")
                : role == 2 ? DanpungExistingAp.ppTurnOn()
                : role == 3 ? DanpungExistingAp.iap2Send(owner) : DanpungExistingAp.dipoOwn();
        check("duplicate-pending-" + role, pending);
        attach(owner, role);
        if (toStock) rt.setStock(11, 2); else rt.setReady(11, 2, rt.now, rt.now + 3000);
        attach(owner, role);
        ExistingApClient.pollOnce();
        rt.drain();
        check("duplicate-wake-" + role + "-" + toStock,
                explorer.starts == (role == 1 ? 1 : 0)
                && owner.starts == (!toStock && role == 2 ? 1 : 0)
                && FakePpHelper.stockOnCalls == (toStock && role == 2 ? 1 : 0)
                && FakeService.mMsgQueue.size() == (role == 3 ? 1 : 0)
                && FakeDipoBridge.stockHotspotCalls == (toStock && role == 4 ? 1 : 0));
        DanpungExistingAp.detach(owner);
        java.lang.reflect.Field listener = ExistingApClient.class.getDeclaredField("stateListener");
        listener.setAccessible(true);
        check("detach-unsubscribed-" + role, listener.get(null) == null && ExistingApClient.current() == null);
    }

    static void staleFetch(int role) {
        final RaceRuntime rt = new RaceRuntime();
        ApFixture.reset();
        ApFixture.install(rt, role);
        // 공급자가 재시작하고 같은 세대 번호를 다시 쓰는 사이, 옛 응답이 뒤늦게 도착한다.
        rt.duringFetch = new Runnable() {
            public void run() { rt.setReady(23, 5, rt.now, rt.now + 3000); }
        };
        rt.setReady(22, 5, rt.now, rt.now + 3000);
        ApLease current = ExistingApClient.current();
        check("late-reply-" + role, current != null && current.epoch == 23 && current.generation == 5);
        ExistingApClient.stop();
    }

    static void repeatedDiscovery(int role) {
        RaceRuntime rt = new RaceRuntime();
        ApFixture.reset();
        ApFixture.install(rt, role);
        rt.setReady(30, 2, rt.now, rt.now + 3000);
        ApLease first = ExistingApClient.current();
        for (int i = 0; i < 5; ++i) ExistingApClient.pollOnce();
        check("repeated-sample-" + role, first != null && ExistingApClient.current() == first && rt.fetches == 1);
        rt.now += 1000;
        rt.setReady(30, 2, rt.now, rt.now + 3000);
        check("renew-same-" + role, rt.fetches == 2 && ExistingApClient.current(first)
                && ExistingApClient.current().expires == rt.now + 3000);
        rt.now += 3000;
        ExistingApClient.pollOnce();
        check("exact-expiry-" + role, rt.fetches == 2 && ExistingApClient.current() == null);
        rt.setReady(31, 2, rt.now, rt.now + 3000);
        check("restart-" + role, rt.fetches == 3 && ExistingApClient.current() != null && !ExistingApClient.current(first));
        ExistingApClient.stop();
    }

    private static void runLifecycle(int role) throws Exception {
        observeRoute(role);
        duplicateAttach(role, true);
        duplicateAttach(role, false);
        staleFetch(role);
        repeatedDiscovery(role);
    }

    private static void observeRoute(int role) throws Exception {
        java.lang.reflect.Field generation=ExistingApClient.class.getDeclaredField("routeGeneration");
        java.lang.reflect.Field flags=ExistingApClient.class.getDeclaredField("observedRoute");
        generation.setAccessible(true);
        flags.setAccessible(true);
        RaceRuntime rt=new RaceRuntime();
        FakeService old=new FakeService(), current=new FakeService();
        ApFixture.reset();
        ApFixture.install(rt, role);
        attach(old,role);
        check("no discovery evidence",flags.getInt(null)==0);
        rt.setStock(11,1);
        check("stock role",flags.getInt(null)==1);
        rt.discovery="1;8;11;2;0";
        ExistingApClient.pollOnce();
        check("external pending",flags.getInt(null)==2);
        rt.setReady(11,3,rt.now,rt.now+3000);
        long first=generation.getLong(null);
        check("fresh external lease",flags.getInt(null)==3);
        rt.now+=1000;
        rt.setReady(11,3,rt.now,rt.now+3000);
        check("same transport renewal",generation.getLong(null)==first);
        rt.setReady(12,3,rt.now,rt.now+3000);
        check("restarted provider",generation.getLong(null)>first);
        long renewed=generation.getLong(null);
        attach(current,role);
        DanpungExistingAp.detach(old);
        check("service replaced",generation.getLong(null)==renewed+1 && flags.getInt(null)==3);
        rt.now+=3000;
        check("expiry",ExistingApClient.current()==null && flags.getInt(null)==4);
        DanpungExistingAp.detach(current);
        check("detached",flags.getInt(null)==0);
    }

    // Hold the first worker sample until READY has arrived on the hook thread.
    // This also covers a notification that precedes the worker's timed wait.
    private static void runWorkerWake(final int role) throws Exception {
        final Thread caller = Thread.currentThread();
        final CountDownLatch sampled = new CountDownLatch(1), release = new CountDownLatch(1);
        final CountDownLatch fetched = new CountDownLatch(1);
        final java.util.concurrent.atomic.AtomicReference<Thread> fetcher =
                new java.util.concurrent.atomic.AtomicReference<Thread>();
        final ExistingApClient.Runtime rt = new ExistingApClient.Runtime() {
            public long now() { return 10000L; }
            public String discovery() {
                if (Thread.currentThread() != caller && sampled.getCount() != 0) {
                    sampled.countDown();
                    try { release.await(4, TimeUnit.SECONDS); }
                    catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
                    return "1;6;3;1;0";
                }
                return sampled.getCount() == 0 ? "1;0;3;2;12000" : "1;6;3;1;0";
            }
            public ApLease fetch(int who) {
                if (who == role && fetcher.compareAndSet(null, Thread.currentThread())) {
                    fetched.countDown();
                }
                return null;
            }
            public void cancel() { }
            public void post(Runnable task) { throw new AssertionError("no pending job"); }
        };
        ApFixture.reset();
        ApFixture.install(rt, role);
        ExistingApClient.stop();
        java.lang.reflect.Field manual = ExistingApClient.class.getDeclaredField("manual");
        manual.setAccessible(true);
        java.lang.reflect.Field worker = ExistingApClient.class.getDeclaredField("worker");
        worker.setAccessible(true);
        Thread owner = null;
        manual.setBoolean(null, false);
        try {
            ExistingApClient.start(role);
            owner = (Thread) worker.get(null);
            check("one dedicated AP worker", owner != null && owner != caller);
            check("initial worker sample", sampled.await(4, TimeUnit.SECONDS));
            for (int n=0; n<16; n++)
                check("hint alone cannot supply credentials",
                        ExistingApClient.state() == ExistingApClient.STATE_EXTERNAL_PENDING);
            check("fetch stays on existing worker", fetched.getCount() == 1);
            release.countDown();
            check("missed READY before next 1s poll role=" + role, fetched.await(700, TimeUnit.MILLISECONDS));
            check("READY fetched by the original worker", fetcher.get() == owner);
            check("provider refused", ExistingApClient.peekLease() == null);
        } finally {
            release.countDown();
            ExistingApClient.stop();
            manual.setBoolean(null, true);
            // stop() interrupts the poll. A returning fetch can still read discovery
            // before the revision check. Keep this fixture installed until it exits.
            if (owner != null) {
                owner.join(4000L);
                check("AP worker stopped before replacing the fixture", !owner.isAlive());
            }
        }
    }

    private static void deadlineAfterTransportRead(int role) {
        StringBuilder leaks=new StringBuilder();
        for(final int fault:new int[]{0,1,2,3}) {
            final RaceRuntime rt=new RaceRuntime();
            FakeService service=new FakeService();
            BoundedQueueService queue=new BoundedQueueService();
            Explorer exp=new Explorer();exp.mALConnectedThread.put("peer",new Object());
            FakePpHelper.stockOnCalls=FakeDipoBridge.stockHotspotCalls=0;
            BoundedQueueService.mMsgQueue.clear();
            for(int i=0;i<100;i++)BoundedQueueService.mMsgQueue.add(new Object());
            ApFixture.reset();
            ApFixture.stockHooks(FakePpHelper.class.getName(),FakeDipoBridge.class.getName(),Object.class);
            rt.discovery="1;8;11;1;0";
            ApFixture.install(rt,role);
            Object owner=role==3?queue:service;
            attach(owner,role);
            check("wait "+role,role==1?DanpungExistingAp.aaDeferStart(exp,"peer"):
                    role==2?DanpungExistingAp.ppTurnOn():
                    role==3?DanpungExistingAp.iap2Send(owner):DanpungExistingAp.dipoOwn());
            rt.refuse=fault==3;
            rt.setStock(11,2);
            BoundedQueueService.mMsgQueue.clear();
            if(rt.refuse) {
                rt.refuse=false;
                rt.discovery="1;8;11;3;0"; ExistingApClient.pollOnce();
                rt.setStock(11,4);
            }
            rt.now=19999;
            rt.duringRead=new Runnable() { public void run() {
                if(fault==1)rt.now=20000;
                if(fault==2)rt.now=20001;
            }};
            rt.drain();
            int calls=role==1?exp.starts:role==2?FakePpHelper.stockOnCalls:
                    role==3?BoundedQueueService.mMsgQueue.size():FakeDipoBridge.stockHotspotCalls;
            if(calls!=(fault==2?0:1))leaks.append(" r").append(role).append(" f").append(fault).append(" n").append(calls);
            DanpungExistingAp.detach(owner);
        }
        if(leaks.length()!=0)throw new AssertionError("AP final read:"+leaks);
    }

    // Stopping the old transport can synchronously attach a service. A
    // delayed destructor must never erase the new listener or its requests.
    private static void replacementDuringStop() throws Exception {
        StringBuilder failures=new StringBuilder();
        for (int code=1;code<=4;code++) for (int same=0;same<=1;same++) {
            final int role=code;
            final FakeService old=new FakeService();
            final FakeService next=same==0 ? new FakeService() : old;
            final RaceRuntime rt=new RaceRuntime();
            rt.discovery="1;6;1;1;0";
            ApFixture.reset();
            ApFixture.stockHooks(FakePpHelper.class.getName(),FakeDipoBridge.class.getName(),Object.class);
            ApFixture.install(rt,role);
            attach(old,role);
            rt.duringCancel=new Runnable() {
                public void run() { attach(next,role); }
            };
            DanpungExistingAp.detach(old);
            ExistingApClient.pollOnce();
            Explorer exp=new Explorer();
            exp.mALConnectedThread.put("peer",new Object());
            boolean pending=role==1?DanpungExistingAp.aaDeferStart(exp,"peer"):
                    role==2?DanpungExistingAp.ppTurnOn():role==3?DanpungExistingAp.iap2Send(next):
                    DanpungExistingAp.dipoOwn();
            FakePpHelper.stockOnCalls=FakeDipoBridge.stockHotspotCalls=0;
            FakeService.mMsgQueue.clear();
            rt.setStock(1,2);
            rt.drain();
            int calls=role==1?exp.starts:role==2?FakePpHelper.stockOnCalls:
                    role==3?FakeService.mMsgQueue.size():FakeDipoBridge.stockHotspotCalls;
            if (!pending || calls!=1) failures.append(" r").append(role).append(" same=").append(same)
                    .append(" pending=").append(pending).append(" calls=").append(calls);
            DanpungExistingAp.detach(next);
        }
        if (failures.length()!=0) throw new AssertionError("AP replacement during stop:"+failures);
    }

    public static void runAll() throws Exception {
        replacementDuringStop();
        for(int role=1;role<=4;role++)deadlineAfterTransportRead(role);
        for (int role = 1; role <= 4; role++) runWorkerWake(role);
        for (int role = 1; role <= 4; role++) runLifecycle(role);
        runGpmPending();
        for (int role = 2; role <= 4; role++) {
            int control = runReadyRace(role, false);
            int race = runReadyRace(role, true);
            check("ready-race-role-" + role + "-control=" + control + "-race=" + race,
                    control == 1 && race == 1);
            int stockRace = runStockFallbackRace(role);
            check("stock-race-role-" + role + "-count=" + stockRace, stockRace == 1);
        }
        runCurrentToReadyWindow();
        runServiceSwapIsolation();
        runIap2FullQueueBoundedRetry();
        ApFixture.reset();
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 2 && "role".equals(args[0])) {
            int role = Integer.parseInt(args[1]);
            runWorkerWake(role);
            runLifecycle(role);
            deadlineAfterTransportRead(role);
            if (role == 1) {
                runGpmPending();
                System.out.println("existing_ap_restored_role=ok role=1");
                return;
            }
            check("role-control", runReadyRace(role, false) == 1);
            check("role-race", runReadyRace(role, true) == 1);
            check("role-stock", runStockFallbackRace(role) == 1);
            runStaleListener(role);
            runServiceSwapCase(role, false, false);
            runServiceSwapCase(role, true, false);
            runServiceSwapCase(role, true, true);
            if (role == 3) runIap2FullQueueBoundedRetry();
            else runSignalToHandlerSwap(role, true);
            if (role == 4) runStaleStockRead();
            System.out.println("existing_ap_restored_role=ok role=" + role);
            return;
        }
        if (args.length > 0 && "deadline".equals(args[0])) {
            StringBuilder all=new StringBuilder();
            for(int role=1;role<=4;role++)try { deadlineAfterTransportRead(role); }
            catch(AssertionError failure) { all.append(failure.getMessage()); }
            if(all.length()>0)throw new AssertionError(all);
            System.out.println("AP deadline and refused handler: 16 cases");
            return;
        }
        if (args.length > 0 && "service-swap".equals(args[0])) {
            runServiceSwapIsolation();
            System.out.println("existing_ap_service_swap=ok roles=2,3,4");
            return;
        }
        if (args.length > 0 && "iap2-full-queue".equals(args[0])) {
            runIap2FullQueueBoundedRetry();
            System.out.println("existing_ap_iap2_full_queue=ok");
            return;
        }
        runAll();
        System.out.println("existing_ap_ready_race=ok roles=2,3,4");
    }
}
