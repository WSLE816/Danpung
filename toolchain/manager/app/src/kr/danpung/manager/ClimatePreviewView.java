// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.manager;

import static kr.danpung.manager.UiText.t;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.util.DisplayMetrics;
import android.view.View;
import java.util.List;

/**
 * Live Hero Head-Unit Canvas preview for Android Auto CarControl left/right rails.
 * Uses aspect-locked geometry matching the resolved vehicle DisplayProfile (1920x722 wide,
 * 1920x1080 16:9 compact Hero on a 1280x720 panel, or exact host WxH fallback) with zero horizontal stretch.
 * Draws homography-calibrated asymmetric rail heights (172dp stepper, 64dp icon, 12dp gap; left H-40 with no [v],
 * right H-108 with 80dp status bar or H-152 with conditional 44dp [v] expand pill).
 */
final class ClimatePreviewView extends View {
    private static final int BG_BEZEL = 0xff07080a;
    private static final int BG_RAIL = 0xff050608;
    private static final int BG_DOCK = 0xff0d1014;
    private static final int BG_MAP = 0xff141c26;
    private static final int BG_MEDIA = 0xff2c1b20;
    private static final int BG_STATUS_BAR = 0xff0f172a;
    private static final int BORDER_STATUS_BAR = 0xff334155;
    private static final int BG_EXPAND_PILL = 0xff1e293b;
    private static final int BORDER_SUBTLE = 0xff2a2f3a;
    private static final int ROSE = 0xfffb7185;
    private static final int SKY = 0xff38bdf8;
    private static final int EMERALD = 0xff34d399;
    private static final int AMBER = 0xfffbbf24;
    private static final int AMBER_BG = 0xe63b2206;
    private static final int AMBER_TEXT = 0xfffde68a;
    private static final int CRIMSON_BG = 0xe6450a0a;
    private static final int CRIMSON_STROKE = 0xffef4444;
    private static final int CRIMSON_TEXT = 0xfffecaca;

    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private final float density;

    private ClimateLayoutSpec spec = ClimateLayoutSpec.preset(1);
    private int dpi = 216;
    private int seatThresholdC = 18;
    private ClimateLayoutSpec.DisplayProfile displayProfile;
    private boolean compactHero;
    private boolean compactViewport;
    private int viewportHeightDp;

    ClimatePreviewView(Context context) {
        super(context);
        DisplayMetrics dm = context.getResources().getDisplayMetrics();
        this.density = dm.density > 0f ? dm.density : 1f;
        this.displayProfile = ClimateLayoutSpec.DisplayProfile.resolve(dm.widthPixels, dm.heightPixels, "");
        this.compactHero = this.displayProfile.compactHero;
        int widthDp = Math.round(dm.widthPixels / this.density);
        this.compactViewport = widthDp < 1120
                || (dm.heightPixels > 0 && (long) dm.widthPixels * 10L < (long) dm.heightPixels * 19L);
        this.viewportHeightDp = Math.round(dm.heightPixels / this.density);
        stroke.setStyle(Paint.Style.STROKE);
        text.setTextAlign(Paint.Align.CENTER);
    }

    void update(ClimateLayoutSpec spec, int dpi, int seatThresholdC) {
        update(spec, dpi, seatThresholdC, activeProfile(), this.compactViewport, this.viewportHeightDp);
    }

    void update(ClimateLayoutSpec spec, int dpi, int seatThresholdC, boolean compactHero, int viewportHeightDp) {
        ClimateLayoutSpec.DisplayProfile profile = compactHero
                ? new ClimateLayoutSpec.DisplayProfile(ClimateLayoutSpec.COMPACT_DISPLAY_WIDTH_PX, 720,
                        ClimateLayoutSpec.COMPACT_HERO_WIDTH_PX, ClimateLayoutSpec.COMPACT_HERO_HEIGHT_PX,
                        ClimateLayoutSpec.DisplayProfile.MODE_COMPACT_HERO, true)
                : new ClimateLayoutSpec.DisplayProfile(ClimateLayoutSpec.HERO_WIDTH_PX, 720,
                        ClimateLayoutSpec.HERO_WIDTH_PX, ClimateLayoutSpec.HERO_HEIGHT_PX,
                        ClimateLayoutSpec.DisplayProfile.MODE_WIDE_HERO, false);
        update(spec, dpi, seatThresholdC, profile, compactHero, viewportHeightDp);
    }

