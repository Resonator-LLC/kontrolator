// SPDX-License-Identifier: Apache-2.0
package am.resonator.kontrolator.pilotator

import android.graphics.Bitmap
import android.os.SystemClock
import kotlin.math.*
import org.opencv.android.OpenCVLoader
import org.opencv.android.Utils
import org.opencv.core.*
import org.opencv.imgproc.Imgproc

enum class Correction {
    OFF,
    AUTOMATIC,
    MANUAL,
}

data class Calibration(
    val mode: Correction = Correction.OFF,
    val ratio: DisplayRatio = DisplayRatio.AUTO,
    val corners: List<Corner> = emptyList(),
    val width: Int = 0,
    val height: Int = 0,
)

data class Detection(
    val corners: List<Corner> = emptyList(),
    val confidence: Double = 0.0,
    val status: String = "off",
    val millis: Double = 0.0,
    val aspect: Double = 0.0,
    val supportedEdges: Int = if (corners.isEmpty()) 0 else 4,
)

class Perspective {
    companion object {
        private val available by lazy { OpenCVLoader.initLocal() }
    }

    private var last: Calibration? = null
    private var previous = emptyList<Corner>()

    // Mats belong to one capture. Never retain camera pixels in the detector.
    @Synchronized
    fun correct(
        source: Bitmap,
        settings: Calibration,
        cropOnly: Boolean = false,
        reference: List<Corner>? = null,
    ): Pair<Bitmap, Detection> {
        if (settings != last) {
            previous = emptyList()
            last = settings
        }
        if (settings.mode == Correction.OFF) return source to Detection()
        val start = SystemClock.elapsedRealtimeNanos()
        val memory = mutableListOf<Mat>()
        fun <T : Mat> T.keep(): T = also { memory.add(it) }
        val w = source.width
        val h = source.height
        val result =
            try {
                check(available)
                val rgba = Mat().keep()
                Utils.bitmapToMat(source, rgba)
                val gray = Mat().keep()
                Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
                val detection =
                    when {
                        reference != null -> Detection(reference, 1.0, "reference")
                        settings.mode == Correction.MANUAL -> {
                            val q = settings.corners
                            if (
                                settings.width == w &&
                                    settings.height == h &&
                                    DisplayGeometry.valid(q, w, h) &&
                                    supported(gray, q)
                            )
                                Detection(q, 1.0, "manual")
                            else Detection(status = "recalibrate")
                        }
                        // Automatic needs the display's ratio: without it a bright
                        // 4:3 window on a dark 16:10 desktop is indistinguishable
                        // from a 4:3 display, and the phone check showed the
                        // detector cropping to such a window with 0.88 confidence.
                        settings.ratio == DisplayRatio.AUTO -> Detection(status = "ratio")
                        else -> detect(gray, previous, settings.ratio)
                    }
                val q = detection.corners
                if (q.isEmpty()) source to detection
                else {
                    require(DisplayGeometry.valid(q, w, h))
                    val aspect = DisplayGeometry.ratio(q, w, h, settings.ratio)
                    if (cropOnly) {
                        val left = floor(q.minOf { it.x }).toInt()
                        val top = floor(q.minOf { it.y }).toInt()
                        Bitmap.createBitmap(
                            source,
                            left,
                            top,
                            ceil(q.maxOf { it.x }).toInt() - left,
                            ceil(q.maxOf { it.y }).toInt() - top,
                        ) to detection.copy(status = "crop")
                    } else {
                        val ow = max(w, h).coerceAtMost(FrameEncoding.LONG_EDGE)
                        val oh = (ow / aspect).roundToInt()
                        val src = MatOfPoint2f(*q.map { Point(it.x, it.y) }.toTypedArray()).keep()
                        val dst =
                            MatOfPoint2f(
                                    Point(),
                                    Point(ow - 1.0, 0.0),
                                    Point(ow - 1.0, oh - 1.0),
                                    Point(0.0, oh - 1.0),
                                )
                                .keep()
                        val matrix = Imgproc.getPerspectiveTransform(src, dst).keep()
                        val out = Mat().keep()
                        Imgproc.warpPerspective(
                            rgba,
                            out,
                            matrix,
                            Size(ow.toDouble(), oh.toDouble()),
                            Imgproc.INTER_LINEAR,
                        )
                        val bitmap = Bitmap.createBitmap(ow, oh, Bitmap.Config.ARGB_8888)
                        Utils.matToBitmap(out, bitmap)
                        bitmap to detection.copy(aspect = aspect)
                    }
                }
            } catch (_: RuntimeException) {
                source to Detection(status = "unavailable")
            } catch (_: LinkageError) {
                source to Detection(status = "unavailable")
            } finally {
                memory.forEach { it.release() }
            }
        previous = result.second.corners
        return result.first to
            result.second.copy(millis = (SystemClock.elapsedRealtimeNanos() - start) / 1e6)
    }

