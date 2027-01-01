// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.SystemProperties;
import android.util.Log;
import java.lang.reflect.Field;

/** Separate in-process contexts. Delivery is explicit, independent of the sender's property permissions. */
public final class HostTunnelTest {
    private static final String OEM = "com.mnsoft.navi.notify.tunnel.enter_state";
    private static final String READY = "kr.danpung.action.TUNNEL_READY";
    private static final String SAMPLE = "kr.danpung.action.TUNNEL_SAMPLE";
    private static final String GEN = "sys.danpung.accgen";
    private static final String STOP = "sys.danpung.accstop";
    private static int checks;

    private static void check(boolean ok, String reason) {
        ++checks;
        if (!ok) throw new AssertionError(reason);
    }

    private static final class App extends Context {
        public Object getSystemService(String key) { return null; }
        int attempts;
        boolean denySend;
        public Intent registerReceiver(BroadcastReceiver r, IntentFilter f, String p, Handler h) {
            ++attempts;
            check("android.permission.WRITE_SECURE_SETTINGS".equals(p), "no unprotected retry");
            return super.registerReceiver(r, f, p, h);
        }
        public void sendBroadcast(Intent i) {
            if (denySend) throw new SecurityException("not allowed");
            check(i.flags == 0x40000000, "registered receivers only");
            super.sendBroadcast(i);
        }
        BroadcastReceiver receiver(String action) {
            for (Object[] item : registered) {
                if (action.equals(((IntentFilter) item[1]).action)) return (BroadcastReceiver) item[0];
            }
            throw new AssertionError("missing " + action);
        }
        void deliver(Intent intent) {
            receiver(intent.action).onReceive(this, intent);
        }
        Intent last() { return broadcasts.get(broadcasts.size() - 1); }
    }

    private static void set(Class<?> type, String name, Object value) throws Exception {
        Field f = type.getDeclaredField(name);
        f.setAccessible(true);
        f.set(null, value);
    }

    private static void expect(int state, long time) {
        long now = SystemClock.T;
        check(DanpungTunnel.projectionState(now) == state, "expected state " + state + " at " + now);
        check(DanpungTunnel.changedAt(now) == time, "expected original transition " + time);
        if (state != 0) check(DanpungTunnel.exitedAt(now) == -1, "no exit grace without an exit");
    }

    private static Intent edge(boolean inside) {
        return new Intent(OEM).putExtra("state", inside);
    }

    private static Intent sample(int side, long epoch, int n, int state, long at, long sent) {
        return new Intent(SAMPLE).putExtra("v", 1).putExtra("gen", 7).putExtra("side", side)
                .putExtra("epoch", epoch).putExtra("seq", n).putExtra("state", state)
                .putExtra("at", at).putExtra("sent", sent);
    }

