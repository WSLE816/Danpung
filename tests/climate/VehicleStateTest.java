// SPDX-License-Identifier: GPL-3.0-or-later
// Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI).
package kr.danpung.cpc;

import kr.danpung.test.RuntimeFixture;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import kr.danpung.dnative.HostDCarPlayBridgeTest;
import kr.danpung.dnative.DCarPlayBridge;

/**
 * Comprehensive host JVM verification for Danpung 0.9.7-r4 CarPlay VehicleState,
 * dynamic FNV-1a accessory versions, honest NO_VALUE (-6727), CpVehicleTelemetry,
 * OpackCodec back-reference bomb defense, and hardened VsChannel/ThemeChannels + cpdisp v=1 diagnostics.
 */
public final class VehicleStateTest {
    private static final VsChannel.Log QUIET = new VsChannel.Log() {
        @Override
        public void log(String m) {
        }
    };

    private static final Pattern CPDISP_GRAMMAR = Pattern.compile(
            "^cpdisp v=1 seq=[1-9][0-9]* stage=[1-5]( [a-z][a-z0-9_]*=-?[0-9x,/]+)+$");

    private static int assertions;
    private static boolean lanRefusal;

    private static void check(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
        assertions++;
    }

    @SuppressWarnings("unchecked")
    private static Map<Object, Object> sendOp(VehicleState vs, String command, Object values) {
        byte[] wire = VehicleState.wrap(VehicleState.dict(
                "command", command,
                "transactionID", Long.valueOf(42L),
                "values", values));
        List<VehicleState.Out> outs = vs.handle(VehicleState.NORMAL, wire);
        check(!outs.isEmpty(), command + " produced reply");
        Map<Object, Object> outer = (Map<Object, Object>) OpackCodec.decode(outs.get(0).message);
        check(Long.valueOf(0L).equals(OpackCodec.asLong(outer.get("pluginID"))), "pluginID 0");
        return (Map<Object, Object>) OpackCodec.decode((byte[]) outer.get("pluginData"));
    }

    @SuppressWarnings("unchecked")
    private static List<Map<Object, Object>> configAccessories(VehicleState vs) {
        Map<Object, Object> resp = sendOp(vs, "configRequest", Collections.emptyList());
        check("configResponse".equals(resp.get("command")), "configResponse command");
        Map<Object, Object> vals = (Map<Object, Object>) resp.get("values");
        return (List<Map<Object, Object>>) vals.get("accessories");
    }

    @SuppressWarnings("unchecked")
    private static Map<Long, Map<Object, Object>> collectCharacteristics(List<Map<Object, Object>> accessories) {
        Map<Long, Map<Object, Object>> out = new LinkedHashMap<Long, Map<Object, Object>>();
        for (Map<Object, Object> acc : accessories) {
            List<Map<Object, Object>> services = (List<Map<Object, Object>>) acc.get("services");
            for (Map<Object, Object> svc : services) {
                List<Map<Object, Object>> chars = (List<Map<Object, Object>>) svc.get("characteristics");
                if (chars == null) continue;
                for (Map<Object, Object> ch : chars) {
                    Long cid = OpackCodec.asLong(ch.get("iid"));
                    check(cid != null && !out.containsKey(cid), "unique characteristic iid " + cid);
                    out.put(cid, ch);
                }
            }
        }
        return out;
    }

    private static void assertNoForbiddenStrings(Object node, String where) {
        String[] forbidden = {
            "LIVI", "LiviVersion", "0.1.0", "LiviVersionBuildDate", "Musik", "DAB", "DAB+"
        };
        if (node instanceof String) {
            String s = (String) node;
            String upper = s.toUpperCase();
            for (String bad : forbidden) {
                check(!s.contains(bad) && !upper.contains(bad.toUpperCase()),
                        where + " must not contain " + bad + " (got " + s + ")");
            }
        } else if (node instanceof List) {
            List<?> list = (List<?>) node;
            for (int i = 0; i < list.size(); i++) {
                assertNoForbiddenStrings(list.get(i), where + "[" + i + "]");
            }
        } else if (node instanceof Map) {
            Map<?, ?> map = (Map<?, ?>) node;
            for (Map.Entry<?, ?> e : map.entrySet()) {
                assertNoForbiddenStrings(e.getKey(), where + ".key");
                assertNoForbiddenStrings(e.getValue(), where + "." + e.getKey());
            }
        }
    }

    static void testBrandingAndSchema() {
        String savedVariant = VehicleState.variant;
        try {
            VehicleState.variant = "";
            VehicleState vs = new VehicleState(QUIET, false, false, CpClimateCatalog.ALL, 127);
            List<Map<Object, Object>> accessories = configAccessories(vs);

            List<Long> expectedOrder = Arrays.asList(
                    256L, 1280L, 512L, 1024L, 768L, 1536L, 1792L, 2048L, 2304L, 5888L, 4352L, 3584L);
            List<Long> actualOrder = new ArrayList<Long>();
            for (Map<Object, Object> acc : accessories) {
                actualOrder.add(OpackCodec.asLong(acc.get("iid")));
            }
            check(actualOrder.equals(expectedOrder), "12 accessories in expected order: " + actualOrder);

            assertNoForbiddenStrings(accessories, "configResponse.accessories");
            assertNoForbiddenStrings(vs.values, "vs.values");

            Map<Long, Map<Object, Object>> chars = collectCharacteristics(accessories);

            // Standard registration covers every advertised climate, seat and automaker setting IID.
            // The two measured temperatures and the live telemetry summary require vehicle readings.
            for (Map<Object, Object> acc : accessories) {
                long aid = OpackCodec.asLong(acc.get("iid"));
                if (aid != 512L && aid != 1024L && aid != 1280L) continue;
                Map<Long, Map<Object, Object>> offered = collectCharacteristics(Collections.singletonList(acc));
                Map<Object, Object> response = sendOp(vs, "registerRequest", new ArrayList<Long>(offered.keySet()));
                Map<?, ?> values = (Map<?, ?>) response.get("values");
                Map<?, ?> errors = (Map<?, ?>) response.get("errors");
                for (Map.Entry<Long, Map<Object, Object>> ch : offered.entrySet()) {
                    Long iid = ch.getKey();
                    if (iid == 521L || iid == 535L || iid == 1308L) {
                        check(!ch.getValue().containsKey("initialValue") && !values.containsKey(iid)
                                && errors != null && Long.valueOf(VehicleState.NO_VALUE).equals(errors.get(iid)),
                                "measurement-only Standard IID " + iid);
                    } else {
                        Object initial = ch.getValue().get("initialValue");
                        check(initial != null && initial.equals(values.get(iid)) && (errors == null || !errors.containsKey(iid)),
                                "Standard registerResponse must return catalog initial value of IID " + iid);
                    }
                }
            }

            // Navigation & settings branding
            check("Danpung".equals(chars.get(263L).get("initialValue")), "263 Danpung");
            check("Danpung".equals(chars.get(274L).get("initialValue")), "274 Danpung");
            check("Danpung".equals(chars.get(275L).get("initialValue")), "275 Danpung");
            check("DanpungVersion".equals(chars.get(1282L).get("initialValue")), "1282 DanpungVersion");
            check("0.9.7-r4".equals(chars.get(1284L).get("initialValue")), "1284 0.9.7-r4");
            check("DanpungBuild".equals(chars.get(1290L).get("initialValue")), "1290 DanpungBuild");
            check("0.9.7-r4 (Gen5W)".equals(chars.get(1292L).get("initialValue")), "1292 0.9.7-r4 (Gen5W)");
            check("\ub2e8\ud48d (Danpung)".equals(chars.get(1300L).get("initialValue")), "1300 section 단풍 (Danpung)");
            check("DanpungTelemetry".equals(chars.get(1306L).get("initialValue")), "1306 DanpungTelemetry");
            check("\ucc28\ub7c9 \uc0c1\ud0dc".equals(chars.get(1307L).get("initialValue")), "1307 차량 상태");

            // Volume labels & media source
            check("\uc2dc\uc2a4\ud15c".equals(chars.get(2308L).get("initialValue")), "2308 시스템");
            check("\ubbf8\ub514\uc5b4".equals(chars.get(2319L).get("initialValue")), "2319 미디어");
            check("".equals(chars.get(4354L).get("initialValue")), "4354 currentMediaSource empty");

            // Korean metric defaults (5888)
            check(Long.valueOf(151L).equals(OpackCodec.asLong(chars.get(5890L).get("initialValue"))), "5890 km=151");
            check(Long.valueOf(162L).equals(OpackCodec.asLong(chars.get(5891L).get("initialValue"))), "5891 km/h=162");
            check(Long.valueOf(671L).equals(OpackCodec.asLong(chars.get(5892L).get("initialValue"))), "5892 km/L=671");
            check(Long.valueOf(1082L).equals(OpackCodec.asLong(chars.get(5893L).get("initialValue"))), "5893 C=1082");
            check("ko".equals(chars.get(5895L).get("initialValue")), "5895 ko");

            // Standard 768 interiorStyle = "5Seater"
            check("5Seater".equals(chars.get(770L).get("initialValue")), "770 standard 5Seater");
            check(!chars.containsKey(771L) && !chars.containsKey(772L), "771/772 absent without variant");

            VehicleState plain = new VehicleState(QUIET, false, true, CpClimateCatalog.ALL, 511, 33);
            List<Map<Object, Object>> style = configAccessories(plain);
            check(plain.demo == null && style.size() == 1 && "1.0".equals(style.get(0).get("version")),
                    "bare theme is read-only regardless of vehicle controls");
            check(plain.values.size() == 1 && "5Seater".equals(plain.values.get(770L)),
                    "S1 starts with only the original interior value");
            VehicleState.variant = "Custom";
            VehicleState custom = new VehicleState(QUIET, false, true, 0, 0);
            check(collectCharacteristics(configAccessories(custom)).size() == 3
                    && custom.values.size() == 3 && "Custom".equals(custom.values.get(771L)),
                    "a supplied model keeps its own values but receives no controls");

            // DBX variant on full and themeOnly VehicleState
            VehicleState.variant = "DBX";
            VehicleState dbxFull = new VehicleState(QUIET, false, false, CpClimateCatalog.ALL, 127);
            Map<Long, Map<Object, Object>> dbxChars = collectCharacteristics(configAccessories(dbxFull));
            check("DBX".equals(dbxChars.get(770L).get("initialValue"))
                    && "DBX".equals(dbxChars.get(771L).get("initialValue"))
                    && "DBX".equals(dbxChars.get(772L).get("initialValue")),
                    "768 DBX variant sets 770/771/772");

            VehicleState dbxThemeOnly = new VehicleState(QUIET, false, true, CpClimateCatalog.ALL, 127);
            List<Map<Object, Object>> themeOnlyAcc = configAccessories(dbxThemeOnly);
            check(themeOnlyAcc.size() == 1 && Long.valueOf(768L).equals(OpackCodec.asLong(themeOnlyAcc.get(0).get("iid"))),
                    "themeOnly keeps only accessory 768");
            Map<Long, Map<Object, Object>> themeOnlyChars = collectCharacteristics(themeOnlyAcc);
            check(themeOnlyChars.size() == 3
                    && "DBX".equals(themeOnlyChars.get(770L).get("initialValue"))
                    && "DBX".equals(themeOnlyChars.get(771L).get("initialValue"))
                    && "DBX".equals(themeOnlyChars.get(772L).get("initialValue")),
                    "themeOnly DBX characteristics");
            check(dbxThemeOnly.values.size() == 3 && dbxThemeOnly.demo == null
                    && "1.1".equals(themeOnlyAcc.get(0).get("version")), "S1 carries only three signed style fields");
            for (Map<Object,Object> row : themeOnlyChars.values())
                check(Boolean.FALSE.equals(row.get("mutable")) && Boolean.FALSE.equals(row.get("writable")),
                        "no S1 writes");
        } finally {
            VehicleState.variant = savedVariant;
        }
    }

    private static int rustReferenceVersionCode(int iid, int capsMask) {
        int effective;
        if (iid == 512) effective = capsMask & 0x01027fff;
        else if (iid == 1024) effective = capsMask & 0x1efd8000;
        else effective = capsMask & 0x1fffffff;
        int h = 0x811c9dc5;
        int[] bytes = {
            iid & 0xff, (iid >>> 8) & 0xff,
            effective & 0xff, (effective >>> 8) & 0xff, (effective >>> 16) & 0xff, (effective >>> 24) & 0xff
        };
        for (int b : bytes) {
            h = (h ^ b) * 0x01000193;
        }
        int folded = ((h >>> 16) ^ h) & 0xffff;
        return folded == 0 ? 1 : folded;
    }

    private static String accessoryVersionFromConfig(VehicleState vs, long targetIid) {
        for (Map<Object, Object> acc : configAccessories(vs)) {
            if (Long.valueOf(targetIid).equals(OpackCodec.asLong(acc.get("iid")))) {
                return (String) acc.get("version");
            }
        }
        return null;
    }

