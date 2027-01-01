#!/usr/bin/env python3
"""Host regression tests for AA Hero calibrated rail geometry, Preset 7, aa_dpi=160,
DanpungManager 3-state layout UX, unread job banner isolation, and dp-manager shell contracts.
"""

from __future__ import annotations

import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
TOOLS_DIR = ROOT / "tools"
MANAGER_SRC = ROOT / "toolchain" / "manager" / "app" / "src" / "kr" / "danpung" / "manager"
LANES_SRC = ROOT / "src" / "kr-lanes"
SHELL_DIR = ROOT / "packaging" / "runtime" / "dp-manager"

if str(TOOLS_DIR) not in sys.path:
    sys.path.insert(0, str(TOOLS_DIR))

from build import compile_java, jdk, host_library  # noqa: E402
import package_format as fmt  # noqa: E402


JAVA_DRIVER = r'''
package kr.danpung.manager;

import java.util.Arrays;
import java.util.List;
import kr.danpung.DanpungCcProto;
import kr.danpung.AaCodecProbe;

public final class ManagerR2Test {
    private static int passed;

    private static void check(String name, boolean ok) {
        if (!ok) throw new AssertionError("FAIL: " + name);
        passed++;
    }

    public static void main(String[] args) {
        System.load(args[0]);
        // 1. Constants & FAN_SPEED height honesty (172dp in both stepper and compact modes)
        check("calibrated constants 172/64/12/40/108/152",
                ClimateLayoutSpec.STEPPER_DP == 172
                && ClimateLayoutSpec.ICON_DP == 64
                && ClimateLayoutSpec.ITEM_GAP_DP == 12
                && ClimateLayoutSpec.LEFT_RESERVE_DP == 40
                && ClimateLayoutSpec.RIGHT_NO_OVERFLOW_RESERVE_DP == 108
                && ClimateLayoutSpec.RIGHT_WITH_OVERFLOW_RESERVE_DP == 152);
        check("FAN_SPEED is 172dp in both stepper and compact modes with honest badge",
                ClimateLayoutSpec.itemDp("FAN_SPEED", false) == 172
                && ClimateLayoutSpec.itemDp("FAN_SPEED", true) == 172
                && ClimateLayoutSpec.itemDp("TEMP_DRV", false) == 172
                && ClimateLayoutSpec.itemDp("AC", false) == 64
                && "3칸 스텝퍼".equals(ClimateLayoutSpec.info("FAN_SPEED").badge));

        // 2. Presets 1..7 inventory + exact 1:1 parity with DanpungCcProto (controls, rails, compact, fingerprint)
        check("7 presets defined and parseStrict accepts 1..7, rejects 0 and 8",
                ClimateLayoutSpec.PRESETS.length == 7
                && ClimateLayoutSpec.isValidSpec("1")
                && ClimateLayoutSpec.isValidSpec("6")
                && ClimateLayoutSpec.isValidSpec("7")
                && !ClimateLayoutSpec.isValidSpec("0")
                && !ClimateLayoutSpec.isValidSpec("8"));

        check("recommended pickers 1, 6, 7 only", ClimateLayoutSpec.UI_PRESETS.length == 3
                && ClimateLayoutSpec.UI_PRESETS[0].id == 1 && ClimateLayoutSpec.UI_PRESETS[1].id == 6
                && ClimateLayoutSpec.UI_PRESETS[2].id == 7);
        for (int id = 2; id <= 5; id++) {
            ClimateLayoutSpec old = ClimateLayoutSpec.parseStrict(Integer.toString(id));
            check("legacy numbered presets retain their wire identity when reopened",
                    old.matchedPreset() == id && old.toWireSpec().equals(Integer.toString(id)));
        }
        for (int slot = 1; slot <= 3; slot++) {
            check("bidirectional slot grammar and validated state",
                    Bridge.allowedAction("cc-preset-save " + slot + " 6")
                    && Bridge.allowedAction("cpcc-preset-save " + slot + " v1:0")
                    && Bridge.allowedAction("cc-preset-clear " + slot)
                    && Bridge.allowedAction("cpcc-preset-clear " + slot)
                    && !Bridge.allowedAction("cc-preset-save " + slot + " 8")
                    && !Bridge.allowedAction("cpcc-preset-save " + slot + " v1:01")
                    && !Bridge.allowedAction("cc-preset-clear " + slot + " extra")
                    && StatusModel.parse("cc_preset_" + slot + "=7").userPreset(false, slot).equals("7")
                    && StatusModel.parse("cpcc_preset_" + slot + "=v1:0").userPreset(true, slot).equals("v1:0"));
        }
        check("CarPlay audio tuning has no public control", Bridge.allowedAction("diag health")
                && !Bridge.allowedAction("set cp_keepbt off")
                && !Bridge.allowedAction("set cp_nav_audio default")
                && !Bridge.allowedAction("set cp_nav_audio pcm")
                && !Bridge.allowedAction("set cp_nav_audio grace"));
        check("cp_appearance accepts exactly auto, light and dark",
                Bridge.allowedAction("set cp_appearance auto") && Bridge.allowedAction("set cp_appearance light")
                && Bridge.allowedAction("set cp_appearance dark")
                && !Bridge.allowedAction("set cp_appearance on") && !Bridge.allowedAction("set cp_appearance Dark")
                && !Bridge.allowedAction("set cp_appearance dark extra") && !Bridge.allowedAction("set cp_appearance "));
        check("CarPlay status line identifies the last DiPO signal only",
                "CarPlay 최근 신호 야간 · 차량 입력 주간".equals(
                        StatusModel.parse("cp_appearance=dark\ncp_appearance_live=v1;2;0;1;2;3\n").cpAppearanceStateLine())
                && "CarPlay 주야간 신호 대기 중".equals(
                        StatusModel.parse("cp_appearance=auto\ncp_appearance_live=unobserved\n").cpAppearanceStateLine())
                && "CarPlay 주야간 신호 미확인".equals(
                        StatusModel.parse("cp_appearance=light\ncp_appearance_live=unreadable\n").cpAppearanceStateLine())
                && "CarPlay 최근 신호 미확인 · 차량 입력 미확인".equals(
                        StatusModel.parse("cp_appearance=auto\ncp_appearance_live=v1;0;-1;-1;1;0\n").cpAppearanceStateLine()));
        check("reject invalid slots and malformed values", !Bridge.allowedAction("cc-preset-save 4 1")
                && !Bridge.allowedAction("cpcc-preset-save 1 v1:1;id")
                && StatusModel.parse("cpcc_preset_1=bad").userPreset(true, 1).isEmpty());
        // Presets 6 and 7 retain their layouts.
        ClimateLayoutSpec p6 = ClimateLayoutSpec.preset(6);
        check("Preset 6 preserved intact with compactFan=true and honest wording",
                p6.isCompactFan()
                && p6.left().equals(Arrays.asList("TEMP_DRV", "SMART_SEAT_DRV", "STEER_HEAT", "FAN_SPEED", "RECIRC", "FRONT_DEF", "REAR_DEF"))
                && p6.right().equals(Arrays.asList("TEMP_PASS", "SMART_SEAT_PASS", "AC", "FAN_DIR", "DUAL"))
                && !ClimateLayoutSpec.presetInfo(6).description.contains("64"));

        // Preset 7 exact spec
        ClimateLayoutSpec p7 = ClimateLayoutSpec.preset(7);
        check("Preset 7 omits TEMP_DRV/TEMP_PASS, compactFan=true, exact 6 left / 6 right",
                p7.isCompactFan()
                && "7. 물리온도 제외 · 열선·풍량 집중".equals(ClimateLayoutSpec.presetInfo(7).shortTitle)
                && !p7.contains("TEMP_DRV") && !p7.contains("TEMP_PASS")
                && p7.left().equals(Arrays.asList("SMART_SEAT_DRV", "STEER_HEAT", "FAN_SPEED", "RECIRC", "FRONT_DEF", "REAR_DEF"))
                && p7.right().equals(Arrays.asList("SMART_SEAT_PASS", "FAN_DIR", "AC", "DUAL", "HEAT_RL", "HEAT_RR"))
                && "7".equals(p7.toWireSpec())
                && p7.matchedPreset() == 7);

        check("CAF accepts only canonical versioned masks, including selecting no climate elements",
                Bridge.allowedAction("cpcc-layout v1:0") && Bridge.allowedAction("cpcc-layout v1:" + CpClimateLayout.FULL)
                && !Bridge.allowedAction("cpcc-layout v1:01") && !Bridge.allowedAction("cpcc-layout v1:-1")
                && !Bridge.allowedAction("cpcc-layout v1:" + (CpClimateLayout.FULL + 1))
                && !Bridge.allowedAction("cpcc-layout v1:1;id") && !Bridge.allowedAction("cpcc-layout v2:0"));
        StatusModel caf = StatusModel.parse("cpcc_layout=v1:0\ncpcc_caps=4194303\ncpcc_detected=0\n");
        check("CAF 2-state detection, cpcc_detected fallback, and non-stripping helpers",
                caf.cpClimateLayout() == 0 && caf.cpClimateCaps() == 4194303 && caf.cpClimateDetected() == 0
                && StatusModel.parse("").cpClimateLayout() == CpClimateLayout.DEFAULT
                && StatusModel.parse("").cpClimateDetected() == -1
                && StatusModel.parse("cpcc_caps=16\n").cpClimateDetected() == 16
                && StatusModel.parse("cpcc_caps=16\ncpcc_detected=-1\n").cpClimateDetected() == -1
                && StatusModel.parse("cpcc_caps=16\ncpcc_detected=bad\n").cpClimateDetected() == -1
                && StatusModel.parse("cpcc_detected=4194303\n").cpClimateDetected() == 4194303
                && StatusModel.parse("cpcc_detected=4194304\n").cpClimateDetected() == -1
                && CpClimateLayout.EQUIPMENT == 4166736
                && CpClimateLayout.selectedForVehicle(CpClimateLayout.FULL, -1) == CpClimateLayout.FULL
                && CpClimateLayout.selectedForVehicle(CpClimateLayout.FULL, 0) == CpClimateLayout.FULL
                && CpClimateLayout.selectedForVehicle(1, 0) == 1
                && CpClimateLayout.detectedIn(CpClimateLayout.FULL, -1) == 0
                && CpClimateLayout.undetectedIn(CpClimateLayout.FULL, -1) == CpClimateLayout.EQUIPMENT
                && CpClimateLayout.detectedIn(17, 16) == 16
                && CpClimateLayout.undetectedIn(17, 16) == 0
                && CpClimateLayout.detectedIn(17, 0) == 0
                && CpClimateLayout.undetectedIn(17, 0) == 16
                && CpClimateLayout.RECOMMENDED == 4194207 && CpClimateLayout.FULL == 4194303
                && CpClimateLayout.group(17) == 1 && CpClimateLayout.group(18) == 3
                && CpClimateLayout.group(20) == 1 && CpClimateLayout.group(21) == 2);

        int[][] expectedRails = {{6, 7}, {4, 9}, {6, 8}, {4, 5}, {1, 2}, {7, 5}, {6, 6}};
        int[] leftHeights = {552, 508, 552, 400};
        for (int id = 1; id <= 7; id++) {
            ClimateLayoutSpec ui = ClimateLayoutSpec.preset(id);
            int[] proto = DanpungCcProto.presetSpec(id);
            int[] parsed = AaCodecProbe.parseLayout(Integer.toString(id));
            int[] fromV2 = AaCodecProbe.parseLayout(ui.toCustomSpec());
            check("Preset " + id + " 1:1 parity between ClimateLayoutSpec and DanpungCcProto",
                    parsed != null && fromV2 != null
                    && DanpungCcProto.layoutId(proto) == id
                    && DanpungCcProto.isCompactFan(proto) == ui.isCompactFan()
                    && ui.left().size() == expectedRails[id - 1][0]
                    && ui.right().size() == expectedRails[id - 1][1]
                    && AaCodecProbe.leftCount(proto) == ui.left().size()
                    && AaCodecProbe.rightCount(proto) == ui.right().size()
                    && AaCodecProbe.specFingerprint(proto) == ui.specFingerprint()
                    && AaCodecProbe.specFingerprint(fromV2) == ui.specFingerprint());
            if (id <= leftHeights.length) {
                check("Preset " + id + " uses one fewer icon and gap on the left",
                        ui.computeRail(true, 216).totalDp == leftHeights[id - 1]);
            }
        }

        check("AA catalog has 20 widgets; legacy IDs 5 and 19 remain reserved",
                ClimateLayoutSpec.CATALOG.length == 20 && ClimateLayoutSpec.info("AUTO") == null
                && ClimateLayoutSpec.info("POWER") == null);
        for (int i = 0; i < ClimateLayoutSpec.CATALOG.length; i++) {
            ClimateLayoutSpec.WidgetInfo widget = ClimateLayoutSpec.CATALOG[i];
            String wire = "v2:stepper:" + widget.id + ":-";
            check("stable token ID matches runtime for " + widget.id,
                    widget.tokenIndex == (i < 5 ? i : i < 18 ? i + 1 : i + 2)
                    && ClimateLayoutSpec.parseStrict(wire).specFingerprint()
                        == AaCodecProbe.specFingerprint(AaCodecProbe.parseLayout(wire)));
        }
        String liveCustom = "v2:compact:SMART_SEAT_DRV,STEER_HEAT,FAN_SPEED,RECIRC,FRONT_DEF:"
                + "SMART_SEAT_PASS,FAN_DIR,HEAT_RL,HEAT_RR,REAR_DEF";
        check("captured 5+5 compact layout retains fingerprint 131616",
                ClimateLayoutSpec.parseStrict(liveCustom).specFingerprint() == 131616
                && AaCodecProbe.specFingerprint(AaCodecProbe.parseLayout(liveCustom)) == 131616);

        String[][] migrationCases = {
                {"v2:stepper:AUTO:-", "v3:stepper:-:-"},
                {"v2:compact:AUTO:POWER", "v3:compact:-:-"},
                {"v2:compact:-:POWER", "v3:compact:-:-"},
                {"v2:stepper:POWER:-", "v3:stepper:-:-"},
                {"v3:compact:-:POWER", "v3:compact:-:-"},
                {"v3:stepper:POWER:-", "v3:stepper:-:-"},
                {"v2:compact:POWER,FAN_SPEED:AUTO,AC", "v2:compact:FAN_SPEED:AC"},
                {"v2:stepper:POWER:AUTO", "v3:stepper:-:-"},
                {"v2:compact:AUTO:AC", "v2:compact:-:AC"},
                {"v2:stepper:AC:AUTO", "v2:stepper:AC:-"},
                {"v2:compact:STEER_HEAT,AUTO,FAN_SPEED:REAR_DEF", "v2:compact:STEER_HEAT,FAN_SPEED:REAR_DEF"},
                {"v2:stepper:TEMP_DRV,SMART_SEAT_DRV,DUAL,FRONT_DEF,REAR_DEF,HEAT_RL,POWER,AUTO:"
                    + "TEMP_PASS,SMART_SEAT_PASS,FAN_SPEED,AC,FAN_DIR,RECIRC,HEAT_RR",
                    ClimateLayoutSpec.preset(1).toCustomSpec()}
        };
        for (String[] migration : migrationCases) {
            String before = migration[0];
            String after = migration[1];
            ClimateLayoutSpec normalized = ClimateLayoutSpec.parseStrict(before);
            int[] runtime = AaCodecProbe.parseLayout(before);
            check("replay migrates exact AUTO and POWER tokens and preserves custom identity " + before,
                    normalized != null && after.equals(normalized.toWireSpec()) && normalized.matchedPreset() == 0
                    && after.equals(ClimateLayoutSpec.normalizeStoredSpec(after))
                    && runtime != null && DanpungCcProto.layoutId(runtime) == 0
                    && normalized.specFingerprint() == AaCodecProbe.specFingerprint(runtime)
                    && AaCodecProbe.leftCount(runtime) == normalized.left().size()
                    && AaCodecProbe.rightCount(runtime) == normalized.right().size()
                    && Bridge.allowedAction("cc-layout " + after)
                    && Bridge.allowedAction("cc-preset-save 1 " + after)
                    && !Bridge.allowedAction("cc-layout " + before)
                    && !Bridge.allowedAction("cc-preset-save 1 " + before)
                    && after.equals(StatusModel.parse("cc_layout=" + before).savedCcLayoutSpec())
                    && after.equals(StatusModel.parse("cc_preset_1=" + before).userPreset(false, 1)));
        }
        for (String invalid : new String[] {"v2:stepper:-:-",
                "v2:compact:AUTOMATIC:AC", "v2:stepper:AUTO:AUTO", "v2:stepper:AUTO,SMART_SEAT_DRV:HEAT_DRV",
                "v2:stepper:AUTO:", "v2:stepper:AUTO,POWER", "v2:stepper:AUTO,:AC",
                "v2:compact:POWER:POWER", "v2:compact:POWERFUL:AC",
                "v3:compact:POWER:POWER", "v3:compact:POWER:AC", "v3:stepper:AUTO:POWER", "v3:stepper:AC:-", "v3:stepper:AUTO:-"}) {
            check("invalid layout still rejected " + invalid,
                    ClimateLayoutSpec.parseStrict(invalid) == null
                    && AaCodecProbe.parseLayout(invalid) == null
                    && !Bridge.allowedAction("cc-layout " + invalid));
        }
        ClimateLayoutSpec emptyDraft = ClimateLayoutSpec.parseStrict("v2:compact:AUTO:POWER");
        check("legacy status-only layouts have zero items and edit into canonical v2",
                emptyDraft.isEmpty() && emptyDraft.totalCount() == 0 && emptyDraft.right().isEmpty()
                && emptyDraft.summaryLabel().contains("공조 항목 없음")
                && !emptyDraft.addToRail(true, "AUTO") && !emptyDraft.addToRail(false, "POWER")
                && emptyDraft.addToRail(true, "AC") && !emptyDraft.isEmpty()
                && "v2:compact:AC:-".equals(emptyDraft.toWireSpec()));

        // Custom v2 fingerprint parity & distinctness
        String customA = "v2:compact:SMART_SEAT_DRV,FAN_SPEED,AC:SMART_SEAT_PASS,POWER";
        String customB = "v2:compact:SMART_SEAT_DRV,FAN_SPEED,RECIRC:SMART_SEAT_PASS,POWER";
        ClimateLayoutSpec uiA = ClimateLayoutSpec.parseStrict(customA);
        ClimateLayoutSpec uiB = ClimateLayoutSpec.parseStrict(customB);
        int[] prA = AaCodecProbe.parseLayout(customA);
        int[] prB = AaCodecProbe.parseLayout(customB);
        check("Custom v2 fingerprint matches DanpungCcProto and distinguishes different same-size specs",
                uiA != null && uiB != null && prA != null && prB != null
                && uiA.specFingerprint() == AaCodecProbe.specFingerprint(prA)
                && uiB.specFingerprint() == AaCodecProbe.specFingerprint(prB)
                && uiA.specFingerprint() != uiB.specFingerprint());

        // 3. Asymmetric 2-pass rail capacity across all 5 DPIs x wide(722)/compact(1080 @ compactHeroDpi)
        String requested = "v2:compact:SMART_SEAT_DRV,STEER_HEAT,FAN_SPEED,RECIRC:SMART_SEAT_PASS,FAN_DIR,DUAL,HEAT_RL,HEAT_RR,FRONT_DEF";
        String balanced = "v2:compact:SMART_SEAT_DRV,STEER_HEAT,FAN_SPEED,RECIRC,FRONT_DEF:SMART_SEAT_PASS,FAN_DIR,DUAL,HEAT_RL,HEAT_RR";
        ClimateLayoutSpec original = ClimateLayoutSpec.parseStrict(requested);
        ClimateLayoutSpec fitted = original.balance(216, false, true);
        check("216 DPI saves the passenger seat first on right and appends only front defrost to left",
                fitted != null && balanced.equals(fitted.toWireSpec()) && fitted.isValid()
                && requested.equals(original.toWireSpec()) && !fitted.needsExpandPill(216, false));
        int[] send = AaCodecProbe.parseLayout(fitted.toWireSpec());
        check("next-session control group retains the passenger seat area and requested rail/order",
                fitted.specFingerprint() == AaCodecProbe.specFingerprint(send)
                && AaCodecProbe.side(send, 11) == 3 && AaCodecProbe.side(send, 8) == 2
                && Arrays.equals(AaCodecProbe.controls(send), new int[] {10,17,2,6,8,11,3,7,12,13}));
        check("no relocation at 200 DPI on wide or 216 DPI on 1920x1080, or when both rails are full",
                original.balance(200, false, true).equals(original) && original.balance(216, true, true).equals(original)
                && p7.balance(216, false, true).needsExpandPill(216, false));
        ClimateLayoutSpec multiTail = ClimateLayoutSpec.parseStrict(
                "v2:stepper:STEER_HEAT:SMART_SEAT_PASS,FAN_DIR,DUAL,HEAT_RL,HEAT_RR,FRONT_DEF,REAR_DEF,AC");
        ClimateLayoutSpec multiFit = multiTail.balance(216, false, true);
        check("a multi-item suffix retains order, area and number of controls on reconnect",
                multiFit != null && multiFit.left().equals(Arrays.asList("STEER_HEAT", "FRONT_DEF", "REAR_DEF", "AC"))
                && multiFit.totalCount() == multiTail.totalCount() && multiFit.right().get(0).equals("SMART_SEAT_PASS")
                && !multiFit.needsExpandPill(216, false));

        ClimateLayoutSpec leftHeavy = ClimateLayoutSpec.parseStrict(
                "v2:stepper:TEMP_DRV,STEER_HEAT,FRONT_DEF,REAR_DEF,RECIRC,AC:SMART_SEAT_PASS");
        ClimateLayoutSpec leftFit = leftHeavy.balance(216, false, true);
        check("left overflow can move shared AC right without changing either seat's area",
                !leftFit.needsExpandPill(216, false) && leftFit.right().equals(Arrays.asList("SMART_SEAT_PASS","AC"))
                && leftFit.left().contains("TEMP_DRV") && leftFit.left().contains("STEER_HEAT"));
        ClimateLayoutSpec reversed = original.swapRails(false);
        check("swap all is reversible and changes both preferences, not the seat IDs",
                reversed.left().equals(original.right()) && reversed.right().equals(original.left())
                && reversed.swapRails(false).equals(original));
        ClimateLayoutSpec sharedSwap = original.swapRails(true);
        check("swap shared leaves climate areas, rear seat and fan rail intact",
                sharedSwap.right().contains("RECIRC") && sharedSwap.left().contains("FRONT_DEF")
                && sharedSwap.left().contains("FAN_SPEED") && sharedSwap.right().contains("HEAT_RL"));
        for (boolean compact : new boolean[] {false,true}) {
            for (int dpi : new int[] {160,180,200,216,240}) {
                for (int preset = 1; preset <= 7; preset++) {
                    ClimateLayoutSpec src = ClimateLayoutSpec.preset(preset);
                    ClimateLayoutSpec out = src.balance(dpi,compact,false);
                    check("balance retains all controls and the original wire contract "+dpi+"/"+preset+"/"+compact,
                            out.isValid() && out.totalCount() == src.totalCount() && out.pool().size() == src.pool().size()
                            && out.balance(dpi,compact,false).equals(out)
                            && out.specFingerprint() == AaCodecProbe.specFingerprint(AaCodecProbe.parseLayout(out.toWireSpec())));
                    for (ClimateLayoutSpec.WidgetInfo w : ClimateLayoutSpec.CATALOG) {
                        check("retain seat and assignment "+w.id, src.contains(w.id) == out.contains(w.id)
                                && (!(w.id.endsWith("_DRV") || w.id.equals("STEER_HEAT")) || !out.right().contains(w.id))
                                && (!w.id.endsWith("_PASS") || !out.left().contains(w.id)));
                    }
                    if (out.needsExpandPill(dpi,compact)) {
                        int expected = 0;
                        for (int candidate : new int[] {200,180,160}) {
                            if (candidate < dpi && !src.balance(candidate,compact,true).needsExpandPill(candidate,compact)) {
                                expected = candidate; break;
                            }
                        }
                        check("nearest feasible lower DPI without item removal", src.recommendedDpi(dpi,compact) == expected);
                    }
                }
            }
        }
        check("recommend a known lower DPI only when the calibrated envelope fits",
                p7.recommendedDpi(216,false) == 180 && !p7.balance(180,false,true).needsExpandPill(180,false));
        check("r4 overflow meter counts total demand; one 76 dp slot respects its gap",
                original.computeRail(false,216,false).totalDp == 444 && original.computeRail(false,216,false).freeIconSlots()==0
                && original.computeRail(true,216,false).freeIconSlots()==1);

        int[][] wideCaps = {
            // dpi, left, rightNoOv, rightWithOv
            {240, 441, 373, 329},
            {216, 494, 426, 382},
            {200, 537, 469, 425},
            {180, 601, 533, 489},
            {160, 682, 614, 570}
        };
        for (int[] row : wideCaps) {
            check("NEEV wide(722) usable dp at " + row[0] + " DPI",
                    ClimateLayoutSpec.usableLeftDp(row[0], false) == row[1]
                    && ClimateLayoutSpec.usableRightNoOverflowDp(row[0], false) == row[2]
                    && ClimateLayoutSpec.usableRightWithOverflowDp(row[0], false) == row[3]);
        }
        // AX1 1920x1080 declares compactHeroDpi(aa_dpi) = round(dpi * 1080 / 768): the logical capacity tracks
        // the 1365x768-at-aa_dpi viewport within 1.5 dp (rounding of the declared density).
        int[][] compactCaps = {
            // dpi, declared, left, rightNoOv, rightWithOv
            {240, 338, 471, 403, 359},
            {216, 304, 528, 460, 416},
            {200, 281, 574, 506, 462},
            {180, 253, 643, 575, 531},
            {160, 225, 728, 660, 616}
        };
        for (int[] row : compactCaps) {
            check("AX1 compact(1080) usable dp at " + row[0] + " DPI",
                    ClimateLayoutSpec.compactHeroDpi(row[0]) == row[1]
                    && ClimateLayoutSpec.heroDeclaredDpi(row[0], true) == row[1]
                    && ClimateLayoutSpec.heroDeclaredDpi(row[0], false) == row[0]
                    && ClimateLayoutSpec.usableLeftDp(row[0], true) == row[2]
                    && ClimateLayoutSpec.usableRightNoOverflowDp(row[0], true) == row[3]
                    && ClimateLayoutSpec.usableRightWithOverflowDp(row[0], true) == row[4]
                    && Math.abs(ClimateLayoutSpec.heroHeightDpExact(row[0], true) - 768f * 160f / row[0]) < 1.5f
                    && Math.abs(ClimateLayoutSpec.screenWidthDp(row[0], true) - (1920f * 768f / 1080f) * 160f / row[0]) < 1.5f);
        }
        check("AX1 1920x1080 @ 160 DPI (declared 225) keeps the 1365x768 dp Hero viewport",
                ClimateLayoutSpec.COMPACT_HERO_WIDTH_PX == 1920 && ClimateLayoutSpec.COMPACT_HERO_HEIGHT_PX == 1080
                && ClimateLayoutSpec.screenWidthDp(160, true) == 1365
                && ClimateLayoutSpec.screenHeightDp(160, true) == 768);

        // 4. Legacy status markers are consumed before geometry or layout editing.
        check("AA-PWR: no height or gap for retired status markers",
                ClimateLayoutSpec.totalRailDp(Arrays.asList("POWER"), false) == 0
                && ClimateLayoutSpec.totalRailDp(Arrays.asList("AC", "POWER"), false) == 64
                && ClimateLayoutSpec.totalRailDp(Arrays.asList("POWER", "AC"), false) == 64
                && ClimateLayoutSpec.totalRailDp(Arrays.asList("AC", "POWER", "DUAL"), false) == 140);
        ClimateLayoutSpec.RailMetrics p6L180 = p6.computeRail(true, 180, false);
        ClimateLayoutSpec.RailMetrics p6R180 = p6.computeRail(false, 180, false);
        check("AA-PWR: Preset 6 right rail contains only drawn items",
                p6R180.items.size() == 5 && p6R180.drawnCount() == 5
                && p6R180.items.get(4).cumulativeDp == 476);
        String emptyV2 = "v2:compact:-:-";
        check("AA-PWR: reject regular v2 with no controls", ClimateLayoutSpec.parseStrict(emptyV2) == null
                && !Bridge.allowedAction("cc-layout " + emptyV2) && !Bridge.allowedAction("cc-preset-save 1 " + emptyV2)
                && StatusModel.parse("cc_preset_1=" + emptyV2 + "\n").userPreset(false, 1).isEmpty());
        ClimateLayoutSpec pwrOnlyLeft = ClimateLayoutSpec.parseStrict("v2:stepper:POWER:AC");
        check("AA-PWR: last visible widget survives removal attempts across rails",
                !pwrOnlyLeft.canRemove(false, 0) && !pwrOnlyLeft.remove(false, 0)
                && !pwrOnlyLeft.canRemove(true, 0) && "v2:stepper:-:AC".equals(pwrOnlyLeft.toWireSpec())
                && pwrOnlyLeft.summaryLabel().contains("좌 0 / 우 1"));
        ClimateLayoutSpec sameRail = ClimateLayoutSpec.parseStrict("v2:compact:AC,POWER:-");
        check("AA-PWR: same rail obeys last drawn guard and permits removal with two visible icons",
                !sameRail.canRemove(true, 0) && !sameRail.canRemove(true, 1)
                && sameRail.addToRail(false, "DUAL") && sameRail.remove(true, 0)
                && "v2:compact:-:DUAL".equals(sameRail.toWireSpec()));
        ClimateLayoutSpec.RailMetrics pwrOnly216 = pwrOnlyLeft.computeRail(true, 216, false);
        check("AA-PWR: a POWER-only rail is empty for geometry",
                pwrOnly216.drawnCount() == 0 && pwrOnly216.totalDp == 0 && pwrOnly216.visibleCount == 0
                && pwrOnly216.overflowCount == 0 && pwrOnly216.freeIconSlots() == (494 + 12) / 76);
        String s39Wire = "v2:compact:SMART_SEAT_DRV,STEER_HEAT,FAN_SPEED,RECIRC,FRONT_DEF:SMART_SEAT_PASS,FAN_DIR,DUAL,HEAT_RL,POWER";
        ClimateLayoutSpec s000039 = ClimateLayoutSpec.parseStrict(s39Wire);
        String headWire = "v2:compact:POWER,SMART_SEAT_DRV,FAN_SPEED:SMART_SEAT_PASS,AC";
        ClimateLayoutSpec powerHead = ClimateLayoutSpec.parseStrict(headWire);
        check("AA-PWR: legacy POWER at either end preserves remaining widget order",
                s000039 != null && s39Wire.replace(",POWER", "").equals(s000039.toWireSpec())
                && powerHead != null && headWire.replace("POWER,", "").equals(powerHead.toWireSpec())
                && s000039.specFingerprint() == AaCodecProbe.specFingerprint(AaCodecProbe.parseLayout(s39Wire)));
        for (boolean compact : new boolean[] {false, true}) {
            for (int dpi : new int[] {160, 180, 200, 216, 240}) {
                for (int preset = 1; preset <= 7; preset++) {
                    ClimateLayoutSpec src = ClimateLayoutSpec.preset(preset);
                    ClimateLayoutSpec out = src.balance(dpi, compact, false);
                    ClimateLayoutSpec few = src.balance(dpi, compact, true);
                    for (ClimateLayoutSpec layout : new ClimateLayoutSpec[]{src, out, few}) {
                        check("AA-PWR: status-only tokens are absent from balanced presets " + dpi + "/" + preset,
                                !layout.contains("POWER") && !layout.contains("AUTO"));
                        for (boolean left : new boolean[] {true, false}) {
                            ClimateLayoutSpec.RailMetrics m = layout.computeRail(left, dpi, compact);
                            check("AA-PWR: each layout item has a visible slot or overflow",
                                    m.drawnCount() == (left ? layout.left() : layout.right()).size()
                                    && m.visibleCount + m.overflowCount == m.drawnCount());
                        }
                    }
                }
            }
        }
        check("Preset 6 @ 180 DPI (722px): left matches the real-car photo; POWER no longer overflows right",
                p6L180.usableDp == 601 && p6L180.visibleCount == 5 && p6L180.overflowCount == 2
                && p6L180.visibleUsedDp == 584 && p6L180.totalDp == 736 && !p6L180.expandPill
                && "FRONT, REAR".equals(p6L180.overflowSummary())
                && p6R180.usableDp == 489 && p6R180.visibleCount == 5 && p6R180.overflowCount == 0
                && p6R180.visibleUsedDp == 476 && p6R180.totalDp == 476 && p6R180.expandPill
                && "".equals(p6R180.overflowSummary()));

        // Preset 7 @ 180 DPI -> Left 6/6 (552/601), Right 6/6 drawn (444/533), 0 overflow, NO expand pill!
        ClimateLayoutSpec.RailMetrics p7L180 = p7.computeRail(true, 180, false);
        ClimateLayoutSpec.RailMetrics p7R180 = p7.computeRail(false, 180, false);
        check("Preset 7 @ 180 DPI (722px) fits all 12 drawn widgets with 0 overflow and no [v] pill",
                p7L180.usableDp == 601 && p7L180.visibleCount == 6 && p7L180.overflowCount == 0
                && p7L180.visibleUsedDp == 552 && p7L180.totalDp == 552 && !p7L180.expandPill
                && p7R180.usableDp == 533 && p7R180.visibleCount == 6 && p7R180.overflowCount == 0
                && p7R180.visibleUsedDp == 444 && p7R180.totalDp == 444 && !p7R180.expandPill);

        // Preset 7 @ 160 DPI (wide & compact) -> 0 overflow
        check("Preset 7 @ 160 DPI fits every drawn widget on both NEEV(722) and AX1(768)",
                p7.computeRail(true, 160, false).overflowCount == 0
                && p7.computeRail(false, 160, false).overflowCount == 0
                && !p7.computeRail(false, 160, false).expandPill
                && p7.computeRail(true, 160, true).overflowCount == 0
                && p7.computeRail(false, 160, true).overflowCount == 0
                && !p7.computeRail(false, 160, true).expandPill);

        // Preset 7 @ 216 DPI -> top 5 Left (476/494) + top 5 Right (368/382) = 10 widgets on Screen #1
        ClimateLayoutSpec.RailMetrics p7L216 = p7.computeRail(true, 216, false);
        ClimateLayoutSpec.RailMetrics p7R216 = p7.computeRail(false, 216, false);
        check("Preset 7 @ 216 DPI (722px) shows 5/6 Left + 5/6 drawn Right = 10 widgets on Screen #1",
                p7L216.usableDp == 494 && p7L216.visibleCount == 5 && p7L216.overflowCount == 1
                && p7L216.visibleUsedDp == 476 && "REAR".equals(p7L216.overflowSummary())
                && p7R216.usableDp == 382 && p7R216.visibleCount == 5 && p7R216.overflowCount == 1
                && p7R216.visibleUsedDp == 368 && p7R216.expandPill
                && "2열(우)".equals(p7R216.overflowSummary()));

        // Coupled 2-pass check: left overflows while right fits H-108 (520 <= 533) -> right STILL drops to H-152 (489) and overflows 1!
        ClimateLayoutSpec coupled = ClimateLayoutSpec.parseStrict(
                "v2:compact:TEMP_DRV,FAN_SPEED,SMART_SEAT_DRV,STEER_HEAT,RECIRC,FRONT_DEF:SMART_SEAT_PASS,FAN_DIR,AC,DUAL,HEAT_RL,HEAT_RR,REAR_DEF");
        ClimateLayoutSpec.RailMetrics cL = coupled.computeRail(true, 180, false);
        ClimateLayoutSpec.RailMetrics cR = coupled.computeRail(false, 180, false);
        check("Coupled 2-pass: left overflow triggers right [v] pill (533->489), pushing 7th right item into drawer",
                cL.overflowCount > 0 && cR.expandPill && cR.usableDp == 489 && cR.visibleCount == 6 && cR.overflowCount == 1);
        ClimateLayoutSpec coupledPower = ClimateLayoutSpec.parseStrict(
                "v2:compact:TEMP_DRV,FAN_SPEED,SMART_SEAT_DRV,STEER_HEAT,RECIRC,FRONT_DEF:SMART_SEAT_PASS,FAN_DIR,AC,DUAL,HEAT_RL,HEAT_RR,POWER");
        ClimateLayoutSpec.RailMetrics cpR = coupledPower.computeRail(false, 180, false);
        check("Coupled 2-pass: a trailing POWER token takes no drawer slot",
                cpR.expandPill && cpR.usableDp == 489 && cpR.visibleCount == 6 && cpR.overflowCount == 0 && cpR.totalDp == 444);

        // Coupled 2-pass check: left fits (64 <= 601), right overflows H-108 (596 > 533) -> right re-evaluated at H-152 (489 -> 6/8)
        ClimateLayoutSpec rightOnlyOv = ClimateLayoutSpec.parseStrict(
                "v2:stepper:AC:SMART_SEAT_DRV,SMART_SEAT_PASS,FAN_DIR,DUAL,RECIRC,FRONT_DEF,REAR_DEF,HEAT_RL");
        ClimateLayoutSpec.RailMetrics rL = rightOnlyOv.computeRail(true, 180, false);
        ClimateLayoutSpec.RailMetrics rR = rightOnlyOv.computeRail(false, 180, false);
        check("Coupled 2-pass: right-only overflow re-evaluates right against H-152 (6/8 visible, not 7/8)",
                rL.overflowCount == 0 && rR.expandPill && rR.usableDp == 489 && rR.visibleCount == 6 && rR.overflowCount == 2);

        // 5. StatusModel: 160 DPI, unread job isolation, Preset 7 & 14-field diag, 3-state layout status
        StatusModel dpi160 = StatusModel.parse("job=none\nbuild=danpung-0.9.4-r2\naa_dpi=160\n");
        check("StatusModel accepts 160 DPI and rejects unknown DPI",
                StatusModel.isAllowedAaDpi(160) && !StatusModel.isAllowedAaDpi(150)
                && dpi160.aaDpi() == 160
                && "Android Auto 화면 밀도(DPI): 160".equals(dpi160.aaDpiLine()));

        StatusModel unreadCollect = StatusModel.parse("job=done\njob_kind=collect\njob_unread=1\nbuild=danpung-0.9.4-r2\n");
        check("Unread RECORD_TAB collect job never fetches on AUTO_TAB/CARPLAY_TAB/GUIDE_TAB/MANAGE_TAB/DIAG_TAB or after recent action",
                !StatusModel.shouldFetchUnreadJob(3, unreadCollect, false, false) // AUTO_TAB
                && !StatusModel.shouldFetchUnreadJob(2, unreadCollect, false, false) // CARPLAY_TAB
                && !StatusModel.shouldFetchUnreadJob(1, unreadCollect, false, false) // GUIDE_TAB
                && !StatusModel.shouldFetchUnreadJob(6, unreadCollect, false, false) // MANAGE_TAB
                && !StatusModel.shouldFetchUnreadJob(4, unreadCollect, false, false) // DIAG_TAB
                && !StatusModel.shouldFetchUnreadJob(0, unreadCollect, false, true)  // RECORD_TAB suppressed after action
                && StatusModel.shouldFetchUnreadJob(0, unreadCollect, false, false)  // RECORD_TAB fetches normally
                && StatusModel.followUp("ui-state", 0, unreadCollect, false, false) == null
                && "job-status".equals(StatusModel.followUp("ui-state", 0, unreadCollect, false, true)));

        StatusModel unreadPattern = StatusModel.parse("job=done\njob_kind=pattern\njob_unread=1\nbuild=danpung-0.9.4-r2\n");
        check("Unread DIAG_TAB pattern job fetches on DIAG_TAB only",
                StatusModel.shouldFetchUnreadJob(4, unreadPattern, false, false)
                && !StatusModel.shouldFetchUnreadJob(3, unreadPattern, false, false)
                && !StatusModel.shouldFetchUnreadJob(0, unreadPattern, false, false));

        // 3-state layout status: Live AA session matches Preset 7 (14-field diag)
        int p7Fp = p7.specFingerprint();
        StatusModel liveP7 = StatusModel.parse(
                "job=none\nbuild=danpung-0.9.4-r2\naa_version=6.1\naa_climate=on\ncc_layout=7\n"
                + "aa_climate_state=v2;3;0;3;16;0;42;3;1;7;6;6;1;" + p7Fp + "\n");
        check("StatusModel state==3 shows 배치 7 and 3-state reports matched live session",
                liveP7.aaClimateStateLine().contains("활성(배치 7")
                && liveP7.hasLiveAaClimateSession()
                && liveP7.liveAaClimateMatchesSaved()
                && liveP7.ccLayoutDraftLine(p7, false).isEmpty()
                && liveP7.ccLayoutDraftLine(p6, true).startsWith("편집 중(미저장):")
                && liveP7.ccLayoutSavedLine(true).startsWith("저장됨: 배치 7")
                && liveP7.ccLayoutLiveLine(true).contains("현재 AA 연결 적용됨: 배치 7")
                && liveP7.ccLayoutLiveLine(true).contains("(활성)"));

        // 3-state layout status: Saved Preset 7 while live AA session still runs Preset 1 -> reconnect required!
        int p1Fp = ClimateLayoutSpec.preset(1).specFingerprint();
        StatusModel mismatchPreset = StatusModel.parse(
                "job=none\nbuild=danpung-0.9.4-r2\naa_version=6.1\naa_climate=on\ncc_layout=7\n"
                + "aa_climate_state=v2;3;0;3;17;0;80;2;1;1;6;7;0;" + p1Fp + "\n");
        check("3-state distinguishes saved Preset 7 vs live Preset 1 requiring AA reconnect",
                mismatchPreset.hasLiveAaClimateSession()
                && !mismatchPreset.liveAaClimateMatchesSaved()
                && mismatchPreset.ccLayoutSavedLine(true).startsWith("저장됨(다음 AA 재연결부터 적용): 배치 7")
                && mismatchPreset.ccLayoutLiveLine(true).contains("배치 1")
                && mismatchPreset.ccLayoutLiveLine(true).contains("AA 재연결 필요"));

        // 3-state layout status: Custom v2 A live vs Custom v2 B saved (same lc/rc/compact, different fingerprint!)
        StatusModel mismatchCustom = StatusModel.parse(
                "job=none\nbuild=danpung-0.9.4-r2\naa_version=6.1\naa_climate=on\ncc_layout=" + customB + "\n"
                + "aa_climate_state=v2;3;0;3;7;0;12;1;1;0;3;1;1;" + uiA.specFingerprint() + "\n");
        StatusModel matchedCustom = StatusModel.parse(
                "job=none\nbuild=danpung-0.9.4-r2\naa_version=6.1\naa_climate=on\ncc_layout=" + customA + "\n"
                + "aa_climate_state=v2;3;0;3;7;0;12;1;1;0;3;1;1;" + uiA.specFingerprint() + "\n");
        check("3-state fingerprint distinguishes different same-size custom v2 layouts and confirms matching custom v2",
                !mismatchCustom.liveAaClimateMatchesSaved()
                && mismatchCustom.ccLayoutLiveLine(true).contains("AA 재연결 필요")
                && mismatchCustom.aaClimateStateLine().contains("사용자 배치(좌 3/우 1 · 풍량 컴팩트)")
                && matchedCustom.liveAaClimateMatchesSaved()
                && matchedCustom.ccLayoutSavedLine(true).startsWith("저장됨: 사용자 배치")
                && matchedCustom.ccLayoutLiveLine(true).contains("(활성)")
                && !matchedCustom.ccLayoutLiveLine(true).contains("재연결 필요"));

        // 3-state layout status: Explicit v2:... string on disk equivalent to Preset 7 (or Preset 1) must match layout=0 live session!
        String p7AsV2 = p7.toCustomSpec();
        int[] protoP7V2 = AaCodecProbe.resolveLayout(p7AsV2);
        StatusModel v2MatchesP7 = StatusModel.parse(
                "job=none\nbuild=danpung-0.9.4-r2\naa_version=6.1\naa_climate=on\ncc_layout=" + p7AsV2 + "\n"
                + "aa_climate_state=v2;3;0;3;14;0;22;1;1;" + DanpungCcProto.layoutId(protoP7V2)
                + ";" + AaCodecProbe.leftCount(protoP7V2) + ";" + AaCodecProbe.rightCount(protoP7V2)
                + ";" + (DanpungCcProto.isCompactFan(protoP7V2) ? 1 : 0)
                + ";" + AaCodecProbe.specFingerprint(protoP7V2) + "\n");
        StatusModel saved7VsLiveV2 = StatusModel.parse(
                "job=none\nbuild=danpung-0.9.4-r2\naa_version=6.1\naa_climate=on\ncc_layout=7\n"
                + "aa_climate_state=v2;3;0;3;14;0;22;1;1;0;6;6;1;" + p7Fp + "\n");
        String p1AsV2 = ClimateLayoutSpec.preset(1).toCustomSpec();
        StatusModel v2MatchesP1 = StatusModel.parse(
                "job=none\nbuild=danpung-0.9.4-r2\naa_version=6.1\naa_climate=on\ncc_layout=" + p1AsV2 + "\n"
                + "aa_climate_state=v2;3;0;3;17;0;80;2;1;0;6;7;0;" + p1Fp + "\n");
        StatusModel saved1VsLiveV2P1 = StatusModel.parse(
                "job=none\nbuild=danpung-0.9.4-r2\naa_version=6.1\naa_climate=on\ncc_layout=1\n"
                + "aa_climate_state=v2;3;0;3;17;0;80;2;1;0;6;7;0;" + p1Fp + "\n");
        check("Explicit v2:... on disk matching Preset 7 or Preset 1 matches live layout=0 session (zero false reconnect warning), while preset id vs v2 differs",
                DanpungCcProto.layoutId(protoP7V2) == 0
                && v2MatchesP7.liveAaClimateMatchesSaved()
                && v2MatchesP7.ccLayoutSavedLine(true).startsWith("저장됨:")
                && v2MatchesP7.ccLayoutLiveLine(true).contains("(활성)")
                && !v2MatchesP7.ccLayoutLiveLine(true).contains("재연결 필요")
                && !saved7VsLiveV2.liveAaClimateMatchesSaved()
                && v2MatchesP1.liveAaClimateMatchesSaved()
                && !v2MatchesP1.ccLayoutLiveLine(true).contains("재연결 필요")
                && !saved1VsLiveV2P1.liveAaClimateMatchesSaved());

        StatusModel liveLegacyP1 = StatusModel.parse(
                "aa_version=6.1\naa_climate=on\ncc_layout=1\n"
                + "aa_climate_state=v2;3;0;3;17;0;80;2;1;1;8;7;0;962295\n");
        check("diagnostic still reads older preset-1 rail counts and reports pending reconnect",
                liveLegacyP1.parseAaClimateDiag().leftCount == 8
                && !liveLegacyP1.liveAaClimateMatchesSaved()
                && liveLegacyP1.ccLayoutLiveLine(true).contains("AA 재연결 필요"));
        StatusModel blankSaved = StatusModel.parse(
                "aa_version=6.1\naa_climate=on\ncc_layout=v2:compact:AUTO:POWER\n"
                + "aa_climate_state=waiting\n");
        check("migrated blank is described as zero climate elements rather than waiting to declare preset 1",
                "v3:compact:-:-".equals(blankSaved.savedCcLayoutSpec())
                && blankSaved.ccLayoutSavedLine(true).contains("공조 항목 없음")
                && blankSaved.ccLayoutLiveLine(true).contains("공조 항목 없음")
                && blankSaved.aaClimateStateLine().contains("공조 항목 없음")
                && !blankSaved.hasLiveAaClimateSession());
        StatusModel blankApplied = StatusModel.parse(
                "aa_version=6.1\naa_climate=on\ncc_layout=v3:compact:-:POWER\n"
                + "aa_climate_state=v2;0;0;3;0;0;0;0;0;0;0;0;1;556\n");
        check("matching blank runtime fingerprint marks it applied without opening the service",
                blankApplied.ccLayoutSavedLine(true).startsWith("저장됨:")
                && blankApplied.ccLayoutLiveLine(true).contains("공조 항목 없음")
                && !blankApplied.hasLiveAaClimateSession());

        // 3-state layout status: Disconnected (state=0, last=3)
        StatusModel waitingAfterP7 = StatusModel.parse(
                "job=none\nbuild=danpung-0.9.4-r2\naa_version=6.1\naa_climate=on\ncc_layout=7\n"
                + "aa_climate_state=v2;0;0;3;16;0;42;3;1;7;6;6;1;" + p7Fp + "\n");
        check("Disconnected state=0 reports saved-for-next-reconnect + live waiting + last-session Preset 7",
                !waitingAfterP7.hasLiveAaClimateSession()
                && waitingAfterP7.aaClimateStateLine().contains("직전 연결: 활성 · 배치 7")
                && waitingAfterP7.ccLayoutSavedLine(true).startsWith("저장됨(다음 AA 재연결부터 적용): 배치 7")
                && waitingAfterP7.ccLayoutLiveLine(true).contains("연결 대기"));

        // Invalid layout=8 rejected
        StatusModel badLay8 = StatusModel.parse(
                "job=none\nbuild=danpung-0.9.4-r2\naa_version=6.1\naa_climate=on\naa_climate_state=v2;3;0;3;10;0;1;0;1;8\n");
        check("Invalid layout=8 rejected by StatusModel",
                badLay8.parseAaClimateDiag() == null && "공조 채널 상태: ?".equals(badLay8.aaClimateStateLine()));

        // Bridge whitelist check
        check("Bridge.allowedAction accepts aa_dpi=160 and cc-layout 7, rejects aa_dpi=150 and cc-layout 8",
                Bridge.allowedAction("set aa_dpi 160")
                && Bridge.allowedAction("set aa_dpi 180")
                && !Bridge.allowedAction("set aa_dpi 150")
                && Bridge.allowedAction("cc-layout 7")
                && !Bridge.allowedAction("cc-layout " + customA)
                && Bridge.allowedAction("cc-layout " + uiA.toWireSpec())
                && !Bridge.allowedAction("cc-layout 8"));

        // 6. DisplayProfile resolution, badges, dp geometry, overloads, and compactSummary()
        ClimateLayoutSpec.DisplayProfile wideFull = ClimateLayoutSpec.DisplayProfile.resolve(1920, 720, "neev_kr");
        ClimateLayoutSpec.DisplayProfile wideUsable = ClimateLayoutSpec.DisplayProfile.resolve(1920, 630, "");
        ClimateLayoutSpec.DisplayProfile widePortrait = ClimateLayoutSpec.DisplayProfile.resolve(720, 1920, "nx4_kr");
        ClimateLayoutSpec.DisplayProfile wideInvalid0 = ClimateLayoutSpec.DisplayProfile.resolve(0, 0, "");
        ClimateLayoutSpec.DisplayProfile wideInvalidNeg = ClimateLayoutSpec.DisplayProfile.resolve(-1, 480, "ax1_kr");
        check("DisplayProfile.resolve maps 1920x720, 1920x630, rotated, and <=0 to MODE_WIDE_HERO 1920x722",
                wideFull.physicalW == 1920 && wideFull.physicalH == 720
                && wideFull.aaW == 1920 && wideFull.aaH == 722
                && wideFull.mode == ClimateLayoutSpec.DisplayProfile.MODE_WIDE_HERO
                && !wideFull.compactHero
                && wideFull.equals(wideUsable)
                && wideFull.equals(widePortrait)
                && wideFull.equals(wideInvalid0)
                && wideFull.equals(wideInvalidNeg));

        ClimateLayoutSpec.DisplayProfile ax1Full = ClimateLayoutSpec.DisplayProfile.resolve(800, 480, "");
        ClimateLayoutSpec.DisplayProfile ax1Usable = ClimateLayoutSpec.DisplayProfile.resolve(800, 425, "");
        ClimateLayoutSpec.DisplayProfile ax1Portrait = ClimateLayoutSpec.DisplayProfile.resolve(425, 800, "");
        ClimateLayoutSpec.DisplayProfile ax1ByModel = ClimateLayoutSpec.DisplayProfile.resolve(1024, 600, "ax1_kr");
        ClimateLayoutSpec.DisplayProfile ax1Panel = ClimateLayoutSpec.DisplayProfile.resolve(1280, 720, "ax1_kr");
        ClimateLayoutSpec.DisplayProfile ax1PanelPortrait = ClimateLayoutSpec.DisplayProfile.resolve(720, 1280, " ax1_kr ");
        ClimateLayoutSpec.DisplayProfile ax1Surface = ClimateLayoutSpec.DisplayProfile.resolve(1200, 720, "ax1_kr");
        ClimateLayoutSpec.DisplayProfile ax1Wvga = ClimateLayoutSpec.DisplayProfile.resolve(800, 480, "ax1_kr");
        ClimateLayoutSpec.DisplayProfile panelNoModel = ClimateLayoutSpec.DisplayProfile.resolve(1280, 720, "");
        check("Venue QX23 with the measured 8-inch profile matches compact AA, not the wide or unknown panel",
                ax1Panel.equals(ClimateLayoutSpec.DisplayProfile.resolve(1280, 720, "qx23_kr"))
                && ax1Panel.equals(ClimateLayoutSpec.DisplayProfile.resolve(720, 1280, " qx23_kr "))
                && ClimateLayoutSpec.DisplayProfile.resolve(1920, 720, "qx23_kr").mode
                    == ClimateLayoutSpec.DisplayProfile.MODE_WIDE_HERO
                && ClimateLayoutSpec.DisplayProfile.resolve(1280, 800, "qx23_kr").mode
                    == ClimateLayoutSpec.DisplayProfile.MODE_HOST_FALLBACK);
        check("DisplayProfile.resolve maps 800x480, 800x425 and ax1_kr (<=1280, its 1280x720 panel included) to MODE_COMPACT_HERO 1920x1080",
                ax1Full.physicalW == 800 && ax1Full.physicalH == 480
                && ax1Full.aaW == 1920 && ax1Full.aaH == 1080
                && ax1Full.mode == ClimateLayoutSpec.DisplayProfile.MODE_COMPACT_HERO
                && ax1Full.compactHero
                && ax1Full.equals(ax1Usable)
                && ax1Full.equals(ax1Portrait)
                && ax1Full.equals(ax1Wvga)
                && ax1Panel.physicalW == 1280 && ax1Panel.physicalH == 720
                && ax1Panel.aaW == 1920 && ax1Panel.aaH == 1080
                && ax1Panel.mode == ClimateLayoutSpec.DisplayProfile.MODE_COMPACT_HERO
                && ax1Panel.compactHero
                && ax1Panel.equals(ax1PanelPortrait)
                && ax1Panel.equals(ax1Surface)
                && ax1Panel.equals(ax1ByModel)
                && panelNoModel.mode == ClimateLayoutSpec.DisplayProfile.MODE_HOST_FALLBACK
                && !panelNoModel.compactHero && panelNoModel.aaW == 1280 && panelNoModel.aaH == 720);

        ClimateLayoutSpec.DisplayProfile fb43 = ClimateLayoutSpec.DisplayProfile.resolve(1024, 768, "");
        ClimateLayoutSpec.DisplayProfile fbWide = ClimateLayoutSpec.DisplayProfile.resolve(1280, 800, "");
        ClimateLayoutSpec.DisplayProfile fbShort = ClimateLayoutSpec.DisplayProfile.resolve(1280, 600, "");
        check("DisplayProfile.resolve preserves non-standard host dimensions in MODE_HOST_FALLBACK",
                fb43.physicalW == 1024 && fb43.physicalH == 768
                && fb43.aaW == 1024 && fb43.aaH == 768
                && fb43.mode == ClimateLayoutSpec.DisplayProfile.MODE_HOST_FALLBACK
                && fb43.compactHero
                && fbWide.aaW == 1280 && fbWide.aaH == 800
                && fbWide.mode == ClimateLayoutSpec.DisplayProfile.MODE_HOST_FALLBACK
                && !fbWide.compactHero
                && fbShort.aaW == 1280 && fbShort.aaH == 600
                && fbShort.mode == ClimateLayoutSpec.DisplayProfile.MODE_HOST_FALLBACK
                && !fbShort.compactHero);

        check("DisplayProfile resolutionBadge and canvasBadge formats",
                "차량 1920×720 → AA 1920×722 · 216 DPI".equals(wideFull.resolutionBadge(216))
                && "차량 1920×720 → AA 1920×722 · 216 DPI".equals(wideFull.resolutionBadge(0))
                && "1920×722 · 216 DPI".equals(wideFull.canvasBadge(216))
                && "차량 800×480 → AA 1920×1080 (16:9) · 160 DPI (AA 선언 225)".equals(ax1Full.resolutionBadge(160))
                && "1920×1080 (16:9) · 160 DPI (AA 선언 225)".equals(ax1Full.canvasBadge(160))
                && "차량 1280×720 → AA 1920×1080 (16:9) · 240 DPI (AA 선언 338)".equals(ax1Panel.resolutionBadge(240))
                && "1920×1080 (1280×720) · 216 DPI (AA 선언 304)".equals(ClimateLayoutSpec.heroCanvasBadge(true, 216))
                && "1920×722 · 216 DPI".equals(ClimateLayoutSpec.heroCanvasBadge(false, 0))
                && "차량 1024×768 → AA 1024×768 · 160 DPI".equals(fb43.resolutionBadge(160))
                && "1024×768 · 160 DPI".equals(fb43.canvasBadge(160)));

        check("DisplayProfile dp geometry matches calibrated formulas across wide, compact, and fallback",
                wideFull.screenWidthDp(216) == 1422 && wideFull.screenHeightDp(216) == 535
                && Math.abs(wideFull.exactHeightDp(216) - (722f * 160f / 216f)) < 0.01f
                && wideFull.usableLeftDp(216) == 494
                && wideFull.usableRightNoOverflowDp(216) == 426
                && wideFull.usableRightWithOverflowDp(216) == 382
                && ax1Full.screenWidthDp(160) == 1365 && ax1Full.screenHeightDp(160) == 768
                && Math.abs(ax1Full.exactHeightDp(160) - 768f) < 0.01f
                && ax1Full.usableLeftDp(160) == 728
                && ax1Full.usableRightNoOverflowDp(160) == 660
                && ax1Full.usableRightWithOverflowDp(160) == 616
                && ax1Panel.declaredDpi(240) == 338 && wideFull.declaredDpi(240) == 240
                && ax1Panel.screenWidthDp(240) == 909 && ax1Panel.screenHeightDp(240) == 511
                && ax1Panel.usableLeftDp(240) == ClimateLayoutSpec.usableLeftDp(240, true)
                && ax1Panel.usableRightNoOverflowDp(180) == ClimateLayoutSpec.usableRightNoOverflowDp(180, true)
                && fbShort.screenWidthDp(160) == 1280 && fbShort.screenHeightDp(160) == 600
                && fbShort.usableLeftDp(160) == 560
                && fbShort.usableRightNoOverflowDp(160) == 492
                && fbShort.usableRightWithOverflowDp(160) == 448);

        // DisplayProfile overloads on ClimateLayoutSpec match legacy boolean overloads & respect custom aaH
        ClimateLayoutSpec.RailMetrics p6L180Prof = p6.computeRail(true, 180, wideFull);
        ClimateLayoutSpec.RailMetrics p6R180Prof = p6.computeRail(false, 180, wideFull);
        ClimateLayoutSpec.RailMetrics p7R160Short = p7.computeRail(false, 160, fbShort);
        check("ClimateLayoutSpec DisplayProfile overloads match calibrated metrics and fallback height",
                p6.needsExpandPill(180, wideFull) == p6.needsExpandPill(180, false)
                && !p7.needsExpandPill(180, wideFull)
                && !p7.needsExpandPill(160, ax1Full)
                && p6L180Prof.usableDp == p6L180.usableDp && p6L180Prof.overflowCount == p6L180.overflowCount
                && p6R180Prof.usableDp == p6R180.usableDp && p6R180Prof.expandPill == p6R180.expandPill
                && original.balance(216, wideFull, true).equals(original.balance(216, false, true))
                && original.balance(216, ax1Full, true).equals(original.balance(216, true, true))
                && p7.recommendedDpi(216, wideFull) == p7.recommendedDpi(216, false)
                // Preset 7's right rail draws 444 dp without POWER, so the 600 dp fallback fits it without the pill.
                && !p7.needsExpandPill(160, fbShort)
                && !p7R160Short.expandPill && p7R160Short.usableDp == 492
                && coupled.needsExpandPill(160, fbShort)
                && coupled.computeRail(false, 160, fbShort).expandPill
                && coupled.computeRail(false, 160, fbShort).usableDp == 448
                && p7.computeRail(true, 160, fbShort).usableDp == 560
                && p7.recommendedDpi(216, (ClimateLayoutSpec.DisplayProfile) null) == p7.recommendedDpi(216, false));

        check("split-only preference, retired automatic layouts",
                Bridge.allowedAction("set aa_split_dpi auto") && Bridge.allowedAction("set aa_split_dpi 160")
                && Bridge.allowedAction("set aa_split_cc on") && !Bridge.allowedAction("set cc_season on")
                && !Bridge.allowedAction("set cc_smart off") && !Bridge.allowedAction("set aa_split_dpi 999")
                && !Bridge.allowedAction("climate-layout cc_layout absent")
                && !Bridge.allowedAction("climate-layout cpcc_split v1:12")
                && !Bridge.allowedAction("climate-layout cpcc_winter v1:00")
                && !Bridge.allowedAction("climate-layout cc_split ../cc.layout")
                && !Bridge.allowedAction("climate-layout cc_split_summer absent")
                && !Bridge.allowedAction("climate-layout cpcc_summer v1:0")
                && Bridge.allowedAction("climate-layout cc_split absent"));
        ClimateLayoutSpec pairedWheel = ClimateLayoutSpec.parseStrict("v2:compact:STEER_HEAT:MAX_AC");
        check("two fixed choices survive, conflicting smart model rejected",
                pairedWheel.isValid() && !pairedWheel.addToRail(true,"SMART_WHEEL")
                && pairedWheel.replaceOnRail(false,"SMART_WHEEL")
                && "v2:compact:-:SMART_WHEEL".equals(pairedWheel.toWireSpec())
                && pairedWheel.replaceOnRail(true,"STEER_HEAT") && pairedWheel.addToRail(false,"MAX_AC")
                && "v2:compact:STEER_HEAT:MAX_AC".equals(pairedWheel.toWireSpec())
                && !Bridge.allowedAction("cc-layout v2:stepper:MAX_AC:SMART_WHEEL")
                && !Bridge.allowedAction("cc-layout v2:stepper:SMART_WHEEL:STEER_HEAT"));
        for (int i=0; i<8; i++) {
            int mask = (i << 22) | 1;
            String wire = (i==0 ? "v1:" : "v2:") + mask;
            check("CP smart selection " + i, CpClimateLayout.parse(wire)==mask
                    && CpClimateLayout.wire(mask).equals(wire)
                    && Bridge.allowedAction("cpcc-layout "+wire)
                    && Bridge.allowedAction("cpcc-preset-save 3 "+wire)
                    && !Bridge.allowedAction("cpcc-layout "+(i==0?"v2:":"v1:")+mask));
        }
        for (int[] pair : new int[][]{{22,15},{22,20},{23,16},{23,21},{24,1},{24,17}}) {
            int smart = 1<<pair[0], fixed = 1<<pair[1];
            check("CP conflict " + fixed, !Bridge.allowedAction("cpcc-layout v2:"+(smart|fixed))
                    && CpClimateLayout.toggle(smart,fixed)==fixed && CpClimateLayout.toggle(fixed,smart)==smart);
        }
        for (String bad : new String[]{"v2:33554432","v2:016777216","v2:0","v2:1234","v2:-1","v1:4194304"}) {
            check("bad CP mask "+bad,!Bridge.allowedAction("cpcc-layout "+bad));
        }
        java.util.Set<String> pinned = new java.util.HashSet<String>();
        for (int style = 0; style < 5; style++) {
            for (int detected : new int[]{-1,0,1<<4,1<<17,1<<18,CpClimateLayout.EQUIPMENT}) {
                for (int extra : new int[]{0,1<<16|1<<21}) {
                    ClimateLayoutSpec a = ClimateLayoutSpec.suggested(style,detected | extra);
                    int c = CpClimateLayout.suggested(style,detected | extra);
                    check("verified equipment draft " + style + "/" + detected + "/" + extra,
                            Bridge.allowedAction("climate-layout cc_split " + a.toWireSpec())
                            && CpClimateLayout.undetectedIn(c, detected | extra) == 0 && CpClimateLayout.parse(CpClimateLayout.wire(c)) == c
                            && (!a.left().contains("STEER_HEAT") || (detected >= 0 && (detected & (1 << 17)) != 0))
                            && (!a.left().contains("HEAT_RL") || (detected >= 0 && (detected & (1 << 18)) != 0)));
                    for (ClimateLayoutSpec.DisplayProfile panel : new ClimateLayoutSpec.DisplayProfile[]{wideFull,ax1Panel}) {
                        for (int dpi : new int[]{160,180,200,216,240}) {
                            String wire = a.toWireSpec();
                            int fitDpi = a.fitDpi(dpi,panel,pinned);
                            ClimateLayoutSpec fit = a.fit(fitDpi,panel,pinned);
                            java.util.Set<String> ids = new java.util.HashSet<String>(a.left());
                            ids.addAll(a.right());
                            java.util.Set<String> result = new java.util.HashSet<String>(fit.left());
                            result.addAll(fit.right());
                            check("lossless optimized draft " + style + " at " + dpi,
                                    wire.equals(a.toWireSpec()) && fitDpi <= dpi && ids.equals(result)
                                    && a.totalCount() == fit.totalCount() && fit.isCompactFan() == a.isCompactFan()
                                    && fit.overflowDp(fitDpi,panel) <= a.overflowDp(dpi,panel)
                                    && ClimateLayoutSpec.isValidSpec(fit.toWireSpec()));
                        }
                    }
                }
            }
        }
        ClimateLayoutSpec crowded = ClimateLayoutSpec.parseStrict("v2:stepper:TEMP_DRV,AC,FAN_SPEED,RECIRC,FRONT_DEF,FAN_DIR,DUAL:-");
        pinned.add("TEMP_DRV");
        pinned.add("AC");
        pinned.add("FAN_SPEED");
        ClimateLayoutSpec fit = crowded.fit(160,wideFull,pinned);
        check("preserve three adjacent pins while fitting",
                fit.left().subList(0,3).equals(crowded.left().subList(0,3))
                && fit.overflowDp(160,wideFull) < crowded.overflowDp(160,wideFull));
        pinned.addAll(crowded.left());
        check("pins take priority over fit", crowded.fit(240,wideFull,pinned).equals(crowded));
        ClimateLayoutSpec customStepper = ClimateLayoutSpec.parseStrict("v2:stepper:TEMP_DRV,AC:TEMP_PASS");
        check("compactSummary produces concise 1-line preset and custom labels",
                "배치 1 (좌 6 / 우 7)".equals(ClimateLayoutSpec.preset(1).compactSummary())
                && "배치 6 (좌 7 / 우 5 · 풍량 컴팩트)".equals(p6.compactSummary())
                && "배치 7 (좌 6 / 우 6 · 풍량 컴팩트)".equals(p7.compactSummary())
                && "사용자 배치 (좌 2 / 우 1)".equals(customStepper.compactSummary())
                && "사용자 배치 (좌 3 / 우 1 · 풍량 컴팩트)".equals(uiA.compactSummary()));

        System.out.println("ManagerR2Test passed=" + passed);
    }
}
'''

