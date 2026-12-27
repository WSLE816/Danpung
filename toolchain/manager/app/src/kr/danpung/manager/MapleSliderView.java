// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.manager;

import static kr.danpung.manager.UiText.t;

import android.content.Context;
import android.content.res.Resources;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.util.DisplayMetrics;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewParent;

/**
 * Interactive API 17 Canvas slider with automotive distance (MAPLE gradient) and thermal split-spectrum
 * (heating vs ventilation threshold) styles. Disallows ScrollView interception while dragging.
 */
final class MapleSliderView extends View {
    static final int STYLE_DISTANCE = 0;
    static final int STYLE_THERMAL = 1;

    private static final int COOL_DEEP = 0xff0284c7;
    private static final int THUMB_SHADOW = 0x30000000;
    private static final int DISABLED_ALPHA = 0x70;

    interface OnValueChangeListener {
        void onValueChanged(int value, boolean fromUser);
    }

    private final int style;
    private final int min;
    private final int max;
    private final int step;
    private final int defaultValue;
    private final float density;
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private final Path diamond = new Path();
    private final int[] warmColors = new int[3];
    private final Drawable heatIcon;
    private final Drawable coolIcon;

    private LinearGradient distShader;
    private float distL = Float.NaN, distR = Float.NaN, distFillEnd = Float.NaN;
    private int distAlpha = -1;

    private LinearGradient coolShader;
    private float coolL = Float.NaN, coolR = Float.NaN, coolFillEnd = Float.NaN;
    private int coolAlpha = -1;

    private LinearGradient warmShader;
    private float warmL = Float.NaN, warmR = Float.NaN, warmFillEnd = Float.NaN;
    private int warmAlpha = -1;

    private int value;
    private int[] ticks;
    private boolean dragging;
    private OnValueChangeListener listener;

    MapleSliderView(Context context, int style, int min, int max, int step, int defaultValue) {
        super(context);
        this.style = style;
        this.min = min;
        this.max = Math.max(min, max);
        this.step = Math.max(1, step);
        this.defaultValue = Math.max(this.min, Math.min(this.max, defaultValue));
        this.value = this.defaultValue;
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
        text.setTypeface(Typeface.DEFAULT_BOLD);
        if (style == STYLE_THERMAL) {
            int iconPx = Math.max(1, Math.round(dp(13f)));
            heatIcon = DanpungIcons.icon(DanpungIcons.ICON_HEAT, iconPx, DanpungColors.MAPLE);
            coolIcon = DanpungIcons.icon(DanpungIcons.ICON_COOL, iconPx, DanpungColors.SKY);
            ticks = buildThermalTicks(this.min, this.max);
        } else {
            heatIcon = null;
            coolIcon = null;
        }
        setClickable(true);
        setFocusable(true);
    }

    private static int[] buildThermalTicks(int min, int max) {
        if (max < min) return null;
        int first = min % 5 == 0 ? min : min + (5 - (min % 5));
        if (first > max) return null;
        int count = ((max - first) / 5) + 1;
        int[] out = new int[count];
        for (int i = 0; i < count; i++) out[i] = first + i * 5;
        return out;
    }

    void setTicks(int[] ticks) {
        this.ticks = ticks != null ? ticks.clone() : null;
        invalidate();
    }

    void setValue(int value) {
        int clamped = Math.max(min, Math.min(max, value));
        if (this.value != clamped) {
            this.value = clamped;
            invalidate();
        }
    }

    int getValue() {
        return value;
    }

    void setOnValueChangeListener(OnValueChangeListener listener) {
        this.listener = listener;
    }

    static int snapValue(float fraction, int min, int max, int step) {
        if (max <= min) return min;
        int s = step > 0 ? step : 1;
        float f = Float.isNaN(fraction) ? 0f : Math.max(0f, Math.min(1f, fraction));
        float raw = min + f * (max - min);
        int steps = Math.round((raw - min) / (float) s);
        int snapped = min + steps * s;
        return Math.max(min, Math.min(max, snapped));
    }

    static float valueFraction(int value, int min, int max) {
        if (max <= min) return 0f;
        if (value <= min) return 0f;
        if (value >= max) return 1f;
        return (float) (value - min) / (float) (max - min);
    }

