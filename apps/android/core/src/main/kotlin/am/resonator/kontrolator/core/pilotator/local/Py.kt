//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  Py.kt
//
//  Python's value semantics, where the planner depends on them.
//
//  The service's planner (pilotator/schema.py, planner.py) is the reference, and
//  its behaviour leans on Python in places a straight Kotlin rewrite gets
//  wrong: `int(12.9)` is 12 and `int("250")` is 250, a missing key and a JSON
//  null differ, `"false"` is truthy, strings slice by code point, and drop
//  reasons quote values with `repr`. These helpers reproduce exactly those,
//  and the golden cases (pilotator/testdata/planner_golden.json) hold them to it.

package am.resonator.kontrolator.core.pilotator.local

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

internal object Py {

    /** `bool(value)` — null, false, 0, "" and empty containers are false. */
    fun truthy(value: JsonElement?): Boolean = when (value) {
        null, JsonNull -> false
        is JsonArray -> value.isNotEmpty()
        is JsonObject -> value.isNotEmpty()
        is JsonPrimitive -> when {
            value.isString -> value.content.isNotEmpty()
            value.booleanOrNull != null -> value.booleanOrNull!!
            else -> value.doubleOrNull?.let { it != 0.0 } ?: true
        }
    }

    /** `value or default` */
    fun or(value: JsonElement?, default: JsonElement): JsonElement = if (truthy(value)) value!! else default

    /** `str(value)`, with a Kotlin null standing for Python's None. */
    fun str(value: JsonElement?): String = when (value) {
        null, JsonNull -> "None"
        is JsonPrimitive -> when {
            value.isString -> value.content
            value.booleanOrNull != null -> if (value.booleanOrNull!!) "True" else "False"
            else -> number(value)
        }
        else -> repr(value)
    }

    /**
     * `int(value)`, or null where Python raises (TypeError / ValueError).
     * Numbers truncate toward zero; strings must be an optionally signed
     * integer with surrounding whitespace; booleans are 1 and 0.
     */
    fun int(value: JsonElement?): Long? = when (value) {
        null, JsonNull, is JsonArray, is JsonObject -> null
        is JsonPrimitive -> when {
            value.isString -> value.content.trim().let { s ->
                if (Regex("[+-]?[0-9]+").matches(s)) s.toBigInteger().coerceToLong() else null
            }
            value.booleanOrNull != null -> if (value.booleanOrNull!!) 1 else 0
            value.longOrNull != null -> value.longOrNull
            else -> value.doubleOrNull?.takeIf { it.isFinite() }?.let { d ->
                if (d >= Long.MAX_VALUE) Long.MAX_VALUE else if (d <= Long.MIN_VALUE) Long.MIN_VALUE else d.toLong()
            }
        }
    }

    private fun java.math.BigInteger.coerceToLong(): Long = when {
        this > java.math.BigInteger.valueOf(Long.MAX_VALUE) -> Long.MAX_VALUE
        this < java.math.BigInteger.valueOf(Long.MIN_VALUE) -> Long.MIN_VALUE
        else -> toLong()
    }

    /** `s[:n]` — by code point, not UTF-16 unit. */
    fun take(s: String, n: Int): String {
        if (n <= 0) return ""
        if (s.length <= n) return s
        var count = 0
        var i = 0
        while (i < s.length && count < n) {
            i += Character.charCount(s.codePointAt(i))
            count++
        }
        return s.substring(0, i)
    }

    /** `len(s)` — code points. */
    fun len(s: String): Int = s.codePointCount(0, s.length)

    /** `s.strip()` */
    fun strip(s: String): String = s.trim { it.isWhitespace() }

    /** `repr(value)` for what JSON can hold. */
    fun repr(value: JsonElement?): String = when (value) {
        null, JsonNull -> "None"
        is JsonArray -> value.joinToString(", ", "[", "]") { repr(it) }
        is JsonObject -> value.entries.joinToString(", ", "{", "}") { (k, v) -> "${reprString(k)}: ${repr(v)}" }
        is JsonPrimitive -> if (value.isString) reprString(value.content) else str(value)
    }

