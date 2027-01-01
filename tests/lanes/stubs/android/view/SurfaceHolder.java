// SPDX-License-Identifier: GPL-3.0-or-later
package android.view;

/** Buffer sizing API, separate from the physical View on the host. */
public interface SurfaceHolder {
    android.graphics.Rect getSurfaceFrame();
    void setFixedSize(int width, int height);
    void setSizeFromLayout();
}
