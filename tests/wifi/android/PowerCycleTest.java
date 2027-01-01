// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.usbexisting;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import static kr.danpung.usbexisting.ExistingApReadyRaceTest.*;

/** Interrupt the existing four-app AP state machine between independent callbacks. */
public final class PowerCycleTest {
    private static final File PROPS = new File(System.getenv("DANPUNG_HUB_HOST_MOCK"));
    private static final ArrayList<String> failures = new ArrayList<String>();
    private static int generation, checks;
    private final int role;
    private final RaceRuntime rt = new RaceRuntime();
    private final FakeService service = new FakeService();
    private final Explorer explorer = new Explorer();

    private static void prop(String name, String value) {
        try { Files.write(new File(PROPS, "sys.danpung." + name).toPath(), value.getBytes("US-ASCII")); }
        catch (Exception e) { throw new AssertionError(e); }
    }

    private static void stop() {
        prop("accstop", "1");
        prop("accgen", String.valueOf(++generation));
    }

    private static void resume() { prop("accstop", "0"); }

    private void check(boolean ok, String test) {
        checks++;
        if (!ok) failures.add(test + " role=" + role);
    }

    PowerCycleTest(int role) {
        this.role = role;
        resume();
        explorer.mALConnectedThread.put("peer", new Object());
        FakeService.mMsgQueue.clear();
        FakeDipoBridge.stockHotspotCalls = 0;
        FakePpHelper.stockOnCalls = 0;
        ApFixture.reset();
        ApFixture.stockHooks(FakePpHelper.class.getName(), FakeDipoBridge.class.getName(), Object.class);
        rt.discovery = "1;6;1;1;0";
        ApFixture.install(rt, role);
        switch (role) {
            case 1: DanpungExistingAp.attachGpm(service); break;
            case 2: DanpungExistingAp.attachPp(service); break;
            case 3: DanpungExistingAp.attachIap2(service); break;
            case 4: DanpungExistingAp.attachDipo(service); break;
            default: throw new AssertionError(role);
        }
        ExistingApClient.pollOnce();
    }

    private boolean request() {
        switch (role) {
            case 1: return DanpungExistingAp.aaDeferStart(explorer, "peer");
            case 2: return DanpungExistingAp.ppTurnOn();
            case 3: return DanpungExistingAp.iap2Send(service);
            case 4: return DanpungExistingAp.dipoOwn();
            default: throw new AssertionError(role);
        }
    }

    private void ready(long gen) {
        if (role == 4) rt.setStock(1, gen);
        else rt.setReady(1, gen, rt.now, rt.now + 3000);
    }

    private int dispatches() {
        return explorer.starts + service.starts + FakeService.mMsgQueue.size()
                + FakePpHelper.stockOnCalls + FakeDipoBridge.stockHotspotCalls;
    }

    private void pending(int when) {
        check(request(), "request held");
        if (when == 1) ready(2); // already posted to the application handler
        stop();
        if (when == 2) { ready(2); rt.drain(); } // delivery while stopped
        resume();
        if (when != 1) ready(3);
        rt.drain();
        int prior = dispatches();
        check(prior == 0, "stale request resumed case=" + when);
        rt.discovery = "1;6;1;4;0";
        ExistingApClient.pollOnce();
        check(request(), "new request held");
        ready(5);
        rt.drain();
        check(dispatches() == prior + 1, "exactly one new dispatch");
        DanpungExistingAp.detach(service);
    }

    private void lease() {
        rt.setReady(1, 2, rt.now, rt.now + 3000);
        check(ExistingApClient.current() != null && rt.fetches == 1, "initial lease");
        stop();
        check(ExistingApClient.peekLease() == null, "peek during OFF");
        resume();
        check(ExistingApClient.current() == null, "previous credentials after resume");
        ExistingApClient.pollOnce();
        check(ExistingApClient.current() != null && rt.fetches == 2, "fresh authentication");
        rt.duringFetch = new Runnable() {
            public void run() { stop(); resume(); }
        };
        rt.setReady(1, 3, rt.now, rt.now + 3000);
        check(ExistingApClient.current() == null, "power changed while fetching");
        stop();
        ExistingApClient.pollOnce();
        int fetches = rt.fetches, clocks = rt.clockReads, reads = rt.discoveryReads;
        for (int n = 0; n < 3600; n++) ExistingApClient.pollOnce();
        check(ExistingApClient.peekLease() == null && fetches == rt.fetches, "no IPC while parked");
        check(clocks == rt.clockReads && reads == rt.discoveryReads, "no AP samples while parked");
        resume();
        ExistingApClient.pollOnce();
        check(ExistingApClient.current() != null && rt.fetches == fetches + 1, "resume fetch");
        DanpungExistingAp.detach(service);
    }

