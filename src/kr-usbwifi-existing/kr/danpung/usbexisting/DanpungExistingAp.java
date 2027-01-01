package kr.danpung.usbexisting;

import android.content.Context;
import android.os.Message;
import android.os.Parcel;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Exact-Korean application consumers of an already running external GRT AP.
 * No driver/hostapd/DHCP/configuration operation is performed. Credentials exist
 * only in the provider lease, the ordinary in-memory protocol objects, and the
 * intended AA/iAP2 transmission. Native handoff diagnostics receive fixed reason codes only.
 */
public final class DanpungExistingAp {
    private static final String GPM="com.google.android.projection.";
    private static WeakReference<Object> service=new WeakReference<Object>(null);
    private static int role;
    private static PendingWake pendingWake;
    private static volatile long attached;
    private static volatile int requestCycle;
    private static long gpmRequestSeq;
    private static ScheduledThreadPoolExecutor retryTimer;
    private static volatile String ppHelperClass="com.daudio.app.phoneprojection.wireless.a.f";
    private static volatile String dipoBridgeClass="com.ev6.cpwl.Bridge";
    private static volatile Class<?> contextParamType=Context.class;
    private static final String AAVER_TAG="DanpungPPSwitch";
    private static final Object AAVER_LOCK=new Object();
    private static int aaverSeq;
    private static volatile Method logInfo;

    private static final class ServiceBinding {
        final PendingWake wake;
        final Object owner;
        final long token;
        ServiceBinding(PendingWake wake, Object owner, long token) {
            this.wake = wake;
            this.owner = owner;
            this.token = token;
        }
    }

    private static final class SendFrame {
        final Object explorer;
        final String peer;
        final int tag;
        final boolean compat;
        final ServiceBinding binding;
        final Object conn;
        final String initialSelected;
        final long cancelSeq;
        final long startNow;
        final SendFrame parent;
        int receipt;
        int advance(int event,int value) {
            return receipt=WirelessPolicy.decide(766,event,receipt,tag,value);
        }
        SendFrame(Object explorer, String peer, int tag, boolean compat,
                  ServiceBinding binding, Object conn, String initialSelected,
                  long cancelSeq, long startNow, SendFrame parent) {
            this.explorer = explorer;
            this.peer = peer;
            this.tag = tag;
            this.compat = compat;
            this.binding = binding;
            this.conn = conn;
            this.initialSelected = initialSelected;
            this.cancelSeq = cancelSeq;
            this.startNow = startNow;
            this.parent=parent;
        }
    }

    private DanpungExistingAp(){ }

    private static void clearPendingSlotsLocked(){
        if(pendingWake!=null)pendingWake.cancel();
        if(retryTimer!=null){
            try{retryTimer.shutdown();}catch(Throwable ignored){ }
            retryTimer=null;
        }
    }

    // One role can be attached at a time. Replacement detaches the old queue
    // without interrupting an executing action. Each callback rechecks its owner.
    private static void scheduleRetryLocked(Runnable action,long delay){
        if(retryTimer==null)retryTimer=ExistingApClient.deadlines(
                role==1?"Danpung-AP-aa-ver-retry":"Danpung-AP-iap-retry");
        retryTimer.schedule(action,delay,TimeUnit.MILLISECONDS);
    }

    // AP readiness and ACC can race on independent threads. Move one service's
    // requests together, but never rebind an old request to a new power cycle.
    private static boolean beginCycleLocked(){
        int current=WirelessPolicy.powerCycle();
        if(current!=requestCycle){
            attached++;
            requestCycle=current;
            clearPendingSlotsLocked();
            if(pendingWake!=null)pendingWake.replaced();
        }
        return current>=0;
    }
    private static boolean sameCycle(){
        int current=WirelessPolicy.powerCycle();
        return current>=0&&requestCycle==current;
    }

    private static synchronized ServiceBinding snapshotBinding(int expectedRole, Object explicitOwner){
        if(role!=expectedRole||pendingWake==null||pendingWake.targetRole!=expectedRole)return null;
        Object cur=service.get();
        if(cur==null||(explicitOwner!=null&&cur!=explicitOwner))return null;
        beginCycleLocked();
        ExistingApClient.start(expectedRole);
        return new ServiceBinding(pendingWake,cur,attached);
    }

    private static boolean bindingCurrentLocked(ServiceBinding b){
        return b!=null&&pendingWake==b.wake&&service.get()==b.owner&&attached==b.token&&sameCycle();
    }

    private static synchronized boolean attach(Object owner,PendingWake wake){
        if(owner==null)return false;
        int which=wake.targetRole;
        // Repeated lifecycle notifications for one live service must not
        // invalidate an outstanding request or its already posted wake.
        int plan=WirelessPolicy.decide(898,which,role,service.get()==owner?1:0,pendingWake!=null?1:0);
        if(plan<=1)return plan==1;
        service=new WeakReference<Object>(owner);role=which;attached++;
        requestCycle=WirelessPolicy.powerCycle();
        clearPendingSlotsLocked();
        gpmRequestSeq++;
        if(plan==3)pendingWake.detached();
        wake.replaced();
        pendingWake=wake;
        ExistingApClient.listenState(wake);
        ExistingApClient.start(which);
        signalReady();
        if(pendingWake!=wake||service.get()!=owner)return false;
        ExistingApClient.bindRoute(which);
        return pendingWake==wake&&service.get()==owner;
    }
    public static void attachGpm(Object owner){attach(owner,new GpmWake());}

    // diagnostic is independent of the AP lease and of this class's state.
    public static void attachPp(Object owner){if(attach(owner,new PpWake()))ppDevices("attachDevices",owner);}
    public static void attachIap2(Object owner){attach(owner,new IapWake());}
    public static void attachDipo(Object owner){attach(owner,new DipoWake());}
    public static synchronized void detach(Object owner){
        if(pendingWake!=null)pendingWake.beforeDetach(owner);
        if(service.get()!=owner)return;
        service.clear();attached++;clearPendingSlotsLocked();
        gpmRequestSeq++;
        ExistingApClient.listenState(null);
        // stop() cancels the transport. A synchronous callback may already
        // have attached another wake (even for the same service) on return.
        if(pendingWake!=null)pendingWake.detached();
        pendingWake=null;
        ExistingApClient.stop();
    }

    private static synchronized boolean ensure(int which){
        if(role!=which||service.get()==null)return false;
        ExistingApClient.start(which);return true;
    }
    private static int mode(int which) {
        if(!ensure(which))return -1;
        return WirelessPolicy.decide(859,1,ExistingApClient.state(),ExistingApClient.attempted()?1:0);
    }
    public static int aaMode(){return mode(1);}
    public static int ppMode(){return mode(2);}
    public static boolean aaOverride(){return mode(1)>=0;}
    public static boolean ppOwn(){return mode(2)>=0;}
    public static boolean dipoOwn(){return requestAp(4);}
    public static boolean ppTurnOn(){return requestAp(2);}

    private static boolean requestAp(int which) {
        ServiceBinding b=snapshotBinding(which,null);
        if(b==null)return false;
        int state=ExistingApClient.state();
        int plan=WirelessPolicy.decide(857,which,state);
        if(plan!=2){
            synchronized(DanpungExistingAp.class){
                if(!bindingCurrentLocked(b))return plan==1;
                b.wake.cancel();
            }
            if(plan!=4)return plan==1;
            b.wake.onStock(b);
            state=ExistingApClient.state();
            plan=WirelessPolicy.decide(857,which,state);
        }
        if(plan==2)return waitForAp(b,state);
        return plan==1;
    }

    // The provider can transition inside the first state read. Re-sample
    // only after reserving this request and keep newer requests intact.
    private static synchronized boolean waitForAp(ServiceBinding b,int state) {
        PendingWake wake=b.wake;
        if(!bindingCurrentLocked(b)||!wake.step(1,ExistingApClient.now()))return true;
        long seq=wake.sequence();
        int after=ExistingApClient.state();
        boolean live=ExistingApClient.current()!=null;
        if(wake.valid(b.owner,b.token,seq)) {
            int action=WirelessPolicy.decide(858,wake.targetRole,state,after,live?1:0);
            if(action==1)wake.cancel();
            if(action==2)signalPending();
        }
        return true;
    }

    /** NetworkManagementService.startAccessPoint()가 Connectivity SSID를 쓰는 조건의 CarPlay IE(WifiApConfigStore.getDefaultCarPlayIE). */
    static final String CONNECTIVITY_IE="0000020021";
    private static void apRecord(int op,int... values){
        String message=WirelessPolicy.line(op,values);
        if(message!=null)writeLog(AP_TAG,message);
    }
    private static final int[] BUILTIN=new int[4];
    // DCore logd가 구조화 행(`<name> v=1 key=숫자`)으로 수집하는 기존 태그. SSID/PSK는 넣지 않는다.
    private static final String AP_TAG="DanpungExistingAp";