    private fun supported(gray: Mat, corners: List<Corner>): Boolean {
        val pixels = Pixels(gray)
        return corners.indices.all { i ->
            pixels.edge(corners[i], corners[(i + 1) % 4], manual = true) != null
        }
    }

    private fun detect(gray: Mat, prior: List<Corner>, ratio: DisplayRatio): Detection {
        val w = gray.cols()
        val h = gray.rows()
        val scale = min(1.0, 800.0 / max(w, h))
        val small = Mat()
        val edges = Mat()
        val hierarchy = Mat()
        val kernel = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(3.0, 3.0))
        val contours = ArrayList<MatOfPoint>()
        val regions = ArrayList<MatOfPoint>()
        val curve = MatOfPoint2f()
        val approx = MatOfPoint2f()
        val pixels by lazy { Pixels(gray) }
        val hull = MatOfInt()
        val candidates = mutableListOf<Detection>()
        var supportedEdges = 0
        try {
            Imgproc.resize(gray, small, Size(), scale, scale, Imgproc.INTER_AREA)
            Imgproc.GaussianBlur(small, small, Size(3.0, 3.0), 0.7)
            val smooth = Pixels(small)
            Imgproc.Canny(small, edges, 12.0, 31.0)
            Imgproc.morphologyEx(edges, edges, Imgproc.MORPH_CLOSE, kernel)
            Imgproc.findContours(
                edges,
                contours,
                hierarchy,
                Imgproc.RETR_LIST,
                Imgproc.CHAIN_APPROX_SIMPLE,
            )
            // A corner icon or mouse pointer can join the two Canny edges.
            // Also propose the connected active area inside the dark bezel.
            // Both sources must pass the same four-sided gradient test.
            Imgproc.GaussianBlur(small, small, Size(5.0, 5.0), 1.0)
            val range = Core.minMaxLoc(small)
            val level = range.minVal + 0.42 * (range.maxVal - range.minVal)
            Imgproc.threshold(small, edges, level, 255.0, Imgproc.THRESH_BINARY)
            Imgproc.findContours(
                edges,
                regions,
                hierarchy,
                Imgproc.RETR_LIST,
                Imgproc.CHAIN_APPROX_SIMPLE,
            )
            fun evaluate(proposals: List<MatOfPoint>, dark: Boolean, shadow: Boolean = false) {
                val minArea = small.total() * 0.05
                for (contour in proposals) {
                    val areaPx = Imgproc.contourArea(contour)
                    if (areaPx < minArea) continue
                    if (shadow) {
                        // Reflections can split the interior. Use the hull only to
                        // propose corners and require real gradients on all sides.
                        if (areaPx < small.total() * 0.20) continue
                        Imgproc.convexHull(contour, hull)
                        val points = contour.toArray()
                        curve.fromArray(*hull.toArray().map { points[it] }.toTypedArray())
                        if (areaPx < Imgproc.contourArea(curve) * 0.75) continue
                    } else contour.convertTo(curve, CvType.CV_32F)
                    Imgproc.approxPolyDP(
                        curve,
                        approx,
                        Imgproc.arcLength(curve, true) * 0.018,
                        true,
                    )
                    if (approx.total() != 4L) continue
                    val q =
                        DisplayGeometry.ordered(
                            approx.toArray().map { Corner(it.x / scale, it.y / scale) }
                        )
                    if (!DisplayGeometry.valid(q, w, h)) continue
                    val lines =
                        q.indices.mapNotNull { i ->
                            val a = q[i]
                            val b = q[(i + 1) % 4]
                            if (shadow)
                                smooth.edge(a * scale, b * scale, dark = true, shadow = true)
                            else pixels.edge(a, b, dark = dark)
                        }
                    supportedEdges = max(supportedEdges, lines.size)
                    if (lines.size != 4) continue
                    val refined =
                        lines.indices.map {
                            val point = lines[(it + 3) % 4].intersection(lines[it])
                            if (shadow) point * (1.0 / scale) else point
                        }
                    if (
                        !DisplayGeometry.valid(refined, w, h) ||
                            DisplayGeometry.distance(q, refined) >
                                (if (shadow) 15 / scale else 12.0)
                    )
                        continue
                    val aspect = DisplayGeometry.estimate(refined, w, h)
                    if (aspect !in 1.12..2.85) continue
                    // The operator told us the display's ratio: a bright 4:3
                    // window on a 16:10 laptop is then not the display, however
                    // clean its edges. Seen on the phone check: Automatic cropped
                    // to a white window with 0.85 confidence.
                    if (ratio != DisplayRatio.AUTO && abs(aspect / ratio.value - 1) > 0.12) continue
                    val area = areaPx / small.total()
                    if (dark && area < 0.15) continue
                    val continuity =
                        if (prior.size == 4 && DisplayGeometry.distance(prior, refined) < w * 0.025)
                            0.05
                        else 0.0
                    val score =
                        0.55 * lines.map { it.strength }.average() +
                            0.20 * min(area / 0.32, 1.0) +
                            0.20 * lines.minOf { it.strength } +
                            continuity
                    val candidate = Detection(refined, score.coerceIn(0.0, 1.0), "automatic")
                    val same =
                        candidates.indexOfFirst {
                            DisplayGeometry.distance(it.corners, refined) <
                                (if (shadow) 8 / scale else 8.0)
                        }
                    if (same < 0) candidates.add(candidate)
                    else if (shadow && candidates[same].confidence < score)
                        candidates[same] = candidate
                }
            }
            evaluate(contours + regions, false)
            // A dark desktop can be only slightly brighter than the bezel.
            // Look for a closed dark surround at several black levels. Opening
            // separates the panel from the room through thin gaps or glare.
            // Always, not only when nothing was found: a bright window on a dark
            // desktop is found first and would otherwise be the only candidate,
            // leaving the enclosing rule nothing to prefer the screen over.
            if (range.maxVal - range.minVal > 20) {
                for (cut in listOf(8.0, 12.0, 16.0, 20.0, 24.0, 32.0, 48.0, 64.0)) {
                    regions.forEach { it.release() }
                    regions.clear()
                    Imgproc.threshold(
                        small,
                        edges,
                        range.minVal + cut,
                        255.0,
                        Imgproc.THRESH_BINARY,
                    )
                    Imgproc.morphologyEx(edges, edges, Imgproc.MORPH_OPEN, kernel)
                    Imgproc.findContours(
                        edges,
                        regions,
                        hierarchy,
                        Imgproc.RETR_LIST,
                        Imgproc.CHAIN_APPROX_SIMPLE,
                    )
                    evaluate(regions, true)
                    evaluate(regions, true, shadow = true)
                }
            }
        } finally {
            contours.forEach { it.release() }
            regions.forEach { it.release() }
            listOf(small, edges, hierarchy, curve, approx, kernel, hull).forEach { it.release() }
        }
        // A window lies inside the display, never the other way round: when one
        // candidate encloses another, the inner one is content, not the screen.
        val outer =
            candidates.filter { c ->
                candidates.none { o -> o !== c && encloses(o.corners, c.corners) }
            }
        val best =
            outer.maxByOrNull { it.confidence }
                ?: return Detection(status = "missing", supportedEdges = supportedEdges)
        if (best.confidence < 0.68)
            return Detection(confidence = best.confidence, status = "uncertain")
        if (outer.any { it != best && best.confidence - it.confidence < 0.09 })
            return Detection(confidence = best.confidence, status = "ambiguous")
        return best
    }

    /** True when every corner of [inner] lies inside the convex quad [quad] (clockwise). */
    private fun encloses(quad: List<Corner>, inner: List<Corner>): Boolean {
        if (quad.size != 4 || inner.size != 4) return false
        return inner.all { p ->
            var sign = 0
            for (i in 0 until 4) {
                val a = quad[i]
                val b = quad[(i + 1) % 4]
                val cross = (b.x - a.x) * (p.y - a.y) - (b.y - a.y) * (p.x - a.x)
                val side = if (cross > 0) 1 else if (cross < 0) -1 else 0
                if (side == 0) continue
                if (sign == 0) sign = side else if (sign != side) return false
            }
            true
        }
    }

    private data class Line(val a: Corner, val direction: Corner, val strength: Double) {
        fun intersection(other: Line) =
            a +
                direction *
                    ((other.a - a).cross(other.direction) / direction.cross(other.direction))
    }

    // Fit the active edge rather than the outside of the bezel. Sample normal
    // gradients at full resolution and reject edges supported only by a corner.
    private class Pixels(gray: Mat) {
        val w = gray.cols()
        val h = gray.rows()
        val data = ByteArray(w * h).also { gray.get(0, 0, it) }

        fun read(p: Corner) =
            data[p.y.roundToInt().coerceIn(0, h - 1) * w + p.x.roundToInt().coerceIn(0, w - 1)]
                .toInt() and 255

        fun edge(
            a: Corner,
            b: Corner,
            manual: Boolean = false,
            dark: Boolean = false,
            shadow: Boolean = false,
        ): Line? {
            val d = b - a
            val n = Corner(-d.y, d.x) * (1 / d.length())
            val hits = mutableListOf<Pair<Double, Double>>()
            for (i in 0 until 48) {
                val t = (i + 2.5) / 52
                val p = a + d * t
                var peak = 0
                var pos = 0
                val range =
                    when {
                        shadow -> -11..6
                        manual || dark -> -8..8
                        else -> -5..5
                    }
                val step = if (shadow) 2.0 else 1.0
                for (j in range) {
                    val delta = read(p + n * (j + step)) - read(p + n * (j - step))
                    if ((if (dark) delta else abs(delta)) > peak) {
                        peak = abs(delta)
                        pos = j
                    }
                }
                val outside = read(p + n * (pos - (if (shadow) 3.0 else 2.0)))
                val inside = read(p + n * (pos + 3.0))
                if (
                    if (shadow) peak >= 7 && outside < 95 && inside > outside + 5
                    else peak >= 8 && (manual || (outside < 108 && inside > outside + 6))
                )
                    hits.add(t to pos.toDouble())
            }
            if (hits.size < (if (manual) 20 else if (shadow) 24 else 27)) return null
            val mid = hits.map { it.second }.sorted()[hits.size / 2]
            val good = hits.filter { abs(it.second - mid) <= (if (shadow) 4.0 else 3.0) }
            if (good.size < 20) return null
            fun fit(good: List<Pair<Double, Double>>): Line {
                val x = good.map { it.first }.average()
                val y = good.map { it.second }.average()
                val slope =
                    good.sumOf { (it.first - x) * (it.second - y) } /
                        good.sumOf { (it.first - x).pow(2) }
                return Line(a + n * (y - x * slope + 0.5), d + n * slope, good.size / 48.0)
            }
            val line = fit(good)
            if (!shadow) return line
            val inliers =
                hits.filter { (t, offset) ->
                    val expected = (line.a + line.direction * t - (a + d * t)).dot(n) - 0.5
                    abs(offset - expected) <= 2.5
                }
            return if (inliers.size >= 24) fit(inliers) else null
        }
    }
}
