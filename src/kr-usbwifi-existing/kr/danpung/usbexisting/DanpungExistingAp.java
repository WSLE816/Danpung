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
    private static boolean pendingPp,pendingIap,pendingDipo,ppDispatching,iapDispatching,dipoDispatching;
    private static WeakReference<Object> pendingPpOwner,pendingIapOwner,pendingDipoOwner;
    private static long pendingPpTok,pendingIapTok,pendingDipoTok;
    private static long ppDeadline,iapDeadline,dipoDeadline;
    private static long ppRequestSeq,iapRequestSeq,dipoRequestSeq,gpmRequestSeq;
    private static ScheduledThreadPoolExecutor retryTimer;
    private static final int IAP_RETRY_MAX=8;
    private static final long IAP_RETRY_DELAY_MS=75L;
    private static final long AA_VERSION_RETRY_DELAY_MS=100L;
    private static final long AA_VERSION_RETRY_DEADLINE_MS=2000L;
    private static volatile String ppHelperClass="com.daudio.app.phoneprojection.wireless.a.f";
    private static volatile String dipoBridgeClass="com.ev6.cpwl.Bridge";
    private static volatile Class<?> contextParamType=Context.class;
    private static final long RETRY_MS=10000L;
    private static final String AAVER_TAG="DanpungPPSwitch";
    private static final Object AAVER_LOCK=new Object();
    private static int aaverSeq;
    private static volatile Method sysPropGet;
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
        final long deadline;
        final SendFrame parent;
        final int depth;
        boolean sppAttempted;
        boolean sppReported;
        boolean sppOk;
        boolean written;
        SendFrame(Object explorer, String peer, int tag, boolean compat,
                  ServiceBinding binding, Object conn, String initialSelected,
                  long cancelSeq, long startNow, long deadline, SendFrame parent) {
            this.explorer = explorer;
            this.peer = peer;
            this.tag = tag;
            this.compat = compat;
            this.binding = binding;
            this.conn = conn;
            this.initialSelected = initialSelected;
            this.cancelSeq = cancelSeq;
            this.startNow = startNow;
            this.deadline = deadline;
            this.parent = (parent != null && parent.depth < 8) ? parent : null;
            this.depth = this.parent == null ? 1 : this.parent.depth + 1;
        }
    }

    private DanpungExistingAp(){ }

    private static void clearPendingSlotsLocked(){
        pendingPp=false;pendingIap=false;pendingDipo=false;ppDispatching=false;iapDispatching=false;dipoDispatching=false;
        pendingPpOwner=null;pendingIapOwner=null;pendingDipoOwner=null;
        pendingPpTok=0L;pendingIapTok=0L;pendingDipoTok=0L;
        ppDeadline=0L;iapDeadline=0L;dipoDeadline=0L;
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

    private static synchronized void attach(Object owner,PendingWake wake){
        if(owner==null)return;
        int which=wake.targetRole;
        // Repeated lifecycle notifications for one live service must not
        // invalidate an outstanding request or its already posted wake.
        if(service.get()==owner&&role==which&&pendingWake!=null)return;
        service=new WeakReference<Object>(owner);role=which;attached++;
        requestCycle=WirelessPolicy.powerCycle();
        clearPendingSlotsLocked();
        ppRequestSeq++;iapRequestSeq++;dipoRequestSeq++;gpmRequestSeq++;
        if(pendingWake!=null&&pendingWake.targetRole!=which)pendingWake.detached();
        wake.replaced();
        pendingWake=wake;
        ExistingApClient.listenState(wake);
        ExistingApClient.start(which);
        signalReady();
        if(pendingWake==wake&&service.get()==owner)ExistingApClient.bindRoute(which);
    }
    public static void attachGpm(Object owner){attach(owner,new GpmWake());}

    // diagnostic is independent of the AP lease and of this class's state.
    public static void attachPp(Object owner){attach(owner,new PpWake());ppDevices("attachDevices",owner);}
    public static void attachIap2(Object owner){attach(owner,new IapWake());}
    public static void attachDipo(Object owner){attach(owner,new DipoWake());}
    public static synchronized void detach(Object owner){
        if(role==2)ppDevices("detachDevices",owner);
        if(service.get()!=owner)return;
        service.clear();attached++;clearPendingSlotsLocked();
        ppRequestSeq++;iapRequestSeq++;dipoRequestSeq++;gpmRequestSeq++;
        ExistingApClient.listenState(null);
        ExistingApClient.stop();
        if(pendingWake!=null)pendingWake.detached();
        pendingWake=null;
    }

    private static synchronized boolean ensure(int which){
        if(role!=which||service.get()==null)return false;
        ExistingApClient.start(which);return true;
    }
    private static boolean owns(int which){return ensure(which)&&(ExistingApClient.current()!=null||ExistingApClient.blockStaleExternal());}

    /** -1 = unchanged built-in path; 0 = revoked external AP; 2 = connectivity AP. */
    public static int aaMode(){if(!ensure(1))return -1;return ExistingApClient.current()!=null?2:ExistingApClient.blockStaleExternal()?0:-1;}
    public static int ppMode(){if(!ensure(2))return -1;return ExistingApClient.current()!=null?2:ExistingApClient.blockStaleExternal()?0:-1;}
    public static boolean aaOverride(){return owns(1);}
    public static boolean ppOwn(){return owns(2);}
    public static boolean dipoOwn(){
        ServiceBinding b=snapshotBinding(4,null);
        if(b==null)return false;
        if(ExistingApClient.current()!=null){
            synchronized(DanpungExistingAp.class){
                if(bindingCurrentLocked(b)){
                    pendingDipo=false;pendingDipoOwner=null;pendingDipoTok=0L;dipoDispatching=false;dipoRequestSeq++;
                }
            }
            return true;
        }
        int st=ExistingApClient.state();
        if(st==ExistingApClient.STATE_EXTERNAL_READY){
            synchronized(DanpungExistingAp.class){
                if(bindingCurrentLocked(b)){
                    pendingDipo=false;pendingDipoOwner=null;pendingDipoTok=0L;dipoDispatching=false;dipoRequestSeq++;
                }
            }
            return true;
        }
        if(st==ExistingApClient.STATE_EXTERNAL_PENDING||st==ExistingApClient.STATE_UNAVAILABLE){
            synchronized(DanpungExistingAp.class){
                if(!bindingCurrentLocked(b))return true;
                long now=ExistingApClient.now();
                if(!pendingDipo||now>dipoDeadline)dipoDeadline=now+RETRY_MS;
                pendingDipo=true;
                pendingDipoOwner=new WeakReference<Object>(b.owner);
                pendingDipoTok=b.token;
                dipoDispatching=false;
                dipoRequestSeq++;
                int after=ExistingApClient.state();
                if(ExistingApClient.current()!=null||after==ExistingApClient.STATE_EXTERNAL_READY){
                    pendingDipo=false;pendingDipoOwner=null;pendingDipoTok=0L;
                }else if(after==ExistingApClient.STATE_STOCK){
                    signalPending();
                }
            }
            return true;
        }
        synchronized(DanpungExistingAp.class){
            if(!bindingCurrentLocked(b))return false;
            pendingDipo=false;pendingDipoOwner=null;pendingDipoTok=0L;dipoDispatching=false;dipoRequestSeq++;
        }
        // 외부 AP가 없는 내장 경로(Bridge.ensureHotspot, resumeDipoStock 재진입 포함): 순정 판정은 그대로 두고
        // 저장된 SoftAP 설정을 실제 Connectivity AP 설정으로 맞춘다.
        if(st==ExistingApClient.STATE_STOCK)b.wake.onStock(b);
        return false;
    }

    /** NetworkManagementService.startAccessPoint()가 Connectivity SSID를 쓰는 조건의 CarPlay IE(WifiApConfigStore.getDefaultCarPlayIE). */
    static final String CONNECTIVITY_IE="0000020021";
    private static final long BUILTIN_FIX_COOLDOWN_MS=60000L;
    private static final int BUILTIN_FIX_MAX=3;
    private static long builtInFixAt,builtInSkipLoggedAt=-1L;
    private static int builtInFixes;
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
            return (status==0||status==1)&&gpmValue(owner,"getGPMConnectedMode")==0;
        }catch(Throwable unknown){return false;}
    }

    private static void builtInConnectivity(ServiceBinding binding){
        Object owner=binding.owner;
        Class<?> ctxType=contextParamType;
        if(owner==null||ctxType==null||!ctxType.isInstance(owner))return;
        Object wifi,config;
        try{
            wifi=call(owner,"getSystemService",new Class<?>[]{String.class},"wifi");
            if(wifi==null)return;
            config=call(wifi,"getWifiApConfiguration");
        }catch(Exception unavailable){return;}
        if(config==null||!apHas(config,"vendorSpecific")||!apHas(config,"apMode"))return;
        boolean vendor=apText(config,"vendorSpecific")!=null;
        int mode=apInt(config,"apMode");
        if(vendor&&mode==2)return;
        // WifiService rejects an invalid configuration after the disable already took effect: never stop the AP then.
        try{
            if(Boolean.FALSE.equals(config.getClass().getMethod("isValid").invoke(config)))return;
        }catch(Exception absent){ }
        boolean on=false;
        try{on=Boolean.TRUE.equals(call(wifi,"isWifiApEnabled"));}catch(Exception ignored){ }
        int live=apLiveMode(wifi);
        boolean restart=on&&live==2;
        if(restart&&!dipoWifiIdle(owner))return;
        synchronized(DanpungExistingAp.class){
            if(!bindingCurrentLocked(binding))return;
            long now=ExistingApClient.now();
            if(builtInFixes>=BUILTIN_FIX_MAX
                    ||builtInFixes>0&&now>=builtInFixAt&&now-builtInFixAt<BUILTIN_FIX_COOLDOWN_MS){
                // 반복 기동 요청은 마지막 시도당 한 행만 남긴다.
                if(builtInSkipLoggedAt!=builtInFixAt){
                    builtInSkipLoggedAt=builtInFixAt;
                    writeLog(AP_TAG,"builtin-ap v=1 fix=2 vendor="+(vendor?1:0)+" mode="+mode+" on="+(on?1:0)+" live="+live
                            +" tries="+builtInFixes);
                }
                return;
            }
            builtInFixes++;
            builtInFixAt=now;
        }
        int step=0;
        try{
            if(!vendor)config.getClass().getField("vendorSpecific").set(config,CONNECTIVITY_IE);
            config.getClass().getField("apMode").setInt(config,2);
            step=1;
            // WifiManager.setWifiApConfiguration은 boolean을 돌려준다. false면 저장되지 않은 것으로 보고 재시작하지 않는다.
            if(Boolean.FALSE.equals(apMethod(wifi,"setWifiApConfiguration",config,false).invoke(wifi,config))){
                writeLog(AP_TAG,"builtin-ap v=1 fix=0 step=1 restart="+(restart?1:0));
                return;
            }
            step=2;
            // 같은 WifiApConfigStore 채널로 저장 뒤에 처리되는 조회: 실제로 저장된 Connectivity 설정만 재시작에 쓴다.
            Object saved=call(wifi,"getWifiApConfiguration");
            if(saved==null||apText(saved,"vendorSpecific")==null||apInt(saved,"apMode")!=2){
                writeLog(AP_TAG,"builtin-ap v=1 fix=0 step=2 restart="+(restart?1:0));
                return;
            }
            step=3;
            if(restart){
                Method connectivity=apMethod(wifi,"setWifiApEnabledForConnectivity",saved,true);
                if(!dipoWifiIdle(owner))return;
                synchronized(DanpungExistingAp.class){
                    if(!bindingCurrentLocked(binding))return;
                }
                connectivity.invoke(wifi,null,Boolean.FALSE);
                step=4;
                connectivity.invoke(wifi,saved,Boolean.TRUE);
                step=5;
            }
            writeLog(AP_TAG,"builtin-ap v=1 fix=1 restart="+(restart?1:0)+" vendor="+(vendor?1:0)+" mode="+mode
                    +" on="+(on?1:0)+" live="+live);
        }catch(Exception failed){
            writeLog(AP_TAG,"builtin-ap v=1 fix=0 step="+step+" restart="+(restart?1:0));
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

    /*
     * 내장 SoftAP 자격 증명·채널 규칙. kr.danpung.cpc.StartSession(HKMC_DiPO DEX 폐포)의
     * builtInCredentials/configuredChannel과 한 줄씩 같아야 한다(tests/wifi/test_builtin_ap.py가 실제 클래스와 대조).
     * Iap2ServerApp에는 StartSession이 없으므로 여기에 복제한다. 새 클래스를 만들지 않는다(V040 도우미 목록 고정).
     */
    static String[] builtInCredentials(Object wifi,Object config,String authOverride,String factorySsid,String factoryPsk){
        if(config==null)return null;
        String[] normal={apUnquote(apText(config,"SSID")),apUnquote(apText(config,"preSharedKey"))};
        String connSsid=apText(config,"ConnectivitySSID"),connPsk=apText(config,"ConnectivityPSK");
        boolean hasMode=apHas(config,"apMode"),hasVendor=apHas(config,"vendorSpecific");
        int mode=hasMode?apInt(config,"apMode"):apLiveMode(wifi);
        boolean vendor=apRaw(config,"vendorSpecific")!=null;
        if(authOverride!=null&&authOverride.length()>0)return normal;
        if(factorySsid!=null&&factorySsid.length()>0&&factoryPsk!=null&&factoryPsk.length()>0)
            return new String[]{factorySsid,factoryPsk};
        if((hasMode||hasVendor)?((!hasVendor||vendor)&&mode==2):connSsid!=null&&connPsk!=null)
            return connSsid!=null&&connPsk!=null?new String[]{connSsid,connPsk}:null;
        return normal;
    }

    static int builtInChannel(Object config,String override){
        int channel;
        if(override!=null&&override.length()!=0)channel=Integer.parseInt(override);
        else if(apInt(config,"apMode")!=2&&Boolean.TRUE.equals(apRaw(config,"is24GHzBand")))
            channel=apInt(config,"channel24GHzBand");
        else if(apHas(config,"channel"))channel=apInt(config,"channel");
        else channel=apInt(config,"apChannel");
        if(channel<0||channel>255)throw new IllegalArgumentException("invalid AP channel");
        return channel;
    }

    private static int apLiveMode(Object wifi){
        if(wifi==null)return -1;
        try{
            Object value=wifi.getClass().getMethod("getWifiApMode").invoke(wifi);
            return value instanceof Integer?((Integer)value).intValue():-1;
        }catch(Throwable ignored){return -1;}
    }
    private static boolean apHas(Object target,String name){
        try{target.getClass().getField(name);return true;}catch(Exception e){return false;}
    }
    private static Object apRaw(Object target,String name){
        try{return target.getClass().getField(name).get(target);}catch(Exception e){return null;}
    }
    private static int apInt(Object target,String name){
        try{return target.getClass().getField(name).getInt(target);}catch(Exception e){return 0;}
    }
    private static String apText(Object config,String name){
        try{
            Object value=config.getClass().getField(name).get(config);
            return value instanceof String&&((String)value).length()>0?(String)value:null;
        }catch(Exception e){return null;}
    }
    private static String apUnquote(String value){
        return value!=null&&value.length()>=2&&value.startsWith("\"")&&value.endsWith("\"")
                ?value.substring(1,value.length()-1):value;
    }
    private static String apProp(String key){
        try{
            Method get=sysPropGet;
            if(get==null){
                get=Class.forName("android.os.SystemProperties").getMethod("get",String.class,String.class);
                sysPropGet=get;
            }
            Object v=get.invoke(null,key,"");
            return v instanceof String?(String)v:"";
        }catch(Throwable ignored){return "";}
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
            Object wifi=call(owner,"getSystemService",new Class<?>[]{String.class},"wifi");
            if(wifi==null)return -1;
            Object config=call(wifi,"getWifiApConfiguration");
            if(config==null)return -1;
            String auth=apProp("wifi.info.auth"),factorySsid=apProp("wifi.info.factory_ssid"),
                    factoryPsk=apProp("wifi.info.factory_pw");
            boolean modeStale=apHas(config,"apMode")&&apInt(config,"apMode")!=2;
            boolean overridden=auth.length()>0||factorySsid.length()>0&&factoryPsk.length()>0;
            if(modeStale&&!overridden&&apRaw(config,"vendorSpecific")!=null)return -1;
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

    public static boolean ppTurnOn(){
        ServiceBinding b=snapshotBinding(2,null);
        if(b==null)return false;
        int st=ExistingApClient.state();
        if(st==ExistingApClient.STATE_EXTERNAL_READY||st==ExistingApClient.STATE_EXTERNAL_PENDING||st==ExistingApClient.STATE_UNAVAILABLE){
            synchronized(DanpungExistingAp.class){
                if(!bindingCurrentLocked(b))return true;
                long now=ExistingApClient.now();
                if(!pendingPp||now>ppDeadline)ppDeadline=now+RETRY_MS;
                pendingPp=true;
                pendingPpOwner=new WeakReference<Object>(b.owner);
                pendingPpTok=b.token;
                ppDispatching=false;
                ppRequestSeq++;
                int after=ExistingApClient.state();
                if(st==ExistingApClient.STATE_EXTERNAL_READY||ExistingApClient.current()!=null
                        ||after==ExistingApClient.STATE_EXTERNAL_READY
                        ||after==ExistingApClient.STATE_STOCK){
                    signalPending();
                }
            }
            return true;
        }
        synchronized(DanpungExistingAp.class){
            if(bindingCurrentLocked(b)){
                pendingPp=false;pendingPpOwner=null;pendingPpTok=0L;ppDispatching=false;ppRequestSeq++;
            }
        }
        return false;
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
            Object svc = field(explorer.getClass(), "mService").get(explorer);
            if (svc == null) return -1;
            int mode = ((Integer)call(svc, "getGpmConnectMode")).intValue();
            int status = mode <= 0 ? 0 : ((Integer)call(svc, "getGpmStatus",
                    new Class<?>[]{Boolean.TYPE}, Boolean.FALSE)).intValue();
            return WirelessPolicy.decide(36, mode, status, 0, 0, 0L, 0L);
        } catch (Throwable unavailable) { return -1; }
    }

    private static boolean isBusyProjection(Object explorer){
        if(explorer==null)return false;
        if(gpmProjectionState(explorer)==1)return true;
        try{
            Object dipo=field(explorer.getClass(),"mDipoManager").get(explorer);
            return dipo!=null && ((Integer)call(dipo,"getCurrentDiPOStat")).intValue()>0;
        }catch(Throwable unavailable){return false;}
    }

    /** Require positive evidence of idle from both services, including DiPO == 0. */
    private static boolean isConfirmedIdleForStaleBypass(Object explorer){
        if(explorer==null||gpmProjectionState(explorer)!=0)return false;
        try{
            Object dipo=field(explorer.getClass(),"mDipoManager").get(explorer);
            if(dipo==null)return false;
            int stat=((Integer)call(dipo,"getCurrentDiPOStat")).intValue();
            return stat==0;
        }catch(Throwable unavailable){return false;}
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
        if(isBusyProjection(explorer)&&isLiveSppPeer(explorer,peer))return false;
        return deferAa(explorer,peer,5,null);
    }
    public static boolean aaDeferVersion(Object explorer,String peer,boolean compatibility){return deferAa(explorer,peer,4,Boolean.valueOf(compatibility));}

    private static synchronized boolean deferAa(Object explorer,String peer,int kind,Object extra){
        if(!ensure(1))return false;
        if(!beginCycleLocked())return true;
        if(ExistingApClient.current()!=null)return false;
        if(!ExistingApClient.pendingHint())return ExistingApClient.blockStaleExternal();
        // Never replay a request against a new peer, a new SPP connection to the
        // same peer, cancellation, or a disabled projection session.
        try{
            String initialSelected=kind==4?startRequestDevice(explorer):null;
            Object connection=kind==4
                    ?connectionForVersion(explorer,peer,null,false)
                    :connection(explorer,peer,kind);
            if(connection==null)return true;
            long now=ExistingApClient.now();
            long cseq=cancelSeqLocked(explorer);
            Long inherited=GpmWake.REPLAY_DEADLINE.get();
            long targetDeadline=inherited!=null?Math.min(now+RETRY_MS,inherited.longValue()):now+RETRY_MS;
            if(targetDeadline<now)return true;
            PendingAa existing=null;
            for(int i=GpmWake.AA_PENDING.size()-1;i>=0;i--){
                PendingAa p=GpmWake.AA_PENDING.get(i);
                Object o=p.owner.get();
                if(o==null||p.token!=attached||p.deadline<now||p.cancelSeq!=cancelSeqLocked(o)){
                    GpmWake.AA_PENDING.remove(i);
                    continue;
                }
                if(p.sameKey(explorer,peer,kind,extra,connection,attached,cseq)){
                    existing=p;
                }
            }
            int deferLogWhy=0;
            if(existing!=null){
                existing.dispatching=false;
                existing.dispatchSeq=++gpmRequestSeq;
                if(kind==4)deferLogWhy=2;
            }else if(GpmWake.AA_PENDING.size()<8){
                GpmWake.AA_PENDING.add(new PendingAa(explorer,peer,kind,extra,connection,initialSelected,attached,cseq,targetDeadline));
                if(kind==4)deferLogWhy=1;
            }else if(kind==4){
                deferLogWhy=4;
            }
            if(deferLogWhy!=0)aaverLog(5,Boolean.TRUE.equals(extra),deferLogWhy);
        }catch(Throwable ignored){ }
        return true;
    }
    private static Object connectionForVersion(
            Object explorer,String peer,String initialSelected,boolean hasInitialSnapshot){
        if(explorer==null||peer==null||peer.length()==0){
            aaverLog(6,false,1);
            return null;
        }
        try{
            if(!wirelessEnabled(explorer)){
                aaverLog(6,false,1);
                return null;
            }
        }catch(Throwable ignored){
            aaverLog(6,false,1);
            return null;
        }
        Object selObj;
        try{
            selObj=call(explorer,"getStartRequestDevice");
        }catch(Throwable ignored){
            return null;
        }
        if(selObj!=null&&!(selObj instanceof String))return null;
        String curSelected=(String)selObj;
        Map<?,?> map;
        try{
            map=links(explorer);
        }catch(Throwable ignored){
            map=null;
        }
        if(map==null){
            aaverLog(6,false,3);
            return null;
        }
        boolean staleBypass=false;
        if(curSelected!=null&&!"".equals(curSelected)&&!peer.equals(curSelected)){
            // Allow stale selected-peer bypass only when the same stale peer already existed
            // before this request began, has no active RFCOMM thread, and projection is confirmed idle.
            if(hasInitialSnapshot
                    &&(initialSelected==null||"".equals(initialSelected)
                            ||peer.equals(initialSelected)||!curSelected.equals(initialSelected))){
                aaverLog(6,false,2);
                return null;
            }
            if(map.get(curSelected)!=null||!isConfirmedIdleForStaleBypass(explorer)){
                aaverLog(6,false,2);
                return null;
            }
            staleBypass=true;
        }
        Object conn=map.get(peer);
        if(conn==null){
            aaverLog(6,false,3);
            return null;
        }
        if(staleBypass){
            aaverLog(6,false,4);
        }
        return conn;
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
        if(!peer.equals(selected)&&(kind==1||selected!=null&&!"".equals(selected)))return null;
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
            call(data,"setWifissid",new Class<?>[]{String.class},s.ssid);
            call(data,"setWifiPassword",new Class<?>[]{String.class},s.psk);
            call(data,"setWifiBssid",new Class<?>[]{String.class},s.bssid);
            call(data,"setHostIP",new Class<?>[]{String.class},s.ipv4);
            call(data,"setPort",new Class<?>[]{Integer.TYPE},Integer.valueOf(40515));
            call(data,"setWifiSecurityMode",new Class<?>[]{Integer.TYPE},Integer.valueOf(aaSecurity(loader)));
            call(data,"setSupportedChannels",new Class<?>[]{int[].class},new int[]{s.frequency});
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
            call(b,"setWifiSsid",new Class<?>[]{String.class},s.ssid);
            call(b,"setWifiPassword",new Class<?>[]{String.class},s.psk);
            call(b,"setWifiSecurityMode",new Class<?>[]{Integer.TYPE},Integer.valueOf(aaSecurity(loader)));
            call(b,"addSupportedWifiChannels",new Class<?>[]{int[].class},new int[]{s.frequency});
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
        Object creds=null,info=null;
        try{creds=field(stub.getClass(),"mWifiCreds").get(stub);}catch(Throwable ignored){ }
        try{info=field(stub.getClass(),"mWifiInfoValue").get(stub);}catch(Throwable ignored){ }
        ApLease credLease=creds==null?null:GpmWake.EXT_CRED_INSTANCES.get(creds);
        ApLease infoLease=info==null?null:GpmWake.EXT_DATA_INSTANCES.get(info);
        if(credLease==null&&infoLease==null){
            // Neither field holds a Danpung-generated external credential object: leave stock objects untouched.
            return;
        }
        GpmWake.CREDS.put(stub,Boolean.TRUE);
        if(credLease!=null&&!ExistingApClient.current(credLease)){
            try{set(stub,"mWifiCreds",null);}catch(Throwable ignored){ }
        }
        if(infoLease!=null&&!ExistingApClient.current(infoLease)){
            try{set(stub,"mWifiInfoValue",null);}catch(Throwable ignored){ }
        }
    }

    /** Both normal and compatibility version requests advertise the actual AP band/frequency. */
    public static void aaVersion(Object builder){
        if(!ensure(1))return;ApLease s=ExistingApClient.current();if(s==null)return;
        try{
            Class<?> channel=type(builder.getClass().getClassLoader(),GPM+"proto.WifiDiscoveryProtos$WifiChannelType");
            Object kind=channel.getField(s.frequency<3000?"CHANNELS_24GHZ_ONLY":"CHANNELS_5GHZ_ONLY").get(null);
            call(builder,"setSupportedWifiChannelType",new Class<?>[]{channel},kind);
            call(builder,"clearSupportedWifiChannels");
            call(builder,"addSupportedWifiChannels",new Class<?>[]{Integer.TYPE},Integer.valueOf(s.frequency));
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
        if(Boolean.TRUE.equals(free))return true;
        return !ExistingApClient.attempted()||!ExistingApClient.blockStaleExternal()&&ExistingApClient.current()==null;
    }

    /** Per-call send tracking without altering OEM sendMessage signature (reentrancy & exception safe). */
    public static void aaSendBegin(Object explorer, String peer, int tag){
        SendFrame cur=GpmWake.SEND_STACK.get();
        SendFrame parent=(tag==3&&cur!=null&&cur.tag==4&&cur.explorer==explorer&&samePeer(cur.peer,peer))?cur:null;
        if(tag==4){
            SendFrame incoming=incomingStart(explorer,peer);
            if(incoming!=null){
                GpmWake.SEND_STACK.set(incoming);
                return;
            }
        }
        GpmWake.SEND_STACK.set(new SendFrame(explorer,peer,tag,false,null,null,null,0L,0L,Long.MAX_VALUE,parent));
    }

    // The phone's accepted StartRequest precedes the assignment of the OEM
    // selected address. An empty selection is unambiguous only with one SPP link.
    private static Object incomingLink(Object explorer,String peer) throws Exception {
        Object conn=connection(explorer,peer,5);
        if(conn==null)return null;
        Object device=field(conn.getClass(),"mDevice").get(conn);
        if(!peer.equals(peerAddress(device)))return null;
        Object connected=call(explorer,"getConnectedDevice");
        if(connected!=null&&!"".equals(connected)&&!peer.equals(connected))return null;
        Object selected=call(explorer,"getStartRequestDevice");
        if(peer.equals(selected))return conn;
        if(selected!=null&&!"".equals(selected))return null;
        Map<?,?> map=links(explorer);
        return map!=null&&map.size()==1&&map.get(peer)==conn?conn:null;
    }

    private static SendFrame incomingStart(Object explorer,String peer){
        try{
            Object owner=field(explorer.getClass(),"mService").get(explorer);
            if(owner==null)return null;
            ServiceBinding b=snapshotBinding(1,owner);
            if(b==null||!(b.wake instanceof GpmWake)||((GpmWake)b.wake).ownerThread!=Thread.currentThread())return null;
            long seq;
            synchronized(DanpungExistingAp.class){seq=cancelSeqLocked(explorer);}
            Object conn=incomingLink(explorer,peer);
            if(conn!=null)return new SendFrame(explorer,peer,4,false,b,conn,null,seq,0L,Long.MAX_VALUE,null);
        }catch(Throwable unavailable){ /* keep the original send and service checks */ }
        return null;
    }

    // A phone reconnect can reach sendStartServiceWireless with no wireless
    // session. Reuse the stock preparation once, only after a confirmed write.
    // Never initiate another negotiation or force a connection status.
    private static void prepareIncomingStart(SendFrame response){
        SendFrame request=response.parent;
        if(request==null||request.tag!=4||request.binding==null||request.conn==null
                ||!response.sppAttempted||!response.sppReported||!response.sppOk)return;
        Object explorer=request.explorer,owner=request.binding.owner;
        try{
            if(field(explorer.getClass(),"mService").get(explorer)!=owner
                    ||field(owner.getClass(),"mWirelessExplorer").get(owner)!=explorer
                    ||field(owner.getClass(),"mWifiTransport").get(owner)!=null)return;
            Object dipo=field(explorer.getClass(),"mDipoManager").get(explorer);
            if(!Integer.valueOf(0).equals(call(dipo,"getCurrentDiPOStat"))
                    ||!Boolean.FALSE.equals(call(owner,"isStartWaiting"))
                    ||((Integer)call(owner,"getSystemResetType")).intValue()>=0
                    ||!Integer.valueOf(0).equals(call(owner,"getGpmConnectMode")))return;
            Object manager=field(owner.getClass(),"mConnectionManager").get(owner);
            if(manager==null||field(manager.getClass(),"mWirelessSession").get(manager)!=null
                    ||!Integer.valueOf(0).equals(call(owner,"getWirelessConnectStatus"))
                    ||incomingLink(explorer,request.peer)!=request.conn)return;
            synchronized(DanpungExistingAp.class){
                if(!bindingCurrentLocked(request.binding)||cancelSeqLocked(explorer)!=request.cancelSeq)return;
            }
            call(explorer,"isEnableWirelessConnect",new Class<?>[]{String.class},request.peer);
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
        long deadline=startNow>=0L?startNow+AA_VERSION_RETRY_DEADLINE_MS:Long.MAX_VALUE;
        GpmWake.SEND_STACK.set(new SendFrame(explorer,peer,1,compat,b,conn,initialSelected,cseq,startNow,deadline,null));
    }
    public static void aaSppWriteAttempt(String peer){
        SendFrame f=GpmWake.SEND_STACK.get();
        if(f!=null&&samePeer(f.peer,peer)){
            f.sppAttempted=true;
            f.sppReported=false;
            f.sppOk=false;
        }
    }
    public static void aaSppWriteResult(String peer, boolean ok){
        SendFrame f=GpmWake.SEND_STACK.get();
        if(f!=null&&samePeer(f.peer,peer)&&f.sppAttempted){
            f.sppReported=true;
            f.sppOk=ok;
            if(ok)WirelessPolicy.trace(11,0L,1);
        }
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
            GpmWake.ANSWERED_CONNECTIONS.put(conn,Boolean.TRUE);
        }
    }
    public static void aaSendWritten(Object explorer, String peer){
        SendFrame f=GpmWake.SEND_STACK.get();
        if(f!=null&&f.explorer==explorer&&samePeer(f.peer,peer))f.written=!f.sppAttempted||f.sppOk;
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
        boolean ok=matched.written;
        SendFrame next=matched.parent;
        if(ok&&next!=null&&next.explorer==explorer&&samePeer(next.peer,peer))next.written=true;
        if(ok&&tag==3)prepareIncomingStart(matched);
        if(tag==1){
            if(ok){
                Object sentConn=matched.conn;
                if(sentConn==null&&explorer!=null&&peer!=null&&peer.length()!=0){
                    try{ sentConn=connection(explorer,peer,4); }catch(Throwable ignored){ }
                }
                if(sentConn!=null){
                    synchronized(DanpungExistingAp.class){
                        GpmWake.SENT_VERSION_CONNECTIONS.put(sentConn,Boolean.TRUE);
                    }
                }
            }else if(matched.sppAttempted&&!matched.sppOk){
                aaverLog(1,matched.compat,matched.sppReported?0:1);
                maybeScheduleAaVersionRetry(matched);
            }
        }
        return ok;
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
    private static boolean isAaAlreadyConnected(Object explorer){
        if(explorer==null)return false;
        try{
            Object svc=field(explorer.getClass(),"mService").get(explorer);
            if(svc!=null){
                int st=((Integer)call(svc,"getGpmStatus",new Class<?>[]{Boolean.TYPE},Boolean.FALSE)).intValue();
                if(st>=6)return true;
            }
        }catch(Throwable ignored){ }
        return false;
    }
    private static boolean canCleanupFailedVersionAtLocked(
            ServiceBinding b, Object explorer, Object conn, long cseq, long startNow, long now){
        if(!bindingCurrentLocked(b)||cancelSeqLocked(explorer)!=cseq)return false;
        if(now<startNow)return false;
        return !GpmWake.ANSWERED_CONNECTIONS.containsKey(conn)&&!GpmWake.SENT_VERSION_CONNECTIONS.containsKey(conn);
    }
    private static boolean canCleanupFailedVersionLocked(
            ServiceBinding b, Object explorer, Object conn, long cseq, long startNow){
        return canCleanupFailedVersionAtLocked(b,explorer,conn,cseq,startNow,ExistingApClient.now());
    }
    private static boolean canSendVersionRetryLocked(
            ServiceBinding b, Object explorer, Object conn, long cseq, long startNow, long deadline){
        long now=ExistingApClient.now();
        return canCleanupFailedVersionAtLocked(b,explorer,conn,cseq,startNow,now)
                &&!GpmWake.FINAL_FAILED_CONNECTIONS.containsKey(conn)&&now<=deadline;
    }
    private static void maybeScheduleAaVersionRetry(SendFrame matched){
        final Object explorer=matched.explorer;
        final String peer=matched.peer;
        final ServiceBinding b=matched.binding;
        final Object conn=matched.conn;
        final String initialSelected=matched.initialSelected;
        final long cseq=matched.cancelSeq;
        final long startNow=matched.startNow;
        final long deadline=matched.deadline;
        final boolean compat=matched.compat;
        if(explorer==null||peer==null||peer.length()==0||b==null||conn==null)return;
        if(isAaAlreadyConnected(explorer))return;
        if(connectionForVersion(explorer,peer,initialSelected,true)!=conn)return;
        final WeakReference<Object> exRef=new WeakReference<Object>(explorer);
        final WeakReference<Object> connRef=new WeakReference<Object>(conn);
        boolean scheduledRetry=false;
        boolean scheduleFinalCleanup=false;
        int finalCleanupWhy=0;
        synchronized(DanpungExistingAp.class){
            long now=ExistingApClient.now();
            if(!canCleanupFailedVersionAtLocked(b,explorer,conn,cseq,startNow,now))return;
            if(!GpmWake.RETRIED_CONNECTIONS.containsKey(conn)){
                if(now<=deadline){
                    GpmWake.RETRIED_CONNECTIONS.put(conn,Boolean.TRUE);
                    try{
                        scheduleRetryLocked(new Runnable(){public void run(){
                            Object ex=exRef.get();
                            Object expectedConn=connRef.get();
                            if(ex==null||expectedConn==null)return;
                            synchronized(DanpungExistingAp.class){
                                if(!canCleanupFailedVersionLocked(b,ex,expectedConn,cseq,startNow))return;
                            }
                            ExistingApClient.post(new Runnable(){public void run(){
                                try{
                                    Object curEx=exRef.get();
                                    Object curConn=connRef.get();
                                    if(curEx==null||curConn==null)return;
                                    synchronized(curEx){
                                        synchronized(DanpungExistingAp.class){
                                            if(!canCleanupFailedVersionLocked(b,curEx,curConn,cseq,startNow))return;
                                        }
                                        if(isAaAlreadyConnected(curEx))return;
                                        if(connectionForVersion(curEx,peer,initialSelected,true)!=curConn)return;
                                        int action=0;
                                        synchronized(DanpungExistingAp.class){
                                            if(canSendVersionRetryLocked(b,curEx,curConn,cseq,startNow,deadline)){
                                                action=1;
                                            }else if(canCleanupFailedVersionLocked(b,curEx,curConn,cseq,startNow)
                                                    &&!GpmWake.FINAL_FAILED_CONNECTIONS.containsKey(curConn)){
                                                GpmWake.FINAL_FAILED_CONNECTIONS.put(curConn,Boolean.TRUE);
                                                action=2;
                                            }
                                        }
                                        if(action==1){
                                            Method m=curEx.getClass().getDeclaredMethod(
                                                    "sendVersionRequestMessage",String.class,Boolean.TYPE);
                                            m.setAccessible(true);
                                            aaverLog(3,compat,0);
                                            m.invoke(curEx,peer,Boolean.valueOf(compat));
                                        }else if(action==2){
                                            Method d=curEx.getClass().getDeclaredMethod("rfcommDisconnect",String.class);
                                            d.setAccessible(true);
                                            aaverLog(4,compat,1);
                                            d.invoke(curEx,peer);
                                        }
                                    }
                                }catch(Throwable ignored){ }
                            }});
                        }},AA_VERSION_RETRY_DELAY_MS);
                        scheduledRetry=true;
                    }catch(Throwable ignored){ }
                }else{
                    GpmWake.RETRIED_CONNECTIONS.put(conn,Boolean.TRUE);
                    if(!GpmWake.FINAL_FAILED_CONNECTIONS.containsKey(conn)){
                        scheduleFinalCleanup=true;
                        finalCleanupWhy=1;
                    }
                }
            }else if(!GpmWake.FINAL_FAILED_CONNECTIONS.containsKey(conn)){
                scheduleFinalCleanup=true;
                finalCleanupWhy=0;
            }
        }
        if(scheduledRetry){
            aaverLog(2,compat,0);
        }
        if(scheduleFinalCleanup){
            final int cleanupWhy=finalCleanupWhy;
            ExistingApClient.post(new Runnable(){public void run(){
                try{
                    Object curEx=exRef.get();
                    Object curConn=connRef.get();
                    if(curEx==null||curConn==null)return;
                    synchronized(curEx){
                        synchronized(DanpungExistingAp.class){
                            if(!canCleanupFailedVersionLocked(b,curEx,curConn,cseq,startNow)
                                    ||GpmWake.FINAL_FAILED_CONNECTIONS.containsKey(curConn))return;
                        }
                        if(isAaAlreadyConnected(curEx))return;
                        if(connectionForVersion(curEx,peer,initialSelected,true)!=curConn)return;
                        synchronized(DanpungExistingAp.class){
                            if(!canCleanupFailedVersionLocked(b,curEx,curConn,cseq,startNow)
                                    ||GpmWake.FINAL_FAILED_CONNECTIONS.containsKey(curConn))return;
                            GpmWake.FINAL_FAILED_CONNECTIONS.put(curConn,Boolean.TRUE);
                        }
                        Method d=curEx.getClass().getDeclaredMethod("rfcommDisconnect",String.class);
                        d.setAccessible(true);
                        aaverLog(4,compat,cleanupWhy);
                        d.invoke(curEx,peer);
                    }
                }catch(Throwable ignored){ }
            }});
        }
    }
    private static boolean aaverLogEnabled(){
        try{
            Method get=sysPropGet;
            if(get==null){
                get=Class.forName("android.os.SystemProperties").getMethod("get",String.class,String.class);
                sysPropGet=get;
            }
            Object v=get.invoke(null,"persist.danpung.log","");
            String s=v instanceof String?((String)v).trim():"";
            if(s.length()>0)return "1".equals(s);
            v=get.invoke(null,"persist.danpung.lane.log","");
            s=v instanceof String?((String)v).trim():"";
            return "1".equals(s);
        }catch(Throwable ignored){
            return false;
        }
    }
    private static int aaverState(){
        try{
            int st=ExistingApClient.state();
            return st>=0&&st<=4?st:-1;
        }catch(Throwable ignored){
            return -1;
        }
    }
    private static void aaverLog(int ev, boolean compat, int why){
        try{
            if(!aaverLogEnabled())return;
            if(ev<1||ev>6)return;
            if(why<0||why>7)why=0;
            int st=aaverState();
            int seq;
            synchronized(AAVER_LOCK){
                if(aaverSeq>=99999999||aaverSeq<0)aaverSeq=0;
                seq=++aaverSeq;
            }
            writeLog(AAVER_TAG,"aaver v=1 seq="+seq+" ev="+ev+" compat="+(compat?1:0)+" state="+st+" why="+why);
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
        if(s==null){
            int st=ExistingApClient.state();
            if(st==ExistingApClient.STATE_EXTERNAL_READY){
                s=ExistingApClient.current();
            }
            if(s==null){
                if(st==ExistingApClient.STATE_EXTERNAL_READY
                        ||st==ExistingApClient.STATE_EXTERNAL_PENDING
                        ||st==ExistingApClient.STATE_UNAVAILABLE){
                    synchronized(DanpungExistingAp.class){
                        if(!bindingCurrentLocked(b))return true;
                        long now=ExistingApClient.now();
                        if(!pendingIap||now>iapDeadline)iapDeadline=now+RETRY_MS;
                        pendingIap=true;
                        pendingIapOwner=new WeakReference<Object>(b.owner);
                        pendingIapTok=b.token;
                        int after=ExistingApClient.state();
                        if(ExistingApClient.current()!=null
                                ||after==ExistingApClient.STATE_EXTERNAL_READY
                                ||after==ExistingApClient.STATE_STOCK){
                            signalPending();
                        }
                    }
                    return true;
                }
                if(st!=ExistingApClient.STATE_STOCK)return false;
            }
        }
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
            pendingIap=false;pendingIapOwner=null;pendingIapTok=0L;iapDispatching=false;iapRequestSeq++;
        }
        Parcel parcel=null;
        java.io.File health=IapNativeHealth.directory(owner);
        String healthGeneration=IapNativeHealth.generation();
        boolean started=false, aborted=false, invoked=false;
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
                if(s!=null&&!ExistingApClient.current(s))return true;
                Method send=owner.getClass().getMethod("Iap2WiFiAccessoryConfigInformation",Long.TYPE,Parcel.class);
                IapNativeHealth.begin(health,healthGeneration);
                started=true;
                synchronized(lock){
                    long handle=((Long)call(owner,handleMethod)).longValue();
                    if(handle==0)return !builtIn;
                    if(s!=null&&!ExistingApClient.current(s))return true;
                    if(!sameCycle()||attached!=b.token)return true;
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
            if(parcel!=null)parcel.recycle();
            if(started){
                if(aborted)IapNativeHealth.abandon(); else IapNativeHealth.end(health,reason,healthGeneration);
            }else if(reason!=0)IapNativeHealth.fault(health,reason,healthGeneration);
        }
        return !builtIn||invoked;
    }

    private static synchronized void changedState(PendingWake wake,int beforeState,int afterState,ApLease before,ApLease after){
        if(wake!=pendingWake||service.get()==null)return;
        if(!beginCycleLocked())return;
        boolean changed=before==null?after!=null:!before.sameTransport(after);
        int effects=WirelessPolicy.decide(33,beforeState,afterState,before!=null?1:0,changed?1:0,0L,0L);
        if(before!=null&&(effects<0||(effects&1)!=0))wake.lostTransport();
        if(effects>=0&&(effects&2)!=0)signalPending();
    }
    private static synchronized void clearExplorerDataIfExternal(Object explorer){
        if(explorer==null)return;
        try{
            Object cur=field(explorer.getClass(),"mWifiDataValue").get(explorer);
            if(cur!=null&&GpmWake.EXT_DATA_INSTANCES.containsKey(cur))set(explorer,"mWifiDataValue",null);
        }catch(Throwable ignored){ }
    }
    private static synchronized void clearObjects(){
        for(Object o:new ArrayList<Object>(GpmWake.EXPLORERS.keySet()))clearExplorerDataIfExternal(o);
        for(Object o:new ArrayList<Object>(GpmWake.CREDS.keySet())){
            try{
                Object cur=field(o.getClass(),"mWifiCreds").get(o);
                if(cur!=null&&GpmWake.EXT_CRED_INSTANCES.containsKey(cur))set(o,"mWifiCreds",null);
            }catch(Throwable ignored){ }
            try{
                Object cur=field(o.getClass(),"mWifiInfoValue").get(o);
                if(cur!=null&&GpmWake.EXT_DATA_INSTANCES.containsKey(cur))set(o,"mWifiInfoValue",null);
            }catch(Throwable ignored){ }
        }
        GpmWake.EXPLORERS.clear();GpmWake.CREDS.clear();
    }

    private static synchronized void signalReady(){
        int st=ExistingApClient.state();
        if(st==ExistingApClient.STATE_EXTERNAL_READY||st==ExistingApClient.STATE_STOCK)signalPending();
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
        static int action(Object owner,long token,WeakReference<Object> request,long requestToken,
                          boolean pending,boolean posted,long now,long deadline){
            return action(request!=null&&request.get()==owner&&requestToken==token,pending,posted,now,deadline);
        }
        void onStock(ServiceBinding binding){ }
        boolean send(ServiceBinding binding,Object owner,ApLease lease,String lockMethod,String handleMethod){
            return false;
        }
        void lostTransport(){ }
        void replaced(){ }
        void detached(){ }
        abstract void dispatch(Object owner,long token,long now);
    }

    private static synchronized void signalPending(){
        if(!sameCycle())return;
        ApLease live=ExistingApClient.current();
        if(live==null&&ExistingApClient.state()!=ExistingApClient.STATE_STOCK)return;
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
        static final WeakHashMap<Object,Boolean> ANSWERED_CONNECTIONS=new WeakHashMap<Object,Boolean>();
        static final WeakHashMap<Object,Boolean> SENT_VERSION_CONNECTIONS=new WeakHashMap<Object,Boolean>();
        static final WeakHashMap<Object,Boolean> RETRIED_CONNECTIONS=new WeakHashMap<Object,Boolean>();
        static final WeakHashMap<Object,Boolean> FINAL_FAILED_CONNECTIONS=new WeakHashMap<Object,Boolean>();
        static final ThreadLocal<ApLease> MESSAGE_LEASE=new ThreadLocal<ApLease>();
        static final ThreadLocal<Boolean> CREDENTIAL_FREE_SEND=new ThreadLocal<Boolean>();
        static final ThreadLocal<Long> REPLAY_DEADLINE=new ThreadLocal<Long>();
        static final ThreadLocal<SendFrame> SEND_STACK=new ThreadLocal<SendFrame>();
        static final ArrayList<PendingAa> AA_PENDING=new ArrayList<PendingAa>();

        GpmWake(){super(1);}
        @Override void lostTransport(){clearObjects();}
        @Override void replaced(){
            clearObjects();
            AA_PENDING.clear();
            ANSWERED_CONNECTIONS.clear();SENT_VERSION_CONNECTIONS.clear();
            RETRIED_CONNECTIONS.clear();FINAL_FAILED_CONNECTIONS.clear();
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
            ExistingApClient.post(new Runnable(){public void run(){
                for(AaWork w:waiting)try{
                    PendingAa p=w.item;
                    Object explorer=p.owner.get();
                    synchronized(DanpungExistingAp.class){
                        if(service.get()!=owner||attached!=token)return;
                        if(!AA_PENDING.contains(p)||p.dispatchSeq!=w.seq)continue;
                        long runNow=ExistingApClient.now();
                        boolean bound=explorer!=null&&p.token==attached&&p.cancelSeq==cancelSeqLocked(explorer);
                        if(action(bound,true,false,runNow,p.deadline)!=DISPATCH){
                            AA_PENDING.remove(p);
                            continue;
                        }
                        if(dispatchTransport()==ExistingApClient.STATE_UNAVAILABLE){
                            p.dispatching=false;
                            continue;
                        }
                    }
                    Object liveConn=p.kind==4
                            ?connectionForVersion(explorer,p.peer,p.initialSelected,true)
                            :connection(explorer,p.peer,p.kind);
                    if(liveConn!=p.connection){
                        synchronized(DanpungExistingAp.class){
                            if(service.get()==owner&&attached==token&&p.dispatchSeq==w.seq)AA_PENDING.remove(p);
                        }
                        continue;
                    }
                    synchronized(DanpungExistingAp.class){
                        if(service.get()!=owner||attached!=token)return;
                        if(p.dispatchSeq!=w.seq||!AA_PENDING.remove(p)||!sameCycle())continue;
                    }
                    String method=p.kind==1?"handleRequestInfo":p.kind==2?"sendStartRequestMessage":p.kind==5?"handleStartRequest":"sendVersionRequestMessage";
                    Class<?>[] sig=p.kind==4?new Class<?>[]{String.class,Boolean.TYPE}:new Class<?>[]{String.class};
                    Method m=explorer.getClass().getDeclaredMethod(method,sig);m.setAccessible(true);
                    Long prevDeadline=REPLAY_DEADLINE.get();
                    REPLAY_DEADLINE.set(Long.valueOf(p.deadline));
                    try{
                        if(p.kind==4){
                            aaverLog(5,Boolean.TRUE.equals(p.extra),3);
                            m.invoke(explorer,p.peer,p.extra);
                        }else{
                            m.invoke(explorer,p.peer);
                        }
                    }finally{
                        if(prevDeadline==null)REPLAY_DEADLINE.remove();else REPLAY_DEADLINE.set(prevDeadline);
                    }
                }catch(Throwable ignored){ }
            }});
        }
    }

    // A worker can publish between current() and state(). Only a live second
    // sample allows external dispatch. Pending/unavailable requests stay queued.
    private static int dispatchTransport(){
        if(ExistingApClient.current()!=null)return ExistingApClient.STATE_EXTERNAL_READY;
        int state=ExistingApClient.state();
        if(state==ExistingApClient.STATE_STOCK)return state;
        if(state==ExistingApClient.STATE_EXTERNAL_READY&&ExistingApClient.current()!=null)return state;
        return ExistingApClient.STATE_UNAVAILABLE;
    }

    // Keep role-specific posts in their own classes for DEX closure. Access the
    // private slots here so Java 7 needs no synthetic getter/setter per field.
    private static final class PpWake extends PendingWake {
        PpWake(){super(2);}
        @Override void dispatch(final Object owner,final long token,long now){
            if(!beginPpLocked(owner,token,now))return;
            final long reqSeq=ppRequestSeq;
            ExistingApClient.post(new Runnable(){public void run(){
                runPpWake(owner,token,reqSeq);
            }});
        }
    }

    private static boolean beginPpLocked(Object owner,long token,long now){
        int next=PendingWake.action(owner,token,pendingPpOwner,pendingPpTok,pendingPp,ppDispatching,now,ppDeadline);
        if(next==PendingWake.DROP||next<0){pendingPp=false;pendingPpOwner=null;pendingPpTok=0L;ppDispatching=false;}
        if(next!=PendingWake.DISPATCH)return false;
        ppDispatching=true;
        return true;
    }

    private static void runPpWake(Object owner,long token,long reqSeq){
        int transport;
        synchronized(DanpungExistingAp.class){
            if(role!=2||service.get()!=owner||attached!=token||ppRequestSeq!=reqSeq)return;
            ppDispatching=false;
            if(PendingWake.action(owner,token,pendingPpOwner,pendingPpTok,pendingPp,false,
                    ExistingApClient.now(),ppDeadline)!=PendingWake.DISPATCH){
                pendingPp=false;pendingPpOwner=null;pendingPpTok=0L;return;
            }
            transport=dispatchTransport();
            if(transport==ExistingApClient.STATE_UNAVAILABLE)return;
            pendingPp=false;pendingPpOwner=null;pendingPpTok=0L;
        }
        synchronized(DanpungExistingAp.class){
            if(role!=2||service.get()!=owner||attached!=token||ppRequestSeq!=reqSeq||!sameCycle())return;
        }
        try{
            if(transport==ExistingApClient.STATE_STOCK)resumePpStock(owner);
            else resumePhone(owner);
        }catch(Throwable ignored){ }
    }

    private static final class DipoWake extends PendingWake {
        DipoWake(){super(4);}
        @Override void onStock(ServiceBinding binding){builtInConnectivity(binding);}
        @Override void dispatch(final Object owner,final long token,long now){
            if(!beginDipoLocked(owner,token,now))return;
            final long reqSeq=dipoRequestSeq;
            ExistingApClient.post(new Runnable(){public void run(){
                runDipoWake(owner,token,reqSeq);
            }});
        }
    }

    private static boolean beginDipoLocked(Object owner,long token,long now){
        int next=PendingWake.action(owner,token,pendingDipoOwner,pendingDipoTok,pendingDipo,dipoDispatching,now,dipoDeadline);
        if(next==PendingWake.DROP||next<0){pendingDipo=false;pendingDipoOwner=null;pendingDipoTok=0L;dipoDispatching=false;}
        if(next!=PendingWake.DISPATCH)return false;
        dipoDispatching=true;
        return true;
    }

    private static void runDipoWake(Object owner,long token,long reqSeq){
        synchronized(DanpungExistingAp.class){
            if(role!=4||service.get()!=owner||attached!=token||dipoRequestSeq!=reqSeq)return;
            dipoDispatching=false;
            if(PendingWake.action(owner,token,pendingDipoOwner,pendingDipoTok,pendingDipo,false,
                    ExistingApClient.now(),dipoDeadline)!=PendingWake.DISPATCH){
                pendingDipo=false;pendingDipoOwner=null;pendingDipoTok=0L;return;
            }
            int transport=dispatchTransport();
            if(transport==ExistingApClient.STATE_UNAVAILABLE)return;
            pendingDipo=false;pendingDipoOwner=null;pendingDipoTok=0L;
            if(transport!=ExistingApClient.STATE_STOCK)return;
        }
        synchronized(DanpungExistingAp.class){
            if(role!=4||service.get()!=owner||attached!=token||dipoRequestSeq!=reqSeq||!sameCycle())return;
        }
        try{resumeDipoStock(owner);}catch(Throwable ignored){ }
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
        int next=PendingWake.action(owner,token,pendingIapOwner,pendingIapTok,pendingIap,iapDispatching,now,iapDeadline);
        if(next==PendingWake.DROP||next<0){pendingIap=false;pendingIapOwner=null;pendingIapTok=0L;iapDispatching=false;}
        if(next!=PendingWake.DISPATCH)return;
        WeakReference<Object> savedOwner=pendingIapOwner;
        long savedTok=pendingIapTok;
        pendingIap=false;pendingIapOwner=null;pendingIapTok=0L;
        if(!tryOfferIap12(owner)){
            pendingIap=true;pendingIapOwner=savedOwner;pendingIapTok=savedTok;
            scheduleIapRetryLocked(owner,token,++iapRequestSeq,1);
        }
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
            if(!(queue instanceof BlockingQueue))return true;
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
        iapDispatching=true;
        ExistingApClient.post(new Runnable(){public void run(){
            runIapRetry(owner,token,reqSeq,attempt);
        }});
    }

    private static synchronized void runIapRetry(Object owner,long token,long reqSeq,int attempt){
        if(role!=3||service.get()!=owner||attached!=token||iapRequestSeq!=reqSeq)return;
        if(PendingWake.action(owner,token,pendingIapOwner,pendingIapTok,pendingIap,false,
                ExistingApClient.now(),iapDeadline)==PendingWake.DISPATCH){
            if(dispatchTransport()==ExistingApClient.STATE_UNAVAILABLE){
                iapDispatching=false;
                return;
            }
            if(!tryOfferIap12(owner)&&attempt<IAP_RETRY_MAX){
                scheduleIapRetryDelayedLocked(owner,token,reqSeq,attempt+1);
                return;
            }
        }
        pendingIap=false;pendingIapOwner=null;pendingIapTok=0L;iapDispatching=false;
    }

    private static void scheduleIapRetryDelayedLocked(final Object owner,final long token,final long reqSeq,final int nextAttempt){
        try{
            scheduleRetryLocked(new Runnable(){public void run(){
                postIapRetry(owner,token,reqSeq,nextAttempt);
            }},IAP_RETRY_DELAY_MS);
        }catch(Throwable ignored){
            iapDispatching=false;
        }
    }

    private static synchronized void postIapRetry(Object owner,long token,long reqSeq,int nextAttempt){
        if(role!=3||service.get()!=owner||attached!=token||iapRequestSeq!=reqSeq||!pendingIap)return;
        scheduleIapRetryLocked(owner,token,reqSeq,nextAttempt);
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
            Method m;
            if("attachDevices".equals(name)){
                m=ppAttachDevices;
                if(m==null){
                    m=sw.getDeclaredMethod(name,Object.class);
                    m.setAccessible(true);
                    ppAttachDevices=m;
                }
            }else if("detachDevices".equals(name)){
                m=ppDetachDevices;
                if(m==null){
                    m=sw.getDeclaredMethod(name,Object.class);
                    m.setAccessible(true);
                    ppDetachDevices=m;
                }
            }else{
                m=sw.getDeclaredMethod(name,Object.class);
                m.setAccessible(true);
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
    private static void set(Object target,String name,Object value)throws Exception{field(target.getClass(),name).set(target,value);}

}