    /**
     * 초기화 직후 softap.conf에는 vendorSpecific이 없어 startAccessPoint()가 일반 SSID/preSharedKey로 hostapd를
     * 띄우는데, 순정 ensureHotspot은 isWifiApEnabled()&&getWifiApMode()==2만 보고 재시작하지 않는다.
     * 저장 설정에 vendorSpecific/apMode=2를 기록(setWifiApConfiguration은 getWifiApConfiguration과 같은 설정 저장소
     * 채널을 순서대로 지나므로 뒤따르는 순정 호출과 Iap2ServerApp이 같은 값을 읽는다)하고, 저장이 거부되지 않았고
     * 다시 읽은 설정이 실제로 Connectivity 설정일 때만 mode 2로 떠 있는 AP를 Connectivity AP로 한 번 재시작한다.
     * 저장되지 않은 값으로 hostapd만 바꾸면 저장 설정을 읽는 Iap2ServerApp이 다른 쌍을 광고하기 때문이다.
     * 기존 vendorSpecific(펌웨어·OEM IE)은 비어 있을 때만 기본값으로 채운다. 이미 올바르면 아무것도 하지 않는다.
     * 쿨다운과 프로세스당 상한으로 반복을 막고, 건너뜀 행은 쿨다운 창마다 한 번만 남긴다.
     * 모든 실패는 삼키며 로그에는 고정 코드만 남긴다(SSID/PSK 미기록).
     */
    /** The binder directly: stock GpmManager answers 0 for a missing service and for a RemoteException. */
    static int gpmValue(Object service,String name) throws Exception {
        ClassLoader loader=service.getClass().getClassLoader();
        Object binder=Class.forName("android.os.ServiceManager",true,loader).getMethod("getService",String.class).invoke(null,"gpm");
        if(binder==null)throw new IllegalArgumentException();
        Object gpm=Class.forName("com.hkmc.gpm.IGpmInterfaces$Stub",true,loader)
                .getMethod("asInterface",Class.forName("android.os.IBinder",true,loader)).invoke(null,binder);
        return ((Integer)Class.forName("com.hkmc.gpm.IGpmInterfaces",true,loader).getMethod(name).invoke(gpm)).intValue();
    }

    private static boolean dipoWifiIdle(Object owner){
        try{
            Class<?> bridge=type(owner.getClass().getClassLoader(),dipoBridgeClass);
            if(field(bridge,"sCpClient").getBoolean(null)||field(bridge,"sCpConnected").getBoolean(null)
                    ||field(bridge,"sCpWireless").getBoolean(null))return false;
            int status=gpmValue(owner,"getGpmStatus");
            int mode=gpmValue(owner,"getGPMConnectedMode");
            int after=gpmValue(owner,"getGpmStatus");
            int flags=WirelessPolicy.bits(field(bridge,"sCpClient").getBoolean(null),
                    field(bridge,"sCpConnected").getBoolean(null),field(bridge,"sCpWireless").getBoolean(null));
            return WirelessPolicy.decide(861,flags,status,mode,0,after,0)==1;
        }catch(Throwable unknown){return false;}
    }

    // Only older frameworks lack isValid. A failed invocation is not approval.
    private static boolean validAp(Object config) throws Exception {
        try{return Boolean.TRUE.equals(config.getClass().getMethod("isValid").invoke(config));}
        catch(NoSuchMethodException absent){return true;}
    }

    private static void builtInConnectivity(ServiceBinding binding){
        Object owner=binding.owner;
        Class<?> ctxType=contextParamType;
        if(ctxType==null||!ctxType.isInstance(owner))return;
        int restart=0,step=0;
        try{
            Object wifi=invoke(owner,"getSystemService",String.class,"wifi");
            Object config=call(wifi,"getWifiApConfiguration");
            if(config==null||!validAp(config))return;
            Field ie=config.getClass().getField("vendorSpecific"), ap=config.getClass().getField("apMode");
            String old=WirelessPolicy.field(config,"vendorSpecific");
            int vendor=old==null?0:1, mode=ap.getInt(config);
            boolean on=Boolean.TRUE.equals(call(wifi,"isWifiApEnabled"));
            int live=WirelessPolicy.liveWifiApMode(wifi);
            int flags=WirelessPolicy.bits(old!=null,on,on&&dipoWifiIdle(owner));
            int route=ExistingApClient.state();
            synchronized(DanpungExistingAp.class){
                if(!bindingCurrentLocked(binding))return;
                long plan=WirelessPolicy.evaluate(862,mode,live,flags,BUILTIN,ExistingApClient.now(),route);
                if(plan==1)apRecord(22,vendor,mode,on?1:0,live,BUILTIN[0]);
                if(plan<2)return;
                restart=plan==3?1:0;
            }
            String expected=old==null?CONNECTIVITY_IE:old;
            if(old==null)ie.set(config,expected);
            ap.setInt(config,2);
            step=1;
            if(Boolean.FALSE.equals(apMethod(wifi,"setWifiApConfiguration",config,false).invoke(wifi,config))){
                apRecord(20,step,restart);
                return;
            }
            step=2;
            Object saved=call(wifi,"getWifiApConfiguration");
            if(saved==null||!validAp(saved)||!expected.equals(ie.get(saved))||ap.getInt(saved)!=2){
                apRecord(20,step,restart);
                return;
            }
            if(restart==1){
                step=3;
                Method connectivity=apMethod(wifi,"setWifiApEnabledForConnectivity",saved,true);
                boolean idle=dipoWifiIdle(owner);
                boolean enabled=Boolean.TRUE.equals(call(wifi,"isWifiApEnabled"));
                if(WirelessPolicy.decide(863,ap.getInt(saved),WirelessPolicy.liveWifiApMode(wifi),
                        enabled?1:0,idle?1:0,ExistingApClient.state(),expected.equals(ie.get(saved))?1:0)!=1)return;
                synchronized(DanpungExistingAp.class){
                    if(!bindingCurrentLocked(binding))return;
                }
                if(Boolean.FALSE.equals(connectivity.invoke(wifi,null,Boolean.FALSE))){
                    apRecord(20,step,restart);
                    return;
                }
                step=4;
                if(Boolean.FALSE.equals(connectivity.invoke(wifi,saved,Boolean.TRUE))){
                    apRecord(20,step,restart);
                    return;
                }
            }
            apRecord(21,restart,vendor,mode,on?1:0,live);
        }catch(Exception failed){
            if(step!=0)apRecord(20,step,restart);
        }
    }

    /** 공개 메서드 중 이름·인자 수가 맞고 첫 인자가 WifiConfiguration을 받는 것(두 번째는 boolean). */
    private static Method apMethod(Object wifi,String name,Object config,boolean withFlag)throws NoSuchMethodException{
        for(Method m:wifi.getClass().getMethods()){
            if(!name.equals(m.getName()))continue;
            Class<?>[] p=m.getParameterTypes();
            if(p.length!=(withFlag?2:1)||!p[0].isInstance(config))continue;
            if(withFlag&&p[1]!=Boolean.TYPE)continue;
            m.setAccessible(true);
            return m;
        }
        throw new NoSuchMethodException(name);
    }

    static String[] builtInCredentials(Object wifi,Object config,String authOverride,String factorySsid,String factoryPsk){
        return WirelessPolicy.builtInCredentials(wifi,config,authOverride,factorySsid,factoryPsk,new int[9]);
    }

    static int builtInChannel(Object config,String override){
        return WirelessPolicy.configuredChannel(config,override);
    }

    private static String apProp(String key) {
        try {
            String value = WirelessPolicy.property(key);
            return value == null ? "" : value;
        } catch (Throwable unavailable) { return ""; }
    }
    private static void writeLog(String tag,String line){
        try{
            Method m=logInfo;
            if(m==null){
                m=Class.forName("android.util.Log").getMethod("i",String.class,String.class);
                logInfo=m;
            }
            m.invoke(null,tag,line);
        }catch(Throwable ignored){ }
    }

    /**
     * Iap2ServerApp 내장 경로의 0x5703 값: hostapd에 실제로 넘어간 자격 증명과 운용 채널.
     * 반환값은 채널(0 = 항목 4 생략), 조회 불가(호스트 대역 등)이면 -1로 순정 OnSendWifiInformation에 맡긴다.
     * WifiService는 Connectivity AP를 시작할 때 apMode=2를 강제하므로 저장된 apMode가 2가 아니면(Fix B 상한·쿨다운·실패)
     * 저장 설정 규칙과 hostapd가 어긋날 수 있다. 그때 vendorSpecific이 있으면 hostapd는 Connectivity 쌍을 쓰므로
     * 그 쌍을 보내는 순정에 맡기고(wifi.info.auth·factory 덮어쓰기는 apMode와 무관하므로 제외), 채널은 저장된 apMode에
     * 따라 달라지므로 항목 4를 생략한다.
     */
    private static int builtInIap2(Object owner,String[] out){
        Class<?> ctxType=contextParamType;
        if(owner==null||ctxType==null||!ctxType.isInstance(owner))return -1;
        try{
            Object wifi=invoke(owner,"getSystemService",String.class,"wifi");
            if(wifi==null)return -1;
            Object config=call(wifi,"getWifiApConfiguration");
            if(config==null)return -1;
            String auth=apProp("wifi.info.auth"),factorySsid=apProp("wifi.info.factory_ssid"),
                    factoryPsk=apProp("wifi.info.factory_pw");
            int flags=WirelessPolicy.bits(WirelessPolicy.hasField(config,"apMode"),auth.length()>0,
                    factorySsid.length()>0,factoryPsk.length()>0,WirelessPolicy.rawField(config,"vendorSpecific")!=null);
            if(WirelessPolicy.decide(869,flags,WirelessPolicy.intField(config,"apMode"))!=1)return -1;
            String[] creds=builtInCredentials(wifi,config,auth,factorySsid,factoryPsk);
            if(creds==null||creds[0]==null||creds[1]==null)return -1;
            String channelOverride=apProp("wifi.info.channel");
            int channel;
            // 0.9.7-r4 계약: StartSession.configuredChannel과 같은 규칙(비-모드2 순정 시작은 channel24GHzBand)으로
            // hostapd가 실제로 쓰는 채널을 항목 4로 싣는다. 판독 불가·0이면 항목 4를 생략한다.
            try{channel=builtInChannel(config,channelOverride);}catch(RuntimeException invalid){channel=0;}
            out[0]=creds[0];out[1]=creds[1];
            return channel;
        }catch(Exception unavailable){
            return -1;
        }
    }

