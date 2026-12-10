package co.tbrkr.herald;

import android.app.Activity;
import android.content.Context;
import java.util.List;

/**
 * Contract between shared Herald code and the Play-only billing implementation.
 *
 * <p>{@link #start(Context, Listener)} connects to Google Play and calls either
 * {@link Listener#onReady(String)} or {@link Listener#onUnavailable(int)} once.
 * {@link Listener#onOwned(List, boolean)} reports only {@link #PRODUCT_ID} purchases, with
 * {@link Owned#pending} true for {@code PENDING} purchases. {@link #buy(Activity)} returns false
 * when product details are not loaded. Every {@link Listener} callback runs on the main thread.
 */
public interface PlayStore {
    String PRODUCT_ID = "herald_pro";
    String IMPL_CLASS = "co.tbrkr.herald.play.PlayBilling";

    public static final class Owned {
        public final String purchaseToken;
        public final boolean pending;
        public final boolean acknowledged;

        public Owned(String purchaseToken, boolean pending, boolean acknowledged) {
            this.purchaseToken = purchaseToken;
            this.pending = pending;
            this.acknowledged = acknowledged;
        }
    }

    interface Listener {
        void onReady(String formattedPrice);
        void onUnavailable(int responseCode);
        void onOwned(List<Owned> owned, boolean fromPurchaseFlow);
        void onCanceled();
        void onError(int responseCode);
    }

    void start(Context context, Listener listener);

    boolean buy(Activity activity);

    void queryOwned();

    void acknowledge(String purchaseToken);

    void stop();

    static PlayStore load() {
        if (!Entitlements.isPlayBuild()) return null;
        try {
            return (PlayStore) Class.forName(IMPL_CLASS).getDeclaredConstructor().newInstance();
        } catch (ReflectiveOperationException | LinkageError ignored) {
            return null;
        }
    }
}
