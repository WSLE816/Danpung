package kr.danpung.usbexisting;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;

/** In-memory root-provider lease. Never stringify, log, serialize to disk, or export it. */
public final class ApLease {
    public static final String SOCKET = "kr.danpung.grt.usbwifi.v1";
    public static final String PROPERTY = "sys.danpung.grt.ap";
    public static final int MAGIC = 0x4c475731, VERSION = 1;
    public static final long MAX_LEASE_MS = 3000L;

    public final long epoch, generation, issued, expires;
    public final String iface, ssid, psk, bssid, ipv4;
    public final int prefix, frequency, channel, security;

    ApLease(long epoch, long generation, long issued, long expires, String iface,
            String ssid, String psk, String bssid, String ipv4,
            int prefix, int frequency, int channel, int security) {
        this.epoch=epoch; this.generation=generation; this.issued=issued; this.expires=expires;
        this.iface=iface; this.ssid=ssid; this.psk=psk; this.bssid=bssid; this.ipv4=ipv4;
        this.prefix=prefix; this.frequency=frequency; this.channel=channel; this.security=security;
    }

    /** Read the Android discovery string once. Keep only numeric fields:
     * epoch, generation, valid READY expiry (0 pending, -1 no offer), provider status.
     * A status may be observable even when it cannot authorize credential IPC. */
    static long[] discovery(String text, long now) {
        if (text == null || text.length() > 91 || !text.startsWith("1;")) return null;
        int codeEnd = text.indexOf(';', 2);
        if (codeEnd < 3 || codeEnd > 4) return null;
        int epochEnd = text.indexOf(';', codeEnd+1);
        if (epochEnd < 0) return null;
        int genEnd = text.indexOf(';', epochEnd+1);
        if (genEnd < 0 || text.indexOf(';', genEnd+1) >= 0) return null;
        long code = decimal(text, 2, codeEnd);
        long epoch = decimal(text, codeEnd+1, epochEnd);
        long generation = decimal(text, epochEnd+1, genEnd);
        if (code < 0 || code > 10 || epoch <= 0 || generation < 0) return null;
        long until = -1;
        // Generation 0 is possible before the provider's first transition.
        // Only canonical status words can announce a READY or pending lease.
        if (codeEnd == 3 && generation > 0) {
            if (code == 0 && now >= 0) {
                long end = decimal(text, genEnd+1, text.length());
                if (end > now && end-now <= MAX_LEASE_MS) until = end;
            } else if ((code == 6 || code == 8) && genEnd+2 == text.length() && text.charAt(genEnd+1) == '0') {
                until = 0;
            }
        }
        return new long[]{epoch, generation, until, code};
    }

    private static long decimal(String s, int start, int end) {
        if (end <= start || end-start > 19) return -1;
        long value = 0;
        for (int i=start; i<end; i++) {
            int digit = s.charAt(i)-'0';
            if (digit < 0 || digit > 9 || value > Long.MAX_VALUE/10
                    || (value == Long.MAX_VALUE/10 && digit > 7)) return -1;
            value = value*10 + digit;
        }
        return value;
    }

    public static long[] gate(String text, long now) {
        long[] g = discovery(text, now);
        return g != null && g[2] > 0 ? new long[]{g[0], g[1], g[2]} : null;
    }

    public static boolean pending(String text) {
        long[] g = discovery(text, -1L);
        return g != null && g[2] == 0;
    }

    public boolean current(String text, long now) {
        return matches(discovery(text, now), now);
    }

    boolean matches(long[] g, long now) {
        return g != null && g[2] > 0 && g[0] == epoch && g[1] == generation && now >= issued && now < expires;
    }

    /** True when another lease shares the exact provider generation and wireless transport parameters. */
    boolean sameTransport(ApLease other) {
        return other!=null && epoch==other.epoch && generation==other.generation
                && iface.equals(other.iface) && ssid.equals(other.ssid) && psk.equals(other.psk)
                && bssid.equalsIgnoreCase(other.bssid) && ipv4.equals(other.ipv4)
                && prefix==other.prefix && frequency==other.frequency
                && channel==other.channel && security==other.security;
    }

    /** Parse exactly the bounded v1 response after checking the kernel server UID. */
    public static ApLease read(InputStream stream, int serverUid, long now) throws IOException {
        ApLease s=parse(stream,serverUid);
        if(s!=null&&!s.fresh(now))throw new IOException("provider lease rejected");
        return s;
    }

