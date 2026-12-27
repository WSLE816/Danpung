package kr.danpung;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.FileTime;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** Raw CP semantics/presence and shared main formatting; no OEM/vehicle execution. */
public final class HostCpStandardTest {
    // Independent expected OEM picture IDs for the DiPO maneuver tests.
    private static final int[] RIGHT_ONE = {10193, 10194}, RIGHT_ONE_NEXT = {10168, 10170};
    private static final int[] LEFT_ONE = {10016, 10018}, PAST_RIGHT_ONE = {10193, 10195};
    static int passed, failed;

    static final class Owner {
        private final LinkedHashMap<Integer, LinkedHashMap<Integer, Maneuver>> Am =
                new LinkedHashMap<Integer, LinkedHashMap<Integer, Maneuver>>();
    }
    static final class Route {
        private int aR = 1;
        private int[] bd = {7};
        private int ba, aX;
        // Rounded display data are deliberately separate and never a threshold authority.
        private String bb = "0.5";
        private int bc;
    }
    static final class Maneuver {
        private int DM, DR, DS, DU, DK, DO, DQ;
        private String DP = "";
    }
    static final class Fixture {
        final Owner owner = new Owner();
        final Route route = new Route();
        final Maneuver maneuver = new Maneuver();
        Fixture(int type, int driving, int junction) {
            DanpungCpStandard.resetForTest();
            maneuver.DM = type; maneuver.DR = driving; maneuver.DS = junction;
            LinkedHashMap<Integer, Maneuver> one = new LinkedHashMap<Integer, Maneuver>();
            one.put(Integer.valueOf(7), maneuver); owner.Am.put(Integer.valueOf(1), one);
            DanpungCpStandard.routeBegin(route);
        }
        void distance(int meters) {
            route.ba = meters; DanpungCpStandard.rawDistance(route, meters);
        }
        void angle(int degrees) {
            maneuver.DU = degrees; DanpungCpStandard.rawAngle(maneuver, degrees);
        }
        int[] format(int icon) { return DanpungCpStandard.format(owner, Integer.valueOf(1), route, icon); }
        int projection(int icon) { return DanpungCpStandard.projection(owner, Integer.valueOf(1), route, icon); }
    }

    static void check(String id, boolean ok) {
        if (ok) passed++; else failed++;
        System.out.println((ok ? "PASS " : "FAIL ") + id);
    }
    static void expect(String id, int[] got, int... expected) {
        boolean ok = Arrays.equals(got, expected);
        check(id, ok);
        if (!ok) System.out.println(" expected=" + Arrays.toString(expected) + " actual=" + Arrays.toString(got));
    }
    static void unknown(String id, int[] got) { check(id, got == null); }

    static void zeroIconIntegration() {
        int[][] rows={{1,-30,70,13,330},{2,30,67,13,30},{20,-90,70,13,270},{21,90,67,13,90},
            {49,-30,71,13,330},{50,30,66,13,30},{47,-120,69,13,240},{48,120,68,13,120},
            {22,-90,82,18,270},{23,90,81,17,90},{8,-90,82,18,270},{8,90,81,17,90}};
        for (int[] row:rows) {
            Fixture f=new Fixture(row[0],0,0);f.distance(54);f.angle(row[1]);
            int icon=f.projection(0);
            check("zero-icon-known-kind-opens-"+row[0]+"-"+row[1],icon==row[2]);
            expect("zero-icon-known-kind-main-"+row[0]+"-"+row[1],f.format(icon),row[3],row[4],10,0);
            check("existing-icon-is-never-replaced-"+row[0]+"-"+row[1],f.projection(144)==144);
        }
        for(int type:new int[]{4,18,26})for(int driving:new int[]{0,1}) {
            Fixture f=new Fixture(type,driving,0);f.distance(54);f.angle(driving==0?-180:180);
            check("zero-icon-uturn-"+type+"-"+driving,f.projection(0)==(driving==0?72:73));
        }
        int[][] round={{0,96},{22,96},{23,97},{30,97},{45,97},{60,97},{67,97},{68,99},
            {90,99},{120,100},{135,100},{180,102},{225,104},{-90,105},{-45,107},{-22,96}};
        for(int driving:new int[]{0,1})for(int[] row:round) {
            Fixture f=new Fixture(31,driving,1);f.distance(54);f.angle(row[0]);
            int icon=f.projection(0);
            check("zero-icon-round-symbol-"+driving+"-"+row[0],icon==row[1]);
            expect("zero-icon-round-main-keeps-raw-"+driving+"-"+row[0],f.format(icon),driving==0?32:33,
                    ((row[0]%360)+360)%360,10,0);
        }
    }

    static void namedSemantics() {
        int[][] cases = {
            {1,13,270}, {2,13,90}, {3,13,0}, {5,13,0},
            {13,13,315}, {14,13,45}, {20,13,270}, {21,13,90},
            {22,18,270}, {23,17,90}, {47,13,225}, {48,13,135},
            {49,13,315}, {50,13,45}
        };
        for (int[] row : cases) {
            Fixture f = new Fixture(row[0],0,0); f.distance(228);
            expect("named-" + row[0] + "-missing-angle", f.format(67), row[1],row[2],40,0);
            f.angle(0);
            expect("named-" + row[0] + "-explicit-zero", f.format(67), row[1],row[2],40,0);
        }
        for (int type : new int[] {4,18,26}) for (int drive : new int[] {0,1}) {
            Fixture f = new Fixture(type,drive,0); f.distance(54);
            expect("uturn-" + type + "-drive-" + drive, f.format(72),31,drive==0?270:90,10,0);
            for (int angle : new int[]{-180,-170,-158,158,170,180}) {
                f.angle(angle);
                expect("uturn-native-side-contract-" + type + "-drive-" + drive + "-raw-" + angle,
                        f.format(72),31,drive==0?270:90,10,0);
            }
        }
        for (int type : new int[] {0,9,10,11,15,16,17,27,51,99}) {
            Fixture f = new Fixture(type,0,0); f.distance(54); f.angle(45);
            unknown("unproven-kind-" + type + "-keeps-OEM",f.format(173));
        }
        
        for (int[] row : new int[][]{{52,174,270},{53,173,90}}) {
            Fixture f = new Fixture(row[0],0,0); f.distance(54);
            check("change-highway-"+row[0]+"-no-angle-icon", f.projection(0) == row[1]);
            expect("change-highway-"+row[0]+"-no-angle-main", f.format(row[1]), 25, row[2], 10, 0);
            f.angle(45);
            expect("change-highway-"+row[0]+"-any-angle-main", f.format(row[1]), 25, row[2], 10, 0);
        }
        
        Fixture offR = new Fixture(8,0,0); offR.distance(54);
        check("offramp-no-angle-rht-icon", offR.projection(0) == 81);
        expect("offramp-no-angle-rht-main", offR.format(81), 17, 90, 10, 0);
        Fixture offL = new Fixture(8,1,0); offL.distance(54);
        check("offramp-no-angle-lht-icon", offL.projection(0) == 82);
        expect("offramp-no-angle-lht-main", offL.format(82), 18, 270, 10, 0);
        Fixture offU = new Fixture(8,2,0); offU.distance(54);
        unknown("offramp-no-angle-unknown-side-keeps-OEM", offU.format(81));
    }

    static void missingCpRouteDistance() {
        Fixture f = new Fixture(2, 0, 0);
        f.route.bb = "";
        f.route.bd = new int[]{0, 1};
        f.owner.Am.get(1).clear();
        f.maneuver.DK = 0; f.maneuver.DO = 55; f.maneuver.DP = "55"; f.maneuver.DQ = 2;
        f.owner.Am.get(1).put(0, f.maneuver);
        Maneuver later = new Maneuver();
        later.DK = 1; later.DM = 1; later.DO = 21; later.DP = "21"; later.DQ = 2;
        f.owner.Am.get(1).put(1, later);
        DanpungCpStandard.rawLeg(later, 21);
        DanpungCpStandard.rawTrip(f.route, f.route.aX = 3200);
        check("ignore-future-21-and-unobserved-55", DanpungCpStandard.prepareDistance(f.owner, 1, f.route) == -1);
        DanpungCpStandard.rawLeg(f.maneuver, 55);
        check("absent-route-item10-use-selected-55-m", DanpungCpStandard.prepareDistance(f.owner, 1, f.route) == 55);
        expect("carplay-near-right-from-current-leg",f.format(67),13,90,10,0);
        check("estimate-is-not-exact-or-trip", DanpungCpStandard.exactMeters(f.route) == -1);
        DanpungCpStandard.routeBegin(f.route);
        check("no-new-trip-sample-withdraws-estimate", DanpungCpStandard.prepareDistance(f.owner,1,f.route) == -1);
        DanpungCpStandard.rawTrip(f.route, f.route.aX = 3185);
        check("trip-decreases-15-current-distance-40",DanpungCpStandard.prepareDistance(f.owner,1,f.route) == 40);
        DanpungCpStandard.rawTrip(f.route, f.route.aX = 3190);
        check("trip-growth-invalidates-anchor",DanpungCpStandard.prepareDistance(f.owner,1,f.route) == -1);
        DanpungCpStandard.rawTrip(f.route, f.route.aX = 3180);
        check("old-anchor-not-revived",DanpungCpStandard.prepareDistance(f.owner,1,f.route) == -1);
        f.distance(12);
        check("raw-12-takes-precedence",DanpungCpStandard.prepareDistance(f.owner,1,f.route) == 12);
        f.distance(0);
        check("explicit-zero-wins",DanpungCpStandard.prepareDistance(f.owner,1,f.route) == 0);
        f.route.bb = "0";
        check("keep-phone-explicit-zero-display",DanpungCpStandard.prepareDistance(f.owner,1,f.route) == -1);
        f.route.bb = "";
        DanpungCpStandard.routeBegin(f.route);
        DanpungCpStandard.rawTrip(f.route, f.route.aX);
        check("no-revival-after-explicit-zero",DanpungCpStandard.prepareDistance(f.owner,1,f.route) == -1);
        f.route.bd = new int[]{1};
        android.os.SystemClock.T += 6000;
        check("old-prefetched-segment-does-not-seed",DanpungCpStandard.prepareDistance(f.owner,1,f.route) == -1);
        DanpungCpStandard.routeReset(f.route);
        DanpungCpStandard.rawTrip(f.route, f.route.aX);
        DanpungCpStandard.rawLeg(later,21);
        check("late-join-at-noninitial-leg-unknown",DanpungCpStandard.prepareDistance(f.owner,1,f.route) == -1);
        f.route.bd = new int[]{0}; DanpungCpStandard.rawLeg(f.maneuver,55);
        check("fresh-route-start-reanchors",DanpungCpStandard.prepareDistance(f.owner,1,f.route) == 55);
        f.route.bd = new int[]{1};
        check("new-current-index-uses-21",DanpungCpStandard.prepareDistance(f.owner,1,f.route) == 21);
        DanpungCpStandard.rawTrip(f.route, f.route.aX -= 22);
        check("crossing-step-never-fakes-arrival",DanpungCpStandard.prepareDistance(f.owner,1,f.route) == -1);
        f.distance(80); f.route.bb="0.1";
        check("preserve-existing-phone-display",DanpungCpStandard.prepareDistance(f.owner,1,f.route) == -1);
    }

    static void cpTripRebound() {
        Fixture f = new Fixture(1, 0, 0);
        f.route.bb = "";
        f.route.bd = new int[]{0};
        f.owner.Am.get(1).clear();
        f.owner.Am.get(1).put(0, f.maneuver);
        f.maneuver.DK = 0; f.maneuver.DO = 39; f.maneuver.DP = "39"; f.maneuver.DQ = 2;
        DanpungCpStandard.rawLeg(f.maneuver, 39);
        DanpungCpStandard.rawTrip(f.route, f.route.aX = 3198);
        check("original leg starts at 39", DanpungCpStandard.prepareDistance(f.owner, 1, f.route) == 39);
        Maneuver replacement = new Maneuver();
        replacement.DK = 3; replacement.DM = 1; replacement.DO = 39; replacement.DP = "39"; replacement.DQ = 2;
        f.owner.Am.get(1).put(3, replacement);
        f.route.bd[0] = 3;
        DanpungCpStandard.routeBegin(f.route);
        DanpungCpStandard.rawLeg(replacement, 39);
        DanpungCpStandard.rawTrip(f.route, f.route.aX = 3198);
        check("new index uses its own fresh leg", DanpungCpStandard.prepareDistance(f.owner, 1, f.route) == 39);
        DanpungCpStandard.routeBegin(f.route);
        DanpungCpStandard.rawTrip(f.route, f.route.aX = 3200);
        check("same leg two meter rebound keeps 39", DanpungCpStandard.prepareDistance(f.owner, 1, f.route) == 39);
        expect("same leg keeps native left and bar", f.format(70), 13, 270, 10, 0);
        DanpungCpStandard.routeBegin(f.route);
        DanpungCpStandard.rawTrip(f.route, f.route.aX = 3200);
        f.distance(35);
        f.route.bb = "35"; f.route.bc = 2;
        check("explicit 35 display retained after rebound", DanpungCpStandard.prepareDistance(f.owner, 1, f.route) == -1
                && DanpungCpStandard.guidanceMeters(f.route) == 35);
        DanpungCpStandard.routeBegin(f.route);
        f.route.bb = "";
        DanpungCpStandard.rawTrip(f.route, f.route.aX = 3202);
        check("two meters above new raw anchor", DanpungCpStandard.prepareDistance(f.owner, 1, f.route) == 35);
        DanpungCpStandard.rawTrip(f.route, f.route.aX = 3203);
        check("small consecutive rises cannot move the floor", DanpungCpStandard.prepareDistance(f.owner, 1, f.route) == -1);
        f.route.aR = 2;
        f.distance(0);
        check("explicit CP arrival zero", DanpungCpStandard.prepareDistance(f.owner, 1, f.route) == 0);
        DanpungCpStandard.routeReset(f.route);
        check("ended route cannot retain distance", DanpungCpStandard.guidanceMeters(f.route) == -1);
    }

    static void exactAngles() {
        int[][] cases = {{1,-30,330},{1,-60,300},{1,-120,240},{2,30,30},{2,60,60},{2,120,120},
                {47,-150,210},{48,150,150},{49,-60,300},{50,60,60},{13,-30,330},{14,30,30},
                {22,-60,300},{23,120,120},
                
                {47,-90,270},{47,-105,255},{48,90,90},{48,105,105},
                {49,-75,285},{49,-90,270},{50,75,75},{50,90,90}};
        for (int[] row : cases) {
            Fixture f = new Fixture(row[0],0,0); f.distance(54); f.angle(row[1]);
            expect("raw-angle-"+row[0]+"-"+row[1],f.format(67),row[0]==22?18:row[0]==23?17:13,row[2],10,0);
        }
        int[][] conflicts={{1,90},{2,-90},{47,-30},{48,30},{49,-120},{50,120},{3,90},{4,90},{1,-180},{14,-30}};
        for(int[] row:conflicts){
            Fixture f=new Fixture(row[0],0,0);f.distance(54);f.angle(row[1]);
            unknown("conflicting-kind-angle-"+row[0]+"-"+row[1],f.format(67));
        }
        Fixture f=new Fixture(1,0,0);f.distance(54);f.angle(-60);
        f.maneuver.DU=-90;
        unknown("unobserved-angle-field-mutation-keeps-OEM",f.format(70));
        f=new Fixture(1,0,0);f.distance(54);f.angle(-999);
        unknown("invalid-captured-angle-keeps-OEM",f.format(70));
        f=new Fixture(1,0,0);f.distance(54);f.angle(-60);
        DanpungCpStandard.angleReset(f.maneuver);f.maneuver.DU=0;
        expect("maneuver-update-resets-angle-presence",f.format(70),13,270,10,0);
    }

    /** One shownDistance/shownUnit pair as the hooks call it: {value, unit}. */
    private static float[] mainShown(float distance, int unit) {
        float value = DanpungStandard.shownDistance(distance, unit);
        return new float[] {value, DanpungStandard.shownUnit(value, unit)};
    }

    private static void mainKm(String id, float distance, int unit, float value, int shownUnit) {
        float[] got = mainShown(distance, unit);
        check(id + " main=(" + got[0] + "," + (int) got[1] + ")", got[0] == value && (int) got[1] == shownUnit
                && DanpungStandard.rawDistance() == distance && DanpungStandard.rawUnit() == unit);
    }

    /**
     * From 1,000 m on the main TBT always shows the nearest 0.1 km (unit km) whatever dist_round says, and the
     * HUD SubInfo2C gets the same tenth as {unit 1, decimal, whole} before the OEM's 4,095 clamp (field drive log:
     * 4,900 m and 5,900 m reached the HUD as 4,095 m).
     */
    static void longDistanceKm() {
        long savedT = android.os.SystemClock.T;
        Integer savedRound = android.os.SystemProperties.P.get(DanpungStandard.ROUND_KEY);
        try {
            for (int round = 0; round <= 1; round++) {
                android.os.SystemProperties.P.put(DanpungStandard.ROUND_KEY, round);
                DanpungStandard.resetWindow();
                String r = "km-round" + round + "-";
                mainKm(r + "1000m", 1000f, 0, 1.0f, 1);
                mainKm(r + "1.0km", 1.0f, 1, 1.0f, 1);
                mainKm(r + "1049m", 1049f, 0, 1.0f, 1);
                mainKm(r + "1050m", 1050f, 0, 1.1f, 1);
                mainKm(r + "1400m", 1400f, 0, 1.4f, 1);
                mainKm(r + "1.4km", 1.4f, 1, 1.4f, 1);
                mainKm(r + "1950m", 1950f, 0, 2.0f, 1);
                mainKm(r + "4900m", 4900f, 0, 4.9f, 1);
                mainKm(r + "5900m", 5900f, 0, 5.9f, 1);
                mainKm(r + "17000m", 17000f, 0, 17.0f, 1);
                mainKm(r + "100001m-normalised", 100001f, 0, 100.0f, 1);
                mainKm(r + "32767.9km-top", 32767.9f, 1, 32767.9f, 1);
                mainKm(r + "beyond-int16-keeps", 40000f, 1, 40000f, 1);
                mainKm(r + "imperial-keeps", 1500f, 2, 1500f, 2);
                mainKm(r + "unknown-unit-keeps", 1500f, 5, 1500f, 5);
                mainKm(r + "zero-keeps", 0f, 0, 0f, 0);
                mainKm(r + "negative-keeps", -1500f, 0, -1500f, 0);
                float[] nan = mainShown(Float.NaN, 0);
                check(r + "nan-keeps", Float.isNaN(nan[0]) && (int) nan[1] == 0);
            }
            android.os.SystemProperties.P.put(DanpungStandard.ROUND_KEY, 0);
            DanpungStandard.resetWindow();
            mainKm("km-off-999m-raw", 999f, 0, 999f, 0);
            mainKm("km-off-999.9m-capped", 999.9f, 0, 999f, 0);
            mainKm("km-off-960m-raw", 960f, 0, 960f, 0);
            mainKm("km-off-264.5m-raw", 264.5f, 0, 264.5f, 0);
            mainKm("km-off-0.8km-raw", 0.8f, 1, 0.8f, 1);
            android.os.SystemProperties.P.put(DanpungStandard.ROUND_KEY, 1);
            DanpungStandard.resetWindow();
            mainKm("km-on-264m-10m-step", 264f, 0, 260f, 0);
            mainKm("km-on-550m-100m-step", 550f, 0, 600f, 0);
            mainKm("km-on-960m-stock-1.0km", 960f, 0, 1.0f, 1);
            mainKm("km-on-0.8km-to-800m", 0.8f, 1, 800f, 0);

            float[][] hud = {
                    {999f, 0}, {1000f, 0, 1, 0, 1}, {1.0f, 1, 1, 0, 1}, {1049f, 0, 1, 0, 1}, {1050f, 0, 1, 1, 1},
                    {1400f, 0, 1, 4, 1}, {1.4f, 1, 1, 4, 1}, {1950f, 0, 1, 0, 2}, {4900f, 0, 1, 9, 4},
                    {5900f, 0, 1, 9, 5}, {4095.9f, 1, 1, 9, 4095}, {5000f, 1, 1, 9, 4095}, {960f, 0}, {1500f, 2},
                    {0f, 0}, {-1500f, 0}};
            for (float[] row : hud) {
                int[] got = DanpungStandard.hud(row[0], (int) row[1]);
                int[] want = row.length == 2 ? null : new int[] {(int) row[2], (int) row[3], (int) row[4]};
                check("hud-km-" + row[0] + "-" + (int) row[1] + " " + Arrays.toString(got), Arrays.equals(got, want));
            }
            check("hud-km-nan-keeps", DanpungStandard.hud(Float.NaN, 0) == null);
        } finally {
            if (savedRound == null) android.os.SystemProperties.P.remove(DanpungStandard.ROUND_KEY);
            else android.os.SystemProperties.P.put(DanpungStandard.ROUND_KEY, savedRound);
            DanpungStandard.resetWindow();
            android.os.SystemClock.T = savedT;
        }
    }

    static void rawDistanceBoundaries() {
        
        int[][] cases={{0,10},{19,10},{20,10},{45,10},{49,10},{50,10},{99,10},{100,20},{228,40},{449,80},{450,90},{456,90},{457,90}};
        for(int[] row:cases){
            Fixture f=new Fixture(2,0,0);f.distance(row[0]);
            f.route.bb="999.9";f.route.bc=1;
            expect("raw-boundary-"+row[0],f.format(67),13,90,row[1],0);
        }
        Fixture f=new Fixture(2,0,0);f.distance(501);f.route.bb="0";
        expect("501m-not-rounded-into-window",f.format(67),67,0,0,65535);
        f=new Fixture(2,0,0);f.distance(500);f.route.bb="0.5";f.route.bc=0;
        expect("500m-not-rounded-out-of-window",f.format(67),13,90,90,0);
        f=new Fixture(2,0,0);f.distance(458);f.route.bb="0";
        expect("458m-top-step-in-500m-window",f.format(67),13,90,90,0);
        f=new Fixture(2,0,0);f.route.ba=54;f.route.bb="54";f.route.bc=2;
        expect("default-field-and-display-are-not-presence",f.format(67),67,0,0,65535);
        f.distance(54);DanpungCpStandard.routeBegin(f.route);
        expect("partial-route-update-cannot-reuse-old-exact-distance",f.format(67),67,0,0,65535);
        f.distance(54);DanpungCpStandard.routeReset(f.route);
        expect("route-reset-clears-distance-presence",f.format(67),67,0,0,65535);
        f.distance(54);f.route.ba=55;
        expect("unobserved-distance-write-is-unknown",f.format(67),67,0,0,65535);
        f.distance(-1);
        expect("unsigned-sentinel-is-not-near-zero",f.format(67),67,0,0,65535);
        f.distance(Integer.parseInt("2147483647"));
        expect("large-distance-does-not-overflow-bar",f.format(67),67,0,0,65535);
        for(int unit=0;unit<5;unit++){
            f=new Fixture(2,0,0);f.distance(228);f.route.bb="1.0";f.route.bc=unit;
            expect("display-unit-"+unit+"-does-not-change-exact-bar",f.format(67),13,90,40,0);
        }
    }

    static void destinationAndRoundabout() {
        for(int type:new int[]{12,24,25}){
            int icon=type==24?114:type==25?113:112;
            Fixture f=new Fixture(type,0,0);f.route.bb="0";
            expect("destination-"+type+"-missing-zero-is-not-arrived",f.format(icon),icon,0,0,65535);
            f.distance(20);expect("destination-"+type+"-20m",f.format(icon),icon,0,0,65535);
            f.distance(19);expect("destination-"+type+"-19m",f.format(icon),3,0,0,0);
            f.distance(0);expect("destination-"+type+"-explicit-zero",f.format(icon),3,0,0,0);
            android.os.SystemProperties.set("persist.danpung.arrival", "1");
            f.distance(19);expect("cp-wait-for-explicit-arrival-"+type,f.format(icon),icon,0,0,65535);
            f.distance(0);expect("cp-zero-is-not-explicit-arrival-"+type,f.format(icon),icon,0,0,65535);
            DanpungCpStandard.routeBegin(f.route);f.route.aR=2;
            expect("destination-"+type+"-explicit-arrived-state",f.format(icon),3,0,0,0);
            android.os.SystemProperties.set("persist.danpung.arrival", "0");
        }
        for(int drive:new int[]{0,1})for(int angle:new int[]{0,30,60,90,135,180,-90,-120,-180}){
            Fixture f=new Fixture(31,drive,1);f.distance(54);f.angle(angle);
            expect("roundabout-"+drive+"-"+angle,f.format(97),drive==0?32:33,((angle%360)+360)%360,10,0);
        }
        Fixture f=new Fixture(31,0,1);f.distance(54);
        unknown("roundabout-ordinal-without-angle-does-not-invent-geometry",f.format(97));
        f=new Fixture(19,0,1);f.distance(54);
        expect("named-roundabout-uturn-has-semantic-angle",f.format(102),32,180,10,0);
        f=new Fixture(31,2,1);f.distance(54);f.angle(90);
        unknown("unknown-driving-side-keeps-roundabout-OEM",f.format(99));
        f=new Fixture(2,0,2);f.distance(54);f.angle(90);
        unknown("unknown-junction-keeps-OEM",f.format(67));
    }

    static void zeroIconAndFailures() {
        for(int type:new int[]{13,14}){
            Fixture f=new Fixture(type,0,0);f.distance(54);
            int icon=type==13?174:173;
            check("keep-"+type+"-supplies-safe-projection",f.projection(0)==icon);
            expect("keep-"+type+"-is-native-turn-not-fork",f.format(icon),13,type==13?315:45,10,0);
            check("keep-"+type+"-preserves-existing-icon",f.projection(67)==67);
            f.route.aR=2;
            check("arrived-keep-"+type+"-does-not-create-HUD-arrow",f.projection(0)==3);
            f.route.aR=1;
            f.angle(type==13?30:-30);
            check("keep-"+type+"-conflict-does-not-open-zero-guard",f.projection(0)==0);
        }
        for(int[] row:new int[][]{{90,99},{135,100},{180,102},{-90,105}}){
            Fixture f=new Fixture(7,0,1);f.distance(54);f.angle(row[0]);
            check("exit-roundabout-proven-projection-"+row[0],f.projection(0)==row[1]);
            expect("exit-roundabout-main-"+row[0],f.format(row[1]),32,((row[0]%360)+360)%360,10,0);
        }
        Fixture f=new Fixture(7,0,1);f.distance(54);f.angle(0);
        check("explicit-roundabout-zero-angle-has-supported-symbol",f.projection(0)==96);
        
        for (int type : new int[]{6,7}) for (int junc : new int[]{0,1}) {
            f=new Fixture(type,0,junc);f.distance(54);
            check("kakao-roundabout-no-angle-neutral-65-"+type+"-"+junc,f.projection(0)==65&&f.format(65)==null);
            f.angle(-45);
            check("kakao-roundabout-with-angle-icon-"+type+"-"+junc,f.projection(0)==107);
            expect("kakao-roundabout-with-angle-main-"+type+"-"+junc,f.format(107),32,315,10,0);
        }
        f=new Fixture(52,0,0);f.distance(54);f.angle(-90);
        check("change-highway-52-supplies-174-preserves-existing",f.projection(0)==174&&f.projection(67)==67);
        unknown("null-owner-fails-open",DanpungCpStandard.format(null,1,f.route,174));
        unknown("unknown-object-shape-fails-open",DanpungCpStandard.format(new Object(),1,f.route,174));
        unknown("missing-component-fails-open",DanpungCpStandard.format(f.owner,2,f.route,174));
        f.route.bd=new int[0];unknown("empty-current-list-fails-open",f.format(174));
        f.route.bd=null;unknown("missing-current-list-fails-open",f.format(174));
        f=new Fixture(2,0,0);f.distance(54);f.route.aR=0;
        unknown("no-route-does-not-format",f.format(67));
        check("nonzero-original-icon-needs-no-reflection",DanpungCpStandard.projection(null,null,null,67)==67);
    }

    static void window(Integer meters) {
        android.os.SystemProperties.P.remove(DanpungStandard.AR_KEY);
        if(meters!=null)android.os.SystemProperties.P.put(DanpungStandard.AR_KEY,meters);
        DanpungStandard.resetWindow();
    }

    /** The CP path reads the same window; exact raw meters decide, not the display text. */
    static void arWindow() {
        window(null);
        Fixture f=new Fixture(2,0,0);f.distance(100);f.route.bb="999.9";
        
        expect("cp-default-100-inside",f.format(67),13,90,20,0);
        f=new Fixture(2,0,0);f.distance(350);f.route.bb="0";
        expect("cp-default-350-inside",f.format(67),13,90,90,0);
        f=new Fixture(2,0,0);f.distance(351);f.route.bb="0";
        expect("cp-default-351-outside",f.format(67),67,0,0,65535);
        window(49);f=new Fixture(2,0,0);f.distance(100);
        expect("cp-49-invalid-reads-350",f.format(67),13,90,20,0);
        window(55);f=new Fixture(2,0,0);f.distance(351);
        expect("cp-55-invalid-reads-350",f.format(67),67,0,0,65535);
        window(501);f=new Fixture(2,0,0);f.distance(351);
        expect("cp-501-invalid-reads-350",f.format(67),67,0,0,65535);
        window(50);f=new Fixture(2,0,0);f.distance(50);
        expect("cp-50-inside",f.format(67),13,90,90,0);
        f=new Fixture(2,0,0);f.distance(51);
        expect("cp-50-outside",f.format(67),67,0,0,65535);
        window(300);f=new Fixture(2,0,0);f.distance(300);
        expect("cp-300-inside",f.format(67),13,90,90,0);
    }

    static final class FakeCluster {
        final java.util.ArrayList<byte[]> laneFrames = new java.util.ArrayList<byte[]>();
        final java.util.ArrayList<int[]> clu14 = new java.util.ArrayList<int[]>();
        final java.util.ArrayList<int[]> remainCalls = new java.util.ArrayList<int[]>();
        final java.util.ArrayList<int[]> hudDistances = new java.util.ArrayList<int[]>();
        public void updateTBTSubInfo2C(int a, int b, int c, int d, int e, int f, int g, int h, int i) {
            hudDistances.add(new int[]{a, b, c, d, e, f, g, h, i});
        }
        final java.util.ArrayList<byte[]> ahead = new java.util.ArrayList<byte[]>();
        public void updateTPTurnListNew(byte[] frame) { ahead.add(frame.clone()); }
        boolean failLane;
        public void updateLaneInfo(byte[] frame) {
            if (failLane) throw new RuntimeException("synthetic cluster failure");
            laneFrames.add(frame.clone());
        }
        public void updateCluDataNew_14(int a, int b, int c, int d, int e) { clu14.add(new int[]{a, b, c, d, e}); }
        public void updateRemainDis(int a, int b, int c, int d) { remainCalls.add(new int[]{a, b, c, d}); }
        final java.util.ArrayList<float[]> tbt = new java.util.ArrayList<float[]>();
        public void updateTBTInfo(int a, int b, float c, float d, int e, int f, int g, int h, int i) {
            tbt.add(new float[]{a, b, c, d, e, f, g, h, i});
        }
        public void updateTBTSubInfo(float a, int b, int c, int d, int e, int f, int g, float h, int i, int j) {}
    }
    static final class LaneOwner {
        final LinkedHashMap<Integer, JvRoute> Al = new LinkedHashMap<Integer, JvRoute>();
        Object Ak;
        final LinkedHashMap<Integer, LinkedHashMap<Integer, JvManeuver>> Am =
                new LinkedHashMap<Integer, LinkedHashMap<Integer, JvManeuver>>();
    }
    static final class JvRoute {
        int aR = 1;
        int[] bd = {0};
        int ba = 100;
    }
    static final class JvManeuver {
        int DM, DR, DS, DU, DV;
    }
    static final class FakeItem {
        final int id, type;
        final int[] ints;
        final byte[] bytes;
        FakeItem(int id, int val) { this.id = id; this.type = 2; this.ints = new int[]{val}; this.bytes = null; }
        FakeItem(int id, byte[] b) { this.id = id; this.type = 11; this.ints = null; this.bytes = b; }
        public int getItemId() { return id; }
        public int getItemParamType() { return type; }
        public int[] getItemIntArray() { return ints; }
        public byte[] getItemByteArray() { return bytes; }
    }
    static final class FakeGroup {
        final FakeItem[] items;
        FakeGroup(FakeItem... items) { this.items = items; }
        public int getItemCnt() { return items.length; }
        public Object getObjItem(int i) { return items[i]; }
    }
    static final class FakeMsg {
        final FakeGroup group;
        FakeMsg(FakeGroup g) { this.group = g; }
        public Object getItemGroup() { return group; }
    }

    private static byte[] tlv(int id, int val) {
        return new byte[]{0, 6, (byte) (id >>> 8), (byte) id, (byte) (val >>> 8), (byte) val};
    }

