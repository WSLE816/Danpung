// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.usbexisting;

import static kr.danpung.usbexisting.WirelessPolicy.property;
import static kr.danpung.usbexisting.WirelessPolicy.putProperty;

import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Handler;
import android.os.SystemClock;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Android receiver and DCore socket boundary. No names or addresses in diagnostics. */
public final class MapActions {
    private MapActions() {}
    private static final int AA = 1, CP = 2;
    private static final String DEST = "sys.danpung.dest";
    private static final AtomicInteger sequence = new AtomicInteger();
    private static volatile Object aaService;
    // Registration belongs to createCarPlay. It may span several sessions
    // on that service, but must not keep a destroyed service alive.
    // Use one lock for the endpoint and the capabilities declared to
    // this particular CarPlay service, even across synchronous callbacks.
    private static WeakReference<Object> knobEndpoint;
    private static int knobCapabilities;
    private static volatile Link current;
    private static String claimed;

    private static boolean electric() {
        return WirelessPolicy.decide(311, 0) == 1;
    }

    public static synchronized void service(Object svc) {
        if (aaService!=null && aaService!=svc && current!=null && current.source==AA) current=null;
        aaService=svc;
    }

    public static int[] registerGpmInput(Object input, Object owner, Class<?> gate, int[] stock) {
        try {
            int[] keys = null;
            int settings = WirelessPolicy.mapAction(310, 0, 0, 0, 0, 0, 0);
            int dev = settings & 1;
            if (stock != null && stock.length == 9) {
                int[] list = Arrays.copyOf(stock, 11);
                long n = WirelessPolicy.evaluate(301, dev, stock.length, (settings >>> 1) & 1, list, 0L, 0L);
                if (n == list.length) keys = list;
            }
            new Gpm(input, owner, gate, keys == null ? 0 : keys.length).start();
            if (dev == 1) trace("aa,keys," + (keys == null ? 0 : keys.length));
            if (keys != null) return keys;
        } catch (Throwable unavailable) { stop(input); }
        return stock;
    }

    public static synchronized int knob(Object cp) {
        knobEndpoint = null;
        try {
            int settings = WirelessPolicy.mapAction(310, 0, 0, 0, 0, 0, 0);
            int dev = settings & 1;
            knobCapabilities = settings >>> 2;
            if (knobCapabilities != 0 && cp != null) knobEndpoint = new WeakReference<Object>(cp);
            if (dev == 1) trace("cp,knob," + (knobEndpoint == null ? 0 : 1));
            return knobEndpoint == null ? 0 : knobCapabilities;
        } catch (Throwable unavailable) { knobEndpoint = null; return 0; }
    }

    public static synchronized void attachCarPlayInput(Object cp, Class<?> gate, Object handler) {
        try {
            new Dipo(cp, gate, (Handler)handler,
                    knobEndpoint != null && knobEndpoint.get() == cp ? knobCapabilities : 0).start();
        } catch (Throwable unavailable) { stop(cp); }
    }

    /** Called after the owner attributes a terminal notification. The service
     * object can be reused, so retire only the exact registration we checked. */
    public static void cpEnded(Object cp) {
        Link state = current;
        if (state == null || state.source != CP || state.endpoint != cp) return;
        try {
            if (Boolean.TRUE.equals(state.guard.getMethod("labAttached", Object.class).invoke(null, cp))) return;
        } catch (Throwable unavailable) { /* Drop an unverifiable registration. */ }
        synchronized (MapActions.class) {
            if (current == state) current = null;
        }
    }

    public static synchronized void stop(Object owner) {
        if (current != null && (current.endpoint == owner || aaService == owner)) current = null;
        if (aaService == owner) aaService = null;
    }

    public static boolean key(Object service, int action, int flags, int code, boolean handled) {
        try {
            if (WirelessPolicy.mapAction(300, code, action, 0, 0, 0, 0) == 0) return false;
            Link state = current;
            return state != null && state.button(service, action, flags, code, handled);
        } catch (Throwable unavailable) { return false; }
    }

    private static void trace(String record) {
        try { android.util.Log.i("DanpungLane", "labkey v=2 " + record); }
        catch (Throwable unavailable) {}
    }