    static ApLease parse(InputStream stream, int serverUid) throws IOException {
        if(serverUid!=0)throw new IOException("provider identity rejected");
        DataInputStream in=new DataInputStream(stream);
        if(in.readInt()!=MAGIC || in.readInt()!=VERSION)throw new IOException("provider protocol rejected");
        int status=in.readInt();
        long epoch=in.readLong(), gen=in.readLong(), issued=in.readLong(), expires=in.readLong();
        if(status<0 || status>10)throw new IOException("provider status rejected");
        if(status!=0)return null;
        if(epoch<=0||gen<=0||issued<0||expires<=issued
                ||expires-issued>MAX_LEASE_MS)throw new IOException("provider lease rejected");
        // One bounded modified-UTF decoder per response. Never share its buffer across leases.
        byte[] wire=new byte[2+96];
        DataInputStream decoder=new DataInputStream(new ByteArrayInputStream(wire));
        ApLease s=new ApLease(epoch,gen,issued,expires,
                utf(in,45,wire,decoder),utf(in,96,wire,decoder),utf(in,64,wire,decoder),
                utf(in,17,wire,decoder),utf(in,15,wire,decoder),
                in.readInt(),in.readInt(),in.readInt(),in.readInt());
        if(!s.valid())throw new IOException("provider data rejected");
        return s;
    }

    boolean fresh(long now) { return now>=issued&&now<expires; }

    /** Always consume a full field before decoding. readUTF uses exactly the new length. */
    private static String utf(DataInputStream in,int maximum,byte[] wire,DataInputStream decoder)throws IOException {
        int n=in.readUnsignedShort();if(n>maximum)throw new IOException("provider field rejected");
        wire[1]=(byte)n;
        in.readFully(wire,2,n);
        decoder.reset();
        return decoder.readUTF();
    }

    private boolean valid() {
        try {
            if(iface==null)return false;
            int base=iface.startsWith("ap")||iface.startsWith("ra")?2:
                    iface.startsWith("uap")||iface.startsWith("ath")?3:
                    iface.startsWith("wlan")?4:
                    iface.equals("dl3ap0")?5:
                    iface.startsWith("rtwlan")||iface.startsWith("softap")?6:0;
            if(base==0||iface.length()>base+3||decimal(iface,base,iface.length())<0)return false;
            if(ssid==null||ssid.length()==0||ssid.getBytes("UTF-8").length>32||control(ssid))return false;
            if(psk==null||psk.length()<8||psk.length()>63)return false;
            for(int i=0;i<psk.length();i++)if(psk.charAt(i)<32||psk.charAt(i)>126)return false;
            // The second hex digit must be even for a unicast BSSID (also excludes broadcast).
            if(bssid==null||bssid.length()!=17||"00:00:00:00:00:00".equals(bssid)
                    ||"02468aAcCeE".indexOf(bssid.charAt(1))<0)return false;
            for(int i=0;i<17;i++){
                char c=bssid.charAt(i);
                if(i%3==2?c!=':':"0123456789abcdefABCDEF".indexOf(c)<0)return false;
            }
            if(!hostIpv4(ipv4,prefix)||security!=2)return false;
            int expected=channel>=1&&channel<=13?2407+5*channel:
                    channel==14?2484:
                    channel>=36&&channel<=177?5000+5*channel:-1;
            return expected>0&&frequency>0&&expected==frequency;
        } catch(Throwable ignored) { return false; }
    }

    private static boolean control(String s) {
        for(int i=0;i<s.length();i++){char c=s.charAt(i);if(c<32||c==127)return true;}
        return false;
    }

    private static boolean hostIpv4(String s,int prefix) {
        if(s==null||prefix<1||prefix>30)return false;
        int start=0, address=0;
        for(int i=0;i<4;i++){
            int end=i<3?s.indexOf('.',start):s.length();
            if(end<=start||end-start>3)return false;
            int octet=(int)decimal(s,start,end);
            if(octet<0||octet>255)return false;
            address=(address<<8)|octet;
            start=end+1;
        }
        int first=address>>>24;
        if(first==0||first>=224||first==127||(address>>>16)==0xa9fe)return false;
        int mask=-1>>>prefix, host=address&mask;
        return host!=0&&host!=mask;
    }
}