    private static byte[] laneBlob(int status, int angle, int highlight) {
        byte[] a = tlv(1, status);
        byte[] b = highlight != Integer.MIN_VALUE ? tlv(3, highlight) : tlv(2, angle);
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    private static FakeMsg routeMsg(int state, int cur, int total, int shown) {
        return new FakeMsg(new FakeGroup(
                new FakeItem(1, state), new FakeItem(16, cur), new FakeItem(17, total), new FakeItem(18, shown)));
    }

    static void reviewLaneAndJunctionFixes() {
        // #33 & C2-14: Shared angle sign normalization (-315 == +45 right, +315 == -45 left; absent/0 => 0; +-180/out-of-range => ANGLE_INVALID)
        check("#33/C2-14 signedAngle & angleSign wrap -315/+45 right, +315/-45 left, 0/absent=0, +-180/out-of-range=ANGLE_INVALID",
                DanpungCpStandard.angleSign(-315, true) == 1 && DanpungCpStandard.angleSign(45, true) == 1
                && DanpungCpStandard.angleSign(315, true) == -1 && DanpungCpStandard.angleSign(-45, true) == -1
                && DanpungCpStandard.angleSign(0, true) == 0 && DanpungCpStandard.angleSign(45, false) == 0
                && DanpungCpStandard.angleSign(180, true) == DanpungCpStandard.ANGLE_INVALID
                && DanpungCpStandard.angleSign(-180, true) == DanpungCpStandard.ANGLE_INVALID
                && DanpungCpStandard.angleSign(500, true) == DanpungCpStandard.ANGLE_INVALID);
        int[] r1 = DanpungLane.cpLane(new int[]{1, 0, 0, 0}, new int[]{0}, null, 1);
        int[] r2 = DanpungLane.cpLane(new int[]{1, 0, 0, 0}, new int[]{0}, null, 1);
        int[] r3 = DanpungLane.cpLane(new int[]{1, 0, 0, 0}, null, new int[]{45}, 2);
        int[] threeLaneRightExit = new int[]{3, 0,
                r1[0], r1[1], r1[2], r1[3], r2[0], r2[1], r2[2], r2[3], r3[0], r3[1], r3[2], r3[3]};
        int[] l1 = DanpungLane.cpLane(new int[]{1, 0, 0, 0}, null, new int[]{-45}, 2);
        int[] threeLaneLeftExit = new int[]{3, 0,
                l1[0], l1[1], l1[2], l1[3], r1[0], r1[1], r1[2], r1[3], r2[0], r2[1], r2[2], r2[3]};
        check("#33 generic OffRamp(8) next follows rightExit ONLY with normalized right sign (+1), never on left/absent/0/180",
                DanpungJunction.select(23, 8, 1, threeLaneRightExit)[0] == RIGHT_ONE_NEXT[0]
                && DanpungJunction.select(23, 8, -1, threeLaneRightExit)[0] == RIGHT_ONE[0]
                && DanpungJunction.select(23, 8, 0, threeLaneRightExit)[0] == RIGHT_ONE[0]
                && DanpungJunction.select(23, 23, 0, threeLaneRightExit)[0] == RIGHT_ONE_NEXT[0]);

        // #34: Distance decrease 30m -> 29m keeps latch; same (comp, index) semantic change re-evaluates immediately
        DanpungCpStandard.resetForTest();
        DanpungJunction.resetForTest();
        DanpungCpLaneSet.resetForTest();
        window(350);
        FakeCluster clu = new FakeCluster();
        LaneOwner lo = new LaneOwner();
        lo.Ak = clu;
        JvRoute jr = new JvRoute();
        JvManeuver m0 = new JvManeuver(); m0.DM = 23; m0.DR = 0; m0.DS = 0; m0.DV = 0;
        JvManeuver m1 = new JvManeuver(); m1.DM = 8; m1.DR = 0; m1.DS = 0; m1.DU = -315; m1.DV = 0;
        DanpungCpStandard.rawAngle(m1, -315);
        LinkedHashMap<Integer, JvManeuver> map = new LinkedHashMap<Integer, JvManeuver>();
        map.put(Integer.valueOf(0), m0);
        map.put(Integer.valueOf(1), m1);
        lo.Am.put(Integer.valueOf(1), map);
        DanpungJunction.useSetForTest = true;
        DanpungJunction.setForTest = threeLaneRightExit;
        DanpungJunction.context(lo, Integer.valueOf(1), jr); // session clear
        int baseCalls = clu.clu14.size();
        jr.ba = 30; DanpungCpStandard.rawDistance(jr, 30);
        DanpungJunction.route(lo);
        boolean sentRightNext = clu.clu14.size() == baseCalls + 1
                && clu.clu14.get(baseCalls)[0] == RIGHT_ONE_NEXT[0];
        // Drop to 29m with same maneuver semantics -> stays latched (0 premature clear / 0 re-post)
        jr.ba = 29; DanpungCpStandard.rawDistance(jr, 29);
        DanpungJunction.route(lo);
        boolean latchedAt29 = clu.clu14.size() == baseCalls + 1;
        // Now mutate maneuver semantics in-place on the SAME (comp=1, index=0): next angle flips to +315 (-45 left)
        jr.ba = 100; DanpungCpStandard.rawDistance(jr, 100);
        m1.DU = 315; DanpungCpStandard.rawAngle(m1, 315);
        DanpungJunction.route(lo);
        boolean updatedOnNextAngle = clu.clu14.size() == baseCalls + 3
                && clu.clu14.get(baseCalls + 1)[0] == DanpungJunction.NONE
                && clu.clu14.get(baseCalls + 2)[0] == RIGHT_ONE[0];
        // Mutate same (comp=1, index=0) from right exit (23) to left exit (22) with left-exit lanes -> replaces image
        m0.DM = 22;
        DanpungJunction.setForTest = threeLaneLeftExit;
        DanpungJunction.route(lo);
        boolean updatedOnTypeSwap = clu.clu14.size() == baseCalls + 5
                && clu.clu14.get(baseCalls + 3)[0] == DanpungJunction.NONE
                && clu.clu14.get(baseCalls + 4)[0] == LEFT_ONE[0];
        DanpungJunction.useSetForTest = false;
        check("#33/#34 junction uses normalized -315/+315 next angle, keeps 30m->29m latch, re-evaluates same-key semantic changes",
                sentRightNext && latchedAt29 && updatedOnNextAngle && updatedOnTypeSwap);

        // #8: DanpungCpLaneSet pending blank recovery on cluster==null & owner-takeover cancellation
        DanpungCpLaneSet.resetForTest();
        DanpungJunction.resetForTest();
        DanpungGuide.resetForTest();
        FakeCluster clu8 = new FakeCluster();
        LaneOwner owner1 = new LaneOwner();
        owner1.Ak = clu8;
        FakeGroup laneGrp = new FakeGroup(new FakeItem(1, new byte[]{0}),
                new FakeItem(2, laneBlob(1, 0, Integer.MIN_VALUE)),
                new FakeItem(2, laneBlob(2, 0, 45)));
        DanpungCpLaneSet.collect(laneGrp, null, null, null, null);
        DanpungCpLaneSet.route(owner1, routeMsg(1, 0, 2, 1));
        boolean sentInitial = clu8.laneFrames.size() == 1 && (clu8.laneFrames.get(0)[1] & 0xff) == 2
                && DanpungCpLaneSet.shownSet() != null;
        // Clear while cluster is null -> logical shownSet() clears immediately, physical blank waits
        owner1.Ak = null;
        DanpungCpLaneSet.route(owner1, routeMsg(1, 0, 2, 0));
        boolean logicalClearedNoSend = DanpungCpLaneSet.shownSet() == null && clu8.laneFrames.size() == 1;
        // Cluster returns on unchanged 0x5201 -> physical blank is delivered ONCE
        owner1.Ak = clu8;
        DanpungCpLaneSet.route(owner1, routeMsg(1, 0, 2, 0));
        boolean deliveredOnce = clu8.laneFrames.size() == 2 && (clu8.laneFrames.get(1)[1] & 0xff) == 0;
        // Next unchanged 0x5201 -> 0 duplicate blanks
        DanpungCpLaneSet.route(owner1, routeMsg(1, 0, 2, 0));
        boolean noDuplicate = clu8.laneFrames.size() == 2;
        // Owner takeover while blank pending -> 0 stale blanks to new owner
        DanpungCpLaneSet.collect(laneGrp, null, null, null, null);
        DanpungCpLaneSet.route(owner1, routeMsg(1, 0, 2, 1));
        int beforeTakeover = clu8.laneFrames.size();
        owner1.Ak = null;
        DanpungCpLaneSet.route(owner1, routeMsg(0, 0, 2, 0)); // ACT_END pending while cluster null
        FakeCluster cluOwner2 = new FakeCluster();
        LaneOwner owner2 = new LaneOwner();
        owner2.Ak = cluOwner2;
        DanpungCpLaneSet.route(owner2, routeMsg(0, 0, 2, 0));
        boolean noStaleBlankOnTakeover = cluOwner2.laneFrames.isEmpty() && clu8.laneFrames.size() == beforeTakeover;
        check("#8 CpLaneSet clears logical state immediately, retries blank after null cluster once, cancels on owner takeover",
                sentInitial && logicalClearedNoSend && deliveredOnce && noDuplicate && noStaleBlankOnTakeover);
        DanpungCpLaneSet.resetForTest();
        DanpungJunction.resetForTest();
        DanpungGuide.resetForTest();
    }

    static void cycle1LaneAndJunctionFixes() {
        long savedT = android.os.SystemClock.T;
        boolean savedNoHandler = DanpungGuide.noHandler;
        DanpungGuide.noHandler = true;
        try {
            FakeGroup laneGrp0 = new FakeGroup(new FakeItem(1, new byte[]{0}),
                    new FakeItem(2, laneBlob(1, 0, Integer.MIN_VALUE)),
                    new FakeItem(2, laneBlob(2, 0, 45)));
            FakeGroup laneGrp1 = new FakeGroup(new FakeItem(1, new byte[]{1}),
                    new FakeItem(2, laneBlob(1, 0, Integer.MIN_VALUE)),
                    new FakeItem(2, laneBlob(2, 0, -45)));

            // C1-22: Pending ACT_END from Route A (Ak==null) downgraded to ACT_CLEAR when Route B starts (0 -> 1)
            DanpungCpLaneSet.resetForTest();
            DanpungJunction.resetForTest();
            DanpungGuide.resetForTest();
            DanpungLane.resetNaviForTest();
            android.os.SystemProperties.S.clear();
            android.os.SystemClock.T = 10000L;
            FakeCluster clu22 = new FakeCluster();
            LaneOwner owner22 = new LaneOwner();
            owner22.Ak = clu22;
            DanpungCpLaneSet.collect(laneGrp0, null, null, null, null);
            DanpungCpLaneSet.route(owner22, routeMsg(1, 0, 2, 1));
            owner22.Ak = null;
            DanpungCpLaneSet.route(owner22, routeMsg(0, 0, 2, 0)); // Route A ended while cluster null -> ACT_END owed
            // Route B begins and cluster reconnects: CP TBT opens Route B guidance, then 0x5201 state=1 shown=0 arrives
            owner22.Ak = clu22;
            DanpungGuide.cpTbt(clu22, 0x42, 200f, 0);
            DanpungCpLaneSet.route(owner22, routeMsg(1, 0, 2, 0));
            check("C1-22 Route A pending ACT_END downgrades to ACT_CLEAR on Route B start (blank sent, CP.live intact)",
                    clu22.laneFrames.size() == 2 && (clu22.laneFrames.get(1)[1] & 0xff) == 0
                    && DanpungGuide.CP.live == 1 && !DanpungGuide.CP.ended);

            // C1-23(a): Failed ACT_SEND (null cluster) after prior displayed step still owes physical blank on shown=0
            DanpungCpLaneSet.resetForTest();
            DanpungGuide.resetForTest();
            DanpungLane.resetNaviForTest();
            FakeCluster clu23a = new FakeCluster();
            LaneOwner owner23a = new LaneOwner();
            owner23a.Ak = clu23a;
            DanpungCpLaneSet.collect(laneGrp0, null, null, null, null);
            DanpungCpLaneSet.route(owner23a, routeMsg(1, 0, 2, 1)); // Step 0 sent physically
            DanpungCpLaneSet.collect(laneGrp1, null, null, null, null);
            owner23a.Ak = null;
            DanpungCpLaneSet.route(owner23a, routeMsg(1, 1, 2, 1)); // Step 1 ACT_SEND fails -> displayed=0, dirty=true
            boolean rolledBackOnNull = DanpungCpLaneSet.shownSet() == null && clu23a.laneFrames.size() == 1;
            owner23a.Ak = clu23a;
            DanpungCpLaneSet.route(owner23a, routeMsg(1, 1, 2, 0)); // Clear must still send blank frame!
            boolean blankedAfterFailedSend = clu23a.laneFrames.size() == 2 && (clu23a.laneFrames.get(1)[1] & 0xff) == 0;
            // Also verify ACT_SEND failure from throwing cluster rolls back displayed=0/dirty=true so fresh cluster retries
            DanpungCpLaneSet.collect(laneGrp1, null, null, null, null);
            clu23a.failLane = true;
            DanpungCpLaneSet.route(owner23a, routeMsg(1, 1, 2, 1));
            boolean rolledBackOnThrow = DanpungCpLaneSet.shownSet() == null && clu23a.laneFrames.size() == 2;
            FakeCluster clu23aFresh = new FakeCluster();
            owner23a.Ak = clu23aFresh;
            DanpungCpLaneSet.route(owner23a, routeMsg(1, 1, 2, 1)); // unchanged 0x5201 retries due to dirty=true
            boolean retriedOnFresh = clu23aFresh.laneFrames.size() == 1 && (clu23aFresh.laneFrames.get(0)[1] & 0xff) == 2;
            check("C1-23a failed ACT_SEND preserves clusterHasLanes blank obligation and rolls back dirty for retry",
                    rolledBackOnNull && blankedAfterFailedSend && rolledBackOnThrow && retriedOnFresh);

            // C1-23(b): collect() skips ACT_APPLY when owner.Ak == null, returns -1, sets dirty=true, delivers on reconnect
            DanpungCpLaneSet.resetForTest();
            DanpungGuide.resetForTest();
            DanpungLane.resetNaviForTest();
            FakeCluster clu23b = new FakeCluster();
            LaneOwner owner23b = new LaneOwner();
            owner23b.Ak = clu23b;
            DanpungCpLaneSet.route(owner23b, routeMsg(1, 0, 2, 1)); // state=1 cur=0 shown=1, no set yet
            owner23b.Ak = null;
            int applyRet = DanpungCpLaneSet.collect(laneGrp0, new int[8], new int[8], new int[8], new int[8]);
            boolean skippedApply = applyRet == -1 && DanpungCpLaneSet.shownSet() == null;
            owner23b.Ak = clu23b;
            DanpungCpLaneSet.route(owner23b, routeMsg(1, 0, 2, 1)); // unchanged 0x5201 delivers held set
            boolean deliveredAfterSkip = clu23b.laneFrames.size() == 1 && (clu23b.laneFrames.get(0)[1] & 0xff) == 2;
            check("C1-23b collect() declines ACT_APPLY when owner.Ak==null and retries on cluster reconnect",
                    skippedApply && deliveredAfterSkip);

            // C1-23(c): back reroute (newCur < cur) re-arms owed blank across routeEpoch++
            DanpungCpLaneSet.resetForTest();
            DanpungGuide.resetForTest();
            DanpungLane.resetNaviForTest();
            FakeCluster clu23c = new FakeCluster();
            LaneOwner owner23c = new LaneOwner();
            owner23c.Ak = clu23c;
            DanpungCpLaneSet.collect(laneGrp1, null, null, null, null);
            DanpungCpLaneSet.route(owner23c, routeMsg(1, 1, 3, 1)); // step 1 shown
            owner23c.Ak = null;
            DanpungCpLaneSet.route(owner23c, routeMsg(1, 1, 3, 0)); // ACT_CLEAR pending while Ak==null
            owner23c.Ak = clu23c;
            DanpungCpLaneSet.route(owner23c, routeMsg(1, 0, 3, 0)); // back reroute 1 -> 0 must still blank!
            check("C1-23c back reroute (newCur < cur) preserves pending blank across routeEpoch++",
                    clu23c.laneFrames.size() == 2 && (clu23c.laneFrames.get(1)[1] & 0xff) == 0);

            // C1-24: DanpungJunction honors explicit curAngleSign on DM=8 and protects <30m latch from nextRight prefetch
            DanpungCpStandard.resetForTest();
            DanpungJunction.resetForTest();
            DanpungCpLaneSet.resetForTest();
            window(350);
            int[] r1 = DanpungLane.cpLane(new int[]{1, 0, 0, 0}, new int[]{0}, null, 1);
            int[] r2 = DanpungLane.cpLane(new int[]{1, 0, 0, 0}, new int[]{0}, null, 1);
            int[] r3 = DanpungLane.cpLane(new int[]{1, 0, 0, 0}, null, new int[]{45}, 2);
            int[] threeLaneRightExit = new int[]{3, 0,
                    r1[0], r1[1], r1[2], r1[3], r2[0], r2[1], r2[2], r2[3], r3[0], r3[1], r3[2], r3[3]};
            boolean angleRejectsOpposite = DanpungJunction.select(8, -1, -1, 0, threeLaneRightExit)[0] < 0
                    && DanpungJunction.select(8, 1, -1, 0, threeLaneRightExit)[0] == RIGHT_ONE[0];
            FakeCluster clu24 = new FakeCluster();
            LaneOwner lo24 = new LaneOwner();
            lo24.Ak = clu24;
            JvRoute jr24 = new JvRoute();
            JvManeuver m0 = new JvManeuver(); m0.DM = 8; m0.DR = 0; m0.DS = 0; m0.DU = 45; m0.DV = 0;
            DanpungCpStandard.rawAngle(m0, 45);
            JvManeuver m1 = new JvManeuver(); m1.DM = 3; m1.DR = 0; m1.DS = 0; m1.DV = 0;
            LinkedHashMap<Integer, JvManeuver> map24 = new LinkedHashMap<Integer, JvManeuver>();
            map24.put(Integer.valueOf(0), m0);
            map24.put(Integer.valueOf(1), m1);
            lo24.Am.put(Integer.valueOf(1), map24);
            DanpungJunction.useSetForTest = true;
            DanpungJunction.setForTest = threeLaneRightExit;
            DanpungJunction.context(lo24, Integer.valueOf(1), jr24);
            int base24 = clu24.clu14.size();
            jr24.ba = 100; DanpungCpStandard.rawDistance(jr24, 100);
            DanpungJunction.route(lo24);
            boolean dm8RightShown = clu24.clu14.size() == base24 + 1
                    && clu24.clu14.get(base24)[0] == RIGHT_ONE[0];
            // In-place reroute flips DU=+45 -> +315 (-45 left) on same (comp, index) -> clears RIGHT_ONE immediately
            m0.DU = 315; DanpungCpStandard.rawAngle(m0, 315);
            DanpungJunction.route(lo24);
            boolean dm8ClearedOnLeftFlip = clu24.clu14.size() == base24 + 2
                    && clu24.clu14.get(base24 + 1)[0] == DanpungJunction.NONE;
            // Now test <30m index+1 prefetch (nextRight: false -> true) on active DM=23 exit -> stays latched!
            m0.DM = 23; m0.DU = 45; DanpungCpStandard.rawAngle(m0, 45);
            jr24.ba = 35; DanpungCpStandard.rawDistance(jr24, 35);
            DanpungJunction.route(lo24);
            int after35 = clu24.clu14.size();
            boolean dm23Shown = after35 == base24 + 3
                    && clu24.clu14.get(after35 - 1)[0] == RIGHT_ONE[0];
            jr24.ba = 10; DanpungCpStandard.rawDistance(jr24, 10);
            m1.DM = 23; // iOS prefetches next right exit while current exit is at 10m (< 30m)
            DanpungJunction.route(lo24);
            boolean keptAt10m = clu24.clu14.size() == after35;
            DanpungJunction.useSetForTest = false;
            check("C1-24 DanpungJunction honors curAngleSign on DM=8 and keeps <30m latch on index+1 prefetch",
                    angleRejectsOpposite && dm8RightShown && dm8ClearedOnLeftFlip && dm23Shown && keptAt10m);

            // C1-25: Rapid <250ms same-count AA(2) -> CP(2) -> AA(2) reclaim publishes immediately so CP sees supersession
            DanpungGuide.resetForTest();
            DanpungLane.resetNaviForTest();
            android.os.SystemProperties.S.clear();
            FakeCluster cluAa = new FakeCluster(), cluCp = new FakeCluster();
            android.os.SystemClock.T = 30000L;
            DanpungGuide.sent(DanpungGuide.AA, cluAa, 2, 0);
            android.os.SystemClock.T = 30050L;
            DanpungGuide.sent(DanpungGuide.CP, cluCp, 2, 0);
            android.os.SystemClock.T = 30100L; // only 100ms (< 250ms THROTTLE_MS) after AA's first publish, same n=2!
            DanpungGuide.sent(DanpungGuide.AA, cluAa, 2, 0);
            String aaProp = android.os.SystemProperties.get(DanpungGuide.KEY_AA, "");
            boolean cpSuperseded = DanpungGuide.phoneSuperseded(DanpungGuide.CP);
            check("C1-25 rapid <250ms equal-count AA->CP->AA reclaim bypasses throttle so CP is superseded",
                    aaProp.contains(";30100;") && cpSuperseded);

            // C1-26: DanpungLane.sendLane() 60s failure cooldown is scoped per NavigationCluster instance
            DanpungGuide.resetForTest();
            DanpungLane.resetNaviForTest();
            android.os.SystemClock.T = 40000L;
            FakeCluster brokenClu = new FakeCluster();
            brokenClu.failLane = true;
            FakeCluster healthyClu = new FakeCluster();
            byte[] clearF = DanpungLane.clearFrame(null);
            boolean firstFailed = !DanpungLane.sendLane(brokenClu, clearF, false);
            android.os.SystemClock.T = 40010L;
            brokenClu.failLane = false;
            boolean sameStillCooled = !DanpungLane.sendLane(brokenClu, clearF, false);
            boolean freshSucceeds = DanpungLane.sendLane(healthyClu, clearF, false) && healthyClu.laneFrames.size() == 1;
            check("C1-26 DanpungLane.sendLane() 60s cooldown suppresses failed cluster only; fresh cluster succeeds immediately",
                    firstFailed && sameStillCooled && freshSucceeds);
        } finally {
            android.os.SystemClock.T = savedT;
            DanpungGuide.noHandler = savedNoHandler;
            DanpungCpLaneSet.resetForTest();
            DanpungJunction.resetForTest();
            DanpungGuide.resetForTest();
            DanpungLane.resetNaviForTest();
            android.os.SystemProperties.S.clear();
        }
    }

    static void cycle2Angle5Fixes() {
        long savedT = android.os.SystemClock.T;
        boolean savedNoHandler = DanpungGuide.noHandler;
        DanpungGuide.noHandler = true;
        try {
            // ---- C2-11a: AA TBT-only richClaim() after CP lanes does NOT self-supersede ----
            DanpungCpLaneSet.resetForTest();
            DanpungJunction.resetForTest();
            DanpungGuide.resetForTest();
            DanpungLane.resetNaviForTest();
            DanpungMainOwner.resetForTest();
            DanpungCpTurn.resetForTest();
            android.os.SystemProperties.S.clear();
            android.os.SystemProperties.P.clear();
            FakeCluster cluCp = new FakeCluster(), cluAa = new FakeCluster();
            android.os.SystemClock.T = 10000L;
            DanpungGuide.sent(DanpungGuide.CP, cluCp, 2, 0); // CP owns lanes at t=10000
            android.os.SystemClock.T = 12000L; // within STALE_MS=15s, brand-new TBT-only AA route starts
            DanpungGuide.richClaim(cluAa);
            boolean aaNotSelfSuperseded = !DanpungGuide.AA.superseded && DanpungGuide.AA.live == 1
                    && !DanpungGuide.phoneSuperseded(DanpungGuide.AA);
            byte[] clearAa = DanpungLane.aaGate(cluAa, DanpungLane.clearFrame(null));
            boolean aaGateAllowed = clearAa != null;
            DanpungGuide.aaTbt(cluAa, 0x42, 150f, 0);
            boolean aaLiveAfterTbt = !DanpungGuide.AA.superseded && DanpungGuide.AA.live == 1;
            boolean aaCanClear = !DanpungGuide.clearSuperseded(DanpungGuide.AA);
            check("C2-11a brand-new TBT-only AA richClaim() after CP lanes does not self-supersede, keeps live=1 and canClear",
                    aaNotSelfSuperseded && aaGateAllowed && aaLiveAfterTbt && aaCanClear);

            // ---- C2-11b: Symmetric CP -> AA(lanes+main) -> CP release() -> later TBT-only CP Route 2 ----
            DanpungGuide.resetForTest();
            DanpungLane.resetNaviForTest();
            DanpungMainOwner.resetForTest();
            DanpungCpTurn.resetForTest();
            android.os.SystemProperties.S.clear();
            FakeCluster clu11b = new FakeCluster();
            LaneOwner lo11b = new LaneOwner();
            lo11b.Ak = clu11b;
            JvRoute jr11b = new JvRoute();
            JvManeuver m11b = new JvManeuver(); m11b.DM = 2; m11b.DR = 0; m11b.DS = 0; m11b.DU = 90;
            LinkedHashMap<Integer, JvManeuver> map11b = new LinkedHashMap<Integer, JvManeuver>();
            map11b.put(Integer.valueOf(0), m11b);
            lo11b.Am.put(Integer.valueOf(1), map11b);
            android.os.SystemClock.T = 20000L;
            DanpungGuide.cpTbt(clu11b, 0x42, 150f, 0);
            DanpungMainOwner.sent(DanpungMainOwner.CP);
            DanpungCpTurn.sent(lo11b, Integer.valueOf(1), jr11b, 67, null);
            // AA takes over main + 2 lanes at t=21000
            android.os.SystemClock.T = 21000L;
            DanpungGuide.sent(DanpungGuide.AA, cluAa, 2, 0);
            DanpungMainOwner.sent(DanpungMainOwner.AA);
            // CP Route 1 stops -> release() must NOT short-circuit laneClearAllowed(), so CP.ended becomes true!
            boolean rel1 = DanpungCpTurn.release(lo11b);
            boolean cpEndedAfterRel1 = !rel1 && DanpungGuide.CP.ended;
            // AA ends, then at t=60000 CP starts TBT-only Route 2 and later cancels it -> release() MUST succeed!
            android.os.SystemClock.T = 25000L;
            DanpungGuide.end(DanpungGuide.AA, cluAa);
            android.os.SystemClock.T = 60000L;
            DanpungGuide.cpTbt(clu11b, 0x42, 200f, 0);
            DanpungMainOwner.sent(DanpungMainOwner.CP);
            DanpungCpTurn.sent(lo11b, Integer.valueOf(1), jr11b, 67, null);
            boolean cpLiveRoute2 = DanpungGuide.CP.live == 1 && !DanpungGuide.CP.superseded && !DanpungGuide.CP.ended;
            boolean rel2 = DanpungCpTurn.release(lo11b);
            check("C2-11b non-short-circuiting CP release() marks CP.ended after AA takeover so TBT-only Route 2 clears cleanly",
                    cpEndedAfterRel1 && cpLiveRoute2 && rel2);

            // ---- C2-12a: Failed ACT_SEND rolls back DanpungGuide.CP & DanpungResend (no stuck CP.shown/sys.danpung.cp) ----
            DanpungCpLaneSet.resetForTest();
            DanpungGuide.resetForTest();
            DanpungLane.resetNaviForTest();
            android.os.SystemProperties.S.clear();
            FakeGroup laneGrp0 = new FakeGroup(new FakeItem(1, new byte[]{0}),
                    new FakeItem(2, laneBlob(1, 0, Integer.MIN_VALUE)),
                    new FakeItem(2, laneBlob(2, 0, 45)));
            FakeCluster cluFail = new FakeCluster();
            cluFail.failLane = true;
            LaneOwner owner12a = new LaneOwner();
            owner12a.Ak = cluFail;
            android.os.SystemClock.T = 70000L;
            DanpungCpLaneSet.collect(laneGrp0, null, null, null, null);
            DanpungCpLaneSet.route(owner12a, routeMsg(1, 0, 2, 1)); // ACT_SEND fails on sendLane throw!
            boolean rolledBackGuide = !DanpungGuide.CP.shown && DanpungGuide.CP.n == 0
                    && DanpungCpLaneSet.shownSet() == null;
            android.os.SystemClock.T = 73000L;
            boolean noStaleResend = !DanpungResend.tick(73000L);
            check("C2-12a failed ACT_SEND rolls back DanpungGuide.CP (shown=false, n=0) and DanpungResend",
                    rolledBackGuide && noStaleResend);

            // ---- C2-12b: Null-cluster ACT_CLEAR/ACT_END stops DanpungResend & RemainDis, yet delivers physical blank even in SRC_AUTO ----
            DanpungCpLaneSet.resetForTest();
            DanpungGuide.resetForTest();
            DanpungLane.resetNaviForTest();
            android.os.SystemProperties.S.clear();
            android.os.SystemProperties.P.put("persist.danpung.lane.src", Integer.valueOf(2)); // SRC_AUTO!
            FakeCluster clu12b = new FakeCluster(), clu12bNew = new FakeCluster();
            LaneOwner owner12b = new LaneOwner();
            owner12b.Ak = clu12b;
            android.os.SystemClock.T = 80000L;
            DanpungGuide.cpTbt(clu12b, 0x42, 200f, 0);
            DanpungCpLaneSet.collect(laneGrp0, null, null, null, null);
            DanpungCpLaneSet.route(owner12b, routeMsg(1, 0, 2, 1)); // 2 lanes shown physically
            int framesBeforeNull = clu12b.laneFrames.size();
            owner12b.Ak = null;
            DanpungCpLaneSet.route(owner12b, routeMsg(1, 0, 2, 0)); // ACT_CLEAR while Ak==null
            boolean clearedLogically = !DanpungGuide.CP.shown && DanpungGuide.CP.n == 0;
            android.os.SystemClock.T = 83000L;
            DanpungResend.tick(83000L);
            boolean zeroResendsToOld = clu12b.laneFrames.size() == framesBeforeNull;
            // New cluster gets cpTbt BEFORE next 0x5201 -> must NOT write positive RemainDis for cleared lanes!
            DanpungGuide.cpTbt(clu12bNew, 0x42, 180f, 0);
            boolean zeroRemainForCleared = true;
            for (int[] rc : clu12bNew.remainCalls) {
                if (rc[0] != 0xFFFF) zeroRemainForCleared = false;
            }
            // Reconnect on SRC_AUTO -> owed physical blank MUST STILL be delivered!
            owner12b.Ak = clu12b;
            DanpungCpLaneSet.route(owner12b, routeMsg(1, 0, 2, 0));
            boolean physicalBlankInAuto = clu12b.laneFrames.size() == framesBeforeNull + 1
                    && (clu12b.laneFrames.get(framesBeforeNull)[1] & 0xff) == 0;
            // Also verify null-cluster ACT_END immediately ends CP logically and delivers physical blank on reconnect
            DanpungCpLaneSet.collect(laneGrp0, null, null, null, null);
            DanpungCpLaneSet.route(owner12b, routeMsg(1, 0, 2, 1));
            int framesBeforeEnd = clu12b.laneFrames.size();
            owner12b.Ak = null;
            DanpungCpLaneSet.route(owner12b, routeMsg(0, 0, 2, 0)); // ACT_END while Ak==null
            boolean endedLogically = !DanpungGuide.CP.shown && DanpungGuide.CP.live == 0 && DanpungGuide.CP.ended;
            owner12b.Ak = clu12b;
            DanpungCpLaneSet.route(owner12b, routeMsg(0, 0, 2, 0));
            boolean endBlankDelivered = clu12b.laneFrames.size() == framesBeforeEnd + 1
                    && (clu12b.laneFrames.get(framesBeforeEnd)[1] & 0xff) == 0;
            android.os.SystemProperties.P.remove("persist.danpung.lane.src");
            check("C2-12b null-cluster ACT_CLEAR/ACT_END stops resend & RemainDis immediately and delivers blank on reconnect in SRC_AUTO",
                    clearedLogically && zeroResendsToOld && zeroRemainForCleared && physicalBlankInAuto
                    && endedLogically && endBlankDelivered);

            // ---- C2-13: DanpungJunction >=30m shownSet() geometry updates + 0x5204 ACT_APPLY trigger ----
            DanpungCpStandard.resetForTest();
            DanpungJunction.resetForTest();
            DanpungCpLaneSet.resetForTest();
            DanpungGuide.resetForTest();
            window(350);
            int[] st = DanpungLane.cpLane(new int[]{1, 0, 0, 0}, new int[]{0}, null, 1);
            int[] stRec = DanpungLane.cpLane(new int[]{1, 0, 0, 0}, null, new int[]{0}, 2);
            int[] rtRec = DanpungLane.cpLane(new int[]{1, 0, 0, 0}, null, new int[]{45}, 2);
            int[] rtPlain = DanpungLane.cpLane(new int[]{1, 0, 0, 0}, new int[]{45}, null, 1);
            int[] ltRec = DanpungLane.cpLane(new int[]{1, 0, 0, 0}, null, new int[]{-45}, 2);
            int[] rightExitSet = new int[]{3, 0, st[0], st[1], st[2], st[3], st[0], st[1], st[2], st[3], rtRec[0], rtRec[1], rtRec[2], rtRec[3]};
            int[] rightExit4Set = new int[]{4, 0, st[0], st[1], st[2], st[3], st[0], st[1], st[2], st[3], st[0], st[1], st[2], st[3], rtRec[0], rtRec[1], rtRec[2], rtRec[3]};
            int[] leftExitSet = new int[]{3, 0, ltRec[0], ltRec[1], ltRec[2], ltRec[3], st[0], st[1], st[2], st[3], st[0], st[1], st[2], st[3]};
            int[] pastRightSet = new int[]{3, 0, stRec[0], stRec[1], stRec[2], stRec[3], stRec[0], stRec[1], stRec[2], stRec[3], rtPlain[0], rtPlain[1], rtPlain[2], rtPlain[3]};
            FakeCluster clu13 = new FakeCluster();
            LaneOwner lo13 = new LaneOwner();
            lo13.Ak = clu13;
            JvRoute jr13 = new JvRoute();
            JvManeuver m13 = new JvManeuver(); m13.DM = 51; m13.DR = 0; m13.DS = 0; m13.DV = 0;
            LinkedHashMap<Integer, JvManeuver> map13 = new LinkedHashMap<Integer, JvManeuver>();
            map13.put(Integer.valueOf(0), m13);
            lo13.Am.put(Integer.valueOf(1), map13);
            DanpungJunction.useSetForTest = true;
            DanpungJunction.setForTest = rightExitSet;
            DanpungJunction.context(lo13, Integer.valueOf(1), jr13);
            int base13 = clu13.clu14.size();
            jr13.ba = 150; DanpungCpStandard.rawDistance(jr13, 150);
            DanpungJunction.route(lo13);
            boolean test3aRight = clu13.clu14.size() == base13 + 1
                    && clu13.clu14.get(base13)[0] == RIGHT_ONE[0];
            // Same-template lane count jitter (3->4 lanes, both RIGHT_ONE) must emit 0 duplicate Binder sends!
            jr13.ba = 135; DanpungCpStandard.rawDistance(jr13, 135);
            DanpungJunction.setForTest = rightExit4Set;
            DanpungJunction.route(lo13);
            boolean zeroDupOnSameTemplate = clu13.clu14.size() == base13 + 1;
            // Test 3A: DM=51 at 120m flips rightExit -> leftExit on same (comp, index) -> updates to LEFT_ONE!
            jr13.ba = 120; DanpungCpStandard.rawDistance(jr13, 120);
            DanpungJunction.setForTest = leftExitSet;
            DanpungJunction.route(lo13);
            boolean test3aLeft = clu13.clu14.size() == base13 + 3
                    && clu13.clu14.get(base13 + 1)[0] == DanpungJunction.NONE
                    && clu13.clu14.get(base13 + 2)[0] == LEFT_ONE[0];
            // Test 3B: DM=13 at 150m with pastRightSet -> PAST_RIGHT_ONE, then 120m leftExitSet -> LEFT_ONE!
            m13.DM = 13;
            jr13.ba = 150; DanpungCpStandard.rawDistance(jr13, 150);
            DanpungJunction.setForTest = pastRightSet;
            DanpungJunction.route(lo13);
            int afterPast = clu13.clu14.size();
            boolean test3bPast = clu13.clu14.get(afterPast - 1)[0] == PAST_RIGHT_ONE[0]
                    && clu13.clu14.get(afterPast - 1)[1] == PAST_RIGHT_ONE[1];
            jr13.ba = 120; DanpungCpStandard.rawDistance(jr13, 120);
            DanpungJunction.setForTest = leftExitSet;
            DanpungJunction.route(lo13);
            boolean test3bLeft = clu13.clu14.size() == afterPast + 2
                    && clu13.clu14.get(afterPast)[0] == DanpungJunction.NONE
                    && clu13.clu14.get(afterPast + 1)[0] == LEFT_ONE[0];
            // 0x5204 ACT_APPLY after 0x5201 triggers DanpungJunction.route() immediately (without waiting for next 0x5201)
            DanpungJunction.useSetForTest = false;
            DanpungJunction.resetForTest();
            DanpungCpLaneSet.resetForTest();
            clu13.clu14.clear();
            m13.DM = 51;
            jr13.ba = 150; DanpungCpStandard.rawDistance(jr13, 150);
            DanpungJunction.context(lo13, Integer.valueOf(1), jr13);
            int baseApply = clu13.clu14.size();
            DanpungCpLaneSet.route(lo13, routeMsg(1, 0, 2, 1)); // 0x5201 arrives first with no lanes yet
            boolean noneBeforeApply = clu13.clu14.size() == baseApply;
            FakeGroup threeLaneRightGrp = new FakeGroup(new FakeItem(1, new byte[]{0}),
                    new FakeItem(2, laneBlob(1, 0, Integer.MIN_VALUE)),
                    new FakeItem(2, laneBlob(1, 0, Integer.MIN_VALUE)),
                    new FakeItem(2, laneBlob(2, 0, 45)));
            int appliedLanes = DanpungCpLaneSet.collect(threeLaneRightGrp, new int[8], new int[8], new int[8], new int[8]);
            boolean junctionOnApply = appliedLanes == 3 && clu13.clu14.size() == baseApply + 1
                    && clu13.clu14.get(baseApply)[0] == RIGHT_ONE[0];
            check("C2-13 >=30m shownSet() geometry reroutes update DM=51/13 (0 dup on same template) and 0x5204 ACT_APPLY triggers junction",
                    test3aRight && zeroDupOnSameTemplate && test3aLeft && test3bPast && test3bLeft
                    && noneBeforeApply && junctionOnApply);

            // ---- C2-14: ANGLE_INVALID (+-180 / out-of-range) & opposite-sign directional ramp rejection ----
            DanpungCpStandard.resetForTest();
            DanpungJunction.resetForTest();
            window(350);
            boolean rejectInvalidAngle = DanpungJunction.select(8, DanpungCpStandard.ANGLE_INVALID, -1, 0, rightExitSet)[0] < 0
                    && DanpungJunction.select(23, DanpungCpStandard.ANGLE_INVALID, -1, 0, rightExitSet)[0] < 0
                    && DanpungJunction.select(23, -1, -1, 0, rightExitSet)[0] < 0
                    && DanpungJunction.select(53, -1, -1, 0, rightExitSet)[0] < 0
                    && DanpungJunction.select(22, 1, -1, 0, leftExitSet)[0] < 0
                    && DanpungJunction.select(52, 1, -1, 0, leftExitSet)[0] < 0
                    && !DanpungJunction.rightExit(8, DanpungCpStandard.ANGLE_INVALID)
                    && !DanpungJunction.rightExit(23, DanpungCpStandard.ANGLE_INVALID);
            // In-place reroute on DM=8 flipping DU=+45 -> DU=180 clears RIGHT_ONE immediately
            FakeCluster clu14 = new FakeCluster();
            LaneOwner lo14 = new LaneOwner();
            lo14.Ak = clu14;
            JvRoute jr14 = new JvRoute();
            JvManeuver m14 = new JvManeuver(); m14.DM = 8; m14.DR = 0; m14.DS = 0; m14.DU = 45; m14.DV = 0;
            DanpungCpStandard.rawAngle(m14, 45);
            LinkedHashMap<Integer, JvManeuver> map14 = new LinkedHashMap<Integer, JvManeuver>();
            map14.put(Integer.valueOf(0), m14);
            lo14.Am.put(Integer.valueOf(1), map14);
            DanpungJunction.useSetForTest = true;
            DanpungJunction.setForTest = rightExitSet;
            DanpungJunction.context(lo14, Integer.valueOf(1), jr14);
            int base14 = clu14.clu14.size();
            jr14.ba = 100; DanpungCpStandard.rawDistance(jr14, 100);
            DanpungJunction.route(lo14);
            boolean shownAt45 = clu14.clu14.size() == base14 + 1 && clu14.clu14.get(base14)[0] == RIGHT_ONE[0];
            m14.DU = 180; DanpungCpStandard.rawAngle(m14, 180);
            DanpungJunction.route(lo14);
            boolean clearedAt180 = clu14.clu14.size() == base14 + 2 && clu14.clu14.get(base14 + 1)[0] == DanpungJunction.NONE;
            DanpungJunction.useSetForTest = false;
            check("C2-14 ANGLE_INVALID (+-180/out-of-range) and opposite-sign 22/23/52/53 angles reject/clear HUD exit diagrams",
                    rejectInvalidAngle && shownAt45 && clearedAt180);
        } finally {
            android.os.SystemClock.T = savedT;
            DanpungGuide.noHandler = savedNoHandler;
            DanpungCpLaneSet.resetForTest();
            DanpungJunction.resetForTest();
            DanpungGuide.resetForTest();
            DanpungLane.resetNaviForTest();
            DanpungMainOwner.resetForTest();
            DanpungCpTurn.resetForTest();
            android.os.SystemProperties.S.clear();
            android.os.SystemProperties.P.clear();
        }
    }

    private static final class FakeSurfaceFrame {
        public final int left, top, right, bottom;
        FakeSurfaceFrame(int left, int top, int right, int bottom) {
            this.left = left; this.top = top; this.right = right; this.bottom = bottom;
        }
    }
    private static final class FakeSurfaceHolder {
        private final FakeSurfaceFrame frame;
        FakeSurfaceHolder(int w, int h) { this.frame = new FakeSurfaceFrame(0, 0, w, h); }
        public Object getSurfaceFrame() { return frame; }
    }
    private static final class FakeSurfaceView extends android.view.View {
        private final FakeSurfaceHolder holder;
        FakeSurfaceView(int holderW, int holderH) { this.holder = new FakeSurfaceHolder(holderW, holderH); }
        public Object getHolder() { return holder; }
    }

    /** Send one finger through the split path and compare the coordinates delivered to the phone. */
    static boolean splitTouch(float x, float y, float wantX, float wantY) {
        android.view.MotionEvent.PointerProperties[] id = {new android.view.MotionEvent.PointerProperties()};
        android.view.MotionEvent.PointerCoords[] at = {new android.view.MotionEvent.PointerCoords()};
        at[0].x = x;
        at[0].y = y;
        android.view.MotionEvent out = DanpungAaSide.scaleCompactMotion(android.view.MotionEvent.obtain(1, 2, 0, 1, id, at,
                0, 0, 1f, 1f, 4, 0, 4098, 0), 1920, 720, false, false);
        if (out == null) return false;
        out.getPointerCoords(0, at[0]);
        return Math.abs(at[0].x - wantX) < 0.01f && Math.abs(at[0].y - wantY) < 0.01f;
    }

    static void wideSplitLayoutAndTouch() {
        android.view.ViewGroup row = new android.view.ViewGroup();
        android.view.ViewGroup slot = new android.view.ViewGroup();
        android.view.View screen = new android.view.View();
        android.view.View left = new android.view.View(), right = new android.view.View();
        android.view.ViewGroup.MarginLayoutParams a = new android.view.ViewGroup.MarginLayoutParams(640, -1);
        android.view.ViewGroup.MarginLayoutParams b = new android.view.ViewGroup.MarginLayoutParams(640, -1);
        a.leftMargin = 40;
        b.setMarginStart(40);
        left.setLayoutParams(a);
        right.setLayoutParams(b);
        slot.setLayoutParams(new android.view.ViewGroup.LayoutParams(1240, -1));
        row.addView(left);
        row.addView(slot);
        row.addView(right);
        slot.addView(screen);
        screen.setLayoutParams(new android.view.ViewGroup.LayoutParams(-2, -2));
        DanpungAaSide.fixCompactSurfaceLayout(screen, true);
        DanpungAaSide.fixCompactSurfaceLayout(screen, true);
        check("split-widget-row", slot.getLayoutParams().width == 1280 && a.width == 640
                && b.width == 640 && a.leftMargin == 0 && b.getMarginStart() == 0
                && screen.layoutListenerCountForTest() == 1);
        // aG() (no margin) and aF() (680) build new parameters at every start, resume and fold.
        for (int margin : new int[]{0, 680, 0}) {
            android.view.ViewGroup.MarginLayoutParams lp = new android.view.ViewGroup.MarginLayoutParams(1240, 720);
            lp.rightMargin = margin;
            DanpungAaSide.fitSplitParams(screen, lp);
            check("split-params-" + margin, lp.width == 1280 && lp.height == 720
                    && lp.rightMargin == (margin == 0 ? 0 : 640));
            int calls = screen.setLayoutParamsCalls;
            screen.setLayoutParams(lp);
            screen.setSizeForTest(lp.width, lp.height);
            check("split-no-repair-" + margin, screen.setLayoutParamsCalls == calls + 1
                    && screen.drainPostedForTest() == 0 && screen.getWidth() == 1280);
        }
        // Full screen, another size, another view and missing arguments keep what stock wrote.
        for (int[] size : new int[][]{{1920, 720}, {1240, 465}, {1280, 720}})
            check("split-params-keep-" + size[0] + "x" + size[1],
                    Arrays.equals(fitted(screen, size[0], size[1]), new int[]{size[0], size[1], 680}));
        check("split-params-other-view", Arrays.equals(fitted(slot, 1240, 720), new int[]{1240, 720, 680})
                && Arrays.equals(fitted(null, 1240, 720), new int[]{1240, 720, 680}));
        DanpungAaSide.fitSplitParams(screen, null);
        android.view.MotionEvent.PointerProperties[] ids = {
            new android.view.MotionEvent.PointerProperties(), new android.view.MotionEvent.PointerProperties()};
        ids[0].id = 5; ids[1].id = 2;
        android.view.MotionEvent.PointerCoords[] points = {
            new android.view.MotionEvent.PointerCoords(), new android.view.MotionEvent.PointerCoords()};
        points[0].x = 1239f; points[0].y = 0f;
        points[1].x = 1279f; points[1].y = 719f;
        android.view.MotionEvent input = android.view.MotionEvent.obtain(7, 15, 2, 2, ids, points,
                0, 0, 1f, 1f, 4, 0, 4098, 0);
        DanpungAaSide.begin();
        DanpungAaSide.width(1240, 720, 240, 167, 60, 3);
        DanpungAaSide.onCompactVideoConfig(1280, 720, 0, 0, true);
        android.view.MotionEvent output = DanpungAaSide.scaleCompactMotion(input, 1920, 720, false, true);
        check("split-motion-state", DanpungAaSide.needsTouchMapping() && !DanpungAaSide.isCompactActive()
                && output != null && output.getPointerCount() == 2 && output.getAction() == 1 && input.getAction() == 2);
        if (output != null) {
            output.getPointerCoords(0, points[0]);
            output.getPointerCoords(1, points[1]);
            output.getPointerProperties(1, ids[1]);
            check("split-edge-touch", points[0].x == 1239f && points[1].x == 1279f
                    && points[1].y == 719f && ids[1].id == 2);
        }
        android.os.SystemProperties.P.put(DanpungAaSide.KEY_CLIMATE, 1);
        android.os.SystemProperties.P.put(DanpungAaSide.KEY_SPLIT_CC, 1);
        android.os.SystemProperties.P.put(DanpungAaSide.KEY_SPLIT_DPI, 200);
        Object receiver = new Object();
        for (int real : new int[]{167,200}) {
            DanpungAaSide.begin();
            DanpungAaSide.bindReceiver(receiver);
            DanpungAaSide.selectSplitLayout(true);
            check("split-hero-" + real, DanpungAaSide.splitLayout()
                    && DanpungAaSide.width(1240,720,240,real,60,3) == 1920
                    && DanpungAaSide.height(1240,720,240,real,60,3) == 1080
                    && DanpungAaSide.density(1240,720,240,real,60,3) == 281
                    && DanpungAaSide.realDensity(1240,720,240,real,60,3) == real * 3 / 2);
            int fb = real == 167 ? 108 : 129;
            check("split-720-alternative-" + real,
                    DanpungAaSide.width(800,465,160,fb,60,3) == 1280
                    && DanpungAaSide.height(800,465,160,fb,60,3) == 720
                    && DanpungAaSide.density(800,465,160,fb,60,3) == 240
                    && DanpungAaSide.realDensity(800,465,160,fb,60,3) == real
                    && DanpungAaSide.consumeSplitFallbackReal() == fb
                    && DanpungAaSide.width(800,465,160,fb,60,3) == 800
                    && DanpungAaSide.consumeSplitFallbackReal() == 0);
            DanpungAaSide.onCompactVideoConfig(1920,1080,0,0,true);
            check("split-observed-" + real, "v1;1920;1080;281;1280;720".equals(android.os.SystemProperties.get("sys.danpung.aaview","")));
            check("split-hero-registration-" + real, DanpungAaSide.splitTouch()
                    && DanpungAaSide.compactTouchWidth(1280, true) == 1920
                    && DanpungAaSide.compactTouchHeight(720, true) == 1080 && !DanpungAaSide.isCompactActive());
            // The phone reads a touch as a pixel of the selected video. These are the edges of a 1280x720 surface.
            check("split-hero-touch-" + real, splitTouch(1279f, 719f, 1918.5f, 1078.5f)
                    && splitTouch(0f, 0f, 0f, 0f) && splitTouch(1239f, 360f, 1858.5f, 540f));
            // 1.0.3-r3 drive: a left rail button answered at x 119..129 only, two thirds of its drawn position.
            check("split-hero-rail-" + real, splitTouch(80f, 180f, 120f, 270f) && splitTouch(1230f, 572f, 1845f, 858f));
            output = DanpungAaSide.scaleCompactMotion(input, 1920, 720, false, true);
            if (output != null) {
                output.getPointerCoords(0, points[0]);
                output.getPointerCoords(1, points[1]);
                output.getPointerProperties(1, ids[1]);
            }
            check("split-hero-fingers-" + real, output != null && output.getPointerCount() == 2 && output.getAction() == 1
                    && points[0].x == 1858.5f && points[0].y == 0f && points[1].x == 1918.5f && points[1].y == 1078.5f
                    && ids[1].id == 2);
            // On another view tree the stock width stays and the same video fills 1240 px.
            screen.setSizeForTest(1240, 720);
            check("split-hero-narrow-" + real, splitTouch(620f, 360f, 960f, 540f) && splitTouch(1240f, 720f, 1920f, 1080f));
            screen.setSizeForTest(0, 0);
            check("split-hero-unmeasured-" + real, DanpungAaSide.scaleCompactMotion(input, 1920, 720, false, true) == null);
            screen.setSizeForTest(1280, 720);
            // The phone may pick either lower entry. 720p is 1:1 and 480p keeps the stock factor.
            DanpungAaSide.onCompactVideoConfig(1280, 720, 0, 0, true);
            check("split-hero-720-" + real, splitTouch(1279f, 719f, 1279f, 719f) && splitTouch(80f, 180f, 80f, 180f));
            DanpungAaSide.onCompactVideoConfig(800, 480, 0, 15, true);
            check("split-hero-480-" + real, !DanpungAaSide.needsTouchMapping());
            DanpungAaSide.onCompactVideoConfig(1920, 1080, 0, 0, true);
            DanpungAaSide.releaseReceiver(receiver);
            check("split-cleared-" + real, "".equals(android.os.SystemProperties.get("sys.danpung.aaview","")));
        }
        android.os.SystemProperties.P.put(DanpungAaSide.KEY_GUARD, 1);
        DanpungAaSide.begin();
        DanpungAaSide.selectSplitLayout(true);
        check("split-guard-safe", !DanpungAaSide.splitLayout()
                && DanpungAaSide.width(1240,720,240,167,60,3) == 1280
                && DanpungAaSide.density(1240,720,240,167,60,3) == 240 && !DanpungAaSide.splitTouch()
                && DanpungAaSide.compactTouchWidth(1280, true) == 1280 && DanpungAaSide.compactTouchHeight(720, true) == 720);
        android.os.SystemProperties.P.remove(DanpungAaSide.KEY_GUARD);
        android.os.SystemProperties.P.remove(DanpungAaSide.KEY_SPLIT_CC);
        android.os.SystemProperties.P.remove(DanpungAaSide.KEY_SPLIT_DPI);
        DanpungAaSide.onCompactVideoConfig(800, 480, 0, 15, true);
        check("split-fallback", !DanpungAaSide.needsTouchMapping());
        DanpungAaSide.onCompactVideoConfig(1280, 720, 40, 0, true);
        check("split-old-margin", !DanpungAaSide.needsTouchMapping());
        DanpungAaSide.onCompactVideoConfig(1280, 720, 0, 0, true);
        DanpungAaSide.begin();
        // The activity and its checked row outlive one phone session.
        check("split-params-next-session", fitted(screen, 1240, 720)[0] == 1280);
        screen.setLayoutParams(new android.view.ViewGroup.LayoutParams(1920, 720));
        screen.setSizeForTest(1920, 720);
        check("split-full-alone", screen.drainPostedForTest() == 0 && screen.getLayoutParams().width == 1920);
        DanpungAaSide.width(1920, 720, 240, 167, 60, 3);
        DanpungAaSide.onCompactVideoConfig(1920, 1080, 0, 358, true);
        check("split-to-full", screen.getLayoutParams().width == 1920 && !DanpungAaSide.needsTouchMapping()
                && !DanpungAaSide.splitTouch() && DanpungAaSide.compactTouchWidth(1920, true) == 1920
                && DanpungAaSide.compactTouchHeight(720, true) == 720);
        for (boolean wide : new boolean[]{false, true}) {
            slot.getLayoutParams().width = 1240;
            a.leftMargin = 40;
            b.setMarginStart(40);
            DanpungAaSide.fixCompactSurfaceLayout(screen, true);
            check("split-bound-" + wide, fitted(screen, 1240, 720)[0] == 1280);
            DanpungAaSide.fixCompactSurfaceLayout(wide ? null : new android.view.View(), wide);
            check("split-detached-" + wide, screen.layoutListenerCountForTest() == 0
                    && Arrays.equals(fitted(screen, 1240, 720), new int[]{1240, 720, 680}));
        }
    }

    /** Width, height and right margin that stock would hand to the view after the split hook. */
    static int[] fitted(android.view.View view, int width, int height) {
        android.view.ViewGroup.MarginLayoutParams lp = new android.view.ViewGroup.MarginLayoutParams(width, height);
        lp.rightMargin = 680;
        DanpungAaSide.fitSplitParams(view, lp);
        return new int[]{lp.width, lp.height, lp.rightMargin};
    }

    // Both USB and wireless use the same initGalReceiver video list on V039/V040.
    static void aaSplitScreenTests() {
        for (int real : new int[]{167, 200}) {
            int fallbackReal = real == 167 ? 108 : 129;
            for (int climate : new int[]{0, 1}) {
                for (int dpi : new int[]{0, 216, 240, 200, 180, 160, 191}) {
                    android.os.SystemProperties.P.clear();
                    android.os.SystemProperties.S.clear();
                    if (dpi != 0) android.os.SystemProperties.P.put(DanpungAaSide.KEY_DPI, dpi);
                    android.os.SystemProperties.P.put(DanpungAaSide.KEY_CLIMATE, climate);
                    DanpungAaSide.begin();
                    int expected = dpi == 200 || dpi == 180 || dpi == 160 ? dpi : 240;
                    check("aa-split-primary-" + real + "-" + climate + "-" + dpi,
                            DanpungAaSide.width(1240, 720, 240, real, 60, 3) == 1280
                            && DanpungAaSide.height(1240, 720, 240, real, 60, 3) == 720
                            && DanpungAaSide.density(1240, 720, 240, real, 60, 3) == expected
                            && DanpungAaSide.realDensity(1240, 720, 240, real, 60, 3) == real);
                    check("aa-split-fallback-" + real + "-" + climate + "-" + dpi,
                            DanpungAaSide.consumeCompactFallbackReal() == 0
                            && DanpungAaSide.width(800, 465, 160, fallbackReal, 60, 3) == 800
                            && DanpungAaSide.height(800, 465, 160, fallbackReal, 60, 3) == 465
                            && DanpungAaSide.density(800, 465, 160, fallbackReal, 60, 3) == 160
                            && DanpungAaSide.realDensity(800, 465, 160, fallbackReal, 60, 3) == fallbackReal
                            && !DanpungAaSide.isCompactActive());
                }
            }
        }
        android.os.SystemProperties.P.clear();
        android.os.SystemProperties.P.put(DanpungAaSide.KEY_DPI, 180);
        android.os.SystemProperties.S.put(DanpungAaSide.KEY_VERSION, "1.6");
        DanpungAaSide.begin();
        check("aa-split-legacy", DanpungAaSide.density(1240, 720, 240, 167, 60, 3) == 240);
        android.os.SystemProperties.S.clear();
        for (int[] v : new int[][]{{1280,720,240,167,60,3}, {1240,720,240,167,30,3},
                {1240,720,240,0,60,3}, {1240,720,240,129,60,3}, {1240,720,240,167,60,2}}) {
            DanpungAaSide.begin();
            check("aa-split-unknown-" + Arrays.toString(v),
                    DanpungAaSide.density(v[0], v[1], v[2], v[3], v[4], v[5]) == v[2]);
        }
        android.os.SystemProperties.P.put("persist.danpung.log", 1);
        DanpungLog.reset();
        android.util.Log.LINES.clear();
        android.view.View screen = new android.view.View();
        screen.setLayoutParams(new android.view.ViewGroup.LayoutParams(1240, 720));
        screen.setLayoutParamsCalls = 0;
        DanpungAaSide.fixCompactSurfaceLayout(screen, true);
        DanpungAaSide.begin();
        DanpungAaSide.width(1240, 720, 240, 167, 60, 3);
        DanpungAaSide.onCompactVideoConfig(1280, 720, 0, 0, true);
        DanpungAaSide.onCompactVideoConfig(1280, 720, 0, 0, true);
        DanpungAaSide.onCompactVideoConfig(800, 480, 0, 15, true);
        int split = 0, fallback = 0;
        for (String line : android.util.Log.LINES) {
            if (!line.contains("aavcfg v=1 wide=1 ") || !line.contains(" req_w=1280 req_h=720 req_dpi=180")) continue;
            if (line.contains(" w=1280 h=720 wm=0 hm=0 ")) split++;
            if (line.contains(" w=800 h=480 wm=0 hm=15 ")) fallback++;
        }
        check("aa-split-video-log", split == 1 && fallback == 1);
        check("aa-split-stock-layout-and-touch", screen.setLayoutParamsCalls == 0
                && screen.getLayoutParams().width == 1240 && screen.getLayoutParams().height == 720
                && fitted(screen, 1240, 720)[0] == 1240
                && screen.layoutListenerCountForTest() == 0 && !DanpungAaSide.isCompactActive()
                && DanpungAaSide.compactTouchWidth(1280, true) == 1280
                && DanpungAaSide.compactTouchHeight(720, true) == 720);
        wideSplitLayoutAndTouch();
        android.os.SystemProperties.P.clear();
        DanpungLog.reset();
    }

    static void aaSideCasperAndWideTests() {
        try {
            for (boolean compact : new boolean[]{false, true}) {
                int w = compact ? 800 : 1920, h = compact ? 465 : 720, dpi = compact ? 160 : 240;
                int real = compact ? 240 : 167, fps = compact ? 30 : 60;
                android.os.SystemProperties.P.clear();
                android.os.SystemProperties.S.clear();
                android.os.SystemProperties.P.put(DanpungAaSide.KEY_CLIMATE, 1);
                android.os.SystemProperties.P.put(DanpungAaSide.KEY_DPI, 180);
                long now = android.os.SystemClock.elapsedRealtime();
                check("queue-one-connection-" + w, DanpungAaSide.requestPause(now));
                DanpungAaSide.begin();
                check("aaside-paused-" + w, DanpungAaSide.climatePaused()
                        && DanpungAaSide.width(w, h, dpi, real, fps, 3) == w
                        && DanpungAaSide.height(w, h, dpi, real, fps, 3) == h
                        && DanpungAaSide.density(w, h, dpi, real, fps, 3) == (compact ? DanpungAaSide.compactScaledDpi(180) : 180)
                        && DanpungAaSide.realDensity(w, h, dpi, real, fps, 3) == real);
                DanpungAaSide.begin();
                check("aaside-resume-" + w, !DanpungAaSide.climatePaused()
                        && DanpungAaSide.height(w, h, dpi, real, fps, 3) == (compact ? 1080 : 722)
                        && DanpungAaSide.density(w, h, dpi, real, fps, 3) == (compact ? 253 : 180));
                check("pause-expires-" + w, DanpungAaSide.requestPause(now)
                        && !DanpungAaSide.takePause(now + 180000L));
                android.os.SystemProperties.S.put(DanpungAaSide.PROP_PAUSE, "987654321");
                check("ignore-out-of-range-" + w, !DanpungAaSide.takePause(now));
                android.os.SystemProperties.DENY.add(DanpungAaSide.PROP_PAUSE);
                check("pause-denied-" + w, !DanpungAaSide.requestPause(now));
                android.os.SystemProperties.DENY.clear();
            }

            // 12.3" (real=167) & 10.25" (real=200) widescreen 1920x720 with aa_climate=on across 240/216/200/180/160 DPI
            for (int real : new int[]{167, 200}) {
                for (int dpi : new int[]{240, 216, 200, 180, 160}) {
                    android.os.SystemProperties.P.clear();
                    android.os.SystemProperties.S.clear();
                    android.os.SystemProperties.P.put(DanpungAaSide.KEY_CLIMATE, 1);
                    android.os.SystemProperties.P.put(DanpungAaSide.KEY_DPI, dpi);
                    DanpungAaSide.begin();
                    int w = DanpungAaSide.width(1920, 720, 240, real, 60, 3);
                    int h = DanpungAaSide.height(1920, 720, 240, real, 60, 3);
                    int d = DanpungAaSide.density(1920, 720, 240, real, 60, 3);
                    int r = DanpungAaSide.realDensity(1920, 720, 240, real, 60, 3);
                    check("aaside-wide-real-" + real + "-hero-dpi-" + dpi,
                            w == 1920 && h == 722 && d == dpi && r == real
                            && !DanpungAaSide.isCompactActive()
                            && DanpungAaSide.consumeCompactFallbackReal() == 0);
                }
            }

            // Widescreen with aa_climate=off & aa_dpi=160 still declares 160 DPI (independent DPI-only mode)
            android.os.SystemProperties.P.clear();
            android.os.SystemProperties.S.clear();
            android.os.SystemProperties.P.put(DanpungAaSide.KEY_CLIMATE, 0);
            android.os.SystemProperties.P.put(DanpungAaSide.KEY_DPI, 160);
            DanpungAaSide.begin();
            check("aaside-wide-off-dpi-160",
                    DanpungAaSide.width(1920, 720, 240, 167, 60, 3) == 1920
                    && DanpungAaSide.height(1920, 720, 240, 167, 60, 3) == 720
                    && DanpungAaSide.density(1920, 720, 240, 167, 60, 3) == 160);

            // Invalid DPI falls back safely to 216
            for (int badDpi : new int[]{120, 159, 161, 320}) {
                check("aaside-invalid-dpi-" + badDpi, DanpungAaSide.allowed(badDpi) == 216);
            }

            // Widescreen with real==0 is rejected
            android.os.SystemProperties.P.clear();
            android.os.SystemProperties.S.clear();
            android.os.SystemProperties.P.put(DanpungAaSide.KEY_CLIMATE, 1);
            android.os.SystemProperties.P.put(DanpungAaSide.KEY_DPI, 200);
            DanpungAaSide.begin();
            check("aaside-wide-real-zero-rejected",
                    DanpungAaSide.height(1920, 720, 240, 0, 60, 3) == 720
                    && DanpungAaSide.density(1920, 720, 240, 0, 60, 3) == 240);

            // Casper ax1_kr (stock 800x465 declaration, 1280x720 panel, SurfaceView expanded to 1280x720 in az())
            // with aa_climate=on -> 1920x1080 (1.5x of 1280x720, wMargin=0, hMargin=0) @ compactHeroDpi(aa_dpi)
            // + realDensity=276 + fallback 800x465.
            int[][] heroDpis = {{240, 338}, {216, 304}, {200, 281}, {180, 253}, {160, 225}};
            for (int[] row : heroDpis) {
                check("aaside-compact-hero-dpi-" + row[0], DanpungAaSide.compactHeroDpi(row[0]) == row[1]);
            }
            check("aaside-compact-hero-160-is-768-dp-height",
                    Math.round(1080 * 160f / DanpungAaSide.compactHeroDpi(160)) == 768);
            for (int[] row : heroDpis) {
                int dpi = row[0];
                android.os.SystemProperties.P.clear();
                android.os.SystemProperties.S.clear();
                android.os.SystemProperties.P.put(DanpungAaSide.KEY_CLIMATE, 1);
                android.os.SystemProperties.P.put(DanpungAaSide.KEY_DPI, dpi);
                DanpungAaSide.begin();
                int w0 = DanpungAaSide.width(800, 465, 160, 129, 30, 3);
                int h0 = DanpungAaSide.height(800, 465, 160, 129, 30, 3);
                int d0 = DanpungAaSide.density(800, 465, 160, 129, 30, 3);
                int r0 = DanpungAaSide.realDensity(800, 465, 160, 129, 30, 3);
                int fbReal = DanpungAaSide.consumeCompactFallbackReal();
                int fbReal2 = DanpungAaSide.consumeCompactFallbackReal();
                // Fallback Config 1 passes through untouched
                int w1 = DanpungAaSide.width(800, 465, 160, 129, 30, 3);
                int h1 = DanpungAaSide.height(800, 465, 160, 129, 30, 3);
                int d1 = DanpungAaSide.density(800, 465, 160, 129, 30, 3);
                int r1 = DanpungAaSide.realDensity(800, 465, 160, 129, 30, 3);
                check("aaside-ax1-hero-dpi-" + dpi,
                        w0 == 1920 && h0 == 1080 && d0 == row[1] && r0 == 276
                        && fbReal == 129 && fbReal2 == 0
                        && w1 == 800 && h1 == 465 && d1 == 160 && r1 == 129
                        && DanpungAaSide.isCompactActive()
                        && DanpungAaSide.compactTouchWidth(800, false) == 1920
                        && DanpungAaSide.compactTouchHeight(465, false) == 1080
                        && DanpungAaSide.compactTouchWidth(1920, true) == 1920
                        && DanpungAaSide.compactTouchHeight(720, true) == 720);
            }

            // Casper 8" with aa_climate=off -> 800x465 with proportional DPI floored at DENSITY_LOW 120
            // (240->160, 216->144, 200->133, 180->120, 160->120)
            int[][] propCases = {{240, 160}, {216, 144}, {200, 133}, {180, 120}, {160, 120}};
            for (int[] row : propCases) {
                android.os.SystemProperties.P.clear();
                android.os.SystemProperties.S.clear();
                android.os.SystemProperties.P.put(DanpungAaSide.KEY_CLIMATE, 0);
                android.os.SystemProperties.P.put(DanpungAaSide.KEY_DPI, row[0]);
                DanpungAaSide.begin();
                int w = DanpungAaSide.width(800, 465, 160, 129, 30, 3);
                int h = DanpungAaSide.height(800, 465, 160, 129, 30, 3);
                int d = DanpungAaSide.density(800, 465, 160, 129, 30, 3);
                int r = DanpungAaSide.realDensity(800, 465, 160, 129, 30, 3);
                check("aaside-ax1-off-prop-dpi-" + row[0],
                        w == 800 && h == 465 && d == row[1] && r == 129
                        && DanpungAaSide.consumeCompactFallbackReal() == 0
                        && DanpungAaSide.compactTouchWidth(800, false) == 800
                        && DanpungAaSide.compactTouchHeight(465, false) == 465);
            }

            // Casper 8" with aa_version=1.6 keeps stock 160 DPI and disables supersampling
            android.os.SystemProperties.P.clear();
            android.os.SystemProperties.S.clear();
            android.os.SystemProperties.S.put(DanpungAaSide.KEY_VERSION, "1.6");
            android.os.SystemProperties.P.put(DanpungAaSide.KEY_CLIMATE, 1);
            android.os.SystemProperties.P.put(DanpungAaSide.KEY_DPI, 180);
            DanpungAaSide.begin();
            check("aaside-ax1-v16-stock-160",
                    DanpungAaSide.width(800, 480, 160, 129, 30, 3) == 800
                    && DanpungAaSide.height(800, 480, 160, 129, 30, 3) == 480
                    && DanpungAaSide.density(800, 480, 160, 129, 30, 3) == 160
                    && DanpungAaSide.consumeCompactFallbackReal() == 0);

            // Casper 8" with cc.guard=1 disables supersampling but keeps proportional DPI
            android.os.SystemProperties.P.clear();
            android.os.SystemProperties.S.clear();
            android.os.SystemProperties.P.put(DanpungAaSide.KEY_CLIMATE, 1);
            android.os.SystemProperties.P.put(DanpungAaSide.KEY_GUARD, 1);
            android.os.SystemProperties.P.put(DanpungAaSide.KEY_DPI, 216);
            DanpungAaSide.begin();
            check("aaside-ax1-guarded-no-super",
                    DanpungAaSide.width(800, 465, 160, 129, 30, 3) == 800
                    && DanpungAaSide.height(800, 465, 160, 129, 30, 3) == 465
                    && DanpungAaSide.density(800, 465, 160, 129, 30, 3) == 144
                    && DanpungAaSide.consumeCompactFallbackReal() == 0);

            // fixCompactSurfaceLayout: widescreen completely untouched (0 LP calls, 0 listeners);
            // non-wide forces SurfaceView + fixed-width parent ViewGroup to MATCH_PARENT (-1, -1) idempotently.
            android.view.View wideView = new android.view.View();
            wideView.setLayoutParams(new android.view.ViewGroup.LayoutParams(1920, 720));
            wideView.setLayoutParamsCalls = 0;
            DanpungAaSide.fixCompactSurfaceLayout(wideView, true);
            boolean wideUntouched = wideView.setLayoutParamsCalls == 0
                    && wideView.layoutListenerCountForTest() == 0
                    && wideView.getLayoutParams().width == 1920 && wideView.getLayoutParams().height == 720;
            android.view.ViewGroup fixedParent = new android.view.ViewGroup();
            fixedParent.setLayoutParams(new android.view.ViewGroup.LayoutParams(1200, -1));
            fixedParent.setLayoutParamsCalls = 0;
            android.view.View compactView = new android.view.View();
            compactView.setParentForTest(fixedParent);
            compactView.setLayoutParams(new android.view.ViewGroup.LayoutParams(1200, 480));
            compactView.setLayoutParamsCalls = 0;
            DanpungAaSide.fixCompactSurfaceLayout(compactView, false);
            int callsAfterFirst = compactView.setLayoutParamsCalls;
            int parentCallsAfterFirst = fixedParent.setLayoutParamsCalls;
            DanpungAaSide.fixCompactSurfaceLayout(compactView, false); // idempotent
            android.view.View nullLpView = new android.view.View();
            DanpungAaSide.fixCompactSurfaceLayout(nullLpView, false);
            check("aaside-surface-layout-compact-and-parent",
                    wideUntouched && callsAfterFirst == 1 && compactView.setLayoutParamsCalls == 1
                    && compactView.layoutListenerCountForTest() == 1
                    && compactView.getLayoutParams().width == -1 && compactView.getLayoutParams().height == -1
                    && parentCallsAfterFirst == 1 && fixedParent.setLayoutParamsCalls == 1
                    && fixedParent.getLayoutParams().width == -1
                    && nullLpView.getLayoutParams() != null
                    && nullLpView.getLayoutParams().width == -1 && nullLpView.getLayoutParams().height == -1);

            // Without a laid-out SurfaceView, DisplayMetrics fallback is GONE (returns null instead of wrong ratio).
            android.os.SystemProperties.P.clear();
            android.os.SystemProperties.S.clear();
            DanpungAaSide.begin();
            DanpungAaSide.fixCompactSurfaceLayout(null, true); // clears remembered surface
            DanpungAaSide.onCompactVideoConfig(1920, 1080, 0, 0, false);
            android.view.MotionEvent.PointerProperties[] pp = {
                new android.view.MotionEvent.PointerProperties(),
                new android.view.MotionEvent.PointerProperties()
            };
            pp[0].id = 3; pp[1].id = 7;
            android.view.MotionEvent.PointerCoords[] pc = {
                new android.view.MotionEvent.PointerCoords(),
                new android.view.MotionEvent.PointerCoords()
            };
            pc[0].x = 640f; pc[0].y = 360f;
            pc[1].x = 1279f; pc[1].y = 719f;
            android.view.MotionEvent ev = android.view.MotionEvent.obtain(
                    100L, 200L, android.view.MotionEvent.ACTION_MOVE, 2, pp, pc, 0, 0, 1f, 1f, 5, 0, 4098, 0);
            check("aaside-no-displaymetrics-fallback-without-surface",
                    DanpungAaSide.scaleCompactMotion(ev, 1280, 720, true) == null
                    && DanpungAaSide.scaleCompactMotion(ev, 1280, 720, false) == null
                    && DanpungAaSide.scaleCompactMotion(ev, 1280, 720, false, true) == null);

            // Casper ax1_kr fullscreen: SurfaceView expanded to 1280x720 in MainActivity.az() BEFORE initGalReceiver() -> begin().
            // 1280x720 -> 1920x1080 exact 1.5x linear touch mapping (x=1279 -> 1918.5 right rail 100% reachable) + raw diagnostics.
            android.os.SystemProperties.P.clear();
            android.os.SystemProperties.S.clear();
            android.os.SystemProperties.P.put("persist.danpung.log", 1);
            android.os.SystemProperties.P.put(DanpungAaSide.KEY_CLIMATE, 1);
            android.os.SystemProperties.P.put(DanpungAaSide.KEY_DPI, 240);
            DanpungLog.reset();
            android.util.Log.LINES.clear();

            android.content.res.Resources casperRes = new android.content.res.Resources();
            casperRes.getDisplayMetrics().widthPixels = 1280;
            casperRes.getDisplayMetrics().heightPixels = 720;
            casperRes.getDisplayMetrics().densityDpi = 240;
            android.view.ViewGroup casperParent = new android.view.ViewGroup();
            casperParent.setLayoutParams(new android.view.ViewGroup.LayoutParams(-1, -1));
            casperParent.setSizeForTest(1280, 720);
            android.view.View casperSurface = new android.view.View();
            casperSurface.setParentForTest(casperParent);
            casperSurface.setResourcesForTest(casperRes);
            casperSurface.setLocationOnScreenForTest(0, 0);
            casperSurface.setLayoutParams(new android.view.ViewGroup.LayoutParams(1200, -1));
            DanpungAaSide.fixCompactSurfaceLayout(casperSurface, false);
            casperSurface.setSizeForTest(1280, 720); // triggers OnLayoutChangeListener
            DanpungAaSide.begin(); // session (re)connect after MainActivity.az()
            int cw = DanpungAaSide.width(800, 465, 160, 129, 30, 3);
            int ch = DanpungAaSide.height(800, 465, 160, 129, 30, 3);
            int cd = DanpungAaSide.density(800, 465, 160, 129, 30, 3);
            int cr = DanpungAaSide.realDensity(800, 465, 160, 129, 30, 3);
            int cfb = DanpungAaSide.consumeCompactFallbackReal();
            int regW = DanpungAaSide.compactTouchWidth(800, false);
            int regH = DanpungAaSide.compactTouchHeight(465, false);
            DanpungAaSide.onCompactVideoConfig(1920, 1080, 0, 0, false); // VIDEO_1920x1080, wMargin=0, hMargin=0

            pc[0].x = 640f; pc[0].y = 360f;   // surface centre
            pc[1].x = 1279f; pc[1].y = 719f;  // rightmost pixel -> right rail!
            android.view.MotionEvent casperDown = android.view.MotionEvent.obtain(
                    100L, 200L, android.view.MotionEvent.ACTION_DOWN, 2, pp, pc, 0, 0, 1f, 1f, 5, 0, 4098, 0);
            android.view.MotionEvent casperScaled = DanpungAaSide.scaleCompactMotion(casperDown, 1280, 720, false);
            android.view.MotionEvent casperReleased = DanpungAaSide.scaleCompactMotion(casperDown, 1280, 720, false, true);
            android.view.MotionEvent.PointerCoords o0 = new android.view.MotionEvent.PointerCoords();
            android.view.MotionEvent.PointerCoords o1 = new android.view.MotionEvent.PointerCoords();
            android.view.MotionEvent.PointerProperties op1 = new android.view.MotionEvent.PointerProperties();
            casperScaled.getPointerCoords(0, o0);
            casperScaled.getPointerCoords(1, o1);
            casperScaled.getPointerProperties(1, op1);
            boolean casperFullscreenOk = cw == 1920 && ch == 1080 && cd == 338 && cr == 276 && cfb == 129
                    && regW == 1920 && regH == 1080
                    && casperScaled.getPointerCount() == 2 && op1.id == 7
                    && Math.abs(o0.x - 960f) < 0.01f && Math.abs(o0.y - 540f) < 0.01f
                    && Math.abs(o1.x - 1918.5f) < 0.01f && Math.abs(o1.y - 1078.5f) < 0.01f
                    && casperReleased != null && casperReleased.getAction() == android.view.MotionEvent.ACTION_UP;

            // Emit remaining events up to 30 to verify aatouch v=1 first-5 sample cap & 30-event periodic summary.
            // Already logged 2 events above (DOWN, UP). Add 4 more DOWN/UP (total 6 -> only 5 samples!) + 24 MOVE = 30.
            pc[0].x = 1279f; pc[0].y = 719f;
            android.view.MotionEvent rightEdgeDown = android.view.MotionEvent.obtain(
                    100L, 201L, android.view.MotionEvent.ACTION_DOWN, 1, pp, pc, 0, 0, 1f, 1f, 5, 0, 4098, 0);
            for (int k = 0; k < 4; k++) {
                DanpungAaSide.scaleCompactMotion(rightEdgeDown, 1280, 720, false, (k & 1) == 1);
            }
            pc[0].x = 1500f; pc[0].y = -10f; // clamped once
            android.view.MotionEvent clampedMove = android.view.MotionEvent.obtain(
                    100L, 202L, android.view.MotionEvent.ACTION_MOVE, 1, pp, pc, 0, 0, 1f, 1f, 5, 0, 4098, 0);
            android.view.MotionEvent clampedOut = DanpungAaSide.scaleCompactMotion(clampedMove, 1280, 720, false);
            clampedOut.getPointerCoords(0, o0);
            boolean clampOk = Math.abs(o0.x - 1920f) < 0.01f && Math.abs(o0.y - 0f) < 0.01f;
            pc[0].x = 100f; pc[0].y = 200f;
            android.view.MotionEvent normalMove = android.view.MotionEvent.obtain(
                    100L, 203L, android.view.MotionEvent.ACTION_MOVE, 1, pp, pc, 0, 0, 1f, 1f, 5, 0, 4098, 0);
            for (int k = 0; k < 23; k++) {
                DanpungAaSide.scaleCompactMotion(normalMove, 1280, 720, false);
            }
            boolean sawDispFix1 = false, sawDispLayout = false, sawCompactV2 = false, sawTouchSum = false;
            int touchEvLines = 0;
            for (String line : android.util.Log.LINES) {
                if (line.contains("aadisp v=1 ") && line.contains("dm=1280x720@240") && line.contains("parent=1280x720")
                        && line.contains("lp=-1,-1") && line.contains("wide=0") && line.contains("fix=1")) {
                    sawDispFix1 = true;
                }
                if (line.contains("aadisp v=1 ") && line.contains("sv=1280x720@0,0") && line.contains("parent=1280x720")) {
                    sawDispLayout = true;
                }
                if (line.contains("aacompact v=2 ") && line.contains("vid=1920x1080") && line.contains("margin=0x0")
                        && line.contains("reg=1920x1080") && line.contains("surf=1280x720") && line.contains("den=1280x720")
                        && line.contains("dpi=338") && line.contains("real=276")) {
                    sawCompactV2 = true;
                }
                if (line.contains("aatouch v=1 ") && line.contains("kind=ev ")) {
                    touchEvLines++;
                }
                if (line.contains("aatouch v=1 ") && line.contains("kind=sum n=30 ")
                        && line.contains("den=1280x720") && line.contains("clamp=1")) {
                    sawTouchSum = true;
                }
            }
            check("aaside-casper-1920x1080-touch-and-raw-diag",
                    casperFullscreenOk && clampOk && sawDispFix1 && sawDispLayout
                    && sawCompactV2 && touchEvLines == 5 && sawTouchSum);

            // Second session start keeps remembered surface (no new az()); fallback Config 1 keeps SDP 1920x1080 touch;
            // aa_climate=off maps 1280x720 -> 800x465.
            DanpungAaSide.begin();
            DanpungAaSide.width(800, 465, 160, 129, 30, 3);
            DanpungAaSide.consumeCompactFallbackReal();
            DanpungAaSide.compactTouchWidth(800, false);
            DanpungAaSide.compactTouchHeight(465, false);
            DanpungAaSide.onCompactVideoConfig(1920, 1080, 0, 0, false);
            DanpungAaSide.scaleCompactMotion(casperDown, 1280, 720, false).getPointerCoords(0, o0);
            boolean keptAfterBegin = Math.abs(o0.x - 960f) < 0.01f && Math.abs(o0.y - 540f) < 0.01f;
            DanpungAaSide.onCompactVideoConfig(800, 480, 0, 15, false);
            android.view.MotionEvent casperFb = DanpungAaSide.scaleCompactMotion(casperDown, 1280, 720, false);
            casperFb.getPointerCoords(0, o0);
            casperFb.getPointerCoords(1, o1);
            boolean fallbackKeepsReg = Math.abs(o0.x - 960f) < 0.01f && Math.abs(o0.y - 540f) < 0.01f
                    && Math.abs(o1.x - 1918.5f) < 0.01f && Math.abs(o1.y - 1078.5f) < 0.01f;
            android.os.SystemProperties.P.put(DanpungAaSide.KEY_CLIMATE, 0);
            DanpungAaSide.begin();
            boolean offKept = DanpungAaSide.width(800, 465, 160, 129, 30, 3) == 800
                    && DanpungAaSide.height(800, 465, 160, 129, 30, 3) == 465
                    && DanpungAaSide.density(800, 465, 160, 129, 30, 3) == 160
                    && DanpungAaSide.compactTouchWidth(800, false) == 800
                    && DanpungAaSide.compactTouchHeight(465, false) == 465;
            DanpungAaSide.onCompactVideoConfig(800, 480, 0, 15, false);
            DanpungAaSide.scaleCompactMotion(casperDown, 1280, 720, false).getPointerCoords(0, o0);
            boolean offTouch = Math.abs(o0.x - 400f) < 0.01f && Math.abs(o0.y - 232.5f) < 0.01f;

            // Exceptional parent-constrained 1200x720 SurfaceView (while DisplayMetrics is 1280x720):
            // scaleCompactMotion uses actual 1200x720 denominator (right edge x=1199 -> 1918.4!) and aadisp logs parent=1200x720.
            android.util.Log.LINES.clear();
            android.os.SystemProperties.P.put(DanpungAaSide.KEY_CLIMATE, 1);
            android.view.ViewGroup narrowParent = new android.view.ViewGroup();
            narrowParent.setLayoutParams(new android.view.ViewGroup.LayoutParams(-1, -1));
            narrowParent.setSizeForTest(1200, 720);
            android.view.View narrowSurface = new android.view.View();
            narrowSurface.setParentForTest(narrowParent);
            narrowSurface.setResourcesForTest(casperRes);
            narrowSurface.setLocationOnScreenForTest(40, 0);
            narrowSurface.setLayoutParams(new android.view.ViewGroup.LayoutParams(-1, -1));
            DanpungAaSide.fixCompactSurfaceLayout(narrowSurface, false);
            narrowSurface.setSizeForTest(1200, 720);
            DanpungAaSide.begin();
            DanpungAaSide.width(800, 465, 160, 129, 30, 3);
            DanpungAaSide.compactTouchWidth(800, false);
            DanpungAaSide.compactTouchHeight(465, false);
            DanpungAaSide.onCompactVideoConfig(1920, 1080, 0, 0, false);
            pc[0].x = 600f; pc[0].y = 360f;
            pc[1].x = 1199f; pc[1].y = 719f;
            android.view.MotionEvent narrowEv = android.view.MotionEvent.obtain(
                    100L, 300L, android.view.MotionEvent.ACTION_DOWN, 2, pp, pc, 0, 0, 1f, 1f, 5, 0, 4098, 0);
            android.view.MotionEvent narrowScaled = DanpungAaSide.scaleCompactMotion(narrowEv, 1280, 720, false);
            narrowScaled.getPointerCoords(0, o0);
            narrowScaled.getPointerCoords(1, o1);
            boolean sawNarrowParent = false;
            for (String line : android.util.Log.LINES) {
                if (line.contains("aadisp v=1 ") && line.contains("sv=1200x720@40,0") && line.contains("parent=1200x720")) {
                    sawNarrowParent = true;
                }
            }
            boolean narrowRightRailOk = Math.abs(o0.x - 960f) < 0.01f && Math.abs(o0.y - 540f) < 0.01f
                    && Math.abs(o1.x - 1918.4f) < 0.05f && Math.abs(o1.y - 1078.5f) < 0.05f
                    && sawNarrowParent;

            // Widescreen video configuration drops the remembered compact surface (so subsequent scale returns null).
            DanpungAaSide.onCompactVideoConfig(1920, 1080, 0, 360, true);
            DanpungAaSide.begin();
            DanpungAaSide.onCompactVideoConfig(1920, 1080, 0, 0, false);
            boolean wideDropsSurface = !DanpungAaSide.isCompactActive()
                    || DanpungAaSide.scaleCompactMotion(narrowEv, 1280, 720, false) == null;
            // fixCompactSurfaceLayout(null, false) logs fix=null cleanly without throwing
            android.util.Log.LINES.clear();
            DanpungAaSide.fixCompactSurfaceLayout(null, false);
            boolean sawNullFix = false;
            boolean sawNullV2 = false;
            for (String line : android.util.Log.LINES) {
                if (line.contains("aadisp v=1 ") && line.contains("fix=null")) sawNullFix = true;
                if (line.contains("aadisp v=2 wide=0 ") && line.contains("surf_w=-1 surf_h=-1")
                        && line.contains("holder_w=-1 holder_h=-1") && line.contains("p0_w=-1 p0_h=-1")
                        && line.contains("p3_w=-1 p3_h=-1")) {
                    sawNullV2 = true;
                }
            }
            check("aaside-casper-reconnect-parent-constrained-and-wide-drop",
                    keptAfterBegin && fallbackKeepsReg && offKept && offTouch
                    && narrowRightRailOk && wideDropsSurface && sawNullFix && sawNullV2);

            // 4-level ViewGroup hierarchy + SurfaceHolder frame + aavcfg v=1 + 5s idle/session-end aatouch summary + danpung-aa.snap!
            String savedRoot = DanpungLane.root;
            long savedClock = android.os.SystemClock.T;
            java.nio.file.Path snapRoot = null;
            try {
                snapRoot = java.nio.file.Files.createTempDirectory("danpung-aa-snap-test");
                java.nio.file.Path gpmFiles = snapRoot.resolve("com.google.android.projection.sink").resolve("files");
                java.nio.file.Files.createDirectories(gpmFiles);
                DanpungLane.root = snapRoot.toString() + java.io.File.separator;

                // No wide snapshots, layout or touch logs. One numeric record for the chosen codec when logging.
                DanpungAaSide.simulateProcessRestartForTest();
                android.os.SystemProperties.P.clear();
                android.os.SystemProperties.P.put("persist.danpung.log", 0);
                android.os.SystemProperties.P.put(DanpungAaSide.KEY_CLIMATE, 1);
                android.os.SystemProperties.P.put(DanpungAaSide.KEY_DPI, 240);
                DanpungLog.reset();
                android.util.Log.LINES.clear();
                DanpungAaSide.begin();
                DanpungAaSide.width(1920, 720, 240, 167, 60, 3);
                DanpungAaSide.fixCompactSurfaceLayout(wideView, true);
                DanpungAaSide.onCompactVideoConfig(1920, 1080, 0, 358, true);
                DanpungAaSide.flushSnapForTest();
                boolean wideNoSnapOff = !java.nio.file.Files.exists(gpmFiles.resolve("danpung-aa.snap"))
                        && android.util.Log.LINES.isEmpty();

                android.os.SystemProperties.P.put("persist.danpung.log", 1);
                DanpungLog.reset();
                android.util.Log.LINES.clear();
                DanpungAaSide.begin();
                DanpungAaSide.width(1920, 720, 240, 167, 60, 3);
                DanpungAaSide.fixCompactSurfaceLayout(wideView, true);
                DanpungAaSide.onCompactVideoConfig(1920, 1080, 0, 358, true);
                DanpungAaSide.flushSnapForTest();
                boolean wideNoExtraLogsOn = !java.nio.file.Files.exists(gpmFiles.resolve("danpung-aa.snap"));
                int wideChoices = 0;
                for (String line : android.util.Log.LINES) {
                    if (line.contains("aavcfg v=1 wide=1 clim=1 w=1920 h=1080 wm=0 hm=358 req_w=1920 req_h=722 req_dpi=240")) {
                        wideChoices++;
                    } else if (line.contains("aavcfg ") || line.contains("aadisp ") || line.contains("aatouch ") || line.contains("aacompact ")) {
                        wideNoExtraLogsOn = false;
                    }
                }
                boolean wideNoSnap = wideNoSnapOff && wideNoExtraLogsOn && wideChoices == 1;

                // Session 1 while log=off in real GPM startup order (MainActivity.az -> fixCompactSurfaceLayout BEFORE begin()):
                // 4-level parent tree (p0..p3) + private FakeSurfaceHolder 1920x1080 + rail touches -> saved to danpung-aa.snap!
                android.os.SystemProperties.P.put("persist.danpung.log", 0);
                DanpungLog.reset();
                android.util.Log.LINES.clear();
                android.os.SystemClock.T = 100_000L;
                android.view.ViewGroup p3 = new android.view.ViewGroup();
                p3.setSizeForTest(1280, 720);
                android.view.ViewGroup p2 = new android.view.ViewGroup();
                p2.setParentForTest(p3);
                p2.setSizeForTest(1280, 720);
                android.view.ViewGroup p1 = new android.view.ViewGroup();
                p1.setParentForTest(p2);
                p1.setSizeForTest(1280, 720);
                android.view.ViewGroup p0 = new android.view.ViewGroup();
                p0.setParentForTest(p1);
                p0.setLayoutParams(new android.view.ViewGroup.LayoutParams(1200, -1));
                p0.setSizeForTest(1280, 720);
                FakeSurfaceView sv4 = new FakeSurfaceView(1920, 1080);
                sv4.setParentForTest(p0);
                sv4.setResourcesForTest(casperRes);
                sv4.setLocationOnScreenForTest(0, 0);
                sv4.setLayoutParams(new android.view.ViewGroup.LayoutParams(1200, 720));

                DanpungAaSide.fixCompactSurfaceLayout(sv4, false);
                sv4.setSizeForTest(1280, 720);
                DanpungAaSide.begin();
                DanpungAaSide.width(800, 465, 160, 129, 30, 3);
                DanpungAaSide.consumeCompactFallbackReal();
                DanpungAaSide.compactTouchWidth(800, false);
                DanpungAaSide.compactTouchHeight(465, false);
                DanpungAaSide.onCompactVideoConfig(1920, 1080, 0, 0, false);

                // Down at x=100, Move at x=600 (no spam!), Up at right rail x=1270 (-> 1905 >= 1680 rail hit!)
                pc[0].x = 100f; pc[0].y = 200f;
                android.view.MotionEvent tDown = android.view.MotionEvent.obtain(
                        100L, 100L, android.view.MotionEvent.ACTION_DOWN, 1, pp, pc, 0, 0, 1f, 1f, 5, 0, 4098, 0);
                DanpungAaSide.scaleCompactMotion(tDown, 1280, 720, false);
                pc[0].x = 600f; pc[0].y = 360f;
                android.view.MotionEvent tMove = android.view.MotionEvent.obtain(
                        100L, 120L, android.view.MotionEvent.ACTION_MOVE, 1, pp, pc, 0, 0, 1f, 1f, 5, 0, 4098, 0);
                for (int m = 0; m < 10; m++) DanpungAaSide.scaleCompactMotion(tMove, 1280, 720, false);
                pc[0].x = 1270f; pc[0].y = 700f;
                android.view.MotionEvent tUpRail = android.view.MotionEvent.obtain(
                        100L, 150L, android.view.MotionEvent.ACTION_UP, 1, pp, pc, 0, 0, 1f, 1f, 5, 0, 4098, 0);
                DanpungAaSide.scaleCompactMotion(tUpRail, 1280, 720, false);

                // 5s idle flush while log=off updates snapTouchSum in danpung-aa.snap without emitting logcat
                android.os.SystemClock.T += 5001L;
                DanpungAaSide.flushIdleTouchIfDue();
                DanpungAaSide.flushSnapForTest();
                java.nio.file.Path snapPath = gpmFiles.resolve("danpung-aa.snap");
                java.nio.file.Path prevPath = gpmFiles.resolve("danpung-aa.snap.prev");
                java.nio.file.Path tmpPath = gpmFiles.resolve(".danpung-aa.snap.tmp");
                boolean snapWrittenOff = java.nio.file.Files.isRegularFile(snapPath)
                        && !java.nio.file.Files.exists(tmpPath)
                        && !java.nio.file.Files.exists(prevPath)
                        && android.util.Log.LINES.isEmpty();
                String snap1 = snapWrittenOff ? new String(java.nio.file.Files.readAllBytes(snapPath), "US-ASCII") : "";
                boolean snap1FieldsOk = snap1.contains("aavcfg v=1 wide=0 clim=1 w=1920 h=1080 dpi=338 real=276 wm=0 hm=0")
                        && snap1.contains("aadisp v=2 wide=0 dm_w=1280 dm_h=720 dm_dpi=240 surf_w=1280 surf_h=720 loc_x=0 loc_y=0 holder_w=1920 holder_h=1080 p0_w=1280 p0_h=720 p1_w=1280 p1_h=720 p2_w=1280 p2_h=720 p3_w=1280 p3_h=720")
                        && aaIdleSumIn(snap1, "kind=sum count=12 min_x=150 max_x=1905 min_y=300 max_y=1050 rail_hits=1") == 1;

                // Add one multi-touch secondary pointer rail hit while log=off, then switch log=off -> log=on after 5s:
                // must replay EXACTLY ONCE (not 2x duplicate)!
                android.view.MotionEvent.PointerProperties[] pp2 = {
                    new android.view.MotionEvent.PointerProperties(), new android.view.MotionEvent.PointerProperties()
                };
                pp2[0].id = 0; pp2[1].id = 1;
                android.view.MotionEvent.PointerCoords[] pc2 = {
                    new android.view.MotionEvent.PointerCoords(), new android.view.MotionEvent.PointerCoords()
                };
                pc2[0].x = 400f; pc2[0].y = 300f;
                pc2[1].x = 1276f; pc2[1].y = 710f; // -> 1914, 1065 on secondary pointer!
                android.view.MotionEvent tMultiUp = android.view.MotionEvent.obtain(
                        200L, 210L, 6 /* ACTION_POINTER_UP */, 2, pp2, pc2, 0, 0, 1f, 1f, 5, 0, 4098, 0);
                DanpungAaSide.scaleCompactMotion(tMultiUp, 1280, 720, false);
                DanpungAaSide.flushSnapForTest();
                String snap1AfterMulti = new String(java.nio.file.Files.readAllBytes(snapPath), "US-ASCII");

                android.os.SystemProperties.P.put("persist.danpung.log", 1);
                DanpungLog.reset();
                android.os.SystemClock.T += 5005L;
                DanpungAaSide.flushIdleTouchIfDue();
                int vcfgCount = 0, dispV2Count = 0, touchSumCount = 0;
                for (String line : android.util.Log.LINES) {
                    if (line.contains("aavcfg v=1 wide=0 clim=1 w=1920 h=1080 dpi=338 real=276 wm=0 hm=0")) vcfgCount++;
                    if (line.contains("aadisp v=2 wide=0 ") && line.contains("holder_w=1920 holder_h=1080")
                            && line.contains("p3_w=1280 p3_h=720")) dispV2Count++;
                    touchSumCount += aaIdleSumIn(line, "kind=sum count=13 min_x=150 max_x=1914 min_y=300 max_y=1065 rail_hits=2");
                }
                android.util.Log.LINES.clear();
                DanpungAaSide.flushIdleTouchIfDue();
                boolean replayOneShot = vcfgCount == 1 && dispV2Count == 1 && touchSumCount == 1
                        && android.util.Log.LINES.isEmpty();

                // Simulate head-unit reboot / GPM process restart with MainActivity.az() -> fixCompactSurfaceLayout BEFORE begin():
                // snap1AfterMulti MUST rotate to danpung-aa.snap.prev and MUST NOT be overwritten by az()'s pre-begin aadisp!
                DanpungAaSide.simulateProcessRestartForTest();
                android.view.ViewGroup twoP1 = new android.view.ViewGroup();
                twoP1.setSizeForTest(1280, 720);
                android.view.ViewGroup twoP0 = new android.view.ViewGroup();
                twoP0.setParentForTest(twoP1);
                twoP0.setSizeForTest(1280, 720);
                FakeSurfaceView sv2 = new FakeSurfaceView(1280, 720);
                sv2.setParentForTest(twoP0);
                sv2.setResourcesForTest(casperRes);
                sv2.setLayoutParams(new android.view.ViewGroup.LayoutParams(-1, -1));
                sv2.setSizeForTest(1280, 720);
                DanpungAaSide.fixCompactSurfaceLayout(sv2, false);
                DanpungAaSide.begin();
                DanpungAaSide.width(800, 465, 160, 129, 30, 3);
                DanpungAaSide.consumeCompactFallbackReal();
                DanpungAaSide.compactTouchWidth(800, false);
                DanpungAaSide.compactTouchHeight(465, false);
                DanpungAaSide.onCompactVideoConfig(800, 480, 0, 15, false); // Config 1 fallback negotiation!
                DanpungAaSide.scaleCompactMotion(tUpRail, 1280, 720, false);
                DanpungAaSide.flushSnapForTest();
                boolean rotatedRebootPrevOk = java.nio.file.Files.isRegularFile(prevPath)
                        && snap1AfterMulti.equals(new String(java.nio.file.Files.readAllBytes(prevPath), "US-ASCII"));

                android.util.Log.LINES.clear();
                DanpungAaSide.begin(); // Session end flushes cumulative touch summary immediately!
                boolean sawSessionEndSum = false;
                for (String line : android.util.Log.LINES) {
                    if (aaIdleSumIn(line, "kind=sum count=1 ") == 1 && line.contains("rail_hits=1")) {
                        sawSessionEndSum = true;
                    }
                }
                DanpungAaSide.flushSnapForTest();
                String snap2 = new String(java.nio.file.Files.readAllBytes(snapPath), "US-ASCII");
                boolean snap2Ok = snap2.contains("aavcfg v=1 wide=0 clim=1 w=800 h=480 dpi=160 real=129 wm=0 hm=15")
                        && snap2.contains("dpi=160 real=129")
                        && snap2.contains("p0_w=1280 p0_h=720 p1_w=1280 p1_h=720 p2_w=-1 p2_h=-1 p3_w=-1 p3_h=-1");

                // Session 3 in the same process rotates snap2 -> danpung-aa.snap.prev
                DanpungAaSide.width(800, 465, 160, 129, 30, 3);
                DanpungAaSide.flushSnapForTest();
                boolean rotatedInProcPrevOk = snap2.equals(new String(java.nio.file.Files.readAllBytes(prevPath), "US-ASCII"));

                // Session 3 (log=off): ACTION_MOVE never queues a snapshot, even on the 30th (periodic) event;
                // the next UP queues it and only the "Danpung-AaSnap" daemon thread writes it (never the caller).
                DanpungAaSide.consumeCompactFallbackReal();
                DanpungAaSide.compactTouchWidth(800, false);
                DanpungAaSide.compactTouchHeight(465, false);
                DanpungAaSide.onCompactVideoConfig(1920, 1080, 0, 0, false);
                DanpungAaSide.flushSnapForTest();
                DanpungAaSide.scaleCompactMotion(tDown, 1280, 720, false);
                for (int mv = 0; mv < 29; mv++) DanpungAaSide.scaleCompactMotion(tMove, 1280, 720, false); // events 2..30
                DanpungAaSide.flushSnapForTest();
                String snap3Moves = new String(java.nio.file.Files.readAllBytes(snapPath), "US-ASCII");
                boolean moveNeverSaves = !snap3Moves.contains("aatouch ");
                java.lang.reflect.Field ioLock = DanpungAaSide.class.getDeclaredField("SNAP_IO");
                ioLock.setAccessible(true);
                String snap3WhileIoHeld;
                synchronized (ioLock.get(null)) {
                    DanpungAaSide.scaleCompactMotion(tUpRail, 1280, 720, false); // event 31: first UP -> queued only
                    snap3WhileIoHeld = new String(java.nio.file.Files.readAllBytes(snapPath), "US-ASCII");
                }
                boolean upQueuedNotWrittenInline = snap3WhileIoHeld.equals(snap3Moves);
                boolean upWrittenAsync = awaitAaIdleSum(snapPath, "kind=sum count=31 ", 10_000L);
                boolean snapThreadOk = aaSnapThreadIsSingleDaemon();
                DanpungAaSide.flushSnapForTest();
                check("aaside-snap-move-never-saves-and-async-writer",
                        moveNeverSaves && upQueuedNotWrittenInline && upWrittenAsync && snapThreadOk);

                check("aaside-v2-tree-aavcfg-idle-touch-and-snap-rotation",
                        wideNoSnap && snapWrittenOff && snap1FieldsOk && replayOneShot
                        && rotatedRebootPrevOk && sawSessionEndSum && snap2Ok && rotatedInProcPrevOk);
            } catch (Exception snapErr) {
                check("aaside-snap-exception-" + snapErr, false);
            } finally {
                DanpungAaSide.flushSnapForTest();
                DanpungLane.root = savedRoot;
                android.os.SystemClock.T = savedClock;
                if (snapRoot != null) {
                    java.io.File[] f1 = snapRoot.resolve("com.google.android.projection.sink/files").toFile().listFiles();
                    if (f1 != null) for (java.io.File c : f1) c.delete();
                    snapRoot.resolve("com.google.android.projection.sink/files").toFile().delete();
                    snapRoot.resolve("com.google.android.projection.sink").toFile().delete();
                    snapRoot.toFile().delete();
                }
            }
        } finally {
            android.os.SystemProperties.P.clear();
            android.os.SystemProperties.S.clear();
            DanpungLog.reset();
            android.util.Log.LINES.clear();
            DanpungAaSide.fixCompactSurfaceLayout(null, true);
            DanpungAaSide.begin();
        }
    }

    /** Counts idle/session-end summary lines "aatouch v=1 seq=<1..99999999> <tail...>" (seq is the 2nd token). */
    private static int aaIdleSumIn(String text, String tail) {
        int found = 0;
        for (String line : text.split("\n")) {
            String head = "aatouch v=1 seq=";
            int i = line.indexOf(head);
            if (i < 0) continue;
            int j = i + head.length();
            int k = j;
            while (k < line.length() && Character.isDigit(line.charAt(k))) k++;
            if (k == j || line.charAt(j) == '0' || k - j > 8) continue;
            if (line.startsWith(" " + tail, k)) found++;
        }
        return found;
    }

    /** Polls (real time, not SystemClock.T) until danpung-aa.snap carries the idle summary written in background. */
    private static boolean awaitAaIdleSum(java.nio.file.Path snapPath, String tail, long timeoutMs) {
        long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        while (System.nanoTime() < deadline) {
            try {
                if (java.nio.file.Files.isRegularFile(snapPath)
                        && aaIdleSumIn(new String(java.nio.file.Files.readAllBytes(snapPath), "US-ASCII"), tail) == 1) {
                    return true;
                }
            } catch (java.io.IOException replacedWhileReading) { /* retry */ }
            try { Thread.sleep(10L); } catch (InterruptedException e) { return false; }
        }
        return false;
    }

    private static boolean aaSnapThreadIsSingleDaemon() {
        int found = 0;
        boolean daemon = true;
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            if ("Danpung-AaSnap".equals(t.getName())) {
                found++;
                daemon &= t.isDaemon();
            }
        }
        return found == 1 && daemon;
    }

