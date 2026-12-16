// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.usbexisting;

import android.os.SystemProperties;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** A slow Android property service must not replay superseded phone choices. */
public final class SwitchPublication {
    private static final String NONE = "v2;0;0;0;0;0";
    private static final List<String> failures = new ArrayList<String>();

    private static void check(boolean ok, String label) {
        if (!ok) failures.add(label);
    }

    private static boolean await(String value) throws InterruptedException {
        long start = System.nanoTime();
        while (!value.equals(SystemProperties.stored) && System.nanoTime()-start < 1000000000L)
            Thread.sleep(2L);
        return value.equals(SystemProperties.stored);
    }

    private static int sequence;
    private static Method note;

    private static void select(int kind) throws Exception {
        note.invoke(null, (long)++sequence, false, kind);
    }

    private static String expected(int activity, int selection, int kind) {
        return "v2;"+activity+";"+activity+";"+selection+";"+selection+";"+kind;
    }

    public static void main(String[] args) throws Exception {
        Class<?> pp = DanpungPendingSwitch.class;
        note = pp.getDeclaredMethod("noteSwitchActivity", Long.TYPE, Boolean.TYPE, Integer.TYPE);
        note.setAccessible(true);
        Field writer = pp.getDeclaredField("switchPropThread");
        writer.setAccessible(true);

        // Hold the very first I/O, including the time taken to generate the entire burst.
        SystemProperties.block();
        try {
            select(1);
            check(SystemProperties.entered.await(2,TimeUnit.SECONDS),"initial writer never ran");
            for (int i=0; i<255; i++) select(1+i%2);
            select(2);
            select(0);
        } finally { SystemProperties.release.countDown(); }
        check(await(expected(258,257,2)),"lost originating choice during teardown");
        int writes=SystemProperties.writes;
        System.out.println("burst=258 writes="+writes);
        check(writes==2,"stale queued writes "+writes);

        // Test an exception and a service which returns before its write is visible.
        SystemProperties.errors=1;
        select(1);
        check(await(expected(259,259,1)),"lost latest selection after transient error");
        SystemProperties.errors=0;
        SystemProperties.drops=1;
        select(2);
        check(await(expected(260,260,2)),"lost latest selection after dropped write");
        SystemProperties.drops=0;

        // OFF clears the old directed choice, including a writer already in flight.
        SystemProperties.block();
        Thread worker=(Thread)writer.get(null);
        try {
            select(2);
            check(SystemProperties.entered.await(2,TimeUnit.SECONDS),"second writer never ran");
            select(1);
            DanpungPendingSwitch.powerBoundary(1);
            DanpungPendingSwitch.noteSwitchActivity(99999L,false);
        } finally { SystemProperties.release.countDown(); }
        check(await(NONE),"selection survived confirmed power off");
        worker.join(500L);
        check(!worker.isAlive(),"property worker still live during OFF");
        int parked=SystemProperties.writes;
        for (int i=0;i<1000;i++) DanpungPendingSwitch.noteSwitchActivity(99999L,false);
        DanpungPendingSwitch.powerBoundary(1);
        Thread.sleep(60L);
        check(SystemProperties.writes==parked,"writes while parked");

        DanpungPendingSwitch.powerBoundary(0);
        select(0);
        check(await(expected(263,0,0)),"teardown inherited the last parked choice");
        select(1);
        check(await(expected(264,264,1)),"fresh selection was not published");
        SystemProperties.errors=100;
        int before=SystemProperties.writes;
        select(2);
        Thread.sleep(420L);
        int tries=SystemProperties.writes-before;
        check(tries==3,"unbounded or missing retry "+tries);
        SystemProperties.errors=0;
        select(1);
        check(await(expected(266,266,1)),"new activity did not supersede a failed write");
        // Resume before the previous write finishes. The new choice must
        // replace both the queued OFF snapshot and the failed writer's retry.
        before=SystemProperties.writes;
        SystemProperties.block();
        SystemProperties.errors=1;
        try {
            select(1);
            check(SystemProperties.entered.await(2,TimeUnit.SECONDS),"slow retry never started");
            DanpungPendingSwitch.powerBoundary(1);
            DanpungPendingSwitch.powerBoundary(0);
            select(2);
        } finally { SystemProperties.release.countDown(); }
        check(await(expected(268,268,2)),"fresh choice lost on quick resume");
        Thread.sleep(160L);
        check(SystemProperties.writes==before+2 && expected(268,268,2).equals(SystemProperties.stored),
                "stale retry after resume");
        check(SystemProperties.unexpected==0,"unexpected property");
        if(!failures.isEmpty())throw new AssertionError(failures);
        System.out.println("switch publication, retirement, bounded recovery OK");
    }
}
