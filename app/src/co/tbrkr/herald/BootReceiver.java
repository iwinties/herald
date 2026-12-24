package co.tbrkr.herald;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;
import android.os.UserManager;

/** Starts the Herald service after boot. PLAN-20261125-herald-v1. */
public class BootReceiver extends BroadcastReceiver {
    private static final long UNLOCK_WAIT_MS = 8000;

    @Override public void onReceive(Context c, Intent i) {
        if (Intent.ACTION_LOCKED_BOOT_COMPLETED.equals(i.getAction())) {
            startWhenUnlocked(c);
            return;
        }
        if (!Intent.ACTION_BOOT_COMPLETED.equals(i.getAction())
                && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(i.getAction())) return;
        if (HeraldService.receiving(c))
            HeraldService.tryStart(c, Intent.ACTION_MY_PACKAGE_REPLACED.equals(i.getAction()) ? "update" : "boot");
    }

    /** Android sends BOOT_COMPLETED minutes after this on some TVs. Settings and pairings stay unreadable until the unlock. */
    private void startWhenUnlocked(Context c) {
        UserManager users = c.getSystemService(UserManager.class);
        if (users == null) return;
        PendingResult result = goAsync();
        new Thread(() -> {
            try {
                long until = SystemClock.elapsedRealtime() + UNLOCK_WAIT_MS;
                while (!users.isUserUnlocked() && SystemClock.elapsedRealtime() < until) SystemClock.sleep(250);
                if (users.isUserUnlocked() && HeraldService.receiving(c)) HeraldService.tryStart(c, "boot");
            } finally {
                result.finish();
            }
        }, "boot-unlock").start();
    }
}