    static void testDynamicFnv1aVersions() {
        // Exact Rust version.rs reference vectors
        int allPacked = (127 << 22) | CpClimateCatalog.ALL;
        check(VehicleState.accessoryVersionCode(512, allPacked) == 63250, "512 ALL vector 63250");
        check(VehicleState.accessoryVersionCode(1024, allPacked) == 21592, "1024 ALL vector 21592");
        check("2.63250".equals(VehicleState.accessoryVersion(512, allPacked)), "2.63250 string");
        check("1.21592".equals(VehicleState.accessoryVersion(1024, allPacked)), "1.21592 string");

        for (int bit = 0; bit < 29; bit++) {
            boolean shared = bit == 9 || bit == 13 || bit == 14;
            check(VehicleState.accessoryVersion(512, 1 << bit).startsWith(shared ? "2." : "1."),
                    "front layout revision bit " + bit);
            check(VehicleState.accessoryVersion(1024, 1 << bit).startsWith("1."), "seat revision bit " + bit);
        }
        VehicleState full = new VehicleState(QUIET, false, false, CpClimateCatalog.ALL, 127);
        check("2.63250".equals(accessoryVersionFromConfig(full, 512L)), "configResponse 512 version");
        check("1.21592".equals(accessoryVersionFromConfig(full, 1024L)), "configResponse 1024 version");

        // Bit-by-bit sensitivity and cross-isolation across all 22 mask bits and 7 step bits
        int baseMask = CpClimateCatalog.ALL;
        int baseSteps = 0;
        VehicleState baseVs = new VehicleState(QUIET, false, false, baseMask, baseSteps);
        String base512 = accessoryVersionFromConfig(baseVs, 512L);
        String base1024 = accessoryVersionFromConfig(baseVs, 1024L);
        check(base512 != null && base512.matches("^2\\.[1-9][0-9]{0,4}$"), "base512 format");
        check(base1024 != null && base1024.matches("^1\\.[1-9][0-9]{0,4}$"), "base1024 format");

        for (int bit = 0; bit < 22; bit++) {
            int toggledMask = baseMask ^ (1 << bit);
            int packed = (baseSteps << 22) | toggledMask;
            check(VehicleState.accessoryVersionCode(512, packed) == rustReferenceVersionCode(512, packed),
                    "512 parity mask bit " + bit);
            check(VehicleState.accessoryVersionCode(1024, packed) == rustReferenceVersionCode(1024, packed),
                    "1024 parity mask bit " + bit);

            VehicleState toggled = new VehicleState(QUIET, false, false, toggledMask, baseSteps);
            String v512 = accessoryVersionFromConfig(toggled, 512L);
            String v1024 = accessoryVersionFromConfig(toggled, 1024L);
            boolean isHvacBit = (bit <= 14) || (bit == 17);
            if (isHvacBit) {
                check(!base512.equals(v512), "HVAC mask bit " + bit + " must change 512 version");
                check(base1024.equals(v1024), "HVAC mask bit " + bit + " must not change 1024 version");
            } else {
                check(!base1024.equals(v1024), "Seat mask bit " + bit + " must change 1024 version");
                check(base512.equals(v512), "Seat mask bit " + bit + " must not change 512 version");
            }
        }

        for (int sbit = 0; sbit < 7; sbit++) {
            int toggledSteps = baseSteps ^ (1 << sbit);
            int packed = (toggledSteps << 22) | baseMask;
            check(VehicleState.accessoryVersionCode(512, packed) == rustReferenceVersionCode(512, packed),
                    "512 parity step bit " + sbit);
            check(VehicleState.accessoryVersionCode(1024, packed) == rustReferenceVersionCode(1024, packed),
                    "1024 parity step bit " + sbit);

            VehicleState toggled = new VehicleState(QUIET, false, false, baseMask, toggledSteps);
            String v512 = accessoryVersionFromConfig(toggled, 512L);
            String v1024 = accessoryVersionFromConfig(toggled, 1024L);
            if (sbit == 2) { // bit 24: steering wheel heat steps (2-step vs 1-step) -> HVAC 512
                check(!base512.equals(v512), "steering step bit 2 must change 512 version");
                check(base1024.equals(v1024), "steering step bit 2 must not change 1024 version");
            } else { // seat heater/vent steps -> Seat 1024
                check(!base1024.equals(v1024), "seat step bit " + sbit + " must change 1024 version");
                check(base512.equals(v512), "seat step bit " + sbit + " must not change 512 version");
            }
        }
    }

    @SuppressWarnings("unchecked")
    static void testHonestNoValueForUnmeasuredSensors() {
        RuntimeFixture.resetTelemetry();
        List<Long> unmeasured = Arrays.asList(521L, 535L, 1308L, 1538L, 1541L, 1794L, 2050L, 2306L, 2317L);

        for (boolean live : new boolean[] { false, true }) {
            VehicleState vs = new VehicleState(QUIET, live, false, CpClimateCatalog.ALL, 127);

            // readRequest on unmeasured sensors only -> values omitted, all 9 in errors with -6727L
            Map<Object, Object> readResp = sendOp(vs, "readRequest", unmeasured);
            check("readResponse".equals(readResp.get("command")), "readResponse");
            check(!readResp.containsKey("values"), "unmeasured readResponse omits empty values map (live=" + live + ")");
            Map<Object, Object> readErrs = (Map<Object, Object>) readResp.get("errors");
            check(readErrs != null && readErrs.size() == unmeasured.size(), "all 9 unmeasured in read errors");
            for (Long iid : unmeasured) {
                check(Long.valueOf(VehicleState.NO_VALUE).equals(OpackCodec.asLong(readErrs.get(iid))),
                        "readRequest NO_VALUE (-6727) for iid " + iid);
            }

            // registerRequest on unmeasured sensors + 1543/1796 rangeHidden
            List<Long> regQuery = new ArrayList<Long>(unmeasured);
            regQuery.add(1543L);
            regQuery.add(1796L);
            Map<Object, Object> regResp = sendOp(vs, "registerRequest", regQuery);
            check("registerResponse".equals(regResp.get("command")), "registerResponse");
            Map<Object, Object> regVals = (Map<Object, Object>) regResp.get("values");
            Map<Object, Object> regErrs = (Map<Object, Object>) regResp.get("errors");
            check(Boolean.TRUE.equals(regVals.get(1543L)) && Boolean.TRUE.equals(regVals.get(1796L)),
                    "rangeHidden flags are true when range is unmeasured");
            for (Long iid : unmeasured) {
                check(!regVals.containsKey(iid), "registerResponse omits unmeasured iid " + iid + " from values");
                check(Long.valueOf(VehicleState.NO_VALUE).equals(OpackCodec.asLong(regErrs.get(iid))),
                        "registerRequest NO_VALUE (-6727) for iid " + iid);
            }
        }
    }

    @SuppressWarnings("unchecked")
    static void testCpVehicleTelemetry() {
        String savedProp = android.os.SystemProperties.get("persist.danpung.cp.vehicle");
        try {
            android.os.SystemProperties.set("persist.danpung.cp.vehicle", "on");
            final CpVehicleTelemetry.Readings[] current = {
                new CpVehicleTelemetry.Readings(37, 78, 385, 40, 65, false)
            };
            final boolean[] shouldThrow = { false };
            CpVehicleTelemetry.testSource = new CpVehicleTelemetry.Source() {
                @Override
                public CpVehicleTelemetry.Readings read() {
                    if (shouldThrow[0]) throw new RuntimeException("simulated telemetry failure");
                    return current[0];
                }
            };

            VehicleState vs = new VehicleState(QUIET, true, false, CpClimateCatalog.ALL, 127);
            List<Long> query = Arrays.asList(1308L, 1538L, 1541L, 1542L, 1543L, 1794L, 1795L, 1796L, 2306L, 2309L, 2317L);

            Map<Object, Object> reg = sendOp(vs, "registerRequest", query);
            check(!reg.containsKey("errors"), "no errors when telemetry is measured");
            Map<Object, Object> vals = (Map<Object, Object>) reg.get("values");
            check(Long.valueOf(78L).equals(OpackCodec.asLong(vals.get(1538L))), "1538 SOC 78%");
            check(Long.valueOf(385L).equals(OpackCodec.asLong(vals.get(1541L))), "1541 fuelRangeKm 385");
            check(Long.valueOf(385L).equals(OpackCodec.asLong(vals.get(1794L))), "1794 remainingRangeKm 385");
            check(Long.valueOf(239L).equals(OpackCodec.asLong(vals.get(1542L))), "1542 fuelRangeMiles 239");
            check(Long.valueOf(239L).equals(OpackCodec.asLong(vals.get(1795L))), "1795 remainingRangeMiles 239");
            check(Boolean.FALSE.equals(vals.get(1543L)), "1543 fuelRangeHidden false");
            check(Boolean.FALSE.equals(vals.get(1796L)), "1796 remainingRangeHidden false");
            check(Long.valueOf(40L).equals(OpackCodec.asLong(vals.get(2306L))), "2306 system vol 40");
            check(Boolean.FALSE.equals(vals.get(2309L)), "2309 system mute false");
            check(Long.valueOf(65L).equals(OpackCodec.asLong(vals.get(2317L))), "2317 media vol 65");
            String summary = (String) vals.get(1308L);
            check(summary != null && summary.contains("18.5\u00b0C")
                    && summary.contains("78%") && summary.contains("385km"),
                    "1308 summary contains 18.5°C, 78%, 385km: " + summary);

            // Live refresh notifies subscribed phone when SOC/range changes
            current[0] = new CpVehicleTelemetry.Readings(36, 77, 380, 40, 65, false);
            List<VehicleState.Out> updates = CpVehicleTelemetry.refresh(vs);
            check(updates.size() == 1 && updates.get(0).lane == VehicleState.HIGH, "telemetry refresh updateNotify");

            List<Long> telemetryIids = Arrays.asList(1308L, 1538L, 1541L, 1542L, 1794L, 1795L, 2306L, 2309L, 2317L);

            // 0.9.7-r4: cp_vehicle is retired. Any stale persist.danpung.cp.vehicle value keeps live telemetry.
            for (String stale : new String[] { "0", " 0 ", "off", "OFF", "1", "on", "", null }) {
                android.os.SystemProperties.set("persist.danpung.cp.vehicle", stale);
                check(CarPlayPolicy.vehicleTelemetryOn(), "retired cp.vehicle=" + stale + " keeps telemetry on");
                Map<Object, Object> again = sendOp(vs, "readRequest", Arrays.asList(1538L, 1541L, 1543L));
                Map<Object, Object> againVals = (Map<Object, Object>) again.get("values");
                check(!again.containsKey("errors")
                        && Long.valueOf(77L).equals(OpackCodec.asLong(againVals.get(1538L)))
                        && Boolean.FALSE.equals(againVals.get(1543L)),
                        "retired cp.vehicle=" + stale + " keeps measured telemetry");
            }

            shouldThrow[0] = true;
            Map<Object, Object> threwRead = sendOp(vs, "readRequest", telemetryIids);
            check(!threwRead.containsKey("values"), "throwing source omits all telemetry values");
            Map<Object, Object> threwErrs = (Map<Object, Object>) threwRead.get("errors");
            for (Long iid : telemetryIids) {
                check(Long.valueOf(VehicleState.NO_VALUE).equals(OpackCodec.asLong(threwErrs.get(iid))),
                        "throwing source reverts iid " + iid + " to NO_VALUE");
            }

            shouldThrow[0] = false;
            current[0] = CpVehicleTelemetry.Readings.EMPTY;
            Map<Object, Object> emptyRead = sendOp(vs, "readRequest", telemetryIids);
            check(!emptyRead.containsKey("values"), "EMPTY source omits all telemetry values");
            Map<Object, Object> emptyErrs = (Map<Object, Object>) emptyRead.get("errors");
            for (Long iid : telemetryIids) {
                check(Long.valueOf(VehicleState.NO_VALUE).equals(OpackCodec.asLong(emptyErrs.get(iid))),
                        "EMPTY source reverts iid " + iid + " to NO_VALUE");
            }
        } finally {
            RuntimeFixture.resetTelemetry();
            android.os.SystemProperties.set("persist.danpung.cp.vehicle", savedProp);
        }
    }

    static void testDisplaySequence() throws Exception {
        final List<String> rows = Collections.synchronizedList(new ArrayList<String>());
        CpLayoutDiag.reset();
        CpLayoutDiag.dispSink = new CpLayoutDiag.Sink() {
            public void line(String text) {
                rows.add(text);
                if (rows.size() == 1) CpLayoutDiag.cpDispStage5(2, 3, 4, 5, 6);
            }
            public void prop(String name, String value) { rows.add("unexpected property"); }
        };
        try {
            int[] frame = {1,2,3,4,5,6,7,8,9};
            CpLayoutDiag.frame(frame, 42);
            CpLayoutDiag.frame(frame, 42);
            check(rows.size() == 2 && rows.get(0).equals(
                    "cpdisp v=1 seq=1 stage=1 src=1 mode=2 ch=5 rf=9 v4=6 v6=7 bytes=8 id=42"),
                    "one sequence per distinct frame");
            check(rows.get(1).equals("cpdisp v=1 seq=2 stage=5 ev=2 ssn=3 rx=4 tx=5 pref=6"),
                    "a nested diagnostic owns its own snapshot");
            Thread[] writers = new Thread[4];
            for (int i = 0; i < writers.length; i++) {
                final int lane = i;
                writers[i] = new Thread(new Runnable() {
                    public void run() {
                        for (int j=0; j<128; j++) CpLayoutDiag.cpDispStage4(lane, j, 2, 1, 1, lane*1000+j);
                    }
                });
                writers[i].start();
            }
            for (Thread writer : writers) writer.join();
            check(rows.size() == 514, "every diagnostic published");
            java.util.Set<String> unique = new java.util.HashSet<String>();
            for (int i=2; i<rows.size(); i++) {
                String prefix = "cpdisp v=1 seq=" + (i+1) + " ";
                check(rows.get(i).startsWith(prefix), "serialized diagnostic sequence");
                unique.add(rows.get(i).substring(prefix.length()));
            }
            for (int lane=0; lane<4; lane++) for (int j=0; j<128; j++) {
                check(unique.remove("stage=4 lane="+lane+" op="+j+" iids=2 ok=1 miss=1 bytes="+(lane*1000+j)),
                        "one payload per producer callback");
            }
            check(unique.isEmpty(), "no foreign diagnostic");
        } finally {
            CpLayoutDiag.dispSink = null;
            CpLayoutDiag.reset();
        }
    }

