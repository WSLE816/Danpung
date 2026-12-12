package com.tcc.iap2;

import java.util.ArrayList;
import java.util.List;

/** Iap2ServerApp 알림 메시지 대역: addObject(항목, 형식, 값)을 "항목:형식:값"으로 기록한다(합성값 전용). */
public final class Iap2NotiMsg {
    public static final List<String> ITEMS = new ArrayList<String>();
    /** 참이면 항목 그룹 조회가 실패한다(메시지 생성 실패 회귀). */
    public static boolean FAIL;

    public static final class Group {
        public void addObject(int id, int type, String[] values) {
            ITEMS.add(id + ":" + type + ":" + join(values));
        }

        public void addObject(int id, int type, int[] values) {
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < values.length; i++) {
                if (i > 0) out.append(',');
                out.append(values[i]);
            }
            ITEMS.add(id + ":" + type + ":" + out);
        }

        private static String join(String[] values) {
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < values.length; i++) {
                if (i > 0) out.append(',');
                out.append(values[i]);
            }
            return out.toString();
        }
    }

    private final Group group = new Group();

    public Object getItemGroup() {
        if (FAIL) throw new IllegalStateException("stub message failure");
        return group;
    }

    public void writeToParcel(android.os.Parcel parcel, int flags) { }
}
