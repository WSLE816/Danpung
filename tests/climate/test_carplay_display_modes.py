"""Decode the standard and themed catalogs and /info overlays from the production Rust host ABI."""
import plistlib
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

from tests.core.carplay_host_fixture import compile_host
from tools.build import ROOT, compile_java, ensure_wireless_host, jdk


@unittest.skipUnless(sys.platform.startswith("linux"), "CarPlay host ABI requires Linux")
class CarPlayDisplayModes(unittest.TestCase):
    def test_publication_tags_the_selected_policy_and_bench_override(self):
        sdk = Path(os.environ.get("DANPUNG_ANDROID_JAR") or Path.home() / ".cache/danpung/android/android.jar")
        if not sdk.is_file():
            self.skipTest("CarPlay writer requires the API 18 SDK")
        ensure_wireless_host()
        with tempfile.TemporaryDirectory() as work:
            classes = Path(work) / "classes"
            inputs = list((ROOT / "src/kr-cpclimate/java").rglob("*.java"))
            inputs.append(ROOT / "src/kr-lanes/NativeFiles.java")
            inputs.extend((ROOT / "src/kr-cptheme/java").rglob("*.java"))
            inputs.append(ROOT / "src/kr-usbwifi-existing/kr/danpung/usbexisting/WirelessPolicy.java")
            inputs.extend([ROOT / "tests/lanes/stubs/android/os/Process.java",
                           ROOT / "tests/climate/stubs/android/os/SystemProperties.java",
                           ROOT / "tests/climate/AppearanceRecordTest.java"])
            compile_java(inputs, classes, [sdk])
            cp = os.pathsep.join([str(classes), str(sdk)])
            subprocess.run([jdk("java"), "-cp", cp, "kr.danpung.cpc.AppearanceRecordTest"],
                           cwd=work, timeout=30, check=True)

    def test_display_identity_and_climate_catalog_in_each_mode(self):
        stock = {"displays": [{"uuid": "Stock_Main", "widthPixels": 1920, "heightPixels": 720}]}
        with tempfile.TemporaryDirectory() as work:
            probe = Path(work) / "appearance"
            compile_host(Path(__file__).with_name("cp_appearance_native.c"), probe)
            for mode in (1, 2):
                with self.subTest(mode=mode):
                    patch = plistlib.loads(subprocess.check_output(
                        [probe, "overlay", "1", "1", str(mode)], input=plistlib.dumps(stock, fmt=plistlib.FMT_BINARY)))
                    self.assertIn("enhancedRequestCarUI", patch["extendedFeatures"])
                    self.assertFalse(patch["nightMode"])
                    main = patch["displays"][0]
                    self.assertEqual((main["mapAppearanceMode"], main["mapAppearanceSetting"]), (0, 1))
                    # Both modes pair /info with SETUP VIEW_AREAS. Ultra always requests the driver's side.
                    edge = 2 if mode == 2 else 1
                    self.assertEqual([a["viewAreaStatusBarEdge"] for a in main["viewAreas"]], [edge])
                    self.assertEqual(main["features"] & 2, 2)
                    # S1 no longer adds the assetless Cluster_Display-panel; only S2 adds the themed cluster panel.
                    self.assertEqual(len(patch["displayPanels"]), 2 if mode == 2 else 1)
                    self.assertNotIn("Cluster_Display-panel", [p.get("uid") for p in patch["displayPanels"]])
                    catalog = plistlib.loads(subprocess.check_output([probe, "catalog", str(mode)]))
                    accessories = {a["iid"]: a for a in catalog["pluginConfigs"][0]["accessories"]}
                    self.assertIn(512, accessories)
                    self.assertIn(1024, accessories)
                    variants = [c["initialValue"] for c in accessories[768]["services"][0]["characteristics"]]
                    if mode == 1:
                        self.assertEqual(variants, ["5Seater"])
                        self.assertEqual(len(patch["displays"]), 1)
                        self.assertNotIn("uuid", main)
                        self.assertNotIn("uiSyncInfo", patch)
                    else:
                        self.assertEqual(variants, ["DBX"] * 3)
                        self.assertEqual([d["uuid"] for d in patch["displays"]], ["Center_Display", "Cluster_Display"])
                        self.assertIn("uiSyncInfo", patch)

    def test_s2_never_injects_center_plugin_and_preserves_existing_plugins(self):
        stock = {"displays": [{"uuid": "OEM", "widthPixels": 1920, "heightPixels": 720}],
                 "hidDevices": [{"displayUUID": "OEM"}, {"displayUUID": "Other"}]}
        center = {"uid": "Center_Display", "videoStreams": ["Center_Display"]}
        cluster = {"uid": "Cluster_Display", "videoStreams": ["Cluster_Display"]}
        with tempfile.TemporaryDirectory() as work:
            probe = Path(work) / "appearance"
            compile_host(Path(__file__).with_name("cp_appearance_native.c"), probe)

            def overlay(doc, entry, latest, mode=2):
                return plistlib.loads(subprocess.check_output(
                    [probe, "overlay", str(1 | entry << 4), "0", str(mode), str(1 | latest << 4)],
                    input=plistlib.dumps(doc, fmt=plistlib.FMT_BINARY)))

            for entry, latest in ((0, 1), (4, 2), (1, 0), (2, 4), (3, 0), (0, 5), (5, 0)):
                with self.subTest(entry=entry, latest=latest):
                    patch = overlay(stock, entry, latest)
                    main, other = patch["displayPanels"]
                    self.assertNotIn("displayPlugins", main)
                    self.assertEqual(main["uid"], center["uid"])
                    self.assertEqual(main["initialVideoStreams"][0]["uuid"], center["uid"])
                    self.assertEqual(patch["hidDevices"], [{"displayUUID": center["uid"]}, {}])
                    self.assertEqual(other["displayPlugins"], [cluster])
                    if entry == 5:
                        self.assertNotIn("mapAppearanceSetting", patch["displays"][0])
                    else:
                        self.assertEqual(patch["displays"][0]["mapAppearanceSetting"], {2: 0, 3: 2}.get(entry, 1))
            self.assertNotIn("displayPlugins", overlay(stock, 0, 4, mode=1)["displayPanels"][0])
            for plugins in ([], [center], [{"uid": "Stock", "videoStreams": ["OEM"]}]):
                panel = {"initialVideoStreams": [{"uuid": "OEM"}], "displayPlugins": plugins}
                patch = overlay({**stock, "displayPanels": [panel]}, 0, 1)
                self.assertNotIn("displayPlugins", patch["displayPanels"][0])
            # Another panel already owns that plug-in. A second registration would be ambiguous.
            patch = overlay({**stock, "displayPanels": [{}, {"uid": "Other", "displayPlugins": [center]}]}, 0, 1)
            self.assertNotIn("displayPlugins", patch["displayPanels"][0])

    def test_signal_only_updates_root_night_and_preserves_oem_appearance(self):
        keys = {"uiAppearanceMode", "uiAppearanceSetting", "mapAppearanceMode", "mapAppearanceSetting"}
        stock = {"displays": [{"uuid": "Stock_Main", "widthPixels": 1920, "heightPixels": 720,
                               "uiAppearanceMode": 0, "mapAppearanceSetting": 2}],
                 "nightMode": True}
        with tempfile.TemporaryDirectory() as work:
            probe = Path(work) / "appearance"
            compile_host(Path(__file__).with_name("cp_appearance_native.c"), probe)
            for mode in (1, 2):
                for policy, car, night in ((0, 0, False), (0, 1, True), (0, -1, None), (1, 1, False), (2, 0, True)):
                    with self.subTest(mode=mode, policy=policy, car=car):
                        patch = plistlib.loads(subprocess.check_output(
                            [probe, "overlay", str(0x50 | policy), str(car), str(mode)],
                            input=plistlib.dumps(stock, fmt=plistlib.FMT_BINARY)))
                        if night is None:
                            self.assertNotIn("nightMode", patch)
                        else:
                            self.assertIs(patch["nightMode"], night)
                        self.assertEqual(len(patch["displays"]), mode)
                        for display in patch["displays"]:
                            self.assertTrue(keys.isdisjoint(display))
                        self.assertEqual(patch["displays"][0]["viewAreas"][0]["viewAreaStatusBarEdge"],
                                         2 if mode == 2 else 1)
                        self.assertNotIn("displayPlugins", patch["displayPanels"][0])
                        if mode == 2:
                            self.assertIn("uiSyncInfo", patch)
                            self.assertEqual(patch["displayPanels"][1]["displayPlugins"][0]["uid"], "Cluster_Display")

    def test_s2_automatic_defaults_keep_stock_ui_and_follow_root_night(self):
        stock = {"displays": [{"uuid": "Stock_Main", "widthPixels": 1920, "heightPixels": 720,
                               "uiAppearanceMode": 1, "uiAppearanceSetting": 2,
                               "mapAppearanceMode": 1, "mapAppearanceSetting": 2}],
                 "nightMode": True}
        with tempfile.TemporaryDirectory() as work:
            probe = Path(work) / "appearance"
            compile_host(Path(__file__).with_name("cp_appearance_native.c"), probe)
            for mode in (1, 2):
                for policy in (1, 2):
                    with self.subTest(mode=mode, policy=policy):
                        patch = plistlib.loads(subprocess.check_output(
                            [probe, "overlay", str(0x60 | policy), str(2 - policy), str(mode)],
                            input=plistlib.dumps(stock, fmt=plistlib.FMT_BINARY)))
                        expected = policy - 1
                        self.assertIs(patch["nightMode"], bool(expected))
                        main = patch["displays"][0]
                        self.assertEqual((main["mapAppearanceMode"], main["mapAppearanceSetting"]),
                                         (0, 0) if mode == 2 else (expected, 1))
                        if mode == 2:
                            self.assertEqual(main["uuid"], "Center_Display")
                            self.assertNotIn("uiAppearanceMode", main)
                            self.assertNotIn("uiAppearanceSetting", main)
                            cluster = patch["displays"][1]
                            self.assertEqual(cluster["uuid"], "Cluster_Display")
                            for target in ("ui", "map"):
                                self.assertEqual((cluster[target + "AppearanceMode"],
                                                  cluster[target + "AppearanceSetting"]), (expected, 0))
                            self.assertNotIn("displayPlugins", patch["displayPanels"][0])
                        else:
                            self.assertEqual((main["uiAppearanceMode"], main["uiAppearanceSetting"]), (expected, 1))
            empty = {"displays": [{"uuid": "OEM", "widthPixels": 1920, "heightPixels": 720}]}
            for policy, car, night in ((0, 0, False), (0, 1, True), (1, 1, False), (2, 0, True)):
                with self.subTest(policy=policy, car=car):
                    patch = plistlib.loads(subprocess.check_output(
                        [probe, "overlay", str(0x60 | policy), str(car), "2"],
                        input=plistlib.dumps(empty, fmt=plistlib.FMT_BINARY)))
                    self.assertIs(patch["nightMode"], night)
                    for key in ("uiAppearanceMode", "uiAppearanceSetting", "mapAppearanceMode", "mapAppearanceSetting"):
                        value = patch["displays"][0][key]
                        self.assertIs(type(value), int)
                        self.assertEqual(value, 0)
                        cluster_value = patch["displays"][1][key]
                        self.assertIs(type(cluster_value), int)
                        self.assertEqual(cluster_value, int(night) if key.endswith("Mode") else 0)

    def test_s2_center_map_profile_moves_only_the_center_map_setting(self):
        """DCP2 byte 6 bits 4..6 (private profile): /info c_map follows M0/M2 in S2 only; c_ui, k_ui, k_map and the
        root nightMode keep the baseline USER (1) at the same effective brightness."""
        stock = {"displays": [{"uuid": "Stock_Main", "widthPixels": 1920, "heightPixels": 720}]}
        expected_center_map = {0: 1, 1: 1, 2: 0, 3: 2, 4: 1}  # D, R, M0, M2, DA
        with tempfile.TemporaryDirectory() as work:
            probe = Path(work) / "appearance"
            compile_host(Path(__file__).with_name("cp_appearance_native.c"), probe)
            for mode in (1, 2):
                for code, center_map in expected_center_map.items():
                    with self.subTest(mode=mode, profile=code):
                        byte6 = 1 | (code << 4)  # pinned light + profile
                        patch = plistlib.loads(subprocess.check_output(
                            [probe, "overlay", str(byte6), "0", str(mode)],
                            input=plistlib.dumps(stock, fmt=plistlib.FMT_BINARY)))
                        self.assertFalse(patch["nightMode"])
                        main = patch["displays"][0]
                        self.assertEqual((main["uiAppearanceMode"], main["uiAppearanceSetting"]), (0, 1))
                        self.assertEqual((main["mapAppearanceMode"], main["mapAppearanceSetting"]),
                                         (0, center_map if mode == 2 else 1))
                        if mode == 2:
                            cluster = patch["displays"][1]
                            self.assertEqual(cluster["uuid"], "Cluster_Display")
                            self.assertEqual((cluster["uiAppearanceSetting"], cluster["mapAppearanceSetting"]), (1, 1))
                            self.assertEqual((cluster["uiAppearanceMode"], cluster["mapAppearanceMode"]), (0, 0))
            # Tickets: target 1 carries the same value as /info c_map, latched once per session; S0 release is USER.
            subprocess.run([probe, "map-profile"], check=True, timeout=60)


