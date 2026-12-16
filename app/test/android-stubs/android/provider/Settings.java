package android.provider;

import android.content.ContentResolver;
import java.util.HashMap;
import java.util.Map;

public final class Settings {
    public static final String ACTION_ACCESSIBILITY_SETTINGS = "android.settings.ACCESSIBILITY_SETTINGS";

    private Settings() {}

    public static final class Secure {
        public static final String ENABLED_ACCESSIBILITY_SERVICES = "enabled_accessibility_services";
        /** Test hook: the secure settings table. */
        public static final Map<String, String> VALUES = new HashMap<>();

        private Secure() {}

        public static String getString(ContentResolver resolver, String name) { return VALUES.get(name); }
    }
}