    private static synchronized boolean claim(Link state, String lease) {
        if (current != state || lease.equals(claimed)) return false;
        claimed = lease;
        return true;
    }

    // Each firmware process instantiates only its own adapter. The input
    // sequence, the Rust decisions and the EV socket have one implementation.
    private abstract static class Link implements Runnable {
        final Object endpoint;
        final Class<?> guard;
        final int source, registered;
        final int[] buttons = new int[48];
        private long pressedSession;
        private Object pressedWindow;

        Link(int kind, Object endpoint, Class<?> guard, int keys) {
            source = kind;
            this.endpoint = endpoint;
            this.guard = guard;
            registered = keys;
        }

        abstract Object window() throws Exception;
        abstract long inputSession() throws Exception;
        abstract boolean foreground(Object service) throws Exception;
        abstract int send(int op, int value, long id, Object display) throws Exception;
        abstract long token() throws Exception;
        abstract String deliver(String lease, long token, byte[] payload, long queued) throws Exception;

        final void start() {
            synchronized (MapActions.class) {
                current = this;
                if (!electric()) return;
                Thread worker = new Thread(this, "dp-lab-request");
                worker.setDaemon(true);
                worker.start();
            }
        }

        private int plan(int code) {
            return WirelessPolicy.mapAction(309, source, code, 0, 0, 0, 0);
        }

        final boolean button(Object service, int action, int flags, int code, boolean handled) throws Exception {
            long received=SystemClock.elapsedRealtime();
            int decision = plan(code);
            int m = decision & 65535, proof = decision >>> 16;
            boolean sample=!handled && proof>0;
            String watch=proof==1 ? property("sys.danpung.near") : "";
            Object display=sample?window():null;
            long id=sample?inputSession():0;
            boolean active = !handled && m != 0 && foreground(service) && decision == plan(code);
            boolean changed=sample && (display==null || id==0 || id!=inputSession() || display!=window());
            synchronized (buttons) {
                if (current != this) return false;
                buttons[0] = code;
                buttons[1] = action;
                buttons[2] = flags;
                // A pending station click belongs to the exact DCore query.
                if (watch.length()==16) {
                    for (int i=0; i<16; i++) buttons[6+i]=watch.charAt(i);
                } else buttons[6]=-1;
                boolean different=sample && action==1 && (pressedSession!=id || pressedWindow!=display);
                int op = (int)WirelessPolicy.evaluate(300, source, m, registered, buttons,
                        action==0?received:SystemClock.elapsedRealtime(), WirelessPolicy.bits(active,changed,different));
                if (op <= 0) return false;
                if (op==3) { pressedSession=id; pressedWindow=display; }
                int event = buttons[47];
                int status = 0;
                if (op == 6 || op == 7 || op == 12) {
                    if (decision != plan(code)) { buttons[3] = 0; return false; }
                    try { status = emit(op, buttons[5], id, display); }
                    catch (Throwable unavailable) { status = 0; }
                }
                synchronized (MapActions.class) {
                    long result = WirelessPolicy.evaluate(303, source, op, status, buttons,
                            sequence.incrementAndGet(), current == this && event == buttons[47] ? ((long)m << 1) : 1L);
                    if (result < 0) return (status & 1) != 0;
                    if ((result & 2) != 0 && (result >>> 3) <= buttons.length - 12) {
                        String record = new String(buttons, 6, (int)(result >>> 3));
                        trace(record);
                        try {
                            if ((result & 4) != 0 && watch.equals(property("sys.danpung.near")) && decision == plan(code)
                                    && current == this && event == buttons[47])
                                putProperty("sys.danpung.pick", watch+":"+record);
                            if (current == this && event == buttons[47]) putProperty("sys.danpung.key", record);
                        } catch (Throwable ignored) {}
                    }
                    return (result & 1) != 0;
                }
            }
        }

        private int emit(int op, int value, long id, Object display) throws Exception {
            synchronized (MapActions.class) {
                return current == this ? send(op, value, id, display) : 0;
            }
        }

        public void run() {
            while (current == this) {
                try {
                    if (!electric()) return;
                    String lease = property(DEST);
                    if (lease.length()!=0 && live(lease,-1)
                            && WirelessPolicy.packet(306,source,0,0,lease.getBytes("UTF-8"))!=null
                            && claim(this,lease))
                        exchange(lease);
                    Thread.sleep(700L);
                } catch (Throwable unavailable) {
                    try { Thread.sleep(700L); } catch (InterruptedException done) { return; }
                }
            }
        }

