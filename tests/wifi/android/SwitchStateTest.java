package kr.danpung.usbexisting;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import kr.danpung.usbexisting.DanpungPendingSwitch.StateFeed;
import static kr.danpung.usbexisting.WirelessSwitchRegressionTest.*;

/** 같은 실제 PP 처리에 즉시·지연·장애 구독자를 붙여 명령의 대상과 순서를 대조한다. */
public final class SwitchStateTest {
    private static void expect(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }

    // Parse the actual line that Log.i would receive. Reject private
    // identifiers, missing fields, reordered fields or non-numeric values.
    static final class State {
        final int src, seq, lost, event, generation, target, phase, cp, cpStatus, aa, aaStatus, same;
        final boolean confirmed, spp;
        State(String line) {
            String[] names="src seq lost sec ms ev sel gen target phase confirmed queued other spp cp cps aa aas same".split(" ");
            String[] fields=line.split(" ");
            expect(line.matches("ppstate v=1( [a-z]+=-?[0-9]+){19}"), "numeric wire format");
            int[] row=new int[19];
            for(int i=0;i<19;i++) {
                String label=names[i]+"=";
                expect(fields[i+2].startsWith(label),"wire field "+i);
                row[i]=Integer.parseInt(fields[i+2].substring(label.length()));
            }
            src=row[0];seq=row[1];lost=row[2];event=row[5];generation=row[7];target=row[8];
            phase=row[9];confirmed=row[10]==1;spp=row[13]==1;
            cp=row[14];cpStatus=row[15];aa=row[16];aaStatus=row[17];same=row[18];
            expect(row[3]>=0 && row[4]>=0 && row[4]<1000 && lost>=0,"time and lost");
        }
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