    private static void exercise(int side) throws Exception {
        App phone = new App(), nav = new App();
        Handler thread = new Handler(Looper.getMainLooper());
        Handler.Q.clear();
        SystemProperties.P.clear();
        SystemProperties.S.clear();
        SystemProperties.P.put(GEN, 7);
        SystemClock.T = 10000L;
        set(DanpungTunnel.class, "navi", null);
        set(DanpungTunnel.class, "projection", null);
        set(DanpungTrapBar.class, "application", phone);
        expect(-1, -1);
        nav.failRegister = phone.failRegister = true;
        DanpungTunnel.attachNavi(nav, thread);
        DanpungTunnel.attachProjection(side);
        Handler.runAll();
        check(phone.attempts == 1 && nav.attempts == 1 && phone.broadcasts.isEmpty(), "denied");
        nav.failRegister = phone.failRegister = false;
        DanpungTunnel.attachNavi(nav, thread);
        DanpungTunnel.attachNavi(nav, thread);
        Handler.runAll();
        check(nav.registered.size() == 2 && nav.registered.get(0)[3] == thread, "register Navi once");
        check(nav.broadcasts.size() == 2, "Navi restart invalidates both processes");
        Intent reset = nav.broadcasts.get(side - 1);
        nav.broadcasts.clear();

        nav.deliver(new Intent(OEM));
        nav.deliver(new Intent(OEM).putExtra("state", 0));
        nav.deliver(new Intent(OEM).putExtra("state", "true"));
        nav.receiver(OEM).onReceive(nav, new Intent("wrong").putExtra("state", false));
        check(nav.broadcasts.isEmpty(), "missing or wrong type is not exit");

        SystemClock.T = 12000L;
        nav.deliver(edge(true));
        SystemClock.T = 27000L;
        nav.deliver(edge(true));
        check(nav.broadcasts.size() == 2, "same value does not renew");
        check("com.google.android.projection.sink".equals(nav.broadcasts.get(0).pkg)
                && "com.daudio.app.dipo".equals(nav.broadcasts.get(1).pkg), "fixed recipients");
        Intent first = nav.broadcasts.get(side - 1);
        check(first.getLongExtra("at", -1L) == 12000L, "original stamp");
        if (side == 2) DanpungCpTurn.sessionCreated();
        else DanpungTunnel.attachProjection(side);
        DanpungTunnel.attachProjection(side);
        check(phone.registered.isEmpty(), "off the session callback");
        Handler.runAll();
        check(phone.registered.size() == 1 && phone.broadcasts.size() == 1, "one projection receiver");
        Intent ready = phone.last();
        check(READY.equals(ready.action) && "com.mnsoft.navi".equals(ready.pkg), "explicit request");
        phone.deliver(first);
        expect(-1, -1); // stale transport
        nav.deliver(ready);
        Intent replay = nav.last();
        check(replay.getLongExtra("at", -1L) == 12000L && replay.getLongExtra("sent", -1L) == 27000L,
                "a fresh transport can carry an older transition");
        phone.deliver(replay);
        expect(1, 12000L);
        check(DanpungTunnel.projectionState(11999L) == -1 && DanpungTunnel.changedAt(11999L) == -1L, "future state");
        phone.deliver(replay);
        phone.deliver(new Intent(SAMPLE));
        phone.deliver(sample(side, 10000L, 2, 0, 13000L, 27000L).putExtra("gen", 6));
        phone.deliver(sample(side, 10000L, 2, 0, 13000L, 27000L).putExtra("v", 2));
        phone.deliver(sample(3-side, 10000L, 2, 0, 13000L, 27000L));
        phone.deliver(sample(side, 10000L, 2, 0, 13000L, 27001L));
        phone.deliver(sample(side, 10000L, 2, 0, 11000L, 27000L));
        phone.deliver(sample(side, 10000L, 2, -1, 13000L, 27000L));
        phone.deliver(sample(side, 10000L, 2, 0, 27001L, 27000L));
        phone.deliver(sample(side, 10000L, 2, 0, 13000L, 27000L).putExtra("at", "bad"));
        phone.deliver(reset.putExtra("sent", 27000L));
        expect(1, 12000L);

        SystemClock.T = 28000L;
        nav.broadcasts.clear();
        nav.deliver(edge(false));
        Intent exit = nav.broadcasts.get(side - 1);
        phone.deliver(exit);
        expect(0, 28000L);
        check(DanpungTunnel.exitedAt(SystemClock.T) == 28000L, "real exit");
        nav.deliver(edge(false));
        phone.deliver(exit);
        check(DanpungTunnel.exitedAt(SystemClock.T) == 28000L, "repeat cannot renew exit");
        phone.deliver(replay);
        expect(0, 28000L);
        nav.deliver(edge(true));
        phone.deliver(nav.broadcasts.get(2 + side - 1));
        phone.deliver(exit);
        expect(1, 28000L); // two transitions in the same millisecond, newest sequence wins
        SystemClock.T = 29000L;
        phone.deliver(sample(side, 10000L, 4, 1, 29000L, 29000L));
        expect(1, 28000L);

        set(DanpungTunnel.class, "navi", null);
        nav = new App();
        DanpungTunnel.attachNavi(nav, thread);
        Handler.runAll();
        phone.deliver(nav.broadcasts.get(side - 1));
        phone.deliver(exit);
        expect(-1, -1); // delayed message from the previous Navi process
        nav.broadcasts.clear();
        SystemClock.T = 30000L;
        nav.deliver(edge(false));
        phone.deliver(nav.broadcasts.get(side - 1));
        expect(0, 30000L);
        check(DanpungTunnel.exitedAt(SystemClock.T) == -1, "initial outside is not an exit");
        SystemProperties.P.put(STOP, 1);
        expect(-1, -1);
        nav.deliver(edge(true));
        check(nav.broadcasts.size() == 2, "ignore while parked");
        SystemProperties.P.put(GEN, 8);
        SystemProperties.P.remove(STOP);
        phone.deliver(nav.broadcasts.get(side - 1));
        expect(-1, -1);
        SystemClock.T = 33000L;
        nav.denySend = true;
        nav.deliver(edge(true));
        expect(-1, -1);
        nav.denySend = false;
        DanpungTunnel.attachProjection(side);
        Handler.runAll();
        nav.deliver(phone.last());
        phone.deliver(nav.last());
        expect(1, 33000L);
        check(phone.registered.size() == 1, "reconnect reuses a single receiver");
        SystemClock.T = 35000L;
        nav.deliver(edge(false));
        SystemClock.T = 39000L;
        set(DanpungTunnel.class, "projection", null);
        phone = new App(); // the previous process and its registered receivers are gone
        set(DanpungTrapBar.class, "application", phone);
        DanpungTunnel.attachProjection(side);
        Handler.runAll();
        nav.deliver(phone.last());
        phone.deliver(nav.last());
        expect(0, 35000L);
        check(DanpungTunnel.exitedAt(SystemClock.T) == 35000L, "late replay preserves exit time");
        SystemProperties.P.put(GEN, 9);
        expect(-1, -1);
    }

