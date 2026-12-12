package kr.danpung;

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
        Object previous=pressedBy;
        pressedBy=null;
        if(!idle||listener==null||flags!=0)return false;
        if(action==0) {
            pressedBy=listener;
            pressedAt=now;
            return false;
        }
        long elapsed=now-pressedAt;
        return action==1&&previous==listener&&elapsed>=0L&&elapsed<500000000L;
    }
}