    /** Hooked from WirelessExplorer.setCancelConnection(Z)V to invalidate pending deferred items for that attempt. */
    public static synchronized void aaCancel(Object explorer, boolean cancelling){
        if(explorer==null||!cancelling)return;
        long next=cancelSeqLocked(explorer)+1L;
        GpmWake.EXPLORER_CANCEL_SEQ.put(explorer,Long.valueOf(next));
        for(int i=GpmWake.AA_PENDING.size()-1;i>=0;i--){
            PendingAa p=GpmWake.AA_PENDING.get(i);
            Object o=p.owner.get();
            if(o==null||o==explorer)GpmWake.AA_PENDING.remove(i);
        }
    }

    private static long cancelSeqLocked(Object explorer){
        if(explorer==null)return 0L;
        Long v=GpmWake.EXPLORER_CANCEL_SEQ.get(explorer);
        return v==null?0L:v.longValue();
    }

    private static boolean isBusyStatus(Object status){
        if(status==null)return false;
        try{
            Object busy=status.getClass().getField("STATUS_PROJECTION_ALREADY_STARTED").get(null);
            if(busy!=null)return busy==status;
        }catch(Throwable ignored){ }
        return "STATUS_PROJECTION_ALREADY_STARTED".equals(status.toString());
    }

    // Cache reflection metadata, not a selected phone, connection or value.
    // An Android service restart can replace the link table on the same object.
    private static Map<?,?> links(Object explorer) throws Exception {
        Class<?> type = explorer.getClass();
        Field table = GpmWake.linkTable;
        if (table == null || table.getDeclaringClass() != type) {
            table = field(type, "mALConnectedThread");
            GpmWake.linkTable = table;
        }
        Object value = table.get(explorer);
        return value instanceof Map ? (Map<?,?>)value : null;
    }

    private static boolean wirelessEnabled(Object explorer) throws Exception {
        Class<?> type = explorer.getClass();
        return field(type, "mEnabledWireless").getBoolean(explorer)
                && !field(type, "mDoCancelProcess").getBoolean(explorer);
    }

    private static boolean isLiveSppPeer(Object explorer, String peer){
        if(explorer==null||peer==null||peer.length()==0)return false;
        try{
            if(!wirelessEnabled(explorer))return false;
            Map<?,?> map=links(explorer);
            return map!=null&&map.get(peer)!=null;
        }catch(Throwable ignored){return false;}
    }

    // 1 = busy, 0 = confirmed idle, -1 = unavailable. Mode zero does not
    // require a second OEM status call. A failed read never grants a retry.
    private static int gpmProjectionState(Object explorer) {
        try {
            Object svc = get(explorer,"mService");
            if (svc == null) return -1;
            int mode = ((Integer)call(svc, "getGpmConnectMode")).intValue();
            int status = mode <= 0 ? 0 : ((Integer)call(svc, "getGpmStatus",
                    new Class<?>[]{Boolean.TYPE}, Boolean.FALSE)).intValue();
            return WirelessPolicy.decide(36, mode, status);
        } catch (Throwable unavailable) { return -1; }
    }

    private static boolean projection(Object explorer,boolean idle){
        if(explorer==null)return false;
        int gpm=gpmProjectionState(explorer),status=-1;
        if(idle?gpm==0:gpm!=1)try {
            Object dipo=get(explorer,"mDipoManager");
            if(dipo!=null)status=((Integer)call(dipo,"getCurrentDiPOStat")).intValue();
        } catch(Throwable unavailable){ }
        return WirelessPolicy.decide(860,gpm,status,idle?1:0,0,0,0)==1;
    }

    private static String startRequestDevice(Object explorer){
        if(explorer==null)return null;
        try{
            Object selected=call(explorer,"getStartRequestDevice");
            return selected instanceof String?(String)selected:null;
        }catch(Throwable ignored){
            return null;
        }
    }

    public static boolean aaDeferInfo(Object explorer,String peer){return deferAa(explorer,peer,1,null);}
    public static boolean aaDeferStart(Object explorer,String peer){return deferAa(explorer,peer,2,null);}
    // A response status computed while the AP was unavailable must be recomputed from the original request
    // after readiness, except credential-free STATUS_PROJECTION_ALREADY_STARTED for a live SPP peer.
    public static boolean aaDeferResponse(Object explorer,String peer,Object status){
        if(isBusyStatus(status)){
            if(!ensure(1))return false;
            if(ExistingApClient.current()!=null||ExistingApClient.state()==ExistingApClient.STATE_STOCK)return false;
            return !isLiveSppPeer(explorer,peer);
        }
        return deferAa(explorer,peer,5,null);
    }
    public static boolean aaDeferRequest(Object explorer,String peer){
        if(projection(explorer,false)&&isLiveSppPeer(explorer,peer))return false;
        return deferAa(explorer,peer,5,null);
    }
    public static boolean aaDeferVersion(Object explorer,String peer,boolean compatibility){return deferAa(explorer,peer,4,Boolean.valueOf(compatibility));}

    private static synchronized boolean deferAa(Object explorer,String peer,int kind,Object extra){
        if(!ensure(1))return false;
        if(!beginCycleLocked())return true;
        long token=attached,cseq=cancelSeqLocked(explorer);
        if(ExistingApClient.current()!=null)return false;
        int route=ExistingApClient.deferPlan();
        if(route!=2)return route!=0;
        // Never replay a request against a new peer, a new SPP connection to the
        // same peer, cancellation, or a disabled projection session.
        try{
            Long inherited=GpmWake.REPLAY_DEADLINE.get();
            long start=ExistingApClient.now();
            int left=WirelessPolicy.decide(720,0,0,0,0,start,inherited==null?Long.MAX_VALUE:inherited);
            if(left<0)return true;
            long targetDeadline=start+left;
            String initialSelected=kind==4?startRequestDevice(explorer):null;
            Object connection=connection(explorer,peer,kind);
            if(connection==null)return true;
            long now=ExistingApClient.now();
            int facts=WirelessPolicy.bits(wirelessEnabled(explorer),token==attached,cseq==cancelSeqLocked(explorer),
                    sameCycle(),service.get()!=null);
            if(WirelessPolicy.decide(867,facts,0,0,0,now,targetDeadline)!=1)return true;
            PendingAa existing=null;
            for(int i=GpmWake.AA_PENDING.size()-1;i>=0;i--){
                PendingAa p=GpmWake.AA_PENDING.get(i);
                Object o=p.owner.get();
                boolean bound=o!=null && p.token==attached && p.cancelSeq==cancelSeqLocked(o);
                if(PendingWake.action(bound,true,false,now,p.deadline)!=PendingWake.DISPATCH){
                    GpmWake.AA_PENDING.remove(i);
                    continue;
                }
                if(p.sameKey(explorer,peer,kind,extra,connection,attached,cseq)){
                    existing=p;
                }
            }
            int plan=WirelessPolicy.decide(721,GpmWake.AA_PENDING.size(),existing==null?0:1,kind);
            if(plan<0)return true;
            if((plan&255)==2){
                existing.dispatching=false;
                existing.dispatchSeq=++gpmRequestSeq;
            }else if((plan&255)==1){
                GpmWake.AA_PENDING.add(new PendingAa(explorer,peer,kind,extra,connection,initialSelected,attached,cseq,targetDeadline));
            }
            if((plan>>>8)!=0)aaverLog(5,Boolean.TRUE.equals(extra),plan>>>8);
            // READY may have arrived on the same callback stack before insertion.
            if((plan&3)!=0)signalPending();
        }catch(Throwable ignored){ }
        return true;
    }
    private static Object connectionForVersion(
            Object explorer,String peer,String initialSelected,boolean hasInitialSnapshot){
        int why=1;
        try{
            if(peer!=null&&!peer.isEmpty()&&wirelessEnabled(explorer)){
                String selected=(String)call(explorer,"getStartRequestDevice");
                Map<?,?> links=links(explorer);
                why=3;
                if(links!=null){
                    Object conn=links.get(peer);
                    int facts=WirelessPolicy.bits(selected!=null&&!selected.isEmpty(),peer.equals(selected),
                            hasInitialSnapshot,selected!=null&&selected.equals(initialSelected));
                    int plan=WirelessPolicy.decide(722,facts);
                    if(plan==2){
                        // Either service call can replace the selection or the peer's link.
                        boolean idle=projection(explorer,true);
                        Object after=call(explorer,"getStartRequestDevice");
                        int flags=WirelessPolicy.bits(idle,samePeer(selected,(String)after),
                                gpmProjectionState(explorer)==0,links==links(explorer),
                                links.get(selected)==null,links.get(peer)==conn);
                        plan=WirelessPolicy.decide(723,flags,0,0,0,0,0);
                        if(plan==1&&conn!=null)aaverLog(6,false,4);
                    }
                    if(plan==1&&conn!=null&&wirelessEnabled(explorer))return conn;
                    if(plan!=1)why=2;
                }
            }
        }catch(Throwable ignored){ }
        aaverLog(6,false,why);
        return null;
    }
    private static Object connection(Object explorer,String peer,int kind)throws Exception{
        if(kind==4){
            return connectionForVersion(explorer,peer,null,false);
        }
        if(explorer==null||peer==null||peer.length()==0
                ||!wirelessEnabled(explorer)){
            return null;
        }
        Object selected=call(explorer,"getStartRequestDevice");
        // The first start request precedes the OEM's assignment of
        // mStartRequestedDeviceAddress. An empty selection is legitimate then,
        // while an information request must belong to the selected peer.
        if(WirelessPolicy.decide(725,kind,peer.equals(selected)?1:0,
                selected!=null && !"".equals(selected)?1:0)!=1)return null;
        Map<?,?> map=links(explorer);
        return map==null?null:map.get(peer);
    }
    private static final class PendingAa{
        final WeakReference<Object> owner;final String peer;final int kind;final Object extra,connection;
        final String initialSelected;
        final long token,cancelSeq,deadline;
        long dispatchSeq;
        boolean dispatching;
        PendingAa(Object o,String p,int k,Object x,Object c,String initSel,long t,long cs,long d){
            owner=new WeakReference<Object>(o);peer=p;kind=k;extra=x;connection=c;
            initialSelected=initSel;token=t;cancelSeq=cs;deadline=d;
        }
        boolean sameKey(Object o,String p,int k,Object x,Object c,long t,long cs){
            return owner.get()==o&&token==t&&cancelSeq==cs&&kind==k&&peer.equals(p)&&connection==c
                    &&(extra==null?x==null:extra.equals(x));
        }
    }
    private static final class AaWork{
        final PendingAa item;final long seq;
        AaWork(PendingAa item,long seq){this.item=item;this.seq=seq;}
    }

