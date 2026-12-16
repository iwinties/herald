package android.os;

import java.util.ArrayList;
import java.util.List;

/** A binder the test can kill; it remembers who linked to its death. */
public class Binder implements IBinder {
    private final List<DeathRecipient> recipients = new ArrayList<>();
    private boolean alive = true;

    @Override public synchronized void linkToDeath(DeathRecipient recipient, int flags) throws RemoteException {
        if (!alive) throw new RemoteException();
        recipients.add(recipient);
    }

    @Override public synchronized boolean unlinkToDeath(DeathRecipient recipient, int flags) {
        return recipients.remove(recipient);
    }

    /** Test hook. */
    public synchronized boolean isAliveForTest() { return alive; }

    /** Test hook: how many death recipients are still linked. */
    public synchronized int linkedForTest() { return recipients.size(); }

    /** Test hook: the peer process died. */
    public void killForTest() {
        List<DeathRecipient> notify;
        synchronized (this) {
            alive = false;
            notify = new ArrayList<>(recipients);
            recipients.clear();
        }
        for (DeathRecipient r : notify) r.binderDied();
    }
}
