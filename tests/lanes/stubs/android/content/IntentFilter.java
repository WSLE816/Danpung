package android.content;

/** Host-test stand-in. Test only. */
public class IntentFilter {
    public final String action;

    public IntentFilter(String action) {
        this.action = action;
        addAction(action);
    }

    private final java.util.Set<String> actions = new java.util.HashSet<String>();
    public void addAction(String name) { actions.add(name); }
    public boolean hasAction(String name) { return actions.contains(name); }
}
