// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.manager;

import static kr.danpung.manager.UiText.t;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Shared AA CarControl (Hero) layout specification, strict validator, presets 1..7, and calibrated asymmetric
 * rail geometry calculator. Pure Java (zero Android dependencies) so host tests and Bridge.allowedAction()
 * share the layout contract with DCore ctl and DanpungCcProto.
 */
final class ClimateLayoutSpec {
    static final int MAX_SPEC_LEN = 200;
    static final int MAX_WIDGETS = 20;
    static final int HERO_WIDTH_PX = 1920;
    static final int HERO_HEIGHT_PX = 722;
    static final int COMPACT_DISPLAY_WIDTH_PX = 1280;
    /**
     * Casper ax1_kr: 1280x720 panel @240dpi, GPM SurfaceView 1200x720 stock (expanded to 1280x720 MATCH_PARENT in
     * MainActivity.az()), stock AA declaration 800x465. With aa_climate=on DanpungAaSide supersamples 1.5x to
     * 1920x1080 (16:9) and declares compactHeroDpi(aa_dpi), so the phone's logical Hero height stays the 768 px-at-aa_dpi
     * viewport (1920 * 160 / compactHeroDpi(dpi) ~ 1365.33 * 160 / dpi wide, 768 * 160 / dpi tall).
     */
    static final int COMPACT_HERO_WIDTH_PX = 1920;
    static final int COMPACT_HERO_HEIGHT_PX = 1080;
    static final int COMPACT_LOGICAL_HEIGHT_PX = 768;
    static final int COMPACT_HEIGHT_BREAKPOINT_DP = 360;
    static final int PREVIEW_MIN_H_DP = 164;
    static final int PREVIEW_MAX_H_DP = 248;
    static final int PREVIEW_COMPACT_MIN_H_DP = 132;
    static final int PREVIEW_COMPACT_MAX_H_DP = 164;
    /** Homography-verified Material 4dp vertical rail metrics (NEEV 1920x722 & AX1 1920x1080 Hero). */
    static final int STEPPER_DP = 172;
    static final int ICON_DP = 64;
    static final int ITEM_GAP_DP = 12;
    static final int LEFT_TOP_PAD_DP = 24;
    static final int LEFT_BOTTOM_PAD_DP = 16;
    static final int LEFT_RESERVE_DP = LEFT_TOP_PAD_DP + LEFT_BOTTOM_PAD_DP;
    static final int RIGHT_TOP_PAD_DP = 28;
    static final int RIGHT_STATUS_BAR_DP = 80;
    static final int RIGHT_NO_OVERFLOW_RESERVE_DP = RIGHT_TOP_PAD_DP + RIGHT_STATUS_BAR_DP;
    static final int RIGHT_EXPAND_PILL_BOX_DP = 32;
    static final int RIGHT_EXPAND_PILL_DP = RIGHT_EXPAND_PILL_BOX_DP + ITEM_GAP_DP;
    static final int RIGHT_WITH_OVERFLOW_RESERVE_DP = RIGHT_NO_OVERFLOW_RESERVE_DP + RIGHT_EXPAND_PILL_DP;

    static final int KIND_TEMP = 1, KIND_FAN = 2, KIND_VENT_DIR = 3, KIND_BOOL = 4, KIND_RECIRC = 5,
            KIND_DEF_FRONT = 6, KIND_DEF_REAR = 7, KIND_SMART_SEAT = 8, KIND_HEAT = 9, KIND_VENT = 10,
            KIND_STEER_HEAT = 11, KIND_SMART_WHEEL = 12, KIND_MAX_AC = 13;

    static final class WidgetInfo {
        final String id;
        final String title;
        final String shortLabel;
        final String areaLabel;
        final String badge;
        final int tokenIndex;
        final int kind;
        final int baseDp;
        final int maxStep;

        WidgetInfo(String id, String title, String shortLabel, String areaLabel, String badge,
                   int tokenIndex, int kind, int baseDp, int maxStep) {
            this.id = id;
            this.title = title;
            this.shortLabel = shortLabel;
            this.areaLabel = areaLabel;
            this.badge = badge;
            this.tokenIndex = tokenIndex;
            this.kind = kind;
            this.baseDp = baseDp;
            this.maxStep = maxStep;
        }
    }

    static final class PresetInfo {
        final int id;
        final String shortTitle;
        final String description;
        final boolean compactFan;
        final String[] left;
        final String[] right;

        PresetInfo(int id, String shortTitle, String description, boolean compactFan, String[] left, String[] right) {
            this.id = id;
            this.shortTitle = shortTitle;
            this.description = description;
            this.compactFan = compactFan;
            this.left = left;
            this.right = right;
        }
    }

    static final class PlacedItem {
        final String id;
        final int dp;
        final int cumulativeDp;
        final boolean fits;

        PlacedItem(String id, int dp, int cumulativeDp, boolean fits) {
            this.id = id;
            this.dp = dp;
            this.cumulativeDp = cumulativeDp;
            this.fits = fits;
        }
    }

    static final class DisplayProfile {
        static final int MODE_WIDE_HERO = 0;     // 1920x720 -> AA 1920x722
        static final int MODE_COMPACT_HERO = 1;  // AX1 / QX23 compact receivers, AA 1920x1080
        static final int MODE_HOST_FALLBACK = 2; // Non-standard WxH -> AA WxH exact host ratio

        final int physicalW;
        final int physicalH;
        final int aaW;
        final int aaH;
        final int mode;
        final boolean compactHero;
        private boolean literalCompactDpi;

        DisplayProfile(int physicalW, int physicalH, int aaW, int aaH, int mode, boolean compactHero) {
            this.physicalW = physicalW;
            this.physicalH = physicalH;
            this.aaW = aaW;
            this.aaH = aaH;
            this.mode = mode;
            this.compactHero = compactHero;
        }

