// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.manager;

import static kr.danpung.manager.UiText.t;

import android.content.Context;
import android.content.res.Resources;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.util.DisplayMetrics;
import android.view.View;

/**
 * Live cockpit proximity handoff curve plot comparing fixed distance vs speed-adaptive ramp,
 * with live vehicle speed/window telemetry dot when active.
 */
final class ArSpeedCurveView extends View {
    private static final int GRID_LINE = 0x16ffffff;
    private static final int TOP_SHADOW = 0x28000000;
    private static final int FIXED_UNDER_FILL = 0x22e2552d;
    private static final int FIXED_MUTED = 0x55a48d7d;
    private static final int SPEED_UNDER_FILL = 0x2234d399;
    private static final int SPEED_PREVIEW = 0x7038bdf8;
    private static final float Y_MAX_M = 1050f;

    private final float density;
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private final Path linePath = new Path();
    private final Path areaPath = new Path();

    private int fixedM = 350;
    private int lowKmh = 30;
    private int lowM = 300;
    private int highKmh = 80;
    private int highM = 1000;
    private boolean speedModeActive;
    private int liveKmh = -1;
    private int liveWindowM = -1;
    private boolean valid = true;

    ArSpeedCurveView(Context context) {
        super(context);
        float d = 1f;
        if (context != null) {
            Resources res = context.getResources();
            if (res != null) {
                DisplayMetrics dm = res.getDisplayMetrics();
                if (dm != null && dm.density > 0f) d = dm.density;
            }
        }
        this.density = d;
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setStrokeJoin(Paint.Join.ROUND);
    }

    void update(int fixedM, int lowKmh, int lowM, int highKmh, int highM,
                boolean speedModeActive, int liveKmh, int liveWindowM, boolean valid) {
        if (this.fixedM == fixedM
                && this.lowKmh == lowKmh
                && this.lowM == lowM
                && this.highKmh == highKmh
                && this.highM == highM
                && this.speedModeActive == speedModeActive
                && this.liveKmh == liveKmh
                && this.liveWindowM == liveWindowM
                && this.valid == valid) {
            return;
        }
        this.fixedM = fixedM;
        this.lowKmh = lowKmh;
        this.lowM = lowM;
        this.highKmh = highKmh;
        this.highM = highM;
        this.speedModeActive = speedModeActive;
        this.liveKmh = liveKmh;
        this.liveWindowM = liveWindowM;
        this.valid = valid;
        invalidate();
    }

    static int computeRampMeter(int kmh, int lowKmh, int lowM, int highKmh, int highM) {
        int out;
        if (lowKmh >= highKmh || kmh <= lowKmh) {
            out = lowM;
        } else if (kmh >= highKmh) {
            out = highM;
        } else {
            out = lowM + Math.round((highM - lowM) * ((kmh - lowKmh) / (float) (highKmh - lowKmh)));
        }
        return Math.max(50, Math.min(1000, out));
    }

    private float dp(float v) {
        return v * density;
    }

    private static float clamp(float v, float min, float max) {
        return Math.max(min, Math.min(max, v));
    }

    @Override protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int wMode = MeasureSpec.getMode(widthMeasureSpec);
        int wSize = MeasureSpec.getSize(widthMeasureSpec);
        int desiredW = Math.round(dp(180f));
        int measuredW;
        if (wMode == MeasureSpec.EXACTLY) {
            measuredW = wSize;
        } else if (wMode == MeasureSpec.AT_MOST && wSize > 0) {
            measuredW = Math.min(wSize, desiredW);
        } else {
            measuredW = desiredW;
        }

        int hMode = MeasureSpec.getMode(heightMeasureSpec);
        boolean narrow = wSize > 0 && wSize < Math.round(dp(480f));
        int desiredH = (hMode != MeasureSpec.EXACTLY && narrow)
                ? Math.round(dp(52f)) : Math.round(dp(86f));
        int measuredH = resolveSize(desiredH, heightMeasureSpec);
        setMeasuredDimension(measuredW, measuredH);
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float w = getWidth();
        float h = getHeight();
        if (w <= dp(40f) || h <= dp(28f)) return;