        final boolean live(String lease,long queued) throws Exception {
            int flags=WirelessPolicy.bits(lease.equals(property(DEST)),current==this);
            long now=SystemClock.elapsedRealtime();
            return WirelessPolicy.mapAction(312,source,flags,0,0,now,queued<0?now:queued)==1;
        }

        private void exchange(String lease) throws Exception {
            LocalSocket socket = new LocalSocket();
            byte[] line = new byte[324];
            try {
                socket.connect(new LocalSocketAddress("dp105." + lease, LocalSocketAddress.Namespace.ABSTRACT));
                if (socket.getPeerCredentials().getUid()!=0 || !live(lease,-1)) return;
                socket.setSoTimeout(15000);
                long token = token();
                OutputStream out = socket.getOutputStream();
                int status = token > 0 ? 1 : source == CP ? 0 : (int)token;
                byte[] hello = WirelessPolicy.packet(307, source, status, 0, new byte[0]);
                if (hello == null) return;
                out.write(hello);
                if (token <= 0) return;
                InputStream in = socket.getInputStream();
                int n = 0;
                while (n < line.length) {
                    int ch = in.read();
                    if (ch < 0) return;
                    if (ch == 10) break;
                    line[n++]=(byte)ch;
                }
                String result = "failed";
                try {
                    byte[] payload=WirelessPolicy.packet(302,source,n,0,line);
                    if (payload != null) {
                        long queued = SystemClock.elapsedRealtime();
                        result = live(lease,queued) ? deliver(lease,token,payload,queued) : "stale";
                    }
                } catch (Throwable ignored) {}
                out.write((result + "\n").getBytes("US-ASCII"));
            } finally {
                Arrays.fill(line,(byte)0);
                socket.close();
            }
        }
    }

    private static final class Gpm extends Link {
        private final Object receiver;
        private java.lang.reflect.Field field;

        Gpm(Object input, Object receiver, Class<?> guard, int keys) {
            super(AA, input, guard, keys);
            this.receiver = receiver;
        }

        Object window() throws Exception { return guard.getMethod("labWindow").invoke(null); }
        // InputSource can replace its native endpoint without replacing the VM object.
        long inputSession() throws Exception {
            if (field == null) {
                java.lang.reflect.Field found = endpoint.getClass().getDeclaredField("mNativeInputSource");
                found.setAccessible(true);
                field = found;
            }
            return field.getLong(endpoint);
        }

        boolean foreground(Object service) throws Exception {
            if (current != this || service == null || aaService != service) return false;
            Class<?> type = service.getClass();
            return Boolean.TRUE.equals(guard.getMethod("labForeground").invoke(null))
                    && Boolean.FALSE.equals(type.getMethod("isAvOff").invoke(service))
                    && Boolean.TRUE.equals(type.getMethod("isGSATerminated").invoke(service))
                    && Boolean.TRUE.equals(type.getMethod("isCurrentGpmMode", Boolean.TYPE).invoke(service, true))
                    && Boolean.TRUE.equals(guard.getMethod("labForeground").invoke(null))
                    && aaService == service && current == this;
        }

        int send(int op, int value, long id, Object display) throws Exception {
            Class<?> type = endpoint.getClass();
            // stop() takes the emit monitor before nativeShutdown. Keep the OEM
            // monotonic timestamps and check the status lost in the void wrappers.
            long original = inputSession();
            if (original == 0L || (display!=null && (original!=id || display!=window()))) return 0;
            int first, up = 0;
            if (op == 6) {
                Method key = type.getDeclaredMethod("nativeSendKeyEvent", Long.TYPE, Integer.TYPE, Boolean.TYPE, Integer.TYPE);
                key.setAccessible(true);
                first = (Integer)key.invoke(endpoint, SystemClock.elapsedRealtimeNanos(), value, true, 0);
                boolean same = current == this && inputSession() == original;
                up = WirelessPolicy.mapAction(307,AA,op,first,same ? 1 : 0,0,0) == 1
                        ? (Integer)key.invoke(endpoint, SystemClock.elapsedRealtimeNanos(), value, false, 0) : -1;
            } else {
                Method relative = type.getDeclaredMethod("nativeSendRelativeEvent", Long.TYPE, Integer.TYPE, Integer.TYPE);
                relative.setAccessible(true);
                first = (Integer)relative.invoke(endpoint, SystemClock.elapsedRealtimeNanos(), 65536, value);
            }
            return WirelessPolicy.mapAction(308, AA, first, up, 0, 0, 0);
        }