        /** Normalizes landscape (w = max, h = min; fallback 1920x720 if <=0):
         *  1) Wide Gen5W: w == 1920 && h >= 580 && h <= 760 -> (1920, 720, 1920, 722, MODE_WIDE_HERO, false)
         *  2) Compact WVGA: w >= 798 && w <= 802 && h >= 380 && h <= 500 -> (800, 480, 1920, 1080, MODE_COMPACT_HERO, true)
         *  3) Casper: ax1_kr up to 1280 wide. Venue: qx23_kr on the measured 1280x720 panel.
         *     -> (800, 480 when w <= 802, else 1280, 720, 1920, 1080, MODE_COMPACT_HERO, true)
         *  4) Fallback: (w, h, w, h, MODE_HOST_FALLBACK, isCompactHeroDisplay(w)) */
        static DisplayProfile resolve(int rawWidthPx, int rawHeightPx, String onebinModel) {
            int w;
            int h;
            if (rawWidthPx <= 0 || rawHeightPx <= 0) {
                w = HERO_WIDTH_PX;
                h = 720;
            } else {
                w = Math.max(rawWidthPx, rawHeightPx);
                h = Math.min(rawWidthPx, rawHeightPx);
            }
            String model = onebinModel == null ? "" : onebinModel.trim();
            if (w == HERO_WIDTH_PX && h >= 580 && h <= 760) {
                return new DisplayProfile(HERO_WIDTH_PX, 720, HERO_WIDTH_PX, HERO_HEIGHT_PX, MODE_WIDE_HERO, false);
            }
            if (w >= 798 && w <= 802 && h >= 380 && h <= 500) {
                return new DisplayProfile(800, 480, COMPACT_HERO_WIDTH_PX, COMPACT_HERO_HEIGHT_PX,
                        MODE_COMPACT_HERO, true);
            }
            if (("ax1_kr".equals(model) && w <= COMPACT_DISPLAY_WIDTH_PX)
                    || ("qx23_kr".equals(model) && w == COMPACT_DISPLAY_WIDTH_PX && h == 720)) {
                boolean wvga = w <= 802;
                return new DisplayProfile(wvga ? 800 : COMPACT_DISPLAY_WIDTH_PX, wvga ? 480 : 720,
                        COMPACT_HERO_WIDTH_PX, COMPACT_HERO_HEIGHT_PX, MODE_COMPACT_HERO, true);
            }
            return new DisplayProfile(w, h, w, h, MODE_HOST_FALLBACK, isCompactHeroDisplay(w));
        }

        DisplayProfile withCompactDpi(boolean enabled) {
            literalCompactDpi = enabled && mode == MODE_COMPACT_HERO;
            return this;
        }

        private static int effectiveDpi(int dpi) {
            return dpi > 0 ? dpi : 216;
        }

        /** The density the head unit actually declares to the phone for the selected aa_dpi. */
        int declaredDpi(int dpi) {
            int d = effectiveDpi(dpi);
            if (literalCompactDpi) return 240;
            return mode == MODE_COMPACT_HERO ? compactHeroDpi(d) : d;
        }

        /** Selected aa_dpi, plus the declared density when the compact Hero rescales it. */
        private String dpiLabel(int dpi) {
            int d = effectiveDpi(dpi);
            if (literalCompactDpi) return t("시험 240 DPI", "Test 240 DPI");
            return mode == MODE_COMPACT_HERO ? d + t(" DPI (AA 선언 ", " DPI (AA reports ") + compactHeroDpi(d) + ")" : d + " DPI";
        }

        String resolutionBadge(int dpi) {
            String ratio = mode == MODE_COMPACT_HERO ? " (16:9)" : "";
            return t("차량 ", "Panel ") + physicalW + "×" + physicalH + " → AA " + aaW + "×" + aaH + ratio + " · " + dpiLabel(dpi);
        }

        String canvasBadge(int dpi) {
            String ratio = mode == MODE_COMPACT_HERO ? " (16:9)" : "";
            return aaW + "×" + aaH + ratio + " · " + dpiLabel(dpi);
        }

        int screenWidthDp(int dpi) {
            int d = declaredDpi(dpi);
            return Math.round((aaW * 160f) / d);
        }

        int screenHeightDp(int dpi) {
            int d = declaredDpi(dpi);
            return Math.round((aaH * 160f) / d);
        }

        float exactHeightDp(int dpi) {
            int d = declaredDpi(dpi);
            return (aaH * 160f) / d;
        }

        int usableLeftDp(int dpi) {
            int d = declaredDpi(dpi);
            return (aaH * 160) / d - LEFT_RESERVE_DP;
        }

        int usableRightNoOverflowDp(int dpi) {
            int d = declaredDpi(dpi);
            return (aaH * 160) / d - RIGHT_NO_OVERFLOW_RESERVE_DP;
        }

        int usableRightWithOverflowDp(int dpi) {
            int d = declaredDpi(dpi);
            return (aaH * 160) / d - RIGHT_WITH_OVERFLOW_RESERVE_DP;
        }

