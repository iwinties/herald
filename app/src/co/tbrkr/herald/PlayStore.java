package co.tbrkr.herald;

import android.app.Activity;
import android.content.Context;
import java.util.List;

/**
 * Contract between shared Herald code and the Play-only billing implementation.
 *
 * <p>{@link #start(Context, Listener)} connects to Google Play and calls either
 * {@link Listener#onReady(String, String)} or {@link Listener#onUnavailable(int)} once.
 * A price is null when Google Play does not offer that product, for example before it is active.
 * {@link Listener#onOwned(List, boolean)} reports only purchases of the two products, with
 * {@link Owned#pending} true for {@code PENDING} purchases. {@link #buy(Activity, String)} returns
 * false when the details of that product are not loaded. Every {@link Listener} callback runs on the main thread.
 */
public interface PlayStore {
    String PRODUCT_ID = PlayVerify.PRO;
    /** Same TV license as {@link #PRODUCT_ID} at a higher price. */
    String SUPPORTER_ID = PlayVerify.SUPPORTER;
    String IMPL_CLASS = "co.tbrkr.herald.play.PlayBilling";

    public static final class Owned {
        public final String productId;
        public final String purchaseToken;
        public final boolean pending;
        public final boolean acknowledged;

        public Owned(String productId, String purchaseToken, boolean pending, boolean acknowledged) {
            this.productId = productId;
            this.purchaseToken = purchaseToken;
            this.pending = pending;
            this.acknowledged = acknowledged;
        }
    }

    interface Listener {
        void onReady(String proPrice, String supporterPrice);
        void onUnavailable(int responseCode);
        void onOwned(List<Owned> owned, boolean fromPurchaseFlow);
        void onCanceled();
        void onError(int responseCode);
    }

    void start(Context context, Listener listener);

    boolean buy(Activity activity, String productId);

    void queryOwned();

    void acknowledge(String purchaseToken);

    void stop();

    static String soldProduct(List<String> products) {
        return PlayVerify.soldProduct(products);
    }

    static PlayStore load() {
        if (!Entitlements.isPlayBuild()) return null;
        try {
            return (PlayStore) Class.forName(IMPL_CLASS).getDeclaredConstructor().newInstance();
        } catch (ReflectiveOperationException | LinkageError ignored) {
            return null;
        }
    }
}