        long token() throws Exception { return intent(0, null, null); }

        private int intent(int token,byte[] frame,Callable<Boolean> check) throws Exception {
            return ((Integer)guard.getMethod("labDestination",Object.class,Integer.TYPE,byte[].class,Callable.class)
                    .invoke(null,receiver,token,frame,check)).intValue();
        }

        String deliver(final String lease, long token, byte[] payload, final long queued) throws Exception {
            if(token<=0)return "unsupported";
            final Object service=aaService;
            final Object resume=window();
            if(resume==null||!foreground(service))return "stale";
            Callable<Boolean> valid=new Callable<Boolean>(){
                public Boolean call() throws Exception {
                    return resume==window()&&service==aaService&&live(lease,queued);
                }
            };
            return intent((int)token,payload,valid)==1?"sent":"stale";
        }
    }

    private static final class Dipo extends Link {
        private final Handler queue;

        Dipo(Object endpoint, Class<?> guard, Handler queue, int keys) {
            super(CP, endpoint, guard, keys);
            this.queue = queue;
        }

        Object window() { return endpoint; }
        long inputSession() throws Exception { return (Long)guard.getMethod("knobGeneration").invoke(null); }

        boolean foreground(Object service) throws Exception {
            return current == this && Boolean.TRUE.equals(guard.getMethod("labForeground", Object.class, Object.class)
                    .invoke(null, service, endpoint));
        }

        int send(int op, int value, long id, Object display) throws Exception {
            if (op == 12) {
                return ((Integer)guard.getMethod("labZoom", Object.class, Integer.TYPE)
                        .invoke(null, endpoint, value)).intValue();
            }
            // OEM onKnob starts one thread per report. Send in order, including the release.
            Method send = endpoint.getClass().getDeclaredMethod("TccCarPlayNativeMethod_OnKnob", Boolean.TYPE,
                    Boolean.TYPE, Boolean.TYPE, Integer.TYPE, Integer.TYPE, Integer.TYPE);
            send.setAccessible(true);
            if (display!=null && id!=inputSession()) return 0;
            Object first = send.invoke(endpoint, buttons[6] != 0, buttons[7] != 0, buttons[8] != 0,
                    buttons[9], buttons[10], buttons[11]);
            int status = Integer.valueOf(0).equals(first) ? 0 : -1;
            Object up = WirelessPolicy.mapAction(307,CP,op,status,
                    current == this && (display==null || id==inputSession()) ? 1 : 0,0,0) == 1
                    ? send.invoke(endpoint, false, false, false, 0, 0, 0) : null;
            return WirelessPolicy.mapAction(308,CP,status,Integer.valueOf(0).equals(up) ? 0 : -1,0,0,0);
        }

        long token() throws Exception {
            return ((Long)guard.getMethod("labSession", Object.class).invoke(null, endpoint)).longValue();
        }

        String deliver(final String lease, final long token, final byte[] payload, final long queued) throws Exception {
            if (queue == null) return "unsupported";
            final CountDownLatch done = new CountDownLatch(1);
            final String[] result = {"stale"};
            if (!queue.post(new Runnable() {
                public void run() {
                    try {
                        if (!foreground(null) || token() != token) return;
                        Method send = endpoint.getClass().getDeclaredMethod("TccCarPlayNativeMethod_RequestUI", String.class);
                        send.setAccessible(true);
                        if (token()!=token || !live(lease,queued)) return;
                        result[0] = Integer.valueOf(0).equals(send.invoke(endpoint, new String(payload, "US-ASCII")))
                                ? "sent" : "failed";
                    } catch (Throwable unavailable) { result[0] = "failed"; }
                    finally { done.countDown(); }
                }
            })) return "failed";
            return done.await(1500L, TimeUnit.MILLISECONDS) ? result[0] : "stale";
        }
    }
}
