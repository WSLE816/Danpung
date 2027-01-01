// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.manager;

import android.content.res.Resources;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;

/**
 * Pure API 17 Canvas vector glyphs, LED indicators, and automotive card/well surface drawables.
 * Zero XML resources or external PNGs; all icons render on a 24x24 virtual grid scaled to bounds.
 */
final class DanpungIcons {
    static final int ICON_CLOSE = 1;
    static final int ICON_USB = 2;
    static final int ICON_REFRESH = 3;
    static final int ICON_NAV_RECORD = 4;
    static final int ICON_NAV_COMMON = 5;
    static final int ICON_NAV_CARPLAY = 6;
    static final int ICON_NAV_AUTO = 7;
    static final int ICON_NAV_DIAG = 8;
    static final int ICON_NAV_SCENARIO = 9;
    static final int ICON_NAV_MANAGE = 10;
    static final int ICON_NAV_ABOUT = 11;
    static final int ICON_CHEVRON_RIGHT = 12;
    static final int ICON_CHEVRON_DOWN = 13;
    static final int ICON_ARROW_UP = 14;
    static final int ICON_ARROW_DOWN = 15;
    static final int ICON_SWAP_HORIZ = 16;
    static final int ICON_MINUS = 17;
    static final int ICON_PLUS = 18;
    static final int ICON_HEAT = 19;
    static final int ICON_COOL = 20;

    private static final int TOP_SHADOW = 0x28000000;
    private static final int DISABLED_ALPHA = 0x78;

    private DanpungIcons() {
    }

    static Drawable icon(int iconId, int sizePx, int color) {
        return new VectorGlyphDrawable(iconId, Math.max(1, sizePx), color);
    }

    static Drawable closeIcon(int sizePx, int color) {
        return new VectorGlyphDrawable(ICON_CLOSE, Math.max(1, sizePx), color);
    }

    static Drawable navIcon(int tabIndex, float density, boolean compact, boolean selected) {
        int clamped = Math.max(0, Math.min(7, tabIndex));
        int glyphId = ICON_NAV_RECORD + clamped;
        float d = density > 0f ? density : 1f;
        return new NavIconDrawable(glyphId, d, compact, selected);
    }

    static Drawable dot(int sizePx, int color, boolean glow) {
        return new DotDrawable(Math.max(1, sizePx), color, glow, null);
    }

    static Drawable marker(int height, boolean fresh, boolean compact) {
        String label = fresh ? (compact ? "N" : "NEW") : (compact ? "M" : "MOD");
        return new DotDrawable(Math.max(1, height), fresh ? 0xffc62828 : 0xff1559ba, false, label);
    }

    static Drawable cardSurface(float density, int fillColor, int borderColor, float radiusDp, boolean topHighlight) {
        return new SurfaceDrawable(
                density,
                fillColor,
                borderColor,
                radiusDp,
                topHighlight ? DanpungColors.HAIRLINE_LIGHT : DanpungColors.CLEAR,
                DanpungColors.CLEAR);
    }

    static Drawable leftAccentSurface(float density, int fillColor, int borderColor, int accentColor, float radiusDp) {
        return new SurfaceDrawable(
                density,
                fillColor,
                borderColor,
                radiusDp,
                DanpungColors.HAIRLINE_LIGHT,
                accentColor);
    }

    static Drawable wellSurface(float density, float radiusDp) {
        return new SurfaceDrawable(
                density,
                DanpungColors.WELL,
                DanpungColors.WELL_BORDER,
                radiusDp,
                TOP_SHADOW,
                DanpungColors.CLEAR);
    }

    static Drawable activeSegmentSurface(float density, float radiusDp, int accentBorderColor) {
        return new SurfaceDrawable(
                density,
                DanpungColors.CARD_ELEVATED,
                accentBorderColor,
                radiusDp,
                DanpungColors.HAIRLINE_STRONG,
                DanpungColors.CLEAR);
    }