BRIDGE_STUBS = {
    "android/os/Handler.java": (
        "package android.os;\n"
        "public class Handler {\n"
        "    public Handler(Looper l) {}\n"
        "    public boolean post(Runnable r) { return true; }\n"
        "}\n"
    ),
    "android/os/Looper.java": (
        "package android.os;\n"
        "public class Looper {\n"
        "    public static Looper getMainLooper() { return new Looper(); }\n"
        "}\n"
    ),
    "android/os/SystemClock.java": (
        "package android.os;\n"
        "public class SystemClock {\n"
        "    public static long elapsedRealtime() { return 0L; }\n"
        "}\n"
    ),
    "kr/danpung/DanpungAaClimateClient.java": (
        "package kr.danpung;\n"
        "public final class DanpungAaClimateClient {\n"
        "    public static final int REPLY_WORDS = 26, LAST_OP = 32;\n"
        "    public static final long MOVING_OPS = 0x1fffffffeL;\n"
        "    public static final int STATUS = 0, TEMP_HALF_C = 1, FAN = 2, DRIVER_HEAT = 3,\n"
        "            REAR_LEFT_HEAT = 5, REAR_RIGHT_HEAT = 6, CAN_WRITE = 7, PASSENGER_TEMP_HALF_C = 8,\n"
        "            AC = 9, AUTO = 10, FRONT_DEFROST = 11, RECIRCULATION = 12, VENT_MODE = 13,\n"
        "            SYNC = 14, DRIVER_ONLY = 15, REAR_DEFROST = 16, OPERABLE = 17,\n"
        "            DRIVER_VENT = 18, AMBIENT_HALF_C = 22, SEAT_CAPS = 23, STEER_HEAT = 24, STEER_MAX = 25;\n"
        "    public static final int CAPS_HEAT_SHIFT = 8;\n"
        "    public static final int AC_TOGGLE = 11, AUTO_TOGGLE = 12, FRONT_DEFROST_TOGGLE = 13,\n"
        "            RECIRCULATION_TOGGLE = 14, VENT_NEXT = 15, SYNC_TOGGLE = 16, DRIVER_ONLY_TOGGLE = 17,\n"
        "            REAR_DEFROST_TOGGLE = 18, POWER_TOGGLE = 19, SET_DRIVER_TEMP = 20, SET_PASS_TEMP = 21,\n"
        "            SET_FAN = 22, SET_DRIVER_HEAT = 23, SET_VENT_MODE = 27, SET_DRIVER_VENT = 28,\n"
        "            SET_STEER_HEAT = 32;\n"
        "}\n"
    ),
}


