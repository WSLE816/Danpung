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
        if (text == null || text.length() > 91) return null;
        int[] fields = new int[7 + text.length()];
        copy(fields, 7, text);
        if (WirelessPolicy.evaluate(30, 0, 0, 0, fields, now, 0) != 1) return null;
        return new long[]{pair(fields, 0), pair(fields, 2), pair(fields, 4), fields[6]};
    }

    private static long pair(int[] src, int at) {
        return ((long) src[at] << 32) | (src[at + 1] & 0xffffffffL);
    }

    private static int copy(int[] dest, int at, String text) {
        for (int i = 0; i < text.length(); i++) dest[at++] = text.charAt(i);
        return at;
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
        if(epoch<=0||gen<=0||WirelessPolicy.evaluate(32,0,0,0,null,issued,expires)!=1)
            throw new IOException("provider lease rejected");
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
            // Do not copy Wi-Fi credentials into the native policy record.
            if(ssid==null||ssid.length()==0||ssid.getBytes("UTF-8").length>32||control(ssid))return false;
            if(psk==null||psk.length()<8||psk.length()>63)return false;
            for(int i=0;i<psk.length();i++)if(psk.charAt(i)<32||psk.charAt(i)>126)return false;
            if(iface==null||bssid==null||ipv4==null||security!=2)return false;
            int[] data=new int[iface.length()+bssid.length()+ipv4.length()];
            int offset=copy(data,0,iface);
            copy(data,copy(data,offset,bssid),ipv4);
            return WirelessPolicy.evaluate(31,iface.length(),bssid.length(),prefix,data,frequency,channel)==1;
        } catch(Throwable ignored) { return false; }
    }

    private static boolean control(String s) {
        for(int i=0;i<s.length();i++){char c=s.charAt(i);if(c<32||c==127)return true;}
        return false;
    }

}
