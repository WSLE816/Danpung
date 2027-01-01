// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import kr.danpung.dnative.DLanesBridge;

/** Copy only immutable record references on the callback thread. The worker
 * assembles and publishes them outside all display and media monitors. */
final class DanpungSnapshot implements Runnable {
    interface Sink {
        void persist(String root, int tag, String payload);
    }

    private static final class Job {
        final String root;
        final String[] records;
        final int first, tag;
        Job(String path, int epoch, String[] source, int head) {
            root = path;
            tag = epoch;
            records = source.clone();
            first = head;
        }
        void write(Sink sink) {
            try {
                StringBuilder text = new StringBuilder();
                for (int i=0; i<records.length; i++) {
                    String line=records[(first+i)%records.length];
                    if (line!=null) text.append(line).append('\n');
                }
                if (text.length()!=0) sink.persist(root,tag,text.toString());
            } catch (Throwable ignored) { }
        }
    }

    private final Sink left, right;
    private final Object io;
    private final String name;
    private Job a, b;
    private Thread worker;

    DanpungSnapshot(String name, Object io, Sink first, Sink second) {
        this.io=io;
        this.name=name;
        left=first;
        right=second;
    }

    synchronized void submit(Sink caller,String path,int tag,String[] source,int head) {
        try {
            int[] state = {left==right ? 0 : 1,caller==left ? 1 : 0,caller==right ? 1 : 0,
                    b==null ? 0 : 1,b!=null && b.root.equals(path) ? 1 : 0};
            int plan = DLanesBridge.guidance(205,state,b==null ? 0 : b.tag,tag);
            if (plan<=0) return;
            Job job=new Job(path,tag,source,head);
            if (plan==3) a=b;
            if (plan==1) a=job;
            else b=job;
            if (worker==null) {
                Thread t=new Thread(this,name);
                t.setDaemon(true);
                t.start();
                worker=t;
            }
            notifyAll();
        } catch (Throwable unavailable) { }
    }

    public void run() {
        for (;;) try {
            synchronized (this) { while (a==null && b==null) wait(); }
            drain();
        } catch (Throwable ignored) { }
    }

    void drain() {
        synchronized (io) {
            Job x,y;
            synchronized (this) { x=a; y=b; a=b=null; }
            if (x!=null) x.write(left);
            if (y!=null) y.write(right);
        }
    }
}
