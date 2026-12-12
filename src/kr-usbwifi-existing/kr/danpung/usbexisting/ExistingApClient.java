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
import java.util.Timer;
import java.util.TimerTask;

/** Worker-only credential IPC. Hooks read a short-lived volatile lease only. */
public final class ExistingApClient {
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
    interface Listener { void changed(ApLease before, ApLease after); }
    interface StateListener { void stateChanged(int beforeState, int afterState, ApLease before, ApLease after); }
    private static volatile Runtime runtime=new AndroidRuntime();
    private static volatile ApLease lease;
    private static volatile Listener listener;
    private static volatile StateListener stateListener;
    private static volatile int role;
    private static volatile int lastState=STATE_STOCK;
    private static volatile boolean running, everExternal;
    private static volatile long lifecycle;
    private static Thread worker;
    private static boolean manual;

    private ExistingApClient() { }

    public static void start(int requestedRole) {
        if(requestedRole<1||requestedRole>4)return;
        Thread previous,next;
        synchronized(ExistingApClient.class){
            if(running&&role==requestedRole)return;
            previous=worker;role=requestedRole;running=true;lifecycle++;
            final long token=lifecycle;
            next=manual?null:new Thread(new Runnable(){public void run(){
                while(running&&lifecycle==token){
                    pollOnce();
                    try{Thread.sleep(1000L);}catch(InterruptedException ignored){ }
                }
            }},"Danpung-existing-AP");
            worker=next;if(next!=null)next.setDaemon(true);
        }
        runtime.cancel();if(previous!=null)previous.interrupt();publish(null);
        if(next!=null)next.start();
    }

    public static void stop() {
        Thread previous;
        synchronized(ExistingApClient.class){running=false;role=0;lifecycle++;previous=worker;worker=null;}
        runtime.cancel();if(previous!=null)previous.interrupt();
        publish(null);
    }

    static void listen(Listener value){listener=value;stateListener=null;}
    static void listenState(StateListener value){stateListener=value;}
    static void post(Runnable action){runtime.post(action);}
    static long now(){return runtime.now();}
    static boolean attempted(){return everExternal;}

    static int discoveryStatus(String text) {
        try {
            if(text==null||text.length()>91)return -1;
            String[] f=text.split(";",-1);
            if(f.length!=5||!"1".equals(f[0]))return -1;
            if(f[1].length()==0||f[1].length()>2)return -1;
            for(int i=0;i<f[1].length();i++)if(f[1].charAt(i)<'0'||f[1].charAt(i)>'9')return -1;
            int status=Integer.parseInt(f[1]);
            if(status<0||status>10)return -1;
            ApLease.positive(f[2]);
            // gen can be 0 for initial BUILTIN_UNKNOWN before first transition; non-negative integer required.
            if(f[3].length()==0||f[3].length()>19)return -1;
            for(int i=0;i<f[3].length();i++)if(f[3].charAt(i)<'0'||f[3].charAt(i)>'9')return -1;
            Long.parseLong(f[3]);
            return status;
        } catch(Throwable ignored) { return -1; }
    }

    static int classifyState(String discovery, long now, ApLease liveLease, boolean everExt) {
        if(liveLease!=null&&liveLease.current(discovery,now))return STATE_EXTERNAL_READY;
        if(ApLease.gate(discovery,now)!=null||ApLease.pending(discovery))return STATE_EXTERNAL_PENDING;
        int status=discoveryStatus(discovery);
        if(status==1)return STATE_STOCK;
        if(everExt) {
            if(status==2)return STATE_EXTERNAL_PENDING;
            return STATE_UNAVAILABLE;
        }
        return STATE_STOCK;
    }

    static int state() {
        Runtime r=runtime;
        String discovery;
        long now;
        try { discovery=r.discovery(); now=r.now(); } catch(Throwable ignored) { discovery=""; now=-1L; }
        ApLease live=running?current():null;
        return classifyState(discovery,now,live,everExternal);
    }

    /** Only the provider's fresh, nonsecret READY gate permits a socket open. */
    static void pollOnce() {
        final Runtime r=runtime;final long token=lifecycle;final int who=role;
        if(!running||who==0)return;
        try {
            long[] gate=ApLease.gate(r.discovery(),r.now());
            if(gate==null){publish(null,token);return;}
            ApLease next=r.fetch(who);
            if(!running||lifecycle!=token||runtime!=r)return;
            if(next==null||!next.current(r.discovery(),r.now())||next.epoch!=gate[0]||next.generation!=gate[1]) {
                publish(null,token);return;
            }
            publish(next,token);
        } catch(Throwable ignored) {publish(null,token);}
    }