    /** Assemble IP, BSSID and credentials from one lease, before the stock
     * getWiFiInfo body. Its IP and BSSID getters are left entirely stock. */
    public static Object aaWifiData(Object explorer){
        if(!ensure(1))return null;ApLease s=ExistingApClient.current();
        if(s==null)return null;
        try{
            ClassLoader loader=explorer.getClass().getClassLoader();
            Object data=type(loader,GPM+"sink.wireless.WifiData").newInstance();
            invoke(data,"setWifissid",String.class,s.ssid);
            invoke(data,"setWifiPassword",String.class,s.psk);
            invoke(data,"setWifiBssid",String.class,s.bssid);
            invoke(data,"setHostIP",String.class,s.ipv4);
            invoke(data,"setPort",Integer.TYPE,Integer.valueOf(40515));
            invoke(data,"setWifiSecurityMode",Integer.TYPE,Integer.valueOf(aaSecurity(loader)));
            invoke(data,"setSupportedChannels",int[].class,new int[]{s.frequency});
            if(!ExistingApClient.current(s))return null;
            set(explorer,"mWifiDataValue",data);
            synchronized(DanpungExistingAp.class){
                GpmWake.EXPLORERS.put(explorer,Boolean.TRUE);
                GpmWake.EXT_DATA_INSTANCES.put(data,s);
            }
            GpmWake.CREDENTIAL_FREE_SEND.remove();
            GpmWake.MESSAGE_LEASE.set(s);
            return data;
        }catch(Throwable ignored){return null;}
    }
    public static boolean aaFill(Object explorer){
        GpmWake.CREDENTIAL_FREE_SEND.remove();
        if(!aaOverride())return false;
        Object data=aaWifiData(explorer);
        if(data==null)clearExplorerDataIfExternal(explorer);
        return true;
    }
    /** Used by sendStartResponse: busy rejection bypasses credentials without disturbing active session's WifiData. */
    public static boolean aaFillResponse(Object explorer, String peer, Object status){
        if(isBusyStatus(status)){
            GpmWake.MESSAGE_LEASE.remove();
            if(isLiveSppPeer(explorer,peer)){
                GpmWake.CREDENTIAL_FREE_SEND.set(Boolean.TRUE);
            }else{
                GpmWake.CREDENTIAL_FREE_SEND.remove();
            }
            return true;
        }
        return aaFill(explorer);
    }
    public static Object aaCredentials(Object stub){
        if(!ensure(1))return null;ApLease s=ExistingApClient.current();if(s==null)return null;
        try{
            ClassLoader loader=stub.getClass().getClassLoader();
            Object b=type(loader,GPM+"protocol.CarWifi$CarWifiCredentials$Builder").newInstance();
            invoke(b,"setWifiSsid",String.class,s.ssid);
            invoke(b,"setWifiPassword",String.class,s.psk);
            invoke(b,"setWifiSecurityMode",Integer.TYPE,Integer.valueOf(aaSecurity(loader)));
            invoke(b,"addSupportedWifiChannels",int[].class,new int[]{s.frequency});
            Object result=call(b,"build");
            if(!ExistingApClient.current(s))return null;
            set(stub,"mWifiCreds",result);
            synchronized(DanpungExistingAp.class){
                GpmWake.CREDS.put(stub,Boolean.TRUE);
                GpmWake.EXT_CRED_INSTANCES.put(result,s);
            }
            return result;
        }catch(Throwable ignored){return null;}
    }
    public static synchronized void aaTrackCredentials(Object stub){
        if(stub==null||!ensure(1))return;
        boolean cred=external(stub,"mWifiCreds",GpmWake.EXT_CRED_INSTANCES,false);
        boolean info=external(stub,"mWifiInfoValue",GpmWake.EXT_DATA_INSTANCES,false);
        if(cred||info)GpmWake.CREDS.put(stub,Boolean.TRUE);
    }

    // An OEM getter may re-enter the listener. Only clear the exact instance
    // associated with this lease, even when a second service binds mid-read.
    private static boolean external(Object target,String name,Map<Object,ApLease> known,boolean retire) {
        try {
            Field slot=field(target.getClass(),name);
            Object value=slot.get(target);
            ApLease lease=value==null?null:known.get(value);
            if(lease==null)return false;
            if((retire||!ExistingApClient.current(lease))&&slot.get(target)==value)slot.set(target,null);
            return true;
        }catch(Throwable unavailable){return false;}
    }

    public static void aaVersion(Object builder){
        if(!ensure(1))return;ApLease s=ExistingApClient.current();if(s==null)return;
        try{
            Class<?> channel=type(builder.getClass().getClassLoader(),GPM+"proto.WifiDiscoveryProtos$WifiChannelType");
            int band=WirelessPolicy.decide(726,s.frequency);
            if(band<0)return;
            Object kind=channel.getField(band==1?"CHANNELS_24GHZ_ONLY":"CHANNELS_5GHZ_ONLY").get(null);
            invoke(builder,"setSupportedWifiChannelType",channel,kind);
            call(builder,"clearSupportedWifiChannels");
            invoke(builder,"addSupportedWifiChannels",Integer.TYPE,Integer.valueOf(s.frequency));
            GpmWake.CREDENTIAL_FREE_SEND.remove();
            GpmWake.MESSAGE_LEASE.set(s);
        }catch(Throwable ignored){GpmWake.MESSAGE_LEASE.remove();}
    }

    /** Final guard before AA's Bluetooth write; rejects a packet prepared under a retired lease. */
    public static boolean aaMessageAllowed(){
        ApLease used=GpmWake.MESSAGE_LEASE.get();GpmWake.MESSAGE_LEASE.remove();
        Boolean free=GpmWake.CREDENTIAL_FREE_SEND.get();GpmWake.CREDENTIAL_FREE_SEND.remove();
        if(!ensure(1))return used==null;
        if(used!=null)return ExistingApClient.current(used);
        int flags=WirelessPolicy.bits(Boolean.TRUE.equals(free),ExistingApClient.attempted());
        int transport=flags==2?dispatchTransport():-1;
        return WirelessPolicy.decide(868,flags,transport)==1;
    }

    /** Per-call send tracking without altering OEM sendMessage signature (reentrancy & exception safe). */
    public static void aaSendBegin(Object explorer, String peer, int tag){
        SendFrame cur=GpmWake.SEND_STACK.get();
        SendFrame parent=cur!=null&&WirelessPolicy.decide(766,0,cur.tag,tag,
                cur.explorer==explorer&&samePeer(cur.peer,peer)?1:0)==1?cur:null;
        if(tag==4){
            SendFrame incoming=incomingStart(explorer,peer);
            if(incoming!=null){
                GpmWake.SEND_STACK.set(incoming);
                return;
            }
        }
        GpmWake.SEND_STACK.set(new SendFrame(explorer,peer,tag,false,null,null,null,0L,0L,parent));
    }

    // The phone's accepted StartRequest precedes the assignment of the OEM
    // selected address. An empty selection is unambiguous only with one SPP link.
    private static Object incomingLink(Object explorer,String peer) throws Exception {
        Object conn=connection(explorer,peer,5);
        if(conn==null)return null;
        Object device=get(conn,"mDevice");
        if(!peer.equals(peerAddress(device)))return null;
        Object connected=call(explorer,"getConnectedDevice");
        boolean available=connected==null||"".equals(connected)||peer.equals(connected);
        Object selected=call(explorer,"getStartRequestDevice");
        boolean empty=selected==null||"".equals(selected);
        Map<?,?> map=empty?links(explorer):null;
        int flags=WirelessPolicy.bits(available,peer.equals(selected),empty);
        return WirelessPolicy.decide(766,5,flags,0,map!=null&&map.size()==1&&map.get(peer)==conn?1:0)==1
                ?conn:null;
    }

