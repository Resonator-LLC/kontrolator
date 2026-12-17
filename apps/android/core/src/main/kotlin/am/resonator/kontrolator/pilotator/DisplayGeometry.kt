// SPDX-License-Identifier: Apache-2.0
package am.resonator.kontrolator.pilotator

import kotlin.math.*

data class Corner(val x: Double, val y: Double) {
    operator fun plus(b: Corner) = Corner(x + b.x, y + b.y)

    operator fun minus(b: Corner) = Corner(x - b.x, y - b.y)

    operator fun times(t: Double) = Corner(x * t, y * t)

    fun cross(b: Corner) = x * b.y - y * b.x

    fun dot(b: Corner) = x * b.x + y * b.y

    fun length() = hypot(x, y)
}

enum class DisplayRatio(val label: String, val value: Double) {
    AUTO("Auto", 0.0),
    WIDE("16:9", 16.0 / 9),
    LAPTOP("16:10", 1.6),
    CLASSIC("4:3", 4.0 / 3),
    ULTRAWIDE("21:9", 21.0 / 9),
}

object DisplayGeometry {
    // All coordinates are in the upright still, clockwise from the top left.
    fun ordered(points: List<Corner>): List<Corner> {
        val center = points.reduce(Corner::plus) * 0.25
        val ring = points.sortedBy { atan2(it.y - center.y, it.x - center.x) }
        val first =
            ring.indices.minBy { i ->
                val a = ring[i]
                val b = ring[(i + 1) % 4]
                (a.y + b.y) / 2
            }
        return List(4) { ring[(it + first) % 4] }
    }

    fun valid(q: List<Corner>, width: Int, height: Int): Boolean {
        if (
            q.size != 4 ||
                q.any { it.x !in 0.0..width.toDouble() || it.y !in 0.0..height.toDouble() }
        )
            return false
        val edges = List(4) { q[(it + 1) % 4] - q[it] }
        return q.indices.all {
            val a = edges[it]
            val b = edges[(it + 1) % 4]
            a.length() > min(width, height) * 0.05 && a.cross(b) > 0.20 * a.length() * b.length()
        } && q.indices.sumOf { q[it].cross(q[(it + 1) % 4]) } > width * height * 0.10
    }

    fun distance(a: List<Corner>, b: List<Corner>) = a.indices.maxOf { (a[it] - b[it]).length() }

    // Recover the two columns of the unit-square homography in centred image
    // coordinates. Orthogonal sides constrain focal length except near frontal views.
    fun estimate(q: List<Corner>, width: Int, height: Int): Double {
        val (a, b, c, d) = q.map { it - Corner(width * 0.5, height * 0.5) }
        val u = b - c
        val v = d - c
        val w = a - b + c - d
        val g = w.cross(v) / u.cross(v)
        val h = u.cross(w) / u.cross(v)
        val x = b * (1 + g) - a
        val y = d * (1 + h) - a
        val scale = max(width, height).toDouble()
        val f2 = -x.dot(y) / (g * h)
        val focalSquared =
            if (abs(g * h) > 0.002 && f2 in (0.4 * scale).pow(2)..(1.6 * scale).pow(2)) f2
            else (0.75 * scale).pow(2)
        return sqrt((x.dot(x) + g * g * focalSquared) / (y.dot(y) + h * h * focalSquared))
    }

    fun ratio(q: List<Corner>, width: Int, height: Int, preset: DisplayRatio): Double {
        if (preset != DisplayRatio.AUTO) return preset.value
        val estimate = estimate(q, width, height)
        return DisplayRatio.entries.drop(1).minBy { abs(ln(it.value / estimate)) }.value
    }
}