    static void testOpackBackReferenceBombDefense() {
        // The transfer header is local to Android. Never put unused capacity
        // on the wire or consume an incomplete declaration as raw OPACK.
        int[] prefix = {0x44500003, 1, 6, 0, 1, -1, -1, -1};
        byte[] pool = {65, -1, -1, -1};
        check(Arrays.equals(new byte[]{0x41,65}, DCarPlayBridge.opackEncode(prefix, pool)),
                "ignore all slack after the declared OPACK transfer");
        check(Arrays.equals(new byte[]{34,65,34}, DCarPlayBridge.opackView(0,prefix,pool)),
                "do not render unused bytes");
        check(Arrays.equals(new byte[]{0x41,65}, DCarPlayBridge.opackEncode(
                new int[]{6,0,1}, new byte[]{65})), "exact-size OPACK transfer");
        for (int[] bad : new int[][] {
                {0x44500003,0,6,0,1}, {0x44500003,-1,6,0,1}, {0x44500003,5,6,0,1},
                {0x44500006,1,6,0,1}, {0x44500002,1,6,0,1}, {0x44500003,1,6,1,1},
                {0x44500003,1}, {0x44500000,1,6,0,1}, {0x44540003,1,6,0,1}}) {
            check(DCarPlayBridge.opackEncode(bad, pool) == null, "invalid packed word or pool length");
            check(DCarPlayBridge.opackView(0,bad, pool) == null, "invalid view prefix or field span");
        }
        byte[] original = {0x41, 'Q'};
        OpackCodec.Raw raw = new OpackCodec.Raw(original);
        byte[] response = OpackCodec.reply(1, 7L, raw, null);
        check(Arrays.equals(OpackCodec.encode(Arrays.asList(raw,"second")),
                OpackCodec.encode(Arrays.asList("Q","second"))), "catalog followed by another field");
        check(Arrays.equals(original,new byte[]{0x41,'Q'}) &&
                Arrays.equals(response,OpackCodec.reply(1, 7L, raw, null)), "raw catalog never mutated");
        List<?> alias = (List<?>) OpackCodec.decode(new byte[]{
                (byte) 0xd3, 0x71, 7, (byte) 0xa0, (byte) 0xc1, 0});
        check(alias.get(0) == alias.get(1) && alias.get(0) == alias.get(2),
                "short and extended references use the original data object");
        check("[opacktrue, <2 bytes fa0b>]".equals(Opack.show(Arrays.asList(new byte[]{1}, new byte[]{-6, 11}))),
                "embedded OPACK and opaque data have distinct diagnostics");
        Map<Object,Object> ordered = VehicleState.dict("first", Arrays.asList(1L,new byte[]{2}), "n", -0.0);
        Map<Object,Object> again = VehicleState.dict("first", Arrays.asList(1L,new byte[]{2}), "n", -0.0);
        check(VehicleState.same(ordered,again),"same nested bytes by content");
        check(!VehicleState.same(ordered,VehicleState.dict("n",-0.0,"first",ordered.get("first"))),"entry order");
        again.put("first", Arrays.asList(1,new byte[]{2}));
        check(!VehicleState.same(ordered,again),"Integer is not an OPACK Long");
        check(!VehicleState.same(new byte[]{1,2},new byte[]{2,1}),"ordered data");
        byte[] big = new byte[OpackCodec.MAX_OUTPUT_BYTES / 2 + 1];
        check(VehicleState.same(big,big.clone()),"separate comparison budgets for each data value");
        List<Integer> repeated = java.util.Collections.nCopies(OpackCodec.MAX_VISITS - 1, Integer.valueOf(23));
        check(VehicleState.same(repeated,new ArrayList<Integer>(repeated)),"separate OPACK visit budgets");
        check(!VehicleState.same(repeated,repeated.subList(1,repeated.size())),"different list lengths");
        check(!VehicleState.same(new byte[0],new byte[]{0}),"empty data starts at zero");
        check(!VehicleState.same(Arrays.asList("FB"), Arrays.asList("Ea")), "Java hash collision");
        check("{\"first\": [1, opackfalse], \"n\": -0.0}".equals(Opack.show(ordered)), "nested numeric render");
        List<Object> edges = Arrays.<Object>asList(Long.MIN_VALUE, Long.MAX_VALUE, -0.0, Double.NaN,
                Double.NEGATIVE_INFINITY, -2L, 17.375, 1.0e-44, 0L);
        check(edges.toString().equals(Opack.show(edges)), "integer extremes and Dalvik decimal spelling");
        check(Opack.text(new byte[]{-1,4,0}) == null, "short decimal marker");
        check("5 items".equals(VehicleState.shown(Arrays.asList(1,2,3,4,5)))
                && "1 B".equals(VehicleState.shown(new byte[]{1})), "bounded status summaries");
        List<Object> cycle = new ArrayList<Object>();
        cycle.add(cycle);
        check(Opack.show(cycle)==null && !VehicleState.same(cycle,again),"cyclic value is rejected");
        for (byte[] malformed : new byte[][] {
                {(byte) 0xe1, 4}, {0x41, (byte) 0xff}, {(byte) 0xc1, 0}, {4, 1}}) {
            try {
                OpackCodec.decode(malformed);
                throw new AssertionError("malformed OPACK was materialized");
            } catch (IllegalArgumentException expected) {
                check(true, "invalid structure or UTF-8, foreign reference or trailing bytes");
            }
        }
        try {
            OpackCodec.encode(cycle);
            throw new AssertionError("cyclic list must be rejected before serialization");
        } catch (IllegalArgumentException expected) {
            check("deep".equals(expected.getMessage()), "encoding has a traversal limit");
        }

        // 1. Output byte budget bomb (> 2 MiB from ~2.5 KB packet using 0xA0 back-references)
        ByteArrayOutputStream byteBomb = new ByteArrayOutputStream();
        byteBomb.write(0xDF); // open array
        byteBomb.write(0x92); // 2-byte LE data length = 1024
        byteBomb.write(0x00);
        byteBomb.write(0x04);
        byte[] kb = new byte[1024];
        Arrays.fill(kb, (byte) 0x5A);
        byteBomb.write(kb, 0, kb.length);
        for (int i = 0; i < 2500; i++) {
            byteBomb.write(0xA0); // reference seen[0] (1024 B + 16 B overhead each)
        }
        byteBomb.write(0x03);
        try {
            OpackCodec.decode(byteBomb.toByteArray());
            throw new AssertionError("0xA0 byte amplification bomb must be rejected");
        } catch (IllegalArgumentException expected) {
            check(expected.getMessage() != null && expected.getMessage().contains("budget"),
                    "byte bomb rejected with budget error: " + expected.getMessage());
        }

        // 2. Visit budget bomb (> MAX_VISITS = 32,768 using 0xA0 back-references to a 1-byte string)
        ByteArrayOutputStream visitBomb = new ByteArrayOutputStream();
        visitBomb.write(0xDF); // open array (visit 1)
        visitBomb.write(0x41); // 1-byte string "a" -> seen[0] (visit 2)
        visitBomb.write('a');
        for (int i = 0; i < OpackCodec.MAX_VISITS; i++) {
            visitBomb.write(0xA0); // each item visits value() -> exceeds 32,768 well under 2 MiB output budget
        }
        visitBomb.write(0x03);
        try {
            OpackCodec.decode(visitBomb.toByteArray());
            throw new AssertionError("0xA0 visit bomb must be rejected");
        } catch (IllegalArgumentException expected) {
            check("opack visit budget exceeded".equals(expected.getMessage()),
                    "visit bomb rejected with visit budget error: " + expected.getMessage());
        }
    }

    /** Phone-side encrypted duplex helper for loopback VsChannel/ThemeChannels sockets. */
    private static final class PhoneStream implements AutoCloseable {
        final Socket socket;
        final InputStream in;
        final OutputStream out;
        final ChaChaPoly cipher;

        PhoneStream(String host, int port, byte[] carKeys64) throws IOException {
            // Car keys64: [0..32] = car readKey (phone writeKey), [32..64] = car writeKey (phone readKey).
            byte[] phoneReadKey = Arrays.copyOfRange(carKeys64, 32, 64);
            byte[] phoneWriteKey = Arrays.copyOfRange(carKeys64, 0, 32);
            this.cipher = new ChaChaPoly(phoneReadKey, phoneWriteKey);
            this.socket = new Socket();
            this.socket.connect(new InetSocketAddress(host, port), 3000);
            this.socket.setSoTimeout(3000);
            this.in = socket.getInputStream();
            this.out = socket.getOutputStream();
        }

        void sendPackage(int kind, int type, long token, byte[] body) throws IOException {
            byte[] pkg = VsChannel.pack(kind, type, token, body);
            byte[] sealed = cipher.seal(pkg);
            out.write(sealed);
            out.flush();
        }

        byte[] readPackage() throws IOException {
            ByteArrayOutputStream plain = new ByteArrayOutputStream();
            while (true) {
                byte[] head = new byte[2];
                readExact(in, head, 0, 2);
                int n = (head[0] & 0xff) | ((head[1] & 0xff) << 8);
                byte[] frame = new byte[2 + n + 16];
                frame[0] = head[0];
                frame[1] = head[1];
                readExact(in, frame, 2, n + 16);
                int used = cipher.open(frame, frame.length, plain);
                check(used == frame.length, "phone authenticated car frame");
                byte[] have = plain.toByteArray();
                if (have.length >= VsChannel.HEADER) {
                    int size = VsChannel.be32(have, 0);
                    if (have.length >= size) {
                        check(have.length == size, "exact package boundary");
                        return have;
                    }
                }
            }
        }

        @Override
        public void close() {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static void readExact(InputStream in, byte[] buf, int off, int len) throws IOException {
        int got = 0;
        while (got < len) {
            int n = in.read(buf, off + got, len - got);
            if (n < 0) throw new IOException("unexpected EOF after " + got + "/" + len);
            got += n;
        }
    }

    private static InetAddress findHostSiteLocalIpv4(InetAddress exclude) {
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            if (ifaces == null) return null;
            while (ifaces.hasMoreElements()) {
                NetworkInterface nif = ifaces.nextElement();
                if (!nif.isUp() || nif.isLoopback()) continue;
                Enumeration<InetAddress> addrs = nif.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a instanceof Inet4Address && a.isSiteLocalAddress() && !VsChannel.sameIp(a, exclude)) {
                        return a;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static byte[] uiSyncEnvelope(String uuid, long type, long ssn, long psn, Map<String, Object> cmd) {
        Map<String, Object> h = new LinkedHashMap<String, Object>();
        h.put("type", Long.valueOf(type));
        h.put("ssn", Long.valueOf(ssn));
        h.put("psn", Long.valueOf(psn));
        h.put("version", Long.valueOf(2L));
        if (cmd != null) h.put("data", Bplist.encode(cmd));
        Map<String, Object> frame = new LinkedHashMap<String, Object>();
        frame.put("displayUUID", uuid);
        frame.put("data", Bplist.encode(h));
        return OpackCodec.encode(frame);
    }

    private static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) deleteTree(c);
        }
        f.delete();
    }

    @SuppressWarnings("unchecked")
    private static int startFields(byte[] frame) {
        check(frame != null && frame.length >= 6 && frame[4] == 0x43 && frame[5] == 1
                && ((frame[2] & 255) * 256 + (frame[3] & 255)) == frame.length, "0x4301 frame length");
        int fields = 0;
        for (int pos = 6; pos < frame.length;) {
            check(pos + 4 <= frame.length, "complete parameter header");
            int n = (frame[pos] & 255) * 256 + (frame[pos + 1] & 255);
            int tag = (frame[pos + 2] & 255) * 256 + (frame[pos + 3] & 255);
            check(n >= 4 && n <= frame.length - pos && tag >= 1 && tag <= 7
                    && (fields & (1 << tag)) == 0, "bounded unique parameter");
            fields |= 1 << tag;
            pos += n;
        }
        return fields;
    }

