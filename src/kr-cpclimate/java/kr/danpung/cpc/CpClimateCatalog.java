// SPDX-License-Identifier: GPL-3.0-or-later
// Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI).
package kr.danpung.cpc;

import java.io.File;
import static kr.danpung.dnative.DCarPlayBridge.vehicle;
import kr.danpung.dnative.NativeFiles;
import java.util.Arrays;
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

    static byte[] record(int pid, int mask) {
        return kr.danpung.usbexisting.WirelessPolicy.packet(733, mask == -1 ? 1 : 0, pid,
                mask == -1 ? 0 : mask, new byte[0]);
    }

    static boolean matches(File dir, String name, byte[] expected) {
        if (expected == null) return false;
        File f = new File(dir, name);
        try {
            return f.isFile() && java.util.Arrays.equals(expected, NativeFiles.recordBytes(f, expected.length));
        } catch (Exception unavailable) { return false; }
    }

    static boolean publish(File dir, String name, byte[] bytes) {
        try {
            File folder = dir.isAbsolute() ? dir : dir.getCanonicalFile();
            return bytes != null && NativeFiles.Store.publish(folder, name, name + ".tmp", null,
                    bytes, bytes.length, false);
        } catch (Exception unavailable) { return false; }
    }

    static int levelMaximum(int steps, long iid) {
        return iid == (int)iid ? kr.danpung.dnative.DCarPlayBridge.vehicle(9, steps, (int)iid, 0, null, 0, 0) : -1;
    }

    // The phone receives only the first region. Keep the local value and
    // permission tables attached to this Java session, never to the socket.
    @SuppressWarnings("unchecked")
    static byte[] filter(int plan, String model, int mask, int steps, Set<Long> hidden,
            Map<Long,Object> values, Set<Long> writable, Set<Long> shared, Map<Long,String> names) {
        byte[] text=model==null ? new byte[0] : model.getBytes(java.nio.charset.Charset.forName("UTF-8"));
        if (text.length>1024) throw new IllegalArgumentException("vehicle model");
        byte[] data=Arrays.copyOf(text, (plan>=4 ? 1024 : plan==3 ? 36864 : 27648) + 6*text.length);
        int[] index=new int[80];
        index[0]=mask; index[1]=steps; index[2]=plan;
        int size=kr.danpung.dnative.DCarPlayBridge.vehicleFrame(12,data,0,data.length,index,text.length);
        if (size<=0 || index[0]<=0 || index[0]>data.length-size || index[1]<2 || index[1]>index.length)
            throw new IllegalStateException("vehicle catalogue");
        values.putAll((Map<Long,Object>)OpackCodec.decode(Arrays.copyOfRange(data,size,size+index[0])));
        for(int i=2;i<index[1];i++) {
            int item=index[i];
            if (item<0) hidden.add(-(long)item);
            else {
                long id=item&65535;
                names.put(id,"climate "+id);
                if ((item&65536)!=0) { writable.add(id); shared.add(id); }
            }
        }
        return Arrays.copyOf(data,size);
    }
}
