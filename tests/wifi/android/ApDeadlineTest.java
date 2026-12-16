// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.usbexisting;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Exercise the same deadline factory used by the socket guard and both retry paths. */
public final class ApDeadlineTest {
    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    public static void main(String[] args) throws Exception {
        final ScheduledThreadPoolExecutor retries = ExistingApClient.deadlines("retry");
        final ScheduledThreadPoolExecutor socket = ExistingApClient.deadlines("socket");
        final CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        final AtomicReference<Thread> first = new AtomicReference<Thread>();
        final AtomicInteger unexpected = new AtomicInteger();
        final Runnable stale = new Runnable() {
            public void run() { unexpected.incrementAndGet(); }
        };
        try {
            check(retries.allowsCoreThreadTimeOut() && retries.getKeepAliveTime(TimeUnit.MILLISECONDS) > 750L,
                    "idle policy");
            check(!retries.getExecuteExistingDelayedTasksAfterShutdownPolicy(), "queued work on detach");
            ScheduledFuture<?> busy = retries.schedule(new Runnable() {
                public void run() {
                    first.set(Thread.currentThread());
                    entered.countDown();
                    try {
                        if (!release.await(5L, TimeUnit.SECONDS)) unexpected.incrementAndGet();
                    } catch (InterruptedException early) { unexpected.incrementAndGet(); }
                }
            }, 0, TimeUnit.MILLISECONDS);
            check(entered.await(3L, TimeUnit.SECONDS), "retry not running");
            check(first.get().isDaemon() && "retry".equals(first.get().getName()), "retry thread");
            final AtomicReference<Thread> watchdog = new AtomicReference<Thread>();
            ScheduledFuture<?> timeout = socket.schedule(new Runnable() {
                public void run() { watchdog.set(Thread.currentThread()); }
            }, 20L, TimeUnit.MILLISECONDS);
            timeout.get(3L, TimeUnit.SECONDS);
            check(watchdog.get().isDaemon() && "socket".equals(watchdog.get().getName())
                    && watchdog.get() != first.get(), "socket deadline blocked by retry");
            ScheduledFuture<?> pending = retries.schedule(stale, 10L, TimeUnit.SECONDS);
            retries.shutdown();
            check(pending.isCancelled(), "detach did not cancel pending retry");
            release.countDown();
            busy.get(3L, TimeUnit.SECONDS);
            check(retries.awaitTermination(3L, TimeUnit.SECONDS), "retry worker remained after detach");

            ScheduledFuture<?> cancelled = socket.schedule(stale, 10L, TimeUnit.SECONDS);
            check(cancelled.cancel(false), "deadline already fired");
            socket.purge();
            check(socket.getQueue().isEmpty(), "retained socket");
            Thread former = watchdog.get();
            former.join(6000L);
            check(!former.isAlive(), "no idle exit");
            socket.schedule(new Runnable() {
                public void run() { watchdog.set(Thread.currentThread()); }
            }, 0, TimeUnit.MILLISECONDS).get(3L, TimeUnit.SECONDS);
            check(watchdog.get() != former && unexpected.get() == 0, "idle restart or stale callback");
        } finally {
            release.countDown();
            retries.shutdown();
            socket.shutdown();
        }
        System.out.println("AP deadlines isolated, cancelled on detach, no idle worker, restart passed");
    }
}