        Runnable beforeWrite;
        @Override boolean enabled() {
            locked |= Thread.holdsLock(DanpungPendingSwitch.class);
            Runnable hook=beforeWrite; beforeWrite=null;
            if(hook!=null)hook.run();
            return true;
        }
        @Override boolean deliver(String line) {
            State current=new State(line);
            locked |= Thread.holdsLock(DanpungPendingSwitch.class);
            if (fail) throw new IllegalStateException("subscriber");
            skipped = current.lost;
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

    /** Stock's disconnect reason: a pick asked for the END. Every status report resets it. */
    private static boolean switching;

    /** The stock status method in its real order: our hook at its entry, then the slot, the END hook in the
     * middle, and the record of the phone last. A state fed after storage would hide a rule that waits for it.
     * After an END for a pick stock empties the slot only. The request record keeps naming the picked phone.
     * Returns the message that stock queues to connect the requested phone, else null. */
    private static android.os.Message stock(FakeSwitchEnv e, SwitchCore.Peer peer, int status) {
        android.os.Message go = null;
        DanpungPendingSwitch.status(e.callback, peer, status);
        if (status == 2 || status == 3) {
            e.current = peer;
            e.currentStatus = status;
        } else if (switching) {
            e.current = EMPTY;
            e.currentStatus = 0;
            go = android.os.Message.obtain();
            go.what = 0;
            go.obj = e.requested.messageText();
            DanpungPendingSwitch.endScheduled(e.callback, peer, status, go);
        } else if (peer.same(e.current)) {
            e.current = e.requested = EMPTY;
            e.currentStatus = 0;
        }
        switching = false;
        e.records.put(peer.address, new int[]{status, 1});
        return go;
    }

    /** Stock handles that message: it finds the slot empty and connects the requested phone. Our pick ends here. */
    private static void dispatch(FakeSwitchEnv e, SwitchCore.Peer to, android.os.Message go) {
        expect(DanpungPendingSwitch.beforeMessage(e.handler, go), "stock message passes");
        DanpungPendingSwitch.idleDispatch(e.service, to.address, to.serial);
        if (to.type == 2) DanpungPendingSwitch.sppRequest(e.service, to.address, 0);
    }

    /** A pick as the driver makes it. Stock stores the requested phone only when a session is active and we did not
     * keep it. */
    private static boolean pick(FakeSwitchEnv e, SwitchCore.Peer peer) {
        DanpungPendingSwitch.selectionStart(e.service);
        boolean kept = DanpungPendingSwitch.selected(e.service, peer, peer.address);
        if (!kept && e.holdersMask != 0) {
            e.requested = peer;
            switching = true;
        }
        return kept;
    }

    private static void live(FakeSwitchEnv e, SwitchCore.Peer peer) {
        e.holdersMask = peer == EMPTY ? 0 : peer.type;
        e.gpmStatus = peer.type == 2 ? 6 : 1;
    }

    private static void up(FakeSwitchEnv e, SwitchCore.Peer peer) {
        if (!e.records.containsKey(peer.address)) e.records.put(peer.address, new int[]{0, 1});
        if (peer.type == 2) {
            stock(e, peer, 2);
            e.now += 1610;
        }
        live(e, peer);
        stock(e, peer, 3);
    }

    private static android.os.Message down(FakeSwitchEnv e, SwitchCore.Peer peer) {
        live(e, EMPTY);
        return stock(e, peer, 4);
    }

    private static int held(Reader r, SwitchCore.Peer peer) { return peer.type == 1 ? r.last().cp : r.last().aa; }

    /** Order and gaps of the 1.0.4-r1 car log: AA picked, connected, the iPhone picked 33 s later and picked again 4 s
     * after it connected. Stock had handled its message, and our pick had ended, 2 s before the iPhone connected. With
     * {@code busy} the pick is still under way then. In the same order 0.9.8-r5 kept the session. */
    private static void reportsAtMethodEntry(boolean busy) {
        SwitchCore.Peer[] phones = {AA1, CP1, AA2, CP2};
        for (SwitchCore.Peer first : phones) for (SwitchCore.Peer second : phones) {
            if (first == second) continue;
            String at = first.address + ">" + second.address + (busy ? " busy " : " ");
            FakeSwitchEnv e = new FakeSwitchEnv();
            SwitchFixture.useRuntime(e);
            SwitchFixture.useProbe(e);
            Reader r = new Reader(e.service);
            r.immediate = true;
            r.start();
            switching = false;
            live(e, EMPTY);
            expect(!pick(e, first), at + "first pick connects");
            e.now += 30;
            up(e, first);
            e.now += 2590;
            stock(e, first, 3); // GPM repeats status 3 when its RFCOMM link closes
            int before = held(r, first);
            expect(before > 0, at + "first phone holds");
            e.now += 28370;
            expect(!pick(e, second), at + "another phone still switches");
            DanpungPendingSwitch.status(e.callback, first, 4);
            expect(held(r, first) == before && !r.last().confirmed, at + "END while the session is active");
            e.now += 70;
            android.os.Message go = down(e, first);
            expect(held(r, first) == 0 && r.last().confirmed, at + "true END at method entry");
            e.now += 240;
            if (!busy) dispatch(e, second, go);
            expect((r.last().target == 0) == !busy, at + "pick state");
            int waiting = e.queue.size();
            // GPM: the new phone's SPP came up while it is not the connected device yet
            e.records.put(second.address, new int[]{0, 1});
            stock(e, second, 4);
            expect(held(r, second) == 0 && e.queue.size() == waiting, at + "a reset of the wanted phone ends nothing");
            if (first.type == second.type) { // the new phone is up, its own report has not come yet
                live(e, second);
                DanpungPendingSwitch.status(e.callback, first, 3);
                // Without a pick under way nothing tells the two apart. The report of the new phone corrects it below.
                expect((held(r, first) == 0) == busy, at + "late report of the replaced phone");
                live(e, EMPTY);
            }
            e.now += 2180;
            stock(e, first, 4); // a repeated END some seconds later
            up(e, second);
            int holder = held(r, second);
            expect(holder > 0 && r.last().target == 0 && e.queue.isEmpty(), at + "true connection at method entry");
            e.now += 1500;
            DanpungPendingSwitch.status(e.callback, first, 3);
            DanpungPendingSwitch.status(e.callback, first, 4);
            DanpungPendingSwitch.status(e.callback, new SwitchCore.Peer(second.address, second.serial, second.type, 1, 10), 4);
            DanpungPendingSwitch.status(e.callback, second, 4);
            expect(held(r, second) == holder, at + "late and foreign reports");
            e.now += 2790;
            expect(pick(e, second) && e.endCalls == 0, at + "picking the connected phone keeps its session");
            expect((second.type == 1 ? e.cpShows : e.aaShows) == 1, at + "and shows it");
            e.now += 5000;
            live(e, EMPTY);
            expect(!pick(e, second), at + "a dead link reconnects");
            down(e, second);
            up(e, second);
            e.now += 5000;
            expect(!pick(e, first), at + "and the first phone still switches back");
            down(e, second);
            up(e, first);
            e.now += 5000;
            expect(pick(e, first), at + "its session is kept as well");
            e.now += 5000;
            expect(!pick(e, second), at + "a pick that will fail");
            down(e, first);
            e.now += 30000;
            up(e, first);
            expect(held(r, first) > 0, at + "the old phone came back by itself");
            e.now += 5000;
            expect(pick(e, first), at + "and picking it keeps its session");
            DanpungPendingSwitch.destroyed(e.service);
        }
    }

    /** Stock's request record outlives a switch that failed. It says something about a session only when that session
     * was already there at the pick: only then has stock asked for its END. */
    private static void dropPermissionAfterPairing() {
        StringBuilder stale=new StringBuilder();
        for(final int change:new int[]{0,1,2,3,4,5}) {
            final FakeSwitchEnv e=new FakeSwitchEnv();
            SwitchFixture.useRuntime(e);
            SwitchFixture.useProbe(e);
            e.holdersMask=1;
            e.records.put(CP1.address,new int[]{3,1});
            e.records.put(AA1.address,new int[]{0,1});
            DanpungPendingSwitch.status(e.callback,CP1,3);
            e.current=EMPTY;
            DanpungPendingSwitch.selectionStart(e.service);
            DanpungPendingSwitch.selected(e.service,AA1,AA1.address);
            e.onPaired=new Runnable() { public void run() {
                if(change==1)e.holdersMask=0;
                if(change==2)e.records.put(CP1.address,new int[]{4,0});
                if(change==3)e.user=1;
                if(change==4)e.holdersMask=-1;
                if(change==5)DanpungPendingSwitch.selectionStart(e.service);
            }};
            DanpungPendingSwitch.busy(e.service,AA1.address,AA1.serial);
            if(e.onPaired!=null||e.endCalls!=(change==0?1:0))stale.append(" case").append(change);
            DanpungPendingSwitch.destroyed(e.service);
        }
        expect(stale.length()==0,"stale stop after pairing:"+stale);
    }

    private static void delayedBinderReads() {
        StringBuilder leaks=new StringBuilder();
        for(final int change:new int[]{0,1,2,3,4,5,6}) {
            final FakeSwitchEnv e = freshBondEnv();
            SwitchCore.Peer cp=change==0?new SwitchCore.Peer(CP1.address,CP1.serial,1,1,1):CP1;
            DanpungPendingSwitch.bondChanged(cp.address,12,11,e.now);
            e.onGpm=new Runnable() { public void run() {
                if(change==1)e.user=1;
                if(change==2)e.now+=90001;
                if(change==3)DanpungPendingSwitch.status(e.callback,CP1,4);
                if(change==4)DanpungPendingSwitch.selectionStart(e.service);
                if(change==5)DanpungPendingSwitch.powerBoundary(1);
            }};
            DanpungPendingSwitch.status(e.callback,cp,3);
            if(e.endCalls!=(change==6?1:0))leaks.append(" fresh").append(change);
            DanpungPendingSwitch.powerBoundary(0);
            DanpungPendingSwitch.destroyed(e.service);
        }
        for(final int change:new int[]{0,1,2,3,4}) {
            final FakeSwitchEnv e=new FakeSwitchEnv();
            SwitchFixture.useRuntime(e);
            SwitchFixture.useProbe(e);
            e.now=0;e.current=CP1;e.currentStatus=3;e.requested=AA1;
            tap(e,AA1);
            e.now=9900;
            e.onPaired=new Runnable() { public void run() {
                if(change==0)e.user=1;
                if(change==1)e.now+=101;
                if(change==2)DanpungPendingSwitch.selectionStart(e.service);
                if(change==3)e.requested=AA2;
            }};
            boolean accepted=DanpungPendingSwitch.endNotReady(e.callback,CP1,4);
            if(accepted!=(change==4)||e.queue.size()!=(change==4?1:0))leaks.append(" retry").append(change);
            DanpungPendingSwitch.destroyed(e.service);
        }
        expect(leaks.length()==0,"late IPC:"+leaks);
    }

    private static void accessPointOwnership() {
        for(int stale=0;stale<2;stale++) {
            final FakeSwitchEnv e = new FakeSwitchEnv();
            SwitchFixture.useRuntime(e);
            SwitchFixture.useProbe(e);
            final Object previous=new Object();
            DanpungPendingSwitch.selectionStart(previous);
            if(stale==1)DanpungPendingSwitch.destroyed(previous);
            tap(e,AA1);
            DanpungPendingSwitch.apWaitSet(e.service,AA1.address,false,false);
            DanpungPendingSwitch.resetAll(previous);
            expect(DanpungPendingSwitch.apWaitConsume(e.service,AA1.address,0),
                    "old reset invalidated current AP wait "+stale);
            expect(!DanpungPendingSwitch.apWaitConsume(e.service,AA1.address,0),"consumed once");
            e.onUser=new Runnable() { public void run() {
                DanpungPendingSwitch.apWaitSet(e.service,AA2.address,true,true);
            }};
            DanpungPendingSwitch.apWaitSet(e.service,AA1.address,false,false);
            expect(!DanpungPendingSwitch.apWaitConsume(e.service,AA1.address,0),"stale address");
            expect(DanpungPendingSwitch.apWaitConsume(e.service,AA2.address,0),"reentrant address");
            DanpungPendingSwitch.apWaitSet(e.service,AA1.address,false,false);
            DanpungPendingSwitch.powerBoundary(1);
            DanpungPendingSwitch.powerBoundary(0);
            expect(!DanpungPendingSwitch.apWaitConsume(e.service,AA1.address,0),"retired at power boundary");
            DanpungPendingSwitch.destroyed(e.service);
        }
    }

    private static void reentrantRequest() {
        for(final SwitchCore.Peer held:new SwitchCore.Peer[]{AA1,CP1}) {
            final SwitchCore.Peer other=held==AA1?CP1:AA1;
            final FakeSwitchEnv e=new FakeSwitchEnv();
            SwitchFixture.useRuntime(e);
            SwitchFixture.useProbe(e);
            switching=false;
            live(e,EMPTY);
            expect(!pick(e,held),"starts disconnected");
            e.now+=3000;up(e,held);e.now+=20000;
            DanpungPendingSwitch.selectionStart(e.service);
            e.onUser=new Runnable() { public void run() {
                e.now+=30;
                expect(!pick(e,other),"newer pick uses stock");
                e.now+=70;
                dispatch(e,other,down(e,held));
                e.now+=90000;
                up(e,held);
                e.now+=200;
            }};
            expect(DanpungPendingSwitch.selected(e.service,held,held.address),"no stale stock handover");
            expect(e.requested==other && e.current==held,"new connection survives");
            e.now+=4290;
            expect(pick(e,held) && e.endCalls==0,"old completion changed request age "+held.type);
            expect((held.type==1?e.cpShows:e.aaShows)==1,"kept live screen");
            DanpungPendingSwitch.destroyed(e.service);
        }
    }

    private static void outdatedRequest() {
        SwitchCore.Peer[] phones = {AA1, CP1, AA2, CP2};
        for (SwitchCore.Peer held : phones) for (SwitchCore.Peer other : phones) {
            if (held == other) continue;
            String at = held.address + ">" + other.address + " ";
            for (int way = 0; way < 4; way++) {
                FakeSwitchEnv e = new FakeSwitchEnv();
                SwitchFixture.useRuntime(e);
                SwitchFixture.useProbe(e);
                switching = false;
                live(e, EMPTY);
                expect(!pick(e, held), at + "connects");
                e.now += 3000;
                up(e, held);
                e.now += 20000;
                if (way == 3) DanpungPendingSwitch.powerBoundary(1); // the screen stays on for a while after ACC off
                expect(!pick(e, other), at + "the other phone is asked for");
                if (way == 3) DanpungPendingSwitch.powerBoundary(0);
                if (way < 2) {
                    e.now += 70;
                    dispatch(e, other, down(e, held)); // it never connects, and stock reports nothing
                    e.now += way == 0 ? 90000 : 4000;
                    if (way == 1) expect(!pick(e, held), at + "the driver goes back while nothing is connected");
                    e.now += 3000;
                    up(e, held);
                    expect(e.requested == other && e.current == held, at + "outdated request record");
                    e.now += 4290;
                    for (int again = 0; again < 2; again++) {
                        expect(pick(e, held) && e.endCalls == 0, at + "way " + way + " the connected phone keeps its session");
                        e.now += 9000;
                    }
                    expect((held.type == 1 ? e.cpShows : e.aaShows) == 2, at + "and is shown");
                    expect(!pick(e, other), at + "the other phone can still be picked");
                } else {
                    // Our pick is over, but stock's END may still come and connect the other phone.
                    e.now += 11000;
                    DanpungPendingSwitch.status(e.callback, held, 3);
                    expect(!pick(e, held), at + "way " + way + " a session that stock is ending is not kept");
                    expect(e.requested == held, at + "stock connects the wanted phone again");
                }
                DanpungPendingSwitch.destroyed(e.service);
            }
        }
    }

    /** The retry runs outside the stock method. An active AA of an unknown phone does not prove the target. */
    private static void retryNeedsStoredState() {
        FakeSwitchEnv e = new FakeSwitchEnv();
        SwitchFixture.useRuntime(e);
        SwitchFixture.useProbe(e);
        e.current = CP1;
        e.currentStatus = 3;
        tap(e, AA2);
        tap(e, AA1);
        DanpungPendingSwitch.sppRequest(e.service, AA1.address, 0);
        e.current = EMPTY;
        e.currentStatus = 0;
        e.holdersMask = 2;
        e.records.put(AA1.address, new int[]{3, 1});
        e.now += 3500;
        DanpungPendingSwitch.beforeMessage(e.handler, e.popLast());
        expect(e.sppCalls == 0 && e.queue.size() == 1 && e.delays.get(0) == 1000L, "the retry waits, it is not given up");
        DanpungPendingSwitch.destroyed(e.service);
    }

    static void snapshots() throws Exception {
        for (Field f : StateFeed.class.getDeclaredFields()) {
            // The producer may keep the Android handler, a weak service reference
            // and a final primitive array. No current or previous peer object.
            Class<?> t=f.getType();
            expect(t.isPrimitive() || (Modifier.isFinal(f.getModifiers()) &&
                    (t==int[].class || t==android.os.Handler.class || t==java.lang.ref.WeakReference.class)),f.getName());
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
        expect(pick.lost == 0,"no gaps during immediate delivery");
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

    // The PP holder and database can outlive GPM. They must not turn an
    // unreadable AA status into permission to schedule a second connection.
    private static void missingGpm() {
        for (int fault=0; fault<=3; fault++) {
            FakeSwitchEnv e=new FakeSwitchEnv();
            SwitchFixture.useRuntime(e);
            SwitchFixture.useProbe(e);
            e.holdersMask=2;
            e.gpmStatus=fault==2 ? -1 : 6;
            e.gpmMode=fault==3 ? 0 : 2;
            e.records.put(AA1.address,new int[]{3,1});
            DanpungPendingSwitch.status(e.callback,AA1,3);
            e.current=EMPTY; e.currentStatus=0; e.requested=EMPTY;
            if(fault==1) e.onGpm=new Runnable() {
                public void run() { throw new IllegalStateException("binder restart"); }
            };
            tap(e,CP1);
            expect(e.onGpm==null,"checked actual GPM");
            expect(e.queue.size()==(fault==0 ? 1 : 0),
                    "GPM evidence "+fault+" queue="+e.queue.size());
            DanpungPendingSwitch.destroyed(e.service);
        }
    }

    private static void rotatedBeforeDelivery() {
        FakeSwitchEnv e=new FakeSwitchEnv();
        SwitchFixture.useRuntime(e);
        SwitchFixture.useProbe(e);
        final Reader reader=new Reader(e.service);
        reader.start();
        reader.beforeWrite=new Runnable() {
            public void run() { reader.power(1);reader.power(0); }
        };
        reader.drain();
        expect(!reader.locked && reader.seen.size()==1 && reader.last().seq==1 && reader.last().lost==0,
                "obsolete snapshot retired during subscriber read");
    }

    public static void main(String[] args) throws Exception {
        snapshots();
        rotatedBeforeDelivery();
        missingGpm();
        lateReports();
        earlySppAndEnd();
        reportsAtMethodEntry(false);
        reportsAtMethodEntry(true);
        outdatedRequest();
        reentrantRequest();
        accessPointOwnership();
        delayedBinderReads();
        dropPermissionAfterPairing();
        retryNeedsStoredState();
        powerCycle();
        List<String> baseline = runSwitchMatrix(null);
        for (int mode = 0; mode < 4; mode++) {
            Run observed = new Run(mode);
            expect(baseline.equals(runSwitchMatrix(observed)) && observed.completed == 64, "parity " + mode);
            if (mode == 0) expect(observed.delegated == 48, "expected 48 delegations");
        }
        System.out.println("SwitchStateTest 64 x 4 parity, lifecycle, bounded delivery, late AA/CP status and SPP, reports at method entry, outdated request record passed");
    }
}
