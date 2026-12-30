package android.content;

public class Intent {
    private ComponentName component;

    public Intent setComponent(ComponentName component) {
        this.component = component;
        return this;
    }

    public ComponentName getComponent() { return component; }
}