    static void testVsChannelThemeChannelsAndProactiveDiagnostics() throws Exception {
        File tempRoot = Files.createTempDirectory("vs-hardening-").toFile();
        File filesDir = new File(tempRoot, "files");
        File procNet = new File(tempRoot, "proc-net");
        File climateFlag = new File(tempRoot, "cpclimate.on");
        File themeFlag = new File(tempRoot, "cptheme.on");
        check(filesDir.mkdirs() && procNet.mkdirs() && climateFlag.createNewFile() && themeFlag.createNewFile(),
                "temp fixtures created");

        File savedProcNet = VsChannel.procNetDir;
        File savedClimateDir = DanpungClimate.dir;
        File savedClimateFlag = DanpungClimate.activeClimateFlag;
        File savedThemeFlag = DanpungClimate.activeThemeFlag;
        int savedCarplayOverride = DanpungClimate.carplayOverride;
        String savedRail = DanpungClimate.rail;
        String savedClimateProp = android.os.SystemProperties.get(DanpungClimate.PROP_ON);
        String savedThemeProp = android.os.SystemProperties.get(DanpungClimate.PROP_THEME);

        final List<String> cpDispLines = Collections.synchronizedList(new ArrayList<String>());
        final List<String> vsLogs = Collections.synchronizedList(new ArrayList<String>());
        VehicleState[] sharedState = new VehicleState[1];
        VsChannel[] lanes = new VsChannel[2];
        ServerSocket themeServer = null;
        Thread themeAcceptThread = null;
        HostDCarPlayBridgeTest.KeyRingHandle keyRing = null;

        try {
            CpStreamBridgeFixture.install();
            VsChannel.procNetDir = procNet;
            VsChannel.clearSessionPeer();

            DanpungClimate.dir = filesDir;
            DanpungClimate.activeClimateFlag = climateFlag;
            DanpungClimate.activeThemeFlag = themeFlag;
            DanpungClimate.projectionWidthPx = 1920;
            DanpungClimate.carplayOverride = 1;
            DanpungClimate.rail = null;
            android.os.SystemProperties.set(DanpungClimate.PROP_ON, "1");
            android.os.SystemProperties.set(DanpungClimate.PROP_THEME, "1");

            CpLayoutDiag.reset();
            CpLayoutDiag.testWanted = 1;
            CpLayoutDiag.dispSink = new CpLayoutDiag.Sink() {
                @Override
                public void line(String text) {
                    cpDispLines.add(text);
                }

                @Override
                public void prop(String key, String value) {
                }
            };
            CpLayoutDiag.attached(filesDir, false);

            // Stage 1 cpdisp via StartSession.build with synthetic sensitive tokens that MUST NEVER leak
            Files.write(new File(filesDir, "cpc-airplay").toPath(),
                    ("deviceID=AA:BB:CC:DD:EE:FF\n"
                            + "pi=12345678-1234-1234-1234-123456789abc\n"
                            + "sourceVersion=366.0\n").getBytes(StandardCharsets.UTF_8));
            FakeExternalApLease lease = new FakeExternalApLease();
            StartSession.testExternalLease = lease;
            int[] frameFacts = new int[9];
            byte[] startFrame = StartSession.build(null, filesDir, frameFacts);
            check(startFrame != null && startFrame.length > 6, "StartSession frame built");
            check(startFields(startFrame) == 0xfe, "signed S2 frame");
            check(startFields(StartSession.build(null, filesDir, frameFacts, false)) == 0x7e,
                    "assetless S1 frame retains SDK and omits asset");
            CpLayoutDiag.frame(frameFacts, 1);

            // Install one-shot in-memory KeyRing in DCarPlayBridge
            int packedLayout = (127 << 22) | CpClimateCatalog.ALL;
            keyRing = HostDCarPlayBridgeTest.installKeyRingForTest(new File(tempRoot, "bridge"), packedLayout);

            final CountDownLatch vsListening = new CountDownLatch(2);
            VsChannel.Log vsLogger = new VsChannel.Log() {
                @Override
                public void log(String m) {
                    vsLogs.add(m);
                }
            };
            lanes[0] = new VsChannel(0, filesDir, vsLogger, sharedState, lanes, new Runnable() {
                @Override
                public void run() {
                    vsListening.countDown();
                }
            });
            lanes[1] = new VsChannel(1, filesDir, vsLogger, sharedState, lanes, new Runnable() {
                @Override
                public void run() {
                    vsListening.countDown();
                }
            });
            lanes[0].start();
            lanes[1].start();
            check(vsListening.await(3, TimeUnit.SECONDS), "VsChannel 7130 & 7131 listening");

            // 1. Expected peer IP gate: refuses 192.168.43.99 when expected is 192.168.43.20 BEFORE consuming KeyRing keys!
            InetAddress expectedPeer = InetAddress.getByName("192.168.43.20");
            InetAddress foreignPeer = InetAddress.getByName("192.168.43.99");
            InetAddress publicPeer = InetAddress.getByName("8.8.8.8");
            RuntimeFixture.pinPeer(expectedPeer);

            Socket foreignSocket = new Socket() {
                @Override
                public InetAddress getInetAddress() {
                    return foreignPeer;
                }
            };
            Socket matchingSocket = new Socket() {
                @Override
                public InetAddress getInetAddress() {
                    return expectedPeer;
                }
            };
            Socket publicSocket = new Socket() {
                @Override
                public InetAddress getInetAddress() {
                    return publicPeer;
                }
            };
            check(!VsChannel.acceptFrom(foreignSocket) && !VsChannel.localPeer(foreignSocket),
                    "192.168.43.99 refused when expected is 192.168.43.20");
            check(VsChannel.acceptFrom(matchingSocket) && VsChannel.localPeer(matchingSocket),
                    "192.168.43.20 accepted");
            check(!VsChannel.acceptFrom(publicSocket), "public IP refused");

            // If this host has a site-local IPv4 != 192.168.43.20, exercise live TCP connect -> acceptFrom refusal!
            InetAddress hostSiteIp = findHostSiteLocalIpv4(expectedPeer);
            if (hostSiteIp != null) {
                Socket rogue = new Socket();
                try {
                    rogue.connect(new InetSocketAddress(hostSiteIp, VsChannel.PORT), 2000);
                    rogue.setSoTimeout(2000);
                    // Server immediately closes rogue socket before calling serve()/readKeys()
                    int b = rogue.getInputStream().read();
                    check(b == -1, "rogue site-local socket immediately closed by VsChannel");
                    lanRefusal = true;
                } finally {
                    try { rogue.close(); } catch (IOException ignored) { }
                }
            }
            check(keyRing.takes(0) == 0 && keyRing.takes(1) == 0 && keyRing.takes(3) == 0,
                    "refused non-matching peer consumed ZERO KeyRing keys");

            // 2. End-to-end encrypted VsChannel (7130 & 7131) session over loopback using the unconsumed KeyRing keys!
            Files.write(new File(filesDir, CpLayoutDiag.REC_ADMIT).toPath(),
                    "1 1 1 2 2 1 1 2 15 0 1\n".getBytes(StandardCharsets.US_ASCII));
            Files.write(new File(filesDir, CpLayoutDiag.REC_INFO).toPath(),
                    "2 1200 2 1 0 1920 720 300 112 2 1 1 1 0 3 1 1 1\n".getBytes(StandardCharsets.US_ASCII));
            Files.write(new File(filesDir, CpLayoutDiag.REC_SETUP).toPath(),
                    "2 15 15 1 1 3 1 7 1 1 1 1 1 0\n".getBytes(StandardCharsets.US_ASCII));
            Files.write(new File(filesDir, CpLayoutDiag.REC_STREAMS).toPath(),
                    "2 11 1 1 1 1 0 0 1 1\n".getBytes(StandardCharsets.US_ASCII));
            Files.write(new File(filesDir, CpLayoutDiag.REC_DIPLAY).toPath(),
                    "1 2 1920 720 300 112 100 0 60 6\n".getBytes(StandardCharsets.US_ASCII));
            // SETUP->/info already completed on the native thread when Java sees this session.
            String oldSetup = "2 7 5 1 0 3 0 4 1 1 1 1 1 0\n";
            File prevSetup = new File(filesDir, CpLayoutDiag.REC_SETUP + ".prev");
            Files.write(prevSetup.toPath(), oldSetup.getBytes(StandardCharsets.US_ASCII));
            CpLayoutDiag.prepareNextSession();
            CpLayoutDiag.sessionCreated();
            check(CpLayoutDiag.hasMatchingSetup(1), "Java bootstrap preserves the current native SETUP");

            try (PhoneStream lane0 = new PhoneStream("127.0.0.1", VsChannel.PORT, keyRing.laneKey(0));
                 PhoneStream lane1 = new PhoneStream("127.0.0.1", VsChannel.PORT + 1, keyRing.laneKey(1))) {
                // SYNC ping -> REPLY on both lanes proves KeyRing take + ChaCha20-Poly1305 init
                lane0.sendPackage(VsChannel.SYNC, 0, 0x1122334455667788L, new byte[0]);
                byte[] syncReply0 = lane0.readPackage();
                check(VsChannel.be32(syncReply0, 4) == VsChannel.REPLY, "lane 0 encrypted SYNC/REPLY");

                lane1.sendPackage(VsChannel.SYNC, 0, 0x8877665544332211L, new byte[0]);
                byte[] syncReply1 = lane1.readPackage();
                check(VsChannel.be32(syncReply1, 4) == VsChannel.REPLY, "lane 1 encrypted SYNC/REPLY");
                check(keyRing.takes(0) == 1 && keyRing.takes(1) == 1, "KeyRing lanes 0 & 1 consumed once");

                // configRequest over encrypted lane 0
                byte[] cfgReq = VehicleState.wrap(VehicleState.dict(
                        "command", "configRequest", "transactionID", Long.valueOf(1L), "values", Collections.emptyList()));
                lane0.sendPackage(VsChannel.ASYNC, VsChannel.COMMAND, 0L, cfgReq);
                byte[] cfgPkg = lane0.readPackage();
                Map<Object, Object> cfgOuter = (Map<Object, Object>) OpackCodec.decode(
                        Arrays.copyOfRange(cfgPkg, VsChannel.HEADER, cfgPkg.length));
                Map<Object, Object> cfgBody = (Map<Object, Object>) OpackCodec.decode((byte[]) cfgOuter.get("pluginData"));
                check("configResponse".equals(cfgBody.get("command")), "encrypted lane 0 configResponse");

                // readRequest over encrypted lane 1
                byte[] readReq = VehicleState.wrap(VehicleState.dict(
                        "command", "readRequest", "transactionID", Long.valueOf(2L),
                        "values", Arrays.asList(1284L, 521L)));
                lane1.sendPackage(VsChannel.ASYNC, VsChannel.COMMAND, 0L, readReq);
                byte[] readPkg = lane1.readPackage();
                Map<Object, Object> readOuter = (Map<Object, Object>) OpackCodec.decode(
                        Arrays.copyOfRange(readPkg, VsChannel.HEADER, readPkg.length));
                Map<Object, Object> readBody = (Map<Object, Object>) OpackCodec.decode((byte[]) readOuter.get("pluginData"));
                check("0.9.7-r4".equals(((Map<Object, Object>) readBody.get("values")).get(1284L))
                        && Long.valueOf(VehicleState.NO_VALUE).equals(
                                OpackCodec.asLong(((Map<Object, Object>) readBody.get("errors")).get(521L))),
                        "encrypted lane 1 readResponse with 0.9.7-r4 and -6727");

                // 3. > 0x4000 encrypted frame header (0x4001) on VsChannel is immediately rejected!
                lane0.out.write(new byte[] { 0x01, 0x40 });
                lane0.out.flush();
                int eof = lane0.in.read();
                check(eof == -1, "VsChannel immediately closes connection on 0x4001 (> 0x4000) frame header");
            }

            // 4. Loopback encrypted ThemeChannels (port 7135) session + > 0x4000 rejection!
            final ThemeChannels.Count syncCount = new ThemeChannels.Count();
            final List<IOException> themeErrors = Collections.synchronizedList(new ArrayList<IOException>());
            themeServer = new ServerSocket();
            themeServer.setReuseAddress(true);
            try {
                themeServer.bind(new InetSocketAddress("127.0.0.1", 7135));
            } catch (IOException busy7135) {
                themeServer.bind(new InetSocketAddress("127.0.0.1", 0));
            }
            final ServerSocket activeThemeServer = themeServer;
            final CountDownLatch firstThemeDone = new CountDownLatch(1);
            final CountDownLatch secondThemeDone = new CountDownLatch(1);
            themeAcceptThread = new Thread("test-theme-7135") {
                @Override
                public void run() {
                    for (int round = 0; round < 2; round++) {
                        Socket accepted = null;
                        try {
                            accepted = activeThemeServer.accept();
                            accepted.setSoTimeout(3000);
                            ThemeChannels.serveSync(accepted, filesDir, syncCount);
                        } catch (IOException e) {
                            themeErrors.add(e);
                        } finally {
                            if (accepted != null) VsChannel.close(accepted);
                            if (round == 0) firstThemeDone.countDown();
                            else secondThemeDone.countDown();
                        }
                    }
                }
            };
            themeAcceptThread.setDaemon(true);
            themeAcceptThread.start();

            try (PhoneStream syncPhone = new PhoneStream("127.0.0.1", themeServer.getLocalPort(), keyRing.laneKey(3))) {
                // RESET -> 1 reply
                syncPhone.sendPackage(VsChannel.ASYNC, VsChannel.COMMAND, 0L,
                        uiSyncEnvelope("Cluster_Display", 0L, 0L, 1L, null));
                byte[] resetPkg = syncPhone.readPackage();
                check(VsChannel.be32(resetPkg, 4) == VsChannel.ASYNC, "ThemeChannels encrypted RESET reply");

                // RESET_COMPLETE -> 3 replies (RESET_COMPLETE, 0x11 allow=true, 0x07 tokenID=4711)
                syncPhone.sendPackage(VsChannel.ASYNC, VsChannel.COMMAND, 0L,
                        uiSyncEnvelope("Cluster_Display", 1L, 1L, 2L, null));
                for (int r = 0; r < 3; r++) {
                    byte[] rcPkg = syncPhone.readPackage();
                    check(VsChannel.be32(rcPkg, 4) == VsChannel.ASYNC, "ThemeChannels RESET_COMPLETE reply #" + r);
                }

                // COMMAND 0x13 (19) with preference=2 -> ACK + stage=5 ev=2
                Map<String, Object> prefData = new LinkedHashMap<String, Object>();
                prefData.put("preference", Long.valueOf(2L));
                Map<String, Object> cmd19 = new LinkedHashMap<String, Object>();
                cmd19.put("type", Long.valueOf(19L));
                cmd19.put("data", prefData);
                syncPhone.sendPackage(VsChannel.ASYNC, VsChannel.COMMAND, 0L,
                        uiSyncEnvelope("Cluster_Display", 2L, 1L, 3L, cmd19));
                byte[] ackPkg = syncPhone.readPackage();
                check(VsChannel.be32(ackPkg, 4) == VsChannel.ASYNC, "ThemeChannels 0x13 COMMAND_ACK");
            }
            check(firstThemeDone.await(3, TimeUnit.SECONDS), "first ThemeChannels session finished cleanly");
            check(syncCount.key == 1 && syncCount.ready == 1 && syncCount.resets == 1 && syncCount.messages == 3,
                    "ThemeChannels counts tracked encrypted uiSync session");
            check(keyRing.takes(3) == 1, "ThemeChannels consumed lane 3 key once");

            // Rearm lane 3 key and verify > 0x4000 (0x4001) frame header rejection on ThemeChannels!
            keyRing.rearmLane(3);
            try (Socket badTheme = new Socket()) {
                badTheme.connect(new InetSocketAddress("127.0.0.1", themeServer.getLocalPort()), 3000);
                badTheme.setSoTimeout(3000);
                badTheme.getOutputStream().write(new byte[] { 0x01, 0x40 });
                badTheme.getOutputStream().flush();
                check(secondThemeDone.await(3, TimeUnit.SECONDS), "ThemeChannels 0x4001 handler finished");
            }
            check(!themeErrors.isEmpty()
                    && themeErrors.get(themeErrors.size() - 1).getMessage() != null
                    && themeErrors.get(themeErrors.size() - 1).getMessage().contains("0x4000"),
                    "ThemeChannels immediately rejected 0x4001 (> 0x4000) frame header");

            // 5. Session records (danpung-cpc.{admit,info,setup,streams,diplay,vs}) preservation & .prev rotation!
            CpLayoutDiag.sessionStarted(1, null);
            check(CpLayoutDiag.wirelessSession(), "active wireless lifecycle");
            CpLayoutDiag.sessionEnded(1, null, 0L, 1, 0);
            check(!CpLayoutDiag.wirelessSession(), "stale S2 cannot hide the next panel");
            VsChannel.endSession(sharedState, lanes);

            String[] recordNames = {
                CpLayoutDiag.REC_ADMIT, CpLayoutDiag.REC_INFO, CpLayoutDiag.REC_SETUP,
                CpLayoutDiag.REC_STREAMS, CpLayoutDiag.REC_DIPLAY, CpLayoutDiag.REC_VS
            };
            Map<String, String> session1Contents = new LinkedHashMap<String, String>();
            for (String name : recordNames) {
                File f = new File(filesDir, name);
                check(f.isFile() && f.length() > 0, name + " preserved on disk after sessionEnded / endSession");
                session1Contents.put(name, new String(Files.readAllBytes(f.toPath()), StandardCharsets.US_ASCII));
            }
            check(session1Contents.get(CpLayoutDiag.REC_VS).startsWith("1 1 3 "),
                    "danpung-cpc.vs recorded gen=1 boundLanes=3: " + session1Contents.get(CpLayoutDiag.REC_VS));

            // A new Java callback can race ahead of the next native/VS generation.
            CpLayoutDiag.sessionCreated();
            for (String name : recordNames) {
                File current = new File(filesDir, name);
                String currentText = new String(Files.readAllBytes(current.toPath()), StandardCharsets.US_ASCII);
                check(session1Contents.get(name).equals(currentText), "Java preserves producer-owned " + name);
            }
            check(oldSetup.equals(new String(Files.readAllBytes(prevSetup.toPath()), StandardCharsets.US_ASCII)),
                    "Java preserves the previous native generation");

            // Also verify VsChannel.openSession() independently rotates danpung-cpc.vs -> danpung-cpc.vs.prev
            VehicleState gen2 = lanes[0].openSession();
            check(gen2 != null, "gen 2 VehicleState opened");
            String gen2Vs = new String(Files.readAllBytes(new File(filesDir, CpLayoutDiag.REC_VS).toPath()),
                    StandardCharsets.US_ASCII);
            VsChannel.endSession(sharedState, lanes);
            VehicleState gen3 = lanes[0].openSession();
            check(gen3 != null && gen3.sessionGen > gen2.sessionGen, "gen 3 VehicleState opened");
            String prevAfterGen3 = new String(Files.readAllBytes(new File(filesDir, VsChannel.VS_PREV_FILE).toPath()),
                    StandardCharsets.US_ASCII);
            check(gen2Vs.equals(prevAfterGen3), "VsChannel.openSession() rotated gen 2 danpung-cpc.vs to .prev");

            // 6. Verify cpdisp v=1 stage=1..5 strict key=int grammar & zero sensitive tokens!
            boolean[] seenStages = new boolean[6];
            String[] sensitiveTokens = {
                "192.168.", "127.0.0.1", "AA:BB:CC:DD:EE:FF", "aa:bb:cc:dd:ee:ff",
                "MySecretHotspotSSID", "SuperSecretPassphrase123", "12345678-1234",
                "Cluster_Display", "iphone"
            };
            synchronized (cpDispLines) {
                check(!cpDispLines.isEmpty(), "cpdisp lines emitted");
                for (String line : cpDispLines) {
                    check(CPDISP_GRAMMAR.matcher(line).matches(), "strict cpdisp grammar: " + line);
                    for (int st = 1; st <= 5; st++) {
                        if (line.contains(" stage=" + st + " ")) seenStages[st] = true;
                    }
                    for (String secret : sensitiveTokens) {
                        check(!line.contains(secret), "cpdisp leaked sensitive token " + secret + ": " + line);
                    }
                }
            }
            for (int st = 1; st <= 5; st++) {
                check(seenStages[st], "observed cpdisp v=1 stage=" + st);
            }
        } finally {
            if (themeServer != null) {
                try { themeServer.close(); } catch (IOException ignored) { }
            }
            if (themeAcceptThread != null) {
                themeAcceptThread.join(2000);
            }
            VsChannel.endSession(sharedState, lanes);
            for (VsChannel ch : lanes) {
                if (ch != null) {
                    ch.stopListener();
                    try { ch.join(2000); } catch (InterruptedException ignored) { }
                }
            }
            if (keyRing != null) keyRing.close();
            CpStreamBridgeFixture.uninstall();
            RuntimeFixture.resetTelemetry();
            RuntimeFixture.pinPeer(null);
            VsChannel.clearSessionPeer();
            VsChannel.procNetDir = savedProcNet;
            StartSession.testExternalLease = null;
            StartSession.testExternalOwned = false;
            StartSession.testBuiltInAddresses = null;
            CpLayoutDiag.dispSink = null;
            CpLayoutDiag.sink = null;
            CpLayoutDiag.testWanted = -1;
            CpLayoutDiag.reset();
            RuntimeFixture.resetPolicy();
            DanpungClimate.dir = savedClimateDir;
            DanpungClimate.activeClimateFlag = savedClimateFlag;
            DanpungClimate.activeThemeFlag = savedThemeFlag;
            DanpungClimate.carplayOverride = savedCarplayOverride;
            DanpungClimate.rail = savedRail;
            RuntimeFixture.resetClimate();
            android.os.SystemProperties.set(DanpungClimate.PROP_ON, savedClimateProp);
            android.os.SystemProperties.set(DanpungClimate.PROP_THEME, savedThemeProp);
            deleteTree(tempRoot);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<Object, Object> decodeAsyncPluginBody(byte[] pkg) {
        check(VsChannel.be32(pkg, 4) == VsChannel.ASYNC, "expected ASYNC package");
        Map<Object, Object> outer = (Map<Object, Object>) OpackCodec.decode(
                Arrays.copyOfRange(pkg, VsChannel.HEADER, pkg.length));
        check(Long.valueOf(0L).equals(OpackCodec.asLong(outer.get("pluginID"))), "pluginID 0");
        return (Map<Object, Object>) OpackCodec.decode((byte[]) outer.get("pluginData"));
    }

    /** Real OPACK requests against the opt-in page, using the same vehicle fixture as periodic telemetry. */
    static void testDemoPage(File tempRoot) throws Exception {
        final String property = "persist.danpung.cp.demo";
        String saved = android.os.SystemProperties.get(property);
        String variant = VehicleState.variant;
        int width = DanpungClimate.projectionWidthPx;
        try {
            VehicleState.variant = "DBX";
            android.os.SystemProperties.set(property, "1");
            check(new VehicleState(QUIET, true, false, CpClimateCatalog.DEFAULT, 127, 73).demo == null, "S1 has no demo");
            android.os.SystemProperties.set(DanpungClimate.PROP_THEME, "1");
            check(new VehicleState(QUIET, true, true, CpClimateCatalog.DEFAULT, 127, 73).demo == null, "theme-only omits demo");
            DanpungClimate.projectionWidthPx = 1280;
            check(new VehicleState(QUIET, true, false, CpClimateCatalog.DEFAULT, 127, 73).demo == null, "split never has demo");
            DanpungClimate.projectionWidthPx = 1920;
            android.os.SystemProperties.set(property, "0");
            VehicleState old = new VehicleState(QUIET, true, false, CpClimateCatalog.DEFAULT, 127, 73);
            check(old.demo == null && !old.values.containsKey(777L), "default disabled");
            android.os.SystemProperties.set(property, "bad");
            check(new VehicleState(QUIET, true, false, CpClimateCatalog.DEFAULT, 127, 73).demo == null, "malformed property stays off");
            android.os.SystemProperties.set(property, "1");
            check(VehicleState.map(sendOp(old, "controlRequest", VehicleState.dict(778L, null))
                    .get("errors")).containsKey(778L), "a prior regular session never serves demo data");
            check(new VehicleState(QUIET, true, false).demo == null,
                    "requested DBX with no negotiated S2 grant must never publish the demo");
            testDemoAdmission(tempRoot);
            final List<String> trace = new ArrayList<String>();
            final VehicleState s = new VehicleState(new VsChannel.Log() {
                public void log(String m) {
                    if (m.startsWith("cpvehicle ")) trace.add(m);
                }
            }, true, false, CpClimateCatalog.DEFAULT, 127, 73);
            check(s.demo != null && "테크데모입니다.".equals(s.values.get(1292L)), "S2 enabled");
            check("IONIQ 5".equals(s.values.get(1283L)) && "2022 · Long Range".equals(s.values.get(1284L)),
                    "the real model and trim are displayed on first access");
            check(old.demo == null, "the old session stays unchanged");
            Map<Long, Map<Object, Object>> chars = collectCharacteristics(configAccessories(s));
            check(chars.containsKey(777L) && chars.containsKey(1324L) && chars.containsKey(1332L), "demo schema");
            check("DBX".equals(chars.get(770L).get("initialValue")), "keep the approved theme variant");
            check("car.fill".equals(s.values.get(1286L)), "safe prefetch symbol");
            s.car = new VehicleState.Car() {
                public void phoneWrote(VehicleState v, Map<Long, Object> sent, Map<Long, Object> now) {
                    throw new AssertionError("demo command reached a physical control");
                }
            };
            check("3D 보기 · 3D View".equals(s.values.get(1355L)) && chars.containsKey(CpDemoPage.VIEW),
                    "3D View is a dedicated Vehicle button");
            testViewButton(s, trace);
            sendOp(s,"registerRequest", Arrays.asList(1284L, 1286L, 1316L, 1324L, 1332L));
            sendOp(s, "writeRequest", VehicleState.dict(1316L, 1L));
            check(s.demo.advance(true).isEmpty(), "cannot animate without resources");
            check(s.demo.summary()[2] == 1 && String.valueOf(s.values.get(1284L)).contains("3D View"),
                    "separate missing archive from a missing subscription");
            check(VehicleState.map(sendOp(s, "controlRequest", VehicleState.dict(778L, 1L))
                    .get("errors")).containsKey(778L), "image request has no parameters");
            Map<Object, Object> answer = sendOp(s, "controlRequest", VehicleState.dict(778L, null));
            byte[] data = (byte[]) VehicleState.map(VehicleState.map(answer.get("values")).get(778L)).get("imageArchive");
            check(data.length < 32768 && data.length > 16384 && data[0] == 'P' && data[1] == 'K',
                    "archive within limit across multiple VS frames");
            check(Arrays.equals(data, expectedImages), "archive survives OPACK roundtrip");
            check(trace.contains("cpvehicle v=1 ev=1 lane=0 kind=1 flags=0"), "configuration request");
            check(trace.contains("cpvehicle v=1 ev=2 lane=0 kind=2 flags=0"), "symbol subscription");
            check(trace.contains("cpvehicle v=1 ev=3 lane=0 kind=5 flags=0"), "image reply ready");
            check(trace.contains("cpvehicle v=1 ev=4 lane=0 kind=1 flags=0"), "button request");
            int beforeHints = trace.size();
            Map<Object, Object> input = VehicleState.dict("command", "requestUI", "values",
                    VehicleState.dict("url", "https://example.invalid/punchThroughUI"));
            byte[] wire = VehicleState.wrap(input);
            for (int n = 0; n < 10; n++)
                check(s.handle(VehicleState.HIGH, wire).isEmpty(), "observation never handles a UI command");
            check(trace.size() == beforeHints + 1
                    && trace.contains("cpvehicle v=1 ev=6 lane=1 kind=0 flags=72"),
                    "no value scanning and no repeated records");
            check(s.handle(VehicleState.HIGH, VehicleState.wrap(VehicleState.dict("command", "unknown",
                    "values", Arrays.asList(VehicleState.dict("punchThroughUI",
                    VehicleState.dict("punchThroughIdentifier", "secret")))))).isEmpty(), "named hint is read only");
            check(trace.contains("cpvehicle v=1 ev=5 lane=1 kind=0 flags=6"),
                    "unknown presentation metadata is not an accepted action");
            int[] masks = s.demo.summary();
            check(masks.length == 3 && (masks[0] & (1 << 11)) != 0
                    && (masks[0] & (1 << 16)) != 0
                    && masks[1] == ((72 | 6) << 8)
                    && masks[2]==1, "session records local 3D and named hints on separate lanes");
            for (String line : trace) check(line.matches("cpvehicle v=1 ev=[1-8] lane=[01] kind=[0-7] flags=[0-9]{1,3}"),
                    "never log remote content");
            check(VehicleState.map(sendOp(s, "controlRequest", VehicleState.dict(778L, null))
                    .get("errors")).containsKey(778L), "bounded fetch retries");
            for (Object v : new Object[]{Boolean.TRUE, "1", -1L, 0L, 2L}) {
                Map<Object, Object> bad = sendOp(s, "writeRequest", VehicleState.dict(1316L, v));
                check(Long.valueOf(VehicleState.NO_VALUE).equals(VehicleState.map(bad.get("errors")).get(1316L)),
                        "only PerformAction accepted");
            }
            check(s.demo.advance(true).isEmpty(), "no queued invalid controls");
            sendOp(s, "writeRequest", VehicleState.dict(1316L, 1L));
            s.demo.advance(false);
            check(s.demo.advance(true).isEmpty() && (CpDemoData.SYMBOL + "0").equals(s.values.get(1286L)),
                    "no delayed start after moving");
            sendOp(s, "writeRequest", VehicleState.dict(1316L, 1L));
            for (int i = 1; i <= CpDemoData.VIEWS; ++i) {
                List<VehicleState.Out> tick = s.demo.advance(true);
                check(tick.size() == 1 && tick.get(0).message.length < 256, "one URI update per frame");
                check((CpDemoData.SYMBOL + i % CpDemoData.VIEWS).equals(s.values.get(1286L)), "turn sequence");
            }
            check(s.demo.advance(true).isEmpty(), "one revolution only");
            sendOp(s, "writeRequest", VehicleState.dict(1316L, 1L));
            sendOp(s, "writeRequest", VehicleState.dict(1316L, 1L));
            check(s.demo.advance(true).isEmpty(), "repeat press cancels a turn");
            sendOp(s, "writeRequest", VehicleState.dict(1324L, 1L));
            check(!s.demo.advance(true).isEmpty() && s.demo.advance(true).isEmpty(), "single step");
            sendOp(s, "writeRequest", VehicleState.dict(1332L, 1L));
            check(!s.demo.advance(true).isEmpty() && (CpDemoData.SYMBOL + "0").equals(s.values.get(1286L)),
                    "reset to front three quarters");
            sendOp(s, "writeRequest", VehicleState.dict(1316L, 1L));
            s.demo.advance(true);
            s.demo.advance(false);
            check(s.demo.advance(true).isEmpty(), "leaving P cancels remaining samples");
            check(Long.valueOf(0L).equals(s.values.get(1316L)), "button rearms");
            check(!new VehicleState(QUIET, true, false, CpClimateCatalog.DEFAULT, 127, 73).demo.hasArchive(), "no previous phone archive");
            android.os.SystemProperties.set(property, "0");
            check(Long.valueOf(VehicleState.NO_VALUE).equals(VehicleState.map(sendOp(s,"writeRequest",
                    VehicleState.dict(1316L, 1L)).get("errors")).get(1316L)), "disabled mid-session");
            check(s.demo.advance(true).isEmpty(), "disabled action not queued");
            VehicleState regular = new VehicleState(QUIET, true, false, CpClimateCatalog.DEFAULT, 127, 73);
            check(regular.demo == null && !regular.values.containsKey(CpDemoPage.IMAGE)
                    && !regular.values.containsKey(CpDemoPage.NEXT), "regular session still intact");
            check(VehicleState.same(configAccessories(old), configAccessories(regular)),
                    "regular description is unchanged after demo requests");
        } finally {
            VehicleState.variant = variant;
            DanpungClimate.projectionWidthPx = width;
            android.os.SystemProperties.set(property, saved);
            android.os.SystemProperties.set(DanpungClimate.PROP_THEME, "0");
        }
    }

    static void testViewButton(VehicleState session, List<String> trace) {
        long view = CpDemoPage.VIEW;
        Map<Object, Object> values = VehicleState.dict(view, 1L);
        int previous = session.sessionGen;
        try {
            session.sessionGen = VsChannel.sessionGen;
            for (String kind : Arrays.asList("configRequest", "registerRequest", "readRequest", "controlRequest")) {
                List<VehicleState.Out> replies = session.handle(0, VehicleState.wrap(VehicleState.dict(
                        "command", kind, "values", values, "transactionID", 33L)));
                for (VehicleState.Out reply : replies) check(reply.viewClick < 0, "no implicit action: " + kind);
            }
            for (Object bad : new Object[]{Boolean.TRUE, 0L, 2L, -1L, "1", null}) {
                VehicleState.Out reply = session.handle(0, VehicleState.wrap(VehicleState.dict(
                        "command", "writeRequest", "transactionID", 34L,
                        "values", VehicleState.dict(view, bad)))).get(0);
                check(reply.viewClick < 0, "only integer press opens the viewer");
            }
            check(session.handle(0, VehicleState.wrap(VehicleState.dict("command", "writeRequest",
                    "values", values))).get(0).viewClick < 0, "no transaction, no action");
            check(session.handle(0, VehicleState.wrap(VehicleState.dict("command", "writeRequest",
                    "transactionID", 35L, "values", VehicleState.dict(view, 1L, 548L, 1L))))
                    .get(0).viewClick < 0, "reject whole mixed transaction");
            byte[] write = VehicleState.wrap(VehicleState.dict("command", "writeRequest",
                    "transactionID", 36L, "values", values));
            session.sessionGen--;
            check(session.handle(0, write).get(0).viewClick < 0, "stale generation");
            session.sessionGen++;
            List<VehicleState.Out> replies = session.handle(0, write);
            check(replies.get(0).viewClick >= 0, "explicit action bound to its response without image subscription");
            for (int i = 1; i < replies.size(); i++) check(replies.get(i).viewClick < 0, "notify is inert");
            session.demo.viewSent(null, replies.get(0), false);
            check(replies.get(0).viewClick < 0, "failed delivery consumes the action");
            check(session.handle(0, write).get(0).viewClick < 0, "no retry after a lost response");
            check(session.handle(1, VehicleState.wrap(VehicleState.dict("command", "writeRequest",
                    "transactionID", 37L, "values", values))).get(0).viewClick < 0, "debounce across lanes");
            check(trace.contains("cpvehicle v=1 ev=4 lane=0 kind=4 flags=0"), "3D button observed separately");
            check(session.demo.advance(true).isEmpty(), "viewer never rotates phone symbols");
        } finally {
            session.sessionGen = previous;
        }
    }

    static void testDemoAdmission(File tempRoot) throws Exception {
        final int layout = Integer.MAX_VALUE;
        final int grant = 0x81234567;
        try (HostDCarPlayBridgeTest.KeyRingHandle slots =
                HostDCarPlayBridgeTest.installKeyRingForTest(new File(tempRoot, "demo-session"), layout)) {
            VehicleState[] shared = new VehicleState[1];
            VsChannel[] lanes = new VsChannel[2];
            for (int i = 0; i < 2; ++i) lanes[i] = new VsChannel(i, tempRoot, QUIET, shared, lanes);
            slots.nativeSession = grant;
            slots.demoGrant = grant;
            slots.legacyVs = true;
            byte[] key=new byte[64];
            int[] meta=new int[3];
            check(lanes[0].readKeys(key,meta) && slots.takes(0)==1 && meta[0]==layout
                    && meta[1]==0 && meta[2]==0,"old bridge consumes once, grants no demo");
            slots.legacyVs = false;
            VehicleState first = null;
            for (int i = 0; i < 2; ++i) {
                slots.rearmLane(i);
                check(lanes[i].readKeys(key,meta) && meta[1]==grant && meta[2]==grant,"native generation preserved");
                check(Arrays.equals(key,slots.laneKey(i)), "the optional grant leaves VS key bytes intact");
                check(meta[0]==Integer.MAX_VALUE,"all layout bits and unsigned layout+1 preserved");
                VehicleState current = lanes[i].openSession(null,meta[0],meta[1],meta[2]);
                check(current.demo != null && (i == 0 || current == first), "same session shares the demo");
                first = current;
            }
            VehicleState next = lanes[0].openSession(null, layout, grant + 1);
            check(first != next && next.demo != null, "next phone receives independent demo");
            slots.demoGrant = 0;
            slots.rearmLane(1);
            check(lanes[1].readKeys(key,meta)&&meta[1]==0&&meta[2]==grant,
                    "no demo grant still identifies the volume session");
            VehicleState downgraded = lanes[1].openSession(null, layout, 0, grant);
            check(downgraded != next && downgraded.demo == null,
                    "an unapproved lane never joins an older demo even with identical layout");
            VehicleState foreign = lanes[0].openSession(null, layout, 0, grant + 2);
            check(foreign != downgraded && foreign.nativeSession == grant + 2, "fixed layout never joins another phone");
            int savedGeneration=VsChannel.sessionGen;
            try {
                VsChannel.sessionGen=Integer.MAX_VALUE;
                VehicleState after = lanes[0].openSession(null, layout, 0, grant + 3);
                check(after != foreign && after.sessionGen==1, "VS generation rolls to first valid owner");
                check(lanes[1].openSession(null, layout, 0, grant + 3)==after && after.boundLanes==3,
                        "fresh generation joins exactly one other stream");
                VsChannel.endSession(shared,lanes);
                check(shared[0]==null && VsChannel.sessionGen==2, "end also advances positive receipt");
            } finally { VsChannel.sessionGen=savedGeneration; }
            slots.demoGrant = grant + 1;
            slots.rearmLane(0);
            check(lanes[0].readKeys(key,meta)&&meta[1]==0&&meta[2]==grant,"mixed session rejected");
            Arrays.fill(key,(byte)0);
            VsChannel.endSession(shared, lanes);
        }
    }

    private static List<VehicleState.Out> volumeRequest(VehicleState session, String command, Long... ids) {
        return session.handle(VehicleState.NORMAL, VehicleState.wrap(VehicleState.dict(
                "command", command, "transactionID", 71L, "values", Arrays.asList(ids))));
    }

    /** Use the two live loopback peers. Registering an iid is distinct from sending its current value. */
    private static void testMediaReadiness(VehicleState session, VsChannel[] lanes, PhoneStream normal,
            PhoneStream high, CpVehicleTelemetry.Readings[] readings) throws IOException {
        final long media = CpVehicleTelemetry.MEDIA_VOLUME;
        CpVehicleTelemetry.Readings initial = readings[0];
        check(session.mediaLane == -1 && !session.mediaReady(), "no volume before subscription");
        List<VehicleState.Out> system = volumeRequest(session, "registerRequest", 2306L, 2309L);
        check(system.size() == 1 && !system.get(0).mediaVolume, "system and mute cannot stand in for media");
        lanes[0].deliver(session, system);
        Map<Object,Object> reply = decodeAsyncPluginBody(normal.readPackage());
        check(VehicleState.map(reply.get("values")).containsKey(2306L) && !session.mediaReady(),
                "only system volume delivered");
        List<VehicleState.Out> read = volumeRequest(session, "readRequest", media);
        check(!read.get(0).mediaVolume, "readResponse cannot grant a volume subscription");
        lanes[0].deliver(session, read);
        reply = decodeAsyncPluginBody(normal.readPackage());
        check(VehicleState.map(reply.get("values")).containsKey(media) && session.mediaLane == -1
                && !session.mediaReady(), "media value alone cannot replace registration");

        readings[0] = new CpVehicleTelemetry.Readings(38, 80, 400, 45, -1, false);
        List<VehicleState.Out> noValue = volumeRequest(session, "registerRequest", media);
        check(!noValue.get(0).mediaVolume, "NO_VALUE has no media payload");
        lanes[0].deliver(session, noValue);
        reply = decodeAsyncPluginBody(normal.readPackage());
        check(Long.valueOf(VehicleState.NO_VALUE).equals(VehicleState.map(reply.get("errors")).get(media))
                && session.mediaLane == -1 && !session.mediaReady(), "NO_VALUE keeps stock indication");
        readings[0] = initial;
        List<VehicleState.Out> recovered = CpVehicleTelemetry.refresh(session);
        check(recovered.size() == 1 && recovered.get(0).mediaVolume && !session.mediaReady(),
                "measured after NO_VALUE, still waiting for delivery");
        lanes[0].deliver(session, recovered);
        reply = decodeAsyncPluginBody(high.readPackage());
        check("updateNotify".equals(reply.get("command"))
                && Long.valueOf(70).equals(VehicleState.map(reply.get("values")).get(media))
                && session.mediaLane == 1 && session.mediaReady() && lanes[1].mediaPeer(session),
                "high lane delivered recovered media volume");
        List<VehicleState.Out> registration = volumeRequest(session, "registerRequest", media);
        check(registration.size() == 1 && registration.get(0).mediaVolume, "media in registerResponse");
        lanes[0].deliver(session, registration);
        reply = decodeAsyncPluginBody(normal.readPackage());
        check("registerResponse".equals(reply.get("command"))
                && Long.valueOf(70).equals(VehicleState.map(reply.get("values")).get(media))
                && session.mediaLane == 0 && session.mediaReady() && lanes[0].mediaPeer(session),
                "normal lane delivered registration");
        VehicleState stale = new VehicleState(QUIET, true, false);
        stale.sessionGen = session.sessionGen;
        List<VehicleState.Out> foreign = volumeRequest(stale, "registerRequest", media);
        lanes[0].deliver(stale, foreign);
        check(stale.mediaLane == -1 && !stale.mediaReady() && !lanes[0].mediaPeer(stale),
                "same generation counter on another object cannot use a current socket");
        check(session.mediaReady() && session.mediaLane == 0, "stale write cannot change live subscription");
        readings[0] = CpVehicleTelemetry.Readings.of(38, 80, 400, 45, null, false);
        lanes[0].deliver(session, volumeRequest(session, "readRequest", media));
        reply = decodeAsyncPluginBody(normal.readPackage());
        check(Long.valueOf(VehicleState.NO_VALUE).equals(VehicleState.map(reply.get("errors")).get(media))
                && session.mediaLane == -1 && !session.mediaReady(), "read-time sample loss clears delivery");
        readings[0] = initial;
        lanes[0].deliver(session, volumeRequest(session, "readRequest", media));
        reply = decodeAsyncPluginBody(normal.readPackage());
        check(Long.valueOf(70).equals(VehicleState.map(reply.get("values")).get(media))
                && !session.mediaReady(), "a read after loss never revives a previous registration");
    }

    private static void testMediaDisconnect(VehicleState session, VehicleState[] shared, VsChannel[] lanes,
            PhoneStream normal, PhoneStream high, CpVehicleTelemetry.Readings[] readings) throws Exception {
        check(session.mediaLane == 1 && session.mediaReady() && lanes[1].mediaPeer(session),
                "the most recent successful media update used HIGH");
        high.close();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (lanes[1].isOpen() && System.nanoTime() < deadline) Thread.sleep(5);
        check(!lanes[1].mediaPeer(session) && lanes[0].mediaPeer(session),
                "losing the acknowledged socket does not implicitly transfer delivery");
        readings[0] = new CpVehicleTelemetry.Readings(28, 73, 355, 50, 67, false);
        lanes[1].deliver(session, CpVehicleTelemetry.refresh(session));
        Map<Object,Object> reply = decodeAsyncPluginBody(normal.readPackage());
        check(Long.valueOf(67).equals(VehicleState.map(reply.get("values")).get(2317L))
                && session.mediaLane == 0 && session.mediaReady() && lanes[0].mediaPeer(session),
                "only a successful fallback delivery transfers readiness");
        readings[0] = CpVehicleTelemetry.Readings.EMPTY;
        CpVehicleTelemetry.refresh(session);
        check(!session.mediaReady(), "an unavailable measurement revokes readiness");
        readings[0] = new CpVehicleTelemetry.Readings(28, 73, 355, 50, 65, false);
        List<VehicleState.Out> restored = CpVehicleTelemetry.refresh(session);
        check(!session.mediaReady(), "a new reading cannot reuse the old successful delivery");
        lanes[0].deliver(session, restored);
        decodeAsyncPluginBody(normal.readPackage());
        check(session.mediaReady() && lanes[0].mediaPeer(session), "new delivered value restores readiness");
        VsChannel.endSession(shared, lanes);
        check(shared[0] == null && !lanes[0].mediaPeer(session) && !lanes[1].mediaPeer(session),
                "teardown revokes both sockets");
        VehicleState next = new VehicleState(QUIET, true, false);
        check(next.mediaLane == -1 && !next.mediaReady(), "a new session inherits no media state");
    }

    @SuppressWarnings("unchecked")
    static void testPeriodicTelemetryViaDCoreDeliver() throws Exception {
        File tempRoot = Files.createTempDirectory("vs-periodic-telem-").toFile();
        File filesDir = new File(tempRoot, "files");
        File procNet = new File(tempRoot, "proc-net");
        File ctrlDir = new File(tempRoot, "ctrl");
        File bootId = new File(tempRoot, "boot_id");
        File climateFlag = new File(tempRoot, "cpclimate.on");
        File themeFlag = new File(tempRoot, "cptheme.on");
        check(filesDir.mkdirs() && procNet.mkdirs() && ctrlDir.mkdirs()
                && climateFlag.createNewFile() && themeFlag.createNewFile(),
                "periodic telemetry fixtures created");
        Files.write(bootId.toPath(), "boot-periodic-telem\n".getBytes(StandardCharsets.US_ASCII));

        VehicleState.Clock savedClock = VehicleState.clock;
        VehicleState.Car savedCar = VsChannel.car;
        File savedProcNet = VsChannel.procNetDir;
        File savedClimateDir = DanpungClimate.dir;
        File savedClimateFlag = DanpungClimate.activeClimateFlag;
        File savedThemeFlag = DanpungClimate.activeThemeFlag;
        File savedControl = DanpungClimate.activeControl;
        File savedBootId = DanpungClimate.activeBootId;
        int savedCarplayOverride = DanpungClimate.carplayOverride;
        int savedClimateOverride = DanpungClimate.climateOverride;
        String savedRail = DanpungClimate.rail;
        String savedClimateProp = android.os.SystemProperties.get(DanpungClimate.PROP_ON);
        String savedThemeProp = android.os.SystemProperties.get(DanpungClimate.PROP_THEME);
        String savedVehicleProp = android.os.SystemProperties.get("persist.danpung.cp.vehicle");

        final long[] nowMs = { 50000L };
        final int[] sourceReads = { 0 };
        final CpVehicleTelemetry.Readings[] current = {
            new CpVehicleTelemetry.Readings(38, 80, 400, 45, 70, false)
        };
        VehicleState[] sharedState = new VehicleState[1];
        VsChannel[] lanes = new VsChannel[2];
        HostDCarPlayBridgeTest.KeyRingHandle keyRing = null;

        try {
            VehicleState.clock = new VehicleState.Clock() {
                @Override
                public long nowMs() {
                    return nowMs[0];
                }
            };
            CpVehicleTelemetry.testSource = new CpVehicleTelemetry.Source() {
                @Override
                public CpVehicleTelemetry.Readings read() {
                    sourceReads[0]++;
                    return current[0];
                }
            };
            CpStreamBridgeFixture.install();
            VsChannel.procNetDir = procNet;
            VsChannel.clearSessionPeer();

            DanpungClimate.dir = filesDir;
            DanpungClimate.activeClimateFlag = climateFlag;
            DanpungClimate.activeThemeFlag = themeFlag;
            DanpungClimate.activeControl = ctrlDir;
            DanpungClimate.activeBootId = bootId;
            DanpungClimate.projectionWidthPx = 1920;
            DanpungClimate.carplayOverride = 1;
            DanpungClimate.climateOverride = 1;
            DanpungClimate.rail = ClimateAuthority.DCORE;
            android.os.SystemProperties.set(DanpungClimate.PROP_ON, "1");
            android.os.SystemProperties.set(DanpungClimate.PROP_THEME, "0");
            android.os.SystemProperties.set("persist.danpung.cp.vehicle", "1");

            testDemoPage(tempRoot);
            sourceReads[0] = 0;
            int packedLayout = (127 << 22) | CpClimateCatalog.ALL;
            keyRing = HostDCarPlayBridgeTest.installKeyRingForTest(new File(tempRoot, "bridge"), packedLayout);

            DCoreClimateClient client = new DCoreClimateClient(sharedState);
            client.lanes = lanes;
            VsChannel.car = client;

            final CountDownLatch vsListening = new CountDownLatch(2);
            lanes[0] = new VsChannel(0, filesDir, QUIET, sharedState, lanes, new Runnable() {
                @Override
                public void run() {
                    vsListening.countDown();
                }
            });
            lanes[1] = new VsChannel(1, filesDir, QUIET, sharedState, lanes, new Runnable() {
                @Override
                public void run() {
                    vsListening.countDown();
                }
            });
            lanes[0].start();
            lanes[1].start();
            check(vsListening.await(3, TimeUnit.SECONDS), "periodic telemetry VsChannel 7130 & 7131 listening");

            try (PhoneStream lane0 = new PhoneStream("127.0.0.1", VsChannel.PORT, keyRing.laneKey(0));
                 PhoneStream lane1 = new PhoneStream("127.0.0.1", VsChannel.PORT + 1, keyRing.laneKey(1))) {
                lane0.sendPackage(VsChannel.SYNC, 0, 0x10L, new byte[0]);
                check(VsChannel.be32(lane0.readPackage(), 4) == VsChannel.REPLY, "lane0 SYNC/REPLY");
                lane1.sendPackage(VsChannel.SYNC, 0, 0x20L, new byte[0]);
                check(VsChannel.be32(lane1.readPackage(), 4) == VsChannel.REPLY, "lane1 SYNC/REPLY");
                check(sharedState[0] != null && sharedState[0].car == client, "session bound to DCoreClimateClient");
                testMediaReadiness(sharedState[0], lanes, lane0, lane1, current);

                List<Long> followed = Arrays.asList(
                        1308L, 1538L, 1541L, 1542L, 1543L, 1794L, 1795L, 1796L, 2306L, 2309L, 2317L);
                byte[] regReq = VehicleState.wrap(VehicleState.dict(
                        "command", "registerRequest",
                        "transactionID", Long.valueOf(11L),
                        "values", followed));
                lane1.sendPackage(VsChannel.ASYNC, VsChannel.COMMAND, 0L, regReq);
                Map<Object, Object> regBody = decodeAsyncPluginBody(lane1.readPackage());
                check("registerResponse".equals(regBody.get("command")), "telemetry registerResponse");
                Map<Object, Object> regVals = (Map<Object, Object>) regBody.get("values");
                check(Long.valueOf(80L).equals(OpackCodec.asLong(regVals.get(1538L)))
                        && Long.valueOf(400L).equals(OpackCodec.asLong(regVals.get(1541L)))
                        && Boolean.FALSE.equals(regVals.get(1543L)),
                        "initial registered telemetry values");

                // 1. First DCoreClimateClient.deliver() on active session pushes changed telemetry immediately
                sourceReads[0] = 0;
                current[0] = new CpVehicleTelemetry.Readings(36, 79, 395, 45, 70, false);
                client.deliver();
                check(sourceReads[0] == 1, "first session deliver refreshes telemetry");
                Map<Object, Object> notify1 = decodeAsyncPluginBody(lane1.readPackage());
                check("updateNotify".equals(notify1.get("command")), "first deliver updateNotify");
                Map<Object, Object> vals1 = (Map<Object, Object>) notify1.get("values");
                check(Long.valueOf(79L).equals(OpackCodec.asLong(vals1.get(1538L)))
                        && Long.valueOf(395L).equals(OpackCodec.asLong(vals1.get(1541L)))
                        && Long.valueOf(395L).equals(OpackCodec.asLong(vals1.get(1794L)))
                        && ((String) vals1.get(1308L)).contains("18.0\u00b0C"),
                        "first deliver pushed SOC/range/ambient summary");

                // 2. Within < 2,000 ms (500 ms and 1,999 ms), deliver() throttles CpVehicleTelemetry.refresh
                current[0] = new CpVehicleTelemetry.Readings(34, 78, 390, 50, 75, false);
                nowMs[0] = 50500L;
                client.deliver();
                nowMs[0] = 51999L;
                client.deliver();
                check(sourceReads[0] == 1, "deliver throttled within < 2000 ms");
                lane1.sendPackage(VsChannel.SYNC, 0, 0x21L, new byte[0]);
                check(VsChannel.be32(lane1.readPackage(), 4) == VsChannel.REPLY,
                        "zero updateNotify frames sent while throttled < 2000 ms");

                // 3. At >= 2,000 ms (52,000 ms), deliver() pushes updateNotify on HIGH lane
                nowMs[0] = 52000L;
                client.deliver();
                check(sourceReads[0] == 2, "deliver refreshes at >= 2000 ms");
                Map<Object, Object> notify2 = decodeAsyncPluginBody(lane1.readPackage());
                check("updateNotify".equals(notify2.get("command")), "2000 ms deliver updateNotify");
                Map<Object, Object> vals2 = (Map<Object, Object>) notify2.get("values");
                check(Long.valueOf(78L).equals(OpackCodec.asLong(vals2.get(1538L)))
                        && Long.valueOf(390L).equals(OpackCodec.asLong(vals2.get(1541L)))
                        && Long.valueOf(390L).equals(OpackCodec.asLong(vals2.get(1794L)))
                        && Long.valueOf(50L).equals(OpackCodec.asLong(vals2.get(2306L)))
                        && Long.valueOf(75L).equals(OpackCodec.asLong(vals2.get(2317L))),
                        "2000 ms deliver pushed updated SOC/range/volumes");

                // 4. 0.9.7-r4: the retired persist.danpung.cp.vehicle="0" neither flushes nor stops polling;
                //    the 2,000 ms throttle alone decides (52,400 ms is still throttled).
                nowMs[0] = 52400L;
                android.os.SystemProperties.set("persist.danpung.cp.vehicle", "0");
                client.deliver();
                check(sourceReads[0] == 2, "retired cp.vehicle=0 keeps the 2000 ms throttle");
                lane1.sendPackage(VsChannel.SYNC, 0, 0x22L, new byte[0]);
                check(VsChannel.be32(lane1.readPackage(), 4) == VsChannel.REPLY,
                        "no rangeHidden flush for retired cp.vehicle=0");
                synchronized (sharedState[0]) {
                    check(Boolean.FALSE.equals(sharedState[0].values.get(CpVehicleTelemetry.FUEL_RANGE_HIDDEN)),
                            "retired cp.vehicle=0 keeps fuelRangeHidden=false");
                }

                // 5. Polling continues at the next 2,000 ms boundary while the stale property still reads "off"
                current[0] = new CpVehicleTelemetry.Readings(30, 74, 360, 50, 75, false);
                android.os.SystemProperties.set("persist.danpung.cp.vehicle", "off");
                nowMs[0] = 54000L;
                client.deliver();
                check(sourceReads[0] == 3, "retired cp.vehicle=off keeps periodic telemetry polling");
                Map<Object, Object> notifyBack = decodeAsyncPluginBody(lane1.readPackage());
                Map<Object, Object> valsBack = (Map<Object, Object>) notifyBack.get("values");
                check(Long.valueOf(74L).equals(OpackCodec.asLong(valsBack.get(1538L)))
                        && Long.valueOf(360L).equals(OpackCodec.asLong(valsBack.get(1541L))),
                        "retired cp.vehicle=off still pushes refreshed telemetry");
                android.os.SystemProperties.set("persist.danpung.cp.vehicle", "");
                nowMs[0] = 58500L;

                // 6. DCoreClimateClient.run() finally block resets per-session throttle tracking
                final DCoreClimateClient[] holder = new DCoreClimateClient[1];
                DCoreClimateClient resettable = new DCoreClimateClient(sharedState, new DCoreClimateClient.Wire() {
                    @Override
                    int open() {
                        holder[0].shutdown();
                        return -1;
                    }
                });
                holder[0] = resettable;
                resettable.lanes = lanes;
                sharedState[0].car = resettable;
                resettable.deliver();
                check(sourceReads[0] == 4, "resettable initial deliver");
                nowMs[0] = 58600L;
                resettable.deliver();
                check(sourceReads[0] == 4, "resettable throttled before run() exit");
                resettable.start();
                resettable.join(2000);
                check(!resettable.isAlive(), "resettable worker exited cleanly");
                current[0] = new CpVehicleTelemetry.Readings(28, 73, 355, 50, 75, false);
                resettable.deliver();
                check(sourceReads[0] == 5, "run() finally reset telemetry throttle state");
                Map<Object, Object> notifyReset = decodeAsyncPluginBody(lane1.readPackage());
                Map<Object, Object> valsReset = (Map<Object, Object>) notifyReset.get("values");
                check(Long.valueOf(73L).equals(OpackCodec.asLong(valsReset.get(1538L)))
                        && Long.valueOf(355L).equals(OpackCodec.asLong(valsReset.get(1541L))),
                        "deliver after run() finally pushed refreshed telemetry");
                testMediaDisconnect(sharedState[0], sharedState, lanes, lane0, lane1, current);
            }
        } finally {
            VsChannel.endSession(sharedState, lanes);
            for (VsChannel ch : lanes) {
                if (ch != null) {
                    ch.stopListener();
                    try { ch.join(2000); } catch (InterruptedException ignored) { }
                }
            }
            if (keyRing != null) keyRing.close();
            CpStreamBridgeFixture.uninstall();
            RuntimeFixture.resetTelemetry();
            VehicleState.clock = savedClock;
            VsChannel.car = savedCar;
            RuntimeFixture.pinPeer(null);
            VsChannel.clearSessionPeer();
            VsChannel.procNetDir = savedProcNet;
            RuntimeFixture.resetPolicy();
            DanpungClimate.dir = savedClimateDir;
            DanpungClimate.activeClimateFlag = savedClimateFlag;
            DanpungClimate.activeThemeFlag = savedThemeFlag;
            DanpungClimate.activeControl = savedControl;
            DanpungClimate.activeBootId = savedBootId;
            DanpungClimate.carplayOverride = savedCarplayOverride;
            DanpungClimate.climateOverride = savedClimateOverride;
            DanpungClimate.rail = savedRail;
            RuntimeFixture.resetClimate();
            android.os.SystemProperties.set(DanpungClimate.PROP_ON, savedClimateProp);
            android.os.SystemProperties.set(DanpungClimate.PROP_THEME, savedThemeProp);
            android.os.SystemProperties.set("persist.danpung.cp.vehicle", savedVehicleProp);
            deleteTree(tempRoot);
        }
    }

    /** Public fields read via reflection by StartSession.externalLease() to exercise cpdisp stage=1 privacy. */
    public static final class FakeExternalApLease {
        public final String ssid = "MySecretHotspotSSID";
        public final String psk = "SuperSecretPassphrase123";
        public final String iface = "nonexistent0";
        public final String ipv4 = "192.168.43.1";
        public final int channel = 36;
        public final int frequency = 5180;
    }

    private static void testLegsDiagnostics() {
        final List<String> rows = new ArrayList<String>();
        final String key = "persist.danpung.log";
        String previous = android.os.SystemProperties.get(key);
        try {
            VehicleState vs = new VehicleState(new VsChannel.Log() {
                public void log(String s) {
                    if (s.startsWith("cpdiag ")) rows.add(s);
                }
            }, false, false, CpClimateCatalog.ALL, 127);
            Object off = VehicleState.dict("status", 0L);
            Object good = VehicleState.dict("status", 1L);
            Object pref = VehicleState.dict("status", 2L);
            Object valid = VehicleState.dict("lanes", Arrays.asList(good, pref, off));
            Object leg = VehicleState.dict("currentLaneGuidance", valid, "origin", "PRIVATE",
                    "coordinates", Arrays.asList(123L, 456L));
            Object write = VehicleState.dict(260L, Collections.singletonList(leg));
            android.os.SystemProperties.set(key, "0");
            Map<Object, Object> baseline = sendOp(vs, "writeRequest", write);
            check(rows.isEmpty(), "no VS probe outside manual logging");
            android.os.SystemProperties.set(key, "1");
            check(baseline.equals(sendOp(vs, "writeRequest", write)), "VS ack unchanged");
            sendOp(vs, "writeRequest", VehicleState.dict(259L, 0L));
            check(rows.equals(Collections.singletonList(
                    "cpdiag v=1 seq=1 stage=17 shape=4 lanes=3 off=4 good=1 pref=2")),
                    "only bounded numeric masks for IID 260");
            Object[] samples = {
                "PRIVATE", Arrays.asList(leg, leg),
                Collections.singletonList(VehicleState.dict("laneGuidances", Collections.singletonList(valid))),
                Collections.singletonList(VehicleState.dict("currentLaneGuidance",
                        VehicleState.dict("lanes", Collections.nCopies(9, pref)))),
                Collections.singletonList(VehicleState.dict("currentLaneGuidance",
                        VehicleState.dict("lanes", Collections.nCopies(8, pref))))
            };
            String[] expected = {
                "0 lanes=0 off=0 good=0 pref=0", "1 lanes=0 off=0 good=0 pref=0",
                "2 lanes=0 off=0 good=0 pref=0", "3 lanes=0 off=0 good=0 pref=0",
                "4 lanes=8 off=0 good=0 pref=255"
            };
            for (int i = 0; i < samples.length; i++) {
                sendOp(vs, "writeRequest", VehicleState.dict(260L, samples[i]));
                check(rows.size() == i + 2 && rows.get(i + 1).equals(
                        "cpdiag v=1 seq=" + (i + 2) + " stage=17 shape=" + expected[i]), "VS shape " + i);
            }
            for (Object bad : new Object[] { -1L, 3L, 4294967297L, "1", Boolean.TRUE, 1.0, null }) {
                Object current = VehicleState.dict("lanes", Arrays.asList(pref, VehicleState.dict("status", bad)));
                Object legs = Collections.singletonList(VehicleState.dict("currentLaneGuidance", current));
                int count = rows.size();
                sendOp(vs, "writeRequest", VehicleState.dict(260L, legs));
                check(rows.size() == count + 1 && rows.get(count).endsWith(
                        " stage=17 shape=3 lanes=2 off=0 good=0 pref=0"), "invalid status clears all masks");
            }
        } finally {
            android.os.SystemProperties.set(key, previous);
        }
    }

    @SuppressWarnings("unchecked")
    private static void testHeatingSubscriptionRecovery() {
        for (int steps : new int[]{99, 127}) {
            VehicleState vs = new VehicleState(QUIET, true, false, CpClimateCatalog.ALL, steps);
            int[] words = new int[26];
            Arrays.fill(words, -1);
            words[0] = 0;
            words[AaClimateMap.STEER_MAX] = steps == 99 ? 1 : 2;
            vs.fromDcore(DCoreCpMap.readings(words, 0));
            List<Long> pair = Arrays.asList(545L, 571L);
            Map<Object, Object> registration = sendOp(vs, "registerRequest", pair);
            for (Long iid : pair) {
                check(!((Map<?, ?>)registration.get("values")).containsKey(iid), "no synthetic OFF for " + iid);
                check(Long.valueOf(VehicleState.NO_VALUE).equals(((Map<?, ?>)registration.get("errors")).get(iid)),
                        "missing BCM value at registration " + iid);
            }
            words[AaClimateMap.REAR_DEFROST] = 1;
            words[AaClimateMap.STEER_HEAT] = 0;
            Map<Long, Object> readings = DCoreCpMap.readings(words, 0);
            List<VehicleState.Out> updates = vs.fromDcore(readings);
            check(updates.size() == 1 && updates.get(0).lane == VehicleState.HIGH, "same-session heating notification");
            Map<?, ?> outer = (Map<?, ?>)OpackCodec.decode(updates.get(0).message);
            Map<?, ?> update = (Map<?, ?>)OpackCodec.decode((byte[])outer.get("pluginData"));
            Map<?, ?> values = (Map<?, ?>)update.get("values");
            check("updateNotify".equals(update.get("command")) && Long.valueOf(1).equals(values.get(545L))
                    && Long.valueOf(0).equals(values.get(571L)), "rear ON and wheel OFF after BCM refresh");
            check(vs.fromDcore(readings).isEmpty(), "duplicate BCM state is silent");
        }
    }

    static void testVsTemperatureLayoutKeys() throws Exception {
        File root = Files.createTempDirectory("vs-temperature-").toFile();
        VsChannel.KeyReads previous = VsChannel.keys;
        try {
            VsChannel.keys = new VsChannel.KeyReads();
            // KeyRingHandle returns the same layout+1 jint as the native selectors.
            for (int mask : new int[] {0, 0x1fffffff, 0x20000008, 0x40000010, 0x60000018,
                    Integer.MAX_VALUE, 0x20000000, 0x60000001, -3}) {
                try (HostDCarPlayBridgeTest.KeyRingHandle slots =
                             HostDCarPlayBridgeTest.installKeyRingForTest(new File(root, "bridge-" + mask), mask)) {
                    VehicleState[] shared = new VehicleState[1];
                    VsChannel[] lanes = new VsChannel[2];
                    for (int lane = 0; lane < 2; lane++) {
                        lanes[lane] = new VsChannel(lane, root, QUIET, shared, lanes);
                        byte[] key=new byte[64];
                        int[] meta=new int[3];
                        boolean accepted=lanes[lane].readKeys(key,meta);
                        check(slots.takes(lane)==1&&!lanes[lane].readKeys(new byte[64],new int[3]),"one-shot layout");
                        if (mask == 0x20000000 || mask == 0x60000001 || mask < 0) {
                            check(!accepted && Arrays.equals(key,new byte[64]),"reject invalid range without copying");
                            continue;
                        }
                        check(accepted&&Arrays.equals(key,slots.laneKey(lane))&&meta[1]==0&&meta[2]==0,
                                "read session layout "+mask);
                        int actual=meta[0];
                        check(actual == mask, "native VS layout preserved on both lanes");
                    }
                }
            }
        } finally {
            VsChannel.keys = previous;
            deleteTree(root);
        }
    }

    private static void audioTelemetry() {
        android.content.Context previous = DanpungClimate.application;
        CpVehicleTelemetry.Source previousSource = CpVehicleTelemetry.testSource;
        try {
            CpVehicleTelemetry.testSource = null;
            final class Volume extends android.media.AudioManager {
                int[] calls = new int[12], maxima = new int[12], values = new int[12];
                public int getStreamMaxVolume(int stream) {
                    calls[stream]++;
                    if (maxima[stream] < 0) throw new UnsupportedOperationException();
                    return maxima[stream];
                }
                public int getStreamVolume(int stream) { return values[stream]; }
            }
            final Volume audio = new Volume();
            DanpungClimate.application = new android.content.Context() {
                public Object getSystemService(String name) { return "audio".equals(name) ? audio : null; }
            };
            audio.maxima[1] = -1;
            audio.maxima[3] = 30;
            audio.values[3] = 8;
            Map<Long, Object> sample = CpVehicleTelemetry.collect();
            check(Long.valueOf(27).equals(sample.get(2317L)) && sample.get(2317L).equals(sample.get(2306L))
                    && Boolean.FALSE.equals(sample.get(2309L)), "one measurement backs both volume characteristics");
            check(audio.calls[1] == 1 && audio.calls[11] == 1 && audio.calls[3] == 1, "no duplicate STREAM_MUSIC read");
            audio.maxima[11] = 20;
            audio.values[11] = 0;
            audio.values[3] = 31;
            sample = CpVehicleTelemetry.collect();
            check(Long.valueOf(100).equals(sample.get(2317L)) && Long.valueOf(0).equals(sample.get(2306L))
                    && Boolean.TRUE.equals(sample.get(2309L)), "separate stream and system mute");
            audio.maxima[1] = 1000;
            audio.values[1] = 1;
            audio.values[3] = -1;
            sample = CpVehicleTelemetry.collect();
            check(!sample.containsKey(2317L) && Long.valueOf(0).equals(sample.get(2306L))
                    && Boolean.FALSE.equals(sample.get(2309L)), "rounded zero does not imply mute, media unknown");
            check(audio.calls[11] == 2 && audio.calls[3] == 3, "first valid system source wins");
            audio.maxima[1] = audio.maxima[11] = audio.maxima[3] = 0;
            sample = CpVehicleTelemetry.collect();
            check(!sample.containsKey(2306L) && !sample.containsKey(2309L) && !sample.containsKey(2317L),
                    "a missing source never fabricates a zero volume");
        } finally {
            DanpungClimate.application = previous;
            RuntimeFixture.resetTelemetry();
            CpVehicleTelemetry.testSource = previousSource;
        }
    }

    private static byte[] expectedImages;

    private static void responseShapes() {
        String[] command = {"", "configResponse", "registerResponse", "readResponse",
                "writeResponse", "controlResponse", "updateNotify"};
        Object tx = Arrays.asList("id", Long.MAX_VALUE, new byte[] {-1, 2});
        for (int op = 1; op <= 6; op++) for (int flags = 0; flags < 4; flags++) {
            Map<Object,Object> v = VehicleState.dict(), errors = VehicleState.dict();
            if ((flags & 1) != 0) v.put(1L, Arrays.asList(Boolean.FALSE, 19.5, null));
            if ((flags & 2) != 0) errors.put(77L, -6727L);
            Object raw = new OpackCodec.Raw(OpackCodec.encode(Arrays.asList(v)));
            Map<Object,Object> expected = VehicleState.dict("command", command[op]);
            if (op != 6) expected.put("transactionID", tx);
            if (op == 1) expected.put("values", VehicleState.dict("accessories", raw));
            else if (op != 4 && (op == 2 || op == 6 || !v.isEmpty())) expected.put("values", v);
            if (op == 4 || (op != 1 && op != 6 && !errors.isEmpty())) expected.put("errors", errors);
            byte[] encoded = OpackCodec.reply(op, op == 6 ? null : tx,
                    op == 1 ? raw : op == 4 ? null : v, op == 1 || op == 6 ? null : errors);
            check(Arrays.equals(encoded, VehicleState.wrap(expected)), "wire envelope " + op + "/" + flags);
        }
    }

    public static void main(String[] args) throws Exception {
        System.load(args[0]);
        responseShapes();
        byte[] nested = VehicleState.wrap(VehicleState.dict("command","readRequest",
                "transactionID", Arrays.asList(new byte[]{1,2}, "계기판", -1L),
                "values", Arrays.asList(12345L, 1026L)));
        VehicleState vs = new VehicleState(QUIET);
        byte[] inbox = new byte[OpackCodec.MAX_OUTPUT_BYTES + 1024];
        int start = inbox.length - nested.length - 33;
        System.arraycopy(nested, 0, inbox, start, nested.length);
        check(Arrays.equals(vs.handle(0, nested).get(0).message,
                vs.handle(0, inbox, start, nested.length).get(0).message), "exact window in coalesced inbox");
        for (int[] interval : new int[][]{{-1,1}, {0,-1}, {start, nested.length-1},
                {start, nested.length+1}, {Integer.MAX_VALUE,4}, {inbox.length-1,33}})
            check(vs.handle(0,inbox,interval[0],interval[1]).isEmpty(), "invalid stream window");
        expectedImages = Files.readAllBytes(new File(args[1]).toPath());
        // Compare the single-call VehicleState writer with two independent
        // OPACK calls, including every length-header boundary.
        for (int n : new int[]{0, 1, 31, 32, 33, 253, 254, 255, 256, 65532, 65533, 65535, 65536, 81919}) {
            byte[] body = new byte[n];
            if (n > 0) body[n - 1] = 42;
            byte[] previous = OpackCodec.encode(VehicleState.dict("pluginID", 0L,
                    "pluginData", OpackCodec.encode(body)));
            check(java.util.Arrays.equals(previous, VehicleState.wrap(body)), "one-pass OPACK envelope " + n);
        }
        check(CpDemoData.archive(0) == null, "no session cannot request images");
        check(!kr.danpung.dnative.DCarPlayBridge.demoArchive(1, new byte[3]), "short archive output");
        check(!kr.danpung.dnative.DCarPlayBridge.demoArchive(1, new byte[32768]), "oversized archive output");
        // Native table tests cover every feature mask and both arrival orders.
        // The Java lifecycle is a veto, independent of log availability.
        CpLayoutDiag.reset();
        check(!CpLayoutDiag.wirelessSession(), "no session");
        CpLayoutDiag.sessionStarted(2, null);
        check(!CpLayoutDiag.wirelessSession(), "wired");
        CpLayoutDiag.sessionEnded(2, null);
        CpLayoutDiag.sessionStarted(1, null);
        check(CpLayoutDiag.wirelessSession(), "wireless without diagnostic files");
        CpLayoutDiag.noteConnectionError();
        check(!CpLayoutDiag.wirelessSession(), "connection failure");
        CpLayoutDiag.sessionEnded(1, null);
        CpLayoutDiag.sessionStarted(1, null);
        CpLayoutDiag.markGuardTripped();
        check(!CpLayoutDiag.wirelessSession(), "startup fuse");
        CpLayoutDiag.reset();
        audioTelemetry();
        testVsTemperatureLayoutKeys();
        testLegsDiagnostics();
        testBrandingAndSchema();
        testDynamicFnv1aVersions();
        testHeatingSubscriptionRecovery();
        testHonestNoValueForUnmeasuredSensors();
        testCpVehicleTelemetry();
        testOpackBackReferenceBombDefense();
        testDisplaySequence();
        testVsChannelThemeChannelsAndProactiveDiagnostics();
        testPeriodicTelemetryViaDCoreDeliver();
        VolumeFollowTest.main(new String[0]);
        VolumeLinkTest.main(new String[0]);
        System.out.println("VehicleState 0.9.7-r4 catalog, FNV-1a versions, NO_VALUE, telemetry, OPACK budget, VsChannel/ThemeChannels & cpdisp: "
                + assertions + " checks" + (lanRefusal ? "" : ", LAN refusal not exercised"));
    }
}