    void update(ClimateLayoutSpec spec, int dpi, int seatThresholdC,
                ClimateLayoutSpec.DisplayProfile profile, boolean compactViewport, int viewportHeightDp) {
        ClimateLayoutSpec.DisplayProfile resolved = profile != null
                ? profile : ClimateLayoutSpec.DisplayProfile.resolve(0, 0, "");
        boolean layoutChanged = !resolved.equals(this.displayProfile)
                || this.compactViewport != compactViewport
                || this.viewportHeightDp != viewportHeightDp;
        this.spec = spec != null ? spec : ClimateLayoutSpec.preset(1);
        this.dpi = dpi > 0 ? dpi : 216;
        this.seatThresholdC = seatThresholdC;
        this.displayProfile = resolved;
        this.compactHero = resolved.compactHero;
        this.compactViewport = compactViewport;
        this.viewportHeightDp = viewportHeightDp;
        if (layoutChanged) requestLayout();
        invalidate();
    }

    private ClimateLayoutSpec.DisplayProfile activeProfile() {
        if (displayProfile == null) {
            displayProfile = ClimateLayoutSpec.DisplayProfile.resolve(0, 0, "");
        }
        return displayProfile;
    }

    private float aspectRatio() {
        ClimateLayoutSpec.DisplayProfile p = activeProfile();
        return Math.max(0.5f, (float) p.aaW / (float) Math.max(1, p.aaH));
    }

    private float dp(float v) {
        return v * density;
    }

    private static float clamp(float v, float min, float max) {
        return Math.max(min, Math.min(max, v));
    }

    @Override protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        float aspect = aspectRatio();
        float pad = dp(2);
        float minInnerH = dp(compactViewport ? 114 : 128);
        float maxInnerH = dp(compactViewport ? 156 : 176);

        int wMode = MeasureSpec.getMode(widthMeasureSpec);
        int wSize = MeasureSpec.getSize(widthMeasureSpec);
        int idealWrapW = Math.round(maxInnerH * aspect + pad * 2f);
        int measuredW;
        if (wMode == MeasureSpec.EXACTLY) {
            measuredW = wSize;
        } else if (wMode == MeasureSpec.AT_MOST) {
            measuredW = wSize > 0 ? Math.min(wSize, idealWrapW) : idealWrapW;
        } else {
            measuredW = idealWrapW;
        }
        if (measuredW <= 0) measuredW = idealWrapW;

        float availW = Math.max(1f, measuredW - pad * 2f);
        float idealInnerH = availW / aspect;
        float clampedInnerH = clamp(idealInnerH, minInnerH, maxInnerH);
        int desiredH = Math.round(clampedInnerH + pad * 2f);
        int measuredH = resolveSize(desiredH, heightMeasureSpec);
        setMeasuredDimension(measuredW, measuredH);
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float w = getWidth();
        float h = getHeight();
        if (w <= 0 || h <= 0) return;

        ClimateLayoutSpec.DisplayProfile p = activeProfile();
        float aspect = aspectRatio();
        float pad = dp(2);
        float availW = Math.max(1f, w - pad * 2f);
        float availH = Math.max(1f, h - pad * 2f);
        float bezelW = Math.min(availW, availH * aspect);
        float bezelH = bezelW / aspect;
        float bL = (w - bezelW) * 0.5f;
        float bT = (h - bezelH) * 0.5f;
        float bR = bL + bezelW;
        float bB = bT + bezelH;

        // Aspect-locked centered head-unit bezel (0% horizontal stretch)
        float radius = dp(8);
        rect.set(bL, bT, bR, bB);
        fill.setColor(BG_BEZEL);
        canvas.drawRoundRect(rect, radius, radius, fill);
        stroke.setColor(BORDER_SUBTLE);
        stroke.setStrokeWidth(dp(1.25f));
        canvas.drawRoundRect(rect, radius, radius, stroke);
        stroke.setColor(0x18ffffff);
        stroke.setStrokeWidth(1f);
        float rimInset = Math.max(radius * 0.6f, dp(2));
        if (bR - rimInset > bL + rimInset) {
            canvas.drawLine(bL + rimInset, bT + dp(1.25f), bR - rimInset, bT + dp(1.25f), stroke);
        }

        float inset = dp(2);
        float innerL = bL + inset;
        float innerT = bT + inset;
        float innerR = bR - inset;
        float innerB = bB - inset;
        float innerW = innerR - innerL;
        float innerH = innerB - innerT;
        if (innerW <= dp(60) || innerH <= dp(40)) return;

        int screenWdp = Math.max(1, p.screenWidthDp(dpi));
        float railW = clamp(innerW * (94f / screenWdp), dp(36), dp(58));
        float dockW = clamp(innerW * (58f / screenWdp), dp(20), dp(34));

        float leftRailR = innerL + railW;
        float dockR = leftRailR + dockW;
        float rightRailL = innerR - railW;

