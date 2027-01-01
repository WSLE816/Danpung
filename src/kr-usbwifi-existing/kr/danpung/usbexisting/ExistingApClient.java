package kr.danpung.usbexisting;

import android.net.Credentials;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import java.io.DataOutputStream;
import java.io.FileDescriptor;
import java.io.IOException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/** Worker-only credential IPC. Hooks read a short-lived volatile lease only. */
public final class ExistingApClient implements ThreadFactory {
    static final int STATE_STOCK = 0;
    static final int STATE_EXTERNAL_READY = 1;
    static final int STATE_EXTERNAL_PENDING = 2;
    static final int STATE_UNAVAILABLE = 3;

    interface Runtime {
        long now();
        String discovery();
        ApLease fetch(int role) throws Exception;
        void post(Runnable action);
        void cancel();
    }
    interface StateListener { void stateChanged(int beforeState, int afterState, ApLease before, ApLease after); }
    private static volatile Runtime runtime=new AndroidRuntime();
    private static volatile ApLease lease;
    private static volatile int leaseCycle;
    private static volatile StateListener stateListener;
    private static volatile int role;
    private static volatile int lastState=STATE_STOCK;
    private static volatile boolean running, everExternal;
    private static volatile long lifecycle;
    // A service can be rebound without replacing its worker. Only the most
    // recent sample of the current subscription may publish a result.
    private static long revision;
    // AP generations are local. Neither provider data nor credentials leave this client.
    private static int publishedRole, observedRoute;
    private static long routeGeneration;
    private static Thread worker;
    private static boolean manual;
    // Nonsecret discovery hints only. The worker always rereads the property
    // and authenticates the provider before publishing an external lease.
    private static int[] poll = new int[11];

    private final String workerName;
    private ExistingApClient(String name) { workerName = name; }

    @Override public Thread newThread(Runnable task) {
        Thread worker = new Thread(task, workerName);
        worker.setDaemon(true);
        return worker;
    }

    static ScheduledThreadPoolExecutor deadlines(String name) {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, new ExistingApClient(name));
        executor.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        // All deadlines are 750ms or shorter. No permanent timer thread after idle.
        executor.setKeepAliveTime(2, TimeUnit.SECONDS);
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    public static void start(int requestedRole) {
        if(requestedRole<1||requestedRole>4)return;
        Thread previous,next;
        long sample;
        synchronized(ExistingApClient.class){
            if(running&&role==requestedRole)return;
            previous=worker;role=requestedRole;running=true;lifecycle++;
            poll = new int[11];
            sample=++revision;
            final long token=lifecycle;
            next=manual?null:new Thread(new Runnable(){public void run(){
                while(running&&lifecycle==token){
                    pollOnce(token);
                    awaitPoll(token);
                }
            }},"Danpung-existing-AP");
            worker=next;if(next!=null)next.setDaemon(true);
        }
        runtime.cancel();if(previous!=null)previous.interrupt();publish(null,sample,WirelessPolicy.powerCycle());
        if(next!=null)next.start();
    }

    private static synchronized void awaitPoll(long token){
        if(!running||lifecycle!=token)return;
        long wait = WirelessPolicy.evaluate(902,0,0,0,poll,0,0);
        // If policy was stopped, block without polling until the next service check.
        if (wait != 0) try { ExistingApClient.class.wait(wait > 0 ? wait : 1000L); }
        catch (InterruptedException ignored) { }
        if (lifecycle == token) WirelessPolicy.evaluate(902,1,0,0,poll,0,0);
    }

    private static synchronized void requestPoll(long token, int[] gate, long now) {
        if (!running || lifecycle != token || worker == null || lease != null || gate == null) return;
        if (WirelessPolicy.evaluate(902,2,(int)now,(int)(now >>> 32),poll,ApLease.pair(gate,1),ApLease.pair(gate,3)) == 1)
            ExistingApClient.class.notifyAll();
    }

    public static void stop() {
        Thread previous;
        long sample;
        synchronized(ExistingApClient.class){bindRoute(0);running=false;role=0;lifecycle++;sample=++revision;previous=worker;worker=null;}
        runtime.cancel();if(previous!=null)previous.interrupt();
        publish(null,sample,WirelessPolicy.powerCycle());
    }

