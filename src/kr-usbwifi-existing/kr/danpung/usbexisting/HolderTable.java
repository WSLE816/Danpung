package kr.danpung.usbexisting;

final class HolderTable {
    static final class Entry {
        final SwitchCore.Peer peer;
        final int status, epoch;
        final long since, seen;
        Entry(SwitchCore.Peer peer, int status, int epoch, long since, long seen) {
            this.peer = peer; this.status = status; this.epoch = epoch; this.since = since; this.seen = seen;
        }
    }
    /** Change kinds for the conntable line: 0 none, 1 set or refreshed epoch, 2 cleared by its END, 3 END of another phone. */
    static final int NONE = 0, SET = 1, CLEARED = 2, MISMATCH = 3;

    private Entry cp, aa;
    // Shared epoch, then two (asked time, epoch) records and rollback input.
    private final int[] table = {0,-1,-1,0,-1,-1,0,0};

    Entry get(int type) { return type == 1 ? cp : type == 2 ? aa : null; }
    private void put(int type, Entry value) { if (type == 1) cp = value; else if (type == 2) aa = value; }
    private int event(int event, int type, int arg, long x, long y) {
        return (int) WirelessPolicy.evaluate(53,event,type,arg,table,x,y);
    }

    int report(SwitchCore.Peer peer, int status, long now) {
        if (peer == null || !peer.wirelessPhone()) return NONE;
        Entry old = get(peer.type);
        int action = event(1,peer.type,status,old == null ? -1 : old.status,old != null && old.peer.same(peer) ? 1 : 0);
        if (action < 0) { clear(); return NONE; }
        if ((action & 4) != 0) {
            boolean keep = (action & 8) != 0;
            put(peer.type, new Entry((action & 16) == 0 ? peer : old.peer, status,
                    keep ? old.epoch : table[0], keep ? old.since : now, now));
        } else if (action == CLEARED) put(peer.type,null);
        return action & 3;
    }
    /** A PP database removal of that phone; true when an entry was dropped. */
    boolean removed(String address, String serial) {
        boolean any = false;
        if (cp != null && cp.peer.identity(address, serial)) { cp = null; any = true; }
        if (aa != null && aa.peer.identity(address, serial)) { aa = null; any = true; }
        return any;
    }
    /** The OEM mask says this protocol holds nothing any more: drop the entry, but only the one that was checked. */
    boolean stale(int type, Entry checked) {
        if (event(7,type,0,checked == null ? 0 : 1,get(type) == checked ? 1 : 0) != 1) return false;
        put(type, null); return true;
    }
    void clear() {
        cp = aa = null;
        event(0,0,0,0,0);
    }
    boolean mayAsk(int type, long now) {
        Entry cur = get(type);
        return mayAsk(type, cur == null ? 0 : cur.epoch, now);
    }
    boolean mayAsk(int type, int epoch, long now) { return event(2,type,epoch,now,0) == 1; }
    void asked(int type, long now) {
        Entry cur = get(type);
        asked(type, cur == null ? 0 : cur.epoch, now);
    }
    void asked(int type, int epoch, long now) { event(3,type,epoch,now,0); }
    int askedEpoch(int type) { return event(5,type,0,0,0); }
    void rollbackAsked(int type, long expectedAt, int expectedEpoch, long prevAt, int prevEpoch) {
        table[7] = prevEpoch;
        event(4,type,expectedEpoch,expectedAt,prevAt);
    }
    long askedAt(int type) {
        return WirelessPolicy.evaluate(53,6,type,0,table,0,0);
    }
}