    static Drawable iconSurface(float density, int fillColor, int borderColor, float radiusDp,
                                boolean topHighlight, int iconId, int iconPx, int iconColor) {
        return new IconSurfaceDrawable(
                density,
                fillColor,
                borderColor,
                radiusDp,
                topHighlight ? DanpungColors.HAIRLINE_LIGHT : DanpungColors.CLEAR,
                iconId,
                Math.max(1, iconPx),
                iconColor);
    }

    private static int applyAlpha(int color, int alpha) {
        if (alpha >= 0xff) return color;
        int baseA = (color >>> 24) & 0xff;
        int outA = (baseA * Math.max(0, alpha)) / 255;
        return (outA << 24) | (color & 0x00ffffff);
    }

    private static void drawGlyph(Canvas canvas, int iconId, float ox, float oy, float side,
                                  int color, Paint stroke, Paint fill, Path path, RectF oval) {
        if (side <= 0f || (color >>> 24) == 0) return;
        float s = side / 24f;
        float sw = Math.max(1.4f, side * (iconId == ICON_COOL ? 0.075f : 0.085f));
        stroke.setColor(color);
        stroke.setStrokeWidth(sw);
        fill.setColor(color);

        switch (iconId) {
            case ICON_CLOSE: {
                canvas.drawLine(ox + 6.5f * s, oy + 6.5f * s, ox + 17.5f * s, oy + 17.5f * s, stroke);
                canvas.drawLine(ox + 17.5f * s, oy + 6.5f * s, ox + 6.5f * s, oy + 17.5f * s, stroke);
                break;
            }
            case ICON_USB: {
                canvas.drawLine(ox + 12f * s, oy + 4.5f * s, ox + 12f * s, oy + 14f * s, stroke);
                path.reset();
                path.moveTo(ox + 8.5f * s, oy + 10.5f * s);
                path.lineTo(ox + 12f * s, oy + 14f * s);
                path.lineTo(ox + 15.5f * s, oy + 10.5f * s);
                canvas.drawPath(path, stroke);
                path.reset();
                path.moveTo(ox + 5f * s, oy + 15f * s);
                path.lineTo(ox + 5f * s, oy + 19f * s);
                path.lineTo(ox + 19f * s, oy + 19f * s);
                path.lineTo(ox + 19f * s, oy + 15f * s);
                canvas.drawPath(path, stroke);
                break;
            }
            case ICON_REFRESH: {
                oval.set(ox + 5f * s, oy + 5f * s, ox + 19f * s, oy + 19f * s);
                canvas.drawArc(oval, 45f, 270f, false, stroke);
                path.reset();
                path.moveTo(ox + 16.95f * s, oy + 3.6f * s);
                path.lineTo(ox + 16.95f * s, oy + 7.05f * s);
                path.lineTo(ox + 13.5f * s, oy + 7.05f * s);
                canvas.drawPath(path, stroke);
                break;
            }
            case ICON_NAV_RECORD: {
                canvas.drawCircle(ox + 12f * s, oy + 12f * s, 7.5f * s, stroke);
                canvas.drawCircle(ox + 12f * s, oy + 12f * s, 3.0f * s, fill);
                break;
            }
            case ICON_NAV_COMMON: {
                canvas.drawLine(ox + 4f * s, oy + 8.5f * s, ox + 20f * s, oy + 8.5f * s, stroke);
                canvas.drawLine(ox + 4f * s, oy + 15.5f * s, ox + 20f * s, oy + 15.5f * s, stroke);
                canvas.drawCircle(ox + 9f * s, oy + 8.5f * s, 2.5f * s, fill);
                canvas.drawCircle(ox + 15f * s, oy + 15.5f * s, 2.5f * s, fill);
                break;
            }
            case ICON_NAV_CARPLAY: {
                oval.set(ox + 3.5f * s, oy + 5.5f * s, ox + 20.5f * s, oy + 18.5f * s);
                canvas.drawRoundRect(oval, 3f * s, 3f * s, stroke);
                path.reset();
                path.moveTo(ox + 10f * s, oy + 9.2f * s);
                path.lineTo(ox + 15.5f * s, oy + 12f * s);
                path.lineTo(ox + 10f * s, oy + 14.8f * s);
                path.close();
                canvas.drawPath(path, fill);
                break;
            }
            case ICON_NAV_AUTO: {
                path.reset();
                path.moveTo(ox + 12f * s, oy + 4f * s);
                path.lineTo(ox + 19f * s, oy + 19.5f * s);
                path.lineTo(ox + 12f * s, oy + 16f * s);
                path.lineTo(ox + 5f * s, oy + 19.5f * s);
                path.close();
                canvas.drawPath(path, stroke);
                break;
            }
            case ICON_NAV_DIAG: {
                path.reset();
                path.moveTo(ox + 3f * s, oy + 12f * s);
                path.lineTo(ox + 7.5f * s, oy + 12f * s);
                path.lineTo(ox + 10f * s, oy + 6f * s);
                path.lineTo(ox + 14f * s, oy + 18f * s);
                path.lineTo(ox + 16.5f * s, oy + 12f * s);
                path.lineTo(ox + 21f * s, oy + 12f * s);
                canvas.drawPath(path, stroke);
                break;
            }
            case ICON_NAV_SCENARIO: {
                float[] ys = {7f, 12f, 17f};
                for (int i = 0; i < ys.length; i++) {
                    float y = oy + ys[i] * s;
                    canvas.drawCircle(ox + 5.5f * s, y, 1.25f * s, fill);
                    canvas.drawLine(ox + 9f * s, y, ox + 20f * s, y, stroke);
                }
                break;
            }
            case ICON_NAV_MANAGE: {
                float[] xs = {7f, 12f, 17f};
                float[] caps = {9f, 15f, 10f};
                for (int i = 0; i < xs.length; i++) {
                    float x = ox + xs[i] * s;
                    float cy = oy + caps[i] * s;
                    canvas.drawLine(x, oy + 5f * s, x, oy + 19f * s, stroke);
                    canvas.drawLine(x - 1.8f * s, cy, x + 1.8f * s, cy, stroke);
                }
                break;
            }
            case ICON_NAV_ABOUT: {
                canvas.drawCircle(ox + 12f * s, oy + 12f * s, 8f * s, stroke);
                canvas.drawLine(ox + 12f * s, oy + 11f * s, ox + 12f * s, oy + 16f * s, stroke);
                canvas.drawCircle(ox + 12f * s, oy + 7.8f * s, 1.2f * s, fill);
                break;
            }
            case ICON_CHEVRON_RIGHT: {
                path.reset();
                path.moveTo(ox + 9.5f * s, oy + 6.5f * s);
                path.lineTo(ox + 15.5f * s, oy + 12f * s);
                path.lineTo(ox + 9.5f * s, oy + 17.5f * s);
                canvas.drawPath(path, stroke);
                break;
            }
            case ICON_CHEVRON_DOWN: {
                path.reset();
                path.moveTo(ox + 6.5f * s, oy + 9.5f * s);
                path.lineTo(ox + 12f * s, oy + 15.5f * s);
                path.lineTo(ox + 17.5f * s, oy + 9.5f * s);
                canvas.drawPath(path, stroke);
                break;
            }
            case ICON_ARROW_UP: {
                canvas.drawLine(ox + 12f * s, oy + 18.5f * s, ox + 12f * s, oy + 5.5f * s, stroke);
                path.reset();
                path.moveTo(ox + 7f * s, oy + 10.5f * s);
                path.lineTo(ox + 12f * s, oy + 5.5f * s);
                path.lineTo(ox + 17f * s, oy + 10.5f * s);
                canvas.drawPath(path, stroke);
                break;
            }
            case ICON_ARROW_DOWN: {
                canvas.drawLine(ox + 12f * s, oy + 5.5f * s, ox + 12f * s, oy + 18.5f * s, stroke);
                path.reset();
                path.moveTo(ox + 7f * s, oy + 13.5f * s);
                path.lineTo(ox + 12f * s, oy + 18.5f * s);
                path.lineTo(ox + 17f * s, oy + 13.5f * s);
                canvas.drawPath(path, stroke);
                break;
            }
            case ICON_SWAP_HORIZ: {
                canvas.drawLine(ox + 5f * s, oy + 9f * s, ox + 19f * s, oy + 9f * s, stroke);
                path.reset();
                path.moveTo(ox + 16f * s, oy + 6.5f * s);
                path.lineTo(ox + 19f * s, oy + 9f * s);
                path.lineTo(ox + 16f * s, oy + 11.5f * s);
                canvas.drawPath(path, stroke);

                canvas.drawLine(ox + 19f * s, oy + 15f * s, ox + 5f * s, oy + 15f * s, stroke);
                path.reset();
                path.moveTo(ox + 8f * s, oy + 12.5f * s);
                path.lineTo(ox + 5f * s, oy + 15f * s);
                path.lineTo(ox + 8f * s, oy + 17.5f * s);
                canvas.drawPath(path, stroke);
                break;
            }
            case ICON_MINUS: {
                canvas.drawLine(ox + 6f * s, oy + 12f * s, ox + 18f * s, oy + 12f * s, stroke);
                break;
            }
            case ICON_PLUS: {
                canvas.drawLine(ox + 6f * s, oy + 12f * s, ox + 18f * s, oy + 12f * s, stroke);
                canvas.drawLine(ox + 12f * s, oy + 6f * s, ox + 12f * s, oy + 18f * s, stroke);
                break;
            }
            case ICON_HEAT: {
                float[] xs = {7.5f, 12f, 16.5f};
                for (int i = 0; i < xs.length; i++) {
                    float cx = xs[i];
                    path.reset();
                    path.moveTo(ox + cx * s, oy + 18.5f * s);
                    path.cubicTo(
                            ox + (cx - 2.1f) * s, oy + 15.5f * s,
                            ox + (cx + 2.1f) * s, oy + 12.5f * s,
                            ox + cx * s, oy + 9.5f * s);
                    path.quadTo(
                            ox + (cx - 1.4f) * s, oy + 7.4f * s,
                            ox + (cx + 0.5f) * s, oy + 5.5f * s);
                    canvas.drawPath(path, stroke);
                }
                break;
            }
            case ICON_COOL: {
                float cx = ox + 12f * s;
                float cy = oy + 12f * s;
                float r = 7.2f * s;
                float br = 4.7f * s;
                float tip = 6.7f * s;
                for (int i = 0; i < 6; i++) {
                    double a = Math.toRadians(i * 60.0);
                    float dx = (float) Math.cos(a);
                    float dy = (float) Math.sin(a);
                    canvas.drawLine(cx, cy, cx + dx * r, cy + dy * r, stroke);
                    double aL = a - Math.toRadians(28.0);
                    double aR = a + Math.toRadians(28.0);
                    float bx = cx + dx * br;
                    float by = cy + dy * br;
                    canvas.drawLine(bx, by, cx + (float) Math.cos(aL) * tip, cy + (float) Math.sin(aL) * tip, stroke);
                    canvas.drawLine(bx, by, cx + (float) Math.cos(aR) * tip, cy + (float) Math.sin(aR) * tip, stroke);
                }
                break;
            }
            default:
                break;
        }
    }

