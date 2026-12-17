//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  PlayBilling.kt
//
//  Google Play Billing, the only way an Android app may sell credits used in
//  the app. Packs are CONSUMABLE in-app products: bought, verified by the
//  pilotator service against Play's API (redeem), then consumed here so the
//  same pack can be bought again. Nothing about a price lives in the app —
//  the pack's price is whatever Play reports for it.
//
//  Debug builds carry a ".debug" package suffix and cannot bill; this class
//  reports that as an ordinary failure rather than crashing.

package am.resonator.kontrolator.billing

import android.app.Activity
import android.content.Context
import android.util.Log
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.ConsumeParams
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.PurchasesUpdatedListener
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams
import com.android.billingclient.api.consumePurchase
import com.android.billingclient.api.queryProductDetails
import com.android.billingclient.api.queryPurchasesAsync
import kotlin.coroutines.resume
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class PlayBilling(context: Context) : PurchasesUpdatedListener {

    companion object {
        private const val TAG = "kontrolator-billing"
        const val CHANNEL = "play"
    }

    /** What the store told us after a purchase flow: purchases, or why not. */
    sealed class Update {
        data class Purchased(val purchases: List<Purchase>) : Update()
        data object Cancelled : Update()
        /** Play still holds an unconsumed purchase of this pack: restore it, do not report an error. */
        data object AlreadyOwned : Update()
        data class Failed(val message: String) : Update()
    }

    private val updatesFlow = MutableSharedFlow<Update>(extraBufferCapacity = 8)
    val updates: SharedFlow<Update> = updatesFlow

    private val client: BillingClient = BillingClient.newBuilder(context.applicationContext)
        .setListener(this)
        .enablePendingPurchases(PendingPurchasesParams.newBuilder().enableOneTimeProducts().build())
        .build()

    private val connecting = Mutex()

    override fun onPurchasesUpdated(result: BillingResult, purchases: List<Purchase>?) {
        val update = when (result.responseCode) {
            BillingClient.BillingResponseCode.OK -> Update.Purchased(purchases.orEmpty())
            BillingClient.BillingResponseCode.USER_CANCELED -> Update.Cancelled
            BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED -> Update.AlreadyOwned
            else -> Update.Failed(describe(result))
        }
        Log.i(TAG, "purchases updated: $update")
        updatesFlow.tryEmit(update)
    }

    /** Connects once; later calls return at once while the connection holds. */
    suspend fun connect(): Result<Unit> = connecting.withLock {
        if (client.isReady) return Result.success(Unit)
        suspendCancellableCoroutine { cont ->
            client.startConnection(object : BillingClientStateListener {
                override fun onBillingSetupFinished(result: BillingResult) {
                    if (!cont.isActive) return
                    if (result.responseCode == BillingClient.BillingResponseCode.OK) {
                        cont.resume(Result.success(Unit))
                    } else {
                        cont.resume(Result.failure(IllegalStateException("Google Play billing is not available: ${describe(result)}")))
                    }
                }

                override fun onBillingServiceDisconnected() {
                    // The next call reconnects; nothing to resume here.
                    Log.w(TAG, "billing service disconnected")
                }
            })
        }
    }

    /** The packs as Play sells them (name, price text), for the SKUs the service listed. */
    suspend fun productDetails(skus: List<String>): Result<List<ProductDetails>> {
        if (skus.isEmpty()) return Result.success(emptyList())
        connect().onFailure { return Result.failure(it) }
        val params = QueryProductDetailsParams.newBuilder()
            .setProductList(skus.map {
                QueryProductDetailsParams.Product.newBuilder()
                    .setProductId(it)
                    .setProductType(BillingClient.ProductType.INAPP)
                    .build()
            })
            .build()
        val result = client.queryProductDetails(params)
        if (result.billingResult.responseCode != BillingClient.BillingResponseCode.OK) {
            return Result.failure(IllegalStateException("Could not load the packs: ${describe(result.billingResult)}"))
        }
        return Result.success(result.productDetailsList.orEmpty().sortedBy { it.oneTimePurchaseOfferDetails?.priceAmountMicros ?: 0 })
    }

    /**
     * Opens Google's purchase sheet. The wallet code rides along as the
     * obfuscated account id, so the service can refuse a token bought for
     * another wallet. The outcome arrives on [updates].
     *
     * Connects first: the connection drops whenever Play restarts its
     * service, and a Buy tapped after that used to fail with "not connected".
     */
    suspend fun buy(activity: Activity, details: ProductDetails, walletCode: String): Result<Unit> {
        connect().onFailure { return Result.failure(it) }
        val params = BillingFlowParams.newBuilder()
            .setProductDetailsParamsList(listOf(
                BillingFlowParams.ProductDetailsParams.newBuilder().setProductDetails(details).build(),
            ))
            .setObfuscatedAccountId(walletCode)
            .build()
        val result = client.launchBillingFlow(activity, params)
        return if (result.responseCode == BillingClient.BillingResponseCode.OK) {
            Result.success(Unit)
        } else {
            Result.failure(IllegalStateException(describe(result)))
        }
    }

    /** Every purchase Play still holds for this account and app: unconsumed or pending. */
    suspend fun owned(): Result<List<Purchase>> {
        connect().onFailure { return Result.failure(it) }
        val result = client.queryPurchasesAsync(
            QueryPurchasesParams.newBuilder().setProductType(BillingClient.ProductType.INAPP).build(),
        )
        if (result.billingResult.responseCode != BillingClient.BillingResponseCode.OK) {
            return Result.failure(IllegalStateException(describe(result.billingResult)))
        }
        return Result.success(result.purchasesList)
    }

    /** Consumes a purchase the service has credited, so the pack can be bought again. */
    suspend fun consume(purchaseToken: String): Result<Unit> {
        connect().onFailure { return Result.failure(it) }
        val result = client.consumePurchase(ConsumeParams.newBuilder().setPurchaseToken(purchaseToken).build())
        return if (result.billingResult.responseCode == BillingClient.BillingResponseCode.OK) {
            Result.success(Unit)
        } else {
            Result.failure(IllegalStateException("consume: ${describe(result.billingResult)}"))
        }
    }

    private fun describe(result: BillingResult): String =
        "${result.debugMessage.ifBlank { "billing error" }} (${result.responseCode})"
}
