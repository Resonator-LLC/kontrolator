// SPDX-License-Identifier: Apache-2.0
package am.resonator.kontrolator.pilotator

import kotlin.math.*
import org.junit.Assert.*
import org.junit.Test

class DisplayGeometryTest {
    private val q =
        listOf(
            Corner(160.0, 210.0),
            Corner(1120.0, 210.0),
            Corner(1120.0, 750.0),
            Corner(160.0, 750.0),
        )

    @Test
    fun orderAndRejectInvalid() {
        assertEquals(q, DisplayGeometry.ordered(q.reversed()))
        assertTrue(DisplayGeometry.valid(q, 1280, 960))
        for (bad in
            listOf(
                q.reversed(),
                q.drop(1),
                q.take(3) + q[1],
                q.take(3) + Corner(Double.NaN, 200.0),
                q.take(3) + Corner(-1.0, 100.0),
                listOf(q[0], q[2], q[1], q[3]),
            )) {
            assertFalse(DisplayGeometry.valid(bad, 1280, 960))
        }
    }

    @Test
    fun recoverAspectFromTilt() {
        val yaw = 0.65
        val pitch = 0.25
        for (ratio in DisplayRatio.entries.drop(1)) {
            val projected =
                q.map {
                    val x = (it.x - 640) / 960 * ratio.value
                    val y = (it.y - 480) / 540
                    val z = 2.8 - x * sin(yaw) + y * sin(pitch) * cos(yaw)
                    Corner(
                        640 + 910 * (x * cos(yaw) + y * sin(pitch) * sin(yaw)) / z,
                        480 + 910 * y * cos(pitch) / z,
                    )
                }
            assertEquals(ratio.value, DisplayGeometry.estimate(projected, 1280, 960), 0.0001)
            assertEquals(
                ratio.value,
                DisplayGeometry.ratio(projected, 1280, 960, DisplayRatio.AUTO),
                0.0001,
            )
            assertEquals(ratio.value, DisplayGeometry.ratio(q, 1280, 960, ratio), 0.0001)
        }
        assertEquals(16.0 / 9, DisplayGeometry.ratio(q, 1280, 960, DisplayRatio.AUTO), 0.0001)
    }
}