    private static Paint createStrokePaint() {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeJoin(Paint.Join.ROUND);
        return p;
    }

    private static Paint createFillPaint() {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setStyle(Paint.Style.FILL);
        return p;
    }

    private static final class VectorGlyphDrawable extends Drawable {
        private final int iconId, sizePx, color;
        private final State constantState;
        private final Paint stroke = createStrokePaint();
        private final Paint fill = createFillPaint();
        private final Path path = new Path();
        private final RectF oval = new RectF();
        private int alpha = 0xff;
        private boolean enabled = true;

        VectorGlyphDrawable(int iconId, int sizePx, int color) {
            this.iconId = iconId;
            this.sizePx = sizePx;
            this.color = color;
            this.constantState = new State(iconId, sizePx, color);
        }

        @Override public boolean isStateful() {
            return true;
        }

        @Override protected boolean onStateChange(int[] stateSet) {
            boolean next = true;
            if (stateSet != null) {
                next = false;
                for (int i = 0; i < stateSet.length; i++) {
                    if (stateSet[i] == android.R.attr.state_enabled) {
                        next = true;
                        break;
                    }
                }
            }
            if (next != enabled) {
                enabled = next;
                invalidateSelf();
                return true;
            }
            return false;
        }

        @Override public void draw(Canvas canvas) {
            Rect b = getBounds();
            float w = b.width();
            float h = b.height();
            if (w <= 0f || h <= 0f) return;
            float side = Math.min(w, h);
            float ox = b.left + (w - side) * 0.5f;
            float oy = b.top + (h - side) * 0.5f;
            int baseColor = enabled ? color : DanpungColors.TEXT_DIM;
            int effAlpha = enabled ? alpha : (alpha * DISABLED_ALPHA) / 255;
            int drawColor = applyAlpha(baseColor, effAlpha);
            drawGlyph(canvas, iconId, ox, oy, side, drawColor, stroke, fill, path, oval);
        }

