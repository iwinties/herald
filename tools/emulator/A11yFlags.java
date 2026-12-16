// Prints every Accessibility service Android has bound, with the flags it requests right now.
// tools/emulator.sh compiles it against android.jar inside the emulator container and runs it on the
// guest with app_process as the shell user (PLAN-20261215-remote-keys-addon T07). It never ships in a
// Herald build. dumpsys accessibility shows each bound service's capabilities but not its live flags;
// AccessibilityManagerService.getEnabledAccessibilityServiceList returns the AccessibilityServiceInfo
// that setServiceInfo updates, so FLAG_REQUEST_FILTER_KEY_EVENTS here is what Android filters on.
//
// Output, one line each:
//   bound <count>
//   service <component> flags=<int> capabilities=<int> filter_key_events=<true|false>
import android.accessibilityservice.AccessibilityServiceInfo;
import android.os.IBinder;
import java.lang.reflect.Method;
import java.util.List;

public final class A11yFlags {
    public static void main(String[] args) throws Exception {
        IBinder binder = (IBinder) Class.forName("android.os.ServiceManager")
                .getMethod("getService", String.class).invoke(null, "accessibility");
        Object manager = Class.forName("android.view.accessibility.IAccessibilityManager$Stub")
                .getMethod("asInterface", IBinder.class).invoke(null, binder);
        Method list = manager.getClass().getMethod("getEnabledAccessibilityServiceList", int.class, int.class);
        Object result = list.invoke(manager, AccessibilityServiceInfo.FEEDBACK_ALL_MASK, 0);
        if (!(result instanceof List)) result = result.getClass().getMethod("getList").invoke(result);
        List<?> services = (List<?>) result;
        System.out.println("bound " + services.size());
        for (Object item : services) {
            AccessibilityServiceInfo info = (AccessibilityServiceInfo) item;
            boolean filter = (info.flags & AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS) != 0;
            System.out.println("service " + info.getId() + " flags=" + info.flags + " capabilities="
                    + info.getCapabilities() + " filter_key_events=" + filter);
        }
    }
}
