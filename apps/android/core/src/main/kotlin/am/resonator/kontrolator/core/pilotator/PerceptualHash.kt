//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  PerceptualHash.kt
//
//  "Did anything happen?" — the one question a camera-driven pilotator could not
//  ask itself until now.
//
//  A dead step and a slow one look identical in a single photograph. Comparing
//  consecutive frames is what separates them, and on 2026-09-12 that
//  distinction was the difference between a line of text and a two-hour hunt
//  for a pointer that was never moving.
//
//  dHash rather than a checksum: the input is a hand-held photo of a screen,
//  so two frames of an unchanged display differ in every pixel through camera
//  shake, exposure drift and JPEG requantisation. dHash compares the direction
//  of brightness change between adjacent pixels of a tiny grayscale rescale,
//  which survives all three.
//
//  Pure functions on purpose: the app module has no unit-test source set, so
//  anything that needs a test lives in core.
//
//  PRIVACY. The hash is derived from an image the product promises never to
//  persist, and a fingerprint of a screen is durable even though it
//  cannot be turned back into content. It lives in memory for the length of
//  one task and goes no further: never to disk, never to a log, and never onto
//  the wire — the request carries only whether the screen moved.

package am.resonator.kontrolator.core.pilotator

object PerceptualHash {

    // 17x16, not the classic 9x8. Measured 2026-09-15 on a Steam Deck running
    // Baba Is You: Baba walked several tiles and pushed a word block, and a 9x8
    // hash scored it distance 2 of 64 — under the threshold — while camera
    // noise on a still screen scored 1. The phone told the model the screen
    // was UNCHANGED, the model believed it over its own eyes, and it asked a
    // person to fix the game's focus. At 17x16 the same pair scored 7 against
    // noise at 1. One pair each, so the grid is a better instrument, not a
    // proven one — which is why "unchanged" is only ever sent as a hint.
    const val WIDTH = 17
    const val HEIGHT = 16

    /**
     * Distance at or below which two frames are "the same screen".
     *
     * Calibrated against fixtures, not taste: the tests pin both sides of it
     * with a hand-shake frame, a one-pixel shift and an exposure change on one
     * side, and a real change on the other.
     */
    const val SAME_SCREEN_DISTANCE = 3

    /**
     * Brightness difference (0-255) below which two neighbouring cells count as
     * the same. Large enough to swallow exposure drift and JPEG ringing on a
     * flat area, small enough that real edges — a window border, a dialog, a
     * changed row of a list — are still well above it.
     */
    const val DEADBAND = 6

    /**
     * (WIDTH-1) x HEIGHT bits from a [WIDTH] x [HEIGHT] grayscale rescale: one
     * bit per adjacent pair, set when the left cell is brighter. Packed into
     * [LongArray] words because 256 bits do not fit a Long.
     *
     * [pixels] is row-major ARGB, as `Bitmap.getPixels` returns it.
     */
    val BITS: Int get() = (WIDTH - 1) * HEIGHT

    fun of(pixels: IntArray, width: Int, height: Int): LongArray {
        require(width > 0 && height > 0) { "empty image" }
        require(pixels.size >= width * height) { "pixels shorter than $width x $height" }

        // AVERAGE each cell rather than sampling one pixel from it. Sampling
        // was tried first and inverted the result: on the large flat areas a
        // screen is mostly made of, the comparison was decided by sensor noise,
        // so two photos of a still screen scored FURTHER apart than a photo of
        // a window opening. Averaging over a cell is what makes noise cancel.
        val cell = IntArray(WIDTH * HEIGHT)
        for (row in 0 until HEIGHT) {
            val y0 = row * height / HEIGHT
            val y1 = (((row + 1) * height / HEIGHT).coerceAtLeast(y0 + 1)).coerceAtMost(height)
            for (column in 0 until WIDTH) {
                val x0 = column * width / WIDTH
                val x1 = (((column + 1) * width / WIDTH).coerceAtLeast(x0 + 1)).coerceAtMost(width)
                var sum = 0L
                var count = 0
                for (y in y0 until y1) {
                    val base = y * width
                    for (x in x0 until x1) {
                        sum += luminance(pixels[base + x])
                        count++
                    }
                }
                cell[row * WIDTH + column] = if (count == 0) 0 else (sum / count).toInt()
            }
        }

        val bits = LongArray((BITS + 63) / 64)
        var bit = 0
        for (row in 0 until HEIGHT) {
            for (column in 1 until WIDTH) {
                val left = cell[row * WIDTH + column - 1]
                val right = cell[row * WIDTH + column]
                // A DEADBAND, which plain dHash does not have. Without it, two
                // cells of the same flat colour compare on their last bit of
                // rounding, so the answer is a coin flip that noise re-tosses
                // every frame. "Not meaningfully brighter" has to be a stable
                // answer, not an arbitrary one.
                if (left - right > DEADBAND) bits[bit ushr 6] = bits[bit ushr 6] or (1L shl (bit and 63))
                bit++
            }
        }
        return bits
    }

    /** Hamming distance: how many of the comparisons disagree. */
    fun distance(a: LongArray, b: LongArray): Int {
        require(a.size == b.size) { "hashes of different sizes" }
        var d = 0
        for (i in a.indices) d += java.lang.Long.bitCount(a[i] xor b[i])
        return d
    }

    fun isSameScreen(a: LongArray, b: LongArray): Boolean = distance(a, b) <= SAME_SCREEN_DISTANCE

    private fun luminance(argb: Int): Int {
        val r = (argb shr 16) and 0xFF
        val g = (argb shr 8) and 0xFF
        val b = argb and 0xFF
        // Rec. 601, integer: green dominates perceived brightness.
        return (r * 299 + g * 587 + b * 114) / 1000
    }
}