        // Recessed WELL container
        float strokeW = Math.max(1f, dp(1f));
        float half = strokeW * 0.5f;
        float radius = dp(8f);
        rect.set(half, half, w - half, h - half);
        fill.setColor(DanpungColors.WELL);
        canvas.drawRoundRect(rect, radius, radius, fill);
        stroke.setColor(DanpungColors.WELL_BORDER);
        stroke.setStrokeWidth(strokeW);
        canvas.drawRoundRect(rect, radius, radius, stroke);
        float rimInset = Math.min(w * 0.4f, Math.max(radius * 0.6f, strokeW + 1f));
        stroke.setColor(TOP_SHADOW);
        stroke.setStrokeWidth(1f);
        canvas.drawLine(rimInset, strokeW + 0.5f, w - rimInset, strokeW + 0.5f, stroke);

        boolean tight = h < dp(64f);
        float padX = dp(8f);
        float capSize = dp(tight ? 8.8f : 9.5f);
        float capBaseline = dp(tight ? 11.5f : 14f);

        // Top-left title & top-right active badge
        text.setTypeface(Typeface.DEFAULT_BOLD);
        text.setTextSize(capSize);
        text.setTextAlign(Paint.Align.LEFT);
        text.setColor(DanpungColors.TEXT_SOFT);
        canvas.drawText(t("전환 곡선", "Distance curve"), padX, capBaseline, text);

        String badge;
        int badgeColor;
        if (!valid) {
            badge = t("구간 오류", "Invalid range");
            badgeColor = DanpungColors.CRIMSON;
        } else if (speedModeActive) {
            badge = t("속도 연동", "By speed");
            badgeColor = DanpungColors.EMERALD;
        } else {
            badge = t("고정 ", "Fixed ") + fixedM + "m";
            badgeColor = DanpungColors.MAPLE;
        }
        text.setTextAlign(Paint.Align.RIGHT);
        text.setColor(badgeColor);
        canvas.drawText(badge, w - padX, capBaseline, text);

        // Plot bounds
        float plotL = dp(31f);
        float plotR = w - padX;
        float plotT = capBaseline + dp(tight ? 4f : 7f);
        float plotB = h - dp(tight ? 11.5f : 15f);
        float plotW = plotR - plotL;
        float plotH = plotB - plotT;
        if (plotW <= dp(20f) || plotH <= dp(12f)) return;

        float maxX = Math.max(140, Math.min(200, highKmh + 20));

        // Subtle horizontal grid lines at 350m and 1000m + baseline
        float y350 = plotB - clamp(350f / Y_MAX_M, 0f, 1f) * plotH;
        float y1000 = plotB - clamp(1000f / Y_MAX_M, 0f, 1f) * plotH;
        stroke.setStrokeWidth(1f);
        stroke.setColor(DanpungColors.light ? 0x1c35271f : GRID_LINE);
        canvas.drawLine(plotL, y350, plotR, y350, stroke);
        canvas.drawLine(plotL, y1000, plotR, y1000, stroke);
        stroke.setColor(DanpungColors.WELL_BORDER);
        canvas.drawLine(plotL, plotB, plotR, plotB, stroke);

        int cFixedM = Math.max(50, Math.min(1000, fixedM));
        int cLowM = Math.max(50, Math.min(1000, lowM));
        int cHighM = Math.max(50, Math.min(1000, highM));
        float fy = plotB - clamp(cFixedM / Y_MAX_M, 0f, 1f) * plotH;

        float x1 = plotL + clamp(lowKmh / maxX, 0f, 1f) * plotW;
        float x2 = plotL + clamp(highKmh / maxX, 0f, 1f) * plotW;
        float y1 = plotB - clamp(cLowM / Y_MAX_M, 0f, 1f) * plotH;
        float y2 = plotB - clamp(cHighM / Y_MAX_M, 0f, 1f) * plotH;

        // 1. Fixed line
        if (!speedModeActive) {
            fill.setColor(FIXED_UNDER_FILL);
            canvas.drawRect(plotL, fy, plotR, plotB, fill);
            stroke.setColor(DanpungColors.MAPLE);
            stroke.setStrokeWidth(dp(2f));
            canvas.drawLine(plotL, fy, plotR, fy, stroke);
        } else {
            stroke.setColor(DanpungColors.light ? 0x8062615a : FIXED_MUTED);
            stroke.setStrokeWidth(dp(1f));
            canvas.drawLine(plotL, fy, plotR, fy, stroke);
        }

        // 2. Speed ramp curve
        linePath.reset();
        linePath.moveTo(plotL, y1);
        linePath.lineTo(x1, y1);
        linePath.lineTo(x2, y2);
        linePath.lineTo(plotR, y2);