    private static SendFrame incomingStart(Object explorer,String peer){
        try{
            Object owner=get(explorer,"mService");
            if(owner==null)return null;
            ServiceBinding b=snapshotBinding(1,owner);
            if(b==null||!(b.wake instanceof GpmWake)||((GpmWake)b.wake).ownerThread!=Thread.currentThread())return null;
            long seq;
            synchronized(DanpungExistingAp.class){seq=cancelSeqLocked(explorer);}
            Object conn=incomingLink(explorer,peer);
            if(conn!=null)return new SendFrame(explorer,peer,4,false,b,conn,null,seq,0L,null);
        }catch(Throwable unavailable){ /* keep the original send and service checks */ }
        return null;
    }

    // A phone reconnect can reach sendStartServiceWireless with no wireless
    // session. Reuse the stock preparation once, only after a confirmed write.
    // Never initiate another negotiation or force a connection status.
    private static void prepareIncomingStart(SendFrame response){
        SendFrame request=response.parent;
        if(request==null||request.binding==null||request.conn==null)return;
        Object explorer=request.explorer,owner=request.binding.owner;
        try{
            if(get(explorer,"mService")!=owner
                    ||get(owner,"mWirelessExplorer")!=explorer
                    ||get(owner,"mWifiTransport")!=null)return;
            Object dipo=get(explorer,"mDipoManager");
            int facts=WirelessPolicy.bits(Integer.valueOf(0).equals(call(dipo,"getCurrentDiPOStat")),
                    Boolean.FALSE.equals(call(owner,"isStartWaiting")),
                    ((Integer)call(owner,"getSystemResetType")).intValue()<0,
                    Integer.valueOf(0).equals(call(owner,"getGpmConnectMode")));
            if(WirelessPolicy.decide(766,6,facts)!=1)return;
            Object manager=get(owner,"mConnectionManager");
            if(manager==null||get(manager,"mWirelessSession")!=null
                    ||!Integer.valueOf(0).equals(call(owner,"getWirelessConnectStatus"))
                    ||incomingLink(explorer,request.peer)!=request.conn)return;
            synchronized(DanpungExistingAp.class){
                if(!bindingCurrentLocked(request.binding)||cancelSeqLocked(explorer)!=request.cancelSeq)return;
            }
            invoke(explorer,"isEnableWirelessConnect",String.class,request.peer);
            // The service still checks the actual session and status in isStartConnection(2).
        }catch(Throwable unavailable){ /* unknown stock state: preserve the original path */ }
    }
    public static void aaVersionBegin(Object explorer, String peer, boolean compat){
        ServiceBinding b=snapshotBinding(1,null);
        String initialSelected=null;
        Object conn=null;
        if(explorer!=null&&peer!=null&&peer.length()!=0){
            initialSelected=startRequestDevice(explorer);
            try{ conn=connectionForVersion(explorer,peer,null,false); }catch(Throwable ignored){ conn=null; }
        }
        long cseq;
        synchronized(DanpungExistingAp.class){
            cseq=cancelSeqLocked(explorer);
        }
        long startNow=ExistingApClient.now();
        GpmWake.SEND_STACK.set(new SendFrame(explorer,peer,1,compat,b,conn,initialSelected,cseq,startNow,null));
    }
    public static void aaSppWriteAttempt(String peer){
        SendFrame f=GpmWake.SEND_STACK.get();
        if(f!=null&&samePeer(f.peer,peer))f.advance(1,0);
    }
    public static void aaSppWriteResult(String peer, boolean ok){
        SendFrame f=GpmWake.SEND_STACK.get();
        if(f!=null&&samePeer(f.peer,peer)&&f.advance(2,ok?1:0)==3&&ok)WirelessPolicy.trace(11,0L,1);
    }
    public static void aaVersionAnswered(Object explorer, Object device){
        if(explorer==null||device==null)return;
        String peer=peerAddress(device);
        if(peer==null||peer.length()==0)return;
        Object conn=null;
        try{
            Map<?,?> map=links(explorer);
            if(map!=null)conn=map.get(peer);
        }catch(Throwable ignored){ }
        if(conn==null)return;
        synchronized(DanpungExistingAp.class){
            GpmWake.VERSION.put(conn,Integer.valueOf(2));
        }
    }
    public static void aaSendWritten(Object explorer, String peer){
        SendFrame f=GpmWake.SEND_STACK.get();
        if(f!=null&&f.explorer==explorer&&samePeer(f.peer,peer))f.advance(3,0);
    }
    private static SendFrame popSendFrame(Object explorer, String peer, int tag){
        GpmWake.MESSAGE_LEASE.remove();GpmWake.CREDENTIAL_FREE_SEND.remove();
        SendFrame top=GpmWake.SEND_STACK.get();
        SendFrame matched=null;
        SendFrame cur=top;
        while(cur!=null){
            if(cur.explorer==explorer&&cur.tag==tag&&samePeer(cur.peer,peer)){matched=cur;break;}
            cur=cur.parent;
        }
        if(matched==null){
            if(tag!=3)GpmWake.SEND_STACK.remove();
            return null;
        }
        SendFrame next=matched.parent;
        if(next==null||matched.tag!=3)GpmWake.SEND_STACK.remove();else GpmWake.SEND_STACK.set(next);
        return matched;
    }
    public static boolean aaSendSuccess(Object explorer, String peer, int tag){
        SendFrame matched=popSendFrame(explorer,peer,tag);
        if(matched==null)return false;
        // Construction admits only a matching StartRequest parent.
        SendFrame next=matched.parent;
        int action=WirelessPolicy.decide(766,4,matched.receipt,tag,next!=null?1:0);
        if(action<=0)return false;
        if((action&32)!=0)next.advance(3,0);
        if((action&2)!=0)prepareIncomingStart(matched);
        if((action&4)!=0){
            Object sentConn=matched.conn;
            if(sentConn==null&&explorer!=null&&peer!=null&&peer.length()!=0){
                try{ sentConn=connection(explorer,peer,4); }catch(Throwable ignored){ }
            }
            if(sentConn!=null){
                synchronized(DanpungExistingAp.class){
                    GpmWake.VERSION.put(sentConn,Integer.valueOf(2));
                }
            }
        }else if((action&24)!=0){
            aaverLog(1,matched.compat,(action&8)!=0?1:0);
            maybeScheduleAaVersionRetry(matched);
        }
        return (action&1)!=0;
    }
    public static void aaSendAbort(Object explorer, String peer, int tag){
        popSendFrame(explorer,peer,tag);
    }
    private static String peerAddress(Object device){
        if(device==null)return null;
        if(device instanceof String)return (String)device;
        try{
            Object a=call(device,"getAddress");
            return a instanceof String?(String)a:null;
        }catch(Throwable ignored){return null;}
    }
    private static boolean versionLink(Object explorer,String peer,Object connection){
        try{
            Field service=field(explorer.getClass(),"mService");
            Object svc=service.get(explorer);
            int status=((Integer)invoke(svc,"getGpmStatus",Boolean.TYPE,Boolean.FALSE)).intValue();
            return WirelessPolicy.decide(871,status,WirelessPolicy.bits(service.get(explorer)==svc,
                    wirelessEnabled(explorer),links(explorer).get(peer)==connection),0,0,0,0)==1;
        }catch(Throwable unavailable){return false;}
    }
    // Only the connection object identifies a reservation. It must not be kept
    // alive by the timer, nor may a posted callback follow a replaced service.
    private static int canCleanupFailedVersionLocked(int phase, ServiceBinding b, Object explorer,
            Object conn, long cancel, long start) {
        Integer state=GpmWake.VERSION.get(conn);
        int plan=WirelessPolicy.decide(37,phase,state==null?0:state.intValue(),
                bindingCurrentLocked(b)?1:0,cancelSeqLocked(explorer)==cancel?1:0,start,ExistingApClient.now());
        if(plan<=0)return 0;
        GpmWake.VERSION.put(conn,Integer.valueOf(plan>>>8));
        return plan&255;
    }

    private static void maybeScheduleAaVersionRetry(SendFrame frame) {
        Object explorer=frame.explorer,conn=frame.conn;
        if(conn==null||frame.binding==null||connectionForVersion(explorer,frame.peer,frame.initialSelected,true)!=conn
                ||!versionLink(explorer,frame.peer,conn))return;
        int plan;
        VersionRetry task;
        synchronized(DanpungExistingAp.class) {
            plan=canCleanupFailedVersionLocked(0,frame.binding,explorer,conn,frame.cancelSeq,frame.startNow);
            if(plan==0)return;
            task=new VersionRetry(frame,plan);
            if(plan>2) {
                final VersionRetry delayed=task;
                try { scheduleRetryLocked(new Runnable() {
                    public void run() { if(delayed.action(1)!=0)ExistingApClient.post(delayed); }
                },plan); } catch(Throwable unavailable) { return; }
            }
        }
        if(plan>2)aaverLog(2,frame.compat,0);
        else ExistingApClient.post(task);
    }