    static void cpLaneDistanceOffAndInvalidateTests() {
        long savedT = android.os.SystemClock.T;
        boolean savedNoHandler = DanpungGuide.noHandler;
        DanpungGuide.noHandler = true;
        try {
            android.os.SystemClock.T = 50_000L;
            android.os.SystemProperties.P.clear();
            android.os.SystemProperties.S.clear();
            DanpungGuide.resetForTest();
            DanpungCpTurn.resetForTest();
            DanpungCpStandard.resetForTest();
            DanpungCpLaneSet.resetForTest();

            // 1. CP detailed lanes NEVER show updateRemainDis: laneMeters(CP) is always -1,
            // activating CP lanes only emits OFF (0xFFFF) to wipe stale stock/AA labels, and DanpungResend never resends K_BOX.
            FakeCluster clu = new FakeCluster();
            DanpungGuide.cpTbt(clu, 0x42, 300f, 0);
            check("cp-lane-meters-always-minus-one-before-lanes",
                    DanpungGuide.CP.bd == 300 && DanpungGuide.laneMeters(DanpungGuide.CP) == -1);
            DanpungGuide.sent(DanpungGuide.CP, clu, 3, 1 << DanpungLane.FAM_R);
            DanpungGuide.cpTbt(clu, 0x42, 250f, 0);
            check("cp-lane-meters-always-minus-one-while-lanes-shown",
                    DanpungGuide.CP.shown && DanpungGuide.CP.n == 3
                    && DanpungGuide.laneMeters(DanpungGuide.CP) == -1
                    && !DanpungGuide.CP.label.on);
            boolean onlyOffRemain = clu.remainCalls.size() > 0;
            for (int[] rc : clu.remainCalls) {
                if (rc[0] != 0xFFFF) onlyOffRemain = false;
            }
            byte[] laneFrame = new byte[0x51];
            laneFrame[0] = (byte) 0xF1;
            laneFrame[1] = 3;
            DanpungResend.lane(DanpungGuide.CP, clu, laneFrame);
            android.os.SystemClock.T += 3_000L;
            DanpungResend.tick(android.os.SystemClock.T);
            android.os.SystemClock.T += 3_000L;
            DanpungResend.tick(android.os.SystemClock.T);
            for (int[] rc : clu.remainCalls) {
                if (rc[0] != 0xFFFF) onlyOffRemain = false;
            }
            check("cp-lane-never-shows-or-resends-remain-dis",
                    onlyOffRemain && DanpungResend.TOTAL[DanpungResend.CP][DanpungResend.K_BOX - 1] == 0);

            // 2. DanpungGuide.cpDistanceInvalidate clears CP.bd and CP.ld immediately;
            // triggered by DanpungCpTurn.projection() returning 0 (non-lane-only) and DanpungCpLaneSet.decide (moved/back/restarted).
            DanpungGuide.cpTbt(clu, 0x42, 420f, 0);
            DanpungGuide.cpDistanceInvalidate(clu);
            check("cp-distance-invalidate-direct",
                    DanpungGuide.CP.bd == -1 && DanpungGuide.CP.ld == -1 && !DanpungGuide.CP.label.on);

            // projection() returning 0 on non-lane-only unsupported turn invalidates CP.bd / CP.ld
            Fixture fx = new Fixture(99, 0, 0); // unsupported maneuver type -> projection() returns 0
            DanpungGuide.cpTbt(clu, 0x42, 350f, 0);
            int projRejected = DanpungCpTurn.projection(fx.owner, Integer.valueOf(1), fx.route, 0);
            check("cp-projection-zero-invalidates-distance",
                    projRejected == 0 && DanpungGuide.CP.bd == -1 && DanpungGuide.CP.ld == -1);

            // DanpungCpLaneSet.route() moved / back / restarted invalidates CP.bd / CP.ld
            LaneOwner lo = new LaneOwner();
            lo.Ak = clu;
            DanpungCpLaneSet.route(lo, routeMsg(1, 0, 3, 1)); // initial seen=false -> cur=0
            DanpungGuide.cpTbt(clu, 0x42, 310f, 0);
            DanpungCpLaneSet.route(lo, routeMsg(1, 1, 3, 1)); // moved (0 -> 1)
            boolean movedInv = DanpungGuide.CP.bd == -1 && DanpungGuide.CP.ld == -1;
            DanpungGuide.cpTbt(clu, 0x42, 290f, 0);
            DanpungCpLaneSet.route(lo, routeMsg(1, 0, 3, 1)); // back (1 -> 0)
            boolean backInv = DanpungGuide.CP.bd == -1 && DanpungGuide.CP.ld == -1;
            DanpungCpLaneSet.route(lo, routeMsg(0, 0, 3, 1)); // ended
            DanpungGuide.cpTbt(clu, 0x42, 260f, 0);
            DanpungCpLaneSet.route(lo, routeMsg(1, 0, 3, 1)); // restarted (0 -> 1)
            boolean restartInv = DanpungGuide.CP.bd == -1 && DanpungGuide.CP.ld == -1;
            check("cp-laneset-decide-invalidates-moved-back-restarted",
                    movedInv && backInv && restartInv);

            // 3. cpTbtRaw uses DanpungCpStandard.exactMeters() (NOT derived guidanceMeters()).
            DanpungCpTurn.resetForTest();
            DanpungCpStandard.resetForTest();
            Fixture fEx = new Fixture(2, 0, 0);
            Object exScope = DanpungCpTurn.currentGuidanceScope();
            Object exTok = DanpungCpTurn.standaloneToken();
            fEx.route.aX = 500;
            fEx.route.bd = new int[]{0};
            fEx.route.bb = "0.1";
            fEx.route.bc = 0;
            fEx.owner.Am.get(1).clear();
            Maneuver exMan = new Maneuver();
            exMan.DM = 2; exMan.DK = 0; exMan.DO = 120; exMan.DP = "120"; exMan.DQ = 2;
            fEx.owner.Am.get(1).put(0, exMan);
            DanpungCpStandard.routeBegin(fEx.route);
            DanpungCpStandard.rawTrip(fEx.route, 500);
            DanpungCpStandard.bindRouteContext(fEx.owner, fEx.route, exScope, exTok, true, 0);
            DanpungCpStandard.observeRouteList(fEx.owner, fEx.route, exScope, exTok, 0);
            DanpungCpStandard.rawLeg(exMan, 120);
            DanpungCpStandard.resolveDistanceForTurn(fEx.owner, Integer.valueOf(1), fEx.route, exScope, exTok, true);
            int derivedM = DanpungCpStandard.guidanceMeters(fEx.route); // 120 (derived estimate)
            int exactNone = DanpungCpStandard.exactMeters(fEx.route);   // -1 (no item 10)
            DanpungGuide.cpTbtRaw(clu, 0x42, fEx.route);
            int bdWhenDerivedOnly = DanpungGuide.CP.bd;
            fEx.distance(185); // real item 10 exactMeters == 185 (sets route.ba + rawDistance)
            DanpungGuide.cpTbtRaw(clu, 0x42, fEx.route);
            int bdWhenExact = DanpungGuide.CP.bd;
            check("cp-tbt-raw-uses-exact-meters-only",
                    derivedM == 120 && exactNone == -1 && bdWhenDerivedOnly == -1 && bdWhenExact == 185);

            // 4. DanpungStandard.detail() follows persist.danpung.log == 1 alone (no persist.danpung.detail.log).
            android.os.SystemProperties.P.clear();
            android.os.SystemProperties.S.clear();
            DanpungLog.reset();
            boolean detailOff = !DanpungStandard.detail();
            android.os.SystemProperties.P.put("persist.danpung.log", 1);
            DanpungLog.reset();
            boolean detailOn = DanpungStandard.detail();
            check("standard-detail-follows-log-switch-only", detailOff && detailOn);
        } finally {
            android.os.SystemClock.T = savedT;
            DanpungGuide.noHandler = savedNoHandler;
            android.os.SystemProperties.P.clear();
            android.os.SystemProperties.S.clear();
            DanpungLog.reset();
            DanpungGuide.resetForTest();
            DanpungCpTurn.resetForTest();
            DanpungCpStandard.resetForTest();
            DanpungCpLaneSet.resetForTest();
        }
    }

