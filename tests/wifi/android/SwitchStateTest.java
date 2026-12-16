package kr.danpung.usbexisting;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import kr.danpung.usbexisting.DanpungPendingSwitch.State;
import kr.danpung.usbexisting.DanpungPendingSwitch.StateFeed;
import static kr.danpung.usbexisting.WirelessSwitchRegressionTest.*;

/** 같은 실제 PP 처리에 즉시·지연·장애 구독자를 붙여 명령의 대상과 순서를 대조한다. */
public final class SwitchStateTest {
    private static void expect(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }

    static final class Reader extends StateFeed {
        final List<State> seen = new ArrayList<State>();
        boolean immediate, pending, reject, fail, locked;
        int skipped, posts;

        Reader(Object service) { super(service, null); }

        @Override boolean post() {
            locked |= Thread.holdsLock(DanpungPendingSwitch.class) || pending;
            posts++;
            if (reject) return false;
            pending = true;
            if (immediate) drain();
            return true;
        }

        @Override boolean deliver(State current, int lost) {
            locked |= Thread.holdsLock(DanpungPendingSwitch.class);
            if (fail) throw new IllegalStateException("subscriber");
            skipped = lost;
            seen.add(current);
            return true;
        }

        void drain() {
            while (pending) {
                pending = false;
                run();
            }
        }

        State last() { return seen.get(seen.size() - 1); }
    }

    private static void tap(FakeSwitchEnv e, SwitchCore.Peer peer) {
        DanpungPendingSwitch.selectionStart(e.service);
        DanpungPendingSwitch.selected(e.service, peer, peer.address);
        e.requested = peer;
    }

    /** No callback token. Replaying an earlier phone must not spend the current tap or its SPP request. */
    private static void lateReports() {
        for (final SwitchCore.Peer a : new SwitchCore.Peer[]{AA1, CP1}) {
            final SwitchCore.Peer b = a == AA1 ? AA2 : CP2;
            final SwitchCore.Peer previous = a == AA1 ? CP1 : AA1;
            for (boolean repeated : new boolean[]{true, false}) {
                final SwitchCore.Peer c = repeated ? a : new SwitchCore.Peer("third", "c", a.type, 1, 0);
                final FakeSwitchEnv e = new FakeSwitchEnv();
                SwitchFixture.useRuntime(e);
                SwitchFixture.useProbe(e);
                Reader reader = new Reader(e.service);
                reader.immediate = true;
                reader.start();
                e.current = previous;
                e.currentStatus = 3;
                e.holdersMask = previous.type;
                e.gpmStatus = previous.type == 2 ? 6 : 0;
                e.records.put(previous.address, new int[]{3, 1});
                DanpungPendingSwitch.status(e.callback, previous, 3);
                tap(e, a);
                tap(e, b);
                tap(e, c);
                boolean spp = c.type == 2;
                if (spp) DanpungPendingSwitch.sppRequest(e.service, c.address, 0);
                State pending = reader.last();
                expect(pending.target == c.type && pending.spp == spp, "last tap pending");
                if (spp) {
                    expect(e.queue.size() == 1, "retry armed");
                    DanpungPendingSwitch.ready(e.callback, a, 1);
                    expect(e.queue.size() == 1, "stale ready must not disarm");
                }
                for (SwitchCore.Peer old : new SwitchCore.Peer[]{a, b}) {
                    e.records.put(old.address, new int[]{3, 1}); // stale peer row alone proves nothing
                    for (int status : new int[]{2, 3, 4}) {
                        DanpungPendingSwitch.status(e.callback, old, status);
                        State after = reader.last();
                        expect(after.generation == pending.generation && after.target == c.type
                                && after.cp == pending.cp && after.aa == pending.aa
                                && e.queue.size() == (spp ? 1 : 0), "old callback " + status);
                    }
                }
                e.current = c;
                e.records.put(c.address, new int[]{3, 1});
                e.gpmStatus = c.type == 2 ? 6 : 0;
                e.holdersMask = -1;
                DanpungPendingSwitch.status(e.callback, a, 3);
                expect(reader.last().target == c.type, "unknown session");
                e.holdersMask = c.type;
                DanpungPendingSwitch.status(e.callback, c, 3);
                State active = reader.last();
                expect(active.target == 0 && (c.type == 2 ? active.aa : active.cp) > 0
                        && e.queue.isEmpty(), "current activation");
                DanpungPendingSwitch.status(e.callback, a, 3);
                DanpungPendingSwitch.status(e.callback, c, 4);
                expect(reader.last().cp == active.cp && reader.last().aa == active.aa, "late END of a live phone");
                e.current = EMPTY;
                e.currentStatus = e.holdersMask = e.gpmStatus = 0;
                e.records.put(c.address, new int[]{4, 0});
                DanpungPendingSwitch.status(e.callback, c, 4);
                expect((c.type == 2 ? reader.last().aa : reader.last().cp) == 0, "genuine END");
                e.current = previous;
                e.currentStatus = 3;
                e.holdersMask = previous.type;
                tap(e, a);
                e.onUser = new Runnable() {
                    public void run() { tap(e, b); }
                };
                DanpungPendingSwitch.status(e.callback, a, 3);
                expect(e.onUser == null && reader.last().target == b.type
                        && (a.type == 2 ? reader.last().aa : reader.last().cp) == 0, "new selection during query");
                DanpungPendingSwitch.destroyed(e.service);
            }
        }
    }