        // Left Driver Rail (SIDE_DRIVER = 2)
        ClimateLayoutSpec.RailMetrics leftMetrics = spec.computeRail(true, dpi, p);
        drawRail(canvas, innerL, innerT, leftRailR, innerB, leftMetrics, true, p);

        // AA App Dock
        fill.setColor(BG_DOCK);
        canvas.drawRect(leftRailR, innerT, dockR, innerB, fill);
        stroke.setColor(0xff1e232b);
        stroke.setStrokeWidth(dp(1));
        canvas.drawLine(leftRailR, innerT, leftRailR, innerB, stroke);
        canvas.drawLine(dockR, innerT, dockR, innerB, stroke);
        drawDockIcons(canvas, leftRailR, innerT, dockR, innerB);

        // Right Passenger Rail (SIDE_PASSENGER = 1)
        ClimateLayoutSpec.RailMetrics rightMetrics = spec.computeRail(false, dpi, p);
        drawRail(canvas, rightRailL, innerT, innerR, innerB, rightMetrics, false, p);
        stroke.setColor(0xff1e232b);
        stroke.setStrokeWidth(dp(1));
        canvas.drawLine(rightRailL, innerT, rightRailL, innerB, stroke);

        // Center Coolwalk Canvas
        float centerPad = dp(4);
        float cL = dockR + centerPad;
        float cT = innerT + centerPad;
        float cR = rightRailL - centerPad;
        float cB = innerB - centerPad;
        drawCenterCards(canvas, cL, cT, cR, cB, leftMetrics, rightMetrics, p, screenWdp);
    }

    private void drawDockIcons(Canvas canvas, float l, float t, float r, float b) {
        float cx = (l + r) * 0.5f;
        float h = b - t;
        float iconR = Math.min((r - l) * 0.30f, h * 0.085f);
        int[] colors = {0xffffffff, 0xffe11d48, 0xff22c55e};
        float[] ys = {t + h * 0.28f, t + h * 0.48f, t + h * 0.68f};
        for (int i = 0; i < colors.length; i++) {
            fill.setColor(colors[i]);
            canvas.drawCircle(cx, ys[i], iconR, fill);
        }
        text.setTypeface(Typeface.DEFAULT_BOLD);
        text.setTextAlign(Paint.Align.CENTER);
        text.setTextSize(Math.max(dp(6.5f), iconR * 1.1f));
        text.setColor(0xff059669);
        canvas.drawText("N", cx, ys[0] + text.getTextSize() * 0.35f, text);
        text.setColor(0xffffffff);
        canvas.drawText("▶", cx + dp(0.5f), ys[1] + text.getTextSize() * 0.35f, text);
        // Bottom app drawer dots
        fill.setColor(0xff9ca3af);
        float dotY = b - h * 0.12f;
        float dotR = Math.max(dp(1.1f), iconR * 0.16f);
        for (int gx = -1; gx <= 1; gx += 2) {
            for (int gy = -1; gy <= 1; gy += 2) {
                canvas.drawCircle(cx + gx * dotR * 2.2f, dotY + gy * dotR * 2.2f, dotR, fill);
            }
        }
    }

    private void drawCenterCards(Canvas canvas, float l, float t, float r, float b,
                                 ClimateLayoutSpec.RailMetrics leftM, ClimateLayoutSpec.RailMetrics rightM,
                                 ClimateLayoutSpec.DisplayProfile profile, int screenWdp) {
        float centerW = r - l;
        float centerH = b - t;
        if (centerW <= dp(50) || centerH <= dp(30)) return;
        float gap = dp(4);
        boolean showMedia = (screenWdp >= 1080) && (centerW >= dp(175));
        float mapR = showMedia ? (l + (centerW - gap) * 0.63f) : r;
        float mapW = mapR - l;
        boolean spanOverlays = showMedia && mapW < dp(155);

        float pillH = dp(17);
        float footerH = dp(15);
        float cardTop = spanOverlays ? (t + pillH + dp(3)) : t;
        float cardBot = spanOverlays ? (b - footerH - dp(2)) : b;

        // Map Card
        rect.set(l, cardTop, mapR, cardBot);
        fill.setColor(BG_MAP);
        canvas.drawRoundRect(rect, dp(7), dp(7), fill);
        stroke.setColor(0x28ffffff);
        stroke.setStrokeWidth(dp(1));
        canvas.drawRoundRect(rect, dp(7), dp(7), stroke);

        // Subtle stylized route lines inside map card
        stroke.setColor(0x18ffffff);
        stroke.setStrokeWidth(dp(1));
        float mapH = cardBot - cardTop;
        canvas.drawLine(l + mapW * 0.12f, cardBot - dp(5), l + mapW * 0.78f, cardTop + dp(6), stroke);
        canvas.drawLine(l + mapW * 0.08f, cardTop + mapH * 0.45f, mapR - dp(6), cardTop + mapH * 0.72f, stroke);

        // Top canvas badge pill (zero-ellipsis)
        String pillText = profile.canvasBadge(dpi);
        float pillMaxBoxW = spanOverlays ? centerW : (mapW - dp(10));
        float pillLeft = spanOverlays ? l : (l + dp(5));
        float pillTop = spanOverlays ? t : (cardTop + dp(5));
        text.setTypeface(Typeface.DEFAULT_BOLD);
        text.setTextAlign(Paint.Align.LEFT);
        float pillSz = fitTextSize(pillText, pillMaxBoxW - dp(18), dp(spanOverlays ? 8.2f : 9f), dp(6.5f));
        float pillW = Math.min(pillMaxBoxW, text.measureText(pillText) + dp(18));
        rect.set(pillLeft, pillTop, pillLeft + pillW, pillTop + pillH);
        fill.setColor(0xb0000000);
        canvas.drawRoundRect(rect, dp(5), dp(5), fill);
        fill.setColor(EMERALD);
        canvas.drawCircle(rect.left + dp(6.5f), rect.centerY(), dp(2.5f), fill);
        text.setColor(0xffe5e7eb);
        canvas.drawText(drawSafe(pillText, pillW - dp(15)), rect.left + dp(12),
                rect.centerY() + pillSz * 0.35f, text);

        // Concise 1-line fit status indicator (emerald / amber / crimson)
        float statusMidY = spanOverlays ? ((cardTop + cardBot) * 0.5f) : ((cardTop + cardBot) * 0.5f + dp(2));
        float statusMaxW = mapW - dp(10);
        text.setTextAlign(Paint.Align.CENTER);
        if (leftM.overflowCount > 0) {
            String warn = t("초과 · 좌 ", "Overflow · L ") + leftM.overflowCount + t("개", " items")
                    + (rightM.overflowCount > 0 ? t(" · 우 ", " · R ") + rightM.overflowCount + t("개", " items") : "");
            float boxH = dp(22);
            rect.set(l + dp(5), statusMidY - boxH * 0.5f, mapR - dp(5), statusMidY + boxH * 0.5f);
            fill.setColor(CRIMSON_BG);
            canvas.drawRoundRect(rect, dp(5), dp(5), fill);
            stroke.setColor(CRIMSON_STROKE);
            stroke.setStrokeWidth(dp(1));
            canvas.drawRoundRect(rect, dp(5), dp(5), stroke);
            text.setColor(CRIMSON_TEXT);
            text.setTypeface(Typeface.DEFAULT_BOLD);
            float sz = fitTextSize(warn, rect.width() - dp(6), dp(8.5f), dp(6.4f));
            canvas.drawText(drawSafe(warn, rect.width() - dp(6)), rect.centerX(),
                    rect.centerY() + sz * 0.35f, text);
        } else if (rightM.overflowCount > 0) {
            String warn = t("우측 ", "Right ") + rightM.overflowCount + t("개 초과 · 더보기 예상", " extra · may move to More");
            float boxH = dp(22);
            rect.set(l + dp(5), statusMidY - boxH * 0.5f, mapR - dp(5), statusMidY + boxH * 0.5f);
            fill.setColor(AMBER_BG);
            canvas.drawRoundRect(rect, dp(5), dp(5), fill);
            stroke.setColor(AMBER);
            stroke.setStrokeWidth(dp(1));
            canvas.drawRoundRect(rect, dp(5), dp(5), stroke);
            text.setColor(AMBER_TEXT);
            text.setTypeface(Typeface.DEFAULT_BOLD);
            float sz = fitTextSize(warn, rect.width() - dp(6), dp(8.5f), dp(6.4f));
            canvas.drawText(drawSafe(warn, rect.width() - dp(6)), rect.centerX(),
                    rect.centerY() + sz * 0.35f, text);
        } else {
            String okText = t("양쪽 레일 모두 표시 예상", "Fits both rails");
            text.setColor(EMERALD);
            text.setTypeface(Typeface.DEFAULT_BOLD);
            float sz = fitTextSize(okText, statusMaxW, dp(9.2f), dp(6.5f));
            canvas.drawText(drawSafe(okText, statusMaxW), (l + mapR) * 0.5f,
                    statusMidY + sz * 0.35f, text);
        }

        // Bottom usage line (zero-ellipsis)
        String bottomInfo = t("좌 ", "L ") + leftM.totalDp + "/" + leftM.usableDp
                + t(" · 우 ", " · R ") + rightM.totalDp + "/" + rightM.usableDp + "dp"
                + (rightM.expandPill ? t(" (+더보기)", " (+More)") : "");
        text.setTypeface(Typeface.DEFAULT);
        text.setTextAlign(Paint.Align.LEFT);
        text.setColor(0xff94a3b8);
        if (spanOverlays) {
            rect.set(l, b - footerH, r, b);
            fill.setColor(0x90000000);
            canvas.drawRoundRect(rect, dp(4), dp(4), fill);
            float sz = fitTextSize(bottomInfo, centerW - dp(8), dp(7.6f), dp(6.2f));
            canvas.drawText(drawSafe(bottomInfo, centerW - dp(8)), l + dp(4),
                    rect.centerY() + sz * 0.35f, text);
        } else {
            float sz = fitTextSize(bottomInfo, mapW - dp(12), dp(8f), dp(6.2f));
            canvas.drawText(drawSafe(bottomInfo, mapW - dp(12)), l + dp(6),
                    cardBot - dp(6), text);
        }

        if (showMedia) {
            float mL = mapR + gap;
            rect.set(mL, cardTop, r, cardBot);
            fill.setColor(BG_MEDIA);
            canvas.drawRoundRect(rect, dp(7), dp(7), fill);
            stroke.setColor(0x28ffffff);
            stroke.setStrokeWidth(dp(1));
            canvas.drawRoundRect(rect, dp(7), dp(7), stroke);
            float mW = r - mL;
            float mH = cardBot - cardTop;
            boolean tightMedia = mW < dp(96);
            text.setTextAlign(Paint.Align.LEFT);
            text.setTypeface(Typeface.DEFAULT_BOLD);
            text.setColor(0xfffecdd3);
            String appLbl = tightMedia ? "YT Music" : "YouTube Music";
            float appSz = fitTextSize(appLbl, mW - dp(10), dp(tightMedia ? 7.8f : 8.8f), dp(6.2f));
            canvas.drawText(drawSafe(appLbl, mW - dp(10)), mL + dp(5), cardTop + dp(7) + appSz * 0.7f, text);

            text.setColor(0xffffffff);
            String modeLabel = spec.isEmpty() ? t("공조 항목 없음", "No climate controls") : spec.fanModeLabel();
            String titleLbl = tightMedia ? modeLabel : "Danpung CarControl";
            float titleSz = fitTextSize(titleLbl, mW - dp(10), dp(tightMedia ? 7.8f : 9.4f), dp(6.2f));
            canvas.drawText(drawSafe(titleLbl, mW - dp(10)), mL + dp(5),
                    cardTop + mH * 0.48f, text);

            text.setTypeface(Typeface.DEFAULT);
            text.setColor(0xffd6d3d1);
            String modeNote = tightMedia
                    ? (t("전환 ", "Threshold ") + seatThresholdC + "°C")
                    : (modeLabel + t(" · 전환 ", " · Threshold ") + seatThresholdC + "°C");
            float noteSz = fitTextSize(modeNote, mW - dp(10), dp(tightMedia ? 7.2f : 8.2f), dp(6f));
            canvas.drawText(drawSafe(modeNote, mW - dp(10)), mL + dp(5),
                    cardTop + mH * 0.48f + noteSz + dp(3), text);

            text.setTextAlign(Paint.Align.CENTER);
            text.setColor(0xfffda4af);
            String ctrlLbl = tightMedia ? "<< || >>" : "<<   ||   >>";
            fitTextSize(ctrlLbl, mW - dp(8), dp(tightMedia ? 7.6f : 9f), dp(6f));
            canvas.drawText(drawSafe(ctrlLbl, mW - dp(8)), (mL + r) * 0.5f, cardBot - dp(7), text);
        }
        text.setTextAlign(Paint.Align.CENTER);
    }

    private void drawRail(Canvas canvas, float l, float t, float r, float b,
                          ClimateLayoutSpec.RailMetrics metrics, boolean isDriverLeft,
                          ClimateLayoutSpec.DisplayProfile profile) {
        fill.setColor(BG_RAIL);
        canvas.drawRect(l, t, r, b, fill);

        float totalHdp = Math.max(1f, profile.exactHeightDp(dpi));
        float scale = (b - t) / totalHdp;
        float topPad = (isDriverLeft ? ClimateLayoutSpec.LEFT_TOP_PAD_DP : ClimateLayoutSpec.RIGHT_TOP_PAD_DP) * scale;
        float gapPx = ClimateLayoutSpec.ITEM_GAP_DP * scale;

        List<ClimateLayoutSpec.PlacedItem> items = metrics.items;
        float y = t + topPad;
        float cx = (l + r) * 0.5f;
        float cellW = (r - l) - dp(4);
        int drawn = 0;

        for (int i = 0; i < items.size(); i++) {
            ClimateLayoutSpec.PlacedItem item = items.get(i);
            if (!item.fits) continue;
            if (drawn > 0) y += gapPx;
            float itemH = item.dp * scale;
            drawWidgetCell(canvas, l + dp(2), y, r - dp(2), y + itemH, cx, cellW, item.id);
            y += itemH;
            drawn++;
        }

        if (isDriverLeft) {
            // Show estimated overflow; the phone chooses the final placement.
            if (metrics.overflowCount > 0) {
                float badgeH = Math.max(dp(11), ClimateLayoutSpec.LEFT_BOTTOM_PAD_DP * scale);
                rect.set(l + dp(2), b - badgeH - dp(1), r - dp(2), b - dp(1.5f));
                fill.setColor(CRIMSON_BG);
                canvas.drawRoundRect(rect, dp(3), dp(3), fill);
                stroke.setColor(CRIMSON_STROKE);
                stroke.setStrokeWidth(dp(0.8f));
                canvas.drawRoundRect(rect, dp(3), dp(3), stroke);
                text.setTypeface(Typeface.DEFAULT_BOLD);
                text.setTextAlign(Paint.Align.CENTER);
                text.setColor(CRIMSON_TEXT);
                String lbl = "+" + metrics.overflowCount + t(" 초과", " over");
                float sz = fitTextSize(lbl, cellW - dp(2), dp(6.8f), dp(5.4f));
                canvas.drawText(drawSafe(lbl, cellW - dp(2)),
                        cx, rect.centerY() + sz * 0.35f, text);
            } else if (metrics.drawnCount() == 0) {
                text.setTypeface(Typeface.DEFAULT);
                text.setTextAlign(Paint.Align.CENTER);
                text.setColor(0xff6b7280);
                fitTextSize(t("비어있음", "Empty"), cellW - dp(2), dp(7.5f), dp(5.8f));
                canvas.drawText(t("비어있음", "Empty"), cx, (t + b) * 0.5f, text);
            }
        } else {
            // Permanent bottom-right status cluster reserve (80dp)
            float statusH = Math.max(dp(17), ClimateLayoutSpec.RIGHT_STATUS_BAR_DP * scale);
            float statusTop = b - statusH;
            rect.set(l + dp(2), statusTop + dp(1), r - dp(2), b - dp(1.5f));
            fill.setColor(BG_STATUS_BAR);
            canvas.drawRoundRect(rect, dp(4), dp(4), fill);
            stroke.setColor(BORDER_STATUS_BAR);
            stroke.setStrokeWidth(dp(0.75f));
            canvas.drawRoundRect(rect, dp(4), dp(4), stroke);
            text.setTypeface(Typeface.DEFAULT_BOLD);
            text.setTextAlign(Paint.Align.CENTER);
            text.setColor(0xff94a3b8);
            if (statusH >= dp(21)) {
                fitTextSize(t("상태바", "Status"), cellW - dp(2), dp(6.6f), dp(5.4f));
                canvas.drawText(t("상태바", "Status"), cx, rect.centerY() - dp(1.2f), text);
                text.setTypeface(Typeface.DEFAULT);
                fitTextSize("80dp", cellW - dp(2), dp(6f), dp(5f));
                canvas.drawText("80dp", cx, rect.centerY() + dp(6.4f), text);
            } else {
                float sz = fitTextSize("80dp", cellW - dp(2), dp(6.4f), dp(5.2f));
                canvas.drawText("80dp", cx, rect.centerY() + sz * 0.35f, text);
            }

            // Conditional [v] expand pill (44dp = 12dp gap + 32dp pill) when either rail overflows
            if (metrics.expandPill) {
                float pillH = Math.max(dp(10.5f), ClimateLayoutSpec.RIGHT_EXPAND_PILL_BOX_DP * scale);
                float pillBottom = statusTop - dp(1);
                float pillTop = pillBottom - pillH;
                rect.set(l + dp(2), pillTop, r - dp(2), pillBottom);
                fill.setColor(BG_EXPAND_PILL);
                canvas.drawRoundRect(rect, dp(4), dp(4), fill);
                stroke.setColor(AMBER);
                stroke.setStrokeWidth(dp(0.85f));
                canvas.drawRoundRect(rect, dp(4), dp(4), stroke);
                text.setTypeface(Typeface.DEFAULT_BOLD);
                text.setTextAlign(Paint.Align.CENTER);
                text.setColor(AMBER_TEXT);
                String lbl = cellW >= dp(40) ? t("⌄ 더보기", "⌄ More") : t("⌄ 예상", "⌄ Likely");
                float sz = fitTextSize(lbl, cellW - dp(2), dp(6.5f), dp(5.2f));
                canvas.drawText(drawSafe(lbl, cellW - dp(2)), cx, rect.centerY() + sz * 0.35f, text);
            } else if (metrics.drawnCount() == 0) {
                text.setTypeface(Typeface.DEFAULT);
                text.setTextAlign(Paint.Align.CENTER);
                text.setColor(0xff6b7280);
                fitTextSize(t("비어있음", "Empty"), cellW - dp(2), dp(7.5f), dp(5.8f));
                canvas.drawText(t("비어있음", "Empty"), cx, (t + statusTop) * 0.5f, text);
            }
        }
    }

    private void drawWidgetCell(Canvas canvas, float l, float t, float r, float b, float cx, float w, String id) {
        ClimateLayoutSpec.WidgetInfo info = ClimateLayoutSpec.info(id);
        if (info == null) return;
        float h = b - t;
        rect.set(l, t, r, b);
        fill.setColor(0xff10141b);
        canvas.drawRoundRect(rect, dp(3.5f), dp(3.5f), fill);
        stroke.setColor(0xff232a36);
        stroke.setStrokeWidth(dp(0.75f));
        canvas.drawRoundRect(rect, dp(3.5f), dp(3.5f), stroke);

        text.setTextAlign(Paint.Align.CENTER);
        float midY = (t + b) * 0.5f;

        switch (info.kind) {
            case ClimateLayoutSpec.KIND_TEMP: {
                float sz = Math.min(dp(9.5f), h * 0.23f);
                text.setTypeface(Typeface.DEFAULT_BOLD);
                text.setTextSize(sz);
                text.setColor(ROSE);
                canvas.drawText("+", cx, t + h * 0.23f + sz * 0.3f, text);
                text.setColor(0xffffffff);
                canvas.drawText("23°", cx, midY + sz * 0.35f, text);
                text.setColor(SKY);
                canvas.drawText("−", cx, b - h * 0.14f, text);
                break;
            }
            case ClimateLayoutSpec.KIND_FAN: {
                float sz = Math.min(dp(8.8f), h * 0.22f);
                text.setTypeface(Typeface.DEFAULT_BOLD);
                text.setTextSize(sz);
                text.setColor(0xffd1d5db);
                canvas.drawText("+", cx, t + h * 0.22f + sz * 0.25f, text);
                text.setColor(0xffffffff);
                if (spec.isCompactFan()) {
                    canvas.drawText(t("풍 4", "Fan 4"), cx, midY - sz * 0.02f, text);
                    text.setTextSize(fitTextSize("AUTO", w - dp(2), sz * 0.70f, dp(5f)));
                    text.setColor(SKY);
                    canvas.drawText("AUTO", cx, midY + sz * 0.80f, text);
                    text.setTextSize(sz);
                } else {
                    canvas.drawText(t("풍 4", "Fan 4"), cx, midY + sz * 0.35f, text);
                }
                text.setColor(0xffd1d5db);
                canvas.drawText("−", cx, b - h * 0.12f, text);
                break;
            }
            case ClimateLayoutSpec.KIND_SMART_SEAT:
            case ClimateLayoutSpec.KIND_HEAT:
            case ClimateLayoutSpec.KIND_VENT: {
                int accent = info.kind == ClimateLayoutSpec.KIND_VENT ? SKY
                        : info.kind == ClimateLayoutSpec.KIND_HEAT ? ROSE : AMBER;
                text.setTypeface(Typeface.DEFAULT_BOLD);
                text.setColor(accent);
                String lbl = info.kind == ClimateLayoutSpec.KIND_SMART_SEAT ? t("스마트", "Smart")
                        : info.kind == ClimateLayoutSpec.KIND_VENT ? t("통풍", "Cool") : t("열선", "Heat");
                float sz = fitTextSize(lbl, w - dp(2), Math.min(dp(7.6f), h * 0.38f), dp(5.2f));
                canvas.drawText(drawSafe(lbl, w - dp(2)), cx, midY + sz * 0.10f, text);
                // Step dots
                int dots = info.maxStep > 0 ? info.maxStep : 3;
                float dotR = Math.min(dp(1.4f), Math.max(dp(0.8f), h * 0.10f));
                float spacing = Math.min(dp(4.8f), w * 0.22f);
                float startX = cx - (dots - 1) * spacing * 0.5f;
                float dotY = b - Math.min(dp(3.2f), h * 0.18f);
                for (int d = 0; d < dots; d++) {
                    fill.setColor(d == 0 ? accent : 0xff4b5563);
                    canvas.drawCircle(startX + d * spacing, dotY, dotR, fill);
                }
                break;
            }
            case ClimateLayoutSpec.KIND_STEER_HEAT:
            case ClimateLayoutSpec.KIND_SMART_WHEEL:
            case ClimateLayoutSpec.KIND_MAX_AC: {
                text.setTypeface(Typeface.DEFAULT_BOLD);
                if (info.kind == ClimateLayoutSpec.KIND_SMART_WHEEL) {
                    text.setColor(SKY);
                    String smart = t("스마트", "Smart");
                    float rowSize = fitTextSize(smart, w - dp(2), Math.min(dp(7.2f), h * 0.36f), dp(5f));
                    canvas.drawText(smart, cx, midY - rowSize * 0.1f, text);
                    canvas.drawText(t("핸들", "Wheel"), cx, midY + rowSize * 0.9f, text);
                    break;
                }
                if (info.kind == ClimateLayoutSpec.KIND_MAX_AC) {
                    text.setColor(SKY);
                    float maxSize = fitTextSize("MAX", w - dp(2), Math.min(dp(7.6f), h * 0.38f), dp(5.2f));
                    canvas.drawText("MAX", cx, midY - maxSize * 0.1f, text);
                    canvas.drawText("A/C", cx, midY + maxSize * 0.9f, text);
                    break;
                }
                text.setColor(AMBER);
                float sz = fitTextSize(t("핸들", "Wheel"), w - dp(2), Math.min(dp(7.6f), h * 0.38f), dp(5.2f));
                canvas.drawText(t("핸들", "Wheel"), cx, midY + sz * 0.32f, text);
                break;
            }
            case ClimateLayoutSpec.KIND_DEF_FRONT:
            case ClimateLayoutSpec.KIND_DEF_REAR: {
                text.setTypeface(Typeface.DEFAULT_BOLD);
                text.setColor(AMBER);
                String lbl = info.kind == ClimateLayoutSpec.KIND_DEF_FRONT ? "FRONT" : "REAR";
                float sz = fitTextSize(lbl, w - dp(2), Math.min(dp(7.2f), h * 0.36f), dp(5f));
                canvas.drawText(drawSafe(lbl, w - dp(2)), cx, midY + sz * 0.35f, text);
                break;
            }
            case ClimateLayoutSpec.KIND_RECIRC: {
                text.setTypeface(Typeface.DEFAULT_BOLD);
                text.setColor(SKY);
                float sz = fitTextSize(t("내기", "Recirc"), w - dp(2), Math.min(dp(7.6f), h * 0.38f), dp(5.2f));
                canvas.drawText(t("내기", "Recirc"), cx, midY + sz * 0.35f, text);
                break;
            }
            case ClimateLayoutSpec.KIND_VENT_DIR: {
                text.setTypeface(Typeface.DEFAULT_BOLD);
                text.setColor(0xffe5e7eb);
                float sz = fitTextSize(t("풍향", "Airflow"), w - dp(2), Math.min(dp(7.6f), h * 0.38f), dp(5.2f));
                canvas.drawText(t("풍향", "Airflow"), cx, midY + sz * 0.35f, text);
                break;
            }
            default: {
                text.setTypeface(Typeface.DEFAULT_BOLD);
                text.setColor("DUAL".equals(id) ? EMERALD : SKY);
                float sz = fitTextSize(UiText.label(info.shortLabel), w - dp(2), Math.min(dp(7.6f), h * 0.38f), dp(5.2f));
                canvas.drawText(drawSafe(UiText.label(info.shortLabel), w - dp(2)), cx, midY + sz * 0.35f, text);
                break;
            }
        }
    }

    private float fitTextSize(String s, float maxW, float baseSize, float minSize) {
        float sz = Math.max(minSize, baseSize);
        text.setTextSize(sz);
        if (s == null || s.length() == 0 || maxW <= 0f) return sz;
        float measured = text.measureText(s);
        if (measured > maxW) {
            sz = Math.max(minSize, sz * (maxW / measured));
            text.setTextSize(sz);
        }
        return sz;
    }

    private String drawSafe(String s, float maxW) {
        if (s == null) return "";
        if (maxW <= 0f || text.measureText(s) <= maxW) return s;
        return ellipsize(s, maxW);
    }

    private String ellipsize(String s, float maxW) {
        if (s == null || maxW <= 0 || text.measureText(s) <= maxW) return s == null ? "" : s;
        String ell = "…";
        float ellW = text.measureText(ell);
        int end = s.length();
        while (end > 1 && text.measureText(s, 0, end) + ellW > maxW) end--;
        return s.substring(0, end) + ell;
    }
}
