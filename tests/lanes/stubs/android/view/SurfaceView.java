// SPDX-License-Identifier: GPL-3.0-or-later
package android.view;

public class SurfaceView extends View {
    public int fixedWidth, fixedHeight, requests, resets;
    public boolean reject;
    public final android.graphics.Rect frame = new android.graphics.Rect();
    private final SurfaceHolder holder = new SurfaceHolder() {
        @Override public android.graphics.Rect getSurfaceFrame() { return frame; }
        @Override public void setFixedSize(int w, int h) {
            if (reject) throw new IllegalStateException("holder detached");
            fixedWidth = w;
            fixedHeight = h;
            requests++;
        }
        @Override public void setSizeFromLayout() {
            fixedWidth = fixedHeight = 0;
            resets++;
        }
    };
    public SurfaceHolder getHolder() { return holder; }
}
