package co.tbrkr.herald;

import android.app.Service;
import android.content.Intent;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Messenger;

/**
 * The bound Messenger the Herald Remote Keys add-on connects to. Android lets only apps holding
 * the signature permission REMOTE_BRIDGE bind; RemoteBridgeHost also checks every message's UID.
 * Messages run on a dedicated thread, never the main one. Binding never starts HeraldService.
 * PLAN-20261215-remote-keys-addon T03.
 */
public final class RemoteBridgeService extends Service {
    private HandlerThread thread;
    private Messenger messenger;

    @Override public void onCreate() {
        super.onCreate();
        thread = new HandlerThread("herald-remote-bridge");
        thread.start();
        RemoteBridgeHost.bridgeLooper(thread.getLooper());
        Handler handler = new Handler(thread.getLooper(), msg -> {
            RemoteBridgeHost.handleIncoming(getApplicationContext(), msg);
            return true;
        });
        messenger = new Messenger(handler);
    }

    @Override public IBinder onBind(Intent intent) { return messenger.getBinder(); }

    @Override public boolean onUnbind(Intent intent) {
        RemoteBridgeHost.onServiceUnbound();
        return false;
    }

    @Override public void onDestroy() {
        RemoteBridgeHost.onServiceUnbound();
        RemoteBridgeHost.bridgeLooper(null);
        thread.quitSafely();
        super.onDestroy();
    }
}
