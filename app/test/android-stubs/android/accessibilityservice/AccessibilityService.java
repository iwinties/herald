package android.accessibilityservice;

import android.content.Context;
import android.content.Intent;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import java.util.ArrayList;
import java.util.List;

/** Records global actions; the test plays Android's part through the *ForTest hooks. */
public abstract class AccessibilityService extends Context {
    public static final int GLOBAL_ACTION_BACK = 1;
    public static final int GLOBAL_ACTION_HOME = 2;
    public static final int GLOBAL_ACTION_DPAD_CENTER = 20;

    /** Test hook: every performGlobalAction, in order. */
    public final List<Integer> globalActionsForTest = new ArrayList<>();
    private final List<AccessibilityNodeInfo.AccessibilityAction> systemActions = new ArrayList<>();
    private AccessibilityServiceInfo info = new AccessibilityServiceInfo();

    public abstract void onAccessibilityEvent(AccessibilityEvent event);

    public abstract void onInterrupt();

    protected void onServiceConnected() {}

    public void onSystemActionsChanged() {}

    public boolean onUnbind(Intent intent) { return false; }

    public void onDestroy() {}

    protected boolean onKeyEvent(KeyEvent event) { return false; }

    public final AccessibilityServiceInfo getServiceInfo() { return info; }

    public final void setServiceInfo(AccessibilityServiceInfo value) { info = value; }

    public final boolean performGlobalAction(int action) {
        globalActionsForTest.add(action);
        return true;
    }

    public final List<AccessibilityNodeInfo.AccessibilityAction> getSystemActions() { return systemActions; }

    /** Test hook: Android bound the service. */
    public final void connectForTest() { onServiceConnected(); }

    /** Test hook: Android offers a key to the filter. */
    public final boolean keyForTest(KeyEvent event) { return onKeyEvent(event); }

    /** Test hook: whether the service asks Android for key events now. */
    public final boolean filteringForTest() {
        return (info.flags & AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS) != 0;
    }
}
