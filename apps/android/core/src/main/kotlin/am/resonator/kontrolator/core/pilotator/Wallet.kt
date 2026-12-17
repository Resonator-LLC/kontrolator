//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  Wallet.kt
//
//  The prepaid wallet behind kontrolator AI: each hosted AI request costs
//  half a turn. The rows billing returns for `wallet`, `products` and `redeem` —
//  through the gateway as JSON objects (pilotator/HostedClient.kt) — decoded
//  by name so a newer service can add fields freely, and the wallet-code rule
//  mirrored from the ledger, pinned by pilotator/testdata/wallet_code_vectors.json
//  so the two cannot drift.

package am.resonator.kontrolator.core.pilotator

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** A JSON object as the column/value pair the row decoders take; numbers stay numbers, null is null. */
private fun JsonObject.asRow(): Pair<List<String>, List<Any?>> {
    val columns = keys.toList()
    val values = columns.map { key ->
        when (val v = this[key]) {
            null, JsonNull -> null
            is JsonPrimitive -> if (v.isString) v.content else v.content.toLongOrNull() ?: v.content.toDoubleOrNull() ?: v.content
            else -> v.toString()
        }
    }
    return columns to values
}

/** Exact wallet amounts. The ledger uses 1,000 credits per turn. */
@JvmInline
value class Turns(val credits: Long) {
    val actions: Long get() = credits.coerceAtLeast(0) / ACTION_CREDITS
    val actionCount: String get() = if (actions == 1L) "1 AI action" else "$actions AI actions"
    override fun toString(): String = java.math.BigDecimal.valueOf(credits, 3).stripTrailingZeros().toPlainString()

    companion object {
        const val PER_TURN = 1000L
        const val ACTION_CREDITS = PER_TURN / 2
        fun whole(turns: Long) = Turns(turns * PER_TURN)
        fun fromWire(credits: Long?, legacyTurns: Long?): Turns? =
            credits?.let(::Turns) ?: legacyTurns?.let(::whole)
    }
}

/** The `wallet` row: this phone's balance and the code a person types on the web. */
data class WalletInfo(
    val code: String,
    val balance: Turns,
    val starter: Turns = Turns(0),
    val purchased: Turns = Turns(0),
    val spent: Turns = Turns(0),
    val refunded: Turns = Turns(0),
    val adjusted: Turns = Turns(0),
    val updatedAt: String? = null,
) {
    val codeGrouped: String get() = WalletCode.grouped(code)

    companion object {
        fun fromRow(columns: List<String>, values: List<Any?>): WalletInfo? {
            val row = columns.zip(values).toMap()
            fun long(name: String) = (row[name] as? Number)?.toLong() ?: row[name]?.toString()?.toLongOrNull()
            fun amount(name: String) = Turns.fromWire(long("${name}_credits"), long(name)) ?: Turns(0)
            val code = row["code"]?.toString()?.trim().orEmpty()
            if (code.isEmpty()) return null
            return WalletInfo(
                code = code,
                balance = amount("balance"),
                starter = amount("starter"),
                purchased = amount("purchased"),
                spent = amount("spent"),
                refunded = amount("refunded"),
                adjusted = amount("adjusted"),
                updatedAt = row["updated_at"]?.toString(),
            )
        }

        /** The gateway's `/ai/wallet` answer: billing's row as one JSON object. */
        fun fromJson(o: JsonObject): WalletInfo? = o.asRow().let { (c, v) -> fromRow(c, v) }
    }
}

/** One pack on sale in a store: the SKU the store knows and the credits it buys. */
data class Product(val channel: String, val sku: String, val credits: Long) {
    companion object {
        fun fromRows(columns: List<String>, rows: List<List<Any?>>): List<Product> {
            val channel = columns.indexOf("channel")
            val sku = columns.indexOf("sku")
            val credits = columns.indexOf("credits")
            if (sku < 0) return emptyList()
            return rows.mapNotNull { row ->
                fun cell(i: Int): Any? = if (i >= 0 && i < row.size) row[i] else null
                val s = cell(sku)?.toString()?.trim().orEmpty()
                if (s.isEmpty()) return@mapNotNull null
                Product(
                    channel = cell(channel)?.toString().orEmpty(),
                    sku = s,
                    credits = (cell(credits) as? Number)?.toLong() ?: cell(credits)?.toString()?.toLongOrNull() ?: 0L,
                )
            }
        }

        /** The gateway's `/ai/products` answer: `{ok, products: [{channel, sku, credits}]}`. */
        fun fromJson(o: JsonObject): List<Product> {
            val rows = (o["products"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
            val columns = listOf("channel", "sku", "credits")
            return fromRows(columns, rows.map { r -> val (c, v) = r.asRow(); columns.map { k -> c.indexOf(k).takeIf { it >= 0 }?.let(v::get) } })
        }
    }
}

/** The `redeem` row. `ok` with zero added means the purchase was already credited (a replay). */
data class RedeemResult(
    val ok: Boolean,
    val creditsAdded: Long,
    val balance: Turns?,
    val error: String?,
    val errorKind: String?,
) {
    val pending: Boolean get() = errorKind == "pending"

    companion object {
        fun fromRow(columns: List<String>, values: List<Any?>): RedeemResult {
            val row = columns.zip(values).toMap()
            fun long(name: String) = (row[name] as? Number)?.toLong() ?: row[name]?.toString()?.toLongOrNull()
            return RedeemResult(
                ok = (long("ok") ?: 0L) == 1L,
                creditsAdded = long("credits_added") ?: 0L,
                balance = Turns.fromWire(long("balance_credits"), long("balance")),
                error = row["error"]?.toString()?.takeIf { it.isNotBlank() },
                errorKind = row["error_kind"]?.toString()?.takeIf { it.isNotBlank() },
            )
        }

        /** The gateway's `/ai/redeem` answer: billing's row as one JSON object. */
        fun fromJson(o: JsonObject): RedeemResult = o.asRow().let { (c, v) -> fromRow(c, v) }
    }
}

/**
 * The wallet code as a person reads and types it: Crockford base32, 16
 * characters, shown in groups of four. Reading back forgives the usual
 * confusions (I and L are 1, O is 0) and any separators.
 */
object WalletCode {
    const val LENGTH = 16
    const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"

    /** The 16-character code, or null if the text is not one. */
    fun normalize(text: String?): String? {
        if (text == null) return null
        val out = StringBuilder()
        for (raw in text.uppercase()) {
            if (raw in " -_.\t\n\r") continue
            val c = when (raw) {
                'I', 'L' -> '1'
                'O' -> '0'
                else -> raw
            }
            if (c !in ALPHABET) return null
            out.append(c)
        }
        return out.toString().takeIf { it.length == LENGTH }
    }

    fun grouped(code: String): String = code.chunked(4).joinToString("-")
}
