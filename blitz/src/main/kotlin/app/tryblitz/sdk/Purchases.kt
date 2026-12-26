package app.tryblitz.sdk

import android.content.Context
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.QueryPurchasesParams

/**
 * Reading what Google Play says this person has bought in the app. The SDK
 * only reads: it never acknowledges or consumes a purchase, so the app's own
 * purchase code, or RevenueCat's, works as before.
 *
 * The Play Billing Library is the app's own (versions 5 to 9): the SDK doesn't
 * bring one. Nothing in this file may be touched unless `onHand()` is true.
 */
internal class Purchases(
    context: Context,
    /** When the app was first opened with the SDK in it. Something bought before then didn't come from a creator's link. */
    private val since: Long,
    private val tell: (id: String, token: String, subscription: Boolean?) -> Unit,
    private val log: (String) -> Unit,
) {
    private val client: BillingClient
    private var connecting = false

    init {
        val builder = BillingClient.newBuilder(context.applicationContext).setListener { result, purchases ->
            // Something was just bought. Whether it is a subscription isn't said here: Blitz asks Google.
            if (result.responseCode == BillingClient.BillingResponseCode.OK) purchases?.forEach { pass(it, null) }
        }
        try {
            // Billing Library 7 and later.
            builder.enablePendingPurchases(PendingPurchasesParams.newBuilder().enableOneTimeProducts().build())
        } catch (_: LinkageError) {
            // 5 and 6.
            @Suppress("DEPRECATION")
            builder.enablePendingPurchases()
        }
        client = builder.build()
    }

    /** Ask Google Play what this person owns now. Safe to call often: it is asked from Play's own copy on the phone. */
    @Synchronized
    fun look() {
        if (client.isReady) {
            query()
            return
        }
        if (connecting) return
        connecting = true
        client.startConnection(object : BillingClientStateListener {
            override fun onBillingSetupFinished(result: BillingResult) {
                synchronized(this@Purchases) { connecting = false }
                if (result.responseCode == BillingClient.BillingResponseCode.OK) query()
            }

            override fun onBillingServiceDisconnected() {
                synchronized(this@Purchases) { connecting = false }
            }
        })
    }

    private fun query() {
        for ((type, subscription) in listOf(BillingClient.ProductType.SUBS to true, BillingClient.ProductType.INAPP to false)) {
            client.queryPurchasesAsync(QueryPurchasesParams.newBuilder().setProductType(type).build()) { result, purchases ->
                if (result.responseCode == BillingClient.BillingResponseCode.OK) purchases.forEach { pass(it, subscription) }
            }
        }
    }

    private fun pass(purchase: Purchase, subscription: Boolean?) {
        // Only what is paid for. Blitz hears of refunds from Google itself.
        if (purchase.purchaseState != Purchase.PurchaseState.PURCHASED) return
        if (purchase.purchaseTime < since) return
        tell(id(purchase), purchase.purchaseToken, subscription)
    }

    companion object {
        /** Whether the app has the Play Billing Library in it. */
        fun onHand(): Boolean = try {
            Class.forName("com.android.billingclient.api.BillingClient")
            true
        } catch (_: Throwable) {
            false
        }

        /** What a purchase is remembered by: its order id, which each renewal has one of its own, or its token where Play gave no order. */
        fun id(purchase: Purchase): String = purchase.orderId?.takeIf { it.isNotBlank() } ?: purchase.purchaseToken
    }
}
