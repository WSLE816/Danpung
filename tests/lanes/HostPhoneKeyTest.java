package kr.danpung;

/** GPM receives independent wheel callbacks. Exercise the actual press state with a controlled monotonic clock. */
public final class HostPhoneKeyTest {
    static final class Explorer { Object gy=new Object(); }
    static final class Service { Explorer mBluetoothExplorer=new Explorer(); }
    static final Object listener=new Object();
    static final Object replacement=new Object();

    private static void expect(boolean condition,String name) {
        if(!condition)throw new AssertionError(name);
    }
    private static boolean event(Object source,int action,int flags,boolean idle,long ms) {
        return DanpungPhoneKey.transition(source,action,flags,idle,ms*1000000L);
    }
    public static void main(String[] args) {
        Service service=new Service();
        expect(DanpungPhoneKey.hasCallMonitor(service),"bound HFP proxy");
        service.mBluetoothExplorer.gy=null;
        expect(!DanpungPhoneKey.hasCallMonitor(service),"missing proxy");
        service.mBluetoothExplorer=null;
        expect(!DanpungPhoneKey.hasCallMonitor(service),"unavailable call state");
        expect(!DanpungPhoneKey.hasCallMonitor(new Object()),"unknown service");
        expect(!event(listener,1,0,true,1),"orphan up");
        expect(!event(listener,0,0,true,1000)&&event(listener,1,0,true,1150),"one tap");
        expect(!event(listener,1,0,true,1200),"duplicate up");
        event(listener,0,0,true,2000);
        expect(!event(listener,1,0,false,2070),"call arrived during press");
        event(listener,0,0,false,3000);
        expect(!event(listener,1,0,true,3100),"call ended during press");
        event(listener,0,0,true,4000);event(listener,0,128,true,4060);
        expect(!event(listener,1,0,true,4100),"long flag clears press");
        event(listener,0,0,true,5000);
        expect(!event(listener,1,32,true,5100)&&!event(listener,1,0,true,5110),"cancelled");
        event(listener,0,0,true,6000);
        expect(!event(listener,1,0,true,6500),"long release without repeat");
        event(listener,0,0,true,7000);
        expect(!event(replacement,1,0,true,7100),"replaced listener");
        event(listener,0,0,true,8000);DanpungPhoneKey.clear();
        expect(!event(listener,1,0,true,8100),"session ends during press");
        System.out.println("HostPhoneKeyTest 14/14");
    }
}
