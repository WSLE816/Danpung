package android.view;

/** Minimal host-test stand-in for android.view.ViewGroup. Test only. */
public class ViewGroup extends View implements ViewParent {
    private final java.util.List<View> children = new java.util.ArrayList<View>();
    public void addView(View child) { children.add(child); child.setParentForTest(this); }
    public int getChildCount() { return children.size(); }
    public View getChildAt(int index) { return children.get(index); }

    public static class MarginLayoutParams extends LayoutParams {
        public int leftMargin, rightMargin;
        private int start = -1;
        public MarginLayoutParams(int width, int height) { super(width, height); }
        public int getMarginStart() { return start < 0 ? leftMargin : start; }
        public void setMarginStart(int value) { start = value; }
    }

    public static class LayoutParams {
        public static final int MATCH_PARENT = -1;
        public static final int WRAP_CONTENT = -2;
        public int width;
        public int height;

        public LayoutParams(int width, int height) {
            this.width = width;
            this.height = height;
        }
    }
}
