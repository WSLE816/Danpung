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
import java.lang.reflect.Method;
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
    private static boolean pollRequested;
    private static long sampledEpoch, sampledGeneration, hintedEpoch, hintedGeneration, hintedAt;

    // Use monotonic delays even when the vehicle clock is corrected at boot.
    // Keep socket cancellation independent of a blocked projection callback.
    // Only the factory needs an instance. Session state belongs to the service.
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
            pollRequested=false;
            sampledEpoch=sampledGeneration=hintedEpoch=hintedGeneration=0;
            hintedAt=-1L;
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
        if(!pollRequested){
            try{ExistingApClient.class.wait(1000L);}catch(InterruptedException ignored){ }
        }
        if(lifecycle==token)pollRequested=false;
    }

    private static synchronized void requestPoll(long token,long[] gate,long now){
        if(!running||lifecycle!=token||worker==null||lease!=null||gate==null)return;
        int wake=WirelessPolicy.decide(34,
                sampledEpoch==gate[0]&&sampledGeneration==gate[1]?1:0,
                hintedEpoch==gate[0]&&hintedGeneration==gate[1]?1:0,
                pollRequested?1:0,0,now,hintedAt);
        if(wake!=1)return;
        hintedEpoch=gate[0];hintedGeneration=gate[1];hintedAt=now;
        pollRequested=true;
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
    private static void observeRoute(long[] discovery,int state,boolean changed){
        int route=!running?0:state==STATE_EXTERNAL_READY?3:state==STATE_EXTERNAL_PENDING?2:
                state==STATE_UNAVAILABLE?4:discovery!=null&&discovery[3]==1?1:0;
        if(!changed&&observedRoute==route){resyncRoute(revision);return;}
        observedRoute=route;
        if(publishedRole!=0&&publishedRole==role)publishRoute(role,route);
    }
    static void post(Runnable action){runtime.post(action);}
    static long now(){return runtime.now();}
    static boolean attempted(){return everExternal;}

    static int classifyState(String text, long now, ApLease lease, boolean everExt) {
        return classify(ApLease.discovery(text,now),now,lease,everExt);
    }

    private static int classify(long[] discovery, long now, ApLease lease, boolean everExt) {
        boolean live=lease!=null&&lease.matches(discovery,now);
        boolean announced=discovery!=null&&discovery[2]>=0;
        int status=discovery==null?-1:(int)discovery[3];
        int state=WirelessPolicy.decide(30,status,announced?1:0,live?1:0,everExt?1:0,0L,0L);
        if(state>=0)return state;
        // No native policy: never approve an external transport, keep stock Wi-Fi available.
        return status==1||(!announced&&!everExt)?STATE_STOCK:STATE_UNAVAILABLE;
    }

    static int state() {
        if(WirelessPolicy.powerCycle()<0)return STATE_UNAVAILABLE;
        long token=lifecycle;
        Runtime r=runtime;
        ApLease value=running?lease:null;
        String discovery;
        long now;
        try { discovery=r.discovery(); now=r.now(); } catch(Throwable ignored) { discovery=""; now=-1L; }
        long[] hint=ApLease.discovery(discovery,now);
        ApLease live=current(value,hint,now);
        int state=classify(hint,now,live,everExternal);
        if(state==STATE_EXTERNAL_PENDING&&hint!=null&&hint[2]>0)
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
            long[] gate=ApLease.discovery(discovery,now);
            if(gate==null||gate[2]<=0){publish(null,sample,gate,now,cycle);return;}
            synchronized(ExistingApClient.class){
                if(!running||sample!=revision||token!=lifecycle)return;
                sampledEpoch=gate[0];sampledGeneration=gate[1];
                if(hintedEpoch==gate[0]&&hintedGeneration==gate[1])pollRequested=false;
            }
            ApLease live=cycle==leaseCycle?lease:null;
            // A repeated discovery does not extend the lease. Even a same-generation
            // renewal must fetch the new expiry from the provider.
            int reuse=WirelessPolicy.decide(31,live!=null&&live.epoch==gate[0]?1:0,
                    live!=null&&live.generation==gate[1]?1:0,live!=null&&live.expires==gate[2]?1:0,
                    live!=null&&live.fresh(now)?1:0,0L,0L);
            if(reuse==1){resyncRoute(sample);return;}
            if(reuse==0&&cycle==WirelessPolicy.powerCycle()){
                ApLease reply=r.fetch(who);
                if(reply!=null&&reply.epoch==gate[0]&&reply.generation==gate[1])next=reply;
            }
        } catch(Throwable ignored) { }
        publish(next,sample,cycle);
    }

    /** Session-time observation must never invalidate a lease or dispatch a pending hotspot request. */
    public static ApLease peekLease() {
        Runtime r=runtime;
        ApLease value=lease;
        if(!running||value==null)return null;
        try{
            return leaseCycle==WirelessPolicy.powerCycle()&&value.current(r.discovery(),r.now())
                    &&WirelessPolicy.available()&&running&&value==lease?value:null;
        }catch(Throwable unavailable){return null;}
    }

    public static boolean externalOwned() {
        Runtime r=runtime;
        try{
            return classifyState(r.discovery(),r.now(),running?lease:null,everExternal)!=STATE_STOCK;
        }catch(Throwable unavailable){return everExternal;}
    }

    public static ApLease current() {
        if(!running)return null;
        ApLease value=lease;
        if(value==null)return null;
        Runtime r=runtime;
        String discovery="";
        long now=-1L;
        try { discovery=r.discovery();now=r.now(); } catch(Throwable ignored){ }
        return current(value,ApLease.discovery(discovery,now),now);
    }

    private static ApLease current(ApLease value,long[] discovery,long now) {
        if(value==null)return null;
        if(value.matches(discovery,now)&&WirelessPolicy.available()&&leaseCycle==WirelessPolicy.powerCycle()
                &&running&&lease==value)return value;
        StateListener notify;
        int prevState,nextState;
        synchronized(ExistingApClient.class){
            if(lease!=value)return null;
            lease=null;
            prevState=lastState;
            nextState=classify(discovery,now,null,everExternal);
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
        return value!=null&&live!=null&&value.sameTransport(live);
    }

    static boolean pendingHint(){return state()==STATE_EXTERNAL_PENDING;}

    /** A previous external session cannot send cached credentials after revocation. */
    static boolean blockStaleExternal() {
        int s=state();
        return s==STATE_UNAVAILABLE||(everExternal&&s==STATE_EXTERNAL_PENDING);
    }

    private static void publish(ApLease next,long sample,int cycle) {
        Runtime r=runtime;
        String discovery="";
        long now=-1L;
        try { discovery=r.discovery(); now=r.now(); } catch(Throwable ignored) { }
        // An IPC reply requires a fresh property and clock sample. Never reuse the pre-IPC hint.
        publish(next,sample,ApLease.discovery(discovery,now),now,cycle);
    }
    private static void publish(ApLease next,long sample,long[] discovery,long now,int cycle) {
        ApLease before;
        boolean changed;
        int prevState,nextState;
        StateListener notify;
        synchronized(ExistingApClient.class){
            if(sample!=revision||next!=null&&!running)return;
            before=lease;
            prevState=lastState;
            int current=WirelessPolicy.powerCycle();
            if(cycle!=current)next=null; // a fetch started in another power cycle is never usable
            nextState=current<0?STATE_UNAVAILABLE:classify(discovery,now,next,everExternal);
            if(nextState!=STATE_EXTERNAL_READY)next=null;
            changed=before==null?next!=null:next==null||leaseCycle!=current||!before.sameTransport(next);
            if(leaseCycle!=current){
                lease=null;
                leaseCycle=current;
                sampledEpoch=sampledGeneration=hintedEpoch=hintedGeneration=0;
                hintedAt=-1L;pollRequested=false;
            }
            lease=next;if(next!=null)everExternal=true;
            lastState=nextState;
            observeRoute(discovery,nextState,changed);
            notify=stateListener;
        }
        if((changed||prevState!=nextState)&&notify!=null)try{notify.stateChanged(prevState,nextState,before,next);}catch(Throwable ignored){ }
    }

    interface CloseableSocket {
        FileDescriptor getFileDescriptor();
        void close() throws IOException;
    }

    interface FdCloser {
        void close(FileDescriptor fd) throws Exception;
    }

    private static final Object CLOSE_LOCK = new Object();
    private static final Method IO_UTILS_CLOSE_QUIETLY;
    private static final Object LIBCORE_OS;
    private static final Method LIBCORE_OS_CLOSE;
    private static final Method ANDROID_OS_CLOSE;

    static {
        Method ioClose = null;
        try {
            ioClose = Class.forName("libcore.io.IoUtils")
                    .getMethod("closeQuietly", FileDescriptor.class);
        } catch (Throwable ignored) { }
        IO_UTILS_CLOSE_QUIETLY = ioClose;

        Object osObj = null;
        Method osClose = null;
        try {
            Object os = Class.forName("libcore.io.Libcore").getField("os").get(null);
            if (os != null) {
                osClose = Class.forName("libcore.io.Os")
                        .getMethod("close", FileDescriptor.class);
                osObj = os;
            }
        } catch (Throwable ignored) { }
        LIBCORE_OS = osObj;
        LIBCORE_OS_CLOSE = osClose;

        Method api21Close = null;
        try {
            api21Close = Class.forName("android.system.Os")
                    .getMethod("close", FileDescriptor.class);
        } catch (Throwable ignored) { }
        ANDROID_OS_CLOSE = api21Close;
    }

    static final FdCloser DEFAULT_FD_CLOSER = new FdCloser() {
        public void close(FileDescriptor fd) throws Exception {
            closeRawFd(fd);
        }
    };

    static void closeRawFd(FileDescriptor fd) {
        if (fd == null || !fd.valid()) return;
        if (IO_UTILS_CLOSE_QUIETLY != null) {
            try { IO_UTILS_CLOSE_QUIETLY.invoke(null, fd); } catch (Throwable ignored) { }
        }
        if (!fd.valid()) return;
        if (LIBCORE_OS != null && LIBCORE_OS_CLOSE != null) {
            try { LIBCORE_OS_CLOSE.invoke(LIBCORE_OS, fd); } catch (Throwable ignored) { }
        }
        if (!fd.valid()) return;
        if (ANDROID_OS_CLOSE != null) {
            try { ANDROID_OS_CLOSE.invoke(null, fd); } catch (Throwable ignored) { }
        }
    }

    static void closeSocket(final LocalSocket socket) {
        if (socket == null) return;
        closeSocket(new CloseableSocket() {
            public FileDescriptor getFileDescriptor() { return socket.getFileDescriptor(); }
            public void close() throws IOException { socket.close(); }
        }, DEFAULT_FD_CLOSER);
    }

    static void closeSocket(CloseableSocket socket, FdCloser closer) {
        if (socket == null) return;
        synchronized (CLOSE_LOCK) {
            FileDescriptor fd = null;
            try { fd = socket.getFileDescriptor(); } catch (Throwable ignored) { }
            try { socket.close(); } catch (Throwable ignored) { }
            if (fd != null && fd.valid() && closer != null) {
                try { closer.close(fd); } catch (Throwable ignored) { }
            }
        }
    }

    /** No file, process, shell, network-interface mutation or credential logging exists here. */
    private static final class AndroidRuntime implements Runtime {
        private Method get;
        private LocalSocket pending;
        private ScheduledThreadPoolExecutor watchdog;
        private Handler main;
        public long now(){return SystemClock.elapsedRealtime();}
        public String discovery(){
            try{
                if(get==null)get=Class.forName("android.os.SystemProperties").getMethod("get",String.class,String.class);
                return (String)get.invoke(null,ApLease.PROPERTY,"");
            }catch(Throwable ignored){return "";}
        }
        public ApLease fetch(int role)throws Exception {
            final LocalSocket socket=new LocalSocket();
            ScheduledFuture<?> deadline=null;
            try{
                synchronized(this){
                    if(watchdog==null)watchdog=deadlines("Danpung-AP-deadline");
                    deadline=watchdog.schedule(new Runnable(){public void run(){closeSocket(socket);}},
                            750L,TimeUnit.MILLISECONDS);
                    pending=socket;
                }
                // Exact Korean connect(endpoint,timeout) throws UnsupportedOperationException, and
                // KitKat setSoTimeout() before connect() throws IOException("socket not created").
                // A worker and watchdog-bound close provide the connect deadline; setSoTimeout runs after connect.
                socket.connect(new LocalSocketAddress(ApLease.SOCKET,LocalSocketAddress.Namespace.ABSTRACT));
                socket.setSoTimeout(600);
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
            main.post(action);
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