    private static final class VersionRetry implements Runnable {
        final WeakReference<Object> explorer,conn;
        final ServiceBinding binding;
        final String peer,selected;
        final long cancel,start;
        final boolean compat;
        final int plan;
        VersionRetry(SendFrame frame,int plan) {
            explorer=new WeakReference<Object>(frame.explorer);
            conn=new WeakReference<Object>(frame.conn);
            binding=frame.binding;peer=frame.peer;selected=frame.initialSelected;
            cancel=frame.cancelSeq;start=frame.startNow;compat=frame.compat;this.plan=plan;
        }
        int action(int phase) {
            Object ex=explorer.get(),link=conn.get();
            if(ex==null||link==null)return 0;
            synchronized(DanpungExistingAp.class) {
                return canCleanupFailedVersionLocked(phase,binding,ex,link,cancel,start);
            }
        }
        public void run() {
            try {
                Object ex=explorer.get(),link=conn.get();
                if(ex==null||link==null)return;
                synchronized(ex) {
                    if(action(1)==0||connectionForVersion(ex,peer,selected,true)!=link)return;
                    int work=action(plan>2?2:3);
                    if(work<=0||!versionLink(ex,peer,link))return;
                    if(work==1) {
                        Method send=ex.getClass().getDeclaredMethod("sendVersionRequestMessage",String.class,Boolean.TYPE);
                        send.setAccessible(true);
                        aaverLog(3,compat,0);
                        send.invoke(ex,peer,Boolean.valueOf(compat));
                    } else if(work==2) {
                        Method disconnect=ex.getClass().getDeclaredMethod("rfcommDisconnect",String.class);
                        disconnect.setAccessible(true);
                        aaverLog(4,compat,plan==1?0:1);
                        disconnect.invoke(ex,peer);
                    }
                }
            } catch(Throwable ignored) { }
        }
    }
    private static boolean aaverLogEnabled(){
        String value=apProp("persist.danpung.log").trim();
        return WirelessPolicy.decide(864,WirelessPolicy.bits(value.isEmpty(),"1".equals(value),
                value.isEmpty()&&"1".equals(apProp("persist.danpung.lane.log").trim())))==1;
    }
    private static void aaverLog(int ev, boolean compat, int why){
        try{
            if(!aaverLogEnabled())return;
            int seq;
            synchronized(AAVER_LOCK){seq=aaverSeq=WirelessPolicy.nextSequence(aaverSeq,99999999);}
            String line=WirelessPolicy.line(36,seq,ev,compat?1:0,ExistingApClient.state(),why);
            if(line!=null)writeLog(AAVER_TAG,line);
        }catch(Throwable ignored){ }
    }
    private static boolean samePeer(String a, String b){
        return a==null?b==null:a.equals(b);
    }

    /**
     * Bypass OnSendWifiInformation's built-in configuration path. The ordinary
     * doSendAccessoryConfigurationInformation logs its SSID and always advertises the
     * Connectivity pair without a channel; this equivalent API serialization deliberately
     * does not call that method. External AP: lease values. Built-in AP (STATE_STOCK): the
     * pair and channel NetworkManagementService.startAccessPoint() actually gave hostapd.
     */
    public static boolean iap2Send(Object owner){
        ServiceBinding b=snapshotBinding(3,owner);
        if(b==null)return false;
        ApLease s=ExistingApClient.current();
        int st=s==null?ExistingApClient.state():ExistingApClient.STATE_EXTERNAL_READY;
        if(s==null&&st==ExistingApClient.STATE_EXTERNAL_READY)s=ExistingApClient.current();
        int plan=WirelessPolicy.decide(857,3,st,s!=null?1:0);
        if(plan==2)return waitForAp(b,st);
        if(plan!=3)return false;
        // Only IapWake owns the OEM transaction. These two method names are
        // translated independently for V040 by the verified porting chain.
        return b.wake.send(b,owner,s,"getmLock","getmHandleIap2");
    }

    private static boolean sendIapSettings(ServiceBinding b,Object owner,ApLease s,
                                           String lockMethod,String handleMethod){
        String ssid,psk;
        int channel;
        if(s==null){
            String[] built=new String[2];
            channel=builtInIap2(owner,built);
            if(channel<0)return false;
            ssid=built[0];psk=built[1];
            if(aaverLogEnabled())writeLog(AP_TAG,"iap2-builtin v=1 channel="+channel);
        }else{
            ssid=s.ssid;psk=s.psk;channel=s.channel;
        }
        // 내장 AP는 네이티브 송신 직전까지의 모든 실패(바인딩 교체, 잠금·핸들 없음, 개명된 V040 멤버 등 반사 실패)에서
        // false로 순정 OnSendWifiInformation 본문에 맡긴다(건강 기록 없음). 외부 AP 경로는 이전과 같이 true를 돌려준다.
        final boolean builtIn=s==null;
        synchronized(DanpungExistingAp.class){
            if(!bindingCurrentLocked(b))return !builtIn;
            b.wake.cancel();
        }
        Parcel parcel=null;
        java.io.File health=IapNativeHealth.directory(owner);
        String healthGeneration=IapNativeHealth.generation();
        boolean started=false, aborted=false, invoked=false, resample=false;
        int reason=0;
        try{
            Object lock=call(owner,lockMethod);
            if(lock==null)return !builtIn;
            ClassLoader loader=owner.getClass().getClassLoader();
            Object message=type(loader,"com.tcc.iap2.Iap2NotiMsg").newInstance();
            Object group=call(message,"getItemGroup");
            call(group,"addObject",new Class<?>[]{Integer.TYPE,Integer.TYPE,String[].class},1,10,new String[]{ssid});
            call(group,"addObject",new Class<?>[]{Integer.TYPE,Integer.TYPE,String[].class},2,10,new String[]{psk});
            call(group,"addObject",new Class<?>[]{Integer.TYPE,Integer.TYPE,int[].class},3,8,new int[]{2});
            // External leases always carried item 4; the built-in AP adds it only for a fixed channel.
            if(s!=null||channel>0)
                call(group,"addObject",new Class<?>[]{Integer.TYPE,Integer.TYPE,int[].class},4,4,new int[]{channel});
            parcel=Parcel.obtain();
            call(message,"writeToParcel",new Class<?>[]{Parcel.class,Integer.TYPE},parcel,0);
            Method send=owner.getClass().getMethod("Iap2WiFiAccessoryConfigInformation",Long.TYPE,Parcel.class);
            IapNativeHealth.begin(health,healthGeneration);
            started=true;
            synchronized(lock){
                long handle=((Long)call(owner,handleMethod)).longValue();
                boolean current=builtIn?!ExistingApClient.externalOwned():ExistingApClient.current(s);
                int action=WirelessPolicy.decide(866,builtIn?1:0,current?1:0,
                        sameCycle()&&attached==b.token?1:0,handle==0?0:1);
                resample=action==2;
                if(action!=1)return action!=0;
                invoked=true;
                if(!Boolean.TRUE.equals(send.invoke(null,Long.valueOf(handle),parcel)))
                    reason=IapNativeHealth.REJECTED;
            }
        }catch(Throwable error){
            Throwable cause=error instanceof java.lang.reflect.InvocationTargetException ? error.getCause() : error;
            if(cause instanceof VirtualMachineError){aborted=true;throw (VirtualMachineError)cause;}
            if(cause instanceof ThreadDeath){aborted=true;throw (ThreadDeath)cause;}
            // 내장 AP에서 네이티브 송신 전에 난 실패는 순정 본문이 처리하므로 결함으로 남기지 않는다.
            if(!builtIn||invoked)reason=IapNativeHealth.classify(error);
        }finally{
            if(parcel!=null)try{parcel.recycle();}catch(RuntimeException ignored){ }
            if(started){
                if(aborted)IapNativeHealth.abandon(); else IapNativeHealth.end(health,reason,healthGeneration);
            }else if(reason!=0)IapNativeHealth.fault(health,reason,healthGeneration);
            if(resample)waitForAp(b,ExistingApClient.STATE_EXTERNAL_PENDING);
        }
        return !builtIn||invoked;
    }

    private static synchronized void changedState(PendingWake wake,int beforeState,int afterState,ApLease before,ApLease after){
        if(wake!=pendingWake||service.get()==null)return;
        if(!beginCycleLocked())return;
        boolean changed=before==null?after!=null:!before.sameGrant(after);
        int effects=WirelessPolicy.decide(33,beforeState,afterState,before!=null?1:0,changed?1:0);
        if(before!=null&&(effects<0||(effects&1)!=0))wake.lostTransport();
        if(effects>=0&&(effects&2)!=0)signalPending();
    }
    private static synchronized void clearExplorerDataIfExternal(Object explorer){
        if(explorer!=null)external(explorer,"mWifiDataValue",GpmWake.EXT_DATA_INSTANCES,true);
    }

    private static synchronized void clearObjects(){
        for(Object o:new ArrayList<Object>(GpmWake.EXPLORERS.keySet()))clearExplorerDataIfExternal(o);
        for(Object o:new ArrayList<Object>(GpmWake.CREDS.keySet())){
            external(o,"mWifiCreds",GpmWake.EXT_CRED_INSTANCES,true);
            external(o,"mWifiInfoValue",GpmWake.EXT_DATA_INSTANCES,true);
        }
        GpmWake.EXPLORERS.clear();GpmWake.CREDS.clear();
    }

    private static synchronized void signalReady(){
        int st=ExistingApClient.state();
        if(WirelessPolicy.decide(906,st)==1)signalPending();
    }

    // One role per process. No service instance is retained by the callback.
    // The caller holds DanpungExistingAp.class for the entire dispatch.
    private static abstract class PendingWake implements ExistingApClient.StateListener {
        final int targetRole;
        PendingWake(int which){targetRole=which;}

        public final void stateChanged(int beforeState,int afterState,ApLease before,ApLease after){
            changedState(this,beforeState,afterState,before,after);
        }
        // The subscriber never exports an owner, peer, credential or network address.
        static final int DROP=1, DISPATCH=2;
        static int action(boolean bound,boolean pending,boolean posted,long now,long deadline){
            return WirelessPolicy.decide(32,bound&&sameCycle()?1:0,pending?1:0,posted?1:0,0,now,deadline);
        }
        private final int[] slot=new int[5];

