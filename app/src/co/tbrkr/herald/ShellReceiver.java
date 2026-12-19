package co.tbrkr.herald;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;

/** The manifest restricts these headless setup actions to DUMP callers. */
public final class ShellReceiver extends BroadcastReceiver {
    static final String ACTION_ENABLE_RECEIVING = "co.tbrkr.herald.action.ENABLE_RECEIVING";
    static final String ACTION_ARM_BOOTSTRAP = "co.tbrkr.herald.action.ARM_BOOTSTRAP";

    @Override @SuppressWarnings("deprecation")
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        if (ACTION_ENABLE_RECEIVING.equals(action)) {
            boolean before = HeraldService.receiving(context);
            boolean accepted = HeraldService.requestStart(context, before, "shell");
            setResultCode(accepted ? android.app.Activity.RESULT_OK : android.app.Activity.RESULT_CANCELED);
            return;
        }
        if (ACTION_ARM_BOOTSTRAP.equals(action)) {
            Bundle extras = intent.getExtras();
            String hash = intent.getStringExtra("hash");
            String nonce = intent.getStringExtra("nonce");
            String client = null;
            if (extras != null && extras.containsKey("client")) {
                Object rawClient = extras.get("client");
                if (!(rawClient instanceof String)) {
                    setResultCode(android.app.Activity.RESULT_CANCELED);
                    return;
                }
                client = (String) rawClient;
            }
            int ttl = 600;
            if (extras != null && extras.containsKey("ttl")) {
                Object rawTtl = extras.get("ttl");
                if (rawTtl instanceof Integer) {
                    ttl = (Integer) rawTtl;
                } else if (rawTtl instanceof Long) {
                    long v = (Long) rawTtl;
                    ttl = (v >= Integer.MIN_VALUE && v <= Integer.MAX_VALUE) ? (int) v : -1;
                } else {
                    ttl = -1;
                }
            }
            boolean armed = HeraldService.armBootstrap(context, hash, nonce, ttl, client);
            setResultCode(armed ? android.app.Activity.RESULT_OK : android.app.Activity.RESULT_CANCELED);
        }
    }
}
