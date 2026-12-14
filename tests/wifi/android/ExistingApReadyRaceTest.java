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
        final java.util.List<Runnable> posted = new java.util.ArrayList<Runnable>();
        final CountDownLatch sampled = new CountDownLatch(1);
        final CountDownLatch published = new CountDownLatch(1);
        volatile Thread reader;
        volatile boolean pauseAfterFirstRead;
        volatile int readCount;
        volatile boolean timedOut;

        public long now() { return now; }
        public String discovery() {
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
        public ApLease fetch(int role) { return next; }
        public void post(Runnable r) { synchronized (posted) { posted.add(r); } }
        public void cancel() { }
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
        DanpungExistingAp.resetForTest();
        ExistingApClient.installForTest(rt, 1, null);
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
        DanpungExistingAp.resetForTest();
        DanpungExistingAp.useStockHooksForTest(
                FakePpHelper.class.getName(), FakeDipoBridge.class.getName(), Object.class);
        ExistingApClient.installForTest(rt, role, null);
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
        DanpungExistingAp.resetForTest();
        DanpungExistingAp.useStockHooksForTest(
                FakePpHelper.class.getName(), FakeDipoBridge.class.getName(), Object.class);
        ExistingApClient.installForTest(rt, role, null);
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
        DanpungExistingAp.resetForTest();
        DanpungExistingAp.useStockHooksForTest(
                FakePpHelper.class.getName(), FakeDipoBridge.class.getName(), Object.class);
        ExistingApClient.installForTest(rt4, 4, null);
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
        DanpungExistingAp.resetForTest();
        ExistingApClient.installForTest(rt3, 3, null);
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
        DanpungExistingAp.resetForTest();
        DanpungExistingAp.useStockHooksForTest(
                FakePpHelper.class.getName(), FakeDipoBridge.class.getName(), Object.class);
        ExistingApClient.installForTest(rt, role, null);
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
        DanpungExistingAp.resetForTest();
        DanpungExistingAp.useStockHooksForTest(
                FakePpHelper.class.getName(), FakeDipoBridge.class.getName(), Object.class);
        ExistingApClient.installForTest(rt, role, null);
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
        DanpungExistingAp.resetForTest();
        DanpungExistingAp.useStockHooksForTest(
                FakePpHelper.class.getName(), FakeDipoBridge.class.getName(), Object.class);
        ExistingApClient.installForTest(rt, role, null);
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
        DanpungExistingAp.resetForTest();
        DanpungExistingAp.useStockHooksForTest(
                FakePpHelper.class.getName(), FakeDipoBridge.class.getName(), Object.class);
        ExistingApClient.installForTest(rt, 4, null);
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
        DanpungExistingAp.resetForTest();
    }

    public static void runIap2FullQueueBoundedRetry() throws Exception {
        // 1. 100-slot ArrayBlockingQueue full at READY, drained immediately -> resumes message 12 once!
        {
            RaceRuntime rt = new RaceRuntime();
            BoundedQueueService owner = new BoundedQueueService();
            BoundedQueueService.mMsgQueue.clear();
            for (int i = 0; i < 100; i++) BoundedQueueService.mMsgQueue.add(new Object());
            rt.discovery = "1;6;1;1;0"; // STATE_EXTERNAL_PENDING
            rt.now = 10000L;
            DanpungExistingAp.resetForTest();
            ExistingApClient.installForTest(rt, 3, null);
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

        // 2. 100-slot queue still full on Attempt 1, drained ~100ms later -> Timer delayed retry resumes once!
        {
            RaceRuntime rt = new RaceRuntime();
            BoundedQueueService owner = new BoundedQueueService();
            BoundedQueueService.mMsgQueue.clear();
            for (int i = 0; i < 100; i++) BoundedQueueService.mMsgQueue.add(new Object());
            rt.discovery = "1;6;1;1;0";
            rt.now = 20000L;
            DanpungExistingAp.resetForTest();
            ExistingApClient.installForTest(rt, 3, null);
            attach(owner, 3);
            ExistingApClient.pollOnce();
            check("iap2-delayed-armed", DanpungExistingAp.iap2Send(owner));
            rt.setReady(1, 2, 20000L, 23000L);
            // Attempt 1 runs while queue is STILL full -> schedules bounded Timer retry (75 ms)
            rt.drain();
            check("iap2-delayed-still-full", BoundedQueueService.mMsgQueue.size() == 100);
            // Now drain queue and wait for bounded Timer retry to post Attempt 2
            BoundedQueueService.mMsgQueue.clear();
            long end = System.currentTimeMillis() + 1500L;
            while (System.currentTimeMillis() < end) {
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
            DanpungExistingAp.resetForTest();
            ExistingApClient.installForTest(rt, 3, null);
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
            DanpungExistingAp.resetForTest();
            ExistingApClient.installForTest(rt, 3, null);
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
        DanpungExistingAp.resetForTest();
    }

    public static void runAll() throws Exception {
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
        DanpungExistingAp.resetForTest();
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 2 && "role".equals(args[0])) {
            int role = Integer.parseInt(args[1]);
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
