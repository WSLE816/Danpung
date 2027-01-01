package android.view;

import android.content.res.Resources;
import java.util.ArrayList;
import java.util.List;

/** Minimal host-test stand-in for android.view.View. Test only. */
public class View {
    public interface OnLayoutChangeListener {
        void onLayoutChange(View v, int left, int top, int right, int bottom,
                            int oldLeft, int oldTop, int oldRight, int oldBottom);
    }

    private ViewGroup.LayoutParams layoutParams;
    private ViewParent parent;
    private Resources resources;
    private int width, height;
    private int screenX, screenY;
    private final List<OnLayoutChangeListener> layoutListeners = new ArrayList<OnLayoutChangeListener>();
    private final List<Runnable> pending = new ArrayList<Runnable>();
    public int setLayoutParamsCalls;

    public boolean post(Runnable action) {
        pending.add(action);
        return true;
    }

    public boolean postDelayed(Runnable action, long delay) {
        return post(action);
    }

    public boolean removeCallbacks(Runnable action) {
        while (pending.remove(action)) { }
        return true;
    }

    public Runnable takePostedForTest() { return pending.remove(0); }

    public int drainPostedForTest() {
        List<Runnable> batch = new ArrayList<Runnable>(pending);
        pending.clear();
        for (Runnable action : batch) action.run();
        return batch.size();
    }

    public ViewGroup.LayoutParams getLayoutParams() {
        return layoutParams;
    }

    public void setLayoutParams(ViewGroup.LayoutParams params) {
        this.layoutParams = params;
        this.setLayoutParamsCalls++;
    }

    public int getWidth() {
        return width;
    }

    public int getHeight() {
        return height;
    }

    public ViewParent getParent() {
        return parent;
    }

    public void getLocationOnScreen(int[] outLocation) {
        if (outLocation != null && outLocation.length >= 2) {
            outLocation[0] = screenX;
            outLocation[1] = screenY;
        }
    }

    public Resources getResources() {
        return resources;
    }

    public void addOnLayoutChangeListener(OnLayoutChangeListener listener) {
        if (listener != null && !layoutListeners.contains(listener)) {
            layoutListeners.add(listener);
        }
    }

    public void removeOnLayoutChangeListener(OnLayoutChangeListener listener) {
        layoutListeners.remove(listener);
    }

    /** Test helper: the laid-out size a real View would report after layout. */
    public void setSizeForTest(int w, int h) {
        int oldW = this.width, oldH = this.height;
        this.width = w;
        this.height = h;
        for (int i = 0; i < layoutListeners.size(); i++) {
            layoutListeners.get(i).onLayoutChange(this, screenX, screenY, screenX + w, screenY + h,
                    screenX, screenY, screenX + oldW, screenY + oldH);
        }
    }

    /** Test helper: screen coordinates returned by getLocationOnScreen. */
    public void setLocationOnScreenForTest(int x, int y) {
        this.screenX = x;
        this.screenY = y;
    }

    /** Test helper: attach parent ViewParent. */
    public void setParentForTest(ViewParent parent) {
        this.parent = parent;
    }

    /** Test helper: attach Resources with DisplayMetrics. */
    public void setResourcesForTest(Resources resources) {
        this.resources = resources;
    }

    /** Test helper: number of registered OnLayoutChangeListeners. */
    public int layoutListenerCountForTest() {
        return layoutListeners.size();
    }
}