    private static void cpFork(String name, int status, int[] angles, int[] highlights,
                               int color, int first, int second, int third) {
        int[] fork = DanpungLane.cpLane(new int[]{1, 0, 0, 0}, angles, highlights, status);
        int[] straight = DanpungLane.cpLane(new int[]{1, 0, 0, 0}, new int[]{0}, new int[]{0}, 2);
        int[] states = {fork[0], straight[0]}, a = {fork[1], straight[1]};
        int[] b = {fork[2], straight[2]}, c = {fork[3], straight[3]};
        byte[] original = DanpungCpLaneSet.frame(2, states, a, b, c);
        byte[] out = DanpungLane.encodeCp(original, states, a, b, c);
        if (out == null) out = original;
        check(name, out[3] == color && out[4] == 2 && out[19] == first && out[20] == second
                && out[21] == third && out[22] == 1 && out[23] == 0 && out[24] == 0);
    }

    // Keep ordinary and highlighted directions separate up to the real 0x5204 parser.
    private static FakeItem markedLane(int position, int status, int highlight, int... ordinary) {
        byte[] blob = new byte[10 + 6 * (ordinary.length + 1)];
        blob[1] = 5;
        blob[4] = (byte) position;
        blob[6] = 5;
        blob[8] = 1;
        blob[9] = (byte) status;
        for (int i = 0; i < ordinary.length; i++)
            System.arraycopy(tlv(2, ordinary[i]), 0, blob, 10 + 6 * i, 6);
        System.arraycopy(tlv(3, highlight), 0, blob, 10 + 6 * ordinary.length, 6);
        return new FakeItem(2, blob);
    }

