package co.tbrkr.herald;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * Shared Play purchase verification, offline license activation, and background reconciliation.
 */
final class PlayActivation {
    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "herald-play");
        t.setDaemon(true);
        return t;
    });
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    static void handle(
            Context ctx,
            Entitlements ent,
            PlayStore store,
            PlayStore.Owned owned,
            Consumer<PlayVerify.Outcome> done) {
        if (owned == null) {
            post(done, PlayVerify.Outcome.UNKNOWN);
            return;
        }
        if (owned.pending) {
            post(done, PlayVerify.Outcome.PENDING);
            return;
        }
        String packageName = ctx.getPackageName();
        EXEC.execute(() -> {
            PlayVerify.Result result = ProClient.playVerify(packageName, owned.productId, owned.purchaseToken);
            PlayVerify.Outcome outcome = result.outcome;
            if (outcome == PlayVerify.Outcome.ACTIVATED) {
                try {
                    ent.activate(result.token);
                    if (!owned.acknowledged && store != null) {
                        store.acknowledge(owned.purchaseToken);
                    }
                } catch (Api.Failure e) {
                    outcome = PlayVerify.Outcome.RETRY;
                }
            }
            post(done, outcome);
        });
    }

    /** The first paid purchase, else a pending one, else null. */
    static PlayStore.Owned pick(List<PlayStore.Owned> owned) {
        PlayStore.Owned pending = null;
        if (owned != null) for (PlayStore.Owned o : owned) {
            if (o == null) continue;
            if (!o.pending) return o;
            pending = o;
        }
        return pending;
    }

    static void reconcile(Context ctx, Entitlements ent, Consumer<PlayVerify.Outcome> done, Runnable confirmedFree) {
        if (!Entitlements.isPlayBuild() || ent == null || ent.isPro() || ent.isDeactivated()) {
            return;
        }
        PlayStore store = PlayStore.load();
        if (store == null) return;
        store.start(ctx, new PlayStore.Listener() {
            @Override public void onReady(String proPrice, String supporterPrice) {
                // PlayBilling.start automatically queries owned purchases next.
            }

            @Override public void onUnavailable(int responseCode) {
                store.stop();
            }

            @Override public void onOwned(List<PlayStore.Owned> owned, boolean fromPurchaseFlow) {
                PlayStore.Owned target = pick(owned);
                if (target != null && !target.pending) {
                    handle(ctx, ent, store, target, outcome -> {
                        if (done != null) done.accept(outcome);
                        store.stop();
                    });
                } else if (target != null) {
                    if (done != null) done.accept(PlayVerify.Outcome.PENDING);
                    store.stop();
                } else {
                    if (owned != null && owned.isEmpty()) confirmedFree.run();
                    store.stop();
                }
            }

            @Override public void onCanceled() {
                store.stop();
            }

            @Override public void onError(int responseCode) {
                store.stop();
            }
        });
    }

    private static void post(Consumer<PlayVerify.Outcome> done, PlayVerify.Outcome outcome) {
        if (done == null) return;
        if (Looper.myLooper() == Looper.getMainLooper()) {
            done.accept(outcome);
        } else {
            MAIN.post(() -> done.accept(outcome));
        }
    }

    private PlayActivation() {}
}
