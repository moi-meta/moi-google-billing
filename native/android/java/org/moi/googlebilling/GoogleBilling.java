package org.moi.googlebilling;

import android.app.Activity;
import android.view.View;
import org.json.JSONException;
import org.json.JSONObject;
import org.moi.scheme.MoiView;
import com.android.billingclient.api.*;
import java.util.Collections;
import java.util.List;
import java.util.Base64;
import java.security.KeyFactory;
import java.security.Signature;
import java.security.GeneralSecurityException;
import java.security.spec.X509EncodedKeySpec;
import java.nio.charset.StandardCharsets;

/** One non-consumable product per mounted session. No entitlement cache. */
public final class GoogleBilling implements MoiView {
    private Activity activity;
    private Channel channel;
    private String sku, publicKey;
    private long serial;
    private boolean closed, resumed, busy, refreshing;
    private boolean available;

    @Override public View mount(Activity owner, Channel sink) {
        activity = owner;
        channel = sink;
        View anchor = new View(owner);
        anchor.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        channel.ready(false);
        return anchor;
    }

    private void emit(String event, String value) {
        if (!closed && !channel.emit(event, value))
            channel.emit("error", "delivery-failed");
    }

    @Override public void update(String settings, boolean rtl) {
        try {
            JSONObject data = new JSONObject(settings);
            String product = data.getString("product");
            String key = data.getString("publicKey");
            long next = data.getLong("serial");
            String action = data.getString("action");
            if (sku == null) {
                if (product.trim().isEmpty() || key.trim().isEmpty()) {
                    emit("error", "missing-configuration");
                    return;
                }
                sku = product;
                publicKey = key;
                // A remount may restore the last model. Never repeat a checkout.
                serial = next;
                if (resumed) sync();
                return;
            }
            if (!sku.equals(product) || !publicKey.equals(key)) {
                emit("error", "change-session-key");
                return;
            }
            if (next <= serial) return;
            serial = next;
            if (!resumed || busy) { emit("error", "busy"); return; }
            switch (action) {
                case "refresh": sync(); break;
                case "buy":
                    if (available) execute(this::buy);
                    else emit("error", "not-available");
                    break;
                case "acknowledge": acknowledge(data.getString("token")); break;
                default: emit("error", "invalid-command");
            }
        } catch (JSONException ex) {
            emit("error", "invalid-settings");
        }
    }

    @Override public void resume() {
        resumed = true;
        if (sku != null) sync();
    }
    @Override public void pause() { resumed = false; }

    private void execute(Runnable work) {
        busy = true;
        try { work.run(); }
        catch (RuntimeException ex) { failed("store-unavailable"); }
    }
    private void sync() {
        if (closed) return;
        if (busy || !resumed) { refreshing = true; return; }
        refreshing = false;
        available = false;
        execute(this::inventory);
    }
    private void finish() {
        busy = false;
        if (refreshing && resumed) sync();
    }
    private void failed(String reason) {
        available = false;
        emit("error", reason);
        finish();
    }
    private void priced(String price) {
        if (price == null || price.isEmpty()) { failed("missing-price"); return; }
        available = true;
        emit("available", price);
        finish();
    }
    private void purchased(String token, boolean acknowledged) {
        available = false;
        emit(acknowledged ? "owned" : "purchased", token);
        finish();
    }

    private BillingClient client;
    private ProductDetails product;
    private ProductDetails.OneTimePurchaseOfferDetails offer;
    private String awaiting;

