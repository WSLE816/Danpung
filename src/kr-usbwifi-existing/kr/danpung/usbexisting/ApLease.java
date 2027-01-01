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
    private final Object grant;

    ApLease(long epoch, long generation, long issued, long expires, String iface,
            String ssid, String psk, String bssid, String ipv4,
            int prefix, int frequency, int channel, int security) {
        this(epoch,generation,issued,expires,iface,ssid,psk,bssid,ipv4,prefix,frequency,channel,security,null);
    }

    private ApLease(long epoch,long generation,long issued,long expires,String iface,String ssid,
            String psk,String bssid,String ipv4,int prefix,int frequency,int channel,int security,Object grant) {
        this.grant=grant;
        this.epoch=epoch; this.generation=generation; this.issued=issued; this.expires=expires;
        this.iface=iface; this.ssid=ssid; this.psk=psk; this.bssid=bssid; this.ipv4=ipv4;
        this.prefix=prefix; this.frequency=frequency; this.channel=channel; this.security=security;
    }

    // One observation owns its stamp comparison and the nonsecret property.
    // Do not keep it across a provider call or share scratch space with callbacks.
    static final int ANNOUNCED=1, FETCHABLE=2, CURRENT=4, REUSABLE=8;
    static int[] observe(String text, long now, ApLease value) {
        if (text == null || text.length() > 91) return null;
        int[] fields = new int[4 + text.length()];
        long issued = 0, end = 0;
        if (value != null) {
            fields[0] = (int)(value.epoch >>> 32);
            fields[1] = (int)value.epoch;
            fields[2] = (int)(value.generation >>> 32);
            fields[3] = (int)value.generation;
            issued = value.issued;
            end = value.expires;
        }
        copy(fields, 4, text);
        return WirelessPolicy.evaluate(928, (int)issued, (int)(issued >>> 32), 0, fields, now, end) == 1
                ? fields : null;
    }

    static long pair(int[] src, int at) {
        return ((long) src[at] << 32) | (src[at + 1] & 0xffffffffL);
    }

    static boolean has(int[] observation, int flag) {
        return observation != null && (observation[0] & flag) != 0;
    }

    private static int copy(int[] dest, int at, String text) {
        for (int i = 0; i < text.length(); i++) dest[at++] = text.charAt(i);
        return at;
    }

    public static long[] gate(String text, long now) {
        int[] g = observe(text, now, null);
        return has(g, FETCHABLE) ? new long[]{pair(g,1),pair(g,3),pair(g,5)} : null;
    }

    public static boolean pending(String text) {
        int[] g = observe(text, -1L, null);
        return g != null && g[0] == ANNOUNCED;
    }

    public boolean current(String text, long now) {
        return has(observe(text,now,this), CURRENT);
    }

    // An identical endpoint can reappear after ACC off, withdrawal or a gap.
    // Only an uninterrupted renewal inherits the existing object identity.
    ApLease publish(ApLease previous) {
        return new ApLease(epoch,generation,issued,expires,iface,ssid,psk,bssid,ipv4,prefix,frequency,channel,
                security,previous==null?new Object():previous.grant);
    }

    boolean sameGrant(ApLease other) {return grant!=null&&other!=null&&grant==other.grant;}

    boolean sameTransport(ApLease other) {
        return other != null && WirelessPolicy.decide(556, WirelessPolicy.bits(
                epoch==other.epoch, generation==other.generation, iface.equals(other.iface),
                ssid.equals(other.ssid), psk.equals(other.psk), bssid.equalsIgnoreCase(other.bssid),
                ipv4.equals(other.ipv4), prefix==other.prefix, frequency==other.frequency,
                channel==other.channel, security==other.security)) == 1;
    }

    public static ApLease read(InputStream stream, int serverUid, long now) throws IOException {
        ApLease s=parse(stream,serverUid);
        if(s!=null&&!s.fresh(now))throw new IOException("provider lease rejected");
        return s;
    }

    static ApLease parse(InputStream stream, int serverUid) throws IOException {
        if(serverUid!=0)throw new IOException("provider identity rejected");
        DataInputStream in=new DataInputStream(stream);
        if(WirelessPolicy.decide(552,serverUid,in.readInt(),in.readInt())!=1)throw new IOException("provider protocol rejected");
        int status=in.readInt();
        long epoch=in.readLong(), gen=in.readLong(), issued=in.readLong(), expires=in.readLong();
        int[] size = {(int)(issued >>> 32),(int)issued,(int)(expires >>> 32),(int)expires,0};
        long plan = WirelessPolicy.evaluate(907,status,0,0,size,epoch,gen);
        if (plan == 0) return null;
        if (plan != 1) throw new IOException("provider lease rejected");
        byte[] wire = new byte[98];
        try {
            DataInputStream decoder = new DataInputStream(new ByteArrayInputStream(wire));
            String[] fields = new String[size.length];
            for (int i=0; i<size.length; i++) fields[i] = utf(in,size[i],wire,decoder);
            ApLease s = new ApLease(epoch,gen,issued,expires, fields[0],fields[1],fields[2],fields[3],fields[4],
                    in.readInt(),in.readInt(),in.readInt(),in.readInt());
            if (!s.valid()) throw new IOException("provider data rejected");
            return s;
        } finally { java.util.Arrays.fill(wire,(byte)0); }
    }

    boolean fresh(long now) {
        return WirelessPolicy.decide(554,(int)now,(int)(now>>>32),0,0,issued,expires)==1;
    }

    /** Always consume a full field before decoding. readUTF uses exactly the new length. */
    private static String utf(DataInputStream in,int maximum,byte[] wire,DataInputStream decoder)throws IOException {
        int n=in.readUnsignedShort();if(n>maximum || n>wire.length-2)throw new IOException("provider field rejected");
        wire[1]=(byte)n;
        in.readFully(wire,2,n);
        decoder.reset();
        return decoder.readUTF();
    }

    private boolean valid() {
        try {
            // Do not copy Wi-Fi credentials into the native policy record.
            if(!WirelessPolicy.networkName(ssid,security)||!WirelessPolicy.passphrase(psk))return false;
            if(iface==null||bssid==null||ipv4==null)return false;
            int[] data=new int[iface.length()+bssid.length()+ipv4.length()];
            int offset=copy(data,0,iface);
            copy(data,copy(data,offset,bssid),ipv4);
            return WirelessPolicy.evaluate(31,iface.length(),bssid.length(),prefix,data,frequency,channel)==1;
        } catch(Throwable ignored) { return false; }
    }
}
