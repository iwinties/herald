package android.view.accessibility;

public class AccessibilityNodeInfo {
    public static final class AccessibilityAction {
        private final int id;

        public AccessibilityAction(int id, CharSequence label) { this.id = id; }

        public int getId() { return id; }
    }
}
