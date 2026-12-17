//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.

package am.resonator.kontrolator.core.pilotator

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WalletCodeTest {

    /** The vectors the pilotator's own tests pin; the app must read a code exactly as the service does. */
    @Test
    fun normalizeAgreesWithTheService() {
        val file = serviceFixture("wallet_code_vectors.json")
        val root = Json.parseToJsonElement(file.readText()).jsonObject
        val vectors = root["normalize"]!!.jsonArray
        assertTrue(vectors.size >= 8)
        for (v in vectors) {
            val input = v.jsonObject["input"]!!.jsonPrimitive.content
            val expected = v.jsonObject["code"]!!.jsonPrimitive.content
            assertEquals("normalize($input)", expected.ifEmpty { null }, WalletCode.normalize(input))
        }
        for (v in root["code_for"]!!.jsonArray) {
            val code = v.jsonObject["code"]!!.jsonPrimitive.content
            assertEquals(code, WalletCode.normalize(WalletCode.grouped(code).lowercase()))
        }
    }

    @Test
    fun groupedIsFourByFour() {
        assertEquals("NENT-QAXB-NENT-QAXB", WalletCode.grouped("NENTQAXBNENTQAXB"))
        assertNull(WalletCode.normalize(null))
        assertNull(WalletCode.normalize("NENT-QAXB-NENT-QAX"))
        assertNull(WalletCode.normalize("UUUU-UUUU-UUUU-UUUU"))
        assertEquals("1100" + "A".repeat(12), WalletCode.normalize("ilo0" + "a".repeat(12)))
    }
}

class WalletRowsTest {

    @Test
    fun walletInfoByColumnNameInAnyOrder() {
        val info = WalletInfo.fromRow(
            listOf("balance", "spent", "code", "starter", "purchased", "refunded", "updated_at", "future_column"),
            listOf(7L, 3L, "NENTQAXBNENTQAXB", 10L, 0L, 0L, "2026-09-15T15:00:00Z", "ignored"),
        )!!
        assertEquals("NENTQAXBNENTQAXB", info.code)
        assertEquals("NENT-QAXB-NENT-QAXB", info.codeGrouped)
        assertEquals(Turns.whole(7), info.balance)
        assertEquals(Turns.whole(3), info.spent)
        assertEquals(Turns.whole(10), info.starter)
        assertNull(WalletInfo.fromRow(listOf("balance"), listOf(1L)))
        assertEquals(Turns.whole(5), WalletInfo.fromRow(listOf("code", "balance"), listOf("X", "5"))!!.balance)
    }

    @Test
    fun exactAmountsSurviveRefreshAndPackRedemption() {
        val wallet = WalletInfo.fromJson(Json.parseToJsonElement(
            """{"code":"X","balance":0,"balance_credits":500,"spent":10,"spent_credits":9500,"adjusted":1}"""
        ).jsonObject)!!
        assertEquals("0.5", wallet.balance.toString())
        assertEquals("1 AI action", wallet.balance.actionCount)
        assertEquals("9.5", wallet.spent.toString())
        assertEquals("1", wallet.adjusted.toString())
        assertEquals(WalletFlow.Level.LOW, WalletFlow.level(wallet.balance))
        assertEquals(WalletFlow.Level.EMPTY, WalletFlow.level(Turns(499)))
        assertEquals("0.499", Turns(499).toString())
        val result = RedeemResult.fromJson(Json.parseToJsonElement(
            """{"ok":1,"credits_added":50,"balance":50,"balance_credits":50500}"""
        ).jsonObject)
        assertEquals(50L, result.creditsAdded)
        assertEquals("50.5", result.balance.toString())
        assertEquals("101 AI actions", result.balance?.actionCount)
    }

    @Test
    fun productsSkipBlankSkus() {
        val products = Product.fromRows(
            listOf("channel", "sku", "credits"),
            listOf(listOf("play", "credits_100", 100L), listOf("play", " ", 5L), listOf("appstore", "x.credits_100", "100")),
        )
        assertEquals(listOf(Product("play", "credits_100", 100), Product("appstore", "x.credits_100", 100)), products)
        assertEquals(emptyList<Product>(), Product.fromRows(listOf("nope"), listOf(listOf("x"))))
    }