    private static void laneStrip(String name, int[] colors, int[] glyphs, FakeItem... lanes) {
        int n = lanes.length;
        int[] rows = new int[4 * n], status = new int[n], a = new int[n], b = new int[n], c = new int[n];
        check(name + " parse", DanpungCpLaneSet.parse(new FakeGroup(lanes), rows, new int[8]) == 0);
        for (int i = 0; i < n; i++) {
            status[i] = rows[4 * i];
            a[i] = rows[4 * i + 1];
            b[i] = rows[4 * i + 2];
            c[i] = rows[4 * i + 3];
        }
        byte[] input = DanpungCpLaneSet.frame(n, status, a, b, c);
        byte[] out = DanpungLane.encodeCp(input, status, a, b, c);
        if (out == null) out = input;
        for (int i = 0; i < n; i++) {
            int first = glyphs[i], second = first == 9 ? 12 : first == 16 ? 18 : 0;
            check(name + " lane " + i + " got " + (out[3 + i] & 255), out[3 + i] == colors[i]
                    && out[19 + 3 * i] == first && out[20 + 3 * i] == second && out[21 + 3 * i] == 0);
        }
    }

    private static void usableLaneColors() {
        FakeItem shared = markedLane(0, 2, 0, -90), through = markedLane(1, 2, 0);
        FakeItem off = new FakeItem(2, laneBlob(0, 90, Integer.MIN_VALUE));
        laneStrip("four explicit recommendations", new int[]{2, 2, 2, 2}, new int[]{1, 1, 1, 1},
                markedLane(0, 2, 0), through, markedLane(2, 2, 0), markedLane(3, 2, 0));
        laneStrip("separate angles, both recommended", new int[]{0x0e, 2}, new int[]{9, 1}, shared, through);
        laneStrip("same geometry, ranked", new int[]{0x0d, 2}, new int[]{9, 1},
                markedLane(0, 1, 0, 0, -90), markedLane(1, 2, 0, 0));
        laneStrip("mirrored", new int[]{2, 0x0e}, new int[]{1, 16},
                markedLane(0, 2, 0), markedLane(1, 2, 0, 90));
        laneStrip("two left turns ranked", new int[]{1, 2}, new int[]{7, 7},
                markedLane(0, 1, -90), markedLane(1, 2, -90));
        laneStrip("two left turns recommended", new int[]{2, 2}, new int[]{7, 7},
                markedLane(0, 2, -90), markedLane(1, 2, -90));
        laneStrip("off route and three recommended", new int[]{3, 2, 2, 2, 3}, new int[]{3, 1, 1, 1, 3},
                off, through, markedLane(2, 2, 0), markedLane(3, 2, 0), off);
        laneStrip("single marked lane", new int[]{0x0e, 3}, new int[]{9, 3}, shared, off);
        laneStrip("multiple ranked", new int[]{0x0e, 2, 1}, new int[]{9, 1, 1},
                shared, through, markedLane(2, 1, 0));
        laneStrip("explicit overlap", new int[]{0x0e, 2}, new int[]{9, 1},
                markedLane(0, 2, 0, 0, -90), markedLane(1, 2, 0, 0));
        int[] leftFork = {0, -90}, straight = {0}, left = {-90};
        cpFork("usable straight from left fork", 1, leftFork, straight, 0x0d, 9, 12, 0);
        cpFork("reversed input order", 1, new int[]{-90, 0}, straight, 0x0d, 9, 12, 0);
        cpFork("usable left from left fork", 1, leftFork, left, 1, 7, 0, 0);
        cpFork("usable straight from right fork", 1, new int[]{0, 90}, straight, 0x0d, 16, 18, 0);
        cpFork("usable left from left/U-turn pair", 1, new int[]{-90, 180}, left, 0x0d, 14, 10, 0);
        cpFork("usable right from left/right arrows", 1, new int[]{-90, 90}, new int[]{90},
                1, 3, 0, 0);
        cpFork("two usable directions in a triple", 1, new int[]{0, -90, 90}, leftFork,
                5, 9, 12, 0);
        cpFork("all directions marked", 1, leftFork, leftFork, 0x05, 9, 12, 0);
        cpFork("absent direction highlight", 1, leftFork, null, 0x05, 9, 12, 0);
        cpFork("off route", 0, leftFork, straight, 0x0f, 9, 12, 0);
        cpFork("preferred straight and unmarked left", 2, leftFork, straight, 0x0e, 9, 12, 0);
        cpFork("preferred straight reversed", 2, new int[]{-90, 0}, straight, 0x0e, 9, 12, 0);
        cpFork("preferred left and unmarked straight", 2, leftFork, left, 0x09, 9, 12, 0);
        cpFork("preferred straight and unmarked right", 2, new int[]{0, 90}, straight, 0x0e, 16, 18, 0);
        cpFork("preferred left and unmarked U-turn", 2, new int[]{-90, 180}, left, 0x0e, 14, 10, 0);
        cpFork("preferred right and unmarked left", 2, new int[]{-90, 90}, new int[]{90}, 2, 3, 0, 0);
        int[] triple = {0, -90, 90};
        cpFork("one preferred direction in triple", 2, triple, straight, 2, 1, 0, 0);
        cpFork("two preferred directions in triple", 2, triple, leftFork, 0x0a, 9, 12, 0);
        cpFork("three preferred directions", 2, triple, triple, 0x2a, 0x2f, 0x31, 0x35);
        cpFork("preferred without direction highlight", 2, leftFork, null, 0x05, 9, 12, 0);
        cpFork("usable single", 1, straight, null, 1, 1, 0, 0);
        int[] fork = DanpungLane.cpLane(new int[]{1, 0, 0, 0}, leftFork, null, 1);
        int[] states = {fork[0]}, a = {fork[1]}, b = {fork[2]}, c = {0};
        byte[] frame = DanpungCpLaneSet.frame(1, states, a, b, c);
        c[0] = DanpungLane.ARROW_HIGHLIGHT;
        byte[] encoded = DanpungLane.encodeCp(frame, states, a, b, c);
        check("highlight in unused slot leaves usable fork neutral", encoded != null && encoded[3] == 5);
        states[0] = DanpungLane.cpLane(new int[]{1, 0, 0, 0}, leftFork, null, 2)[0];
        encoded = DanpungLane.encodeCp(frame, states, a, b, c);
        check("highlight in unused slot leaves preferred fork neutral", encoded != null && encoded[3] == 5);
    }

    private static void boundManeuverLanes() {
        DanpungCpLaneSet.resetForTest();
        DanpungCpTurn.resetForTest();
        FakeCluster cluster = new FakeCluster();
        LaneOwner owner = new LaneOwner();
        owner.Ak = cluster;
        owner.Al.put(1, new JvRoute());
        LinkedHashMap<Integer, JvManeuver> maneuvers = new LinkedHashMap<Integer, JvManeuver>();
        JvManeuver maneuver = new JvManeuver();
        maneuver.DM = 2;
        maneuver.DV = 4;
        maneuvers.put(0, maneuver);
        owner.Am.put(1, maneuvers);
        FakeMsg direct = new FakeMsg(new FakeGroup(new FakeItem(1, 1), new FakeItem(16, 4),
                new FakeItem(17, 6), new FakeItem(18, 1), new FakeItem(10, 50)));
        FakeMsg derived = routeMsg(1, 4, 6, 1);
        byte[] left = tlv(2, -90), right = tlv(2, 90);
        byte[] fork = new byte[left.length + right.length];
        System.arraycopy(left, 0, fork, 0, left.length);
        System.arraycopy(right, 0, fork, left.length, right.length);
        FakeGroup lanes = new FakeGroup(new FakeItem(1, new byte[]{4}), new FakeItem(2, fork));
        int[] st = new int[8], a = new int[8], b = new int[8], c = new int[8];
        check("CP unobserved 0x5202 link cannot provide a hint", DanpungCpTurn.laneHint(owner, direct) == null);
        LateMsg detail = new LateMsg(new LateItem(1, 5, 0), new LateItem(12, 5, 4));
        DanpungCpTurn.afterManeuver(owner, detail);
        // Prefetch before a route uses ACT_SEND; the same generation retains its first geometry.
        DanpungCpLaneSet.collect(lanes, st, a, b, c);
        DanpungCpLaneSet.route(owner, direct);
        check("CP direct matching lane hint reaches deferred send", cluster.laneFrames.size() == 1
                && cluster.laneFrames.get(0)[19] == 3);
        maneuver.DM = 1;
        DanpungCpLaneSet.route(owner, routeMsg(1, 4, 6, 0));
        DanpungCpLaneSet.route(owner, direct);
        check("CP generation fixes hint on re-display", cluster.laneFrames.size() == 3
                && cluster.laneFrames.get(2)[19] == 3);
        // Fresh ACT_APPLY hands its hint to the original DiPO frame writer alongside CP_INFO.
        check("CP new generation adopts changed maneuver", DanpungCpLaneSet.collect(lanes, st, a, b, c) == 1
                && (st[0] >>> DanpungLane.CP_HINT_SHIFT) == 7);
        DanpungCpLaneSet.route(owner, derived);
        check("CP missing direct item 10 excludes derived hints", DanpungCpLaneSet.collect(lanes, st, a, b, c) == 1
                && (st[0] >>> DanpungLane.CP_HINT_SHIFT) == 0);
        maneuver.DV = 5;
        DanpungCpLaneSet.route(owner, direct);
        check("CP mismatched linked lane excludes hint", DanpungCpLaneSet.collect(lanes, st, a, b, c) == 1
                && (st[0] >>> DanpungLane.CP_HINT_SHIFT) == 0);
        DanpungCpLaneSet.sessionEnd();
    }

    private enum NavigationMode { ENABLE, DISABLE, SAME }

    public static final class LateItem {
        private final int id, type;
        private final int[] ints;
        private long[] longs;
        private final String[] strings;
        LateItem(int id, int type, int... ints) {
            this.id = id; this.type = type; this.ints = ints; this.strings = null;
        }
        LateItem(int id, int type, String value) {
            this.id = id; this.type = type; this.ints = null; this.strings = value == null ? null : new String[]{value};
        }
        LateItem(int id, int type, long[] values) { this(id, type); this.longs = values; }
        public int getItemId() { return id; }
        public int getItemParamType() { return type; }
        public int[] getItemIntArray() { return ints; }
        public long[] getItemLongArray() { return longs; }
        public byte[] getItemByteArray() { return null; }
        public String[] getItemStringArray() { return strings; }
    }

    public static final class LateMsg {
        private final LateItem[] items;
        LateMsg(LateItem... items) { this.items = items; }
        public LateMsg getItemGroup() { return this; }
        public int getItemCnt() { return items.length; }
        public LateItem getObjItem(int i) { return items[i]; }
    }

    public static final class LateU {
        private final LinkedHashMap<Integer, Object> Al = new LinkedHashMap<Integer, Object>();
        private final LinkedHashMap<Integer, LinkedHashMap<Integer, Object>> Am =
                new LinkedHashMap<Integer, LinkedHashMap<Integer, Object>>();
        public Object Ak = new FakeCluster();
        int mHudType, mHudNext;
        String mHudRoad;
        int aCalls;
        Integer lastComp;
        Object lastRoute;
        boolean heldLockInA;

        // Mimics stock u.d(msg) behavior: populates Am[compId][idx] (when item 0 omitted, iterates Am.keySet()!)
        void stockD(LateMsg msg) {
            int[] idx = DanpungCpRoute.itemInts(msg, 1);
            if (idx == null || idx.length == 0) return;
            int[] ids = DanpungCpRoute.itemInts(msg, 0);
            if (ids != null && ids.length > 0) {
                for (int id : ids) {
                    Integer key = Integer.valueOf(id);
                    LinkedHashMap<Integer, Object> inner = Am.get(key);
                    if (inner == null) {
                        inner = new LinkedHashMap<Integer, Object>();
                        Am.put(key, inner);
                    }
                    inner.put(Integer.valueOf(idx[0]), new Maneuver());
                }
            } else {
                for (Integer key : Am.keySet()) {
                    LinkedHashMap<Integer, Object> inner = Am.get(key);
                    if (inner != null) inner.put(Integer.valueOf(idx[0]), new Maneuver());
                }
            }
        }

        @SuppressWarnings("unused")
        private void a(Integer compId, Object route) {
            heldLockInA = Thread.holdsLock(DanpungCpTurn.class);
            aCalls++;
            lastComp = compId;
            lastRoute = route;
        }
    }

    private static void junctionNameTests() {
        DanpungCpTurn.sessionCreated();
        LateU u = new LateU();
        LateItem comp = new LateItem(0,5,4), idx = new LateItem(1,8,7);
        final String road = "다음 도로";
        for (int kind = 0; kind <= 255; kind++) {
            String text = "  17번 출구 북쪽  ";
            dispatchManeuver(u, new LateMsg(comp,idx,new LateItem(2,10,text),new LateItem(3,8,kind)));
            Object m = u.Am.get(4).get(7);
            boolean use = kind == 8 || kind == 9 || kind == 22 || kind == 23 || (kind >= 51 && kind <= 53);
            check("cp.junction.type."+kind, (use ? "17번 출구 북쪽" : road)
                    .equals(DanpungCpTurn.junctionName(m,kind,text,road)));
            check("cp.junction.no-cross."+kind, road == DanpungCpTurn.junctionName(m,kind,text+"X",road)
                    && road == DanpungCpTurn.junctionName(m,kind+1,text,road));
        }
        LateItem type = new LateItem(3,8,8), name = new LateItem(2,10,"17번 출구");
        for (LateMsg msg : new LateMsg[]{new LateMsg(comp,idx,name), new LateMsg(comp,idx,type),
                new LateMsg(comp,idx,name,type,type), new LateMsg(comp,idx,name,type,name),
                new LateMsg(comp,idx,name,new LateItem(3,5,8)), new LateMsg(comp,idx,type,new LateItem(2,8,"17번 출구"))}) {
            dispatchManeuver(u,new LateMsg(comp,idx,type,name));
            Object m = u.Am.get(4).get(7);
            check("cp.junction.fresh", "17번 출구".equals(DanpungCpTurn.junctionName(m,8,"17번 출구",road)));
            DanpungCpTurn.afterManeuver(u,msg); // partial update of the same stock object
            check("cp.junction.no-reuse", road == DanpungCpTurn.junctionName(m,8,"17번 출구",road));
        }
        for (String text : new String[]{"", "  \u3000", "이전\n도로", "도로\ud83e", "\udc08왼쪽", "X\u202eY"}) {
            dispatchManeuver(u,new LateMsg(comp,idx,type,new LateItem(2,10,text)));
            check("cp.junction.invalid", road == DanpungCpTurn.junctionName(u.Am.get(4).get(7),8,text,road));
        }
        String prefix = "12345678901234567890123456789012345678";
        String utf16 = prefix + "\ud83d\udee3" + "2";
        dispatchManeuver(u,new LateMsg(comp,idx,type,new LateItem(2,10,utf16)));
        Object m = u.Am.get(4).get(7);
        check("cp.junction.bounded",prefix.equals(DanpungCpTurn.junctionName(m,8,utf16,road)));
        DanpungCpTurn.sessionCreated();
        check("cp.junction.reset",road == DanpungCpTurn.junctionName(m,8,utf16,road));
    }

    private static void dispatchManeuver(LateU u, LateMsg msg) {
        DanpungCpRoute.maneuver(msg);
        DanpungCpTurn.beforeManeuver(u, msg);
        u.stockD(msg);
        DanpungCpTurn.afterManeuver(u, msg);
    }

    static void lateManeuverDetailTests() {
        try {
            // 0. DanpungCpRoute.itemInts boundary checks
            LateMsg goodMsg = new LateMsg(new LateItem(0, 5, 1, 2), new LateItem(1, 5, 7));
            LateMsg badTypeMsg = new LateMsg(new LateItem(1, 10, 7));
            LateMsg emptyArrMsg = new LateMsg(new LateItem(1, 5));
            check("itemInts-valid-and-invalid",
                    Arrays.equals(DanpungCpRoute.itemInts(goodMsg, 0), new int[]{1, 2})
                    && Arrays.equals(DanpungCpRoute.itemInts(goodMsg, 1), new int[]{7})
                    && DanpungCpRoute.itemInts(goodMsg, 99) == null
                    && DanpungCpRoute.itemInts(badTypeMsg, 1) == null
                    && DanpungCpRoute.itemInts(emptyArrMsg, 1) == null
                    && DanpungCpRoute.itemInts(null, 0) == null);

            // 1. Explicit item 0: 0x5201 -> 0x5202 fires u.a once, lock-free, one-shot on duplicate
            DanpungCpTurn.resetForTest();
            LateU u1 = new LateU();
            Route r1 = new Route(); r1.aR = 1; r1.bd = new int[]{0};
            u1.Al.put(Integer.valueOf(1), r1);
            LateMsg rMsgStateOnly = new LateMsg(new LateItem(0, 5, 1), new LateItem(1, 8, 1));
            LateMsg rMsg1 = new LateMsg(new LateItem(0, 5, 1), new LateItem(1, 8, 1), new LateItem(10, 6, 350));
            DanpungCpTurn.routeUpdated(u1, rMsg1);
            LateMsg mMsg1 = new LateMsg(new LateItem(0, 5, 1), new LateItem(1, 5, 0));
            dispatchManeuver(u1, mMsg1);
            boolean firstOk = u1.aCalls == 1 && !u1.heldLockInA
                    && Integer.valueOf(1).equals(u1.lastComp) && u1.lastRoute == r1;
            dispatchManeuver(u1, mMsg1); // duplicate 0x5202 must be strict one-shot
            check("101-explicit-item0-oneshot-lockfree", firstOk && u1.aCalls == 1);

            // 2. Omitted item 0 with empty Am: beforeManeuver pre-seeds Am[1] so stock u.d populates it
            DanpungCpTurn.resetForTest();
            LateU u2 = new LateU();
            Route r2 = new Route(); r2.aR = 1; r2.bd = new int[]{3};
            u2.Al.put(Integer.valueOf(1), r2);
            DanpungCpTurn.routeUpdated(u2, new LateMsg(new LateItem(1, 8, 1), new LateItem(10, 6, 420)));
            LateMsg mMsg2 = new LateMsg(new LateItem(1, 5, 3)); // item 0 omitted
            dispatchManeuver(u2, mMsg2);
            check("101-omitted-item0-preseed-empty-Am",
                    u2.aCalls == 1 && !u2.heldLockInA
                    && Integer.valueOf(1).equals(u2.lastComp) && u2.lastRoute == r2
                    && u2.Am.get(Integer.valueOf(1)) != null
                    && u2.Am.get(Integer.valueOf(1)).get(Integer.valueOf(3)) != null);

            // 3. Non-current maneuver index ignored, then matching index still fires
            DanpungCpTurn.resetForTest();
            LateU u3 = new LateU();
            Route r3 = new Route(); r3.aR = 1; r3.bd = new int[]{0};
            u3.Al.put(Integer.valueOf(1), r3);
            DanpungCpTurn.routeUpdated(u3, rMsg1);
            dispatchManeuver(u3, new LateMsg(new LateItem(0, 5, 1), new LateItem(1, 5, 1)));
            boolean nonCurrentIgnored = u3.aCalls == 0;
            dispatchManeuver(u3, new LateMsg(new LateItem(0, 5, 1), new LateItem(1, 5, 0)));
            check("101-noncurrent-index-ignored-then-current-fires", nonCurrentIgnored && u3.aCalls == 1);

            // 4. Wrong component ID ignored
            DanpungCpTurn.resetForTest();
            LateU u4 = new LateU();
            Route r4 = new Route(); r4.aR = 1; r4.bd = new int[]{0};
            u4.Al.put(Integer.valueOf(1), r4);
            DanpungCpTurn.routeUpdated(u4, rMsg1);
            dispatchManeuver(u4, new LateMsg(new LateItem(0, 5, 2), new LateItem(1, 5, 0)));
            check("101-wrong-compId-ignored", u4.aCalls == 0);

            // 5. Post-stop (aR==0) & release() ignored
            DanpungCpTurn.resetForTest();
            LateU u5a = new LateU();
            Route r5a = new Route(); r5a.aR = 1; r5a.bd = new int[]{0};
            u5a.Al.put(Integer.valueOf(1), r5a);
            DanpungCpTurn.routeUpdated(u5a, rMsg1);
            r5a.aR = 0;
            dispatchManeuver(u5a, mMsg1);
            boolean ar0Ignored = u5a.aCalls == 0;

            DanpungCpTurn.resetForTest();
            LateU u5b = new LateU();
            Route r5b = new Route(); r5b.aR = 1; r5b.bd = new int[]{0};
            u5b.Al.put(Integer.valueOf(1), r5b);
            DanpungCpTurn.routeUpdated(u5b, rMsg1);
            DanpungCpTurn.release(u5b);
            dispatchManeuver(u5b, mMsg1);
            check("101-post-stop-aR0-and-release-ignored", ar0Ignored && u5b.aCalls == 0);

            // 6. Stale route, reset(), guidanceMode(DISABLE), sessionCreated(), expireRoute() ignored
            DanpungCpTurn.resetForTest();
            LateU u6a = new LateU();
            Route r6a = new Route(); r6a.aR = 1; r6a.bd = new int[]{0};
            u6a.Al.put(Integer.valueOf(1), r6a);
            DanpungCpTurn.routeUpdated(u6a, rMsg1);
            Route r6aNew = new Route(); r6aNew.aR = 1; r6aNew.bd = new int[]{0};
            u6a.Al.put(Integer.valueOf(1), r6aNew); // replaced object in Al
            dispatchManeuver(u6a, mMsg1);
            boolean staleRouteIgnored = u6a.aCalls == 0;

            DanpungCpTurn.resetForTest();
            LateU u6b = new LateU();
            Route r6b = new Route(); r6b.aR = 1; r6b.bd = new int[]{0};
            u6b.Al.put(Integer.valueOf(1), r6b);
            DanpungCpTurn.routeUpdated(u6b, rMsg1);
            DanpungCpTurn.reset(u6b);
            dispatchManeuver(u6b, mMsg1);
            boolean resetIgnored = u6b.aCalls == 0;

            DanpungCpTurn.resetForTest();
            LateU u6c = new LateU();
            Route r6c = new Route(); r6c.aR = 1; r6c.bd = new int[]{0};
            u6c.Al.put(Integer.valueOf(1), r6c);
            DanpungCpTurn.routeUpdated(u6c, rMsg1);
            DanpungCpTurn.guidanceMode(NavigationMode.DISABLE);
            DanpungCpTurn.guidanceMode(NavigationMode.ENABLE);
            dispatchManeuver(u6c, mMsg1);
            boolean disableIgnored = u6c.aCalls == 0;

            DanpungCpTurn.resetForTest();
            LateU u6d = new LateU();
            Route r6d = new Route(); r6d.aR = 1; r6d.bd = new int[]{0};
            u6d.Al.put(Integer.valueOf(1), r6d);
            DanpungCpTurn.routeUpdated(u6d, rMsg1);
            DanpungCpTurn.sessionCreated();
            dispatchManeuver(u6d, mMsg1);
            boolean sessionCreatedIgnored = u6d.aCalls == 0;

            DanpungCpTurn.resetForTest();
            DanpungMainOwner.resetForTest();
            LateU u6e = new LateU();
            Route r6e = new Route(); r6e.aR = 1; r6e.bd = new int[]{0};
            u6e.Al.put(Integer.valueOf(1), r6e);
            DanpungCpTurn.sent(u6e, Integer.valueOf(1), r6e, 67, null);
            Object receipt = DanpungCpTurn.routeReceipt(u6e);
            DanpungCpTurn.routeUpdated(u6e, rMsg1);
            boolean expired = receipt != null && DanpungCpTurn.expireRoute(u6e, receipt,
                    new java.util.concurrent.Callable<Boolean>() {
                        public Boolean call() { return Boolean.TRUE; }
                    });
            dispatchManeuver(u6e, mMsg1);
            boolean expireRouteIgnored = expired && u6e.aCalls == 0;

            check("101-stale-reset-disable-session-expire-ignored",
                    staleRouteIgnored && resetIgnored && disableIgnored
                    && sessionCreatedIgnored && expireRouteIgnored);

            // 7. Superseded bd[0] index ignored
            DanpungCpTurn.resetForTest();
            LateU u7 = new LateU();
            Route r7 = new Route(); r7.aR = 1; r7.bd = new int[]{0};
            u7.Al.put(Integer.valueOf(1), r7);
            DanpungCpTurn.routeUpdated(u7, rMsg1);
            r7.bd = new int[]{1}; // superseded before 0x5202(idx=0) arrives
            dispatchManeuver(u7, mMsg1);
            check("101-superseded-bd0-ignored", u7.aCalls == 0);

            // 8. Monotonic TTL boundary: <= 10,000 ms renders, 10,001 ms & backward clock drop, re-route refreshes atMs
            DanpungCpTurn.resetForTest();
            DanpungCpTurn.clockForTest = Long.valueOf(50000L);
            LateU u8a = new LateU();
            Route r8a = new Route(); r8a.aR = 1; r8a.bd = new int[]{0};
            u8a.Al.put(Integer.valueOf(1), r8a);
            DanpungCpTurn.routeUpdated(u8a, rMsg1);
            DanpungCpTurn.clockForTest = Long.valueOf(60000L); // exactly 10,000 ms -> valid
            dispatchManeuver(u8a, mMsg1);
            boolean atLimitOk = u8a.aCalls == 1;

            DanpungCpTurn.resetForTest();
            DanpungCpTurn.clockForTest = Long.valueOf(50000L);
            LateU u8b = new LateU();
            Route r8b = new Route(); r8b.aR = 1; r8b.bd = new int[]{0};
            u8b.Al.put(Integer.valueOf(1), r8b);
            DanpungCpTurn.routeUpdated(u8b, rMsg1);
            DanpungCpTurn.clockForTest = Long.valueOf(60001L); // 10,001 ms -> expired
            dispatchManeuver(u8b, mMsg1);
            boolean pastLimitDropped = u8b.aCalls == 0;

            DanpungCpTurn.resetForTest();
            DanpungCpTurn.clockForTest = Long.valueOf(50000L);
            LateU u8c = new LateU();
            Route r8c = new Route(); r8c.aR = 1; r8c.bd = new int[]{0};
            u8c.Al.put(Integer.valueOf(1), r8c);
            DanpungCpTurn.routeUpdated(u8c, rMsg1);
            DanpungCpTurn.clockForTest = Long.valueOf(49999L); // backward clock -> expired
            dispatchManeuver(u8c, mMsg1);
            boolean backwardDropped = u8c.aCalls == 0;

            DanpungCpTurn.resetForTest();
            DanpungCpTurn.clockForTest = Long.valueOf(50000L);
            LateU u8d = new LateU();
            Route r8d = new Route(); r8d.aR = 1; r8d.bd = new int[]{0};
            u8d.Al.put(Integer.valueOf(1), r8d);
            LateMsg rMsgDist0 = new LateMsg(new LateItem(0, 5, 1), new LateItem(1, 8, 1), new LateItem(10, 6, 350));
            LateMsg rMsgDist1 = new LateMsg(new LateItem(0, 5, 1), new LateItem(1, 8, 1), new LateItem(10, 6, 220));
            LateMsg rMsgPartial = new LateMsg(new LateItem(0, 5, 1), new LateItem(7, 6, 900));
            DanpungCpTurn.routeUpdated(u8d, rMsgDist0);
            DanpungCpTurn.clockForTest = Long.valueOf(65000L); // partial/state-only without Item 10 must NOT refresh atMs
            DanpungCpTurn.routeUpdated(u8d, rMsgPartial);
            DanpungCpTurn.routeUpdated(u8d, rMsgStateOnly);
            DanpungCpTurn.clockForTest = Long.valueOf(65100L);
            dispatchManeuver(u8d, mMsg1);
            boolean partialDidNotRefresh = u8d.aCalls == 0;
            u8d.Am.clear();
            DanpungCpTurn.clockForTest = Long.valueOf(65200L); // re-route reusing idx=0 WITH fresh Item 10 refreshes atMs
            DanpungCpTurn.routeUpdated(u8d, rMsgDist1);
            DanpungCpTurn.clockForTest = Long.valueOf(65500L);
            dispatchManeuver(u8d, mMsg1);
            // Fresh route with state-only (no Item 10) must NOT register a pending maneuver.
            DanpungCpTurn.resetForTest();
            LateU u8e = new LateU();
            Route r8e = new Route(); r8e.aR = 1; r8e.bd = new int[]{0};
            u8e.Al.put(Integer.valueOf(1), r8e);
            DanpungCpTurn.routeUpdated(u8e, rMsgStateOnly);
            dispatchManeuver(u8e, mMsg1);
            boolean stateOnlyFreshBlocked = u8e.aCalls == 0;
            boolean rerouteRefreshOk = partialDidNotRefresh && u8d.aCalls == 1 && stateOnlyFreshBlocked;

            check("101-pending-ttl-boundary-and-reroute-refresh",
                    atLimitOk && pastLimitDropped && backwardDropped && rerouteRefreshOk);

            for (boolean exactOnly : new boolean[]{false, true}) {
                DanpungCpTurn.resetForTest();
                LateU owner = new LateU();
                Route route = new Route();
                route.bd = new int[]{0};
                route.bb = "95";
                route.bc = 2;
                owner.Al.put(Integer.valueOf(1), route);
                LateItem unit = new LateItem(12, 8, 2);
                LateMsg pair = new LateMsg(new LateItem(11, 10, "95"), unit);
                DanpungCpTurn.routeUpdated(owner, exactOnly ? new LateMsg(new LateItem(10, 6, 95)) : pair);
                DanpungCpTurn.routeUpdated(owner, new LateMsg(unit));
                DanpungCpTurn.routeUpdated(owner, pair);
                dispatchManeuver(owner, mMsg1);
                check("same-distance-repeat-after-unit-only-exact-" + exactOnly, owner.aCalls == 1);
            }

            for (boolean priorPair : new boolean[]{false, true}) {
                DanpungCpTurn.resetForTest();
                LateU owner = new LateU();
                Route route = new Route();
                route.bd = new int[]{0};
                route.bb = "0.1";
                route.bc = 0;
                owner.Al.put(Integer.valueOf(1), route);
                LateMsg rounded = new LateMsg(new LateItem(11, 10, "0.1"), new LateItem(12, 8, 0));
                if (priorPair) DanpungCpTurn.routeUpdated(owner, rounded);
                DanpungCpTurn.routeUpdated(owner, new LateMsg(new LateItem(10, 6, 80)));
                DanpungCpTurn.routeUpdated(owner, rounded);
                DanpungCpTurn.routeUpdated(owner, rounded);
                dispatchManeuver(owner, mMsg1);
                check("rounded-km-repeat-after-exact-80-prior-pair-" + priorPair, owner.aCalls == 1);
            }
        } finally {
            DanpungCpTurn.resetForTest();
            DanpungMainOwner.resetForTest();
        }
    }

