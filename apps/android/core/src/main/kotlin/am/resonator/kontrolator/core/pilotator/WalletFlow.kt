//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  WalletFlow.kt
//
//  Every path a purchase of turns can take, as decisions — kept out of the
//  Play Billing and UI code so each path has a test that fails when it is
//  wrong, and none of them is left to whichever branch a screen happened to
//  write.
//
//  Two questions, answered here:
//
//  1. WHAT CAN THE SHEET OFFER? The packs are the service's SKUs, priced and
//     named by Google Play. Either side can be missing, and "no packs on sale"
//     is the wrong thing to say when the truth is "this build cannot bill" —
//     measured on the first device run, where Play answered "In-app Billing
//     API version is less than 3" and the sheet said nothing was on sale.
//
//  2. WHAT HAPPENS TO A PURCHASE? A consumable must be consumed only once the
//     service has credited it (consume too early and a failed redeem loses
//     the person's money; never consume and they cannot buy that pack again),
//     so each redeem outcome maps to exactly one of: consume, or keep it for
//     a later retry — plus what to tell the person.

package am.resonator.kontrolator.core.pilotator

object WalletFlow {

    /** Balance at or below which the badge warns before turns run out. */
    const val LOW_BALANCE = 5L

    enum class Level { OK, LOW, EMPTY }

    fun level(balance: Turns): Level = when {
        balance.actions == 0L -> Level.EMPTY
        balance.credits <= LOW_BALANCE * Turns.PER_TURN -> Level.LOW
        else -> Level.OK
    }

    // MARK: packs

    /** A pack the store actually sells: the service's SKU with the store's name and price text. */
    data class Pack(val sku: String, val credits: Long, val title: String, val price: String)

    sealed class Packs {
        data object Loading : Packs()

        /** Something to buy. [missing] are SKUs the service sells that Play does not (yet) list. */
        data class Ready(val packs: List<Pack>, val missing: List<String>) : Packs()

        /** The pilotator could not be asked which packs exist. */
        data class ServiceUnreachable(val reason: String) : Packs()

        /** The pilotator sells nothing on this channel. */
        data object NoneOnSale : Packs()

        /** Google Play billing cannot be used from this install. */
        data class StoreUnavailable(val reason: String) : Packs()

        /** The pilotator sells packs, but Play lists none of them. */
        data class NotInStore(val skus: List<String>) : Packs()
    }

    /**
     * [service] is the service's product list (or why it failed); [store] maps
     * a SKU to Play's (title, price) for those Play returned, or fails when
     * billing is unusable. The store is only consulted when the service
     * answered with something to look up.
     */
    fun packs(
        service: Result<List<Product>>,
        store: (skus: List<String>) -> Result<Map<String, Pair<String, String>>>,
    ): Packs {
        val products = service.getOrElse { return Packs.ServiceUnreachable(it.message ?: "The pilotator did not answer.") }
            .filter { it.sku.isNotBlank() }
            // Two projects can list the same SKU (seen 2026-09-22); one pack per SKU.
            .distinctBy { it.sku }
        if (products.isEmpty()) return Packs.NoneOnSale
        val skus = products.map { it.sku }
        val listed = store(skus).getOrElse { return Packs.StoreUnavailable(storeReason(it.message)) }
        val packs = products.mapNotNull { p ->
            listed[p.sku]?.let { (title, price) -> Pack(p.sku, p.credits, title, price) }
        }
        val missing = skus.filter { it !in listed }
        return if (packs.isEmpty()) Packs.NotInStore(skus) else Packs.Ready(packs, missing)
    }

    /** Play's billing errors, in words a person can act on. */
    fun storeReason(raw: String?): String {
        val text = raw.orEmpty()
        return when {
            "API version is less than 3" in text || "BILLING_UNAVAILABLE" in text || "(3)" in text ->
                "Google Play can't sell turns to this copy of the app. Buying works in the version installed from Google Play, signed in with a Google account."
            "SERVICE_DISCONNECTED" in text || "(-1)" in text || "(2)" in text ->
                "Google Play isn't reachable right now. Check the connection and try again."
            text.isBlank() -> "Google Play billing isn't available."
            else -> "Google Play billing isn't available: $text"
        }
    }

    // MARK: purchases

    enum class StoreState { PURCHASED, PENDING, UNSPECIFIED }

    /** A purchase as the store reports it — just what the decision needs. */
    data class Purchase(val sku: String?, val token: String, val state: StoreState)

    enum class Action {
        /** Consume it: the service has credited it (now or before). */
        CONSUME,

        /** Keep it unconsumed: it is retried on the next restore. */
        KEEP,

        /** Not ours to act on (no product, unspecified state). */
        IGNORE,
    }

    /** What to do with one purchase, and what — if anything — to say. */
    data class Outcome(val action: Action, val message: String?, val creditsAdded: Long = 0, val balance: Turns? = null)

    /** Before asking the service: does this purchase go to redeem at all? */
    fun beforeRedeem(purchase: Purchase): Outcome? = when {
        purchase.sku.isNullOrBlank() -> Outcome(Action.IGNORE, null)
        purchase.state == StoreState.PENDING -> Outcome(Action.KEEP, PENDING)
        purchase.state != StoreState.PURCHASED -> Outcome(Action.IGNORE, null)
        else -> null
    }

    /** After asking the service: [redeem] is its answer, or why it could not be asked. */
    fun afterRedeem(redeem: Result<RedeemResult>): Outcome {
        val r = redeem.getOrElse {
            return Outcome(Action.KEEP, "Couldn't hand the purchase to the pilotator (${it.message ?: "no answer"}). It will be tried again.")
        }
        if (r.ok) {
            return if (r.creditsAdded > 0) {
                Outcome(Action.CONSUME, "+${r.creditsAdded} turns added.", r.creditsAdded, r.balance)
            } else {
                // A replay: credited before, but never consumed (the app died in between).
                Outcome(Action.CONSUME, null, 0, r.balance)
            }
        }
        return when (r.errorKind) {
            "pending" -> Outcome(Action.KEEP, PENDING, balance = r.balance)
            "canceled" -> Outcome(Action.KEEP, "Google reports this purchase as canceled, so no turns were added.", balance = r.balance)
            "verify_failed" -> Outcome(Action.KEEP, "Google couldn't confirm the purchase yet. It will be tried again.", balance = r.balance)
            "unavailable" -> Outcome(Action.KEEP, "The pilotator can't check Google Play purchases right now. Your purchase is kept and will be tried again.", balance = r.balance)
            "wallet_mismatch" -> Outcome(
                Action.KEEP,
                "This purchase was made for a different wallet — perhaps before the app was reinstalled. Contact support with your wallet code.",
                balance = r.balance,
            )
            "already_redeemed" -> Outcome(
                // Credited to a wallet, just not this one: consuming frees the pack
                // to be bought again, and support can move the credits.
                Action.CONSUME,
                "This purchase was already added to a different wallet. Contact support with your wallet code.",
                balance = r.balance,
            )
            "unknown_product", "bad_request" -> Outcome(Action.KEEP, "The pilotator doesn't recognise this pack (${r.error ?: r.errorKind}). It is kept for support.", balance = r.balance)
            else -> Outcome(Action.KEEP, r.error ?: "The pilotator refused this purchase. It will be tried again.", balance = r.balance)
        }
    }

    const val PENDING = "Payment pending — the turns arrive once Google confirms it."
}