        if (!valid) {
            stroke.setColor(DanpungColors.CRIMSON);
            stroke.setStrokeWidth(dp(1.8f));
            canvas.drawPath(linePath, stroke);
            fill.setColor(DanpungColors.CRIMSON);
            canvas.drawCircle(x1, y1, dp(2.4f), fill);
            canvas.drawCircle(x2, y2, dp(2.4f), fill);
        } else if (speedModeActive) {
            areaPath.reset();
            areaPath.moveTo(plotL, plotB);
            areaPath.lineTo(plotL, y1);
            areaPath.lineTo(x1, y1);
            areaPath.lineTo(x2, y2);
            areaPath.lineTo(plotR, y2);
            areaPath.lineTo(plotR, plotB);
            areaPath.close();
            fill.setColor(SPEED_UNDER_FILL);
            canvas.drawPath(areaPath, fill);

            stroke.setColor(DanpungColors.EMERALD);
            stroke.setStrokeWidth(dp(2f));
            canvas.drawPath(linePath, stroke);

            float dotR = dp(tight ? 2.2f : 2.8f);
            fill.setColor(DanpungColors.EMERALD);
            canvas.drawCircle(x1, y1, dotR, fill);
            canvas.drawCircle(x2, y2, dotR, fill);
        } else {
            stroke.setColor(DanpungColors.light ? 0x9c066795 : SPEED_PREVIEW);
            stroke.setStrokeWidth(dp(1.2f));
            canvas.drawPath(linePath, stroke);
            fill.setColor(DanpungColors.light ? 0x9c066795 : SPEED_PREVIEW);
            canvas.drawCircle(x1, y1, dp(1.8f), fill);
            canvas.drawCircle(x2, y2, dp(1.8f), fill);
        }

        // 3. Live telemetry dot
        if (speedModeActive && liveKmh >= 0 && liveWindowM > 0) {
            float lx = plotL + clamp(liveKmh / maxX, 0f, 1f) * plotW;
            float ly = plotB - clamp(liveWindowM / Y_MAX_M, 0f, 1f) * plotH;
            fill.setColor(DanpungColors.SKY_GLOW);
            canvas.drawCircle(lx, ly, dp(6f), fill);
            fill.setColor(DanpungColors.SKY);
            canvas.drawCircle(lx, ly, dp(3.4f), fill);
            fill.setColor(0xffffffff);
            canvas.drawCircle(lx, ly, dp(1.6f), fill);
        }

        // 4. Axis micro-labels (8.5sp TEXT_MUTED)
        text.setTypeface(Typeface.DEFAULT);
        text.setTextSize(dp(8.5f));
        text.setColor(DanpungColors.TEXT_MUTED);

        // Left Y labels: fixedM & highM (skip secondary if overlapping)
        text.setTextAlign(Paint.Align.RIGHT);
        float yOff = text.getTextSize() * 0.34f;
        float primaryY = clamp(speedModeActive ? y2 : fy, plotT + dp(4f), plotB - dp(1f));
        String primaryLabel = (speedModeActive ? cHighM : cFixedM) + "m";
        canvas.drawText(primaryLabel, plotL - dp(3f), primaryY + yOff, text);

        float secondaryY = clamp(speedModeActive ? fy : y2, plotT + dp(4f), plotB - dp(1f));
        String secondaryLabel = (speedModeActive ? cFixedM : cHighM) + "m";
        if (Math.abs(secondaryY - primaryY) >= dp(9.5f)) {
            canvas.drawText(secondaryLabel, plotL - dp(3f), secondaryY + yOff, text);
        }

        // Bottom X labels: lowKmh & highKmh km/h (with anti-overlap spacing)
        float axisY = h - dp(tight ? 2.5f : 4f);
        String lowLbl = lowKmh + "km/h";
        String highLbl = highKmh + "km/h";
        float lowW = text.measureText(lowLbl);
        float highW = text.measureText(highLbl);
        float lowCx = clamp(x1, plotL + lowW * 0.5f, plotR - lowW * 0.5f);
        float highCx = clamp(x2, plotL + highW * 0.5f, plotR - highW * 0.5f);
        text.setTextAlign(Paint.Align.CENTER);
        if (Math.abs(highCx - lowCx) >= (lowW + highW) * 0.5f + dp(4f)) {
            canvas.drawText(lowLbl, lowCx, axisY, text);
            canvas.drawText(highLbl, highCx, axisY, text);
        } else {
            text.setTextAlign(Paint.Align.LEFT);
            canvas.drawText(lowKmh + "–" + highKmh + "km/h", plotL, axisY, text);
        }
    }
}
