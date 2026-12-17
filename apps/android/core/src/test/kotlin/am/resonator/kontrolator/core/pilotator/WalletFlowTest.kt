//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.

package am.resonator.kontrolator.core.pilotator

import am.resonator.kontrolator.core.pilotator.WalletFlow.Action
import am.resonator.kontrolator.core.pilotator.WalletFlow.Packs
import am.resonator.kontrolator.core.pilotator.WalletFlow.StoreState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WalletFlowTest {

    private val credits100 = Product("play", "credits_100", 100)
    private val credits500 = Product("play", "credits_500", 500)

    // MARK: packs

    @Test
    fun packsNeedTheServiceAndTheStore() {
        val packs = WalletFlow.packs(Result.success(listOf(credits100, credits500))) {
            Result.success(mapOf("credits_100" to ("100 turns" to "€4.99")))
        }
        packs as Packs.Ready
        assertEquals(listOf(WalletFlow.Pack("credits_100", 100, "100 turns", "€4.99")), packs.packs)
        assertEquals(listOf("credits_500"), packs.missing)
    }

    @Test
    fun theSameSkuListedByTwoProjectsIsOnePack() {
        // 2026-09-22: two projects sold the same SKU and Tetr crashed keying by it.
        // The store is asked once per SKU and the sheet shows one pack.
        var asked: List<String> = emptyList()
        val packs = WalletFlow.packs(Result.success(listOf(credits100, credits100.copy(channel = "play")))) { skus ->
            asked = skus
            Result.success(mapOf("credits_100" to ("100 turns" to "€4.99")))
        }
        packs as Packs.Ready
        assertEquals(listOf("credits_100"), asked)
        assertEquals(1, packs.packs.size)
    }

    @Test
    fun anUnbillableInstallSaysSoRatherThanNothingOnSale() {
        // Measured on the first device run: a debug install, Play answering
        // "In-app Billing API version is less than 3", and the sheet claimed
        // no packs were on sale.
        val packs = WalletFlow.packs(Result.success(listOf(credits100))) {
            Result.failure(IllegalStateException("Google Play billing is not available: Google Play In-app Billing API version is less than 3 (3)"))
        }
        packs as Packs.StoreUnavailable
        assertTrue(packs.reason.contains("installed from Google Play"))
    }

    @Test
    fun theOtherPackStates() {
        assertTrue(WalletFlow.packs(Result.failure(IllegalStateException("unreachable"))) { error("not asked") } is Packs.ServiceUnreachable)
        assertEquals(Packs.NoneOnSale, WalletFlow.packs(Result.success(emptyList())) { error("not asked when nothing is sold") })
        assertEquals(Packs.NotInStore(listOf("credits_100")), WalletFlow.packs(Result.success(listOf(credits100))) { Result.success(emptyMap()) })
    }

    // MARK: purchases

    private val bought = WalletFlow.Purchase("credits_100", "tok", StoreState.PURCHASED)

    private fun redeemed(ok: Boolean, added: Long = 0, kind: String? = null) =
        Result.success(RedeemResult(ok = ok, creditsAdded = added, balance = Turns.whole(111), error = kind?.let { "error $it" }, errorKind = kind))

    @Test
    fun aPurchaseGoesToRedeemOnlyWhenPaid() {
        assertNull(WalletFlow.beforeRedeem(bought))
        assertEquals(Action.KEEP, WalletFlow.beforeRedeem(bought.copy(state = StoreState.PENDING))!!.action)
        assertEquals(Action.IGNORE, WalletFlow.beforeRedeem(bought.copy(state = StoreState.UNSPECIFIED))!!.action)
        assertEquals(Action.IGNORE, WalletFlow.beforeRedeem(bought.copy(sku = null))!!.action)
    }

    @Test
    fun consumedOnlyOnceTheServiceHasCreditedIt() {
        val credited = WalletFlow.afterRedeem(redeemed(ok = true, added = 100))
        assertEquals(Action.CONSUME, credited.action)
        assertEquals("+100 turns added.", credited.message)

        val replay = WalletFlow.afterRedeem(redeemed(ok = true, added = 0))
        assertEquals("a replay was credited before: consume it quietly", Action.CONSUME, replay.action)
        assertNull(replay.message)
    }

    @Test
    fun aFailureToReachTheServiceNeverConsumes() {
        // Consuming here would take the person's money and add nothing.
        val outcome = WalletFlow.afterRedeem(Result.failure(IllegalStateException("stream error")))
        assertEquals(Action.KEEP, outcome.action)
        assertTrue(outcome.message!!.contains("tried again"))
    }

    @Test
    fun everyRefusalTheServiceCanReturnHasAPath() {
        val keep = listOf("pending", "canceled", "verify_failed", "unavailable", "wallet_mismatch", "unknown_product", "bad_request", "something_new")
        for (kind in keep) {
            val outcome = WalletFlow.afterRedeem(redeemed(ok = false, kind = kind))
            assertEquals("$kind must keep the purchase", Action.KEEP, outcome.action)
            assertTrue("$kind must tell the person something", !outcome.message.isNullOrBlank())
        }
        val elsewhere = WalletFlow.afterRedeem(redeemed(ok = false, kind = "already_redeemed"))
        assertEquals(Action.CONSUME, elsewhere.action)
        assertTrue(elsewhere.message!!.contains("support"))
    }

    @Test
    fun theBadgeWarnsBeforeTurnsRunOut() {
        assertEquals(WalletFlow.Level.OK, WalletFlow.level(Turns.whole(111)))
        assertEquals(WalletFlow.Level.LOW, WalletFlow.level(Turns.whole(WalletFlow.LOW_BALANCE)))
        assertEquals(WalletFlow.Level.EMPTY, WalletFlow.level(Turns.whole(0)))
        assertEquals("a log-only service can go below zero", WalletFlow.Level.EMPTY, WalletFlow.level(Turns.whole(-3)))
    }
}