    private static void powerCycle() {
        final FakeSwitchEnv e = new FakeSwitchEnv();
        SwitchFixture.useRuntime(e);
        SwitchFixture.useProbe(e);
        Reader reader = new Reader(e.service);
        reader.immediate = true;
        reader.start();
        e.current = CP1;
        e.currentStatus = 3;
        e.holdersMask = 1;
        e.records.put(CP1.address, new int[]{3, 1});
        DanpungPendingSwitch.status(e.callback, CP1, 3);
        int holder = reader.last().cp;
        tap(e, AA1);
        DanpungPendingSwitch.sppRequest(e.service, AA1.address, 0);
        expect(e.queue.size() == 1, "retry armed before OFF");
        android.os.Message stale = e.queue.get(0);
        DanpungPendingSwitch.powerBoundary(-1);
        expect(e.queue.size() == 1, "unconfirmed power does not cancel a pending retry");
        DanpungPendingSwitch.powerBoundary(1);
        DanpungPendingSwitch.powerBoundary(1);
        expect(e.queue.isEmpty(), "retry withdrawn on OFF");
        tap(e, AA1);
        DanpungPendingSwitch.sppRequest(e.service, AA1.address, 0);
        DanpungPendingSwitch.apWaitSet(e.service, AA1.address, false, false);
        DanpungPendingSwitch.powerBoundary(0);
        expect(e.queue.isEmpty() && !DanpungPendingSwitch.apWaitConsume(e.service, AA1.address, 0),
                "no request carried over from OFF");
        e.now += 3500;
        expect(!DanpungPendingSwitch.beforeMessage(e.handler, stale) && e.sppCalls == 0, "stale SPP after resume");
        tap(e, AA2);
        expect(reader.last().cp == holder && reader.last().target == 2, "keep live holder, accept a new tap");
        e.cpStopping = true;
        android.os.Message original = android.os.Message.obtain();
        original.obj = AA2.messageText();
        expect(!DanpungPendingSwitch.beforeMessage(e.handler, original), "hold CP release");
        android.os.Message delayed = e.popLast();
        DanpungPendingSwitch.powerBoundary(1);
        DanpungPendingSwitch.powerBoundary(0);
        e.cpStopping = false;
        expect(!DanpungPendingSwitch.beforeMessage(e.handler, delayed), "old deferred message");
        expect(DanpungPendingSwitch.beforeMessage(e.handler, original), "unrelated OEM request");
        e.onUser = new Runnable() {
            public void run() { DanpungPendingSwitch.powerBoundary(1); DanpungPendingSwitch.powerBoundary(0); }
        };
        DanpungPendingSwitch.apWaitSet(e.service, AA2.address, false, false);
        expect(!DanpungPendingSwitch.apWaitConsume(e.service, AA2.address, 0), "power transition during AP query");
        DanpungPendingSwitch.destroyed(e.service);
    }