        // All calls hold the AP monitor. Binding and equality of the original
        // service are checked independently from the lease power-cycle fence.
        final int advance(int op,long now,int sample) {
            return (int)WirelessPolicy.evaluate(64,targetRole,op,sameCycle()?1:0,slot,now,sample);
        }
        final boolean step(int op,long now){return advance(op,now,0)==1;}
        final void cancel(){step(0,0);}
        final long sequence(){return slot[4];}
        void resume(Object owner,int kind)throws Exception { }
        final void postReady(final Object owner,final long token,long now){
            if(!step(2,now))return;
            final long seq=sequence();
            if(!ExistingApClient.post(new Runnable(){
                public void run(){deliver(owner,token,seq);}
            })&&valid(owner,token,seq))step(5,0);
        }
        final boolean valid(Object owner,long token,long seq){
            return pendingWake==this&&role==targetRole&&service.get()==owner&&attached==token&&sequence()==seq;
        }
        private void deliver(Object owner,long token,long seq){
            int kind;
            synchronized(DanpungExistingAp.class) {
                if(!valid(owner,token,seq))return;
                int route=dispatchTransport();
                long now=ExistingApClient.now();
                if(!valid(owner,token,seq))return;
                kind=advance(6,now,route);
            }
            if(kind>0)try{resume(owner,kind);}catch(Throwable ignored){ }
        }
        void onStock(ServiceBinding binding){ }
        boolean send(ServiceBinding binding,Object owner,ApLease lease,String lockMethod,String handleMethod){
            return false;
        }
        void lostTransport(){ }
        void replaced(){ }
        void beforeDetach(Object owner){ }
        void detached(){ }
        abstract void dispatch(Object owner,long token,long now);
    }

    private static synchronized void signalPending(){
        if(!sameCycle())return;
        if(ExistingApClient.current()==null&&WirelessPolicy.decide(906,ExistingApClient.state(),2)!=1)return;
        Object owner=service.get();
        PendingWake wake=pendingWake;
        if(owner==null||wake==null||wake.targetRole!=role)return;
        wake.dispatch(owner,attached,ExistingApClient.now());
    }

    private static final class GpmWake extends PendingWake {
        static volatile Field linkTable;
        final Thread ownerThread=Thread.currentThread(); // GalReceiverService.onCreate
        // Only GPM creates the per-peer caches, pending queue and per-send state.
        static final WeakHashMap<Object,Boolean> EXPLORERS=new WeakHashMap<Object,Boolean>();
        static final WeakHashMap<Object,Boolean> CREDS=new WeakHashMap<Object,Boolean>();
        static final WeakHashMap<Object,ApLease> EXT_DATA_INSTANCES=new WeakHashMap<Object,ApLease>();
        static final WeakHashMap<Object,ApLease> EXT_CRED_INSTANCES=new WeakHashMap<Object,ApLease>();
        static final WeakHashMap<Object,Long> EXPLORER_CANCEL_SEQ=new WeakHashMap<Object,Long>();
        static final WeakHashMap<Object,Integer> VERSION=new WeakHashMap<Object,Integer>();
        static final ThreadLocal<ApLease> MESSAGE_LEASE=new ThreadLocal<ApLease>();
        static final ThreadLocal<Boolean> CREDENTIAL_FREE_SEND=new ThreadLocal<Boolean>();
        static final ThreadLocal<Long> REPLAY_DEADLINE=new ThreadLocal<Long>();
        static final ThreadLocal<SendFrame> SEND_STACK=new ThreadLocal<SendFrame>();
        static final ArrayList<PendingAa> AA_PENDING=new ArrayList<PendingAa>();

        GpmWake(){super(1);}

        // The explorer lookup can block or cancel our reservation. Observe the
        // transport before sampling the final time. Never consume a newer ticket.
        private static boolean authorized(AaWork work,Object owner,Object explorer,boolean take){
            synchronized(DanpungExistingAp.class){
                PendingAa p=work.item;
                if(p.dispatchSeq!=work.seq || !AA_PENDING.contains(p))return false;
                int transport=dispatchTransport();
                int flags=WirelessPolicy.bits(service.get()==owner,p.token==attached,explorer!=null,
                        explorer!=null && p.cancelSeq==cancelSeqLocked(explorer),sameCycle());
                int next=WirelessPolicy.decide(724,flags,transport,0,0,ExistingApClient.now(),p.deadline);
                if(p.dispatchSeq!=work.seq || !AA_PENDING.contains(p))return false;
                if(next==DISPATCH)return !take || AA_PENDING.remove(p);
                if(next==0)p.dispatching=false;
                else AA_PENDING.remove(p);
                return false;
            }
        }
        @Override void lostTransport(){clearObjects();}
        @Override void replaced(){
            clearObjects();
            AA_PENDING.clear();
            VERSION.clear();
            MESSAGE_LEASE.remove();CREDENTIAL_FREE_SEND.remove();
        }
        @Override void detached(){
            replaced();
            SEND_STACK.remove();REPLAY_DEADLINE.remove();
        }
        @Override void dispatch(final Object owner,final long token,long now){
            if(AA_PENDING.isEmpty())return;
            final ArrayList<AaWork> waiting=new ArrayList<AaWork>();
            for(int i=AA_PENDING.size()-1;i>=0;i--){
                PendingAa p=AA_PENDING.get(i);
                Object o=p.owner.get();
                boolean bound=o!=null&&p.token==token&&p.cancelSeq==cancelSeqLocked(o);
                int next=action(bound,true,p.dispatching,now,p.deadline);
                if(next==DROP||next<0){
                    AA_PENDING.remove(i);
                    continue;
                }
                if(next==DISPATCH){
                    long seq=++gpmRequestSeq;
                    p.dispatchSeq=seq;
                    p.dispatching=true;
                    waiting.add(0,new AaWork(p,seq));
                }
            }
            if(waiting.isEmpty())return;
            if(!ExistingApClient.post(new Runnable(){public void run(){
                for(AaWork w:waiting)try{
                    PendingAa p=w.item;
                    Object explorer=p.owner.get();
                    if(!authorized(w,owner,explorer,false))continue;
                    Object liveConn=p.kind==4
                            ?connectionForVersion(explorer,p.peer,p.initialSelected,true)
                            :connection(explorer,p.peer,p.kind);
                    if(liveConn!=p.connection){
                        synchronized(DanpungExistingAp.class){
                            if(service.get()==owner&&attached==token&&p.dispatchSeq==w.seq)AA_PENDING.remove(p);
                        }
                        continue;
                    }
                    String method=p.kind==1?"handleRequestInfo":p.kind==2?"sendStartRequestMessage":p.kind==5?"handleStartRequest":"sendVersionRequestMessage";
                    Class<?>[] sig=p.kind==4?new Class<?>[]{String.class,Boolean.TYPE}:new Class<?>[]{String.class};
                    Method m=explorer.getClass().getDeclaredMethod(method,sig);m.setAccessible(true);
                    if(!authorized(w,owner,explorer,true))continue;
                    Long prevDeadline=REPLAY_DEADLINE.get();
                    REPLAY_DEADLINE.set(Long.valueOf(p.deadline));
                    try{
                        if(p.kind==4){
                            m.invoke(explorer,p.peer,p.extra);
                            aaverLog(5,Boolean.TRUE.equals(p.extra),3);
                        }else{
                            m.invoke(explorer,p.peer);
                        }
                    }finally{
                        if(prevDeadline==null)REPLAY_DEADLINE.remove();else REPLAY_DEADLINE.set(prevDeadline);
                    }
                }catch(Throwable ignored){
                    synchronized(DanpungExistingAp.class) {
                        if(w.item.dispatchSeq==w.seq)AA_PENDING.remove(w.item);
                    }
                }
            }}))for(AaWork w:waiting)if(w.item.dispatchSeq==w.seq)w.item.dispatching=false;
        }
    }

    // A worker can publish between current() and state(). Only a live second
    // sample allows external dispatch. Pending/unavailable requests stay queued.
    private static int dispatchTransport(){
        if(ExistingApClient.current()!=null)return ExistingApClient.STATE_EXTERNAL_READY;
        int state=ExistingApClient.state();
        boolean live=state==ExistingApClient.STATE_EXTERNAL_READY&&ExistingApClient.current()!=null;
        return WirelessPolicy.decide(906,state,1,live?1:0);
    }

    // Each DEX retains only its own delivery primitive. Superseded callbacks
    // cannot release a newer request, even if the service object was reused.
    private static final class PpWake extends PendingWake {
        PpWake(){super(2);}
        @Override void beforeDetach(Object owner){ppDevices("detachDevices",owner);}
        @Override void dispatch(Object owner,long token,long now){postReady(owner,token,now);}
        @Override void resume(Object owner,int kind)throws Exception{
            if(kind==1)resumePpStock(owner);else resumePhone(owner);
        }
    }
    private static final class DipoWake extends PendingWake {
        DipoWake(){super(4);}
        @Override void onStock(ServiceBinding binding){builtInConnectivity(binding);}
        @Override void dispatch(Object owner,long token,long now){postReady(owner,token,now);}
        @Override void resume(Object owner,int kind)throws Exception{resumeDipoStock(owner);}
    }

    private static final class IapWake extends PendingWake {
        IapWake(){super(3);}
        @Override boolean send(ServiceBinding binding,Object owner,ApLease lease,String lockMethod,String handleMethod){
            return sendIapSettings(binding,owner,lease,lockMethod,handleMethod);
        }
        @Override void dispatch(Object owner,long token,long now){
            dispatchIapLocked(owner,token,now);
        }
    }