    static synchronized void listenState(StateListener value){
        if(stateListener==value)return;
        stateListener=value;
        revision++;
    }
    private static void publishRoute(int source,int route){
        try { WirelessPolicy.publish(3+source,++routeGeneration,route); } catch(Throwable ignored) { }
    }
    static synchronized void bindRoute(int requestedRole){
        if(publishedRole!=0&&publishedRole!=requestedRole)publishRoute(publishedRole,0);
        publishedRole=requestedRole;
        if(requestedRole!=0)publishRoute(requestedRole,role==requestedRole&&running?observedRoute:0);
    }
    private static synchronized void resyncRoute(long sample){
        if(sample!=revision||!running||publishedRole==0||publishedRole!=role)return;
        try {
            if(WirelessPolicy.needsResync(3+role))WirelessPolicy.publish(3+role,routeGeneration,observedRoute);
        } catch(Throwable ignored) { }
    }
    // Called at the same revision commit as the consumer listener. Do not turn a fallback
    // to OEM control into evidence that a stock AP was actually present.
    private static void observeRoute(int[] discovery,int state,boolean changed){
        int route=WirelessPolicy.decide(101,state,discovery==null?-1:discovery[7],running?1:0);
        if(route<0)route=0;
        if(!changed&&observedRoute==route){resyncRoute(revision);return;}
        observedRoute=route;
        if(publishedRole!=0&&publishedRole==role)publishRoute(role,route);
    }
    static boolean post(Runnable action){
        try { runtime.post(action);return true; }
        catch(RuntimeException refused) { return false; }
    }
    static long now(){return runtime.now();}
    static boolean attempted(){return everExternal;}

    static int classifyState(String text, long now, ApLease lease, boolean everExt) {
        return classify(ApLease.observe(text,now,lease),lease,everExt);
    }

    private static int classify(int[] discovery, ApLease lease, boolean everExt) {
        // 8,9: retired or absent, 10,11: still observed. Odd = previously external.
        if(discovery!=null) return discovery[(lease==null?8:10)+(everExt?1:0)];
        int state=WirelessPolicy.decide(30,-1,0,0,everExt?1:0);
        return state<0?STATE_UNAVAILABLE:state;
    }

    static int state() {
        int cycle=WirelessPolicy.powerCycle();
        if(cycle<0)return STATE_UNAVAILABLE;
        long token=lifecycle;
        Runtime r=runtime;
        ApLease value=running?lease:null;
        String discovery;
        long now;
        try { discovery=r.discovery(); now=r.now(); } catch(Throwable ignored) { discovery=""; now=-1L; }
        int[] hint=ApLease.observe(discovery,now,value);
        ApLease live=current(value,hint);
        int state=classify(hint,live,everExternal);
        if(cycle!=WirelessPolicy.powerCycle()||token!=lifecycle)return STATE_UNAVAILABLE;
        if(state==STATE_EXTERNAL_PENDING&&ApLease.has(hint,ApLease.FETCHABLE))
            requestPoll(token,hint,now);
        return state;
    }

    /** Only the provider's fresh, nonsecret READY gate permits a socket open. */
    static void pollOnce() {pollOnce(lifecycle);}
    private static void pollOnce(long token) {
        int cycle=WirelessPolicy.powerCycle();
        // Keep only the original resume check. Never poll discovery or credentials in a parked cycle.
        if(cycle<0&&lastState==STATE_UNAVAILABLE&&lease==null)return;
        Runtime r;
        int who;
        long sample;
        synchronized(ExistingApClient.class){
            if(!running||role==0||lifecycle!=token)return;
            sample=++revision;
            r=runtime;who=role;
        }
        if(cycle<0){publish(null,sample,null,-1L,cycle);return;}
        ApLease next=null;
        try {
            String discovery=r.discovery();
            long now=r.now();
            ApLease live=cycle==leaseCycle?lease:null;
            int[] gate=ApLease.observe(discovery,now,live);
            if(!ApLease.has(gate,ApLease.FETCHABLE)){publish(null,sample,gate,now,cycle);return;}
            synchronized(ExistingApClient.class){
                if(!running||sample!=revision||token!=lifecycle)return;
                if (WirelessPolicy.evaluate(902,3,0,0,poll,ApLease.pair(gate,1),ApLease.pair(gate,3)) != 1) return;
            }
            if(cycle!=WirelessPolicy.powerCycle()){publish(null,sample,gate,now,cycle);return;}
            if(live==lease&&leaseCycle==cycle&&ApLease.has(gate,ApLease.REUSABLE)){resyncRoute(sample);return;}
            ApLease reply=r.fetch(who);
            if(reply!=null&&WirelessPolicy.decide(558,reply.epoch==ApLease.pair(gate,1)?1:0,
                    reply.generation==ApLease.pair(gate,3)?1:0)==1)next=reply;
        } catch(Throwable ignored) { }
        publish(next,sample,cycle);
    }

