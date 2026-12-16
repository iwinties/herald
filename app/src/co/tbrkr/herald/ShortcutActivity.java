package co.tbrkr.herald;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

/**
 * Opens or toggles Quick Controls (the HUD), or focuses the parked camera monitor, for remote
 * mappers, static launcher shortcuts and ADB `am start`. Reads only the intent action
 * (ShortcutIntents allowlist): no extras, no permission. Never starts HeraldService: with
 * receiving off it does nothing. PLAN-20261215-remote-keys-addon T02.
 */
public final class ShortcutActivity extends Activity {
    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Intent intent = getIntent();
        ShortcutIntents.Action action = ShortcutIntents.resolve(intent == null ? null : intent.getAction());
        HeraldService service = HeraldService.instance();
        try {
            if (action == null || service == null) return;
            switch (action) {
                case OPEN_HUD:
                    if (service.canOpenHud()) service.openHud();
                    break;
                case TOGGLE_HUD:
                    service.toggleHud();
                    break;
                case FOCUS_MONITOR:
                    CardSpec parked = service.parkedMonitor();
                    if (parked != null) service.focusParkedMonitor(parked);
                    break;
                default:
                    break;
            }
        } catch (Api.Failure unavailable) {
            // Blocked (pairing, screen off, overlay denied, another card focused): nothing to show.
        } finally {
            finish();
        }
    }
}