    private void powerAtRead() {
        rt.setReady(1, 9, rt.now, rt.now + 3000);
        ApLease initial = ExistingApClient.current();
        Runnable change = new Runnable() { public void run() { stop(); resume(); } };
        rt.duringRead = change;
        check(ExistingApClient.peekLease() == null, "power changed inside passive read");
        ExistingApClient.pollOnce();
        check(ExistingApClient.current() != null && !ExistingApClient.current(initial),
                "old work after same network re-authenticated");
        ApLease active = ExistingApClient.current();
        rt.now += 1000;
        rt.setReady(1, 9, rt.now, rt.now + 3000);
        check(ExistingApClient.current(active), "continued renewal");
        rt.duringRead = new Runnable() { public void run() { stop(); } };
        check(ExistingApClient.state() == ExistingApClient.STATE_UNAVAILABLE, "parked inside state read");
        resume();
        ExistingApClient.pollOnce();
        active = ExistingApClient.current();
        rt.setStock(1, 10);
        rt.setReady(1, 9, rt.now, rt.now + 3000);
        check(!ExistingApClient.current(active), "withdrawal then same network");
        active = ExistingApClient.current();
        rt.now += 3001;
        rt.setReady(1, 9, rt.now, rt.now + 3000);
        check(!ExistingApClient.current(active), "same parameters after expiry gap");
        DanpungExistingAp.detach(service);
    }

    private static void setting(String key, String value) {
        try {
            File f = new File(PROPS,key);
            if (value == null) Files.deleteIfExists(f.toPath());
            else Files.write(f.toPath(), value.getBytes("US-ASCII"));
        } catch (Exception e) { throw new AssertionError(e); }
    }
    private static void expectRail(int op, int value) {
        int actual = WirelessPolicy.decide(916,op,0,0,0,0,0);
        if (actual != value) throw new AssertionError("PP rail "+op+" expected="+value+" got="+actual);
        checks++;
    }
    private static void rails() {
        String keep="persist.danpung.switch.keep", stop="sys.danpung.cp.stopping";
        String log="persist.danpung.log", old="persist.danpung.lane.log";
        for (String name : new String[]{keep,stop,log,old})
            if (new File(PROPS,name).exists()) throw new AssertionError("fresh property directory required");
        try {
            expectRail(0,1);
            expectRail(1,0);
            expectRail(2,0);
            setting(keep,"0"); setting(stop,"1"); setting(old,"1");
            expectRail(0,0);
            expectRail(1,1);
            expectRail(2,1);
            setting(log,"0");
            expectRail(2,0);
            setting(log,"1");
            expectRail(2,1);
            setting(log,"?"); setting(keep,"?"); setting(stop,"11");
            expectRail(2,0);
            expectRail(0,-1);
            expectRail(1,0);
            expectRail(3,-1);
        } finally {
            setting(keep,null); setting(stop,null); setting(log,null); setting(old,null);
        }
    }

    public static void main(String[] args) {
        if (!PROPS.isDirectory() || !WirelessPolicy.available()) throw new AssertionError("native host policy required");
        rails();
        for (int role = 1; role <= 4; role++) {
            if (args.length > 0 && Integer.parseInt(args[0]) != role) continue;
            for (int when = 0; when < 3; when++) {
                if (role == 3 && when == 1) continue; // already delivered to the OEM queue
                new PowerCycleTest(role).pending(when);
            }
            new PowerCycleTest(role).lease();
            new PowerCycleTest(role).powerAtRead();
        }
        if (!failures.isEmpty()) throw new AssertionError(failures.toString());
        System.out.println("PowerCycleTest checks=" + checks + " passed");
    }
}
