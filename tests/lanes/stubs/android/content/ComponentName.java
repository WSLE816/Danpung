package android.content;

/** Host-test stand-in (class name only). Test only. */
public class ComponentName {
    private final String pkg, cls;

    public ComponentName(String pkg, String cls) { this.pkg = pkg; this.cls = cls; }

    public String getPackageName() { return pkg; }

    public String getClassName() { return cls; }
}
