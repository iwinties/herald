package android.content.pm;

import java.util.HashMap;
import java.util.Map;

/** Installed packages and their UIDs come from the test; installed apps share one signing key unless told otherwise. */
public class PackageManager {
    public static final int SIGNATURE_MATCH = 0;
    public static final int SIGNATURE_NO_MATCH = -3;
    public static final int PERMISSION_GRANTED = 0;

    /** Test hook: package name to UID. */
    public static final Map<String, Integer> UIDS = new HashMap<>();
    /** Test hook: false makes every signature check fail. */
    public static volatile boolean sameSignerForTest = true;

    public static class NameNotFoundException extends Exception {
        public NameNotFoundException(String name) { super(name); }
    }

    public Object getPackageInfo(String packageName, int flags) throws NameNotFoundException {
        synchronized (UIDS) { if (!UIDS.containsKey(packageName)) throw new NameNotFoundException(packageName); }
        return packageName;
    }

    public int getPackageUid(String packageName, int flags) throws NameNotFoundException {
        synchronized (UIDS) {
            Integer uid = UIDS.get(packageName);
            if (uid == null) throw new NameNotFoundException(packageName);
            return uid;
        }
    }

    public int checkSignatures(String first, String second) {
        synchronized (UIDS) {
            return sameSignerForTest && UIDS.containsKey(first) && UIDS.containsKey(second) ? SIGNATURE_MATCH : SIGNATURE_NO_MATCH;
        }
    }

    public int checkSignatures(int first, int second) {
        synchronized (UIDS) {
            return sameSignerForTest && UIDS.containsValue(first) && UIDS.containsValue(second) ? SIGNATURE_MATCH : SIGNATURE_NO_MATCH;
        }
    }
}