    static void laneOnlyPacketShape() {
        LateItem address = new LateItem(0, 5, 1), hide = new LateItem(18, 8, 0);
        check("lane-only-independent-scalars", DanpungCpRoute.isLaneOnlyUpdate(
                new LateMsg(address, new LateItem(16, 5, 1), new LateItem(17, 5, 3), hide), 1, false));
        for (int id = 16; id <= 18; id++) {
            LateItem field = new LateItem(id, 5, 1);
            check("lane-only-duplicate-" + id, !DanpungCpRoute.isLaneOnlyUpdate(new LateMsg(address, field, field), 1, true));
            check("lane-only-vector-" + id, !DanpungCpRoute.isLaneOnlyUpdate(
                    new LateMsg(address, new LateItem(id, 5, 1, 0)), 1, true));
        }
        for (int id : new int[]{5, 6, 15, 20}) {
            check("lane-only-unrelated-item-" + id, !DanpungCpRoute.isLaneOnlyUpdate(
                    new LateMsg(address, hide, new LateItem(id, 5, 1)), 1, false));
        }
        check("lane-only-null-entry", !DanpungCpRoute.isLaneOnlyUpdate(new LateMsg(address, null, hide), 1, false));
        check("lane-only-duplicate-address-entries", !DanpungCpRoute.isLaneOnlyUpdate(new LateMsg(address, hide, address), 1, false));
        check("lane-only-duplicate-destinations", !DanpungCpRoute.isLaneOnlyUpdate(
                new LateMsg(new LateItem(0, 5, 1, 1), hide), -1, true));
        LateMsg multi = new LateMsg(new LateItem(0, 5, 1, 2), hide);
        check("lane-only-distinct-multiple-destinations", DanpungCpRoute.isLaneOnlyUpdate(multi, -1, false)
                && !DanpungCpRoute.isLaneOnlyUpdate(multi, 1, false));
        check("lane-only-unaddressed-opt-in", DanpungCpRoute.isLaneOnlyUpdate(new LateMsg(hide), 1, true)
                && !DanpungCpRoute.isLaneOnlyUpdate(new LateMsg(hide), 1, false));
    }

    static void auxiliaryRouteItemsAndMixedLanes() {
        LateItem address = new LateItem(0, 5, 1);
        for (int id : new int[]{5, 6}) {
            for (int type : new int[]{3, 7}) {
                check("aux-long-" + id + "-" + type, DanpungCpRoute.routeSignal(
                        new LateMsg(address, new LateItem(id, type, new long[]{3000000000L})), 1) == 1);
            }
            check("aux-long-limit-" + id, DanpungCpRoute.routeSignal(
                    new LateMsg(address, new LateItem(id, 3, new long[257])), 1) == -1);
        }
        for (int id : new int[]{15, 20}) {
            check("aux-boolean-" + id, DanpungCpRoute.routeSignal(new LateMsg(address, new LateItem(id, 9, 1)), 1) == 1);
            check("aux-boolean-bound-" + id, DanpungCpRoute.routeSignal(new LateMsg(address, new LateItem(id, 9, 0, 2)), 1) == -1);
            LateMsg piggy = new LateMsg(address, new LateItem(18, 8, 1), new LateItem(id, 5, 1));
            check("aux-wrong-type-" + id, DanpungCpRoute.routeSignal(piggy, 1) == -1
                    && !DanpungCpRoute.isLaneOnlyUpdate(piggy, 1, false));
        }

        int missing = Integer.MIN_VALUE;
        LateItem[] fields = {new LateItem(1, 8, 1), new LateItem(16, 5, 1), new LateItem(17, 5, 2),
                new LateItem(18, 8, 0), new LateItem(13, 5, 7, 8)};
        check("mixed-lane-valid", Arrays.equals(DanpungCpLaneSet.readRoute(new LateMsg(fields)), new int[]{1, 1, 2, 0, 7}));
        for (int i = 0; i < fields.length; i++) {
            int[] expected = i == 0 ? new int[]{missing, 1, 2, 0, 7} : i == 4 ? new int[]{1, 1, 2, 0, missing}
                    : new int[]{1, missing, missing, missing, 7};
            LateItem[] duplicate = Arrays.copyOf(fields, fields.length + 1);
            duplicate[fields.length] = fields[i];
            check("mixed-duplicate-" + fields[i].id, Arrays.equals(DanpungCpLaneSet.readRoute(new LateMsg(duplicate)), expected));
            LateItem[] malformed = fields.clone();
            malformed[i] = new LateItem(fields[i].id, fields[i].type, 1, i == 4 ? 65536 : 0);
            check("mixed-array-" + fields[i].id, Arrays.equals(DanpungCpLaneSet.readRoute(new LateMsg(malformed)), expected));
        }
    }

    static void checkRounding(int exact, String display, int unit, boolean coarse, boolean rounded) {
        String label = "rounding-" + exact + "-" + display + "-unit-" + unit;
        check(label + "-format", DanpungCpRoute.isCoarseUnitFormat(display, unit) == coarse);
        check(label + "-distance", DanpungCpRoute.isCoarseRoundedDisplay(exact, display, unit) == rounded);
    }

    static void checkStepdown(int start, String first, int firstUnit, int exact, String next, int nextUnit, boolean accepted) {
        DanpungCpTurn.resetForTest();
        LateU owner = new LateU();
        Route route = new Route();
        route.bd = new int[]{0};
        route.bb = first;
        route.bc = firstUnit;
        owner.Al.put(Integer.valueOf(1), route);
        DanpungCpTurn.routeUpdated(owner, new LateMsg(new LateItem(10, 6, start),
                new LateItem(11, 10, first), new LateItem(12, 8, firstUnit)));
        DanpungCpTurn.routeUpdated(owner, new LateMsg(new LateItem(10, 6, exact)));
        route.bb = next;
        route.bc = nextUnit;
        DanpungCpTurn.routeUpdated(owner, new LateMsg(new LateItem(11, 10, next), new LateItem(12, 8, nextUnit)));
        dispatchManeuver(owner, new LateMsg(new LateItem(0, 5, 1), new LateItem(1, 5, 0)));
        check("stepdown-" + start + "-" + exact + "-" + next, owner.aCalls == (accepted ? 1 : 0));
        DanpungCpTurn.resetForTest();
    }

    static void coarseDisplayHistory() {
        checkRounding(80, "0.1", 0, true, true);
        checkRounding(280, "0.3", 0, true, true);
        checkRounding(160, "0.1", 1, true, true);
        checkRounding(400, "0.25", 1, true, true);
        checkRounding(1207, "\t.75 ", 1, true, true);
        checkRounding(1207, "0.750", 1, false, false);
        checkRounding(1207, "0.75", 0, false, false);
        checkRounding(1000, "1.", 0, true, true);
        checkRounding(15, "0", 2, false, false);
        checkRounding(0, "0", 0, true, false);
        for (String raw : new String[]{"0", ".000000000000001", " 0.00000000000001\n",
                "9999999999999999", "9007199254740993", "000000000000.110", "99999.999"}) {
            check("numeric-display-bits-" + raw, Double.doubleToLongBits(DanpungCpRoute.parseNonNegativeDouble(raw))
                    == Double.doubleToLongBits(Double.parseDouble(raw)));
        }
        for (String raw : new String[]{null, ".", "", "  ", "0xFF", "+1", ".0.", "1e0", "-0",
                "1,2", "\u00a00.25", "9\u00001", "\u0661", "00000000000000001", "0.000000000000001"}) {
            check("numeric-display-reject-" + raw, DanpungCpRoute.decimal(raw) == -1
                    && DanpungCpRoute.displayFacts(0, DanpungCpRoute.decimal(raw), 0)
                         == (DanpungCpRoute.OVER | DanpungCpRoute.INVALID));
        }
        for (String fine : new String[]{"0.097", "0.115", "0.10"}) checkRounding(95, fine, 0, false, false);
        checkRounding(95, "0.061", 1, false, false);
        checkRounding(95, "95", 2, false, false);
        checkRounding(80, "1", 0, true, false);
        checkRounding(880, "1", 0, true, true);
        checkRounding(879, "1", 0, true, false);
        checkRounding(390, "0.25", 1, true, true);
        checkRounding(1195, "0.75", 1, true, true);
        checkRounding(320, "0.25", 1, true, false);
        checkRounding(95, "0.06", 1, false, false);
        checkRounding(795, "0.50", 1, false, false);
        checkStepdown(95, "95", 2, 80, "90", 2, false);
        checkStepdown(95, "95", 2, 70, "0.1", 0, false);
        checkStepdown(200, "0.2", 0, 80, "0.1", 0, true);
        checkStepdown(95, "95", 2, 280, "0.3", 0, true);
        checkStepdown(95, "95", 2, 98, "0.1", 0, false);
        checkStepdown(80, "0.1", 0, 154, "0.2", 0, true);
        checkStepdown(80, "0.1", 0, 140, "0.1", 1, true);
        checkStepdown(60, "0.1", 0, 80, "90", 2, false);
        checkStepdown(80, "0.1", 0, 80, "90", 2, false);
    }

    private static void updateLeg(LateU owner, LateMsg detail, int leg, boolean inPlace) {
        updateDetail(owner, detail, 2, leg, inPlace);
    }

    private static void updateDetail(LateU owner, LateMsg detail, int type, int leg, boolean inPlace) {
        DanpungCpTurn.beforeManeuver(owner, detail);
        if (!inPlace) owner.stockD(detail);
        Maneuver maneuver = (Maneuver) owner.Am.get(1).get(7);
        maneuver.DM = type;
        if (leg > 0) {
            maneuver.DO = leg;
            DanpungCpStandard.rawLeg(maneuver, leg);
        }
        DanpungCpTurn.afterManeuver(owner, detail);
    }

    static void checkDetailHistory(int start, int leg, boolean inPlace, int exactMeters, int secondLeg,
                                   String nextKm, boolean accepted) {
        DanpungCpTurn.resetForTest();
        DanpungCpStandard.resetForTest();
        LateU owner = new LateU();
        Route route = new Route();
        owner.Al.put(1, route);
        LateMsg detail = new LateMsg(new LateItem(0, 5, 1), new LateItem(1, 5, 7));
        owner.stockD(detail);
        Maneuver maneuver = (Maneuver) owner.Am.get(1).get(7);
        maneuver.DM = 2;
        maneuver.DO = start;
        DanpungCpStandard.rawLeg(maneuver, start);
        boolean midLeg = start == 200;
        route.bb = midLeg ? "0.2" : Integer.toString(start);
        route.bc = midLeg ? 0 : 2;
        DanpungCpTurn.routeUpdated(owner, new LateMsg(new LateItem(10, 6, start),
                new LateItem(11, 10, route.bb), new LateItem(12, 8, route.bc)));
        if (midLeg) {
            route.bb = "90";
            route.bc = 2;
            DanpungCpTurn.routeUpdated(owner, new LateMsg(new LateItem(11, 10, "90"), new LateItem(12, 8, 2)));
        }
        updateLeg(owner, detail, leg, inPlace);
        if (exactMeters >= 0) DanpungCpTurn.routeUpdated(owner, new LateMsg(new LateItem(10, 6, exactMeters)));
        if (secondLeg >= 0) updateLeg(owner, detail, secondLeg, inPlace);
        route.bb = nextKm;
        route.bc = 0;
        DanpungCpTurn.routeUpdated(owner, new LateMsg(new LateItem(11, 10, nextKm), new LateItem(12, 8, 0)));
        // A list-only packet can replay only the last accepted distance when its detail returns.
        owner.Am.get(1).remove(7);
        DanpungCpTurn.routeUpdated(owner, new LateMsg(new LateItem(13, 5, 7)));
        dispatchManeuver(owner, detail);
        check("detail-history-" + start + "-" + leg + "-in-place-" + inPlace
                + "-exact-" + exactMeters + "-second-leg-" + secondLeg, owner.aCalls == (accepted ? 1 : 0));
        DanpungCpTurn.resetForTest();
    }

    private static void sendDistance(LateU owner, Route route, int meters, String display, int unit) {
        route.bb = display;
        route.bc = unit;
        LateItem value = new LateItem(11, 10, display), units = new LateItem(12, 8, unit);
        DanpungCpTurn.routeUpdated(owner, meters >= 0 ? new LateMsg(new LateItem(10, 6, meters), value, units)
                : new LateMsg(value, units));
    }

    private static void checkCompanionOrder(int oldLeg, boolean detailFirst, boolean delayedLeft) {
        DanpungCpTurn.resetForTest();
        DanpungCpStandard.resetForTest();
        LateU owner = new LateU();
        Route route = new Route();
        owner.Al.put(1, route);
        LateMsg detail = new LateMsg(new LateItem(0, 5, 1), new LateItem(1, 5, 7));
        updateDetail(owner, detail, 2, oldLeg, false);
        if (oldLeg != 0) {
            sendDistance(owner, route, oldLeg, Integer.toString(oldLeg), 2);
            if (oldLeg == 500) sendDistance(owner, route, -1, "60", 2);
        }
        if (detailFirst) updateDetail(owner, detail, 2, 200, false);
        sendDistance(owner, route, 200, "0.2", 0);
        if (oldLeg != 0 && !detailFirst && !delayedLeft) updateDetail(owner, detail, 2, 200, false);
        sendDistance(owner, route, -1, "90", 2);
        if (delayedLeft) updateDetail(owner, detail, 1, 200, false);
        if (oldLeg == 0) updateDetail(owner, detail, 2, 199, false);
        boolean newLongerTurn = oldLeg == 500;
        if (newLongerTurn) updateDetail(owner, detail, 2, 280, false);
        sendDistance(owner, route, -1, newLongerTurn ? "0.3" : "0.2", 0);
        owner.Am.get(1).remove(7);
        DanpungCpTurn.routeUpdated(owner, new LateMsg(new LateItem(13, 5, 7)));
        dispatchManeuver(owner, detail);
        check("reroute-old-leg-" + oldLeg + "-detail-first-" + detailFirst + "-delayed-left-" + delayedLeft,
                owner.aCalls == (newLongerTurn ? 1 : 0));
        DanpungCpTurn.resetForTest();
    }

    static void maneuverStampAndProgress() {
        Fixture f = new Fixture(2, 0, 0);
        Object other = new Object(), ticket = new Object(), otherTicket = new Object();
        DanpungCpStandard.recordManeuverStamp(f.maneuver, ticket);
        DanpungCpStandard.recordManeuverStamp(other, otherTicket);
        f.angle(30);
        check("maneuver-stamps-are-per-object-and-survive-unstamped-fields",
                DanpungCpStandard.maneuverStamp(f.maneuver) == ticket && DanpungCpStandard.maneuverStamp(other) == otherTicket);
        DanpungCpStandard.clearOwnerProgress(f.owner);
        check("owner-reset-retains-live-oem-maneuver-stamps", DanpungCpStandard.maneuverStamp(f.maneuver) == ticket
                && DanpungCpStandard.maneuverStamp(other) == otherTicket);
        DanpungCpStandard.clearAllProgress();
        check("session-reset-removes-maneuver-stamps", DanpungCpStandard.maneuverStamp(other) == null);
        check("display-meters-unit-and-range", DanpungCpRoute.displayMeters("0.125", 0) == 125.0
                && DanpungCpRoute.displayMeters("99999999", 2) == 99999999.0
                && DanpungCpRoute.displayMeters("100000", 0) < 0 && DanpungCpRoute.displayMeters("1e2", 2) < 0
                && DanpungCpRoute.displayMeters("0", 5) < 0);
        check("verified-bound-allows-approach-and-rounding",
                !DanpungCpRoute.exceedsVerifiedUpperBound(120, "20", 2)
                && !DanpungCpRoute.exceedsVerifiedUpperBound(20, "35", 2)
                && DanpungCpRoute.exceedsVerifiedUpperBound(20, "36", 2)
                && DanpungCpRoute.exceedsVerifiedUpperBound(45, "0.9", 0)
                && DanpungCpRoute.exceedsVerifiedUpperBound(20, "bad", 0));
        check("no-progress-has-no-trip-bound", !DanpungCpStandard.isStampIncompatibleWithProgress(f.route, 120, null, -1));
        DanpungCpStandard.rawTrip(f.route, 50);
        check("trip-bounds-exact-and-rounded-distance", DanpungCpStandard.isStampIncompatibleWithProgress(f.route, 51, null, -1)
                && !DanpungCpStandard.isStampIncompatibleWithProgress(f.route, 50, null, -1)
                && DanpungCpStandard.isStampIncompatibleWithProgress(f.route, -1, "66", 2)
                && !DanpungCpStandard.isStampIncompatibleWithProgress(f.route, -1, "65", 2));
    }

    static void maneuverStampCapacity() {
        DanpungCpTurn.sessionCreated();
        Object scope = DanpungCpTurn.currentGuidanceScope();
        Object token = new Object();
        Object[] retained = new Object[4097];
        for (int i = 0; i < retained.length - 1; i++) {
            retained[i] = new Object();
            DanpungCpStandard.recordManeuverStamp(retained[i], token);
        }
        check("4096-live-details-fit-without-overflow", !DanpungCpStandard.isManeuverStampOverflowed(scope)
                && DanpungCpStandard.maneuverStamp(retained[0]) == token);
        retained[4096] = new Object();
        DanpungCpStandard.recordManeuverStamp(retained[4096], token);
        int missing = 0;
        for (Object detail : retained) if (DanpungCpStandard.maneuverStamp(detail) == null) missing++;
        check("live-keys-remain-bounded-and-scope-records-eviction",
                missing == 1 && DanpungCpStandard.isManeuverStampOverflowed(scope)
                && !DanpungCpStandard.isManeuverStampOverflowed(new Object()));
        DanpungCpTurn.sessionCreated();
        check("new-session-resets-eviction", !DanpungCpStandard.isManeuverStampOverflowed(scope)
                && DanpungCpStandard.maneuverStamp(retained[4096]) == null);
    }

    // Simulate the cached D.off state changing while an existing turn is live.
    static void disableNativeDuringTurn() {
        HoldRig h = new HoldRig();
        h.detail(0, 2, 350);
        h.route(0, 1990, 350, 1);
        h.show();
        check("native-reuse-baseline", DanpungCpTurn.format(h.owner, 1, h.route, 70) != null);
        try {
            Class<?> policy = kr.danpung.usbexisting.WirelessPolicy.class;
            java.lang.reflect.Field ready = policy.getDeclaredField("ready");
            java.lang.reflect.Field checked = policy.getDeclaredField("checkedAt");
            ready.setAccessible(true);
            checked.setAccessible(true);
            try {
                checked.setLong(null, System.nanoTime());
                ready.setBoolean(null, false);
                check("native-off-keeps-oem", DanpungCpTurn.projection(h.owner, 1, h.route, 70) == 70);
                check("native-off-no-geometry", DanpungCpTurn.format(h.owner, 1, h.route, 70) == null);
                check("native-off-cannot-approve-any-display",
                        DanpungCpRoute.displayFacts(400, DanpungCpRoute.decimal("0.25"), 1)
                                == (DanpungCpRoute.OVER | DanpungCpRoute.INVALID));
            } finally {
                checked.setLong(null, 0L);
            }
            check("native-back-needs-new-geometry", DanpungCpTurn.projection(h.owner, 1, h.route, 0) == 67);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
        } finally {
            DanpungCpTurn.resetForTest();
        }
    }

    public static void main(String[] args) {
        if (args.length == 1 && "--aa-side".equals(args[0])) {
            aaSplitScreenTests();
            aaSideCasperAndWideTests();
            HostVenueTest.main(new String[0]);
            System.out.println("AA display passed=" + passed + " failed=" + failed);
            if (failed != 0) throw new AssertionError("AA display failures=" + failed);
            return;
        }
        if (args.length == 1 && "--cp39".equals(args[0])) {
            cp39TripFloorQuantizationTests();
            System.out.println("cp39 passed=" + passed + " failed=" + failed);
            if (failed != 0) throw new AssertionError("cp39 failures=" + failed);
            return;
        }
        junctionNameTests();
        disableNativeDuringTurn();
        maneuverStampCapacity();
        maneuverStampAndProgress();
        coarseDisplayHistory();
        checkDetailHistory(80, 79, false, 79, -1, "0.1", false);
        checkDetailHistory(200, 200, false, -1, -1, "0.2", false);
        checkDetailHistory(95, 280, true, -1, -1, "0.3", true);
        for (boolean inPlace : new boolean[]{false, true}) {
            for (int leg : new int[]{199, 201}) {
                checkDetailHistory(200, leg, inPlace, -1, -1, "0.2", false);
                checkDetailHistory(200, leg, inPlace, 80, -1, "0.1", false);
            }
            checkDetailHistory(200, 185, inPlace, 80, 201, "0.1", false);
        }
        laneOnlyPacketShape();
        for (boolean detailFirst : new boolean[]{false, true}) {
            checkCompanionOrder(95, detailFirst, false);
            checkCompanionOrder(500, detailFirst, false);
        }
        checkCompanionOrder(95, false, true);
        checkCompanionOrder(0, false, false);
        auxiliaryRouteItemsAndMixedLanes();
        DanpungCpTurn.sessionCreated();
        DanpungCpTurn.guidanceMode(NavigationMode.DISABLE);
        DanpungCpTurn.guidanceMode(NavigationMode.SAME);
        check("late CP route while disabled", !DanpungCpTurn.guidanceAllowed());
        DanpungCpTurn.guidanceMode(NavigationMode.ENABLE);
        check("first route after CP enable", DanpungCpTurn.guidanceAllowed());
        usableLaneColors();
        boundManeuverLanes();
        missingCpRouteDistance();
        cpTripRebound();
        arWindow();
        window(500); 
        namedSemantics();exactAngles();rawDistanceBoundaries();longDistanceKm();destinationAndRoundabout();zeroIconAndFailures();zeroIconIntegration();
        reviewLaneAndJunctionFixes();
        cycle1LaneAndJunctionFixes();
        cycle2Angle5Fixes();
        if (args.length == 0 || !"--cp-only".equals(args[0])) {
            aaSplitScreenTests();
            aaSideCasperAndWideTests();
        }
        cpLaneDistanceOffAndInvalidateTests();
        lateManeuverDetailTests();
        cpDerivedTurnAndStage15Tests();
        cpTripJumpTurnHoldTests();
        cpDistanceTransitions();
        cp39TripFloorQuantizationTests();
        stockClusterRestoreTests();
        laneLogRecovery();
        System.out.println("HostCpStandardTest passed="+passed+" failed="+failed);
        if(failed!=0)throw new AssertionError("CP standard failures="+failed);
    }

    private static void laneLogRecovery() {
        String savedRoot = DanpungLane.root;
        Integer savedLog = android.os.SystemProperties.P.get(DanpungLog.KEY);
        try {
            Path root = Files.createTempDirectory("danpung-lane-log-test");
            try {
                for (int enabled : new int[] {0, 1}) {
                    android.os.SystemProperties.P.put(DanpungLog.KEY, enabled);
                    DanpungLog.reset();
                    String message = "logger-writer-lock-test-" + enabled;
                    Thread logcat = new Thread(() -> DanpungLog.i("DanpungTest", message));
                    synchronized (DanpungLog.WRITER) {
                        logcat.start();
                        logcat.join(2000);
                        check("logcat-does-not-need-file-lock-" + enabled, !logcat.isAlive());
                    }
                    logcat.join();
                    check("logcat-respects-log-switch-" + enabled,
                            android.util.Log.LINES.contains("I/DanpungTest: " + message) == (enabled == 1));
                }

                Path files = Files.createDirectories(root.resolve(DanpungLane.packageFor("aa") + "/files"));
                Path proc = Files.createDirectory(root.resolve("proc"));
                Files.createDirectory(proc.resolve("23"));
                String[] ackNames = {"21", "21.tmp", "22", "23", "bad"};
                for (String ackName : ackNames) {
                    Path ack = Files.createFile(files.resolve("danpung-log-ack." + ackName));
                    Files.setLastModifiedTime(ack, FileTime.fromMillis(System.currentTimeMillis() - 120_000));
                }
                Path fresh = Files.createFile(files.resolve("danpung-log-ack.24"));
                DanpungLog.pruneAcks(files.toFile(), proc.toFile(), "22");
                for (String ackName : ackNames) {
                    check("prune-only-dead-stale-ack-" + ackName,
                            Files.exists(files.resolve("danpung-log-ack." + ackName)) == !ackName.startsWith("21"));
                }
                check("keep-recent-ack", Files.exists(fresh));

                DanpungLane.root = root.toString() + java.io.File.separator;
                java.lang.reflect.Field writeFault = DanpungLog.class.getDeclaredField("writeFault");
                writeFault.setAccessible(true);
                Path active = Files.createDirectory(files.resolve(DanpungLog.fileName()));
                DanpungLane.capture("aa", "write-fault", 0, null);
                check("lane-append-failure-sets-write-fault", writeFault.getBoolean(null));
                Files.delete(active);
                DanpungLane.capture("aa", "write-recovered", 0, null);
                check("lane-append-recovery-clears-write-fault", Files.isRegularFile(active)
                        && !writeFault.getBoolean(null));

                Path rotated = Files.createDirectory(active.resolveSibling(active.getFileName() + ".1"));
                Path obstacle = Files.createFile(rotated.resolve("obstacle"));
                byte[] retained = new byte[(int) DanpungLane.GENERATION_BYTES];
                Arrays.fill(retained, (byte) 'x');
                Files.write(active, retained);
                DanpungLane.capture("aa", "rotation-blocked", 0, null);
                byte[] fallback = Files.readAllBytes(active);
                check("lane-rotation-fallback-keeps-and-appends-records",
                        fallback.length > retained.length
                        && Arrays.equals(retained, Arrays.copyOf(fallback, retained.length))
                        && new String(fallback, "UTF-8").contains("caller=rotation-blocked")
                        && Files.isRegularFile(obstacle));
                Files.write(active, Arrays.copyOf(fallback, 2 * retained.length));
                DanpungLane.capture("aa", "rotation-budget", 0, null);
                check("lane-rotation-fallback-stays-bounded-with-logcat", Files.size(active) == 2 * retained.length
                        && android.util.Log.LINES.stream().anyMatch(line -> line.contains("caller=rotation-budget")));
                byte[] bounded = Files.readAllBytes(active);
                Files.delete(obstacle);
                Files.delete(rotated);
                DanpungLane.capture("aa", "rotation-recovered", 0, null);
                String current = new String(Files.readAllBytes(active), "UTF-8");
                String boot = Files.exists(Paths.get("/proc/sys/kernel/random/boot_id")) ? " boot=[0-9a-f]{8}" : "";
                check("lane-header-ties-the-file-to-a-boot-not-a-release", Pattern.compile(
                        "(?m)^\\S+ \\S+ t=\\d+ up=\\d+ session pid=\\d+ uid=\\d+ src=aa" + boot + "$").matcher(current).find());
                check("lane-rotation-retries-and-recovers", current.contains(" session pid=")
                        && current.contains("caller=rotation-recovered")
                        && Arrays.equals(bounded, Files.readAllBytes(rotated)));
            } finally {
                try (Stream<Path> entries = Files.walk(root)) {
                    for (Path entry : (Iterable<Path>) entries.sorted(Comparator.reverseOrder())::iterator) {
                        Files.delete(entry);
                    }
                }
            }
        } catch (Exception failure) {
            throw new AssertionError("lane log recovery fixture", failure);
        } finally {
            DanpungLane.root = savedRoot;
            if (savedLog == null) android.os.SystemProperties.P.remove(DanpungLog.KEY);
            else android.os.SystemProperties.P.put(DanpungLog.KEY, savedLog);
            DanpungLog.reset();
        }
    }

