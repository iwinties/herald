package co.tbrkr.herald;

import android.content.ComponentName;
import android.content.Context;
import android.service.notification.NotificationListenerService;

/**
 * Sideload-only NotificationListenerService used solely to authorize
 * MediaSessionManager.getActiveSessions. Personal notifications are never read,
 * stored, or sent off the device.
 */
public final class TvStateNotificationListener extends NotificationListenerService {
    private static volatile boolean connected;
    private static volatile Runnable onChange;

    static void setOnChange(Runnable r) {
        onChange = r;
    }

    private static void notifyChange() {
        Runnable r = onChange;
        if (r != null) {
            try {
                r.run();
            } catch (RuntimeException ignored) {
                // Listener callback errors must not disrupt system binding.
            }
        }
    }

    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
        connected = true;
        notifyChange();
    }

    @Override
    public void onListenerDisconnected() {
        connected = false;
        notifyChange();
        super.onListenerDisconnected();
    }

    static boolean isConnected() {
        return connected;
    }

    static ComponentName component(Context c) {
        return new ComponentName(c, TvStateNotificationListener.class);
    }
}
