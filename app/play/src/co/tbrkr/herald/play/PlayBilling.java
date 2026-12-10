package co.tbrkr.herald.play;

import android.app.Activity;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import co.tbrkr.herald.PlayStore;
import com.android.billingclient.api.AcknowledgePurchaseParams;
import com.android.billingclient.api.BillingClient;
import com.android.billingclient.api.BillingClientStateListener;
import com.android.billingclient.api.BillingFlowParams;
import com.android.billingclient.api.BillingResult;
import com.android.billingclient.api.PendingPurchasesParams;
import com.android.billingclient.api.ProductDetails;
import com.android.billingclient.api.Purchase;
import com.android.billingclient.api.PurchasesUpdatedListener;
import com.android.billingclient.api.QueryProductDetailsParams;
import com.android.billingclient.api.QueryPurchasesParams;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Play-only Google Play Billing Library 9.1.0 implementation of {@link PlayStore}.
 */
public final class PlayBilling implements PlayStore, PurchasesUpdatedListener {
    private static final String TAG = "HeraldPlay";

    private final Handler main = new Handler(Looper.getMainLooper());
    private final AtomicBoolean setupReported = new AtomicBoolean(false);
    private volatile Listener listener;
    private volatile BillingClient client;
    private volatile ProductDetails productDetails;
    private volatile boolean stopped;
    private int pendingAcks;
    private boolean pendingStop;

    public PlayBilling() {}

    @Override
    public void start(Context context, Listener listener) {
        this.listener = listener;
        this.stopped = false;
        this.setupReported.set(false);

        BillingClient bc = BillingClient.newBuilder(context.getApplicationContext())
                .setListener(this)
                .enablePendingPurchases(
                        PendingPurchasesParams.newBuilder().enableOneTimeProducts().build())
                .enableAutoServiceReconnection()
                .build();
        this.client = bc;

        bc.startConnection(new BillingClientStateListener() {
            @Override
            public void onBillingSetupFinished(BillingResult result) {
                int code = result == null
                        ? BillingClient.BillingResponseCode.ERROR
                        : result.getResponseCode();
                if (!setupReported.compareAndSet(false, true)) {
                    return;
                }
                Log.i(TAG, "setup result=" + code);
                if (stopped) return;
                if (code != BillingClient.BillingResponseCode.OK) {
                    // This can run on a Play Billing background thread. stop() clears the
                    // listener, so capture it first and deliver to it on the main thread.
                    final Listener l;
                    synchronized (PlayBilling.this) {
                        if (stopped) return;
                        l = listener;
                    }
                    stop();
                    if (l != null) post(() -> l.onUnavailable(code));
                    return;
                }
                queryProductDetails();
            }

            @Override
            public void onBillingServiceDisconnected() {
                // Auto service reconnection is enabled on the BillingClient builder.
            }
        });
    }

    private void queryProductDetails() {
        BillingClient bc = this.client;
        if (bc == null || stopped) return;
        QueryProductDetailsParams.Product product = QueryProductDetailsParams.Product.newBuilder()
                .setProductId(PRODUCT_ID)
                .setProductType(BillingClient.ProductType.INAPP)
                .build();
        QueryProductDetailsParams params = QueryProductDetailsParams.newBuilder()
                .setProductList(List.of(product))
                .build();
        bc.queryProductDetailsAsync(params, (result, queryResult) -> {
            ProductDetails details = null;
            if (result != null
                    && result.getResponseCode() == BillingClient.BillingResponseCode.OK
                    && queryResult != null) {
                List<ProductDetails> list = queryResult.getProductDetailsList();
                if (list != null && !list.isEmpty()) {
                    details = list.get(0);
                }
            }
            this.productDetails = details;
            ProductDetails.OneTimePurchaseOfferDetails offer =
                    details == null ? null : details.getOneTimePurchaseOfferDetails();
            String formattedPrice = offer == null ? null : offer.getFormattedPrice();
            post(() -> {
                Listener l = this.listener;
                if (!stopped && l != null) l.onReady(formattedPrice);
            });
            queryOwned();
        });
    }