    static void cpDerivedTurnAndStage15Tests() {
        long savedT = android.os.SystemClock.T;
        try {
            // 1. DanpungCpRoute.hasFreshDisplayDistance & hasExplicitArrivedState
            LateMsg dispOk = new LateMsg(new LateItem(0, 5, 5), new LateItem(11, 10, "0.3"));
            LateMsg dispZero = new LateMsg(new LateItem(0, 5, 5), new LateItem(11, 10, "0"));
            LateMsg dispEmpty = new LateMsg(new LateItem(0, 5, 5), new LateItem(11, 10, ""));
            LateMsg dispNeg = new LateMsg(new LateItem(0, 5, 5), new LateItem(11, 10, "-0.5"));
            LateMsg dispNan = new LateMsg(new LateItem(0, 5, 5), new LateItem(11, 10, "NaN"));
            LateMsg dispInf = new LateMsg(new LateItem(0, 5, 5), new LateItem(11, 10, "Infinity"));
            LateMsg dispBadStr = new LateMsg(new LateItem(0, 5, 5), new LateItem(11, 10, "abc"));
            LateMsg dispWrongType = new LateMsg(new LateItem(0, 5, 5), new LateItem(11, 6, 300));
            LateMsg dispDup = new LateMsg(new LateItem(11, 10, "0.3"), new LateItem(11, 10, "0.3"));
            LateMsg noDisp = new LateMsg(new LateItem(0, 5, 5), new LateItem(7, 6, 500));
            check("r4-fresh-display-distance-contract",
                    DanpungCpRoute.hasFreshDisplayDistance(dispOk, "0.3")
                    && DanpungCpRoute.hasFreshDisplayDistance(dispOk, null)
                    && !DanpungCpRoute.hasFreshDisplayDistance(dispOk, "0.5")
                    && !DanpungCpRoute.hasFreshDisplayDistance(dispOk, "")
                    && DanpungCpRoute.hasFreshDisplayDistance(dispZero, "0")
                    && !DanpungCpRoute.hasFreshDisplayDistance(dispEmpty, "")
                    && !DanpungCpRoute.hasFreshDisplayDistance(dispNeg, "-0.5")
                    && !DanpungCpRoute.hasFreshDisplayDistance(dispNan, "NaN")
                    && !DanpungCpRoute.hasFreshDisplayDistance(dispInf, "Infinity")
                    && !DanpungCpRoute.hasFreshDisplayDistance(dispBadStr, "abc")
                    && !DanpungCpRoute.hasFreshDisplayDistance(dispWrongType, null)
                    && !DanpungCpRoute.hasFreshDisplayDistance(dispDup, "0.3")
                    && !DanpungCpRoute.hasFreshDisplayDistance(noDisp, "0.3")
                    && !DanpungCpRoute.hasFreshDisplayDistance(null, "0.3"));

            LateMsg arrOk = new LateMsg(new LateItem(0, 5, 5), new LateItem(1, 8, 2));
            LateMsg arrActive = new LateMsg(new LateItem(0, 5, 5), new LateItem(1, 8, 1));
            LateMsg arrMulti = new LateMsg(new LateItem(0, 5, 5), new LateItem(1, 8, 2, 2));
            LateMsg arrBadType = new LateMsg(new LateItem(0, 5, 5), new LateItem(1, 5, 2));
            LateMsg arrDup = new LateMsg(new LateItem(1, 8, 2), new LateItem(1, 8, 2));
            check("r4-explicit-arrived-state-contract",
                    DanpungCpRoute.hasExplicitArrivedState(arrOk)
                    && !DanpungCpRoute.hasExplicitArrivedState(arrActive)
                    && !DanpungCpRoute.hasExplicitArrivedState(arrMulti)
                    && !DanpungCpRoute.hasExplicitArrivedState(arrBadType)
                    && !DanpungCpRoute.hasExplicitArrivedState(arrDup)
                    && !DanpungCpRoute.hasExplicitArrivedState(noDisp)
                    && !DanpungCpRoute.hasExplicitArrivedState(null));

            // 2. resolveDistanceForTurn one-shot handoff, clearTurnHandoff, (owner, scope, token) isolation
            DanpungCpStandard.resetForTest();
            DanpungCpTurn.resetForTest();
            android.os.SystemClock.T = 20000L;
            Fixture f = new Fixture(2, 0, 0);
            f.route.bb = "";
            f.route.bd = new int[]{0};
            f.owner.Am.get(1).clear();
            f.maneuver.DK = 0; f.maneuver.DO = 49; f.maneuver.DP = "49"; f.maneuver.DQ = 2;
            f.owner.Am.get(1).put(0, f.maneuver);
            DanpungCpStandard.rawLeg(f.maneuver, 49);
            DanpungCpStandard.rawTrip(f.route, f.route.aX = 3100);
            Object scope1 = DanpungCpTurn.currentGuidanceScope(), scope2 = new Object();
            Object tok1 = new Object(), tok2 = new Object();
            int resolved = DanpungCpStandard.resolveDistanceForTurn(f.owner, Integer.valueOf(1), f.route, scope1, tok1);
            boolean verifiedOk = DanpungCpStandard.hasVerifiedDerivedDistance(f.owner, f.route, scope1, tok1)
                    && !DanpungCpStandard.hasVerifiedDerivedDistance(f.owner, f.route, scope2, tok1)
                    && !DanpungCpStandard.hasVerifiedDerivedDistance(f.owner, f.route, scope1, tok2)
                    && !DanpungCpStandard.hasVerifiedDerivedDistance(new Owner(), f.route, scope1, tok1)
                    && DanpungCpStandard.exactMeters(f.route) == -1;
            // Even if clock jumps > LEG_JOIN_MS before prepareDistance(), one-shot handoff returns 49 without double-mutating
            android.os.SystemClock.T += 6000L;
            int consumed = DanpungCpStandard.prepareDistance(f.owner, Integer.valueOf(1), f.route);
            // Second prepareDistance() is fresh (not re-using consumed handoff); trip updates to 3095 -> 44m
            f.route.aX = 3095; DanpungCpStandard.rawTrip(f.route, 3095);
            int secondFresh = DanpungCpStandard.prepareDistance(f.owner, Integer.valueOf(1), f.route);
            // clearTurnHandoff cancels pending handoff cleanly
            DanpungCpStandard.routeBegin(f.route);
            DanpungCpStandard.rawTrip(f.route, f.route.aX = 3090);
            int resolved2 = DanpungCpStandard.resolveDistanceForTurn(f.owner, Integer.valueOf(1), f.route, scope1, tok1);
            DanpungCpStandard.clearTurnHandoff(f.route);
            int afterClear = DanpungCpStandard.prepareDistance(f.owner, Integer.valueOf(1), f.route);
            // Token change invalidates bound Progress & old token-bound Leg (even with fresh <5000ms rawLeg & explicitList),
            // while preserving currentTrip so a valid NEW rawLeg on tok2 renders immediately on the 1st packet!
            DanpungCpStandard.resetForTest();
            android.os.SystemClock.T = 25000L;
            Fixture fTok = new Fixture(2, 0, 0);
            fTok.route.bb = ""; fTok.route.bd = new int[]{0}; fTok.owner.Am.get(1).clear();
            fTok.maneuver.DK = 0; fTok.maneuver.DO = 49; fTok.maneuver.DP = "49"; fTok.maneuver.DQ = 2;
            fTok.owner.Am.get(1).put(0, fTok.maneuver);
            DanpungCpStandard.rawLeg(fTok.maneuver, 49);
            DanpungCpStandard.rawTrip(fTok.route, fTok.route.aX = 3100);
            int tok1First = DanpungCpStandard.resolveDistanceForTurn(fTok.owner, Integer.valueOf(1), fTok.route, scope1, tok1, true);
            DanpungCpStandard.prepareDistance(fTok.owner, Integer.valueOf(1), fTok.route);
            android.os.SystemClock.T += 300L; // < 5000ms!
            // 1st and 2nd partial item 7 on tok2 without new rawLeg -> both -1 (even with explicitList=false or true!)
            DanpungCpStandard.routeBegin(fTok.route);
            DanpungCpStandard.rawTrip(fTok.route, fTok.route.aX = 3070);
            int tok2Partial1 = DanpungCpStandard.resolveDistanceForTurn(fTok.owner, Integer.valueOf(1), fTok.route, scope1, tok2, false);
            android.os.SystemClock.T += 200L;
            DanpungCpStandard.routeBegin(fTok.route);
            DanpungCpStandard.rawTrip(fTok.route, fTok.route.aX = 3068);
            int tok2Partial2 = DanpungCpStandard.resolveDistanceForTurn(fTok.owner, Integer.valueOf(1), fTok.route, scope1, tok2, false);
            int tok2StaleList = DanpungCpStandard.resolveDistanceForTurn(fTok.owner, Integer.valueOf(1), fTok.route, scope1, tok2, true);
            // Now test P0 #1 directly: fresh tok1 anchor -> immediate tok2 renewal with NEW rawLeg(80) + full 0x5201
            DanpungCpStandard.resetForTest();
            android.os.SystemClock.T = 26000L;
            Fixture fRenew = new Fixture(2, 0, 0);
            fRenew.route.bb = ""; fRenew.route.bd = new int[]{0}; fRenew.owner.Am.get(1).clear();
            fRenew.maneuver.DK = 0; fRenew.maneuver.DO = 49; fRenew.maneuver.DP = "49"; fRenew.maneuver.DQ = 2;
            fRenew.owner.Am.get(1).put(0, fRenew.maneuver);
            DanpungCpStandard.rawLeg(fRenew.maneuver, 49);
            DanpungCpStandard.rawTrip(fRenew.route, fRenew.route.aX = 3100);
            int rTok1 = DanpungCpStandard.resolveDistanceForTurn(fRenew.owner, Integer.valueOf(1), fRenew.route, scope1, tok1, true);
            DanpungCpStandard.prepareDistance(fRenew.owner, Integer.valueOf(1), fRenew.route);
            android.os.SystemClock.T += 300L;
            Maneuver mNew = new Maneuver(); mNew.DM = 2; mNew.DK = 0; mNew.DO = 80; mNew.DP = "80"; mNew.DQ = 2;
            fRenew.owner.Am.get(1).put(0, mNew);
            DanpungCpStandard.rawLeg(mNew, 80);
            DanpungCpStandard.routeBegin(fRenew.route);
            DanpungCpStandard.rawTrip(fRenew.route, fRenew.route.aX = 3050);
            int rTok2First = DanpungCpStandard.resolveDistanceForTurn(fRenew.owner, Integer.valueOf(1), fRenew.route, scope1, tok2, true);
            int rTok2Prep = DanpungCpStandard.prepareDistance(fRenew.owner, Integer.valueOf(1), fRenew.route);
            check("r4-handoff-and-token-scope-isolation",
                    resolved == 49 && verifiedOk && consumed == 49 && secondFresh == 44
                    && resolved2 == 39 && afterClear == 39
                    && tok1First == 49 && tok2Partial1 == -1 && tok2Partial2 == -1 && tok2StaleList == -1
                    && !DanpungCpStandard.hasVerifiedDerivedDistance(fTok.owner, fTok.route, scope1, tok2)
                    && rTok1 == 49 && rTok2First == 80 && rTok2Prep == 80
                    && DanpungCpStandard.hasVerifiedDerivedDistance(fRenew.owner, fRenew.route, scope1, tok2));

            // 2b. Packet order 0x5201[item13=0] -> 0x5202[49m] -> 0x5201[item7-only] anchors on same (owner, scope, token)
            DanpungCpStandard.resetForTest();
            android.os.SystemClock.T = 28000L;
            Fixture fOrder = new Fixture(2, 0, 0);
            fOrder.route.bb = ""; fOrder.route.bd = new int[]{0}; fOrder.owner.Am.get(1).clear();
            DanpungCpStandard.observeRouteList(fOrder.owner, fOrder.route, scope1, tok1, 0);
            fOrder.maneuver.DK = 0; fOrder.maneuver.DO = 49; fOrder.maneuver.DP = "49"; fOrder.maneuver.DQ = 2;
            fOrder.owner.Am.get(1).put(0, fOrder.maneuver);
            DanpungCpStandard.rawLeg(fOrder.maneuver, 49);
            DanpungCpStandard.routeBegin(fOrder.route);
            DanpungCpStandard.rawTrip(fOrder.route, fOrder.route.aX = 3090);
            int orderedRes = DanpungCpStandard.resolveDistanceForTurn(fOrder.owner, Integer.valueOf(1), fOrder.route, scope1, tok1, false);
            check("r4-packet-order-list-then-leg-then-trip", orderedRes == 49);

            // 3. clearOwnerProgress purges owner's PROGRESS & LEGS (blocking <5000ms bd={0} re-anchor) while isolating ownerB;
            //    clearAllProgress wipes both PROGRESS & LEGS across all owners.
            DanpungCpStandard.resetForTest();
            android.os.SystemClock.T = 30000L;
            Fixture fA = new Fixture(2, 0, 0);
            fA.route.bb = ""; fA.route.bd = new int[]{0}; fA.owner.Am.get(1).clear();
            fA.maneuver.DK = 0; fA.maneuver.DO = 40; fA.maneuver.DP = "40"; fA.maneuver.DQ = 2;
            fA.owner.Am.get(1).put(0, fA.maneuver);
            DanpungCpStandard.rawLeg(fA.maneuver, 40);
            DanpungCpStandard.rawTrip(fA.route, fA.route.aX = 1000);
            int rA = DanpungCpStandard.resolveDistanceForTurn(fA.owner, Integer.valueOf(1), fA.route, scope1, tok1);
            Owner ownerB = new Owner();
            Route routeB = new Route(); routeB.bb = ""; routeB.bd = new int[]{0}; routeB.aX = 1000;
            Maneuver mB = new Maneuver(); mB.DM = 2; mB.DK = 0; mB.DO = 60; mB.DP = "60"; mB.DQ = 2;
            LinkedHashMap<Integer, Maneuver> mapB = new LinkedHashMap<Integer, Maneuver>();
            mapB.put(Integer.valueOf(0), mB); ownerB.Am.put(Integer.valueOf(1), mapB);
            DanpungCpStandard.rawLeg(mB, 60);
            DanpungCpStandard.rawTrip(routeB, 1000);
            int rB = DanpungCpStandard.resolveDistanceForTurn(ownerB, Integer.valueOf(1), routeB, scope1, tok1);
            android.os.SystemClock.T += 300L; // < 5000ms!
            DanpungCpStandard.clearOwnerProgress(fA.owner);
            // Attempting bd={0} partial item 7 on fA within < 5000ms MUST return -1 (LEGS purged!)
            DanpungCpStandard.routeBegin(fA.route);
            DanpungCpStandard.rawTrip(fA.route, fA.route.aX = 990);
            int rAAfterClear = DanpungCpStandard.resolveDistanceForTurn(fA.owner, Integer.valueOf(1), fA.route, scope1, tok1, true);
            boolean ownerIsolated = rAAfterClear == -1
                    && !DanpungCpStandard.hasVerifiedDerivedDistance(fA.owner, fA.route, scope1, tok1)
                    && DanpungCpStandard.hasVerifiedDerivedDistance(ownerB, routeB, scope1, tok1);
            DanpungCpStandard.clearAllProgress();
            DanpungCpStandard.routeBegin(routeB);
            DanpungCpStandard.rawTrip(routeB, routeB.aX = 990);
            int rBAfterAllClear = DanpungCpStandard.resolveDistanceForTurn(ownerB, Integer.valueOf(1), routeB, scope1, tok1, true);
            boolean allCleared = rBAfterAllClear == -1
                    && !DanpungCpStandard.hasVerifiedDerivedDistance(ownerB, routeB, scope1, tok1);
            check("r4-clearOwnerProgress-and-clearAllProgress", rA == 40 && rB == 60 && ownerIsolated && allCleared);

            // 4. Mid-route forward-leg recovery 3 -> 4 via seenUnanchored, rejecting direct 3, backward 3->2, and post-rebound 3->4
            DanpungCpStandard.resetForTest();
            android.os.SystemClock.T = 40000L;
            Fixture fMid = new Fixture(2, 0, 0);
            fMid.route.bb = ""; fMid.route.bd = new int[]{3}; fMid.owner.Am.get(1).clear();
            Maneuver m2 = new Maneuver(); m2.DM = 2; m2.DK = 2; m2.DO = 30; m2.DP = "30"; m2.DQ = 2;
            Maneuver m3 = new Maneuver(); m3.DM = 2; m3.DK = 3; m3.DO = 49; m3.DP = "49"; m3.DQ = 2;
            Maneuver m4 = new Maneuver(); m4.DM = 2; m4.DK = 4; m4.DO = 21; m4.DP = "21"; m4.DQ = 2;
            fMid.owner.Am.get(1).put(2, m2); fMid.owner.Am.get(1).put(3, m3); fMid.owner.Am.get(1).put(4, m4);
            DanpungCpStandard.rawLeg(m3, 49);
            DanpungCpStandard.rawTrip(fMid.route, fMid.route.aX = 3100);
            int direct3 = DanpungCpStandard.prepareDistance(fMid.owner, Integer.valueOf(1), fMid.route);
            // Backward 3 -> 2 must stay blocked
            DanpungCpStandard.rawLeg(m2, 30);
            fMid.route.bd = new int[]{2};
            DanpungCpStandard.rawTrip(fMid.route, fMid.route.aX = 3095);
            int back3to2 = DanpungCpStandard.prepareDistance(fMid.owner, Integer.valueOf(1), fMid.route);
            // Re-seed clean direct 3 then trip rebound > 2m invalidates seenUnanchored -> 3 -> 4 stays blocked
            DanpungCpStandard.routeReset(fMid.route);
            fMid.route.bd = new int[]{3};
            DanpungCpStandard.rawLeg(m3, 49);
            DanpungCpStandard.rawTrip(fMid.route, fMid.route.aX = 3100);
            int direct3b = DanpungCpStandard.prepareDistance(fMid.owner, Integer.valueOf(1), fMid.route);
            DanpungCpStandard.rawTrip(fMid.route, fMid.route.aX = 3110); // +10m rebound clears seenUnanchored
            int rebound3 = DanpungCpStandard.prepareDistance(fMid.owner, Integer.valueOf(1), fMid.route);
            DanpungCpStandard.rawLeg(m4, 21);
            fMid.route.bd = new int[]{4};
            DanpungCpStandard.rawTrip(fMid.route, fMid.route.aX = 3090);
            int afterRebound3to4 = DanpungCpStandard.prepareDistance(fMid.owner, Integer.valueOf(1), fMid.route);
            // Clean direct 3 -> monotonic forward 3 -> 4 recovers cleanly at 21m
            DanpungCpStandard.routeReset(fMid.route);
            fMid.route.bd = new int[]{3};
            DanpungCpStandard.rawLeg(m3, 49);
            DanpungCpStandard.rawTrip(fMid.route, fMid.route.aX = 3100);
            int direct3c = DanpungCpStandard.prepareDistance(fMid.owner, Integer.valueOf(1), fMid.route);
            DanpungCpStandard.rawTrip(fMid.route, fMid.route.aX = 3080);
            int stillBlocked3 = DanpungCpStandard.prepareDistance(fMid.owner, Integer.valueOf(1), fMid.route);
            DanpungCpStandard.rawLeg(m4, 21);
            fMid.route.bd = new int[]{4};
            DanpungCpStandard.rawTrip(fMid.route, fMid.route.aX = 3075);
            int recovered3to4 = DanpungCpStandard.prepareDistance(fMid.owner, Integer.valueOf(1), fMid.route);
            check("r4-forward-leg-3to4-recovery-and-guards",
                    direct3 == -1 && back3to2 == -1 && direct3b == -1 && rebound3 == -1
                    && afterRebound3to4 == -1 && direct3c == -1 && stillBlocked3 == -1 && recovered3to4 == 21);

            // 5. cpdiag stage=15 format, bounds clamping, and DanpungCpTurn transition deduplication
            DanpungCpTurn.resetForTest();
            DanpungCpStandard.resetForTest();
            android.util.Log.LINES.clear();
            android.os.SystemProperties.P.put("persist.danpung.log", 1);
            DanpungLog.reset();
            DanpungCpRoute.reset();
            LateMsg activeWithState = new LateMsg(new LateItem(1, 8, 1), new LateItem(2, 8, 3));
            DanpungCpRoute.route(new LateMsg(new LateItem(1, 8, 3), new LateItem(2, 8, 3)));
            DanpungCpRoute.route(new LateMsg(new LateItem(1, 8, 1)));
            check("parked-no-item2-for-inactive-or-default",
                    !android.util.Log.LINES.toString().contains(" stage=18 "));
            DanpungCpRoute.route(activeWithState);
            DanpungCpRoute.route(activeWithState);
            DanpungCpRoute.route(new LateMsg(new LateItem(1, 8, 0)));
            DanpungCpRoute.route(activeWithState);
            int observedActive = 0;
            for (String row : android.util.Log.LINES)
                if (row.endsWith(" stage=18 active=1 item2=1")) observedActive++;
            check("parked-first-item2-once-per-active-route", observedActive == 2);
            android.util.Log.LINES.clear();
            DanpungCpRoute.reset();
            DanpungLog.reset();
            DanpungCpInput.turnDecision(5, 0, 3, 67, 67, 0);
            DanpungCpInput.turnDecision(-99, 70000, 9, -5, -1, 9);
            boolean directFormatOk = android.util.Log.LINES.size() == 2
                    && android.util.Log.LINES.get(0).endsWith(" stage=15 comp=5 index=0 kind=3 in=67 out=67 why=0")
                    && android.util.Log.LINES.get(1).endsWith(" stage=15 comp=-1 index=65535 kind=5 in=-1 out=0 why=4");
            android.util.Log.LINES.clear();
            Fixture fLog = new Fixture(2, 0, 0);
            fLog.route.bd = new int[]{0};
            fLog.owner.Am.get(1).clear();
            fLog.owner.Am.get(1).put(0, fLog.maneuver);
            DanpungCpTurn.projection(fLog.owner, Integer.valueOf(1), fLog.route, 67);
            DanpungCpTurn.projection(fLog.owner, Integer.valueOf(1), fLog.route, 67); // duplicate suppressed
            int countAfterDup = android.util.Log.LINES.size();
            DanpungCpTurn.reset(fLog.owner); // resets dedup state
            DanpungCpTurn.projection(fLog.owner, Integer.valueOf(1), fLog.route, 67);
            int countAfterReset = android.util.Log.LINES.size();
            DanpungCpTurn.sessionCreated(); // resets dedup state
            DanpungCpTurn.projection(fLog.owner, Integer.valueOf(1), fLog.route, 67);
            int countAfterSession = android.util.Log.LINES.size();
            DanpungCpTurn.guidanceMode(NavigationMode.DISABLE);
            DanpungCpTurn.guidanceMode(NavigationMode.ENABLE);
            DanpungCpTurn.projection(fLog.owner, Integer.valueOf(1), fLog.route, 67);
            int countAfterDisable = android.util.Log.LINES.size();
            DanpungCpTurn.release(fLog.owner); // resets stage=14/15 dedup state
            DanpungCpTurn.projection(fLog.owner, Integer.valueOf(1), fLog.route, 67);
            int countAfterRelease = android.util.Log.LINES.size();
            check("r4-cpdiag-stage15-format-and-dedup",
                    directFormatOk && countAfterDup == 1 && countAfterReset == 2
                    && countAfterSession == 3 && countAfterDisable == 4 && countAfterRelease == 5
                    && android.util.Log.LINES.get(0).endsWith(" stage=15 comp=1 index=0 kind=0 in=67 out=67 why=0"));

            // 6. routeUpdated() clears unconsumed turn handoff (e.g., early Ak==null exit in e/u.a after projection)
            DanpungCpTurn.resetForTest();
            DanpungCpStandard.resetForTest();
            android.os.SystemClock.T = 50000L;
            LateU uHandoff = new LateU();
            uHandoff.Ak = null;
            Route rHandoff = new Route(); rHandoff.aR = 1; rHandoff.bd = new int[]{0}; rHandoff.bb = ""; rHandoff.aX = 1000;
            Maneuver mH = new Maneuver(); mH.DM = 2; mH.DK = 0; mH.DO = 49; mH.DP = "49"; mH.DQ = 2;
            LinkedHashMap<Integer, Object> mapH = new LinkedHashMap<Integer, Object>();
            mapH.put(Integer.valueOf(0), mH);
            uHandoff.Am.put(Integer.valueOf(1), mapH);
            uHandoff.Al.put(Integer.valueOf(1), rHandoff);
            DanpungCpStandard.rawLeg(mH, 49);
            DanpungCpStandard.rawTrip(rHandoff, 1000);
            int rH = DanpungCpStandard.resolveDistanceForTurn(
                    uHandoff, Integer.valueOf(1), rHandoff, DanpungCpTurn.currentGuidanceScope(), tok1, true);
            // Simulate Ak==null abort before prepareDistance(): routeUpdated clears handoffPending
            DanpungCpTurn.routeUpdated(uHandoff, new LateMsg(new LateItem(0, 5, 1), new LateItem(7, 6, 1000)));
            // Mutate maneuver kind to destination (DM=12) without calling rawLeg/routeBegin:
            // if stale handoff survived routeUpdated(), prepareDistance() would return 49 instead of -1!
            mH.DM = 12;
            int afterRouteUpdated = DanpungCpStandard.prepareDistance(uHandoff, Integer.valueOf(1), rHandoff);
            check("r4-routeUpdated-clears-unconsumed-handoff", rH == 49 && afterRouteUpdated == -1);

            // 7. Round-2 Astra adversarial contracts: uniqueItemInt, hasConsistentDisplay, clearExactDistance,
            //    noteCurrentDisplayValidity, arrivalScope isolation, fresh-detail re-evaluation, mid-leg dup stability.
            LateMsg u10Absent = new LateMsg(new LateItem(0, 5, 5), new LateItem(7, 6, 1000));
            LateMsg u10Ok = new LateMsg(new LateItem(0, 5, 5), new LateItem(10, 6, 45));
            LateMsg u10Zero = new LateMsg(new LateItem(0, 5, 5), new LateItem(10, 6, 0));
            LateMsg u10DupConflict = new LateMsg(new LateItem(10, 6, 0), new LateItem(10, 6, 45));
            LateMsg u10DupSame = new LateMsg(new LateItem(10, 6, 45), new LateItem(10, 6, 45));
            LateMsg u10BadType = new LateMsg(new LateItem(10, 10, "45"));
            LateMsg u10Multi = new LateMsg(new LateItem(10, 6, 45, 50));
            LateMsg u10Neg = new LateMsg(new LateItem(10, 6, -1));
            LateMsg u10TooBig = new LateMsg(new LateItem(10, 6, 100000000));
            check("r4-r2-uniqueItemInt-contract",
                    DanpungCpRoute.uniqueItemInt(null, 10, 99999999) == -1
                    && DanpungCpRoute.uniqueItemInt(u10Absent, 10, 99999999) == -1
                    && DanpungCpRoute.uniqueItemInt(u10Ok, 10, 99999999) == 45
                    && DanpungCpRoute.uniqueItemInt(u10Zero, 10, 99999999) == 0
                    && DanpungCpRoute.uniqueItemInt(u10DupConflict, 10, 99999999) == -2
                    && DanpungCpRoute.uniqueItemInt(u10DupSame, 10, 99999999) == -2
                    && DanpungCpRoute.uniqueItemInt(u10BadType, 10, 99999999) == -2
                    && DanpungCpRoute.uniqueItemInt(u10Multi, 10, 99999999) == -2
                    && DanpungCpRoute.uniqueItemInt(u10Neg, 10, 99999999) == -2
                    && DanpungCpRoute.uniqueItemInt(u10TooBig, 10, 99999999) == -2);

            LateMsg dispKmOk = new LateMsg(new LateItem(10, 6, 1200), new LateItem(11, 10, "1.2"), new LateItem(12, 8, 0));
            LateMsg dispMiOk = new LateMsg(new LateItem(10, 6, 500), new LateItem(11, 10, "0.3"), new LateItem(12, 8, 1));
            LateMsg dispMetersOk = new LateMsg(new LateItem(10, 6, 900), new LateItem(11, 10, "900"), new LateItem(12, 8, 2));
            LateMsg dispYdOk = new LateMsg(new LateItem(10, 6, 91), new LateItem(11, 10, "100"), new LateItem(12, 8, 3));
            LateMsg dispFtOk = new LateMsg(new LateItem(10, 6, 30), new LateItem(11, 10, "100"), new LateItem(12, 8, 4));
            LateMsg dispContra = new LateMsg(new LateItem(10, 6, 45), new LateItem(11, 10, "900"), new LateItem(12, 8, 2));
            LateMsg dispNoUnit = new LateMsg(new LateItem(10, 6, 45), new LateItem(11, 10, "45"));
            LateMsg dispBadUnit = new LateMsg(new LateItem(10, 6, 45), new LateItem(11, 10, "45"), new LateItem(12, 8, 5));
            LateMsg dispDupUnit = new LateMsg(new LateItem(10, 6, 45), new LateItem(11, 10, "45"),
                    new LateItem(12, 8, 2), new LateItem(12, 8, 2));
            check("r4-r2-hasConsistentDisplay-contract",
                    DanpungCpRoute.hasConsistentDisplay(dispKmOk, 1200, "1.2", 0)
                    && !DanpungCpRoute.hasConsistentDisplay(dispKmOk, 1200, "1.2", 2)
                    && DanpungCpRoute.hasConsistentDisplay(dispMiOk, 500, "0.3", 1)
                    && DanpungCpRoute.hasConsistentDisplay(dispMetersOk, 900, "900", 2)
                    && DanpungCpRoute.hasConsistentDisplay(dispYdOk, 91, "100", 3)
                    && DanpungCpRoute.hasConsistentDisplay(dispFtOk, 30, "100", 4)
                    && !DanpungCpRoute.hasConsistentDisplay(dispContra, 45, "900", 2)
                    && !DanpungCpRoute.hasConsistentDisplay(dispNoUnit, 45, "45", -1)
                    && !DanpungCpRoute.hasConsistentDisplay(dispBadUnit, 45, "45", -1)
                    && !DanpungCpRoute.hasConsistentDisplay(dispDupUnit, 45, "45", 2));

            // clearExactDistance & noteCurrentDisplayValidity override stale bb, restored on routeBegin
            DanpungCpStandard.resetForTest();
            Fixture fDisp = new Fixture(2, 0, 0);
            fDisp.route.bb = "900";
            fDisp.distance(45);
            int beforeInvalid = DanpungCpStandard.prepareDistance(fDisp.owner, Integer.valueOf(1), fDisp.route);
            DanpungCpStandard.noteCurrentDisplayValidity(fDisp.route, false);
            int afterInvalid = DanpungCpStandard.prepareDistance(fDisp.owner, Integer.valueOf(1), fDisp.route);
            DanpungCpStandard.noteCurrentDisplayValidity(fDisp.route, true);
            int afterValid = DanpungCpStandard.prepareDistance(fDisp.owner, Integer.valueOf(1), fDisp.route);
            DanpungCpStandard.clearExactDistance(fDisp.route);
            int exactCleared = DanpungCpStandard.exactMeters(fDisp.route);
            check("r4-r2-clearExactDistance-and-displayValidity",
                    beforeInvalid == -1 && afterInvalid == 45 && afterValid == -1 && exactCleared == -1);

            // Arrival-scope isolation & same-step fresh-detail recovery (stationary + moving + rebound guard) & mid-leg dup
            DanpungCpTurn.resetForTest();
            DanpungCpStandard.resetForTest();
            android.os.SystemClock.T = 60000L;
            Fixture fR2 = new Fixture(2, 0, 0);
            fR2.route.bb = ""; fR2.route.bd = new int[]{0}; fR2.owner.Am.get(1).clear();
            Maneuver r2m0 = new Maneuver(); r2m0.DM = 2; r2m0.DK = 0; r2m0.DO = 49; r2m0.DP = "49"; r2m0.DQ = 2;
            Maneuver r2m1 = new Maneuver(); r2m1.DM = 1; r2m1.DK = 1; r2m1.DO = 21; r2m1.DP = "21"; r2m1.DQ = 2;
            fR2.owner.Am.get(1).put(0, r2m0);
            fR2.owner.Am.get(1).put(1, r2m1);
            Object r2ScopeA = DanpungCpTurn.currentGuidanceScope();
            DanpungCpStandard.rawLeg(r2m0, 49);
            DanpungCpStandard.rawLeg(r2m1, 21);
            DanpungCpStandard.rawTrip(fR2.route, fR2.route.aX = 3100);
            // Passing a different scope rejects arrival-stamped leg immediately (even unused prefetched leg!)
            int wrongScope = DanpungCpStandard.resolveDistanceForTurn(
                    fR2.owner, Integer.valueOf(1), fR2.route, new Object(), tok1, true);
            // Same arrival scope succeeds
            DanpungCpStandard.routeBegin(fR2.route);
            DanpungCpStandard.rawTrip(fR2.route, fR2.route.aX = 3100);
            int right49 = DanpungCpStandard.resolveDistanceForTurn(
                    fR2.owner, Integer.valueOf(1), fR2.route, r2ScopeA, tok1, true);
            DanpungCpStandard.prepareDistance(fR2.owner, Integer.valueOf(1), fR2.route);
            // Mid-leg duplicate 0x5202 after 20m progress keeps 24m (never jumps back to 49m)
            android.os.SystemClock.T += 50L;
            DanpungCpStandard.routeBegin(fR2.route);
            DanpungCpStandard.rawTrip(fR2.route, fR2.route.aX = 3080);
            int mid29 = DanpungCpStandard.resolveDistanceForTurn(
                    fR2.owner, Integer.valueOf(1), fR2.route, r2ScopeA, tok1, true);
            DanpungCpStandard.prepareDistance(fR2.owner, Integer.valueOf(1), fR2.route);
            DanpungCpStandard.rawLeg(r2m0, 49);
            DanpungCpStandard.routeBegin(fR2.route);
            DanpungCpStandard.rawTrip(fR2.route, fR2.route.aX = 3075);
            int midDup24 = DanpungCpStandard.resolveDistanceForTurn(
                    fR2.owner, Integer.valueOf(1), fR2.route, r2ScopeA, tok1, true);
            DanpungCpStandard.prepareDistance(fR2.owner, Integer.valueOf(1), fR2.route);
            // Advance +5001ms past leg1 prefetch age -> transition to idx=1 blocks, then fresh detail recovers while moving
            android.os.SystemClock.T += 5001L;
            fR2.route.bd = new int[]{1};
            DanpungCpStandard.routeBegin(fR2.route);
            DanpungCpStandard.rawTrip(fR2.route, fR2.route.aX = 3051);
            int staleNext = DanpungCpStandard.resolveDistanceForTurn(
                    fR2.owner, Integer.valueOf(1), fR2.route, r2ScopeA, tok1, true);
            android.os.SystemClock.T += 1000L;
            DanpungCpStandard.rawLeg(r2m1, 21);
            DanpungCpStandard.routeBegin(fR2.route);
            DanpungCpStandard.rawTrip(fR2.route, fR2.route.aX = 3050);
            int move20 = DanpungCpStandard.resolveDistanceForTurn(
                    fR2.owner, Integer.valueOf(1), fR2.route, r2ScopeA, tok1, true);
            DanpungCpStandard.prepareDistance(fR2.owner, Integer.valueOf(1), fR2.route);
            android.os.SystemClock.T += 1000L;
            DanpungCpStandard.rawLeg(r2m1, 21);
            DanpungCpStandard.routeBegin(fR2.route);
            DanpungCpStandard.rawTrip(fR2.route, fR2.route.aX = 3049);
            int move19 = DanpungCpStandard.resolveDistanceForTurn(
                    fR2.owner, Integer.valueOf(1), fR2.route, r2ScopeA, tok1, true);
            DanpungCpStandard.prepareDistance(fR2.owner, Integer.valueOf(1), fR2.route);
            // Explicit rawDistance(0) must NOT be revived by a subsequent fresh rawLeg
            fR2.distance(0);
            int explicit0 = DanpungCpStandard.prepareDistance(fR2.owner, Integer.valueOf(1), fR2.route);
            DanpungCpStandard.rawLeg(r2m1, 21);
            DanpungCpStandard.routeBegin(fR2.route);
            DanpungCpStandard.rawTrip(fR2.route, fR2.route.aX = 3048);
            int afterZero = DanpungCpStandard.resolveDistanceForTurn(
                    fR2.owner, Integer.valueOf(1), fR2.route, r2ScopeA, tok1, true);
            check("r4-r2-arrival-scope-fresh-detail-and-dup-stability",
                    wrongScope == -1 && right49 == 49 && mid29 == 29 && midDup24 == 24
                    && staleNext == -1 && move20 == 20 && move19 == 19
                    && explicit0 == 0 && afterZero == -1);

            // 8. Round-3 Astra contracts: strict Stock paramTypes, zero-vs-positive guard, stampOverrideMeters, wired projection check.
            LateMsg wrongType10 = new LateMsg(new LateItem(0, 5, 1), new LateItem(10, 8, 45));
            LateMsg wrongType12 = new LateMsg(new LateItem(0, 5, 1), new LateItem(12, 6, 2));
            LateMsg wrongType13 = new LateMsg(new LateItem(0, 5, 1), new LateItem(13, 8, 7));
            check("r4-r3-param-type-and-zero-guard",
                    DanpungCpRoute.validParamTypeForId(0, 5) && !DanpungCpRoute.validParamTypeForId(0, 8)
                    && DanpungCpRoute.validParamTypeForId(10, 2) && DanpungCpRoute.validParamTypeForId(10, 6)
                    && !DanpungCpRoute.validParamTypeForId(10, 8)
                    && DanpungCpRoute.validParamTypeForId(12, 8) && !DanpungCpRoute.validParamTypeForId(12, 6)
                    && DanpungCpRoute.validParamTypeForId(13, 1) && DanpungCpRoute.validParamTypeForId(13, 5)
                    && !DanpungCpRoute.validParamTypeForId(13, 8)
                    && DanpungCpRoute.uniqueItemInt(wrongType10, 10, 99999999) == -2
                    && DanpungCpRoute.uniqueItemInt(wrongType12, 12, 4) == -2
                    && DanpungCpRoute.itemInts(wrongType13, 13) == null
                    && !DanpungCpRoute.isConsistentValueAndUnit(45, "0", 0)
                    && !DanpungCpRoute.isConsistentValueAndUnit(0, "0.1", 0)
                    && DanpungCpRoute.isConsistentValueAndUnit(0, "0", 0)
                    && DanpungCpRoute.isConsistentValueAndUnit(0, "0", 2)
                    && !DanpungCpRoute.isConsistentValueAndUnit(45, "0.9", 0)
                    && DanpungCpRoute.isConsistentValueAndUnit(1609, "1", 1)
                    && DanpungCpRoute.isConsistentValueAndUnit(91, "100", 3)
                    && DanpungCpRoute.isConsistentValueAndUnit(30, "100", 4)
                    && !DanpungCpRoute.isConsistentValueAndUnit(45, "45", -1)
                    && !DanpungCpRoute.isConsistentValueAndUnit(45, "45", 5));

            DanpungCpTurn.resetForTest();
            DanpungCpStandard.resetForTest();
            Fixture fOv = new Fixture(2, 0, 0);
            fOv.route.bb = "0.9";
            fOv.route.bc = 0;
            fOv.route.bd = new int[]{7};
            DanpungCpStandard.noteStampDisplayOverride(fOv.route, 45);
            int ovPrep = DanpungCpStandard.prepareDistance(fOv.owner, Integer.valueOf(1), fOv.route);
            int ovExact = DanpungCpStandard.exactMeters(fOv.route);
            DanpungCpStandard.clearTurnHandoff(fOv.route);
            int ovAfterClear = DanpungCpStandard.prepareDistance(fOv.owner, Integer.valueOf(1), fOv.route);
            // Wired / standalone projection() (dispatchMsg == null) catches contradictory bb/bc against exactMeters.
            DanpungCpStandard.routeBegin(fOv.route);
            fOv.distance(45);
            int wiredIcon = DanpungCpTurn.projection(fOv.owner, Integer.valueOf(1), fOv.route, 67);
            int wiredPrep = DanpungCpStandard.prepareDistance(fOv.owner, Integer.valueOf(1), fOv.route);
            check("r4-r3-stamp-override-and-wired-contra",
                    ovPrep == 45 && ovExact == -1 && ovAfterClear == -1 && wiredIcon == 67 && wiredPrep == 45);

            // 9. Round-4 Astra contracts: plain decimal syntax, meter cap, decimal-precision tolerance, bindRouteContext.
            LateMsg pairSci = new LateMsg(new LateItem(0, 5, 1), new LateItem(11, 10, "1e30"), new LateItem(12, 8, 2));
            LateMsg pairHex = new LateMsg(new LateItem(0, 5, 1), new LateItem(11, 10, "0x1p20"), new LateItem(12, 8, 2));
            LateMsg pairPlus = new LateMsg(new LateItem(0, 5, 1), new LateItem(11, 10, "+50"), new LateItem(12, 8, 2));
            LateMsg pairOverflow = new LateMsg(new LateItem(0, 5, 1), new LateItem(11, 10, "100000"), new LateItem(12, 8, 0));
            LateMsg pairMaxOk = new LateMsg(new LateItem(0, 5, 1), new LateItem(11, 10, "99999.9"), new LateItem(12, 8, 0));
            check("r4-r4-plain-decimal-and-precision-tolerance",
                    !DanpungCpRoute.hasFreshDisplayPair(pairSci, "1e30", 2)
                    && !DanpungCpRoute.hasFreshDisplayPair(pairHex, "0x1p20", 2)
                    && !DanpungCpRoute.hasFreshDisplayPair(pairPlus, "+50", 2)
                    && !DanpungCpRoute.hasFreshDisplayPair(pairOverflow, "100000", 0)
                    && DanpungCpRoute.hasFreshDisplayPair(pairMaxOk, "99999.9", 0)
                    && !DanpungCpRoute.isConsistentValueAndUnit(1, "0.12", 0)
                    && !DanpungCpRoute.isConsistentValueAndUnit(2, "0.07", 1)
                    && DanpungCpRoute.isConsistentValueAndUnit(80, "0.1", 0)
                    && DanpungCpRoute.isConsistentValueAndUnit(120, "0.1", 0)
                    && !DanpungCpRoute.isConsistentValueAndUnit(20, "100", 2)
                    && !DanpungCpRoute.isConsistentValueAndUnit(20, "100000", 0));

            DanpungCpTurn.resetForTest();
            DanpungCpStandard.resetForTest();
            Route unparsedRoute = new Route();
            boolean beforeBegin = DanpungCpStandard.hasRouteBegin(unparsedRoute);
            DanpungCpStandard.routeBegin(unparsedRoute);
            boolean afterBegin = DanpungCpStandard.hasRouteBegin(unparsedRoute);
            Fixture fBind = new Fixture(2, 0, 0);
            Object bindScope = DanpungCpTurn.currentGuidanceScope();
            Object bindTok1 = DanpungCpTurn.standaloneToken();
            Object bindTok2 = new Object();
            fBind.route.aX = 500;
            fBind.route.bd = new int[]{0};
            fBind.route.bb = "0.1";
            fBind.route.bc = 0;
            fBind.owner.Am.get(1).clear();
            Maneuver bindMan = new Maneuver();
            bindMan.DM = 2; bindMan.DK = 0; bindMan.DO = 120; bindMan.DP = "120"; bindMan.DQ = 2;
            fBind.owner.Am.get(1).put(0, bindMan);
            DanpungCpStandard.rawTrip(fBind.route, 500);
            DanpungCpStandard.bindRouteContext(fBind.owner, fBind.route, bindScope, bindTok1, true, 0);
            DanpungCpStandard.observeRouteList(fBind.owner, fBind.route, bindScope, bindTok1, 0);
            DanpungCpStandard.rawLeg(bindMan, 120);
            int bindAnchor = DanpungCpStandard.resolveDistanceForTurn(
                    fBind.owner, Integer.valueOf(1), fBind.route, bindScope, bindTok1, true);
            // Same context preserves anchor past LEG_JOIN_MS even across observeRouteList with non-empty bb
            android.os.SystemClock.T += 5001L;
            fBind.route.aX = 475;
            DanpungCpStandard.rawTrip(fBind.route, 475);
            DanpungCpStandard.observeRouteList(fBind.owner, fBind.route, bindScope, bindTok1, 0);
            int bindMoved = DanpungCpStandard.resolveDistanceForTurn(
                    fBind.owner, Integer.valueOf(1), fBind.route, bindScope, bindTok1, true);
            // Subscription renewal (bindTok2 != bindTok1) purges old anchor; stale leg cannot re-anchor
            DanpungCpStandard.bindRouteContext(fBind.owner, fBind.route, bindScope, bindTok2, true, 0);
            int bindAfterRenew = DanpungCpStandard.resolveDistanceForTurn(
                    fBind.owner, Integer.valueOf(1), fBind.route, bindScope, bindTok2, true);
            check("r4-r4-bind-context-and-renewal-purge",
                    !beforeBegin && afterBegin
                    && bindAnchor == 120 && bindMoved == 95 && bindAfterRenew == -1);
        } finally {
            android.os.SystemClock.T = savedT;
            android.os.SystemProperties.P.remove("persist.danpung.log");
            DanpungLog.reset();
            android.util.Log.LINES.clear();
            DanpungCpTurn.resetForTest();
            DanpungCpStandard.resetForTest();
        }
    }