    /** Session-time observation must never invalidate a lease or dispatch a pending hotspot request. */
    public static ApLease peekLease() {
        try { return lookup(false); }
        catch (Throwable unavailable) { return null; }
    }

    public static boolean externalOwned() {
        Runtime r=runtime;
        try{
            return classifyState(r.discovery(),r.now(),running?lease:null,everExternal)!=STATE_STOCK;
        }catch(Throwable unavailable){return everExternal;}
    }

    public static ApLease current() { return lookup(true); }

    private static ApLease lookup(boolean retire) {
        Runtime r = runtime;
        ApLease value = lease;
        if (!running || value == null || (!retire && leaseCycle != WirelessPolicy.powerCycle())) return null;
        int[] hint = null;
        try {
            String text = r.discovery();
            hint = ApLease.observe(text, r.now(), value);
        } catch (Throwable ignored) { }
        if (retire) return current(value, hint);
        return usable(value, hint) ? value : null;
    }

    private static boolean usable(ApLease value,int[] discovery) {
        int flags=WirelessPolicy.bits(ApLease.has(discovery,ApLease.CURRENT),WirelessPolicy.available(),
                leaseCycle==WirelessPolicy.powerCycle(),running,lease==value);
        return WirelessPolicy.decide(557,flags)==1&&running&&lease==value;
    }

    private static ApLease current(ApLease value,int[] discovery) {
        if(value==null)return null;
        if(usable(value,discovery))return value;
        StateListener notify;
        int prevState,nextState;
        synchronized(ExistingApClient.class){
            if(lease!=value)return null;
            lease=null;
            prevState=lastState;
            nextState=classify(discovery,null,everExternal);
            lastState=nextState;
            observeRoute(discovery,nextState,true);
            notify=stateListener;
        }
        // Never call the application listener while holding the client monitor:
        // detach holds the application monitor before stopping this worker.
        if(notify!=null)try{notify.stateChanged(prevState,nextState,value,null);}catch(Throwable ignored){ }
        return null;
    }

    static boolean current(ApLease value) {
        ApLease live=current();
        return value!=null&&value.sameGrant(live);
    }

    // Re-read the route on a negative hint: an external session can be
    // revoked between the original lookup and a pending request.
    static int deferPlan() {
        int route=state();
        return WirelessPolicy.decide(904,route,everExternal?1:0,
                route==STATE_EXTERNAL_PENDING?route:state(),1);
    }

    private static void publish(ApLease next,long sample,int cycle) {
        Runtime r=runtime;
        String discovery="";
        long now=-1L;
        try { discovery=r.discovery(); now=r.now(); } catch(Throwable ignored) { }
        // An IPC reply requires a fresh property and clock sample. Never reuse the pre-IPC hint.
        publish(next,sample,ApLease.observe(discovery,now,next),now,cycle);
    }
    private static void publish(ApLease next,long sample,int[] discovery,long now,int cycle) {
        ApLease before;
        boolean changed;
        int prevState,nextState;
        StateListener notify;
        synchronized(ExistingApClient.class){
            if(sample!=revision||next!=null&&!running)return;
            before=lease;
            prevState=lastState;
            int current=WirelessPolicy.powerCycle();
            int previous=WirelessPolicy.bits(before!=null,leaseCycle==current,
                    before!=null&&before.sameTransport(next),before!=null&&before.fresh(now));
            int flags=(current>=0?1:0)|(cycle==current?2:0)|(next!=null&&ApLease.has(discovery,ApLease.CURRENT)?4:0)
                    |(ApLease.has(discovery,ApLease.ANNOUNCED)?8:0)|(everExternal?16:0);
            int result=WirelessPolicy.decide(903,discovery==null?-1:discovery[7],previous,flags,prevState);
            nextState=result<0?STATE_UNAVAILABLE:result&3;
            next=nextState==STATE_EXTERNAL_READY?next.publish((result&4)==0?before:null):null;
            changed=result<0?before!=null:(result&4)!=0;
            if(leaseCycle!=current){
                lease=null;
                leaseCycle=current;
                poll = new int[11];
            }
            lease=next;if(next!=null)everExternal=true;
            lastState=nextState;
            observeRoute(discovery,nextState,changed);
            notify=(result < 0 ? changed || prevState != nextState : (result & 8) != 0) ? stateListener : null;
        }
        if(notify!=null)try{notify.stateChanged(prevState,nextState,before,next);}catch(Throwable ignored){ }
    }