    @Override public void setEnabled(boolean enabled) {
        super.setEnabled(enabled);
        if (!enabled && dragging) dragging = false;
        invalidate();
    }

    private float dp(float v) {
        return v * density;
    }

    /** A faded label is unreadable on the light track, so a disabled slider uses the disabled text colour by day. */
    private static int cue(int color, int scale) {
        return DanpungColors.light && scale < 0xff ? DanpungColors.TEXT_DIM : withScale(color, scale);
    }

    private static int withScale(int color, int scale) {
        if (scale >= 0xff) return color;
        int a = (((color >>> 24) & 0xff) * scale) / 255;
        return (a << 24) | (color & 0x00ffffff);
    }

    private boolean showFullThermalCues(float width) {
        return style == STYLE_THERMAL && width >= dp(210f);
    }

    private float trackLeft(float width) {
        if (style == STYLE_THERMAL) {
            return showFullThermalCues(width) ? dp(44f) : dp(28f);
        }
        return dp(14f);
    }

    private float trackRight(float width) {
        if (style == STYLE_THERMAL) {
            return width - (showFullThermalCues(width) ? dp(44f) : dp(28f));
        }
        return width - dp(14f);
    }

    @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (w != oldw || h != oldh) {
            distShader = null;
            coolShader = null;
            warmShader = null;
        }
    }

    @Override protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int desiredW = Math.max(getSuggestedMinimumWidth(), Math.round(dp(120f)));
        int desiredH = Math.max(getSuggestedMinimumHeight(), Math.round(dp(34f)));
        setMeasuredDimension(
                resolveSize(desiredW, widthMeasureSpec),
                resolveSize(desiredH, heightMeasureSpec));
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        if (!isEnabled()) return false;
        int action = event.getAction() & MotionEvent.ACTION_MASK;
        switch (action) {
            case MotionEvent.ACTION_DOWN: {
                dragging = true;
                ViewParent parent = getParent();
                if (parent != null) parent.requestDisallowInterceptTouchEvent(true);
                updateFromTouchX(event.getX());
                invalidate();
                return true;
            }
            case MotionEvent.ACTION_MOVE: {
                if (!dragging) {
                    dragging = true;
                    ViewParent parent = getParent();
                    if (parent != null) parent.requestDisallowInterceptTouchEvent(true);
                }
                updateFromTouchX(event.getX());
                invalidate();
                return true;
            }
            case MotionEvent.ACTION_UP: {
                updateFromTouchX(event.getX());
                dragging = false;
                ViewParent parent = getParent();
                if (parent != null) parent.requestDisallowInterceptTouchEvent(false);
                invalidate();
                return true;
            }
            case MotionEvent.ACTION_CANCEL: {
                dragging = false;
                ViewParent parent = getParent();
                if (parent != null) parent.requestDisallowInterceptTouchEvent(false);
                invalidate();
                return true;
            }
            default:
                return super.onTouchEvent(event);
        }
    }

    private void updateFromTouchX(float x) {
        float w = getWidth();
        float l = trackLeft(w);
        float r = trackRight(w);
        float span = Math.max(1f, r - l);
        int next = snapValue((x - l) / span, min, max, step);
        if (next != value) {
            value = next;
            if (listener != null) listener.onValueChanged(value, true);
        }
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float w = getWidth();
        float h = getHeight();
        if (w <= 0f || h <= 0f) return;

        float l = trackLeft(w);
        float r = trackRight(w);
        if (r <= l + dp(8f)) return;
        float span = r - l;

        boolean enabled = isEnabled();
        int alphaScale = enabled ? 0xff : DISABLED_ALPHA;
        float cy = h * 0.62f;
        float trackH = dp(6f);
        float trackRad = trackH * 0.5f;
        float top = cy - trackRad;
        float bot = cy + trackRad;
        float thumbX = l + valueFraction(value, min, max) * span;

        if (style == STYLE_THERMAL) {
            drawThermalCues(canvas, w, l, r, cy, alphaScale);
            drawThermalTrack(canvas, l, top, r, bot, trackRad, thumbX, alphaScale);
        } else {
            drawDistanceTrack(canvas, l, top, r, bot, trackRad, thumbX, alphaScale);
        }

        // Tick marks below the recessed track
        if (ticks != null) {
            float tickTop = bot + dp(1.8f);
            float tickBot = bot + dp(4.0f);
            stroke.setStrokeWidth(Math.max(1.2f, dp(1.4f)));
            stroke.setStrokeCap(Paint.Cap.ROUND);
            for (int i = 0; i < ticks.length; i++) {
                int tv = ticks[i];
                if (tv < min || tv > max) continue;
                float tx = l + valueFraction(tv, min, max) * span;
                int tickColor = (tv == value)
                        ? (style == STYLE_THERMAL ? DanpungColors.AMBER : DanpungColors.MAPLE)
                        : DanpungColors.TEXT_MUTED;
                stroke.setColor(withScale(tickColor, alphaScale));
                canvas.drawLine(tx, tickTop, tx, tickBot, stroke);
            }
        }

        // Default-value AMBER diamond marker clearly above thumb top at all positions
        if (defaultValue >= min && defaultValue <= max) {
            float dx = l + valueFraction(defaultValue, min, max) * span;
            float dy = Math.max(dp(6.7f), cy - dp(14.4f));
            float dr = dp(2.3f);
            diamond.reset();
            diamond.moveTo(dx, dy - dr);
            diamond.lineTo(dx + dr, dy);
            diamond.lineTo(dx, dy + dr);
            diamond.lineTo(dx - dr, dy);
            diamond.close();
            fill.setShader(null);
            fill.setColor(withScale(DanpungColors.AMBER, alphaScale));
            canvas.drawPath(diamond, fill);
        }

        // Thumb + active press halo
        int ringColor;
        int glowColor;
        if (style == STYLE_THERMAL) {
            boolean warmDominant = value >= defaultValue;
            ringColor = warmDominant ? DanpungColors.AMBER : DanpungColors.SKY;
            glowColor = warmDominant ? DanpungColors.MAPLE_GLOW : DanpungColors.SKY_GLOW;
        } else {
            ringColor = DanpungColors.MAPLE;
            glowColor = DanpungColors.MAPLE_GLOW;
        }

        fill.setShader(null);
        if (dragging && enabled) {
            fill.setColor(glowColor);
            canvas.drawCircle(thumbX, cy, dp(11.5f), fill);
        }
        fill.setColor(withScale(THUMB_SHADOW, alphaScale));
        canvas.drawCircle(thumbX, cy + dp(0.6f), dp(8.4f), fill);

        fill.setColor(withScale(0xffffffff, alphaScale));
        canvas.drawCircle(thumbX, cy, dp(8f), fill);

        stroke.setColor(withScale(ringColor, alphaScale));
        stroke.setStrokeWidth(dp(2f));
        canvas.drawCircle(thumbX, cy, dp(7f), stroke);
    }

    private void drawDistanceTrack(Canvas canvas, float l, float top, float r, float bot,
                                   float rad, float thumbX, int alphaScale) {
        rect.set(l, top, r, bot);
        fill.setShader(null);
        fill.setColor(withScale(DanpungColors.WELL, alphaScale));
        canvas.drawRoundRect(rect, rad, rad, fill);

        if (thumbX > l + 1f) {
            float fillR = Math.min(r, Math.max(l + rad * 2f, thumbX));
            rect.set(l, top, fillR, bot);
            if (distShader == null || distL != l || distR != r || distFillEnd != fillR || distAlpha != alphaScale) {
                distShader = new LinearGradient(
                        l, 0f, fillR, 0f,
                        withScale(DanpungColors.MAPLE_DEEP, alphaScale),
                        withScale(DanpungColors.MAPLE, alphaScale),
                        Shader.TileMode.CLAMP);
                distL = l;
                distR = r;
                distFillEnd = fillR;
                distAlpha = alphaScale;
            }
            fill.setShader(distShader);
            canvas.drawRoundRect(rect, rad, rad, fill);
            fill.setShader(null);
        }

        rect.set(l, top, r, bot);
        stroke.setColor(withScale(DanpungColors.WELL_BORDER, alphaScale));
        stroke.setStrokeWidth(dp(1f));
        canvas.drawRoundRect(rect, rad, rad, stroke);
    }

    private void drawThermalTrack(Canvas canvas, float l, float top, float r, float bot,
                                  float rad, float thumbX, int alphaScale) {
        rect.set(l, top, r, bot);
        fill.setShader(null);
        fill.setColor(withScale(DanpungColors.WELL, alphaScale));
        canvas.drawRoundRect(rect, rad, rad, fill);

        // Right zone (>= threshold = ventilation): blue gradient
        if (thumbX < r - 1f) {
            float rightL = Math.max(l, thumbX - rad);
            rect.set(rightL, top, r, bot);
            if (coolShader == null || coolL != l || coolR != r || coolFillEnd != rightL || coolAlpha != alphaScale) {
                coolShader = new LinearGradient(
                        rightL, 0f, r, 0f,
                        withScale(COOL_DEEP, alphaScale),
                        withScale(DanpungColors.SKY, alphaScale),
                        Shader.TileMode.CLAMP);
                coolL = l;
                coolR = r;
                coolFillEnd = rightL;
                coolAlpha = alphaScale;
            }
            fill.setShader(coolShader);
            canvas.drawRoundRect(rect, rad, rad, fill);
        }

        // Left zone (< threshold = heating): crimson -> maple -> amber gradient
        if (thumbX > l + 1f) {
            float leftR = Math.min(r, thumbX + rad);
            rect.set(l, top, leftR, bot);
            if (warmShader == null || warmL != l || warmR != r || warmFillEnd != leftR || warmAlpha != alphaScale) {
                warmColors[0] = withScale(DanpungColors.CRIMSON, alphaScale);
                warmColors[1] = withScale(DanpungColors.MAPLE, alphaScale);
                warmColors[2] = withScale(DanpungColors.AMBER, alphaScale);
                warmShader = new LinearGradient(
                        l, 0f, leftR, 0f,
                        warmColors,
                        null,
                        Shader.TileMode.CLAMP);
                warmL = l;
                warmR = r;
                warmFillEnd = leftR;
                warmAlpha = alphaScale;
            }
            fill.setShader(warmShader);
            canvas.drawRoundRect(rect, rad, rad, fill);
        }
        fill.setShader(null);

        rect.set(l, top, r, bot);
        stroke.setColor(withScale(DanpungColors.WELL_BORDER, alphaScale));
        stroke.setStrokeWidth(dp(1f));
        canvas.drawRoundRect(rect, rad, rad, stroke);
    }

    private void drawThermalCues(Canvas canvas, float w, float l, float r, float cy, int alphaScale) {
        text.setTextSize(dp(9.5f));
        float textBaseline = cy + text.getTextSize() * 0.36f;
        if (showFullThermalCues(w)) {
            int iconSize = Math.max(1, Math.round(dp(13f)));
            int iy = Math.round(cy - iconSize * 0.5f);
            if (heatIcon != null) {
                int ix = Math.round(dp(1f));
                heatIcon.setAlpha(alphaScale);
                heatIcon.setBounds(ix, iy, ix + iconSize, iy + iconSize);
                heatIcon.draw(canvas);
            }
            text.setTextAlign(Paint.Align.LEFT);
            text.setColor(cue(DanpungColors.MAPLE, alphaScale));
            canvas.drawText(t("열선", "Heat"), dp(15f), textBaseline, text);

            text.setTextAlign(Paint.Align.RIGHT);
            text.setColor(cue(DanpungColors.SKY, alphaScale));
            canvas.drawText(t("통풍", "Cool"), w - dp(15f), textBaseline, text);
            if (coolIcon != null) {
                int ix = Math.round(w - dp(1f) - iconSize);
                coolIcon.setAlpha(alphaScale);
                coolIcon.setBounds(ix, iy, ix + iconSize, iy + iconSize);
                coolIcon.draw(canvas);
            }
        } else {
            text.setTextAlign(Paint.Align.CENTER);
            text.setColor(cue(DanpungColors.MAPLE, alphaScale));
            canvas.drawText(t("열선", "Heat"), (l - dp(4f)) * 0.5f, textBaseline, text);
            text.setColor(cue(DanpungColors.SKY, alphaScale));
            canvas.drawText(t("통풍", "Cool"), r + dp(4f) + (w - r - dp(4f)) * 0.5f, textBaseline, text);
        }
    }
}