    private static void lostExit(int side) throws Exception {
        App phone = new App(), nav = new App();
        Handler thread = new Handler(Looper.getMainLooper());
        Handler.Q.clear();
        SystemProperties.P.clear();
        SystemProperties.S.clear();
        SystemProperties.P.put(GEN, 7);
        SystemClock.T = 10000L;
        set(DanpungTunnel.class, "navi", null);
        set(DanpungTunnel.class, "projection", null);
        set(DanpungTrapBar.class, "application", phone);
        DanpungTunnel.attachNavi(nav, thread);
        DanpungTunnel.attachProjection(side);
        Handler.runAll();
        nav.broadcasts.clear();
        phone.broadcasts.clear();
        nav.deliver(edge(true));
        phone.deliver(nav.broadcasts.get(side - 1));
        expect(1, 10000);

        // Discard the first actual exit. Replaying a state never invents a new transition.
        SystemClock.T = 50000L;
        nav.broadcasts.clear();
        nav.deliver(edge(false));
        Intent lost = nav.broadcasts.get(side - 1);
        expect(1, 10000);
        nav.broadcasts.clear();
        SystemClock.T = 50500L;
        Handler.runAll();
        check(nav.broadcasts.size() == 2 && Handler.Q.isEmpty(), "one recovery relay for both readers");
        phone.deliver(nav.broadcasts.get(side - 1));
        phone.deliver(lost);
        expect(0, 50000);
        check(DanpungTunnel.exitedAt(SystemClock.T) == 50000, "recovered exit time");

        // A blocked projection looper can receive both broadcasts after transport expiry.
        SystemClock.T = 60000L;
        nav.broadcasts.clear();
        nav.deliver(edge(true));
        phone.deliver(nav.broadcasts.get(side - 1));
        SystemClock.T = 70000L;
        nav.broadcasts.clear();
        nav.deliver(edge(false));
        SystemClock.T = 70500L;
        Handler.runAll();
        SystemClock.T = 76000L;
        for (int i = side - 1; i < nav.broadcasts.size(); i += 2) phone.deliver(nav.broadcasts.get(i));
        expect(1, 60000);
        Handler.runAll();
        check(phone.broadcasts.size() == 1 && READY.equals(phone.last().action), "one fresh request");
        nav.deliver(phone.last());
        Intent answer = nav.last();
        phone.deliver(answer);
        expect(0, 70000);
        check(DanpungTunnel.exitedAt(SystemClock.T) == 70000, "fresh reply keeps transition");
        SystemClock.T = 83000L;
        phone.deliver(answer);
        Handler.runAll();
        check(phone.broadcasts.size() == 1, "no stale feedback loop");

        // A second tunnel takes priority over a pending retry, even in the same millisecond.
        nav.deliver(edge(true));
        nav.deliver(edge(false));
        nav.deliver(edge(true));
        phone.deliver(nav.broadcasts.get(nav.broadcasts.size() - 3 + side));
        nav.broadcasts.clear();
        SystemClock.T = 84000L;
        Handler.runAll();
        check(nav.broadcasts.isEmpty(), "pending exit cannot cross a new entry");
        expect(1, 83000);
        nav.deliver(edge(false));
        nav.broadcasts.clear();
        SystemProperties.P.put(GEN, 8);
        SystemClock.T = 85000L;
        Handler.runAll();
        check(nav.broadcasts.isEmpty(), "no delayed exit after ACC");
        expect(-1, -1);
    }

    public static void main(String[] args) throws Exception {
        int writes = SystemProperties.sets;
        exercise(1);
        exercise(2);
        lostExit(1);
        lostExit(2);
        check(SystemProperties.sets == writes, "no cross-UID property write needed");
        boolean aa = false, cp = false;
        for (String row : Log.LINES) {
            if (!row.contains("tunnel v=1 ")) continue;
            check(row.matches("I/DanpungTheme: tunnel v=1 ev=(register|receive|relay|ready) side=[012]"
                    + " gen=-?[0-9]+ seq=[0-9]+ state=(-1|0|1) age=-?[0-9]+ rc=[0-5]"), row);
            aa |= row.contains("ev=receive side=1 gen=7 seq=1 state=1 age=15000 rc=0");
            cp |= row.contains("ev=receive side=2 gen=7 seq=1 state=1 age=15000 rc=0");
        }
        check(aa && cp, "log both projection roles");
        System.out.println("HostTunnelTest " + checks + " checks");
    }
}
