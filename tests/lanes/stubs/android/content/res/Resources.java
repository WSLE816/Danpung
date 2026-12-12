package android.content.res;

import android.util.DisplayMetrics;

/** Minimal host-test stand-in for android.content.res.Resources. Test only. */
public class Resources {
    private final DisplayMetrics metrics = new DisplayMetrics();

    public DisplayMetrics getDisplayMetrics() {
        return metrics;
    }
}
