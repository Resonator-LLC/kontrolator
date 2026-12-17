//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  WalletStore.kt
//
//  The wallet as the screens see it: balance, wallet code, the packs on sale,
//  and the buy → redeem → consume loop. Process-wide, like the peer, because a
//  purchase that lands while the Control screen is closing must still be
//  redeemed. Every step is idempotent at the service, so the loop can be
//  repeated at any time (Restore) without double-crediting anyone.
//
//  The decisions — what the sheet can offer, and whether a purchase is
//  consumed or kept — live in core (WalletFlow), where each path is tested.
//  This class only carries them out against Play and the pilotator.
//
//  Only the hosted pilotator (a resonator backend) has a wallet. When the
//  selected model is the person's own, over HTTPS, nothing here applies and
//  `available` is false.

package am.resonator.kontrolator.billing

import am.resonator.kontrolator.core.pilotator.Turns
import android.app.Activity
import android.util.Log
import am.resonator.kontrolator.pilotator.PilotatorBackend
import am.resonator.kontrolator.pilotator.HostedBackend
import am.resonator.kontrolator.pilotator.HostedClient
import am.resonator.kontrolator.core.pilotator.WalletFlow
import am.resonator.kontrolator.core.pilotator.WalletInfo
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class WalletStore(
    private val backend: () -> PilotatorBackend,
    /** Kontrolator AI's wallet calls (wallet, products, redeem), over HTTPS with the device secret. */
    private val client: HostedClient,
    private val billing: PlayBilling,
    private val scope: CoroutineScope,
) {
    companion object {
        private const val TAG = "kontrolator-wallet"
    }

    private val infoFlow = MutableStateFlow<WalletInfo?>(null)
    /** The last wallet the service reported; null until the first successful refresh. */
    val info: StateFlow<WalletInfo?> = infoFlow

    private val packsFlow = MutableStateFlow<WalletFlow.Packs>(WalletFlow.Packs.Loading)
    /** What the sheet can offer — packs, or exactly why there are none. */
    val packs: StateFlow<WalletFlow.Packs> = packsFlow

    private val busyFlow = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = busyFlow

    private val buyingFlow = MutableStateFlow<String?>(null)
    /** The SKU whose purchase is in flight (Play's sheet up, or being redeemed). */
    val buying: StateFlow<String?> = buyingFlow

    private val messageFlow = MutableStateFlow<String?>(null)
    /** One line for the sheet: what just happened, or what went wrong. */
    val message: StateFlow<String?> = messageFlow

    private val outOfTurnsFlow = MutableStateFlow(false)
    /** True when the sheet was opened because a turn was refused for an empty wallet. */
    val outOfTurns: StateFlow<Boolean> = outOfTurnsFlow

    private val loadError = MutableStateFlow<String?>(null)
    /** Why the wallet itself could not be read (Kontrolator AI or billing unreachable). */
    val walletError: StateFlow<String?> = loadError

    /** Play's product objects by SKU, needed to launch a purchase. */
    private var details: Map<String, ProductDetails> = emptyMap()

    /** One redeem pass at a time: a launch restore and a purchase update must not redeem the same token twice at once. */
    private val redeeming = Mutex()

    /**
     * Tokens this process has already consumed. The purchase listener and the
     * resume check can both pick up one purchase: closing Play's sheet resumes
     * the app, whose owned() query can run before the listener's consume lands
     * (2026-10-17, first real purchase: credited once, then a second redeem and
     * a consume that failed with response 8). Read and written under [redeeming].
     */
    private val consumed = mutableSetOf<String>()

    /** False when the selected model is the person's own (no wallet applies). */
    val available: Boolean get() = backend() is HostedBackend

    init {
        scope.launch {
            billing.updates.collect { update ->
                when (update) {
                    is PlayBilling.Update.Purchased -> {
                        process(update.purchases)
                        buyingFlow.value = null
                    }
                    PlayBilling.Update.Cancelled -> {
                        buyingFlow.value = null
                        messageFlow.value = null
                    }
                    PlayBilling.Update.AlreadyOwned -> {
                        // The pack is still held from an earlier purchase that was
                        // never consumed: finishing that one is the answer.
                        messageFlow.value = "You already have an unfinished purchase of this pack — adding it now."
                        restore(announceNothing = false)
                        buyingFlow.value = null
                    }
                    is PlayBilling.Update.Failed -> {
                        buyingFlow.value = null
                        messageFlow.value = WalletFlow.storeReason(update.message)
                    }
                }
            }
        }
    }

    /** Balance from an `act` row — the cheapest way to stay current. */
    fun onBalance(balance: Turns) {
        val current = infoFlow.value ?: return
        if (current.balance != balance) infoFlow.value = current.copy(balance = balance)
        if (balance.actions > 0) outOfTurnsFlow.value = false
    }

    /** A turn was refused for an empty wallet: the sheet says why it opened. */
    fun markOutOfTurns() {
        outOfTurnsFlow.value = true
    }

    fun dismissOutOfTurns() {
        outOfTurnsFlow.value = false
    }

    /** Asks Kontrolator AI for the wallet (the first call makes it, with the starter turns). */
    suspend fun refresh(): Result<WalletInfo> {
        if (backend() !is HostedBackend) return Result.failure(IllegalStateException("The selected model has no wallet."))
        return client.wallet()
            .onSuccess {
                infoFlow.value = it
                loadError.value = null
                if (it.balance.actions > 0) outOfTurnsFlow.value = false
            }
            .onFailure { loadError.value = it.message ?: "Could not read the wallet." }
    }

    /** The packs: SKUs from the service, names and prices from Play. */
    suspend fun loadPacks(): WalletFlow.Packs {
        packsFlow.value = WalletFlow.Packs.Loading
        val service = client.products(PlayBilling.CHANNEL)
        var storeError: Throwable? = null
        var listed: List<ProductDetails> = emptyList()
        service.getOrNull()?.map { it.sku }?.takeIf { it.isNotEmpty() }?.let { skus ->
            billing.productDetails(skus).onSuccess { listed = it }.onFailure { storeError = it }
        }
        details = listed.associateBy { it.productId }
        val result = WalletFlow.packs(service) { _ ->
            storeError?.let { Result.failure(it) } ?: Result.success(
                listed.associate { d -> d.productId to (d.name to (d.oneTimePurchaseOfferDetails?.formattedPrice ?: "")) },
            )
        }
        packsFlow.value = result
        return result
    }

    /** What the sheet does when it opens: the wallet, the packs, and any purchase Play still holds. */
    fun open() {
        scope.launch {
            busyFlow.value = true
            try {
                if (refresh().isSuccess) {
                    loadPacks()
                    restore(announceNothing = false)
                } else {
                    packsFlow.value = WalletFlow.Packs.ServiceUnreachable(loadError.value ?: "Could not reach Kontrolator AI.")
                }
            } finally {
                busyFlow.value = false
            }
        }
    }

    /** Refresh button: the balance and the packs again, no purchase handling. */
    fun reload() {
        scope.launch {
            busyFlow.value = true
            try {
                messageFlow.value = null
                if (refresh().isSuccess) loadPacks()
            } finally {
                busyFlow.value = false
            }
        }
    }

    /** Restore button: finish every purchase Play still holds, and say what happened. */
    fun restoreNow() {
        scope.launch {
            busyFlow.value = true
            try {
                restore(announceNothing = true)
            } finally {
                busyFlow.value = false
            }
        }
    }

    fun buy(activity: Activity, sku: String) {
        if (buyingFlow.value != null) return
        buyingFlow.value = sku
        messageFlow.value = null
        scope.launch {
            // The wallet code must ride with the purchase; a Buy tapped before the
            // sheet finished loading fetches it rather than refusing.
            val code = infoFlow.value?.code ?: refresh().getOrNull()?.code
            if (code == null) {
                buyingFlow.value = null
                messageFlow.value = "Couldn't read your wallet from Kontrolator AI, so nothing was bought. ${loadError.value.orEmpty()}".trim()
                return@launch
            }
            val product = details[sku]
            if (product == null) {
                buyingFlow.value = null
                messageFlow.value = "That pack isn't available from Google Play right now."
                return@launch
            }
            billing.buy(activity, product, code).onFailure {
                buyingFlow.value = null
                messageFlow.value = WalletFlow.storeReason(it.message)
            }
            // Success: Play's sheet is up; the outcome arrives on billing.updates.
        }
    }

    /**
     * Called whenever the app comes to the front. Play requires purchases to be
     * handled even if they completed while the app was not running (a pending
     * card payment that cleared, a crash between buying and consuming). Asks
     * Play first, and touches Kontrolator AI only if there is something to redeem.
     */
    fun onAppResumed() {
        scope.launch {
            val owned = billing.owned().getOrElse {
                Log.i(TAG, "resume: no Play purchases to check (${it.message})")
                return@launch
            }
            if (owned.isNotEmpty()) process(owned)
        }
    }

    /** Redeems whatever Play still holds. */
    private suspend fun restore(announceNothing: Boolean): Int {
        val owned = billing.owned().getOrElse {
            if (announceNothing) messageFlow.value = WalletFlow.storeReason(it.message)
            Log.w(TAG, "owned: $it")
            return 0
        }
        if (owned.isEmpty()) {
            if (announceNothing) messageFlow.value = "Nothing to restore — every purchase is already in your wallet."
            return 0
        }
        return process(owned)
    }

    private suspend fun process(purchases: List<Purchase>): Int = redeeming.withLock {
        var credited = 0
        for (purchase in purchases) {
            if (purchase.purchaseToken in consumed) {
                Log.i(TAG, "purchase ${purchase.products.firstOrNull()}: already consumed in this run, skipped")
                continue
            }
            val flowPurchase = WalletFlow.Purchase(
                sku = purchase.products.firstOrNull(),
                token = purchase.purchaseToken,
                state = when (purchase.purchaseState) {
                    Purchase.PurchaseState.PURCHASED -> WalletFlow.StoreState.PURCHASED
                    Purchase.PurchaseState.PENDING -> WalletFlow.StoreState.PENDING
                    else -> WalletFlow.StoreState.UNSPECIFIED
                },
            )
            val outcome = WalletFlow.beforeRedeem(flowPurchase) ?: run {
                val redeem = if (backend() !is HostedBackend) {
                    Result.failure(IllegalStateException("select Kontrolator AI to add this purchase"))
                } else {
                    client.redeem(PlayBilling.CHANNEL, flowPurchase.sku!!, flowPurchase.token)
                }
                WalletFlow.afterRedeem(redeem)
            }
            Log.i(TAG, "purchase ${flowPurchase.sku} ${flowPurchase.state}: ${outcome.action} ${outcome.message.orEmpty()}")
            if (outcome.action == WalletFlow.Action.CONSUME) {
                billing.consume(flowPurchase.token).onSuccess { consumed += flowPurchase.token }.onFailure {
                    // Credited but not consumed: the next restore redeems it again,
                    // the service answers "already credited", and it is consumed then.
                    Log.w(TAG, "consume: $it")
                }
            }
            outcome.balance?.let { b -> infoFlow.value = infoFlow.value?.copy(balance = b) }
            if (outcome.creditsAdded > 0) {
                credited++
                outOfTurnsFlow.value = false
            }
            outcome.message?.let { messageFlow.value = it }
        }
        if (credited > 0) refresh()
        credited
    }
}