        @Override public int getIntrinsicWidth() {
            return sizePx;
        }

        @Override public int getIntrinsicHeight() {
            return sizePx;
        }

        @Override public void setAlpha(int alpha) {
            int clamped = Math.max(0, Math.min(255, alpha));
            if (this.alpha != clamped) {
                this.alpha = clamped;
                invalidateSelf();
            }
        }

        @Override public void setColorFilter(ColorFilter cf) {
            stroke.setColorFilter(cf);
            fill.setColorFilter(cf);
            invalidateSelf();
        }

        @Override public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }

        @Override public ConstantState getConstantState() {
            return constantState;
        }

        private static final class State extends ConstantState {
            private final int iconId, sizePx, color;

            State(int iconId, int sizePx, int color) {
                this.iconId = iconId;
                this.sizePx = sizePx;
                this.color = color;
            }

            @Override public Drawable newDrawable() {
                return new VectorGlyphDrawable(iconId, sizePx, color);
            }

            @Override public Drawable newDrawable(Resources res) {
                return newDrawable();
            }

            @Override public int getChangingConfigurations() {
                return 0;
            }
        }
    }

    private static final class NavIconDrawable extends Drawable {
        private final int glyphId;
        private final float density;
        private final boolean compact;
        private final boolean selected;
        private final int widthPx, heightPx;
        private final State constantState;
        private final Paint stroke = createStrokePaint();
        private final Paint fill = createFillPaint();
        private final Path path = new Path();
        private final RectF oval = new RectF();
        private int alpha = 0xff;

        NavIconDrawable(int glyphId, float density, boolean compact, boolean selected) {
            this.glyphId = glyphId;
            this.density = density;
            this.compact = compact;
            this.selected = selected;
            this.widthPx = Math.max(1, Math.round(density * (compact ? 21f : 24f)));
            this.heightPx = Math.max(1, Math.round(density * (compact ? 20f : 22f)));
            this.constantState = new State(glyphId, density, compact, selected);
        }

        @Override public void draw(Canvas canvas) {
            Rect b = getBounds();
            if (b.width() <= 0 || b.height() <= 0) return;
            float barW = 3f * density;
            if (selected) {
                float vInset = Math.min(2f * density, b.height() * 0.18f);
                oval.set(b.left, b.top + vInset, b.left + barW, b.bottom - vInset);
                fill.setColor(applyAlpha(DanpungColors.MAPLE, alpha));
                canvas.drawRoundRect(oval, barW * 0.5f, barW * 0.5f, fill);
            }
            float glyphSide = Math.min(
                    (compact ? 14.5f : 16f) * density,
                    Math.min(Math.max(1f, b.width() - barW - 2f * density), b.height()));
            float ox = b.right - glyphSide;
            float oy = b.top + (b.height() - glyphSide) * 0.5f;
            int glyphColor = applyAlpha(selected ? DanpungColors.MAPLE : DanpungColors.TEXT_MUTED, alpha);
            drawGlyph(canvas, glyphId, ox, oy, glyphSide, glyphColor, stroke, fill, path, oval);
        }

        @Override public int getIntrinsicWidth() {
            return widthPx;
        }

        @Override public int getIntrinsicHeight() {
            return heightPx;
        }

        @Override public void setAlpha(int alpha) {
            int clamped = Math.max(0, Math.min(255, alpha));
            if (this.alpha != clamped) {
                this.alpha = clamped;
                invalidateSelf();
            }
        }

        @Override public void setColorFilter(ColorFilter cf) {
            stroke.setColorFilter(cf);
            fill.setColorFilter(cf);
            invalidateSelf();
        }

        @Override public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }

        @Override public ConstantState getConstantState() {
            return constantState;
        }

        private static final class State extends ConstantState {
            private final int glyphId;
            private final float density;
            private final boolean compact;
            private final boolean selected;

            State(int glyphId, float density, boolean compact, boolean selected) {
                this.glyphId = glyphId;
                this.density = density;
                this.compact = compact;
                this.selected = selected;
            }

            @Override public Drawable newDrawable() {
                return new NavIconDrawable(glyphId, density, compact, selected);
            }

            @Override public Drawable newDrawable(Resources res) {
                return newDrawable();
            }

            @Override public int getChangingConfigurations() {
                return 0;
            }
        }
    }

    private static final class DotDrawable extends Drawable {
        private final int sizePx, color;
        private final boolean glow;
        private final State constantState;
        private final Paint fill = createFillPaint();
        private final RectF face = new RectF();
        private int alpha = 0xff;

        DotDrawable(int sizePx, int color, boolean glow, String label) {
            this.sizePx = sizePx;
            this.color = color;
            this.glow = glow;
            this.constantState = new State(sizePx, color, glow, label);
            if (label != null) {
                fill.setTextAlign(Paint.Align.CENTER);
                fill.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            }
        }

        @Override public void draw(Canvas canvas) {
            Rect b = getBounds();
            if (b.width() <= 0 || b.height() <= 0) return;
            float side = Math.min(b.width(), b.height());
            float cx = b.left + b.width() * 0.5f;
            float cy = b.top + b.height() * 0.5f;
            String label = constantState.label;
            if (label != null) {
                boolean small = label.length() == 1;
                fill.setColor(applyAlpha(color, alpha));
                if (small) canvas.drawCircle(cx, cy, side * .5f, fill);
                else {
                    face.set(b.left, b.top, b.right, b.bottom);
                    canvas.drawRoundRect(face, side * .25f, side * .25f, fill);
                }
                float px = side * (small ? .66f : .56f);
                fill.setColor(applyAlpha(0xffffffff, alpha));
                fill.setTextSize(px);
                canvas.drawText(label, cx, cy + px * .36f, fill);
            } else if (glow) {
                int halo = (0x38 << 24) | (color & 0x00ffffff);
                fill.setColor(applyAlpha(halo, alpha));
                canvas.drawCircle(cx, cy, side * 0.48f, fill);
                fill.setColor(applyAlpha(color, alpha));
                canvas.drawCircle(cx, cy, side * 0.28f, fill);
            } else {
                fill.setColor(applyAlpha(color, alpha));
                canvas.drawCircle(cx, cy, side * 0.34f, fill);
            }
        }

        @Override public int getIntrinsicWidth() {
            return constantState.label != null && constantState.label.length() > 1 ? 2 * sizePx : sizePx;
        }

        @Override public int getIntrinsicHeight() {
            return sizePx;
        }

        @Override public void setAlpha(int alpha) {
            int clamped = Math.max(0, Math.min(255, alpha));
            if (this.alpha != clamped) {
                this.alpha = clamped;
                invalidateSelf();
            }
        }

        @Override public void setColorFilter(ColorFilter cf) {
            fill.setColorFilter(cf);
            invalidateSelf();
        }

        @Override public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }

        @Override public ConstantState getConstantState() {
            return constantState;
        }

        private static final class State extends ConstantState {
            private final int sizePx, color;
            private final boolean glow;

            private final String label;

            State(int sizePx, int color, boolean glow, String label) {
                this.sizePx = sizePx;
                this.color = color;
                this.glow = glow;
                this.label = label;
            }

            @Override public Drawable newDrawable() {
                return new DotDrawable(sizePx, color, glow, label);
            }

            @Override public Drawable newDrawable(Resources res) {
                return newDrawable();
            }

            @Override public int getChangingConfigurations() {
                return 0;
            }
        }
    }

    private static void drawSurface(Canvas canvas, Rect b, float density, float radiusDp,
                                    int fillColor, int borderColor, int topLineColor, int leftAccentColor,
                                    int alpha, Paint fill, Paint stroke, Paint line, RectF rect) {
        if (b.width() <= 0 || b.height() <= 0) return;
        float strokeW = Math.max(1f, density);
        float half = strokeW * 0.5f;
        float r = radiusDp * density;
        rect.set(b.left + half, b.top + half, b.right - half, b.bottom - half);

        if ((fillColor >>> 24) != 0) {
            fill.setColor(applyAlpha(fillColor, alpha));
            canvas.drawRoundRect(rect, r, r, fill);
        }
        if ((borderColor >>> 24) != 0) {
            stroke.setColor(applyAlpha(borderColor, alpha));
            stroke.setStrokeWidth(strokeW);
            canvas.drawRoundRect(rect, r, r, stroke);
        }
        if ((topLineColor >>> 24) != 0 && b.width() > 4) {
            float insetX = Math.min(b.width() * 0.42f, Math.max(r * 0.6f, strokeW + 1f));
            float y = b.top + strokeW + 0.5f;
            if (b.right - insetX > b.left + insetX && y < b.bottom - strokeW) {
                line.setColor(applyAlpha(topLineColor, alpha));
                line.setStrokeWidth(1f);
                canvas.drawLine(b.left + insetX, y, b.right - insetX, y, line);
            }
        }
        if ((leftAccentColor >>> 24) != 0 && b.width() > density * 8f && b.height() > density * 8f) {
            float barL = b.left + density * 1.5f;
            float barR = barL + density * 3f;
            float vInset = Math.min(density * 4f, b.height() * 0.25f);
            rect.set(barL, b.top + vInset, barR, b.bottom - vInset);
            float barRad = density * 1.5f;
            fill.setColor(applyAlpha(leftAccentColor, alpha));
            canvas.drawRoundRect(rect, barRad, barRad, fill);
        }
    }

    private static final class SurfaceDrawable extends Drawable {
        private final float density, radiusDp;
        private final int fillColor, borderColor, topLineColor, leftAccentColor;
        private final State constantState;
        private final Paint fill = createFillPaint();
        private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private int alpha = 0xff;

        SurfaceDrawable(float density, int fillColor, int borderColor, float radiusDp,
                        int topLineColor, int leftAccentColor) {
            this.density = density > 0f ? density : 1f;
            this.fillColor = fillColor;
            this.borderColor = borderColor;
            this.radiusDp = Math.max(0f, radiusDp);
            this.topLineColor = topLineColor;
            this.leftAccentColor = leftAccentColor;
            this.constantState = new State(
                    this.density, fillColor, borderColor, this.radiusDp, topLineColor, leftAccentColor);
            stroke.setStyle(Paint.Style.STROKE);
            line.setStyle(Paint.Style.STROKE);
        }

        @Override public void draw(Canvas canvas) {
            drawSurface(canvas, getBounds(), density, radiusDp, fillColor, borderColor,
                    topLineColor, leftAccentColor, alpha, fill, stroke, line, rect);
        }

        @Override public void setAlpha(int alpha) {
            int clamped = Math.max(0, Math.min(255, alpha));
            if (this.alpha != clamped) {
                this.alpha = clamped;
                invalidateSelf();
            }
        }

        @Override public void setColorFilter(ColorFilter cf) {
            fill.setColorFilter(cf);
            stroke.setColorFilter(cf);
            line.setColorFilter(cf);
            invalidateSelf();
        }

        @Override public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }

        @Override public ConstantState getConstantState() {
            return constantState;
        }

        private static final class State extends ConstantState {
            private final float density, radiusDp;
            private final int fillColor, borderColor, topLineColor, leftAccentColor;

            State(float density, int fillColor, int borderColor, float radiusDp,
                  int topLineColor, int leftAccentColor) {
                this.density = density;
                this.fillColor = fillColor;
                this.borderColor = borderColor;
                this.radiusDp = radiusDp;
                this.topLineColor = topLineColor;
                this.leftAccentColor = leftAccentColor;
            }

            @Override public Drawable newDrawable() {
                return new SurfaceDrawable(density, fillColor, borderColor, radiusDp, topLineColor, leftAccentColor);
            }

            @Override public Drawable newDrawable(Resources res) {
                return newDrawable();
            }

            @Override public int getChangingConfigurations() {
                return 0;
            }
        }
    }

    private static final class IconSurfaceDrawable extends Drawable {
        private final float density, radiusDp;
        private final int fillColor, borderColor, topLineColor, iconId, iconPx, iconColor;
        private final State constantState;
        private final Paint fill = createFillPaint();
        private final Paint borderStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint glyphStroke = createStrokePaint();
        private final Path path = new Path();
        private final RectF oval = new RectF();
        private final RectF rect = new RectF();
        private int alpha = 0xff;

        IconSurfaceDrawable(float density, int fillColor, int borderColor, float radiusDp,
                            int topLineColor, int iconId, int iconPx, int iconColor) {
            this.density = density > 0f ? density : 1f;
            this.fillColor = fillColor;
            this.borderColor = borderColor;
            this.radiusDp = Math.max(0f, radiusDp);
            this.topLineColor = topLineColor;
            this.iconId = iconId;
            this.iconPx = Math.max(1, iconPx);
            this.iconColor = iconColor;
            this.constantState = new State(
                    this.density, fillColor, borderColor, this.radiusDp, topLineColor, iconId, this.iconPx, iconColor);
            borderStroke.setStyle(Paint.Style.STROKE);
            line.setStyle(Paint.Style.STROKE);
        }

        @Override public void draw(Canvas canvas) {
            Rect b = getBounds();
            if (b.width() <= 0 || b.height() <= 0) return;
            drawSurface(canvas, b, density, radiusDp, fillColor, borderColor,
                    topLineColor, DanpungColors.CLEAR, alpha, fill, borderStroke, line, rect);
            float side = Math.min(iconPx, Math.min(b.width(), b.height()));
            float ox = b.left + (b.width() - side) * 0.5f;
            float oy = b.top + (b.height() - side) * 0.5f;
            drawGlyph(canvas, iconId, ox, oy, side, applyAlpha(iconColor, alpha),
                    glyphStroke, fill, path, oval);
        }

        @Override public void setAlpha(int alpha) {
            int clamped = Math.max(0, Math.min(255, alpha));
            if (this.alpha != clamped) {
                this.alpha = clamped;
                invalidateSelf();
            }
        }

        @Override public void setColorFilter(ColorFilter cf) {
            fill.setColorFilter(cf);
            borderStroke.setColorFilter(cf);
            line.setColorFilter(cf);
            glyphStroke.setColorFilter(cf);
            invalidateSelf();
        }

        @Override public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }

        @Override public ConstantState getConstantState() {
            return constantState;
        }

        private static final class State extends ConstantState {
            private final float density, radiusDp;
            private final int fillColor, borderColor, topLineColor, iconId, iconPx, iconColor;

            State(float density, int fillColor, int borderColor, float radiusDp,
                  int topLineColor, int iconId, int iconPx, int iconColor) {
                this.density = density;
                this.fillColor = fillColor;
                this.borderColor = borderColor;
                this.radiusDp = radiusDp;
                this.topLineColor = topLineColor;
                this.iconId = iconId;
                this.iconPx = iconPx;
                this.iconColor = iconColor;
            }

            @Override public Drawable newDrawable() {
                return new IconSurfaceDrawable(
                        density, fillColor, borderColor, radiusDp, topLineColor, iconId, iconPx, iconColor);
            }

            @Override public Drawable newDrawable(Resources res) {
                return newDrawable();
            }

            @Override public int getChangingConfigurations() {
                return 0;
            }
        }
    }
}