        @Override public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof DisplayProfile)) return false;
            DisplayProfile that = (DisplayProfile) other;
            return physicalW == that.physicalW && physicalH == that.physicalH
                    && aaW == that.aaW && aaH == that.aaH
                    && mode == that.mode && compactHero == that.compactHero;
        }

        @Override public int hashCode() {
            int h = physicalW;
            h = h * 31 + physicalH;
            h = h * 31 + aaW;
            h = h * 31 + aaH;
            h = h * 31 + mode;
            return h * 31 + (compactHero ? 1 : 0);
        }
    }

    static final class RailMetrics {
        final List<PlacedItem> items;
        final int usableDp;
        final int visibleCount;
        final int overflowCount;
        final int visibleUsedDp;
        final int totalDp;
        final boolean expandPill;

        RailMetrics(List<PlacedItem> items, int usableDp, int visibleCount, int overflowCount,
                    int visibleUsedDp, int totalDp, boolean expandPill) {
            this.items = items;
            this.usableDp = usableDp;
            this.visibleCount = visibleCount;
            this.overflowCount = overflowCount;
            this.visibleUsedDp = visibleUsedDp;
            this.totalDp = totalDp;
            this.expandPill = expandPill;
        }

        String overflowSummary() {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < items.size(); i++) {
                PlacedItem item = items.get(i);
                if (item.fits) continue;
                if (sb.length() > 0) sb.append(", ");
                WidgetInfo info = info(item.id);
                sb.append(info != null ? UiText.label(info.shortLabel) : item.id);
            }
            return sb.toString();
        }

        int drawnCount() {
            return visibleCount + overflowCount;
        }

        int freeIconSlots() {
            int free = usableDp - totalDp + (drawnCount() == 0 ? ITEM_GAP_DP : 0);
            return Math.max(0, free) / (ICON_DP + ITEM_GAP_DP);
        }
    }

    // These IDs are shared with the GPM and keep saved layout fingerprints stable. ID 5 stays reserved.
    static final WidgetInfo[] CATALOG = {
            new WidgetInfo("TEMP_DRV", "운전석 온도 (+/-)", "온도(좌)", "운전석", "3칸 스텝퍼", 0, KIND_TEMP, STEPPER_DP, 0),
            new WidgetInfo("TEMP_PASS", "조수석 온도 (+/-)", "온도(우)", "조수석", "3칸 스텝퍼", 1, KIND_TEMP, STEPPER_DP, 0),
            new WidgetInfo("FAN_SPEED", "풍량 조절", "풍량", "1열", "3칸 스텝퍼", 2, KIND_FAN, STEPPER_DP, 0),
            new WidgetInfo("FAN_DIR", "송풍 방향 (풍향)", "풍향", "1열", "1칸 순환", 3, KIND_VENT_DIR, ICON_DP, 0),
            new WidgetInfo("AC", "A/C (에어컨)", "A/C", "1열", "1칸 토글", 4, KIND_BOOL, ICON_DP, 0),
            new WidgetInfo("RECIRC", "내/외기 순환", "내기", "1열", "1칸 토글", 6, KIND_RECIRC, ICON_DP, 0),
            new WidgetInfo("DUAL", "SYNC (좌우 동기화)", "SYNC", "1열", "1칸 토글", 7, KIND_BOOL, ICON_DP, 0),
            new WidgetInfo("FRONT_DEF", "전면 성에 제거", "FRONT", "전면 유리", "1칸 토글", 8, KIND_DEF_FRONT, ICON_DP, 0),
            new WidgetInfo("REAR_DEF", "뒷유리 열선", "REAR", "후면 유리", "1칸 토글", 9, KIND_DEF_REAR, ICON_DP, 0),
            new WidgetInfo("SMART_SEAT_DRV", "운전석 스마트 시트 (열선↔통풍)", "스마트(좌)", "운전석", "외기자동 1칸", 10, KIND_SMART_SEAT, ICON_DP, 3),
            new WidgetInfo("SMART_SEAT_PASS", "조수석 스마트 시트 (열선↔통풍)", "스마트(우)", "조수석", "외기자동 1칸", 11, KIND_SMART_SEAT, ICON_DP, 3),
            new WidgetInfo("HEAT_DRV", "운전석 열선 시트 (고정)", "열선(좌)", "운전석", "1칸 3단", 12, KIND_HEAT, ICON_DP, 3),
            new WidgetInfo("HEAT_PASS", "조수석 열선 시트 (고정)", "열선(우)", "조수석", "1칸 3단", 13, KIND_HEAT, ICON_DP, 3),
            new WidgetInfo("VENT_DRV", "운전석 통풍 시트 (고정)", "통풍(좌)", "운전석", "1칸 3단", 14, KIND_VENT, ICON_DP, 3),
            new WidgetInfo("VENT_PASS", "조수석 통풍 시트 (고정)", "통풍(우)", "조수석", "1칸 3단", 15, KIND_VENT, ICON_DP, 3),
            new WidgetInfo("HEAT_RL", "2열 좌측 열선 시트", "2열(좌)", "2열 좌", "1칸 2단", 16, KIND_HEAT, ICON_DP, 2),
            new WidgetInfo("HEAT_RR", "2열 우측 열선 시트", "2열(우)", "2열 우", "1칸 2단", 17, KIND_HEAT, ICON_DP, 2),
            new WidgetInfo("STEER_HEAT", "핸들 열선 (스티어링 휠)", "핸들열선", "운전석", "1칸 사양별", 18, KIND_STEER_HEAT, ICON_DP, 2),
            new WidgetInfo("SMART_WHEEL", "스마트 핸들 열선 / MAX A/C", "스마트 핸들", "운전석", "열선 ↔ MAX A/C", 20, KIND_SMART_WHEEL, ICON_DP, 0),
            new WidgetInfo("MAX_AC", "MAX A/C", "MAX A/C", "공통", "1칸 토글", 21, KIND_MAX_AC, ICON_DP, 0)
    };

    private static final Map<String, WidgetInfo> CATALOG_MAP = new HashMap<String, WidgetInfo>();
    static {
        for (WidgetInfo widget : CATALOG) CATALOG_MAP.put(widget.id, widget);
    }

    static final PresetInfo[] PRESETS = {
            new PresetInfo(1, "1. 기본 (좌 온도/우 풍량)", "기본 · 좌 온도/우 풍량", false,
                    new String[] {"TEMP_DRV", "SMART_SEAT_DRV", "DUAL", "FRONT_DEF", "REAR_DEF", "HEAT_RL"},
                    new String[] {"TEMP_PASS", "SMART_SEAT_PASS", "FAN_SPEED", "AC", "FAN_DIR", "RECIRC", "HEAT_RR"}),
            new PresetInfo(2, "2. 운전석 공조집중", "운전석 공조집중", false,
                    new String[] {"TEMP_DRV", "FAN_SPEED", "AC", "RECIRC"},
                    new String[] {"TEMP_PASS", "SMART_SEAT_DRV", "SMART_SEAT_PASS", "DUAL", "FRONT_DEF", "REAR_DEF", "FAN_DIR", "HEAT_RL", "HEAT_RR"}),
            new PresetInfo(3, "3. 열선·핸들열선·성에", "열선·핸들열선·성에 우선", false,
                    new String[] {"TEMP_DRV", "SMART_SEAT_DRV", "STEER_HEAT", "FRONT_DEF", "REAR_DEF", "DUAL"},
                    new String[] {"TEMP_PASS", "SMART_SEAT_PASS", "HEAT_RL", "HEAT_RR", "AC", "FAN_SPEED", "FAN_DIR", "RECIRC"}),
            new PresetInfo(4, "4. 열선 제외 핵심", "열선 제외 핵심", false,
                    new String[] {"TEMP_DRV", "DUAL", "FRONT_DEF", "REAR_DEF"},
                    new String[] {"TEMP_PASS", "FAN_SPEED", "AC", "FAN_DIR", "RECIRC"}),
            new PresetInfo(5, "5. 최소 3항목 진단", "최소 3항목 진단 (온도2·풍량)", false,
                    new String[] {"TEMP_DRV"},
                    new String[] {"TEMP_PASS", "FAN_SPEED"}),
            new PresetInfo(6, "6. ★추천 실속형", "★추천 스마트시트·핸들열선·풍량", true,
                    new String[] {"TEMP_DRV", "SMART_SEAT_DRV", "STEER_HEAT", "FAN_SPEED", "RECIRC", "FRONT_DEF", "REAR_DEF"},
                    new String[] {"TEMP_PASS", "SMART_SEAT_PASS", "AC", "FAN_DIR", "DUAL"}),
            new PresetInfo(7, "7. 물리온도 제외 · 열선·풍량 집중", "물리온도 제외 · 열선·스마트시트·풍량 집중", true,
                    new String[] {"SMART_SEAT_DRV", "STEER_HEAT", "FAN_SPEED", "RECIRC", "FRONT_DEF", "REAR_DEF"},
                    new String[] {"SMART_SEAT_PASS", "FAN_DIR", "AC", "DUAL", "HEAT_RL", "HEAT_RR"})
    };

    static final PresetInfo[] UI_PRESETS = {PRESETS[0], PRESETS[5], PRESETS[6]};

    private final int sourcePreset;
    private final boolean migratedEmpty;
    private boolean compactFan;
    private final List<String> left = new ArrayList<String>();
    private final List<String> right = new ArrayList<String>();

    private ClimateLayoutSpec(int sourcePreset, boolean compactFan, boolean migratedEmpty,
                              List<String> leftIds, List<String> rightIds) {
        this.sourcePreset = sourcePreset;
        this.migratedEmpty = migratedEmpty;
        this.compactFan = compactFan;
        this.left.addAll(leftIds);
        this.right.addAll(rightIds);
    }

    static WidgetInfo info(String id) {
        return id == null ? null : CATALOG_MAP.get(id);
    }

    static PresetInfo presetInfo(int presetId) {
        if (presetId < 1 || presetId > PRESETS.length) return null;
        return PRESETS[presetId - 1];
    }

    static ClimateLayoutSpec preset(int presetId) {
        PresetInfo p = presetInfo(presetId);
        if (p == null) p = PRESETS[0];
        List<String> l = new ArrayList<String>(p.left.length);
        for (int i = 0; i < p.left.length; i++) l.add(p.left[i]);
        List<String> r = new ArrayList<String>(p.right.length);
        for (int i = 0; i < p.right.length; i++) r.add(p.right[i]);
        return new ClimateLayoutSpec(p.id, p.compactFan, false, l, r);
    }

    /** The Bridge accepts canonical writes, including a migration-created empty layout. */
    static boolean isValidSpec(String spec) {
        return spec != null && spec.equals(normalizeStoredSpec(spec));
    }

    static String normalizeStoredSpec(String spec) {
        ClimateLayoutSpec layout = parseStrict(spec);
        return layout == null ? null : layout.toWireSpec();
    }

    /** Reads numbered presets, v2 custom layouts, and v3 empty custom layouts. */
    static ClimateLayoutSpec parseStrict(String spec) {
        if (spec == null || spec.length() == 0 || spec.length() > MAX_SPEC_LEN) return null;
        if (spec.length() == 1) {
            char c = spec.charAt(0);
            if (c >= '1' && c <= '7') return preset(c - '0');
            return null;
        }
        for (int i = 0; i < spec.length(); i++) {
            char c = spec.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '_' || c == ',' || c == '-' || c == ':';
            if (!ok) return null;
        }
        String[] parts = spec.split(":", -1);
        if (parts.length != 4) return null;
        boolean emptyVersion = "v3".equals(parts[0]);
        if (!emptyVersion && !"v2".equals(parts[0])) return null;
        boolean compact;
        if ("stepper".equals(parts[1])) compact = false;
        else if ("compact".equals(parts[1])) compact = true;
        else return null;
        Set<String> seen = new HashSet<String>();
        List<String> l = parseRail(parts[2], seen, !emptyVersion);
        if (l == null) return null;
        List<String> r = parseRail(parts[3], seen, !emptyVersion);
        if (r == null) return null;
        if (seen.size() > MAX_WIDGETS) return null;
        if (seen.contains("SMART_SEAT_DRV") && (seen.contains("HEAT_DRV") || seen.contains("VENT_DRV"))) return null;
        if (seen.contains("SMART_SEAT_PASS") && (seen.contains("HEAT_PASS") || seen.contains("VENT_PASS"))) return null;
        if (seen.contains("SMART_WHEEL") && (seen.contains("STEER_HEAT") || seen.contains("MAX_AC"))) return null;
        boolean hasVisibleItems = !l.isEmpty() || !r.isEmpty();
        if ((emptyVersion && hasVisibleItems) || (!emptyVersion && seen.isEmpty())) return null;
        return new ClimateLayoutSpec(0, compact, !hasVisibleItems, l, r);
    }

    private static List<String> parseRail(String csv, Set<String> seen, boolean allowLegacyAuto) {
        List<String> out = new ArrayList<String>();
        if ("-".equals(csv)) return out;
        String[] tokens = csv.split(",", -1);
        for (int i = 0; i < tokens.length; i++) {
            String tok = tokens[i];
            if (!seen.add(tok)) return null;
            // Count duplicates before dropping the old state-only tokens. Only v2 allowed AUTO.
            if ("POWER".equals(tok) || (allowLegacyAuto && "AUTO".equals(tok))) continue;
            if (!CATALOG_MAP.containsKey(tok)) return null;
            out.add(tok);
        }
        return out;
    }

    static ClimateLayoutSpec parseOrDefault(String spec) {
        ClimateLayoutSpec parsed = parseStrict(spec);
        return parsed != null ? parsed : preset(1);
    }

    ClimateLayoutSpec copy() {
        return new ClimateLayoutSpec(sourcePreset, compactFan, migratedEmpty, left, right);
    }

    boolean isCompactFan() {
        return compactFan;
    }

    void setCompactFan(boolean compact) {
        this.compactFan = compact;
    }

    List<String> left() {
        return Collections.unmodifiableList(left);
    }

    List<String> right() {
        return Collections.unmodifiableList(right);
    }

    int totalCount() {
        return left.size() + right.size();
    }

    private int drawnCount(boolean driverLeft) {
        int count = 0;
        for (String id : driverLeft ? left : right) {
            if (itemDp(id, compactFan) > 0) count++;
        }
        return count;
    }

    String railCounts() {
        return t("좌 ", "L ") + drawnCount(true) + t(" / 우 ", " / R ") + drawnCount(false);
    }

    boolean contains(String id) {
        return left.contains(id) || right.contains(id);
    }

    boolean isEmpty() {
        return migratedEmpty && drawnCount(true) + drawnCount(false) == 0;
    }

    /** Explicit custom layouts keep their identity even when they match a numbered preset. */
    int matchedPreset() {
        PresetInfo p = presetInfo(sourcePreset);
        if (p != null && p.compactFan == compactFan
                && equalsArray(left, p.left) && equalsArray(right, p.right)) return p.id;
        return 0;
    }

    /** Deterministic 6-digit (0..999999) layout fingerprint matching DanpungCcProto.specFingerprint(). */
    int specFingerprint() {
        int h = compactFan ? 17 : 13;
        for (int i = 0; i < left.size(); i++) {
            h = (h * 31 + info(left.get(i)).tokenIndex + 1) % 1000000;
        }
        h = (h * 31 + 29) % 1000000;
        for (int i = 0; i < right.size(); i++) {
            h = (h * 31 + info(right.get(i)).tokenIndex + 1) % 1000000;
        }
        return h;
    }

    private static boolean equalsArray(List<String> list, String[] arr) {
        if (list.size() != arr.length) return false;
        for (int i = 0; i < arr.length; i++) {
            if (!arr[i].equals(list.get(i))) return false;
        }
        return true;
    }

    /** Returns the numbered preset or an explicit custom spec. */
    String toWireSpec() {
        int preset = matchedPreset();
        return preset != 0 ? Integer.toString(preset) : toCustomSpec();
    }

    /** Empty migrated layouts use v3 and return to v2 as soon as a drawable item is added. */
    String toCustomSpec() {
        return (isEmpty() ? "v3:" : "v2:") + (compactFan ? "compact" : "stepper") + ":"
                + joinRail(left) + ":" + joinRail(right);
    }

    String fanModeLabel() {
        return compactFan ? t("풍량 컴팩트", "Compact fan") : t("풍량 스텝퍼", "Fan steps");
    }

    private static String joinRail(List<String> ids) {
        if (ids.isEmpty()) return "-";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < ids.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(ids.get(i));
        }
        return sb.toString();
    }

    boolean isValid() {
        return isValidSpec(toCustomSpec());
    }

    /** Null if id can be added to a rail, else a short Korean conflict explanation. */
    String conflictReason(String id) {
        if (!CATALOG_MAP.containsKey(id)) return t("알 수 없는 항목", "Unknown control");
        if (contains(id)) return t("이미 배치됨", "Already on a rail");
        if ("SMART_SEAT_DRV".equals(id) && (contains("HEAT_DRV") || contains("VENT_DRV"))) {
            return t("고정 열선/통풍(좌)과 중복", "Conflicts with left seat heat or cooling");
        }
        if (("HEAT_DRV".equals(id) || "VENT_DRV".equals(id)) && contains("SMART_SEAT_DRV")) {
            return t("스마트 시트(좌)와 중복", "Conflicts with left smart seat");
        }
        if ("SMART_SEAT_PASS".equals(id) && (contains("HEAT_PASS") || contains("VENT_PASS"))) {
            return t("고정 열선/통풍(우)과 중복", "Conflicts with right seat heat or cooling");
        }
        if (("HEAT_PASS".equals(id) || "VENT_PASS".equals(id)) && contains("SMART_SEAT_PASS")) {
            return t("스마트 시트(우)와 중복", "Conflicts with right smart seat");
        }
        if ("SMART_WHEEL".equals(id) && (contains("STEER_HEAT") || contains("MAX_AC"))) {
            return t("핸들 열선·MAX A/C와 교체", "Replaces wheel heat and MAX A/C");
        }
        if (("STEER_HEAT".equals(id) || "MAX_AC".equals(id)) && contains("SMART_WHEEL")) {
            return t("스마트 핸들과 교체", "Replaces smart wheel");
        }
        if (totalCount() >= CATALOG.length) return t("최대 개수 도달", "Limit reached");
        return null;
    }

    List<WidgetInfo> pool() {
        List<WidgetInfo> out = new ArrayList<WidgetInfo>();
        for (int i = 0; i < CATALOG.length; i++) {
            if (!contains(CATALOG[i].id)) out.add(CATALOG[i]);
        }
        return out;
    }

    // AA expands a single signed seat-temperature property into two adjacent
    // buttons. Expand only in the editor. Stored layouts and their fingerprints
    // must still reflect the exact bytes acknowledged by the service.
    private static final String[][] SEAT_BUTTONS = {
        {"HEAT_DRV", "VENT_DRV"}, {"VENT_PASS", "HEAT_PASS"}
    };

    static String partner(String id) {
        for (String[] pair : SEAT_BUTTONS) {
            if (pair[0].equals(id)) return pair[1];
            if (pair[1].equals(id)) return pair[0];
        }
        return null;
    }

    ClimateLayoutSpec forEditor() {
        for (String[] pair : SEAT_BUTTONS) {
            if (!contains(pair[0]) || !contains(pair[1])) continue;
            // The first occurrence (left rail first) owns the slot in the AA layout.
            List<String> rail = left.contains(pair[0]) || left.contains(pair[1]) ? left : right;
            int at = 0;
            while (!pair[0].equals(rail.get(at)) && !pair[1].equals(rail.get(at))) at++;
            for (String id : pair) {
                left.remove(id);
                right.remove(id);
                rail.add(at++, id);
            }
        }
        return this;
    }

    boolean canJoin(boolean driverLeft, String id) {
        return !(driverLeft ? right : left).contains(partner(id));
    }

    boolean addToRail(boolean driverLeft, String id) {
        if (conflictReason(id) != null || !canJoin(driverLeft, id)) return false;
        (driverLeft ? left : right).add(id);
        forEditor();
        return true;
    }

    /** Explicit editor action. File parsing still rejects mutually exclusive buttons. */
    boolean replaceOnRail(boolean driverLeft, String id) {
        if (contains(id) || info(id) == null) return false;
        String[] group = conflicts(id);
        if (group == null) return addToRail(driverLeft, id);
        for (String item : group) {
            left.remove(item);
            right.remove(item);
        }
        return addToRail(driverLeft, id);
    }

    static String[] conflicts(String id) {
        if ("SMART_WHEEL".equals(id)) return new String[]{"STEER_HEAT","MAX_AC"};
        if ("MAX_AC".equals(id) || "STEER_HEAT".equals(id)) return new String[]{"SMART_WHEEL"};
        if ("SMART_SEAT_DRV".equals(id)) return new String[]{"HEAT_DRV","VENT_DRV"};
        if ("SMART_SEAT_PASS".equals(id)) return new String[]{"HEAT_PASS","VENT_PASS"};
        if ("HEAT_DRV".equals(id) || "VENT_DRV".equals(id)) return new String[]{"SMART_SEAT_DRV"};
        if ("HEAT_PASS".equals(id) || "VENT_PASS".equals(id)) return new String[]{"SMART_SEAT_PASS"};
        return null;
    }

    private static int edge(List<String> rail, int i, int step) {
        int j = i + step;
        return j >= 0 && j < rail.size() && rail.get(j).equals(partner(rail.get(i))) ? j : i;
    }

    boolean canMove(boolean driverLeft, int index, boolean up) {
        List<String> rail = driverLeft ? left : right;
        if (index < 0 || index >= rail.size()) return false;
        return up ? edge(rail, index, -1) > 0 : edge(rail, index, 1) < rail.size() - 1;
    }

    boolean moveUp(boolean driverLeft, int index) {
        if (!canMove(driverLeft, index, true)) return false;
        List<String> rail = driverLeft ? left : right;
        int start = edge(rail, index, -1), end = edge(rail, index, 1) + 1;
        Collections.rotate(rail.subList(edge(rail, start - 1, -1), end), end - start);
        return true;
    }

    boolean moveDown(boolean driverLeft, int index) {
        if (!canMove(driverLeft, index, false)) return false;
        List<String> rail = driverLeft ? left : right;
        return moveUp(driverLeft, edge(rail, index, 1) + 1);
    }

    boolean swapRail(boolean driverLeft, int index) {
        List<String> from = driverLeft ? left : right;
        List<String> to = driverLeft ? right : left;
        if (index < 0 || index >= from.size()) return false;
        List<String> group = from.subList(edge(from, index, -1), edge(from, index, 1) + 1);
        to.addAll(group);
        group.clear();
        return true;
    }

    boolean canRemove(boolean driverLeft, int index) {
        List<String> rail = driverLeft ? left : right;
        if (index < 0 || index >= rail.size()) return false;
        int visible = drawnCount(true) + drawnCount(false);
        return visible > 1;
    }

    boolean remove(boolean driverLeft, int index) {
        if (!canRemove(driverLeft, index)) return false;
        (driverLeft ? left : right).remove(index);
        return true;
    }

    static boolean isCompactHeroDisplay(int displayWidthPx) {
        return displayWidthPx > 0 && displayWidthPx < COMPACT_DISPLAY_WIDTH_PX;
    }

    static int heroWidthPx(boolean compactHero) {
        return compactHero ? COMPACT_HERO_WIDTH_PX : HERO_WIDTH_PX;
    }

    static int heroHeightPx(boolean compactHero) {
        return compactHero ? COMPACT_HERO_HEIGHT_PX : HERO_HEIGHT_PX;
    }

    /**
     * Density DanpungAaSide declares on the 1920x1080 compact Hero for aa_dpi (240->338, 216->304, 200->281,
     * 180->253, 160->225), keeping the 768 px-at-aa_dpi logical Hero height (1365x768 dp at 160 DPI).
     */
    static int compactHeroDpi(int dpi) {
        return Math.round(dpi * (float) COMPACT_HERO_HEIGHT_PX / (float) COMPACT_LOGICAL_HEIGHT_PX);
    }

    /** aa_dpi (default 216) as declared to the phone: unchanged on wide, compactHeroDpi() on the compact Hero. */
    static int heroDeclaredDpi(int dpi, boolean compactHero) {
        int d = dpi > 0 ? dpi : 216;
        return compactHero ? compactHeroDpi(d) : d;
    }

    static String heroCanvasBadge(boolean compactHero, int dpi) {
        int d = dpi > 0 ? dpi : 216;
        return compactHero ? "1920×1080 (1280×720) · " + d + t(" DPI (AA 선언 ", " DPI (AA reports ") + compactHeroDpi(d) + ")"
                : "1920×722 · " + d + " DPI";
    }

    static int previewMinHeightDp(int viewportHeightDp) {
        return viewportHeightDp > 0 && viewportHeightDp <= COMPACT_HEIGHT_BREAKPOINT_DP
                ? PREVIEW_COMPACT_MIN_H_DP : PREVIEW_MIN_H_DP;
    }

    static int previewMaxHeightDp(int viewportHeightDp) {
        return viewportHeightDp > 0 && viewportHeightDp <= COMPACT_HEIGHT_BREAKPOINT_DP
                ? PREVIEW_COMPACT_MAX_H_DP : PREVIEW_MAX_H_DP;
    }

    static float heroHeightDpExact(int dpi, boolean compactHero) {
        int d = heroDeclaredDpi(dpi, compactHero);
        return (heroHeightPx(compactHero) * 160f) / d;
    }

    static int usableLeftDp(int dpi, boolean compactHero) {
        int d = heroDeclaredDpi(dpi, compactHero);
        return (heroHeightPx(compactHero) * 160) / d - LEFT_RESERVE_DP;
    }

    static int usableRightNoOverflowDp(int dpi, boolean compactHero) {
        int d = heroDeclaredDpi(dpi, compactHero);
        return (heroHeightPx(compactHero) * 160) / d - RIGHT_NO_OVERFLOW_RESERVE_DP;
    }

    static int usableRightWithOverflowDp(int dpi, boolean compactHero) {
        int d = heroDeclaredDpi(dpi, compactHero);
        return (heroHeightPx(compactHero) * 160) / d - RIGHT_WITH_OVERFLOW_RESERVE_DP;
    }

    static int usableRightDp(int dpi, boolean compactHero, boolean expandPill) {
        return expandPill ? usableRightWithOverflowDp(dpi, compactHero) : usableRightNoOverflowDp(dpi, compactHero);
    }

    static int usableRailDp(int dpi) {
        return usableLeftDp(dpi, false);
    }

    static int usableRailDp(int dpi, boolean compactHero) {
        return usableLeftDp(dpi, compactHero);
    }

    static int screenWidthDp(int dpi) {
        return screenWidthDp(dpi, false);
    }

    static int screenWidthDp(int dpi, boolean compactHero) {
        int d = heroDeclaredDpi(dpi, compactHero);
        return Math.round((heroWidthPx(compactHero) * 160f) / d);
    }

    static int screenHeightDp(int dpi) {
        return screenHeightDp(dpi, false);
    }

    static int screenHeightDp(int dpi, boolean compactHero) {
        int d = heroDeclaredDpi(dpi, compactHero);
        return Math.round((heroHeightPx(compactHero) * 160f) / d);
    }

    /** FAN_SPEED is a 172dp vertical stepper in either fan mode. */
    static int itemDp(String id, boolean compactFan) {
        if ("FAN_SPEED".equals(id)) return STEPPER_DP;
        WidgetInfo w = info(id);
        return w != null ? w.baseDp : 0;
    }

    /** Retired tokens take neither height nor a gap. */
    static int totalRailDp(List<String> ids, boolean compactFan) {
        if (ids == null || ids.isEmpty()) return 0;
        int sum = 0, drawn = 0;
        for (int i = 0; i < ids.size(); i++) {
            int dp = itemDp(ids.get(i), compactFan);
            if (dp == 0) continue;
            sum += dp;
            drawn++;
        }
        return drawn == 0 ? 0 : sum + ITEM_GAP_DP * (drawn - 1);
    }

    /** Pass 1 of coupled asymmetric rail check: right [v] pill activates if EITHER rail overflows. */
    boolean needsExpandPill(int dpi, boolean compactHero) {
        int leftCap = usableLeftDp(dpi, compactHero);
        int rightNoOvCap = usableRightNoOverflowDp(dpi, compactHero);
        return totalRailDp(left, compactFan) > leftCap
                || totalRailDp(right, compactFan) > rightNoOvCap;
    }

    boolean needsExpandPill(int dpi, DisplayProfile profile) {
        if (profile == null) return needsExpandPill(dpi, false);
        int leftCap = profile.usableLeftDp(dpi);
        int rightNoOvCap = profile.usableRightNoOverflowDp(dpi);
        return totalRailDp(left, compactFan) > leftCap
                || totalRailDp(right, compactFan) > rightNoOvCap;
    }

    /** Suggested drafts only include equipment already confirmed by the car.
     * Unknown equipment remains available for manual placement. */
    static ClimateLayoutSpec suggested(int style, int detected) {
        int caps = Math.max(0, detected);
        boolean driverOnly = style == 0, family = style == 2, smart = style == 3, all = style == 4;
        List<String> l = new ArrayList<String>(), r = new ArrayList<String>();
        if ((caps & ((1 << 15) | (1 << 20))) != 0) l.add("SMART_SEAT_DRV");
        if ((caps & (1 << 17)) != 0) l.add(smart ? "SMART_WHEEL" : "STEER_HEAT");
        l.add("TEMP_DRV");
        (driverOnly ? l : r).add("FAN_SPEED");
        if (!driverOnly && (caps & (1 << 4)) != 0) r.add("TEMP_PASS");
        if (!driverOnly && (caps & ((1 << 16) | (1 << 21))) != 0) r.add("SMART_SEAT_PASS");
        if (family || all) {
            if ((caps & (1 << 18)) != 0) l.add("HEAT_RL");
            if ((caps & (1 << 19)) != 0) r.add("HEAT_RR");
        }
        if (all || smart || driverOnly) l.add("FRONT_DEF");
        if ((caps & (1 << 12)) != 0) r.add("REAR_DEF");
        if (!driverOnly && (caps & (1 << 10)) != 0) r.add("DUAL");
        l.add("AC");
        if (all) r.add("MAX_AC");
        r.add("RECIRC");
        if (all || !driverOnly) l.add("FAN_DIR");
        return new ClimateLayoutSpec(0, !driverOnly, false, l, r);
    }

    /** Keep each pin at its exact side and index, not just on the same rail.
     * At most seven shared controls can switch sides. Each candidate keeps
     * relative order on both sides and appends incoming controls in order. */
    ClimateLayoutSpec fit(int dpi, DisplayProfile profile, Set<String> pins) {
        List<String> movable = new ArrayList<String>();
        for (String id : left) if ((shared(id) || "FAN_SPEED".equals(id)) && !pins.contains(id)) movable.add(id);
        for (String id : right) if ((shared(id) || "FAN_SPEED".equals(id)) && !pins.contains(id)) movable.add(id);
        ClimateLayoutSpec best = copy();
        int bestOver = overflowDp(dpi, profile), bestMoves = 0;
        if (bestOver == 0) return best;
        Set<String> move = new HashSet<String>();
        for (int bits = 1; bits < (1 << movable.size()); bits++) {
            int moves = Integer.bitCount(bits);
            if (bestOver == 0 && moves >= bestMoves) continue;
            move.clear();
            for (int i = 0; i < movable.size(); i++) if ((bits & (1 << i)) != 0) move.add(movable.get(i));
            ClimateLayoutSpec candidate = redistribute(move, false);
            if (!restorePins(candidate.left, left, pins) || !restorePins(candidate.right, right, pins)) continue;
            // A pin restored between the buttons would split one physical control.
            if (!adjacentSeats(candidate.left) || !adjacentSeats(candidate.right)) continue;
            int over = candidate.overflowDp(dpi, profile);
            if (over < bestOver || (over == bestOver && moves < bestMoves)) {
                best = candidate;
                bestMoves = moves;
                bestOver = over;
            }
        }
        return best;
    }

    private static boolean adjacentSeats(List<String> rail) {
        for (String[] pair : SEAT_BUTTONS) {
            int a = rail.indexOf(pair[0]), b = rail.indexOf(pair[1]);
            if (a >= 0 && b >= 0 && Math.abs(a - b) != 1) return false;
        }
        return true;
    }

    private static boolean restorePins(List<String> dst, List<String> original, Set<String> pins) {
        if (pins.isEmpty()) return true;
        int capacity = dst.size();
        for (int i = 0; i < original.size(); i++) {
            String id = original.get(i);
            if (pins.contains(id) && (i >= capacity || !dst.remove(id))) return false;
        }
        for (int i = 0; i < original.size(); i++) {
            String id = original.get(i);
            if (pins.contains(id)) {
                if (i > dst.size()) return false;
                dst.add(i,id);
            }
        }
        return true;
    }

    int overflowDp(int dpi, DisplayProfile profile) {
        int l = totalRailDp(left, compactFan) - profile.usableLeftDp(dpi);
        int r = totalRailDp(right, compactFan) - profile.usableRightNoOverflowDp(dpi);
        return Math.max(l,0) + Math.max(0, r + (l > 0 || r > 0 ? RIGHT_EXPAND_PILL_DP : 0));
    }

    /** The compact fan joins AUTO to the fan stepper, but its measured
     * height is unchanged. Do not silently trade fan mode for a fake fit. */
    int fitDpi(int current, DisplayProfile profile, Set<String> pins) {
        int best = current;
        int least = fit(current, profile, pins).overflowDp(current, profile);
        for (int dpi : new int[]{216, 200, 180, 160}) {
            if (least == 0 || dpi >= current) continue;
            int overflow = fit(dpi, profile, pins).overflowDp(dpi, profile);
            if (overflow < least) {
                best = dpi;
                least = overflow;
            }
        }
        return best;
    }

    private static boolean shared(String id) {
        return "FRONT_DEF".equals(id) || "REAR_DEF".equals(id) || "RECIRC".equals(id)
                || "DUAL".equals(id) || "AC".equals(id)
                || "FAN_DIR".equals(id);
    }

    private static boolean seatSide(String id, boolean wasLeft) {
        if (id.endsWith("_DRV") || "STEER_HEAT".equals(id) || "SMART_WHEEL".equals(id)) return true;
        if (id.endsWith("_PASS")) return false;
        return wasLeft;
    }

    private ClimateLayoutSpec redistribute(Set<String> changeSides, boolean fixSeats) {
        ClimateLayoutSpec result = new ClimateLayoutSpec(sourcePreset, compactFan, migratedEmpty,
                Collections.<String>emptyList(), Collections.<String>emptyList());
        // Keep each side's original order. Append incoming controls after those that stay.
        for (int pass = 0; pass < 2; pass++) {
            for (int side = 0; side < 2; side++) {
                boolean fromLeft = side == 0;
                for (String id : fromLeft ? left : right) {
                    boolean toLeft = fixSeats ? seatSide(id, fromLeft) : fromLeft;
                    if (changeSides.contains(id)) toLeft = !toLeft;
                    if ((toLeft == fromLeft) == (pass == 0)) (toLeft ? result.left : result.right).add(id);
                }
            }
        }
        return result;
    }

    ClimateLayoutSpec swapRails(boolean sharedOnly) {
        if (!sharedOnly) return new ClimateLayoutSpec(sourcePreset, compactFan, migratedEmpty, right, left);
        Set<String> changes = new HashSet<String>();
        for (WidgetInfo info : CATALOG) if (shared(info.id)) changes.add(info.id);
        return redistribute(changes, false);
    }

    /** Enumerate at most 2^6 assignments. Preserve rear-seat controls and the fan stepper's chosen rail. */
    ClimateLayoutSpec balance(int dpi, boolean compactHero, boolean preferFewestMoves) {
        return balanceWithCaps(usableLeftDp(dpi, compactHero), usableRightNoOverflowDp(dpi, compactHero),
                preferFewestMoves);
    }

    ClimateLayoutSpec balance(int dpi, DisplayProfile profile, boolean preferFewestMoves) {
        if (profile == null) return balance(dpi, false, preferFewestMoves);
        return balanceWithCaps(profile.usableLeftDp(dpi), profile.usableRightNoOverflowDp(dpi), preferFewestMoves);
    }

    private ClimateLayoutSpec balanceWithCaps(int leftCap, int rightCap, boolean preferFewestMoves) {
        List<String> movable = new ArrayList<String>();
        int seatLeft = 0, seatRight = 0;
        int originalLeft = 0;
        for (int side = 0; side < 2; side++) {
            boolean fromLeft = side == 0;
            List<String> rail = fromLeft ? left : right;
            // A lower movement mask picks the tail first on an otherwise identical result.
            for (int i = rail.size() - 1; i >= 0; i--) {
                String id = rail.get(i);
                if (shared(id)) {
                    if (fromLeft) originalLeft |= 1 << movable.size();
                    movable.add(id);
                } else {
                    int height = itemDp(id, compactFan) + ITEM_GAP_DP;
                    if (seatSide(id, fromLeft)) seatLeft += height;
                    else seatRight += height;
                }
            }
        }
        int best = 0, bestOver = 0, bestPrimary = 0, bestSecondary = 0;
        for (int move = 0; move < (1 << movable.size()); move++) {
            int count = Integer.bitCount(originalLeft ^ move);
            int cell = ICON_DP + ITEM_GAP_DP;
            int leftUsed = Math.max(0, seatLeft + count * cell - ITEM_GAP_DP);
            int rightUsed = Math.max(0, seatRight + (movable.size() - count) * cell - ITEM_GAP_DP);
            boolean expand = leftUsed > leftCap || rightUsed > rightCap;
            int freeL = leftCap - leftUsed, freeR = rightCap - (expand ? RIGHT_EXPAND_PILL_DP : 0) - rightUsed;
            int over = Math.max(0, -freeL) + Math.max(0, -freeR);
            int gap = Math.abs(freeL - freeR), moves = Integer.bitCount(move);
            int primary = preferFewestMoves ? moves : gap, secondary = preferFewestMoves ? gap : moves;
            if (move == 0 || over < bestOver || (over == bestOver && (primary < bestPrimary
                    || (primary == bestPrimary && secondary < bestSecondary)))) {
                best = move;
                bestOver = over;
                bestPrimary = primary;
                bestSecondary = secondary;
            }
        }
        Set<String> changes = new HashSet<String>();
        for (int i = 0; i < movable.size(); i++) if ((best & (1 << i)) != 0) changes.add(movable.get(i));
        return redistribute(changes, true);
    }

    int recommendedDpi(int current, boolean compactHero) {
        for (int dpi : new int[] {200, 180, 160}) {
            if (dpi < current && !balance(dpi, compactHero, true).needsExpandPill(dpi, compactHero)) return dpi;
        }
        return 0;
    }

    int recommendedDpi(int current, DisplayProfile profile) {
        if (profile == null) return recommendedDpi(current, false);
        for (int dpi : new int[] {200, 180, 160}) {
            if (dpi < current && !balance(dpi, profile, true).needsExpandPill(dpi, profile)) return dpi;
        }
        return 0;
    }

    RailMetrics computeRail(boolean driverLeft, int dpi) {
        return computeRail(driverLeft, dpi, false);
    }

    RailMetrics computeRail(boolean driverLeft, int dpi, boolean compactHero) {
        boolean expand = needsExpandPill(dpi, compactHero);
        int cap = driverLeft ? usableLeftDp(dpi, compactHero) : usableRightDp(dpi, compactHero, expand);
        return computeRailWithCap(driverLeft ? left : right, compactFan, cap, !driverLeft && expand);
    }

    RailMetrics computeRail(boolean driverLeft, int dpi, DisplayProfile profile) {
        if (profile == null) return computeRail(driverLeft, dpi, false);
        boolean expand = needsExpandPill(dpi, profile);
        int cap = driverLeft ? profile.usableLeftDp(dpi)
                : (expand ? profile.usableRightWithOverflowDp(dpi) : profile.usableRightNoOverflowDp(dpi));
        return computeRailWithCap(driverLeft ? left : right, compactFan, cap, !driverLeft && expand);
    }

    static RailMetrics computeRail(List<String> ids, boolean compactFan, int dpi) {
        return computeRail(ids, compactFan, dpi, false);
    }

    static RailMetrics computeRail(List<String> ids, boolean compactFan, int dpi, boolean compactHero) {
        return computeRailWithCap(ids, compactFan, usableLeftDp(dpi, compactHero), false);
    }

    static RailMetrics computeRailWithCap(List<String> ids, boolean compactFan, int cap, boolean expandPill) {
        List<PlacedItem> placed = new ArrayList<PlacedItem>(ids.size());
        int cumulative = 0;
        int visibleCount = 0;
        int overflowCount = 0;
        int visibleUsed = 0;
        for (int i = 0; i < ids.size(); i++) {
            String id = ids.get(i);
            int dp = itemDp(id, compactFan);
            int gap = visibleCount + overflowCount > 0 ? ITEM_GAP_DP : 0;
            int next = cumulative + gap + dp;
            boolean fits = next <= cap;
            cumulative = next;
            if (fits) {
                visibleCount++;
                visibleUsed = cumulative;
            } else {
                overflowCount++;
            }
            placed.add(new PlacedItem(id, dp, cumulative, fits));
        }
        return new RailMetrics(placed, cap, visibleCount, overflowCount, visibleUsed, cumulative, expandPill);
    }

    String summaryLabel() {
        if (isEmpty()) return t("사용자 배치 (공조 항목 없음)", "Custom layout (empty)");
        int p = matchedPreset();
        if (p != 0) {
            PresetInfo info = presetInfo(p);
            return t("배치 ", "Layout ") + p + " (" + UiText.label(info.description) + " · " + railCounts() + ")";
        }
        return t("사용자 배치 (", "Custom layout (") + fanModeLabel() + " · " + railCounts() + ")";
    }

    /** Short one-line summary for the collapsible AA rail editor. */
    String compactSummary() {
        if (isEmpty()) return summaryLabel();
        int p = matchedPreset();
        String head = p != 0 ? (t("배치 ", "Layout ") + p) : t("사용자 배치", "Custom layout");
        return head + " (" + railCounts() + (compactFan ? " · " + fanModeLabel() : "") + ")";
    }

    static String describeApplied(String rawSpec) {
        ClimateLayoutSpec parsed = parseStrict(rawSpec);
        if (parsed == null) return t("배치 1 (기본 · 좌 온도/우 풍량)", "Layout 1 (temp L, fan R)");
        return parsed.summaryLabel();
    }

    @Override public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof ClimateLayoutSpec)) return false;
        ClimateLayoutSpec that = (ClimateLayoutSpec) other;
        return compactFan == that.compactFan && left.equals(that.left) && right.equals(that.right)
                && isEmpty() == that.isEmpty();
    }

    @Override public int hashCode() {
        return (compactFan ? 31 : 17) * 31 + left.hashCode() * 17 + right.hashCode() + (isEmpty() ? 1 : 0);
    }
}