    @Override
    public boolean buy(Activity activity) {
        BillingClient bc = this.client;
        ProductDetails details = this.productDetails;
        if (bc == null || stopped || activity == null || details == null) {
            return false;
        }
        ProductDetails.OneTimePurchaseOfferDetails offer = details.getOneTimePurchaseOfferDetails();
        if (offer == null) {
            return false;
        }
        BillingFlowParams.ProductDetailsParams.Builder item =
                BillingFlowParams.ProductDetailsParams.newBuilder().setProductDetails(details);
        String offerToken = offer.getOfferToken();
        if (offerToken != null && !offerToken.isEmpty()) {
            item.setOfferToken(offerToken);
        }
        BillingFlowParams params = BillingFlowParams.newBuilder()
                .setProductDetailsParamsList(List.of(item.build()))
                .build();
        BillingResult res = bc.launchBillingFlow(activity, params);
        return res != null && res.getResponseCode() == BillingClient.BillingResponseCode.OK;
    }

    @Override
    public void queryOwned() {
        BillingClient bc = this.client;
        if (bc == null || stopped) return;
        QueryPurchasesParams params = QueryPurchasesParams.newBuilder()
                .setProductType(BillingClient.ProductType.INAPP)
                .build();
        bc.queryPurchasesAsync(params, (result, purchases) -> {
            int code = result == null
                    ? BillingClient.BillingResponseCode.ERROR
                    : result.getResponseCode();
            if (code == BillingClient.BillingResponseCode.OK) {
                List<Owned> mapped = mapOwned(purchases);
                post(() -> {
                    Listener l = this.listener;
                    if (!stopped && l != null) l.onOwned(mapped, false);
                });
            } else {
                post(() -> {
                    Listener l = this.listener;
                    if (!stopped && l != null) l.onError(code);
                });
            }
        });
    }

    @Override
    public void onPurchasesUpdated(BillingResult result, List<Purchase> purchases) {
        if (stopped) return;
        int code = result == null
                ? BillingClient.BillingResponseCode.ERROR
                : result.getResponseCode();
        if (code == BillingClient.BillingResponseCode.OK) {
            List<Owned> mapped = mapOwned(purchases);
            post(() -> {
                Listener l = this.listener;
                if (!stopped && l != null) l.onOwned(mapped, true);
            });
        } else if (code == BillingClient.BillingResponseCode.USER_CANCELED) {
            post(() -> {
                Listener l = this.listener;
                if (!stopped && l != null) l.onCanceled();
            });
        } else if (code == BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED) {
            queryOwned();
        } else {
            post(() -> {
                Listener l = this.listener;
                if (!stopped && l != null) l.onError(code);
            });
        }
    }

    @Override
    public void acknowledge(String purchaseToken) {
        BillingClient bc = this.client;
        if (bc == null || purchaseToken == null || purchaseToken.isEmpty()) return;
        synchronized (this) {
            if (stopped) return;
            pendingAcks++;
        }
        AcknowledgePurchaseParams params = AcknowledgePurchaseParams.newBuilder()
                .setPurchaseToken(purchaseToken)
                .build();
        bc.acknowledgePurchase(params, r -> {
            int code = r == null
                    ? BillingClient.BillingResponseCode.ERROR
                    : r.getResponseCode();
            Log.i(TAG, "ack result=" + code);
            boolean endNow = false;
            BillingClient toEnd = null;
            synchronized (PlayBilling.this) {
                if (pendingAcks > 0) pendingAcks--;
                if (pendingStop && pendingAcks == 0) {
                    endNow = true;
                    toEnd = client;
                    client = null;
                }
            }
            if (endNow && toEnd != null) {
                toEnd.endConnection();
            }
        });
    }

    @Override
    public void stop() {
        BillingClient toEnd = null;
        synchronized (this) {
            stopped = true;
            listener = null;
            if (pendingAcks > 0) {
                pendingStop = true;
            } else {
                toEnd = client;
                client = null;
            }
        }
        if (toEnd != null) {
            toEnd.endConnection();
        }
    }

    private void post(Runnable r) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            r.run();
        } else {
            main.post(r);
        }
    }

    private static List<Owned> mapOwned(List<Purchase> purchases) {
        List<Owned> out = new ArrayList<>();
        if (purchases == null) return out;
        for (Purchase p : purchases) {
            if (p == null) continue;
            List<String> products = p.getProducts();
            if (products == null || !products.contains(PRODUCT_ID)) continue;
            int state = p.getPurchaseState();
            if (state == Purchase.PurchaseState.UNSPECIFIED_STATE) continue;
            if (state != Purchase.PurchaseState.PURCHASED && state != Purchase.PurchaseState.PENDING) continue;
            String pt = p.getPurchaseToken();
            if (pt == null || pt.isEmpty()) continue;
            out.add(new Owned(pt, state == Purchase.PurchaseState.PENDING, p.isAcknowledged()));
        }
        return out;
    }
}
