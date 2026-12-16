package co.tbrkr.herald.remote;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import co.tbrkr.herald.RemoteBridgeContract;

/**
 * Herald (co.tbrkr.herald) broadcasts ACTION_BRIDGE_WAKE when it starts; only apps holding the
 * signature permission REMOTE_BRIDGE can send it here. A running RemoteKeysService reconnects now
 * instead of at its next retry; an add-on Android has not bound stays dormant.
 * PLAN-20261215-remote-keys-addon T04.
 */
public final class WakeReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        String action = intent == null ? null : intent.getAction();
        if (!RemoteBridgeContract.ACTION_BRIDGE_WAKE.equals(action) && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action))
            return;
        // Receivers run on the main thread, where RemoteKeysService keeps its state.
        RemoteKeysService.requestReconnect();
    }
}