    @Test
    fun redeemRows() {
        val ok = RedeemResult.fromRow(
            listOf("ok", "credits_added", "balance", "error", "error_kind"),
            listOf(1L, 100L, 107L, null, null),
        )
        assertTrue(ok.ok)
        assertEquals(100L, ok.creditsAdded)
        assertEquals(Turns.whole(107), ok.balance)
        assertFalse(ok.pending)

        val pending = RedeemResult.fromRow(
            listOf("ok", "credits_added", "balance", "error", "error_kind"),
            listOf(0L, 0L, 7L, "payment pending", "pending"),
        )
        assertFalse(pending.ok)
        assertTrue(pending.pending)
        assertEquals("payment pending", pending.error)
    }

    @Test
    fun actRowCarriesTheWalletFields() {
        val refused = PlanJson.reply(
            listOf("plan", "req_id", "error", "error_kind", "balance", "charged", "provider", "model", "tokens_in", "tokens_out", "duration_ms"),
            listOf(null, "01J8Z6K9Q0V6X4R2P8N3M7T5W1", "no credits", "no_credits", 0L, 0L, "anthropic", "claude-opus-5", 0L, 0L, 0L),
        )
        assertNull(refused.plan)
        assertEquals(PlanJson.NO_CREDITS, refused.errorKind)
        assertEquals(Turns.whole(0), refused.balance)
        assertFalse(refused.charged)

        val charged = PlanJson.reply(
            listOf("plan", "error", "error_kind", "balance", "charged", "provider", "model"),
            listOf(null, "boom", "provider", 9L, 1L, "x", "y"),
        )
        assertEquals("provider", charged.errorKind)
        assertEquals(Turns.whole(9), charged.balance)
        assertTrue(charged.charged)

        // An older service: no wallet columns at all.
        val old = PlanJson.reply(listOf("plan", "error", "provider", "model"), listOf(null, "boom", "x", "y"))
        assertNull(old.errorKind)
        assertNull(old.balance)
        assertFalse(old.charged)
    }

    @Test
    fun theGatewaysJsonObjectsDecodeLikeTheRows() {
        val wallet = WalletInfo.fromJson(Json.parseToJsonElement(
            """{"ok":1,"code":"NENTQAXBNENTQAXB","balance":7,"starter":10,"purchased":0,"spent":3,"refunded":0,"adjusted":0,"reserved":0,"updated_at":"2026-12-05T10:00:00Z"}""",
        ).jsonObject)!!
        assertEquals("NENT-QAXB-NENT-QAXB", wallet.codeGrouped)
        assertEquals(Turns.whole(7), wallet.balance)
        assertEquals(Turns.whole(10), wallet.starter)
        assertEquals(Turns.whole(3), wallet.spent)
        assertEquals("2026-12-05T10:00:00Z", wallet.updatedAt)
        assertNull(WalletInfo.fromJson(Json.parseToJsonElement("""{"ok":0,"error":"x","error_kind":"not_allowed"}""").jsonObject))

        val packs = Product.fromJson(Json.parseToJsonElement(
            """{"ok":1,"products":[{"channel":"play","sku":"turns_50","credits":50},{"channel":"play","sku":"","credits":1},{"channel":"play","sku":"turns_200","credits":"200"}]}""",
        ).jsonObject)
        assertEquals(listOf(Product("play", "turns_50", 50), Product("play", "turns_200", 200)), packs)
        assertTrue(Product.fromJson(Json.parseToJsonElement("""{"ok":1}""").jsonObject).isEmpty())

        val credited = RedeemResult.fromJson(Json.parseToJsonElement("""{"ok":1,"credits_added":50,"balance":57}""").jsonObject)
        assertTrue(credited.ok)
        assertEquals(50L, credited.creditsAdded)
        assertEquals(Turns.whole(57), credited.balance)
        val refused = RedeemResult.fromJson(Json.parseToJsonElement("""{"ok":0,"credits_added":0,"balance":null,"error":"not a purchase","error_kind":"invalid_token"}""").jsonObject)
        assertFalse(refused.ok)
        assertNull(refused.balance)
        assertEquals("invalid_token", refused.errorKind)
        assertEquals("not a purchase", refused.error)
    }
}