    private static void earlySppAndEnd() {
        final FakeSwitchEnv e = new FakeSwitchEnv();
        SwitchFixture.useRuntime(e);
        SwitchFixture.useProbe(e);
        e.current = CP1;
        e.currentStatus = 3;
        tap(e, AA1);
        tap(e, AA2);
        tap(e, AA1);
        DanpungPendingSwitch.sppRequest(e.service, AA1.address, 1);
        expect(e.queue.isEmpty(), "wrong user cannot arm");
        DanpungPendingSwitch.sppRequest(e.service, AA1.address, 0);
        e.current = EMPTY;
        e.currentStatus = e.holdersMask = 0;
        e.records.put(AA1.address, new int[]{3, 1});
        DanpungPendingSwitch.ready(e.callback, AA1, 1);
        expect(e.queue.size() == 1, "ready row without target SPP");
        e.now += 3500;
        DanpungPendingSwitch.beforeMessage(e.handler, e.popLast());
        expect(e.sppCalls == 0 && e.queue.size() == 1 && e.delays.get(0) == 1000L, "conflicting row defers");
        e.records.put(AA1.address, new int[]{0, 0});
        e.now += 1000;
        DanpungPendingSwitch.beforeMessage(e.handler, e.popLast());
        expect(e.sppCalls == 1 && e.queue.size() == 1, "retry resumes");
        e.records.put(AA1.address, new int[]{0, 1});
        e.btcmAction = 2;
        DanpungPendingSwitch.ready(e.callback, AA1, 1);
        expect(e.queue.isEmpty(), "confirmed target ready");
        DanpungPendingSwitch.destroyed(e.service);

        for (final SwitchCore.Peer a : new SwitchCore.Peer[]{AA1, CP1}) {
            final FakeSwitchEnv f = new FakeSwitchEnv();
            SwitchFixture.useRuntime(f);
            SwitchFixture.useProbe(f);
            Reader reader = new Reader(f.service);
            reader.immediate = true;
            reader.start();
            f.current = a;
            f.currentStatus = 3;
            f.holdersMask = a.type;
            f.records.put(a.address, new int[]{3, 1});
            DanpungPendingSwitch.status(f.callback, a, 3);
            tap(f, a == CP1 ? CP2 : AA2);
            final SwitchCore.Peer c = a == CP1 ? AA1 : CP1;
            tap(f, c); // A was already live before the B and C taps
            State pending = reader.last();
            DanpungPendingSwitch.status(f.callback, a, 4);
            android.os.Message original = android.os.Message.obtain();
            original.what = 0;
            original.obj = c.messageText();
            DanpungPendingSwitch.endScheduled(f.callback, a, 4, original);
            expect(!reader.last().confirmed && reader.last().cp == pending.cp && reader.last().aa == pending.aa,
                    "an active original slot cannot issue a second END");
            expect(!DanpungPendingSwitch.endNotReady(f.callback, a, 4) && f.queue.isEmpty(), "no blind handover");
            f.current = EMPTY;
            f.currentStatus = f.holdersMask = f.gpmStatus = 0;
            f.records.put(a.address, new int[]{4, 0});
            DanpungPendingSwitch.status(f.callback, a, 4);
            DanpungPendingSwitch.endScheduled(f.callback, a, 4, original);
            expect(reader.last().confirmed && reader.last().cp == 0 && reader.last().aa == 0, "actual END schedules");
            DanpungPendingSwitch.destroyed(f.service);
        }
    }

