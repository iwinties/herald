package android.content;

public class Intent {
    public static final String ACTION_MY_PACKAGE_REPLACED = "android.intent.action.MY_PACKAGE_REPLACED";
    private String action, pkg;
    private ComponentName component;

    public Intent() {}

    public Intent(String action) { this.action = action; }

    public Intent setComponent(ComponentName component) {
        this.component = component;
        return this;
    }

    public Intent setPackage(String pkg) {
        this.pkg = pkg;
        return this;
    }

    public String getAction() { return action; }

    public ComponentName getComponent() { return component; }
}
