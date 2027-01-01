package kr.danpung;

import kr.danpung.dnative.DAaBridge;

/** AA's wheel CALL listener delivers separate actions. Send one phone shortcut only for a matched idle tap. */
public final class DanpungPhoneKey {
    private static Object pressedBy;
    private static long pressedAt;

    private DanpungPhoneKey() {}

    public static synchronized void clear() { pressedBy=null; }

    /** Same-process GPM aj() returns idle when its HFP proxy is absent. Require a real call-state source. */
    public static boolean hasCallMonitor(Object service) {
        try {
            java.lang.reflect.Field field=service.getClass().getDeclaredField("mBluetoothExplorer");
            field.setAccessible(true);
            Object explorer=field.get(service);
            if(explorer==null)return false;
            field=explorer.getClass().getDeclaredField("gy");
            field.setAccessible(true);
            return field.get(explorer)!=null;
        } catch(Exception unavailable) { return false; }
    }

    public static synchronized boolean release(Object listener,int action,int flags,boolean idle) {
        return transition(listener,action,flags,idle,System.nanoTime());
    }

    static boolean transition(Object listener,int action,int flags,boolean idle,long now) {
        int[] event={action,flags,idle?1:0,listener==null?0:pressedBy==listener?3:1};
        int result=DAaBridge.projection(160,event,null,now,pressedAt);
        pressedBy=result==1?listener:null;
        pressedAt=result==1?now:0;
        return result==2;
    }
}
