package co.tbrkr.herald;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import android.view.WindowManager;

/**
 * Turns the screen on for a card or a Home Assistant request, draws nothing and closes itself. Android has no other
 * way for an app without system rights. The overlay permission lets it start from the background.
 */
public final class WakeActivity extends Activity {
    private static final long LIMIT_MS = 5000;
    private final Handler main = new Handler(Looper.getMainLooper());
    private long started;

    static boolean start(Context context) {
        try {
            context.startActivity(new Intent(context, WakeActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION
                            | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS));
            return true;
        } catch (RuntimeException refused) {
            Log.w("Herald", "wake refused", refused);
            return false;
        }
    }

    // The manifest asks for the same. Android 8.0 has only these flags, and Android 9 ignores setTurnScreenOn() from here.
    @SuppressWarnings("deprecation")
    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                | WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
        started = SystemClock.uptimeMillis();
        main.post(watch);
    }

    private final Runnable watch = new Runnable() {
        @Override public void run() {
            PowerManager power = getSystemService(PowerManager.class);
            if (power != null && power.isInteractive() || SystemClock.uptimeMillis() - started >= LIMIT_MS) finish();
            else main.postDelayed(this, 100);
        }
    };

    @Override public void finish() {
        main.removeCallbacks(watch);
        super.finish();
        overridePendingTransition(0, 0);
    }

    @Override protected void onDestroy() {
        main.removeCallbacks(watch);
        super.onDestroy();
    }
}