    /** Session-time observation must never invalidate a lease or dispatch a pending hotspot request. */
    public static ApLease peekLease() {
        Runtime r=runtime;
        ApLease value=lease;
        if(!running||value==null)return null;
        try{
            return value.current(r.discovery(),r.now())&&running&&value==lease?value:null;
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
        try{
            discovery=r.discovery();
            now=r.now();
            if(value.current(discovery,now)&&running&&lease==value)return value;
        }catch(Throwable ignored){ }
        Listener notify;
        StateListener sNotify;
        int prevState,nextState;
        synchronized(ExistingApClient.class){
            if(lease!=value)return null;
            lease=null;
            prevState=lastState;
            nextState=classifyState(discovery,now,null,everExternal);
            lastState=nextState;
            notify=listener;sNotify=stateListener;
        }
        // Never call the application listener while holding the client monitor:
        // detach holds the application monitor before stopping this worker.
        if(notify!=null)try{notify.changed(value,null);}catch(Throwable ignored){ }
        if(sNotify!=null)try{sNotify.stateChanged(prevState,nextState,value,null);}catch(Throwable ignored){ }
        return null;
    }

    static boolean current(ApLease value) {
        ApLease live=current();
        return value!=null&&live!=null&&value.sameTransport(live);
    }

    static boolean readyHint(){return ApLease.gate(runtime.discovery(),runtime.now())!=null;}
    static boolean pendingHint(){return state()==STATE_EXTERNAL_PENDING;}

    /** A previous external session cannot send cached credentials after revocation. */
    static boolean blockStaleExternal() {
        int s=state();
        return s==STATE_UNAVAILABLE||(everExternal&&s==STATE_EXTERNAL_PENDING);
    }

    private static void publish(ApLease next) {
        publish(next,lifecycle);
    }
    private static void publish(ApLease next,long token) {
        Runtime r=runtime;
        String discovery="";
        long now=-1L;
        try { discovery=r.discovery(); now=r.now(); } catch(Throwable ignored) { }
        ApLease before;
        int prevState,nextState;
        synchronized(ExistingApClient.class){
            if(token!=lifecycle||next!=null&&!running)return;
            before=lease;lease=next;if(next!=null)everExternal=true;
            prevState=lastState;
            nextState=classifyState(discovery,now,next,everExternal);
            lastState=nextState;
        }
        boolean changed=before==null?next!=null:next==null||!before.sameTransport(next);
        Listener notify=listener;
        StateListener sNotify=stateListener;
        if(changed&&notify!=null)try{notify.changed(before,next);}catch(Throwable ignored){ }
        if((changed||prevState!=nextState)&&sNotify!=null)try{sNotify.stateChanged(prevState,nextState,before,next);}catch(Throwable ignored){ }
    }

    static void installForTest(Runtime replacement,int requestedRole,Listener changed) {
        stop();manual=true;runtime=replacement;listener=changed;stateListener=null;everExternal=false;lastState=STATE_STOCK;start(requestedRole);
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
        private volatile LocalSocket pending;
        private Timer watchdog;
        private Handler main;
        public long now(){return SystemClock.elapsedRealtime();}
        public String discovery(){
            try{
                if(get==null)get=Class.forName("android.os.SystemProperties").getMethod("get",String.class,String.class);
                return (String)get.invoke(null,ApLease.PROPERTY,"");
            }catch(Throwable ignored){return "";}
        }
        public ApLease fetch(int role)throws Exception {
            final LocalSocket socket=new LocalSocket();pending=socket;
            TimerTask deadline=new TimerTask(){public void run(){closeSocket(socket);}};
            synchronized(this){if(watchdog==null)watchdog=new Timer("Danpung-AP-deadline",true);watchdog.schedule(deadline,750L);}
            try{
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
                deadline.cancel();
                closeSocket(socket);
                if(pending==socket)pending=null;
                synchronized(this){if(watchdog!=null)watchdog.purge();}
            }
        }
        public void post(Runnable action){
            if(main==null)main=new Handler(Looper.getMainLooper());
            main.post(action);
        }
        public void cancel(){
            LocalSocket socket=pending;pending=null;
            if(socket!=null)closeSocket(socket);
            synchronized(this){if(watchdog!=null){watchdog.cancel();watchdog=null;}}
        }
    }
}