    /** `repr(s)` for a str: Python's quote choice and escapes. */
    fun reprString(s: String): String {
        val quote = if (s.contains('\'') && !s.contains('"')) '"' else '\''
        val out = StringBuilder().append(quote)
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            i += Character.charCount(cp)
            when {
                cp == quote.code -> out.append('\\').append(quote)
                cp == '\\'.code -> out.append("\\\\")
                cp == '\t'.code -> out.append("\\t")
                cp == '\n'.code -> out.append("\\n")
                cp == '\r'.code -> out.append("\\r")
                !printable(cp) -> out.append(
                    when {
                        cp < 0x100 -> "\\x%02x".format(cp)
                        cp < 0x10000 -> "\\u%04x".format(cp)
                        else -> "\\U%08x".format(cp)
                    },
                )
                else -> out.appendCodePoint(cp)
            }
        }
        return out.append(quote).toString()
    }

    private fun printable(cp: Int): Boolean {
        if (cp == ' '.code) return true
        return when (Character.getType(cp)) {
            Character.CONTROL.toInt(), Character.FORMAT.toInt(), Character.SURROGATE.toInt(),
            Character.PRIVATE_USE.toInt(), Character.UNASSIGNED.toInt(),
            Character.LINE_SEPARATOR.toInt(), Character.PARAGRAPH_SEPARATOR.toInt(),
            Character.SPACE_SEPARATOR.toInt() -> false
            else -> true
        }
    }

    private fun number(value: JsonPrimitive): String {
        value.longOrNull?.let { return it.toString() }
        // An integer literal is an int to Python's json, however long.
        if (INT_LITERAL.matches(value.content)) return java.math.BigInteger(value.content).toString()
        return jsonFloat(value.content)?.let { reprFloat(it) } ?: value.content
    }

    private val INT_LITERAL = Regex("-?[0-9]+")

    /** A non-integer JSON number as Python's json reads it — NaN and ±Infinity included. */
    private fun jsonFloat(content: String): Double? = when (content) {
        "NaN" -> Double.NaN
        "Infinity" -> Double.POSITIVE_INFINITY
        "-Infinity" -> Double.NEGATIVE_INFINITY
        else -> content.toDoubleOrNull()
    }

    // float()'s string grammar: optional sign, digits with single underscores
    // between them, an optional point and exponent — or inf/infinity/nan.
    private val FLOAT_STRING = Regex(
        "[+-]?(?:(?:[0-9](?:_?[0-9])*)?\\.[0-9](?:_?[0-9])*|[0-9](?:_?[0-9])*\\.?)(?:[eE][+-]?[0-9](?:_?[0-9])*)?",
    )
    private val FLOAT_WORD = Regex("([+-]?)(inf|infinity|nan)", RegexOption.IGNORE_CASE)

    /**
     * `float(value)`, or null where Python raises (TypeError / ValueError).
     * Booleans are 1.0 and 0.0; strings follow float()'s own grammar (Java's
     * parseDouble is wider: it takes "0x1p3" and "1d", Python takes neither).
     */
    fun float(value: JsonElement?): Double? = when (value) {
        null, JsonNull, is JsonArray, is JsonObject -> null
        is JsonPrimitive -> when {
            value.isString -> strip(value.content).let { s ->
                val word = FLOAT_WORD.matchEntire(s)
                when {
                    word != null -> {
                        val negative = word.groupValues[1] == "-"
                        if (word.groupValues[2].lowercase() == "nan") Double.NaN
                        else if (negative) Double.NEGATIVE_INFINITY else Double.POSITIVE_INFINITY
                    }
                    FLOAT_STRING.matches(s) -> s.replace("_", "").toDouble()
                    else -> null
                }
            }
            value.booleanOrNull != null -> if (value.booleanOrNull!!) 1.0 else 0.0
            INT_LITERAL.matches(value.content) -> java.math.BigInteger(value.content).toDouble()
            else -> jsonFloat(value.content)
        }
    }

    /** `max(a, b)` for floats: the first argument unless the second is greater. */
    fun max(a: Double, b: Double): Double = if (b > a) b else a

    /** `min(a, b)` for floats: the first argument unless the second is less. */
    fun min(a: Double, b: Double): Double = if (b < a) b else a

    /**
     * `repr(x)` for a float: the shortest digits that read back as the same
     * double, fixed notation for exponents -4..15 and `1e-05` / `1.5e+16`
     * outside it, `nan`, `inf`, `-inf`. Computed rather than taken from
     * Double.toString, whose digits and layout differ by JVM and Android release.
     */
    fun reprFloat(d: Double): String {
        if (d.isNaN()) return "nan"
        if (d.isInfinite()) return if (d > 0) "inf" else "-inf"
        if (d == 0.0) return if (1.0 / d < 0) "-0.0" else "0.0"
        val exact = java.math.BigDecimal(d)
        var shortest: java.math.BigDecimal? = null
        for (precision in 1..17) {
            val down = exact.round(java.math.MathContext(precision, java.math.RoundingMode.DOWN))
            val up = exact.round(java.math.MathContext(precision, java.math.RoundingMode.UP))
            val fits = listOf(down, up).filter { it.toDouble() == d }
            if (fits.isEmpty()) continue
            // Both read back: the nearer one, and the even last digit on a tie.
            shortest = fits.minWithOrNull(
                compareBy<java.math.BigDecimal> { (it - exact).abs() }
                    .thenBy { it.unscaledValue().mod(java.math.BigInteger.TWO).toInt() },
            )
            break
        }
        val bd = shortest!!.stripTrailingZeros()
        val digits = bd.unscaledValue().abs().toString()
        val decpt = digits.length - bd.scale()
        val sign = if (d < 0) "-" else ""
        val body = when {
            decpt <= -4 || decpt > 16 -> {
                val exp = decpt - 1
                val mantissa = if (digits.length > 1) digits[0] + "." + digits.substring(1) else digits
                mantissa + "e" + (if (exp < 0) "-" else "+") + kotlin.math.abs(exp).toString().padStart(2, '0')
            }
            decpt <= 0 -> "0." + "0".repeat(-decpt) + digits
            decpt >= digits.length -> digits + "0".repeat(decpt - digits.length) + ".0"
            else -> digits.substring(0, decpt) + "." + digits.substring(decpt)
        }
        return sign + body
    }

    /** A float as the JSON number Python's json.dumps writes for it (`repr`). */
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    fun floatLiteral(d: Double): JsonPrimitive = kotlinx.serialization.json.JsonUnquotedLiteral(reprFloat(d))

    /** `dict.get(key)` with the missing/None distinction kept: missing → [missing]. */
    fun get(obj: JsonElement?, key: String): JsonElement? = (obj as? JsonObject)?.get(key)
}