    // ---------------------------------------------------------------- 0.9.7-r3 Track 2 (field defects 3 and 5)

    /** One CarPlay route/turn session driven like the DiPO Handler: parse hooks, routeUpdated, OEM main write. */
    static final class HoldRig {
        final LateU owner = new LateU();
        final Route route = new Route();
        final FakeCluster cluster = new FakeCluster();
        long now = 5000000L;

        HoldRig() {
            DanpungCpTurn.resetForTest();
            DanpungCpStandard.resetForTest();
            DanpungMainOwner.resetForTest();
            android.os.SystemProperties.P.remove(DanpungMainOwner.KEY);
            DanpungCpTurn.clockForTest = Long.valueOf(now);
            owner.Ak = cluster;
            owner.Al.put(1, route);
            route.bb = "";
            route.bc = 2;
        }

        void advance(long ms) {
            now += ms;
            android.os.SystemClock.T += ms;
            DanpungCpTurn.clockForTest = Long.valueOf(now);
        }

        /** 0x5202 for one index: the stock parser creates or updates Am[1][index] in place. */
        Maneuver detail(int index, int type, int leg) {
            LateMsg msg = new LateMsg(new LateItem(0, 5, 1), new LateItem(1, 5, index));
            DanpungCpTurn.beforeManeuver(owner, msg);
            LinkedHashMap<Integer, Object> group = owner.Am.get(1);
            if (group == null) { group = new LinkedHashMap<Integer, Object>(); owner.Am.put(1, group); }
            Maneuver m = (Maneuver) group.get(index);
            if (m == null) { m = new Maneuver(); group.put(index, m); }
            m.DK = index; m.DM = type; m.DO = leg; m.DP = Integer.toString(leg); m.DQ = 2;
            DanpungCpStandard.rawLeg(m, leg);
            DanpungCpTurn.afterManeuver(owner, msg);
            return m;
        }

        /** 0x5201 with item 13 = index; item 10 only when exact >= 0. Returns the cluster TBT writes it caused. */
        int route(int index, int trip, int exact, int state) {
            int before = cluster.tbt.size();
            DanpungCpStandard.routeBegin(route);
            route.aR = state;
            route.bd = new int[]{index};
            route.aX = trip;
            DanpungCpStandard.rawTrip(route, trip);
            LateMsg msg;
            if (exact >= 0) {
                route.ba = exact;
                DanpungCpStandard.rawDistance(route, exact);
                msg = new LateMsg(new LateItem(1, 8, state), new LateItem(7, 6, trip), new LateItem(10, 6, exact),
                        new LateItem(13, 5, index));
            } else {
                msg = new LateMsg(new LateItem(1, 8, state), new LateItem(7, 6, trip), new LateItem(13, 5, index));
            }
            DanpungCpTurn.routeUpdated(owner, msg);
            return cluster.tbt.size() - before;
        }

        /** The OEM e/u.a main write after a nonzero icon: prepareDistance then a successful updateTBTInfo. */
        int show() {
            int meters = DanpungCpStandard.prepareDistance(owner, Integer.valueOf(1), route);
            cluster.updateTBTInfo(13, 0, 90f, meters, 0, 0, 2, 10, 0);
            DanpungCpTurn.sent(owner, Integer.valueOf(1), route, 67, null);
            return meters;
        }

        boolean blankedSince(int mark) {
            for (int i = mark; i < cluster.tbt.size(); i++) if (cluster.tbt.get(i)[0] == 0f) return true;
            return false;
        }

        boolean arRenewal() {
            return DanpungCpTurn.renewal(new int[DanpungTrapBar.KEY]);
        }

        /** index 2 shown with an exact distance, then index 3 derived from its fresh 0x5202 leg. */
        void reachDerived(int startTrip, int leg) {
            detail(2, 2, 300);
            route(2, startTrip + 120, 120, 1);
            show();
            detail(3, 2, leg);
            advance(40);
            route(3, startTrip, -1, 1);
            show();
        }
    }

    static void tripJumpCase(String name, int startTrip, int jumpTrip, int leg, long jumpAfterMs, boolean expectHold) {
        HoldRig r = new HoldRig();
        r.reachDerived(startTrip, leg);
        check(name + " derived leg " + leg + " m reaches the cluster",
                DanpungCpStandard.guidanceMeters(r.route) == leg && r.arRenewal());
        int mark = r.cluster.tbt.size();
        r.advance(jumpAfterMs);
        r.route(3, jumpTrip, -1, 1);
        if (expectHold) {
            check(name + " trip jump keeps the shown turn (no updateTBTInfo 0)", !r.blankedSince(mark));
            check(name + " trip jump withdraws the derived distance and the AR bar",
                    DanpungCpStandard.guidanceMeters(r.route) < 0 && !r.arRenewal());
            boolean held = true;
            for (int i = 0; i < 11; i++) {
                r.advance(1000L);
                r.route(3, jumpTrip, -1, 1);
                held &= !r.blankedSince(mark);
            }
            check(name + " 11 further active 0x5201 keep the turn", held);
            r.advance(1000L);
            r.route(3, jumpTrip, 35, 1);
            check(name + " new item 10 resumes distance without a blank", !r.blankedSince(mark)
                    && DanpungCpStandard.guidanceMeters(r.route) == 35);
            r.show();
            check(name + " resumed output renews the AR bar", r.arRenewal());
        } else {
            check(name + " control keeps the derived distance", !r.blankedSince(mark)
                    && DanpungCpStandard.guidanceMeters(r.route) == leg && r.arRenewal());
        }
        DanpungCpTurn.clockForTest = null;
    }

    static void cpTripJumpTurnHoldTests() {
        long savedT = android.os.SystemClock.T;
        try {
            // Field logs: 17,230 -> 17,000 m on a 51 m leg (twice), 16,882 -> 17,000 m on a 182 m leg,
            // and 1.0..9.9 km 0.1 km (100 m) rounding rebound (5,375 -> 5,400 m, +25 m).
            tripJumpCase("r3-hold-log1-0813", 17230, 17000, 51, 80L, true);
            tripJumpCase("r3-hold-log1-0814", 17230, 17000, 51, 150L, true);
            tripJumpCase("r3-hold-log2-0822", 16882, 17000, 182, 120L, true);
            tripJumpCase("r3-hold-sub10km-100m-rebound", 5375, 5400, 120, 100L, true);
            tripJumpCase("r3-hold-control", 17000, 17000, 51, 100L, false);

            // Index change during a hold drops the old turn at once.
            HoldRig r = new HoldRig();
            r.reachDerived(17230, 51);
            int mark = r.cluster.tbt.size();
            r.advance(100L);
            r.route(3, 17000, -1, 1);
            r.detail(4, 1, 400);
            r.route(4, 17000, -1, 1);
            check("r3-hold-index-change-clears", r.blankedSince(mark));

            // A delayed 0x5202 of the previous index neither ends the hold nor revives a distance.
            r = new HoldRig();
            r.reachDerived(17230, 51);
            mark = r.cluster.tbt.size();
            r.advance(100L);
            r.route(3, 17000, -1, 1);
            r.detail(2, 2, 300);
            r.advance(500L);
            r.route(3, 17000, -1, 1);
            check("r3-hold-delayed-previous-detail", !r.blankedSince(mark)
                    && DanpungCpStandard.guidanceMeters(r.route) < 0 && !r.arRenewal());

            // A held turn whose kind changes in place (no fresh leg) is a different maneuver: the hold ends.
            r = new HoldRig();
            r.reachDerived(17230, 51);
            r.advance(100L);
            r.route(3, 17000, -1, 1);
            mark = r.cluster.tbt.size();
            ((Maneuver) r.owner.Am.get(1).get(3)).DM = 1;
            r.advance(500L);
            r.route(3, 17000, -1, 1);
            check("r3-hold-changed-kind-clears", r.blankedSince(mark));

            // Explicit end (state 0 -> stock sendHudBlank release) is never vetoed by a hold.
            r = new HoldRig();
            r.reachDerived(17230, 51);
            r.advance(100L);
            r.route(3, 17000, -1, 1);
            mark = r.cluster.tbt.size();
            r.route(3, 17000, -1, 0);
            boolean released = DanpungCpTurn.release(r.owner);
            check("r3-hold-explicit-state0-clears", released && r.blankedSince(mark));

            // Field drive log: a 342 m left turn held at 17,000 m waited 54.6 s at a light before its next fine
            // distance; the former 30 s cap blanked it for 24 s. The 180 s cap keeps it through the wait.
            r = new HoldRig();
            r.reachDerived(17230, 51);
            mark = r.cluster.tbt.size();
            r.advance(100L);
            r.route(3, 17000, -1, 1);
            for (int i = 0; i < 55; i++) { r.advance(1000L); r.route(3, 17000, -1, 1); }
            check("r3-hold-signal-wait-55s", !r.blankedSince(mark));

            // The hold is bounded from its first held update; identical totals never extend it.
            r = new HoldRig();
            r.reachDerived(17230, 51);
            mark = r.cluster.tbt.size();
            r.advance(100L);
            r.route(3, 17000, -1, 1);
            for (int i = 0; i < 179; i++) { r.advance(1000L); r.route(3, 17000, -1, 1); }
            boolean heldUntilCap = !r.blankedSince(mark);
            r.advance(1500L);
            r.route(3, 17000, -1, 1);
            check("r3-hold-cap-180s", DanpungCpTurn.TURN_HOLD_MAX_MS == 180000L && heldUntilCap
                    && r.blankedSince(mark));

            // A fine fresh display pair resumes as sent; a coarse km pair stays withdrawn.
            r = new HoldRig();
            r.reachDerived(17230, 51);
            r.advance(100L);
            r.route(3, 17000, -1, 1);
            r.route.bb = "0.1"; r.route.bc = 0;
            DanpungCpTurn.routeUpdated(r.owner, new LateMsg(new LateItem(11, 10, "0.1"), new LateItem(12, 8, 0),
                    new LateItem(13, 5, 3)));
            boolean coarseWithheld = !r.arRenewal();
            mark = r.cluster.tbt.size();
            r.route.bb = "40"; r.route.bc = 2;
            DanpungCpTurn.routeUpdated(r.owner, new LateMsg(new LateItem(11, 10, "40"), new LateItem(12, 8, 2),
                    new LateItem(13, 5, 3)));
            check("r3-hold-fine-pair-resumes", coarseWithheld && !r.blankedSince(mark));

            // A genuine passage (fine total crossing the leg) still clears like before.
            r = new HoldRig();
            r.reachDerived(17230, 51);
            mark = r.cluster.tbt.size();
            r.advance(4000L);
            r.route(3, 17170, -1, 1);
            check("r3-hold-real-passage-clears", r.blankedSince(mark));
        } finally {
            android.os.SystemClock.T = savedT;
            DanpungCpTurn.resetForTest();
            DanpungCpStandard.resetForTest();
        }
    }

    /**
     * cp39 field drive: iOS Maps omitted item 10, resent index 0..2 as 3..5, then floored the 0x5201 trip
     * total 3,154 -> 3,100 m (-54 m). The former +/-50 m window read it as a passage and sent updateTBTInfo 0.
     */
    static final class Cp39Rig {
        final HoldRig r = new HoldRig();

        Cp39Rig(int startTrip, int leg) {
            for (int i = 0; i < 3; i++) r.detail(i, 2, 300 + i);
            r.route(0, startTrip + 120, 120, 1);
            r.show();
            r.detail(3, 2, leg);
            r.detail(4, 2, 500);
            r.detail(5, 2, 900);
            r.advance(40L);
            r.route(3, startTrip, -1, 1);
            r.show();
        }
    }

    static void cp39TripFloorQuantizationTests() {
        long savedT = android.os.SystemClock.T;
        try {
            check("cp39-coarse-step-windows",
                    DanpungCpStandard.isCoarseTripStep(3154, 3100)
                    && DanpungCpStandard.isCoarseTripStep(3046, 3100)
                    && DanpungCpStandard.isCoarseTripStep(3199, 3100)
                    && !DanpungCpStandard.isCoarseTripStep(3200, 3100)
                    && !DanpungCpStandard.isCoarseTripStep(3000, 3100)
                    && !DanpungCpStandard.isCoarseTripStep(3154, 3090)
                    && DanpungCpStandard.isCoarseTripStep(17999, 17000)
                    && DanpungCpStandard.isCoarseTripStep(16001, 17000)
                    && !DanpungCpStandard.isCoarseTripStep(18000, 17000)
                    && !DanpungCpStandard.isCoarseTripStep(954, 900)
                    && DanpungCpStandard.isCoarseTripStep(17230, 17000)
                    && DanpungCpStandard.isCoarseTripStep(5375, 5400));

            // Field: 3,154 -> 3,100 m floor right after the 0..2 -> 3..5 resend keeps the KIND_HOLD turn icon.
            Cp39Rig c = new Cp39Rig(3154, 40);
            check("cp39-floor-3154-derived-leg-shown",
                    DanpungCpStandard.guidanceMeters(c.r.route) == 40 && c.r.arRenewal());
            int mark = c.r.cluster.tbt.size();
            c.r.advance(100L);
            c.r.route(3, 3100, -1, 1);
            check("cp39-floor-3154-3100-holds-turn-no-tbtout-type0", !c.r.blankedSince(mark));
            check("cp39-floor-3154-3100-withdraws-derived-distance-and-ar",
                    DanpungCpStandard.guidanceMeters(c.r.route) < 0 && !c.r.arRenewal());
            boolean held = true;
            for (int i = 0; i < 5; i++) {
                c.r.advance(1000L);
                c.r.route(3, 3100, -1, 1);
                held &= !c.r.blankedSince(mark);
            }
            check("cp39-floor-3100-repeats-keep-turn", held);
            c.r.advance(1000L);
            c.r.route(3, 3100, 12, 1);
            check("cp39-floor-new-item10-resumes", !c.r.blankedSince(mark)
                    && DanpungCpStandard.guidanceMeters(c.r.route) == 12);
            DanpungCpTurn.clockForTest = null;

            // A genuine passage of the same short leg (fine 3,090 m) still clears at once.
            c = new Cp39Rig(3154, 40);
            mark = c.r.cluster.tbt.size();
            c.r.advance(4000L);
            c.r.route(3, 3090, -1, 1);
            check("cp39-real-passage-3154-3090-clears", c.r.blankedSince(mark));
            DanpungCpTurn.clockForTest = null;

            // R2 P1-3: 3,154 -> 3,100 (floor, KIND_HOLD) -> 3,090 (fine, 64 m >= 40 m leg) clears at once.
            check("cp39-fine-passage-windows",
                    DanpungCpStandard.finePassage(3154, 40, 3090)
                    && !DanpungCpStandard.finePassage(3154, 40, 3100)
                    && !DanpungCpStandard.finePassage(3154, 40, 3130)
                    && !DanpungCpStandard.finePassage(3100, 40, 3090)
                    && DanpungCpStandard.finePassage(3100, 40, 2960)
                    && !DanpungCpStandard.finePassage(17000, 40, 16900)
                    && DanpungCpStandard.finePassage(980, 40, 930));
            c = new Cp39Rig(3154, 40);
            mark = c.r.cluster.tbt.size();
            c.r.advance(100L);
            c.r.route(3, 3100, -1, 1);
            check("cp39-3pkt-3100-holds", !c.r.blankedSince(mark));
            c.r.advance(1000L);
            c.r.route(3, 3090, -1, 1);
            check("cp39-3pkt-3154-3100-3090-clears-at-once", c.r.blankedSince(mark));
            DanpungCpTurn.clockForTest = null;

            // A fine total still inside the leg after the floor (3,154 -> 3,100 -> 3,130) keeps the hold.
            c = new Cp39Rig(3154, 40);
            mark = c.r.cluster.tbt.size();
            c.r.advance(100L);
            c.r.route(3, 3100, -1, 1);
            c.r.advance(1000L);
            c.r.route(3, 3130, -1, 1);
            check("cp39-3pkt-fine-inside-leg-keeps-hold", !c.r.blankedSince(mark));
            DanpungCpTurn.clockForTest = null;
        } finally {
            android.os.SystemClock.T = savedT;
            DanpungCpTurn.clockForTest = null;
            DanpungCpTurn.resetForTest();
            DanpungCpStandard.resetForTest();
        }
    }

    static final class StockOwner {
        public static void sendClusterData(int type, int[] ints, double[] doubles, String[] strings, byte[] bytes) { }
    }

    static int[] tbtFrame(int type, int dirIndex) {
        return new int[]{type, 0, dirIndex, 0, 0, 0, 15, 0};
    }

    static Object[] lastTbtReplay(java.util.List<Object[]> replay) {
        Object[] last = null;
        for (Object[] r : replay) if (Integer.valueOf(0).equals(r[0])) last = r;
        return last;
    }

    static void stockClusterRestoreTests() {
        Boolean savedProj = DanpungLane.projForTest;
        try {
            java.util.List<Object[]> replay = new java.util.ArrayList<Object[]>();
            DanpungStockCluster.resetForTest();
            DanpungStockCluster.noScheduleForTest = true;
            DanpungStockCluster.replayForTest = replay;
            DanpungStockCluster.clockForTest = Long.valueOf(100000L);

            // Stock idle frame (heading 135 deg = 18 * 7.5) and names arrive, then a phone route mutes them.
            DanpungLane.projForTest = Boolean.FALSE;
            int[] picture = {10193, 10194, 65535};
            check("r6-stock-junction-without-projection", DanpungStockJunction.keep(null, 0x17e4, picture));
            DanpungStockCluster.data(StockOwner.class, false, 0, tbtFrame(8, 18), null, null, null);
            DanpungLane.projForTest = Boolean.TRUE;
            check("r6-stock-junction-block-only-projected-picture", !DanpungStockJunction.keep(null, 0x17e4, picture)
                    && DanpungStockJunction.keep(null, 0x17e4, null)
                    && DanpungStockJunction.keep(null, 0x17e4, new int[]{1, 2})
                    && DanpungStockJunction.keep(null, 0x17e4, new int[]{65535, 1, 2})
                    && DanpungStockJunction.keep(null, 0x17e4, new int[]{0, 65535, 0})
                    && DanpungStockJunction.keep(null, 0x17e5, picture));
            // SOUND_OFF arrives through the receiver registered next to the trapbar receiver.
            DanpungStockCluster.receiverForTest().onReceive(null,
                    new android.content.Intent("com.mnsoft.navi.action.SOUND_OFF"));
            DanpungStockCluster.data(StockOwner.class, true, 0, tbtFrame(8, 24), null, null, null);
            DanpungStockCluster.data(StockOwner.class, true, 0x64, null, null, new String[]{"road"}, null);
            DanpungStockCluster.data(StockOwner.class, true, 2, new int[]{1, 2, 3}, null, null, null);
            check("r6-stock-junction-pass-and-cache-remain",
                    DanpungStockJunction.keep(new Object(), 0x17e6, new int[]{5, 0, 0, 0}));
            check("r3-stock-watch-armed-by-projection", DanpungStockCluster.watchingForTest());

            // SOUND_ON while the route flag is still set: no replay yet, the edge watch takes over.
            DanpungStockCluster.receiverForTest().onReceive(null,
                    new android.content.Intent("com.mnsoft.navi.action.SOUND_ON"));
            DanpungStockCluster.clockForTest = Long.valueOf(100200L);
            DanpungStockCluster.tick();
            check("r3-stock-no-restore-while-projecting", replay.isEmpty());

            // Falling edge: restore 150 ms later, names first and the cached idle TBT (heading 180) last.
            DanpungLane.projForTest = Boolean.FALSE;
            DanpungStockCluster.clockForTest = Long.valueOf(100500L);
            DanpungStockCluster.tick();
            check("r3-stock-edge-schedules-settle", replay.isEmpty()
                    && DanpungStockCluster.restoreAtForTest() == 100650L);
            DanpungStockCluster.clockForTest = Long.valueOf(100650L);
            DanpungStockCluster.tick();
            Object[] t = lastTbtReplay(replay);
            check("r3-stock-restore-order-and-idle-heading", replay.size() == 4
                    && Integer.valueOf(0x64).equals(replay.get(0)[0]) && t == replay.get(3)
                    && ((int[]) t[1])[0] == 8 && ((int[]) t[1])[2] == 24);
            check("r3-stock-watch-ends-after-restore", !DanpungStockCluster.watchingForTest());
            android.os.SystemProperties.P.put("persist.danpung.aa.lanes", 2);
            try {
                replay.clear();
                DanpungStockCluster.msg(new Object(), 0x17e6, new int[]{210, 0, 0, 0});
                DanpungStockCluster.restore();
                check("no detached ordinary lane distance after projection", replay.size() == 3);
                replay.clear();
                DanpungStockCluster.msg(new Object(), 0x17e6, new int[]{200, 0, 0, 1});
                DanpungStockCluster.restore();
                check("tollgate distance preserved", replay.size() == 4 && "updateRemainDis".equals(replay.get(2)[0]));
            } finally {
                android.os.SystemProperties.P.remove("persist.danpung.aa.lanes");
            }

            // Only an old route turn is cached and a message-path idle came after it: synthesize the idle frame.
            replay.clear();
            DanpungStockCluster.data(StockOwner.class, true, 0, new int[]{13, 1, 12, 0, 120, 0, 0, 0}, null, null, null);
            DanpungStandard.tbtStockMessage(8, 0, 0f, 0f, 0, 0, 0, 0, -1);
            DanpungStockCluster.onSoundOff();
            DanpungStockCluster.onSoundOn();
            DanpungStockCluster.clockForTest = Long.valueOf(101000L);
            DanpungStockCluster.tick();
            t = lastTbtReplay(replay);
            check("r3-stock-remnant-turn-becomes-idle-heading", t != null && ((int[]) t[1])[0] == 8
                    && ((int[]) t[1])[2] == 24 && ((int[]) t[1])[6] == 15);

            // A live e/a.c frame after the end is the cache itself: it is re-sent over a late phone blank.
            replay.clear();
            DanpungStockCluster.onSoundOff();
            DanpungStockCluster.onSoundOn();
            DanpungStockCluster.data(StockOwner.class, false, 0, tbtFrame(8, 30), null, null, null);
            DanpungStandard.tbtStock(8, 0, 225f, 0f, 0, 0, 0, 0, -1);
            DanpungStockCluster.clockForTest = Long.valueOf(101500L);
            DanpungStockCluster.tick();
            t = lastTbtReplay(replay);
            check("r3-stock-live-cached-frame-replayed-over-late-blank", t != null && ((int[]) t[1])[2] == 30);

            // A newer message-path TBT the cache never saw is never overwritten by the cache.
            replay.clear();
            DanpungStockCluster.onSoundOff();
            DanpungStockCluster.onSoundOn();
            DanpungStandard.tbtStockMessage(13, 1, 90f, 80f, 0, 0, 0, 0, 0);
            DanpungStockCluster.clockForTest = Long.valueOf(102000L);
            DanpungStockCluster.tick();
            check("r3-stock-newer-message-tbt-wins", lastTbtReplay(replay) == null && !replay.isEmpty());

            // No observed phone route in this process: SOUND_ON replays nothing.
            replay.clear();
            DanpungStockCluster.resetForTest();
            DanpungStockCluster.noScheduleForTest = true;
            DanpungStockCluster.replayForTest = replay;
            DanpungStockCluster.data(StockOwner.class, false, 0, tbtFrame(8, 4), null, null, null);
            DanpungStockCluster.onSoundOn();
            DanpungStockCluster.clockForTest = Long.valueOf(102500L);
            DanpungStockCluster.tick();
            check("r3-stock-sound-on-without-route-is-noop", replay.isEmpty());

            // Media/unmount reset voids the cache: a later restore can only synthesize the idle frame.
            DanpungLane.projForTest = Boolean.TRUE;
            DanpungStockCluster.data(StockOwner.class, true, 0x64, null, null, new String[]{"old"}, null);
            DanpungStandard.tbtStockReset(0, 0, 0f, 0f, -1, 0, 0, 0, -1);
            DanpungLane.projForTest = Boolean.FALSE;
            DanpungStockCluster.onSoundOff();
            DanpungStockCluster.onSoundOn();
            DanpungStockCluster.clockForTest = Long.valueOf(103000L);
            DanpungStockCluster.tick();
            t = lastTbtReplay(replay);
            check("r3-stock-reset-voids-cache", replay.size() == 1 && t != null && ((int[]) t[1])[0] == 8
                    && ((int[]) t[1])[2] == 0);
        } finally {
            DanpungLane.projForTest = savedProj;
            DanpungStockCluster.replayForTest = null;
            DanpungStockCluster.noScheduleForTest = false;
            DanpungStockCluster.clockForTest = null;
            DanpungStockCluster.resetForTest();
        }
    }

    /** The new list may briefly carry the last exact meters of the previous turn. */
    static void cpDistanceTransitions() {
        long saved=android.os.SystemClock.T;
        Integer log=android.os.SystemProperties.P.get("persist.danpung.log");
        try {
            HoldRig r = new HoldRig();
            r.detail(3, 2, 47);
            r.route(3, 2800, 29, 1);
            r.show();
            Maneuver longer = r.detail(6, 1, 1500);
            longer.DP="1.5"; longer.DQ=0;
            r.advance(20);
            int mark=r.cluster.tbt.size();
            r.route(6, 2800, 29, 1);
            check("cp-distance-old-29-does-not-follow-new-index",
                    DanpungCpStandard.guidanceMeters(r.route)<0 && r.blankedSince(mark));
            r.advance(25);
            r.route(6, 2800, 29, 1);
            check("cp-distance-duplicate-burst-does-not-confirm", DanpungCpStandard.guidanceMeters(r.route)<0);
            r.advance(870);
            r.route(6, 2800, 1500, 1);
            check("cp-distance-new-1500-resumes", DanpungCpStandard.guidanceMeters(r.route)==1500);
            r = new HoldRig();
            r.detail(0, 1, 7);
            r.detail(6, 2, 391);
            r.route(6, 2800, 46, 1);
            r.show();
            mark=r.cluster.tbt.size();
            r.advance(25);
            r.route(0, 2800, 46, 1);
            check("cp-distance-retired-index-cannot-flash",
                    !r.blankedSince(mark) && DanpungCpStandard.guidanceMeters(r.route)<0);
            r.advance(30);
            r.route(6, 2800, 46, 1);
            check("cp-distance-return-to-current-without-blank",
                    !r.blankedSince(mark) && DanpungCpStandard.guidanceMeters(r.route)==46);
            r.advance(15);
            r.route(0, 2800, 46, 1);
            r.advance(30);
            r.route(0, 2800, 45, 1);
            check("cp-distance-new-value-confirms-reroute", DanpungCpStandard.guidanceMeters(r.route)==45);
            r = new HoldRig();
            r.detail(0, 1, 30);
            r.detail(6, 2, 391);
            r.route(6, 2800, 29, 1);
            r.advance(10);
            r.route(0, 2800, 29, 1);
            r.advance(1000);
            r.route(0, 2800, 29, 1);
            check("cp-distance-stable-lower-index-can-resume", DanpungCpStandard.guidanceMeters(r.route)==29);
            r.detail(1, 2, 35);
            r.route(1, 2800, 29, 1);
            check("cp-distance-similar-leg-accepted", DanpungCpStandard.guidanceMeters(r.route)==29);
            r = new Cp39Rig(3241,7).r;
            mark=r.cluster.tbt.size();
            r.advance(20);
            r.route(3,3200,-1,1);
            for(int i=0;i<66;i++) { r.advance(1000);r.route(3,3200,-1,1); }
            check("cp-distance-rounded-7m-keeps-turn-only", !r.blankedSince(mark)
                    && DanpungCpStandard.guidanceMeters(r.route)<0 && !r.arRenewal());
            r.detail(6,1,391);
            r.route(6,3200,-1,1);
            check("cp-distance-rounded-7m-releases-on-new-index",
                    r.blankedSince(mark) && DanpungCpStandard.guidanceMeters(r.route)==391);
            r.advance(4900);
            r.route(6,3200,369,1);
            check("cp-distance-next-exact-is-live", DanpungCpStandard.guidanceMeters(r.route)==369);

            // The same route index produces one summary per distance source, not per 100 m.
            android.os.SystemProperties.P.put("persist.danpung.log", 1);
            DanpungLog.reset();
            android.util.Log.LINES.clear();
            r = new HoldRig();
            r.detail(0, 1, 300);
            r.route(0, 3200, -1, 1);
            r.show();
            r.route(0, 3200, 290, 1);
            r.show();
            r.route(0, 3100, 190, 1);
            r.show();
            r.route(0, 3000, 90, 1);
            r.show();
            DanpungCpStandard.routeBegin(r.route);
            DanpungCpTurn.sent(r.owner,Integer.valueOf(1),r.route,70,null);
            int rows=0;
            for (String row : android.util.Log.LINES) if (row.contains(" stage=14 ")) {
                rows++;
                check("cp-step-source-" + rows, row.endsWith(rows==1 ? " m=300 derived=1"
                        : rows==2 ? " m=290 derived=0" : " m=-1 derived=0"));
            }
            check("cp-step-three-sources", rows==3);
        } finally {
            if (log==null) android.os.SystemProperties.P.remove("persist.danpung.log");
            else android.os.SystemProperties.P.put("persist.danpung.log", log);
            DanpungLog.reset();
            android.util.Log.LINES.clear();
            android.os.SystemClock.T=saved;
            DanpungCpTurn.clockForTest=null;
            DanpungCpTurn.resetForTest();
            DanpungCpStandard.resetForTest();
        }
    }
}