    private static void dispatchIapLocked(Object owner,long token,long now){
        PendingWake wake=pendingWake;
        if(wake==null||service.get()!=owner||attached!=token||!wake.step(2,now))return;
        offerIapLocked(wake,owner,token,wake.sequence(),0);
    }

    private static void recycleQuietly(Message msg){
        if(msg==null)return;
        try{msg.getClass().getMethod("recycle").invoke(msg);}catch(Throwable ignored){ }
    }

    @SuppressWarnings("unchecked")
    private static boolean tryOfferIap12(Object owner){
        Message request=null;
        try{
            Object queue=field(owner.getClass(),"mMsgQueue").get(null);
            if(!(queue instanceof BlockingQueue))return false;
            request=Message.obtain();
            request.what=12;
            if(((BlockingQueue<Object>)queue).offer(request))return true;
            recycleQuietly(request);
            return false;
        }catch(Throwable ignored){
            recycleQuietly(request);
            return false;
        }
    }

    private static void scheduleIapRetryLocked(final Object owner,final long token,final long reqSeq,final int attempt){
        PendingWake wake=pendingWake;
        if(wake==null||!wake.valid(owner,token,reqSeq))return;
        if(!ExistingApClient.post(new Runnable(){public void run(){
            runIapRetry(owner,token,reqSeq,attempt);
        }})&&wake.valid(owner,token,reqSeq))wake.step(5,0);
    }

    private static synchronized void runIapRetry(final Object owner,final long token,final long seq,final int attempt){
        PendingWake wake=pendingWake;
        if(wake==null||!wake.valid(owner,token,seq))return;
        int transport=dispatchTransport();
        long now=ExistingApClient.now();
        if(wake.valid(owner,token,seq)&&wake.advance(7,now,transport)==1)
            offerIapLocked(wake,owner,token,seq,attempt);
    }

    private static void offerIapLocked(PendingWake wake,final Object owner,final long token,final long seq,int attempt){
        boolean accepted=tryOfferIap12(owner);
        long now=ExistingApClient.now();
        if(!wake.valid(owner,token,seq))return;
        final int next=wake.advance(8,now,accepted?-1:attempt);
        if(next<=0)return;
        if((next>>>8)==0){scheduleIapRetryLocked(owner,token,seq,next);return;}
        try{
            scheduleRetryLocked(new Runnable(){public void run(){
                synchronized(DanpungExistingAp.class){
                    scheduleIapRetryLocked(owner,token,seq,next&255);
                }
            }},next>>>8);
        }catch(Throwable refused){wake.step(5,0);}
    }

    private static void resumePpStock(Object owner)throws Exception{
        Class<?> ctxType=contextParamType;
        if(owner==null||ctxType==null||!ctxType.isInstance(owner))return;
        ClassLoader loader=owner.getClass().getClassLoader();
        if(loader==null)loader=DanpungExistingAp.class.getClassLoader();
        Class<?> helper=type(loader,ppHelperClass);
        Method check=helper.getDeclaredMethod("b",ctxType,String.class);check.setAccessible(true);
        if(Boolean.TRUE.equals(check.invoke(null,owner,"HOTSPOT"))){
            Method off=helper.getDeclaredMethod("l",ctxType);off.setAccessible(true);
            off.invoke(null,owner);
        }
        boolean alreadyConn=Boolean.TRUE.equals(check.invoke(null,owner,"CONNECTIVITY"));
        Method on=helper.getDeclaredMethod("k",ctxType);on.setAccessible(true);
        on.invoke(null,owner);
        if(alreadyConn)resumePhone(owner);
    }
    private static void resumeDipoStock(Object owner)throws Exception{
        Class<?> ctxType=contextParamType;
        if(owner==null||ctxType==null||!ctxType.isInstance(owner))return;
        ClassLoader loader=owner.getClass().getClassLoader();
        if(loader==null)loader=DanpungExistingAp.class.getClassLoader();
        Class<?> bridge=type(loader,dipoBridgeClass);
        Method ensureHotspot=bridge.getDeclaredMethod("ensureHotspot",ctxType);ensureHotspot.setAccessible(true);
        ensureHotspot.invoke(null,owner);
    }

    private static int aaSecurity(ClassLoader loader)throws Exception{
        Class<?> c=type(loader,GPM+"proto.WifiDiscoveryProtos$WifiSecurityMode");
        Object value=c.getField("WPA2_PERSONAL").get(null);
        return ((Integer)call(value,"getNumber")).intValue();
    }
    private static Class<?> type(ClassLoader loader,String name)throws Exception{return Class.forName(name,true,loader);}
    /** PhoneProjection's switch machinery. Named only by string, so the DEX closure (toolchain/chain/dex_closure.py)
     * leaves it out of HKMC_GPM, HKMC_DiPO and Iap2ServerApp, which never take role 2. */
    static final String PP_SWITCH="kr.danpung.usbexisting.DanpungPendingSwitch";
    private static volatile Class<?> ppSwitchClass;
    private static volatile boolean ppSwitchResolved;
    private static volatile Method ppAttachDevices,ppDetachDevices,ppNameMethod;

    private static void rethrowIfThreadDeath(Throwable error){
        if(error instanceof java.lang.reflect.InvocationTargetException){
            Throwable cause=((java.lang.reflect.InvocationTargetException)error).getCause();
            if(cause instanceof Error&&"java.lang.ThreadDeath".equals(cause.getClass().getName()))throw (Error)cause;
        }
        if(error instanceof Error&&"java.lang.ThreadDeath".equals(error.getClass().getName()))throw (Error)error;
    }

    private static Class<?> resolvePpSwitch(){
        if(ppSwitchResolved)return ppSwitchClass;
        synchronized(DanpungExistingAp.class){
            if(ppSwitchResolved)return ppSwitchClass;
            try{
                ClassLoader loader=DanpungExistingAp.class.getClassLoader();
                ppSwitchClass=loader==null?Class.forName(PP_SWITCH):Class.forName(PP_SWITCH,true,loader);
            }catch(Throwable unavailable){
                rethrowIfThreadDeath(unavailable);
                ppSwitchClass=null;
            }
            ppSwitchResolved=true;
            return ppSwitchClass;
        }
    }

    private static synchronized void latchPpSwitchBroken(){
        ppSwitchClass=null;
        ppAttachDevices=null;
        ppDetachDevices=null;
        ppNameMethod=null;
        ppSwitchResolved=true;
    }

    /** DanpungPendingSwitch.attachDevices/detachDevices for role 2. Cached once; missing or broken switch machinery
     * latches permanently and falls back cleanly without crashing PhoneProjection. */
    private static void ppDevices(String name,Object owner){
        Class<?> sw=resolvePpSwitch();
        if(sw==null)return;
        try{
            boolean attach="attachDevices".equals(name);
            if(!attach&&!"detachDevices".equals(name))return;
            Method m=attach?ppAttachDevices:ppDetachDevices;
            if(m==null){
                m=sw.getDeclaredMethod(name,Object.class);
                m.setAccessible(true);
                if(attach)ppAttachDevices=m;else ppDetachDevices=m;
            }
            m.invoke(null,owner);
        }catch(Throwable broken){
            rethrowIfThreadDeath(broken);
            latchPpSwitchBroken();
        }
    }
    private static void resumePhone(Object owner) throws Exception {
        String name = ppResumeName(owner);
        if (name == null) return;
        Method resume = owner.getClass().getMethod(name);
        if (resume.getReturnType() == Void.TYPE && !java.lang.reflect.Modifier.isStatic(resume.getModifiers())) {
            resume.setAccessible(true);
            resume.invoke(owner);
        }
    }

    // The shared helper also runs without the switch class. Never guess the
    // real service action on a missing, broken or partial table.
    private static String ppResumeName(Object owner){
        Class<?> sw=resolvePpSwitch();
        String fallback = owner != null && "com.daudio.app.phoneprojection.wireless.service.WirelessPhoneProjectionService"
                .equals(owner.getClass().getName()) ? null : "dg";
        if(sw==null)return fallback;
        try{
            Method m=ppNameMethod;
            if(m==null){
                m=sw.getDeclaredMethod("ppName",Object.class,String.class);
                m.setAccessible(true);
                ppNameMethod=m;
            }
            Object name=m.invoke(null,owner,"dg");
            if(name instanceof String)return (String)name;
            latchPpSwitchBroken();
        }catch(Throwable broken){
            rethrowIfThreadDeath(broken);
            latchPpSwitchBroken();
        }
        return fallback;
    }
    // Empty parameter and argument arrays are immutable by construction.
    private static final Class<?>[] NO_TYPES = new Class<?>[0];
    private static Object call(Object target, String name) throws Exception {
        return call(target, name, NO_TYPES, (Object[])NO_TYPES);
    }
    private static Object call(Object target,String name,Class<?>[] signature,Object...args)throws Exception{
        Method m=target.getClass().getMethod(name,signature);m.setAccessible(true);return m.invoke(target,args);
    }
    private static Field field(Class<?> type,String name)throws Exception{
        Field f=type.getDeclaredField(name);f.setAccessible(true);return f;
    }
    private static Object invoke(Object target,String name,Class<?> type,Object value)throws Exception{
        return call(target,name,new Class<?>[]{type},value);
    }
    private static Object get(Object target,String name)throws Exception{return field(target.getClass(),name).get(target);}
    private static void set(Object target,String name,Object value)throws Exception{field(target.getClass(),name).set(target,value);}

}
