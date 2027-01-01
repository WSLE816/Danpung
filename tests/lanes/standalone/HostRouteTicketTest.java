package kr.danpung;

import com.ev6.cpwl.DanpungProjectionOwner;
import java.lang.reflect.Method;

/** A change between the two preview checks must leave the OEM glyph untouched. */
public final class HostRouteTicketTest {
    private static int preview(boolean revoke) {
        final HostCpStandardTest.Fixture fixture = new HostCpStandardTest.Fixture(29, 0, 1);
        fixture.angle(120);
        DanpungProjectionOwner.token = new Object();
        DanpungCpStandard.recordManeuverStamp(fixture.maneuver, DanpungProjectionOwner.token);
        DanpungProjectionOwner.calls = 0;
        DanpungProjectionOwner.onValid = revoke ? new Runnable() {
            public void run() { DanpungCpStandard.clearAllProgress(); }
        } : null;
        return DanpungCpTurn.aheadIcon(fixture.owner, fixture.maneuver, 64);
    }

    public static void main(String[] args) throws Exception {
        int present = preview(false), revoked = preview(true);
        DanpungProjectionOwner.failed = true;
        Method check = DanpungCpTurn.class.getDeclaredMethod("isManeuverApproved", Object.class, Object.class);
        check.setAccessible(true);
        boolean approved = (Boolean) check.invoke(null, new Object(), new Object());
        boolean rejected = DanpungCpTurn.isRejectedRouteDispatch(new Object(), new Object());
        System.out.println("preview live=" + present + " revoked=" + revoked
                + " owner-error approved=" + approved + " rejected=" + rejected);
        if (present != 100 || revoked != 64 || approved || !rejected) throw new AssertionError("expired route proof");
    }
}
