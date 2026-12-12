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

    /** Discovery contains no SSID, password, BSSID, device identity, or address. */
    public static long[] gate(String text, long now) {
        try {
            if(text==null || text.length()>91) return null;
            String[] f=text.split(";",-1);
            if(f.length!=5 || !"1".equals(f[0]) || !"0".equals(f[1])) return null;
            long epoch=positive(f[2]), gen=positive(f[3]), end=positive(f[4]);
            if(now<0 || end<=now || end-now>MAX_LEASE_MS) return null;
            return new long[]{epoch,gen,end};
        } catch(Throwable ignored) { return null; }
    }

    /** Nonready external AP states allow a bounded retry, never credential IPC. */
    public static boolean pending(String text) {
        try {
            if(text==null||text.length()>91)return false;
            String[] f=text.split(";",-1);
            if(f.length!=5||!"1".equals(f[0])||!("6".equals(f[1])||"8".equals(f[1]))||!"0".equals(f[4]))return false;
            positive(f[2]);positive(f[3]);return true;
        }catch(Throwable ignored){return false;}
    }

    static long positive(String s) {
        if(s.length()==0 || s.length()>19) throw new IllegalArgumentException();
        for(int i=0;i<s.length();i++) if(s.charAt(i)<'0'||s.charAt(i)>'9') throw new IllegalArgumentException();
        long n=Long.parseLong(s);if(n<=0)throw new IllegalArgumentException();return n;
    }

    public boolean current(String discovery, long now) {
        long[] g=gate(discovery,now);
        return g!=null && g[0]==epoch && g[1]==generation && now>=issued && now<expires;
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
        ApLease s=new ApLease(epoch,gen,issued,expires,utf(in,45),utf(in,96),utf(in,64),utf(in,17),utf(in,15),
                in.readInt(),in.readInt(),in.readInt(),in.readInt());
        if(!s.valid())throw new IOException("provider data rejected");
        return s;
    }

    boolean fresh(long now) { return now>=issued&&now<expires; }

    /** DataOutputStream.writeUTF wire format, with a bound before allocation. */
    private static String utf(DataInputStream in,int maximum)throws IOException {
        int n=in.readUnsignedShort();if(n>maximum)throw new IOException("provider field rejected");
        byte[] wire=new byte[n+2];wire[0]=(byte)(n>>>8);wire[1]=(byte)n;in.readFully(wire,2,n);
        return new DataInputStream(new ByteArrayInputStream(wire)).readUTF();
    }

    private boolean valid() {
        try {
            if(iface==null || iface.length()<2 || iface.length()>15
                    || !iface.matches("(?:rtwlan|wlan|ap|uap|softap|ra|ath)[0-9]{1,3}"))return false;
            if(ssid==null||ssid.getBytes("UTF-8").length<1||ssid.getBytes("UTF-8").length>32||control(ssid))return false;
            if(psk==null||psk.length()<8||psk.length()>63)return false;
            for(int i=0;i<psk.length();i++)if(psk.charAt(i)<32||psk.charAt(i)>126)return false;
            if(bssid==null||!bssid.matches("(?i)[0-9a-f]{2}(:[0-9a-f]{2}){5}"))return false;
            if("00:00:00:00:00:00".equals(bssid)||"ff:ff:ff:ff:ff:ff".equalsIgnoreCase(bssid)
                    ||(Integer.parseInt(bssid.substring(0,2),16)&1)!=0)return false;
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
        try {
            if(prefix<1||prefix>30)return false;
            String[] a=s.split("\\.",-1);if(a.length!=4)return false;int[] x=new int[4];
            for(int i=0;i<4;i++){
                if(a[i].length()==0||a[i].length()>3||!a[i].matches("[0-9]+"))return false;
                x[i]=Integer.parseInt(a[i]);if(x[i]>255)return false;
            }
            if(x[0]<=0||x[0]>=224||x[0]==127||x[0]==169&&x[1]==254)return false;
            long address=0;for(int n:x)address=(address<<8)|n;
            long mask=(1L<<(32-prefix))-1,host=address&mask;
            return host!=0&&host!=mask;
        }catch(Throwable ignored){return false;}
    }
}