    private static final Object CLOSE_LOCK = new Object();

    // Cancellation, the watchdog and normal completion can all arrive together.
    static void closeSocket(LocalSocket socket) {
        if (socket == null) return;
        synchronized (CLOSE_LOCK) {
            FileDescriptor fd = null;
            try { fd = socket.getFileDescriptor(); } catch (Throwable ignored) { }
            try { socket.close(); } catch (Throwable ignored) { }
            WirelessPolicy.finishSocketClose(fd);
        }
    }

    /** No file, process, shell, network-interface mutation or credential logging exists here. */
    private static final class AndroidRuntime implements Runtime {
        private LocalSocket pending;
        private ScheduledThreadPoolExecutor watchdog;
        private Handler main;
        public long now(){return SystemClock.elapsedRealtime();}
        public String discovery(){
            try { return WirelessPolicy.property(ApLease.PROPERTY); }
            catch (Throwable unavailable) { return ""; }
        }
        public ApLease fetch(int role)throws Exception {
            int timing = WirelessPolicy.decide(905,0,0,0,0,0,0);
            if (timing <= 0) throw new IOException("provider unavailable");
            final LocalSocket socket=new LocalSocket();
            ScheduledFuture<?> deadline=null;
            try{
                synchronized(this){
                    if(watchdog==null)watchdog=deadlines("Danpung-AP-deadline");
                    deadline=watchdog.schedule(new Runnable(){public void run(){closeSocket(socket);}},
                            timing >>> 16,TimeUnit.MILLISECONDS);
                    pending=socket;
                }
                // Exact Korean connect(endpoint,timeout) throws UnsupportedOperationException, and
                // KitKat setSoTimeout() before connect() throws IOException("socket not created").
                // A worker and watchdog-bound close provide the connect deadline; setSoTimeout runs after connect.
                socket.connect(new LocalSocketAddress(ApLease.SOCKET,LocalSocketAddress.Namespace.ABSTRACT));
                socket.setSoTimeout(timing & 65535);
                Credentials peer=socket.getPeerCredentials();
                if(peer==null||peer.getUid()!=0)throw new IOException("provider identity rejected");
                DataOutputStream out=new DataOutputStream(socket.getOutputStream());
                out.writeInt(ApLease.MAGIC);out.writeInt(ApLease.VERSION);out.writeInt(role);out.flush();
                ApLease value=ApLease.parse(socket.getInputStream(),peer.getUid());
                if(value!=null&&!value.fresh(now()))throw new IOException("provider lease rejected");
                return value;
            }finally{
                if(deadline!=null)deadline.cancel(false);
                closeSocket(socket);
                synchronized(this){
                    if(pending==socket)pending=null;
                    if(watchdog!=null)watchdog.purge();
                }
            }
        }
        public void post(Runnable action){
            if(main==null)main=new Handler(Looper.getMainLooper());
            if(!main.post(action))throw new java.util.concurrent.RejectedExecutionException();
        }
        public void cancel(){
            LocalSocket socket;
            synchronized(this){
                socket=pending;pending=null;
                if(watchdog!=null){watchdog.shutdown();watchdog=null;}
            }
            if(socket!=null)closeSocket(socket);
        }
    }
}
