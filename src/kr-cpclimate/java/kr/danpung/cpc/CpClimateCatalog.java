// SPDX-License-Identifier: GPL-3.0-or-later
// Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI).
package kr.danpung.cpc;

import java.io.File;
import java.io.FileOutputStream;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * One negotiated climate accessory selection for both VS lanes. 장비 판정과 단계 수는 DCore가 소유하며(DCL1
 * caps_mask), 이 클래스는 그 마스크를 게시하고 CarPlay 카탈로그를 거른다.
 */
final class CpClimateCatalog {
    static final int DEFAULT = (1 << 17) - 1, ALL=(1<<22)-1;
    /** The 11 trim-dependent equipment bits (0x3f9450 = 4166736); remaining 11 bits are base front HVAC. */
    static final int EQUIPMENT = (1 << 4) | (1 << 6) | (1 << 10) | (1 << 12) | (127 << 15);
    static final int BASE = ALL & ~EQUIPMENT;
    static final int STEPS_MASK = 127;
    // DCP2: keep equipment/step bits 0..28; bits 29..30 are the session's
    // temperature range. Do not persist those bits as seat capabilities.
    static final int TEMPERATURE_MASK = 3 << 29;
    static final int TEMPERATURE_GROUPS = (1 << 3) | (1 << 4);
    static int profile(int[] words) {
        int op = words[AaClimateMap.OPERABLE];
        return op < 0 ? 5 : (op >>> 20) & 7;
    }
    static int range(int profile) {
        return profile <= 2 ? profile : 3;
    }
    static int minHalf(int range) { return range == 1 ? 33 : 34; }
    static int maxHalf(int range) { return range == 1 ? 55 : range == 2 ? 64 : 54; }
    static boolean temperature(long iid) {
        return iid == ClimateMap.DRIVER_TARGET || iid == ClimateMap.PASSENGER_TARGET;
    }
    static boolean inRange(int range, Object value) {
        if (range == 0) return true;
        if (!(value instanceof Double)) return false;
        double half = ((Double)value).doubleValue() * 2.0;
        return half >= minHalf(range) && half <= maxHalf(range) && half == Math.rint(half);
    }
    static final String CAPS = "danpung-cpc.caps";
    private static final int[] GROUPS = {515,516,517,518,532,563,566,523,527,529,537,540,544,548,558,
            1025,1029,570,1033,1037,1041,1045};
    private CpClimateCatalog() { }

    // Windows 호스트 시험에서 Android rename(2)의 원자적 교체 동작을 제공한다.
    interface AtomicReplace { boolean move(File from, File to) throws java.io.IOException; }
    static AtomicReplace hostReplace;

    static boolean publish(File dir, int pid, int maskWithSteps) {
        if (dir==null) return false;
        File file = new File(dir,CAPS), tmp = new File(dir,CAPS+".tmp");
        try {
            FileOutputStream out = new FileOutputStream(tmp);
            try { out.write(("1 "+pid+" "+(maskWithSteps & ALL)+" "+((maskWithSteps>>>22)&STEPS_MASK)+"\n").getBytes("US-ASCII")); }
            finally { out.close(); }
            if (hostReplace == null ? tmp.renameTo(file) : hostReplace.move(tmp, file)) return true;
        } catch (java.io.IOException unavailable) { }
        tmp.delete();
        return false;
    }

    private static boolean selected(int mask, long iid) {
        for (int i=0;i<GROUPS.length;i++) if (iid==GROUPS[i]) return (mask & (1<<i))!=0;
        return true;
    }

    private static long iid(Map<?,?> node) { return ((Number)node.get("iid")).longValue(); }

    static int levelMaximum(int steps, long iid) {
        for(int bit=15;bit<GROUPS.length;bit++) {
            if (iid==GROUPS[bit]+1) return (bit==17 ? 1 : 2)+((steps>>(bit-15))&1);
        }
        return -1;
    }

    @SuppressWarnings("unchecked")
    static byte[] filter(byte[] opack, int mask, int steps, Set<Long> hidden,
                         Map<Long,Object> values, Set<Long> writable, Set<Long> shared, Map<Long,String> names) {
        List<Object> list = (List<Object>)OpackCodec.decode(opack);
        Iterator<Object> accessories=list.iterator();
        while (accessories.hasNext()) {
            Map<?,?> accessory=(Map<?,?>)accessories.next();
            long aid=iid(accessory);
            if (aid!=512 && aid!=1024) continue;
            List<Object> services=(List<Object>)accessory.get("services");
            Iterator<Object> sit=services.iterator();
            while (sit.hasNext()) {
                Map<?,?> service=(Map<?,?>)sit.next();
                long sid=iid(service);
                List<Object> chars=(List<Object>)service.get("characteristics");
                Iterator<Object> cit=chars.iterator();
                while (cit.hasNext()) {
                    Map<Object,Object> ch=(Map<Object,Object>)cit.next();
                    long cid=iid(ch);
                    if (!selected(mask,sid) || (sid==513 && !selected(mask,cid))) {
                        hidden.add(cid);
                        cit.remove();
                    } else {
                        int max=levelMaximum(steps,cid);
                        if(max>=0) ch.put("maximumValue",Long.valueOf(max));
                        int tempRange = (steps >>> 7) & 3;
                        if (tempRange != 0 && temperature(cid)) {
                            ch.put("minimumValue", Double.valueOf(minHalf(tempRange) / 2.0));
                            ch.put("maximumValue", Double.valueOf(maxHalf(tempRange) / 2.0));
                        }
                        if (sid==570 || sid>=1033) {
                            values.put(cid,ch.get("initialValue"));
                            names.put(cid,"climate "+cid);
                            if(Boolean.TRUE.equals(ch.get("writable"))) {
                                writable.add(cid);
                                shared.add(cid);
                            }
                        }
                    }
                }
                if (chars.isEmpty()) sit.remove();
            }
            if (services.isEmpty()) accessories.remove();
        }
        return OpackCodec.encode(list);
    }
}
