// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.manager;

import android.content.res.Resources;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;

/**
 * A phone-style switch: a rounded track and a round thumb, two GradientDrawables (API 1), drawn side by side. It only
 * shows a state: the row it sits on sends the change, and the state comes back from control.sh's next ui-state.
 * Unknown (before the first valid ui-state) puts the thumb in the middle of a grey track.
 */
final class SwitchDrawable extends Drawable {
    static final int UNKNOWN = -1, OFF = 0, ON = 1;
    private static final int TRACK_ON_RIM = 0x28ffffff;
    private static final int THUMB_ON = 0xffffffff, THUMB_OFF = 0xffd8ccc4, THUMB_UNKNOWN = 0xff8c7a6f;
    private static final int THUMB_RING = 0x30000000;
    private final GradientDrawable track = new GradientDrawable();
    private final GradientDrawable thumb = new GradientDrawable();
    private final int width, height, inset;
    private final int offBorderPx;
    private int state = UNKNOWN;
    private boolean dim;

    SwitchDrawable(int width, int height, int inset) {
        this.width = width;
        this.height = height;
        this.inset = inset;
        this.offBorderPx = Math.max(1, Math.round(height / 24f));
        track.setShape(GradientDrawable.RECTANGLE);
        track.setCornerRadius(height / 2f);
        thumb.setShape(GradientDrawable.OVAL);
        thumb.setStroke(1, THUMB_RING);
        paint();
    }

    /** UNKNOWN, OFF or ON, and whether the row takes presses now. */
    void show(int state, boolean enabled) {
        if (this.state == state && dim == !enabled) return;
        this.state = state;
        dim = !enabled;
        paint();
        invalidateSelf();
    }

    int state() {
        return state;
    }

    private void paint() {
        track.setColor(state == ON ? DanpungColors.MAPLE : state == OFF
                ? (DanpungColors.light ? 0xff9b9b94 : DanpungColors.WELL)
                : (DanpungColors.light ? 0xffd2d2cd : 0xff281f1a));
        if (state == ON) {
            track.setStroke(1, TRACK_ON_RIM);
        } else if (state == OFF) {
            track.setStroke(offBorderPx, DanpungColors.RULE);
        } else {
            track.setStroke(1, DanpungColors.RULE);
        }
        thumb.setColor(state == ON ? THUMB_ON : state == OFF ? (DanpungColors.light ? THUMB_ON : THUMB_OFF) : THUMB_UNKNOWN);
        int alpha = dim ? 0x78 : 0xff;
        track.setAlpha(alpha);
        thumb.setAlpha(alpha);
    }

    @Override public void draw(Canvas canvas) {
        Rect b = getBounds();
        track.setBounds(b);
        track.draw(canvas);
        int size = b.height() - 2 * inset;
        int travel = b.width() - 2 * inset - size;
        int left = b.left + inset + (state == ON ? travel : state == OFF ? 0 : travel / 2);
        thumb.setBounds(left, b.top + inset, left + size, b.top + inset + size);
        thumb.draw(canvas);
    }

    @Override public int getIntrinsicWidth() {
        return width;
    }

    @Override public int getIntrinsicHeight() {
        return height;
    }

    @Override public void setAlpha(int alpha) {
    }

    @Override public void setColorFilter(ColorFilter filter) {
    }

    @Override public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }

    @Override public ConstantState getConstantState() {
        return new State(width, height, inset, state, dim);
    }

    private static final class State extends ConstantState {
        private final int width, height, inset, state;
        private final boolean dim;

        State(int width, int height, int inset, int state, boolean dim) {
            this.width = width;
            this.height = height;
            this.inset = inset;
            this.state = state;
            this.dim = dim;
        }

        @Override public Drawable newDrawable() {
            SwitchDrawable copy = new SwitchDrawable(width, height, inset);
            copy.show(state, !dim);
            return copy;
        }

        @Override public Drawable newDrawable(Resources res) {
            return newDrawable();
        }

        @Override public int getChangingConfigurations() {
            return 0;
        }
    }
}