class ThemeNegProfileLatch(unittest.TestCase):
    """[P2-2] cptheme_neg prof= at session end reports the profile latched when that session started."""

    OWNER = ROOT / "src/kr-projection-owner/DanpungProjectionOwner.java"

    @classmethod
    def extract(cls, source: str, header: str) -> str:
        start = source.index(header)
        depth = 0
        for at in range(source.index("{", start), len(source)):
            depth += {"{": 1, "}": -1}.get(source[at], 0)
            if depth == 0:
                return source[start:at + 1]
        raise AssertionError("unterminated " + header)

    def test_end_record_uses_the_profile_latched_at_session_start(self):
        source = self.OWNER.read_text(encoding="utf-8")
        latch = self.extract(source, "static final class ThemeNegProf {")
        harness = (
            "public final class ThemeNegProfTest {\n" + latch + "\n"
            "    static void eq(int got, int want, String label) {\n"
            "        if (got != want) throw new AssertionError(label + \": \" + got + \" != \" + want);\n"
            "    }\n"
            "    public static void main(String[] args) {\n"
            "        ThemeNegProf p = new ThemeNegProf();\n"
            "        eq(p.start(7L, 3), 3, \"start of session 7 latches M2\");\n"
            "        eq(p.of(7L, 0), 3, \"end of session 7 keeps M2 after the property changed\");\n"
            "        eq(p.of(8L, 4), 4, \"an end for a generation that never started reports the live value\");\n"
            "        eq(p.of(7L, 1), 3, \"... and does not move session 7's latch\");\n"
            "        eq(p.start(8L, 0), 0, \"session 8 latches its own profile\");\n"
            "        eq(p.of(8L, 4), 0, \"session 8 end keeps D\");\n"
            "        eq(p.of(0L, 2), 2, \"no session generation reports the live value\");\n"
            "        eq(p.start(0L, 2), 2, \"generation 0 never latches\");\n"
            "        eq(p.of(8L, 1), 0, \"generation 0 records do not disturb the latch\");\n"
            "        System.out.println(\"ThemeNegProf ok\");\n"
            "    }\n"
            "}\n")
        with tempfile.TemporaryDirectory() as work:
            src = Path(work) / "ThemeNegProfTest.java"
            src.write_text(harness, encoding="utf-8", newline="\n")
            classes = Path(work) / "classes"
            from tools.build import ensure_wireless_host
            ensure_wireless_host()
            compile_java([src, ROOT / "src/kr-usbwifi-existing/kr/danpung/usbexisting/WirelessPolicy.java"], classes)
            out = subprocess.run([jdk("java"), "-cp", str(classes), "ThemeNegProfTest"],
                                 cwd=work, timeout=60, check=True, capture_output=True, text=True)
            self.assertIn("ThemeNegProf ok", out.stdout)

    def test_confirmed_end_keeps_session_and_profile_after_new_start(self):
        from tests.core.test_route_silence import compile_fixture

        harness = """\
package com.ev6.cpwl;

import android.os.SystemProperties;
import android.util.Log;
import com.daudio.app.dipo.telechips.CarPlayService;
import java.io.File;
import java.util.ArrayList;

public final class ThemeNegEndRace {
    public static void main(String[] args) throws Exception {
        CarPlayService service = new CarPlayService();
        DanpungProjectionOwner owner = new DanpungProjectionOwner(service);
        DanpungProjectionOwner.current = owner;
        DanpungProjectionOwner.testThemeFilesDir = new File(args[0]);
        SystemProperties.set("sys.danpung.cpmap.diag", "m2");
        DanpungProjectionOwner.created(service);
        DanpungProjectionOwner.started(service, 1);
        long genA = owner.generation;
        SystemProperties.set("sys.danpung.cpmap.diag", "r");

        Thread end = new Thread(() -> DanpungProjectionOwner.finalized(service, 1));
        end.setDaemon(true);
        long genB;
        synchronized (DanpungProjectionOwner.APPEARANCE_LOCK) {
            end.start();
            // finalized() releases the owner monitor after marking A finalized, then
            // waits for this appearance lock before it reaches the notification.
            long deadline = System.nanoTime() + 5_000_000_000L;
            for (;;) {
                synchronized (owner) {
                    if (owner.has(DanpungProjectionOwner.FINALIZED)) break;
                }
                if (System.nanoTime() >= deadline) throw new AssertionError("A never finalized");
                Thread.sleep(1L);
            }
            SystemProperties.set("sys.danpung.cpmap.diag", "m0");
            DanpungProjectionOwner.created(service);
            DanpungProjectionOwner.started(service, 1);
            genB = owner.generation;
            if (genB <= genA) throw new AssertionError("B did not advance the generation");
        }
        end.join(5_000L);
        if (end.isAlive()) throw new AssertionError("A's end notification did not finish");

        ArrayList<String> rows = new ArrayList<String>();
        for (String line : Log.lines) if (line.startsWith("cptheme_neg ")) rows.add(line);
        if (rows.size() != 3
                || !rows.get(0).contains(" prof=3 sess=" + genA + " ")
                || !rows.get(1).contains(" prof=2 sess=" + genB + " ")
                || !rows.get(2).contains(" prof=3 sess=" + genA + " ")) {
            throw new AssertionError("Expected A start, B start, A end with A's profile: " + rows);
        }
        System.out.println("ThemeNegEndRace ok");
    }
}
"""
        with tempfile.TemporaryDirectory() as work:
            workdir = Path(work)
            src = workdir / "ThemeNegEndRace.java"
            src.write_text(harness, encoding="utf-8", newline="\n")
            classes = compile_fixture(workdir, extra=[src])
            out = subprocess.run(
                [jdk("java"), "-cp", str(classes), "com.ev6.cpwl.ThemeNegEndRace", work],
                cwd=work, timeout=30, check=True, capture_output=True, text=True,
            )
            self.assertIn("ThemeNegEndRace ok", out.stdout)

    def test_end_cleanup_cannot_consume_new_theme_and_climate(self):
        """확정된 A 종료 통지가 늦어져도 B의 채널과 최초 주야간 전송은 B의 종료까지 살아 있어야 한다."""
        from tests.core.test_route_silence import compile_fixture

        harness = """\
package com.ev6.cpwl;

import com.daudio.app.dipo.telechips.CarPlayService;
import kr.danpung.cpc.DanpungClimate;
import kr.danpung.cpc.DanpungTheme;
import java.io.File;

public final class ThemeCleanupRace {
    public static final class DelayedStatus extends android.dipo.DiPOManager {
        final java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch resume = new java.util.concurrent.CountDownLatch(1);
        public int getDiPOConnectStatus() {
            entered.countDown();
            try { resume.await(); } catch (InterruptedException e) { throw new AssertionError(e); }
            return STATUS_SESSION_FINALIZED;
        }
    }
    static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why + " open=" + DanpungTheme.openSessions()
            + " channels=" + DanpungTheme.channelEndCalls + " climate=" + DanpungClimate.finalizedCalls);
    }
    public static void main(String[] args) throws Exception {
        CarPlayService service = new CarPlayService();
        service.dipoService = new android.dipo.DiPOManager();
        DanpungProjectionOwner owner = new DanpungProjectionOwner(service);
        boolean fallback = args[1].startsWith("ownerless");
        boolean failed = "ownerless-failed".equals(args[1]);
        DanpungProjectionOwner.current = fallback ? null : owner;
        DanpungProjectionOwner.testThemeFilesDir = new File(args[0]);
        DanpungProjectionOwner.created(service);
        DanpungProjectionOwner.started(service, 1);
        long genA = owner.generation;
        if ("audio".equals(args[1])) {
            Thread paused = new Thread(() -> DanpungProjectionOwner.finalized(service, 1));
            paused.setDaemon(true);
            synchronized (DanpungProjectionOwner.AutoCarPlay.class) {
                paused.start();
                long deadline = System.nanoTime() + 5_000_000_000L;
                for (;;) {
                    StackTraceElement[] frames = paused.getStackTrace();
                    if (paused.getState() == Thread.State.BLOCKED && frames.length > 0
                            && "captureEnding".equals(frames[0].getMethodName())) break;
                    check(System.nanoTime() < deadline, "A never reached audio snapshot");
                    Thread.sleep(1L);
                }
                DanpungProjectionOwner.created(service);
                DanpungProjectionOwner.started(service, 1);
                DanpungProjectionOwner.AutoCarPlay.onActivated(service, 1);
            }
            paused.join(5_000L);
            check(!paused.isAlive() && DanpungProjectionOwner.AutoCarPlay.liveService == service
                    && DanpungProjectionOwner.AutoCarPlay.snapshot == null, "A took B's audio snapshot");
            System.out.println("ThemeCleanupRace ok");
            return;
        }
        if (args[1].startsWith("status-")) {
            boolean duplicate = "status-duplicate".equals(args[1]);
            int previousEnds = duplicate ? 1 : 0;
            if (duplicate) DanpungProjectionOwner.finalized(service, 1);
            DelayedStatus dipo = new DelayedStatus();
            service.dipoService = dipo;
            Thread paused = new Thread(() -> DanpungProjectionOwner.finalized(service, 1));
            paused.setDaemon(true);
            paused.start();
            check(dipo.entered.await(5, java.util.concurrent.TimeUnit.SECONDS), "no status query");
            DanpungProjectionOwner.created(service);
            DanpungProjectionOwner.started(service, 1);
            dipo.resume.countDown();
            paused.join(5_000L);
            check(!paused.isAlive() && owner.generation > genA && owner.has(DanpungProjectionOwner.STARTED) && !owner.has(DanpungProjectionOwner.FINALIZED)
                    && DanpungTheme.openSessions() > 0L && DanpungTheme.channelEndCalls == previousEnds
                    && DanpungClimate.finalizedCalls == previousEnds, "delayed status ended B");
            DanpungProjectionOwner.finalized(service, 1);
            check(owner.has(DanpungProjectionOwner.FINALIZED) && DanpungTheme.openSessions() == 0L
                    && DanpungTheme.channelEndCalls == previousEnds + 1
                    && DanpungClimate.finalizedCalls == previousEnds + 1, "B end consumed by stale A");
            System.out.println("ThemeCleanupRace ok");
            return;
        }
        boolean recheck = "recheck".equals(args[1]);
        if (recheck) {
            java.lang.reflect.Field state=DanpungProjectionOwner.class.getDeclaredField("ending");
            state.setAccessible(true);
            ((int[])state.get(owner))[0] |= 16;
        }
        Thread end = new Thread(recheck
                ? new DanpungProjectionOwner.Work(owner, genA, DanpungProjectionOwner.OP_RECHECK_FINALIZE, null, 0)
                : () -> {
                    if (failed) DanpungProjectionOwner.sessionFailed(service);
                    else DanpungProjectionOwner.finalized(service, 1);
                });
        end.setDaemon(true);
        Object initial = new Object();
        // A has committed its end under the owner monitor. Pause before cleanup on the
        // appearance lock (normal callback) or at the diagnostic sequence counter (worker).
        synchronized (recheck || (fallback && !failed)
                ? DanpungProjectionOwner.class : DanpungProjectionOwner.APPEARANCE_LOCK) {
            end.start();
            long deadline = System.nanoTime() + 5_000_000_000L;
            for (;;) {
                if (fallback) {
                    if (end.getState() == Thread.State.BLOCKED) break;
                } else synchronized (owner) {
                    if (owner.has(DanpungProjectionOwner.FINALIZED)) break;
                }
                check(System.nanoTime() < deadline, "A never finalized");
                Thread.sleep(1L);
            }
            if (!"ownerless-started".equals(args[1])) DanpungProjectionOwner.created(service);
            DanpungProjectionOwner.started(service, 1);
            DanpungProjectionOwner.armInitialNightModeOnActivated(initial);
        }
        end.join(5_000L);
        check(!end.isAlive() && (fallback || (owner.generation > genA && owner.has(DanpungProjectionOwner.STARTED) && !owner.has(DanpungProjectionOwner.FINALIZED))),
              "B is not live");
        if (!fallback) DanpungProjectionOwner.finalized(new CarPlayService(), 1);
        check(DanpungTheme.openSessions() > 0L && DanpungTheme.channelEndCalls == 0
                && DanpungClimate.finalizedCalls == 0, "A cleared B");
        check(DanpungProjectionOwner.consumeInitialNightMode(initial), "A consumed B's initial night mode");
        if (!fallback) DanpungProjectionOwner.finalized(service, 1);
        DanpungProjectionOwner.finalized(service, 1);
        check(DanpungTheme.openSessions() == 0L && DanpungTheme.channelEndCalls == 1
                && DanpungClimate.finalizedCalls == 1, "B should close exactly once");
        System.out.println("ThemeCleanupRace ok");
    }
}
"""
        with tempfile.TemporaryDirectory() as work:
            workdir = Path(work)
            src = workdir / "ThemeCleanupRace.java"
            src.write_text(harness, encoding="utf-8", newline="\n")
            classes = compile_fixture(workdir, extra=[src])
            for case in ("callback", "recheck", "ownerless", "ownerless-started", "ownerless-failed",
                         "status-duplicate", "status-retiring", "audio"):
                with self.subTest(case=case):
                    out = subprocess.run(
                        [jdk("java"), "-cp", str(classes), "com.ev6.cpwl.ThemeCleanupRace", work, case],
                        cwd=work, timeout=20, capture_output=True, text=True,
                    )
                    self.assertEqual(out.returncode, 0, out.stderr)
                    self.assertIn("ThemeCleanupRace ok", out.stdout)
