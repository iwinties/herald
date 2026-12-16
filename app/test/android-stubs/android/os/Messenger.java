package android.os;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Sending only records the message (SENT); the test delivers it: to the Handler of a local
 * Messenger, or to the other app's entry point for a Messenger made from a remote binder.
 */
public final class Messenger {
    /** One recorded send. */
    public static final class Sent {
        public final Messenger to;
        public final Message msg;

        Sent(Messenger to, Message msg) {
            this.to = to;
            this.msg = msg;
        }
    }

    /** Test hook: every message sent through any Messenger, in order. */
    public static final List<Sent> SENT = new CopyOnWriteArrayList<>();
    private final Handler handler;
    private final IBinder binder;

    public Messenger(Handler target) {
        handler = target;
        binder = new Binder();
    }

    public Messenger(IBinder target) {
        handler = null;
        binder = target;
    }

    public IBinder getBinder() { return binder; }

    public void send(Message message) throws RemoteException {
        if (binder instanceof Binder && !((Binder) binder).isAliveForTest()) throw new RemoteException();
        SENT.add(new Sent(this, message));
    }

    /** Test hook: the Handler a local Messenger delivers to; null for one made from a remote binder. */
    public Handler handlerForTest() { return handler; }
}
