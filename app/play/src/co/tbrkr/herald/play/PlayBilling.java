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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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
    private volatile Map<String, ProductDetails> productDetails = Map.of();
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
        QueryProductDetailsParams params = QueryProductDetailsParams.newBuilder()
                .setProductList(List.of(product(PRODUCT_ID), product(SUPPORTER_ID)))
                .build();
        bc.queryProductDetailsAsync(params, (result, queryResult) -> {
            Map<String, ProductDetails> details = new HashMap<>();
            if (result != null
                    && result.getResponseCode() == BillingClient.BillingResponseCode.OK
                    && queryResult != null) {
                List<ProductDetails> list = queryResult.getProductDetailsList();
                if (list != null) for (ProductDetails d : list) details.put(d.getProductId(), d);
            }
            this.productDetails = details;
            String proPrice = price(details.get(PRODUCT_ID));
            String supporterPrice = price(details.get(SUPPORTER_ID));
            post(() -> {
                Listener l = this.listener;
                if (!stopped && l != null) l.onReady(proPrice, supporterPrice);
            });
            queryOwned();
        });
    }

    private static QueryProductDetailsParams.Product product(String id) {
        return QueryProductDetailsParams.Product.newBuilder()
                .setProductId(id)
                .setProductType(BillingClient.ProductType.INAPP)
                .build();
    }

    private static String price(ProductDetails details) {
        ProductDetails.OneTimePurchaseOfferDetails offer =
                details == null ? null : details.getOneTimePurchaseOfferDetails();
        return offer == null ? null : offer.getFormattedPrice();
    }

    @Override
    public boolean buy(Activity activity, String productId) {
        BillingClient bc = this.client;
        ProductDetails details = this.productDetails.get(productId);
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
            BillingClient toEnd = null;
            synchronized (PlayBilling.this) {
                if (pendingAcks > 0) pendingAcks--;
                if (pendingStop && pendingAcks == 0) {
                    toEnd = client;
                    client = null;
                }
            }
            if (toEnd != null) {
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
            String productId = PlayStore.soldProduct(p.getProducts());
            if (productId == null) continue;
            int state = p.getPurchaseState();
            if (state != Purchase.PurchaseState.PURCHASED && state != Purchase.PurchaseState.PENDING) continue;
            String pt = p.getPurchaseToken();
            if (pt == null || pt.isEmpty()) continue;
            out.add(new Owned(productId, pt, state == Purchase.PurchaseState.PENDING, p.isAcknowledged()));
        }
        return out;
    }
}