    static void snapshots() throws Exception {
        for (Field f : State.class.getDeclaredFields()) {
            expect(f.getType().isPrimitive() && Modifier.isFinal(f.getModifiers()), f.getName());
        }
        FakeSwitchEnv e = new FakeSwitchEnv();
        SwitchFixture.useRuntime(e);
        SwitchFixture.useProbe(e);
        Reader reader = new Reader(e.service);
        reader.start();
        reader.start();
        for (int i = 0; i < 1000; i++) DanpungPendingSwitch.status(e.callback, CP1, 3);
        expect(reader.posts == 1, "bounded dispatch");
        reader.drain();
        expect(reader.seen.size() == 2 && reader.skipped == 999, "first then latest");
        State first = reader.seen.get(0), cp = reader.last();
        expect(first.seq == 1 && first.cp == -1 && first.aa == -1 && first.event == 0, "unknown table");
        expect(cp.seq == 1001 && cp.phase == 0 && cp.cp == 1 && cp.cpStatus == 3, "idle with live holder");
        e.current = CP1;
        e.currentStatus = 3;
        e.holdersMask = 1;
        e.records.put(CP1.address, new int[]{3, 1});
        reader.immediate = true;
        DanpungPendingSwitch.selectionStart(e.service);
        DanpungPendingSwitch.selected(e.service, CP2, CP2.address);
        State pick = reader.last();
        expect(pick.target == 1 && pick.same == 0 && pick.cp == cp.cp && pick.phase == 1, "same protocol switch");
        expect(pick.line(0).matches("ppstate v=1( [a-z]+=-?[0-9]+){19}"), "numeric wire format");
        DanpungPendingSwitch.status(e.callback, CP2, 3);
        State next = reader.last();
        expect(next.cp > cp.cp && next.phase == 0 && next.target == 0, "new holder");
        DanpungPendingSwitch.status(e.callback, CP1, 4);
        expect(reader.last().cp == next.cp, "foreign END");
        DanpungPendingSwitch.status(e.callback, AA1, 2);
        expect(reader.last().aa > 0 && reader.last().aaStatus == 2 && reader.last().cp == next.cp, "dual holder");
        DanpungPendingSwitch.targetRemoved(e.service, AA1.address, AA1.serial);
        expect(reader.last().aa == 0 && reader.last().cp == next.cp, "remove only AA");
        DanpungPendingSwitch.connectDelegated(e.service, 2, AA2.address, AA2.serial, 1);
        expect(reader.last().event == 9 && reader.last().aa == 0, "delegation is not activation");
        reader.fail = true;
        DanpungPendingSwitch.status(e.callback, CP2, 2);
        reader.fail = false;
        reader.reject = true;
        DanpungPendingSwitch.status(e.callback, CP2, 3);
        reader.reject = false;
        DanpungPendingSwitch.status(e.callback, CP2, 2);
        expect(reader.skipped == 2 && reader.last().cpStatus == 2, "loss and recovery");
        reader.immediate = false;
        DanpungPendingSwitch.status(e.callback, CP2, 3);
        reader.power(1);
        int paused = reader.seen.size();
        reader.drain();
        DanpungPendingSwitch.resetAll(e.service);
        reader.power(-1);
        expect(!reader.pending && reader.seen.size() == paused, "no pending dispatch on OFF");
        reader.power(0);
        reader.drain();
        expect(reader.last().src != first.src && reader.last().seq == 1 && reader.last().cp == 0, "fresh state on ACC");
        DanpungPendingSwitch.selectionStart(e.service);
        Reader duplicate = new Reader(e.service);
        duplicate.start();
        expect(!duplicate.pending, "one subscription per owner");
        Object successor = new Object();
        Reader replacement = new Reader(successor);
        replacement.start();
        reader.drain();
        expect(reader.seen.size() == paused + 1 && !reader.locked, "retired callback");
        DanpungPendingSwitch.detachDevices(e.service);
        DanpungPendingSwitch.destroyed(e.service);
        replacement.drain();
        expect(replacement.seen.size() == 1 && replacement.last().cp == -1, "foreign destruction");
        DanpungPendingSwitch.selectionStart(successor);
        expect(replacement.pending, "replacement observes new owner");
        DanpungPendingSwitch.destroyed(successor);
        replacement.drain();
        expect(replacement.seen.size() == 1 && !replacement.locked, "detach");
    }

    static final class Run implements MatrixObserver {
        final int mode;
        Reader reader;
        Object service;
        int delegated, completed;
        Run(int mode) { this.mode = mode; }

        public void attach(Object owner) {
            service = owner;
            reader = new Reader(service);
            reader.immediate = mode != 1;
            reader.fail = mode == 2;
            reader.reject = mode == 3;
            reader.start();
        }

        public void detach() {
            reader.drain();
            DanpungPendingSwitch.stopState(service);
            expect(!reader.pending && !reader.locked, "pending or locked");
            if (mode == 0) {
                int seq = 0, protocol = 0;
                for (State s : reader.seen) {
                    expect(s.seq == ++seq && s.src == reader.last().src, "sequence");
                    if (s.event == 2) protocol = s.target;
                    if (s.event == 8 || s.event == 9) {
                        expect(protocol != 0 && s.event == 7 + protocol, "delegation protocol");
                        delegated++;
                    }
                }
                expect(seq >= 4, "missing observations");
            } else if (mode == 1) {
                expect(reader.seen.size() == 2 && reader.skipped > 0, "coalescing");
            } else expect(reader.posts > 1 && reader.seen.isEmpty(), "failure isolation");
            completed++;
        }
    }

    public static void main(String[] args) throws Exception {
        snapshots();
        lateReports();
        earlySppAndEnd();
        powerCycle();
        List<String> baseline = runSwitchMatrix(null);
        for (int mode = 0; mode < 4; mode++) {
            Run observed = new Run(mode);
            expect(baseline.equals(runSwitchMatrix(observed)) && observed.completed == 64, "parity " + mode);
            if (mode == 0) expect(observed.delegated == 48, "expected 48 delegations");
        }
        System.out.println("SwitchStateTest 64 x 4 parity, lifecycle, bounded delivery, late AA/CP status and SPP passed");
    }
}