class AaClimateManagerR2Test(unittest.TestCase):
    def test_java_manager_and_proto_parity(self) -> None:
        with tempfile.TemporaryDirectory(prefix="danpung-mgr-r2-") as td:
            tmp = Path(td)
            src_dir = tmp / "src"
            classes = tmp / "classes"
            driver = src_dir / "kr" / "danpung" / "manager" / "ManagerR2Test.java"
            driver.parent.mkdir(parents=True, exist_ok=True)
            driver.write_text(JAVA_DRIVER, encoding="utf-8", newline="\n")
            stub_files = []
            for rel, content in BRIDGE_STUBS.items():
                p = src_dir / rel
                p.parent.mkdir(parents=True, exist_ok=True)
                p.write_text(content, encoding="utf-8", newline="\n")
                stub_files.append(p)
            inputs = [
                MANAGER_SRC / "UiText.java",
                MANAGER_SRC / "ClimateLayoutSpec.java",
                MANAGER_SRC / "CpClimateLayout.java",
                MANAGER_SRC / "ControlMessages.java",
                MANAGER_SRC / "StatusModel.java",
                MANAGER_SRC / "Scenarios.java",
                MANAGER_SRC / "Bridge.java",
                LANES_SRC / "DanpungCcProto.java",
                ROOT / "tests/climate/AaCodecProbe.java",
                LANES_SRC / "NativeFiles.java",
                LANES_SRC / "DAaBridge.java",
                LANES_SRC / "stubs/android/os/SystemProperties.java",
                driver,
                *stub_files,
            ]
            compile_java(inputs, classes)
            res = subprocess.run(
                [
                    jdk("java"),
                    "-Dfile.encoding=UTF-8",
                    "-Dstdout.encoding=UTF-8",
                    "-Dstderr.encoding=UTF-8",
                    "-cp",
                    str(classes),
                    "kr.danpung.manager.ManagerR2Test",
                    str(host_library("d-aa", "DAA")),
                ],
                capture_output=True,
                text=True,
                encoding="utf-8",
                errors="replace",
            )
            self.assertEqual(res.returncode, 0, f"stdout:\n{res.stdout}\nstderr:\n{res.stderr}")
            self.assertIn("ManagerR2Test passed=", res.stdout)

    def test_shell_scripts_hygiene_and_contract(self) -> None:
        trampolines = {
            "dp-manager/control.sh": SHELL_DIR / "control.sh",
            "dp-manager/climate.sh": SHELL_DIR / "climate.sh",
            "dp-manager/logd.sh": SHELL_DIR / "logd.sh",
            "dp-manager/native-health.sh": SHELL_DIR / "native-health.sh",
            "dp-usbwifi/service.sh": ROOT / "packaging" / "runtime" / "dp-usbwifi" / "service.sh",
            "scripts/pre.sh": ROOT / "packaging" / "runtime" / "scripts" / "pre.sh",
            "scripts/post.sh": ROOT / "packaging" / "runtime" / "scripts" / "post.sh",
            "scripts/preun.sh": ROOT / "packaging" / "runtime" / "scripts" / "preun.sh",
            "scripts/postun.sh": ROOT / "packaging" / "runtime" / "scripts" / "postun.sh",
        }
        members = {}
        dcore_exec_re = re.compile(r'^exec (?:\./bin/DCore|"\$BIN") ', re.M)
        for pkg_rel, path in trampolines.items():
            self.assertTrue(path.is_file(), f"Missing runtime trampoline: {pkg_rel}")
            raw = path.read_bytes()
            self.assertFalse(raw.startswith(b"\xef\xbb\xbf"), f"BOM in {pkg_rel}")
            self.assertNotIn(b"\r", raw, f"CRLF in {pkg_rel}")
            text = raw.decode("utf-8")
            self.assertIsNotNone(dcore_exec_re.search(text), f"{pkg_rel} must delegate to bin/DCore via exec")
            if pkg_rel != "scripts/pre.sh":
                self.assertIn("BIN=$APPS/danpung/bin/DCore\n", text)
            members[pkg_rel] = raw

        hooks = ["scripts/pre.sh", "scripts/post.sh", "scripts/preun.sh", "scripts/postun.sh"]
        checked = fmt.check_livepatch_scripts(members, hooks)
        self.assertEqual(len(checked), 9)

        for retired in ("common.sh", "settings.sh", "logfilter.sh", "detailfilter.sh", "pattern.sh"):
            self.assertFalse((SHELL_DIR / retired).exists(), f"Retired helper script must not exist: {retired}")

        # Verify 160 DPI & Preset 1..7 contract in DCore ctl Rust + schema
        settings_rs = (ROOT / "src" / "d-native" / "crates" / "d-core" / "src" / "ctl" / "settings.rs").read_text(
            encoding="utf-8"
        )
        state_rs_candidates = [
            ROOT / "src" / "d-native" / "crates" / "d-core" / "src" / "ctl" / "settings" / "state.rs",
            ROOT / "src" / "d-native" / "crates" / "d-core" / "src" / "ctl" / "state.rs",
        ]
        state_rs_path = next((p for p in state_rs_candidates if p.is_file()), None)
        self.assertIsNotNone(state_rs_path, "Missing DCore ctl state.rs")
        state_rs = state_rs_path.read_text(encoding="utf-8")
        contract_toml = (ROOT / "src" / "d-native" / "schema" / "danpung_contract.toml").read_text(encoding="utf-8")

        self.assertIn('"aa_dpi" => matches!(v, "240" | "216" | "200" | "180" | "160")', settings_rs)
        self.assertIn("d_climate_wire::aa_layout::Spec::parse(value)?", settings_rs)
        grammar = (ROOT / "src/d-native/crates/d-climate-wire/src/aa_layout.rs").read_text(encoding="utf-8")
        self.assertIn("b'1'..=b'7'", grammar)
        self.assertIn('matches!(*v, "1" | "2" | "3" | "4" | "5" | "6" | "7")', settings_rs)
        self.assertIn("number(v[9], 7).is_some()", state_rs)
        self.assertIn('aa_dpi = "persist.danpung.aa.dpi"', contract_toml)
        self.assertIn('aa_dpi = "216"', contract_toml)

    def test_no_0x7f_magic_constants_and_lf_utf8_in_modified_java(self) -> None:
        java_files = [
            LANES_SRC / "DanpungCcProto.java",
            LANES_SRC / "DanpungCarControl.java",
            LANES_SRC / "DanpungAaSide.java",
            *sorted(MANAGER_SRC.glob("*.java")),
        ]
        res_id_re = re.compile(r"\b0x7f[0-9a-fA-F]{6}\b")
        for path in java_files:
            raw = path.read_bytes()
            rel = path.relative_to(ROOT).as_posix()
            self.assertFalse(raw.startswith(b"\xef\xbb\xbf"), f"BOM in {rel}")
            self.assertNotIn(b"\r", raw, f"CRLF in {rel}")
            text = raw.decode("utf-8")
            self.assertIsNone(res_id_re.search(text), f"Forbidden 0x7f...... constant in {rel}")

        # Verify MainActivity.onResume resets suppressUnreadJobBanner across pause/resume
        main_txt = (MANAGER_SRC / "MainActivity.java").read_text(encoding="utf-8")
        for name in ("MainActivity.java", "ClimateLayoutSpec.java", "ClimatePreviewView.java", "StatusModel.java"):
            text = (MANAGER_SRC / name).read_text(encoding="utf-8")
            self.assertNotIn("Integer.MAX_VALUE", text, name)
            self.assertNotIn("+AUTO", text, name)
        m_resume = re.search(r"protected void onResume\(\)\s*\{([^}]*)\}", main_txt)
        self.assertIsNotNone(m_resume)
        self.assertIn("suppressUnreadJobBanner = false;", m_resume.group(1))

    def test_ux_component_math_and_palette_contracts(self) -> None:
        for pure in ("DanpungColors.java", "StatusModel.java", "CpClimateLayout.java",
                     "ClimateLayoutSpec.java", "Scenarios.java"):
            pure_txt = (MANAGER_SRC / pure).read_text(encoding="utf-8")
            self.assertNotIn("import android.", pure_txt, f"{pure} must stay 100% pure Java")

        ux_stubs = {
            "android/R.java": (
                "package android;\n"
                "public final class R {\n"
                "    public static final class attr {\n"
                "        public static final int state_enabled = 16842910;\n"
                "    }\n"
                "}\n"
            ),
            "android/util/DisplayMetrics.java": (
                "package android.util;\n"
                "public class DisplayMetrics {\n"
                "    public float density = 1f;\n"
                "    public int widthPixels = 1920, heightPixels = 720;\n"
                "}\n"
            ),
            "android/content/res/Resources.java": (
                "package android.content.res;\n"
                "import android.util.DisplayMetrics;\n"
                "public class Resources {\n"
                "    private final DisplayMetrics dm = new DisplayMetrics();\n"
                "    public DisplayMetrics getDisplayMetrics() { return dm; }\n"
                "}\n"
            ),
            "android/content/Context.java": (
                "package android.content;\n"
                "import android.content.res.Resources;\n"
                "public class Context {\n"
                "    private final Resources res = new Resources();\n"
                "    public Resources getResources() { return res; }\n"
                "}\n"
            ),
            "android/graphics/PixelFormat.java": (
                "package android.graphics;\n"
                "public class PixelFormat { public static final int TRANSLUCENT = -3; }\n"
            ),
            "android/graphics/ColorFilter.java": (
                "package android.graphics;\n"
                "public class ColorFilter {}\n"
            ),
            "android/graphics/Shader.java": (
                "package android.graphics;\n"
                "public class Shader { public enum TileMode { CLAMP, REPEAT, MIRROR } }\n"
            ),
            "android/graphics/LinearGradient.java": (
                "package android.graphics;\n"
                "public class LinearGradient extends Shader {\n"
                "    public LinearGradient(float x0, float y0, float x1, float y1, int c0, int c1, TileMode t) {}\n"
                "    public LinearGradient(float x0, float y0, float x1, float y1, int[] c, float[] p, TileMode t) {}\n"
                "}\n"
            ),
            "android/graphics/Typeface.java": (
                "package android.graphics;\n"
                "public class Typeface {\n"
                "    public static final Typeface DEFAULT = new Typeface();\n"
                "    public static final Typeface DEFAULT_BOLD = new Typeface();\n"
                "}\n"
            ),
            "android/graphics/Rect.java": (
                "package android.graphics;\n"
                "public class Rect {\n"
                "    public int left, top, right, bottom;\n"
                "    public Rect() {}\n"
                "    public Rect(int l, int t, int r, int b) { left = l; top = t; right = r; bottom = b; }\n"
                "    public int width() { return right - left; }\n"
                "    public int height() { return bottom - top; }\n"
                "}\n"
            ),
            "android/graphics/RectF.java": (
                "package android.graphics;\n"
                "public class RectF {\n"
                "    public float left, top, right, bottom;\n"
                "    public void set(float l, float t, float r, float b) { left = l; top = t; right = r; bottom = b; }\n"
                "}\n"
            ),
            "android/graphics/Path.java": (
                "package android.graphics;\n"
                "public class Path {\n"
                "    public void reset() {}\n"
                "    public void moveTo(float x, float y) {}\n"
                "    public void lineTo(float x, float y) {}\n"
                "    public void quadTo(float x1, float y1, float x2, float y2) {}\n"
                "    public void cubicTo(float x1, float y1, float x2, float y2, float x3, float y3) {}\n"
                "    public void close() {}\n"
                "}\n"
            ),
            "android/graphics/Paint.java": (
                "package android.graphics;\n"
                "public class Paint {\n"
                "    public static final int ANTI_ALIAS_FLAG = 1;\n"
                "    public enum Style { FILL, STROKE, FILL_AND_STROKE }\n"
                "    public enum Cap { BUTT, ROUND, SQUARE }\n"
                "    public enum Join { MITER, ROUND, BEVEL }\n"
                "    public enum Align { LEFT, CENTER, RIGHT }\n"
                "    private float textSize = 12f;\n"
                "    public int lastColor;\n"
                "    public Paint() {}\n"
                "    public Paint(int flags) {}\n"
                "    public void setStyle(Style s) {}\n"
                "    public void setStrokeCap(Cap c) {}\n"
                "    public void setStrokeJoin(Join j) {}\n"
                "    public void setStrokeWidth(float w) {}\n"
                "    public void setColor(int c) { lastColor = c; }\n"
                "    public void setColorFilter(ColorFilter cf) {}\n"
                "    public Shader setShader(Shader s) { return s; }\n"
                "    public void setTypeface(Typeface tf) {}\n"
                "    public void setTextSize(float sz) { textSize = sz; }\n"
                "    public float getTextSize() { return textSize; }\n"
                "    public void setTextAlign(Align a) {}\n"
                "    public float measureText(String s) { return s == null ? 0f : s.length() * textSize * 0.6f; }\n"
                "}\n"
            ),
            "android/graphics/Canvas.java": (
                "package android.graphics;\n"
                "public class Canvas {\n"
                "    public int lastStrokeColor;\n"
                "    public void drawLine(float x0, float y0, float x1, float y1, Paint p) { lastStrokeColor = p.lastColor; }\n"
                "    public void drawCircle(float cx, float cy, float r, Paint p) { lastStrokeColor = p.lastColor; }\n"
                "    public void drawRect(float l, float t, float r, float b, Paint p) {}\n"
                "    public void drawRoundRect(RectF rect, float rx, float ry, Paint p) {}\n"
                "    public void drawArc(RectF oval, float start, float sweep, boolean useCenter, Paint p) {}\n"
                "    public void drawPath(Path path, Paint p) { lastStrokeColor = p.lastColor; }\n"
                "    public void drawText(String text, float x, float y, Paint p) {}\n"
                "}\n"
            ),
            "android/graphics/drawable/Drawable.java": (
                "package android.graphics.drawable;\n"
                "import android.content.res.Resources;\n"
                "import android.graphics.*;\n"
                "public abstract class Drawable {\n"
                "    public static abstract class ConstantState {\n"
                "        public abstract Drawable newDrawable();\n"
                "        public Drawable newDrawable(Resources res) { return newDrawable(); }\n"
                "        public abstract int getChangingConfigurations();\n"
                "    }\n"
                "    private Rect bounds = new Rect();\n"
                "    public abstract void draw(Canvas canvas);\n"
                "    public abstract void setAlpha(int alpha);\n"
                "    public abstract void setColorFilter(ColorFilter cf);\n"
                "    public abstract int getOpacity();\n"
                "    public int getIntrinsicWidth() { return -1; }\n"
                "    public int getIntrinsicHeight() { return -1; }\n"
                "    public boolean isStateful() { return false; }\n"
                "    protected boolean onStateChange(int[] state) { return false; }\n"
                "    public boolean setState(int[] stateSet) { return onStateChange(stateSet); }\n"
                "    public void setBounds(int l, int t, int r, int b) { bounds = new Rect(l, t, r, b); }\n"
                "    public Rect getBounds() { return bounds; }\n"
                "    public void invalidateSelf() {}\n"
                "    public ConstantState getConstantState() { return null; }\n"
                "    public Drawable mutate() { return this; }\n"
                "}\n"
            ),
            "android/view/ViewParent.java": (
                "package android.view;\n"
                "public interface ViewParent {\n"
                "    void requestDisallowInterceptTouchEvent(boolean disallowIntercept);\n"
                "}\n"
            ),
            "android/view/MotionEvent.java": (
                "package android.view;\n"
                "public class MotionEvent {\n"
                "    public static final int ACTION_MASK = 0xff;\n"
                "    public static final int ACTION_DOWN = 0, ACTION_UP = 1, ACTION_MOVE = 2, ACTION_CANCEL = 3;\n"
                "    private final int action;\n"
                "    private final float x;\n"
                "    public MotionEvent(int action, float x) { this.action = action; this.x = x; }\n"
                "    public int getAction() { return action; }\n"
                "    public float getX() { return x; }\n"
                "}\n"
            ),
            "android/view/View.java": (
                "package android.view;\n"
                "import android.content.Context;\n"
                "import android.graphics.Canvas;\n"
                "public class View {\n"
                "    public static class MeasureSpec {\n"
                "        public static final int UNSPECIFIED = 0, EXACTLY = 1 << 30, AT_MOST = 2 << 30;\n"
                "        public static int getMode(int spec) { return spec & (3 << 30); }\n"
                "        public static int getSize(int spec) { return spec & ~(3 << 30); }\n"
                "    }\n"
                "    public int testWidth = 228, testHeight = 40;\n"
                "    public ViewParent testParent;\n"
                "    private boolean enabled = true;\n"
                "    public View(Context context) {}\n"
                "    public int getWidth() { return testWidth; }\n"
                "    public int getHeight() { return testHeight; }\n"
                "    public boolean isEnabled() { return enabled; }\n"
                "    public void setEnabled(boolean e) { enabled = e; }\n"
                "    public ViewParent getParent() { return testParent; }\n"
                "    public void invalidate() {}\n"
                "    public void setClickable(boolean c) {}\n"
                "    public void setFocusable(boolean f) {}\n"
                "    protected int getSuggestedMinimumWidth() { return 0; }\n"
                "    protected int getSuggestedMinimumHeight() { return 0; }\n"
                "    protected void onMeasure(int w, int h) {}\n"
                "    protected void onSizeChanged(int w, int h, int oldw, int oldh) {}\n"
                "    protected void onDraw(Canvas c) {}\n"
                "    public boolean onTouchEvent(MotionEvent e) { return false; }\n"
                "    protected void setMeasuredDimension(int w, int h) { testWidth = w; testHeight = h; }\n"
                "    public static int resolveSize(int size, int measureSpec) {\n"
                "        int mode = MeasureSpec.getMode(measureSpec);\n"
                "        int specSize = MeasureSpec.getSize(measureSpec);\n"
                "        if (mode == MeasureSpec.EXACTLY) return specSize;\n"
                "        if (mode == MeasureSpec.AT_MOST) return Math.min(size, specSize);\n"
                "        return size;\n"
                "    }\n"
                "}\n"
            ),
        }

        ux_driver = r'''
package kr.danpung.manager;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.view.MotionEvent;
import android.view.ViewParent;

public final class UxComponentsHostTest {
    private static int passed;

    private static void check(String name, boolean ok) {
        if (!ok) throw new AssertionError("FAIL: " + name);
        passed++;
    }

    public static void main(String[] args) {
        // 1. DanpungColors: 24 original + 10 new palette constants
        check("DanpungColors original constants preserved",
                DanpungColors.BG == 0xff120d0b
                && DanpungColors.HEADER == 0xff1a1310
                && DanpungColors.NAV == 0xff17110e
                && DanpungColors.PANE == 0xff211814
                && DanpungColors.CARD == 0xff2c201b
                && DanpungColors.CARD_SUBTLE == 0xff261c17
                && DanpungColors.CARD_PRESSED == 0xff3e2c24
                && DanpungColors.CARD_DISABLED == 0xff221a16
                && DanpungColors.CONSOLE == 0xff0f0b09
                && DanpungColors.DIRTY_BG == 0xff362412
                && DanpungColors.DIRTY_BORDER == 0xfff29b38
                && DanpungColors.RULE == 0xff35271f
                && DanpungColors.SELECTED == 0xff38231b
                && DanpungColors.TEXT == 0xfff8eee7
                && DanpungColors.TEXT_SOFT == 0xffdccbbf
                && DanpungColors.TEXT_MUTED == 0xffa48d7d
                && DanpungColors.TEXT_DIM == 0xff6c5a4f
                && DanpungColors.MAPLE == 0xffe2552d
                && DanpungColors.MAPLE_DEEP == 0xffb93a1f
                && DanpungColors.AMBER == 0xfff29b38
                && DanpungColors.CRIMSON == 0xffff7e76
                && DanpungColors.EMERALD == 0xff34d399
                && DanpungColors.SKY == 0xff38bdf8
                && DanpungColors.CLEAR == 0x00000000);
        check("DanpungColors 10 new surface/glow constants exact",
                DanpungColors.WELL == 0xff120c09
                && DanpungColors.WELL_BORDER == 0xff2b1f19
                && DanpungColors.CARD_ELEVATED == 0xff33241e
                && DanpungColors.HAIRLINE_LIGHT == 0x14ffffff
                && DanpungColors.HAIRLINE_STRONG == 0x22ffffff
                && DanpungColors.MAPLE_GLOW == 0x33e2552d
                && DanpungColors.SKY_GLOW == 0x3338bdf8
                && DanpungColors.EMERALD_BG == 0xff132920
                && DanpungColors.SKY_BG == 0xff122430
                && DanpungColors.CRIMSON_BG == 0xff2e1416);

        // 2. MapleSliderView static snapping & fraction math
        check("MapleSliderView snapValue distance 50..1000 step 10",
                MapleSliderView.snapValue(-0.5f, 50, 1000, 10) == 50
                && MapleSliderView.snapValue(0f, 50, 1000, 10) == 50
                && MapleSliderView.snapValue(1f, 50, 1000, 10) == 1000
                && MapleSliderView.snapValue(1.5f, 50, 1000, 10) == 1000
                && MapleSliderView.snapValue(Float.NaN, 50, 1000, 10) == 50
                && MapleSliderView.snapValue(300f / 950f, 50, 1000, 10) == 350
                && MapleSliderView.snapValue(0.5f, 50, 1000, 10) == 530);
        check("MapleSliderView valueFraction & round-trip distance + thermal",
                MapleSliderView.valueFraction(50, 50, 1000) == 0f
                && MapleSliderView.valueFraction(1000, 50, 1000) == 1f
                && MapleSliderView.valueFraction(0, 50, 1000) == 0f
                && MapleSliderView.valueFraction(1200, 50, 1000) == 1f
                && MapleSliderView.valueFraction(10, 10, 10) == 0f
                && MapleSliderView.snapValue(MapleSliderView.valueFraction(350, 50, 1000), 50, 1000, 10) == 350
                && MapleSliderView.snapValue(MapleSliderView.valueFraction(18, 0, 35), 0, 35, 1) == 18
                && MapleSliderView.snapValue(MapleSliderView.valueFraction(0, 0, 35), 0, 35, 1) == 0
                && MapleSliderView.snapValue(MapleSliderView.valueFraction(35, 0, 35), 0, 35, 1) == 35);

        // 3. MapleSliderView ScrollView disallow-intercept & listener behavior
        Context ctx = new Context();
        final boolean[] disallowLog = new boolean[2];
        final int[] lastCb = {-1, 0};
        MapleSliderView slider = new MapleSliderView(ctx, MapleSliderView.STYLE_DISTANCE, 50, 1000, 10, 350);
        slider.setTicks(new int[]{100, 350, 500, 1000});
        slider.testWidth = 228;
        slider.testHeight = 34;
        slider.testParent = new ViewParent() {
            public void requestDisallowInterceptTouchEvent(boolean disallowIntercept) {
                if (disallowIntercept) disallowLog[0] = true;
                else disallowLog[1] = true;
            }
        };
        slider.setOnValueChangeListener(new MapleSliderView.OnValueChangeListener() {
            public void onValueChanged(int value, boolean fromUser) {
                lastCb[0] = value;
                lastCb[1] = fromUser ? 1 : 0;
            }
        });
        check("MapleSliderView drag requests parent disallowIntercept and fires listener",
                slider.getValue() == 350
                && slider.onTouchEvent(new MotionEvent(MotionEvent.ACTION_DOWN, 214f))
                && disallowLog[0]
                && slider.getValue() == 1000
                && lastCb[0] == 1000 && lastCb[1] == 1
                && slider.onTouchEvent(new MotionEvent(MotionEvent.ACTION_UP, 214f))
                && disallowLog[1]);
        slider.setEnabled(false);
        check("MapleSliderView ignores touch when disabled",
                !slider.onTouchEvent(new MotionEvent(MotionEvent.ACTION_DOWN, 14f))
                && slider.getValue() == 1000);
        slider.setValue(2000);
        check("MapleSliderView setValue clamps to max", slider.getValue() == 1000);
        slider.setValue(-5);
        check("MapleSliderView setValue clamps to min", slider.getValue() == 50);

        // 4. ArSpeedCurveView.computeRampMeter piecewise linear & clamping
        check("ArSpeedCurveView computeRampMeter piecewise ramp and clamping",
                ArSpeedCurveView.computeRampMeter(0, 30, 300, 80, 1000) == 300
                && ArSpeedCurveView.computeRampMeter(30, 30, 300, 80, 1000) == 300
                && ArSpeedCurveView.computeRampMeter(55, 30, 300, 80, 1000) == 650
                && ArSpeedCurveView.computeRampMeter(80, 30, 300, 80, 1000) == 1000
                && ArSpeedCurveView.computeRampMeter(140, 30, 300, 80, 1000) == 1000
                && ArSpeedCurveView.computeRampMeter(50, 80, 300, 80, 1000) == 300
                && ArSpeedCurveView.computeRampMeter(50, 90, 300, 80, 1000) == 300
                && ArSpeedCurveView.computeRampMeter(10, 30, 10, 80, 1200) == 50
                && ArSpeedCurveView.computeRampMeter(100, 30, 10, 80, 1200) == 1000);

        // 5. DanpungIcons stateful disabled dimming & intrinsic sizes
        Canvas canvas = new Canvas();
        Drawable close = DanpungIcons.closeIcon(18, DanpungColors.TEXT_SOFT);
        close.setBounds(0, 0, 18, 18);
        close.draw(canvas);
        int enabledColor = canvas.lastStrokeColor;
        boolean changedToDisabled = close.setState(new int[0]);
        close.draw(canvas);
        int disabledColor = canvas.lastStrokeColor;
        boolean changedToEnabled = close.setState(new int[]{android.R.attr.state_enabled});
        check("DanpungIcons closeIcon isStateful and dims to TEXT_DIM alpha 0x78 when disabled",
                close.isStateful()
                && enabledColor == DanpungColors.TEXT_SOFT
                && changedToDisabled
                && disabledColor == ((0x78 << 24) | (DanpungColors.TEXT_DIM & 0x00ffffff))
                && changedToEnabled);

        Drawable navWide = DanpungIcons.navIcon(0, 1.5f, false, true);
        Drawable navCompact = DanpungIcons.navIcon(7, 1.0f, true, false);
        Drawable dot = DanpungIcons.dot(10, DanpungColors.EMERALD, true);
        Drawable iconSurf = DanpungIcons.iconSurface(1.5f, DanpungColors.HEADER, DanpungColors.RULE, 8f, true,
                DanpungIcons.ICON_CLOSE, 18, DanpungColors.TEXT_SOFT);
        check("DanpungIcons navIcon/dot intrinsic sizes, surface factories, and ConstantState",
                navWide.getIntrinsicWidth() == 36 && navWide.getIntrinsicHeight() == 33
                && navCompact.getIntrinsicWidth() == 21 && navCompact.getIntrinsicHeight() == 20
                && dot.getIntrinsicWidth() == 10 && dot.getIntrinsicHeight() == 10
                && DanpungIcons.cardSurface(1f, DanpungColors.CARD, DanpungColors.RULE, 8f, true).getConstantState() != null
                && DanpungIcons.leftAccentSurface(1f, DanpungColors.CARD, DanpungColors.RULE, DanpungColors.SKY, 8f) != null
                && DanpungIcons.wellSurface(1f, 8f) != null
                && DanpungIcons.activeSegmentSurface(1f, 6.5f, DanpungColors.MAPLE) != null
                && iconSurf.getConstantState() != null
                && iconSurf.getConstantState().newDrawable() != null);

        System.out.println("UxComponentsHostTest passed=" + passed);
    }
}
'''

        with tempfile.TemporaryDirectory(prefix="danpung-ux-comp-") as td:
            tmp = Path(td)
            src_dir = tmp / "src"
            classes = tmp / "classes"
            driver = src_dir / "kr" / "danpung" / "manager" / "UxComponentsHostTest.java"
            driver.parent.mkdir(parents=True, exist_ok=True)
            driver.write_text(ux_driver, encoding="utf-8", newline="\n")
            stub_files = []
            for rel, content in ux_stubs.items():
                p = src_dir / rel
                p.parent.mkdir(parents=True, exist_ok=True)
                p.write_text(content, encoding="utf-8", newline="\n")
                stub_files.append(p)
            inputs = [
                MANAGER_SRC / "DanpungColors.java",
                MANAGER_SRC / "DanpungIcons.java",
                MANAGER_SRC / "MapleSliderView.java",
                MANAGER_SRC / "UiText.java",
                MANAGER_SRC / "ArSpeedCurveView.java",
                driver,
                *stub_files,
            ]
            compile_java(inputs, classes)
            res = subprocess.run(
                [
                    jdk("java"),
                    "-Dfile.encoding=UTF-8",
                    "-Dstdout.encoding=UTF-8",
                    "-Dstderr.encoding=UTF-8",
                    "-cp",
                    str(classes),
                    "kr.danpung.manager.UxComponentsHostTest",
                ],
                capture_output=True,
                text=True,
                encoding="utf-8",
                errors="replace",
            )
            self.assertEqual(res.returncode, 0, f"stdout:\n{res.stdout}\nstderr:\n{res.stderr}")
            self.assertIn("UxComponentsHostTest passed=", res.stdout)


if __name__ == "__main__":
    unittest.main()
