package android.view;

/** Minimal host-test stand-in for android.view.MotionEvent. Test only. */
public final class MotionEvent {
    public static final int ACTION_DOWN = 0;
    public static final int ACTION_UP = 1;
    public static final int ACTION_MOVE = 2;

    public static final class PointerProperties {
        public int id;
        public int toolType;
    }

    public static final class PointerCoords {
        public float x;
        public float y;
        public float pressure;
        public float size;
        public float touchMajor;
        public float touchMinor;
        public float toolMajor;
        public float toolMinor;
        public float orientation;
    }

    private final long downTime, eventTime;
    private final int action, metaState, buttonState, deviceId, edgeFlags, source, flags;
    private final float xPrecision, yPrecision;
    private final PointerProperties[] props;
    private final PointerCoords[] coords;

    private MotionEvent(long downTime, long eventTime, int action, int pointerCount,
            PointerProperties[] props, PointerCoords[] coords, int metaState, int buttonState,
            float xPrecision, float yPrecision, int deviceId, int edgeFlags, int source, int flags) {
        this.downTime = downTime;
        this.eventTime = eventTime;
        this.action = action;
        this.metaState = metaState;
        this.buttonState = buttonState;
        this.xPrecision = xPrecision;
        this.yPrecision = yPrecision;
        this.deviceId = deviceId;
        this.edgeFlags = edgeFlags;
        this.source = source;
        this.flags = flags;
        this.props = new PointerProperties[pointerCount];
        this.coords = new PointerCoords[pointerCount];
        for (int i = 0; i < pointerCount; i++) {
            PointerProperties pp = new PointerProperties();
            pp.id = props[i].id;
            pp.toolType = props[i].toolType;
            this.props[i] = pp;
            PointerCoords pc = new PointerCoords();
            pc.x = coords[i].x;
            pc.y = coords[i].y;
            pc.pressure = coords[i].pressure;
            pc.size = coords[i].size;
            pc.touchMajor = coords[i].touchMajor;
            pc.touchMinor = coords[i].touchMinor;
            pc.toolMajor = coords[i].toolMajor;
            pc.toolMinor = coords[i].toolMinor;
            pc.orientation = coords[i].orientation;
            this.coords[i] = pc;
        }
    }

    public static MotionEvent obtain(long downTime, long eventTime, int action, int pointerCount,
            PointerProperties[] pointerProperties, PointerCoords[] pointerCoords,
            int metaState, int buttonState, float xPrecision, float yPrecision,
            int deviceId, int edgeFlags, int source, int flags) {
        return new MotionEvent(downTime, eventTime, action, pointerCount, pointerProperties, pointerCoords,
                metaState, buttonState, xPrecision, yPrecision, deviceId, edgeFlags, source, flags);
    }

    public int getPointerCount() { return props.length; }

    public void getPointerProperties(int index, PointerProperties out) {
        out.id = props[index].id;
        out.toolType = props[index].toolType;
    }

    public static Runnable readingForTest;
    public void getPointerCoords(int index, PointerCoords out) {
        Runnable event = readingForTest;
        readingForTest = null;
        if (event != null) event.run();
        PointerCoords src = coords[index];
        out.x = src.x;
        out.y = src.y;
        out.pressure = src.pressure;
        out.size = src.size;
        out.touchMajor = src.touchMajor;
        out.touchMinor = src.touchMinor;
        out.toolMajor = src.toolMajor;
        out.toolMinor = src.toolMinor;
        out.orientation = src.orientation;
    }

    public long getDownTime() { return downTime; }
    public long getEventTime() { return eventTime; }
    public int getAction() { return action; }
    public int getMetaState() { return metaState; }
    public int getButtonState() { return buttonState; }
    public float getXPrecision() { return xPrecision; }
    public float getYPrecision() { return yPrecision; }
    public int getDeviceId() { return deviceId; }
    public int getEdgeFlags() { return edgeFlags; }
    public int getSource() { return source; }
    public int getFlags() { return flags; }
}
