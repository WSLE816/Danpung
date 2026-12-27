// SPDX-License-Identifier: GPL-3.0-or-later
// Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI).
package kr.danpung.cpc;

import java.io.File;
import static kr.danpung.dnative.DCarPlayBridge.vehicle;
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
    static int minHalf(int range) { return vehicle(46, range, 0, 0, null, 0, 0) & 255; }
    static int maxHalf(int range) { return vehicle(46, range, 0, 0, null, 0, 0) >> 8; }
    static boolean inRange(int range, Object value) {
        return DCoreCpMap.inRange(range, value);
    }
    static final String CAPS = "danpung-cpc.caps";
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

    private static long iid(Map<?,?> node) { return ((Number)node.get("iid")).longValue(); }

    static int levelMaximum(int steps, long iid) {
        return iid == (int)iid ? kr.danpung.dnative.DCarPlayBridge.vehicle(9, steps, (int)iid, 0, null, 0, 0) : -1;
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
                    if (sid != (int)sid || cid != (int)cid) throw new IllegalArgumentException("invalid IID");
                    int rule = vehicle(45, mask, (int)sid, (int)cid, null, 0, 0);
                    if (rule < 0) throw new IllegalStateException("climate catalogue");
                    if ((rule & 1) == 0) {
                        hidden.add(cid);
                        cit.remove();
                    } else {
                        int max=levelMaximum(steps,cid);
                        if(max>=0) ch.put("maximumValue",Long.valueOf(max));
                        int tempRange = (steps >>> 7) & 3;
                        if (tempRange != 0 && (rule & 4) != 0) {
                            ch.put("minimumValue", Double.valueOf(minHalf(tempRange) / 2.0));
                            ch.put("maximumValue", Double.valueOf(maxHalf(tempRange) / 2.0));
                        }
                        if ((rule & 2) != 0) {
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