    private static boolean ok(BillingResult result) {
        return result.getResponseCode() == BillingClient.BillingResponseCode.OK;
    }
    private void inventory() {
        awaiting = null;
        if (client != null && client.isReady()) { query(); return; }
        disconnect();
        client = BillingClient.newBuilder(activity)
            .enablePendingPurchases(PendingPurchasesParams.newBuilder().enableOneTimeProducts().build())
            .enableAutoServiceReconnection()
            .setListener((result, purchases) -> channel.onUi(() -> {
                if (closed) return;
                int code = result.getResponseCode();
                if (code == BillingClient.BillingResponseCode.USER_CANCELED) emit("cancelled", sku);
                else if (!ok(result) && code != BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED)
                    emit("error", "checkout-failed");
                sync();
            })).build();
        BillingClient source = client;
        source.startConnection(new BillingClientStateListener() {
            @Override public void onBillingSetupFinished(BillingResult result) {
                if (closed || client != source) return;
                if (ok(result)) execute(GoogleBilling.this::query);
                else failed("store-unavailable");
            }
            @Override public void onBillingServiceDisconnected() {
                if (closed || client != source) return;
                available = false;
                emit("error", "disconnected");
            }
        });
    }
    private void query() {
        client.queryPurchasesAsync(QueryPurchasesParams.newBuilder()
            .setProductType(BillingClient.ProductType.INAPP).build(), (result, items) ->
                channel.onUi(() -> {
                    if (!ok(result)) { failed("inventory-failed"); return; }
                    for (Purchase p : items) {
                        if (!p.getProducts().contains(sku)) continue;
                        if (p.getPurchaseState() == Purchase.PurchaseState.PENDING) {
                            emit("pending", sku);
                            finish();
                        } else if (p.getPurchaseState() != Purchase.PurchaseState.PURCHASED
                                || !activity.getPackageName().equals(p.getPackageName())
                                || p.getPurchaseToken().isEmpty()
                                || !verify(publicKey, p.getOriginalJson(), p.getSignature())) {
                            failed("invalid-receipt");
                        } else {
                            awaiting = p.isAcknowledged() ? null : p.getPurchaseToken();
                            purchased(p.getPurchaseToken(), p.isAcknowledged());
                        }
                        return;
                    }
                    emit("unowned", sku);
                    execute(this::details);
                }));
    }

    // Verify the exact JSON signed by the store. A backend must still verify
    // the token and prevent replay before granting durable access.
    static boolean verify(String key, String json, String signature) {
        if (json == null || json.isEmpty() || signature == null || key == null) return false;
        try {
            Signature verifier = Signature.getInstance("SHA1withRSA");
            verifier.initVerify(KeyFactory.getInstance("RSA").generatePublic(
                    new X509EncodedKeySpec(Base64.getDecoder().decode(key))));
            verifier.update(json.getBytes(StandardCharsets.UTF_8));
            return verifier.verify(Base64.getDecoder().decode(signature));
        } catch (IllegalArgumentException | GeneralSecurityException ex) {
            return false;
        }
    }

    private void details() {
        QueryProductDetailsParams.Product item = QueryProductDetailsParams.Product.newBuilder()
            .setProductId(sku).setProductType(BillingClient.ProductType.INAPP).build();
        client.queryProductDetailsAsync(QueryProductDetailsParams.newBuilder()
            .setProductList(Collections.singletonList(item)).build(), (result, response) ->
                channel.onUi(() -> {
                    if (ok(result)) for (ProductDetails entry : response.getProductDetailsList()) {
                        if (!sku.equals(entry.getProductId())) continue;
                        List<ProductDetails.OneTimePurchaseOfferDetails> offers =
                            entry.getOneTimePurchaseOfferDetailsList();
                        if (offers != null && !offers.isEmpty()) {
                            product = entry;
                            offer = offers.get(0);
                            priced(offer.getFormattedPrice());
                            return;
                        }
                    }
                    failed("product-unavailable");
                }));
    }

    private void buy() {
        available = false;
        BillingFlowParams.ProductDetailsParams.Builder item =
            BillingFlowParams.ProductDetailsParams.newBuilder().setProductDetails(product);
        if (offer.getOfferToken() != null && !offer.getOfferToken().isEmpty())
            item.setOfferToken(offer.getOfferToken());
        BillingResult result = client.launchBillingFlow(activity, BillingFlowParams.newBuilder()
            .setProductDetailsParamsList(Collections.singletonList(item.build())).build());
        if (!ok(result)) {
            emit("error", "launch-failed");
            refreshing = true;
        }
        finish();
    }

    private void acknowledge(String token) {
        if (!token.equals(awaiting)) { emit("error", "unknown-token"); return; }
        execute(() -> client.acknowledgePurchase(AcknowledgePurchaseParams.newBuilder()
            .setPurchaseToken(token).build(), result -> channel.onUi(() -> {
                if (ok(result)) {
                    awaiting = null;
                    purchased(token, true);
                } else failed("acknowledgement-failed");
            })));
    }

    private void disconnect() {
        BillingClient old = client;
        client = null;
        if (old != null) old.endConnection();
    }

    @Override public void close() {
        closed = true;
        resumed = false;
        activity = null;
        publicKey = null;
        disconnect();
    }
}
