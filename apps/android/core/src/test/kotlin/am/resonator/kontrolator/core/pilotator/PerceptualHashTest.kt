//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.

package am.resonator.kontrolator.core.pilotator

import kotlin.random.Random
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/**
 * The threshold is the only interesting number here, and it is calibrated
 * against synthetic frames rather than chosen by taste: a hand-held photo of a
 * screen differs in every pixel between two shots of the same unchanged
 * display, so "identical" has to survive shake, exposure drift and
 * requantisation while a real change still crosses.
 */
class PerceptualHashTest {

    private val w = 160
    private val h = 120

    /** A synthetic "screen": bands and a window, deterministic. */
    private fun screen(
        shiftX: Int = 0,
        shiftY: Int = 0,
        brightness: Int = 0,
        noise: Int = 0,
        window: Boolean = false,
        seed: Int = 7,
    ): IntArray {
        val random = Random(seed)
        val pixels = IntArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val sx = x + shiftX
                val sy = y + shiftY
                var value = when {
                    sy < h / 4 -> 30
                    sy < h / 2 -> 110
                    sx < w / 2 -> 200
                    else -> 70
                }
                if (window && sx in (w / 4)..(3 * w / 4) && sy in (h / 3)..(2 * h / 3)) value = 240
                value += brightness
                if (noise > 0) value += random.nextInt(-noise, noise + 1)
                val v = value.coerceIn(0, 255)
                pixels[y * w + x] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
            }
        }
        return pixels
    }

    private fun hash(pixels: IntArray) = PerceptualHash.of(pixels, w, h)

    @Test
    fun theSameFrameIsDistanceZero() {
        assertEquals(0, PerceptualHash.distance(hash(screen()), hash(screen())))
    }

    @Test
    fun handShakeIsStillTheSameScreen() {
        val still = hash(screen())
        val shaken = hash(screen(shiftX = 1, shiftY = 1, noise = 3))
        assertTrue("a one-pixel shake read as a change would make every step look like progress " +
                "(distance was ${PerceptualHash.distance(still, shaken)})", PerceptualHash.isSameScreen(still, shaken))
    }

    @Test
    fun autoExposureDriftIsStillTheSameScreen() {
        val a = hash(screen())
        val b = hash(screen(brightness = 18))
        assertTrue("dHash compares neighbours, so a uniform brightness change must not register " +
                "(distance was ${PerceptualHash.distance(a, b)})", PerceptualHash.isSameScreen(a, b))
    }

    @Test
    fun sensorNoiseIsStillTheSameScreen() {
        val a = hash(screen())
        val b = hash(screen(noise = 6, seed = 99))
        assertTrue("distance was ${PerceptualHash.distance(a, b)}", PerceptualHash.isSameScreen(a, b))
    }

    @Test
    fun aWindowOpeningIsAChange() {
        val before = hash(screen())
        val after = hash(screen(window = true))
        assertTrue("a real change must cross the threshold (distance was ${PerceptualHash.distance(before, after)})", !PerceptualHash.isSameScreen(before, after))
    }

    @Test
    fun theGridIsFineEnoughToSeeASmallSprite() {
        // Not an implementation detail: the threshold is meaningless if the
        // number of comparisons moves under it. 9x8 (64 bits) scored a Baba Is
        // You character walking several tiles as distance 2 — "unchanged".
        assertEquals(17, PerceptualHash.WIDTH)
        assertEquals(16, PerceptualHash.HEIGHT)
        assertEquals(256, PerceptualHash.BITS)
    }

    @Test
    fun aSmallSpriteMovingIsAChange() {
        // The Steam Deck failure as a fixture: a small bright block moves on a
        // dark field — a game character one tile over. It must not read as the
        // same screen.
        fun field(spriteX: Int): IntArray {
            val px = IntArray(w * h) { (0xFF shl 24) or 0x101010 }
            for (y in 40 until 52) for (x in spriteX until spriteX + 12) {
                px[y * w + x] = (0xFF shl 24) or 0xF0F0F0
            }
            return px
        }
        val a = PerceptualHash.of(field(40), w, h)
        val b = PerceptualHash.of(field(64), w, h)
        assertTrue("distance was ${PerceptualHash.distance(a, b)}", !PerceptualHash.isSameScreen(a, b))
    }
}
