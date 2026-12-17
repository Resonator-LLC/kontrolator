//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
package am.resonator.kontrolator.hid

import org.junit.Assert.assertArrayEquals
import org.junit.Test

class HidDescriptorsTest {
    @Test
    fun absolutePointerHasNoPreferredPositionAndKeepsItsOwnApplication() {
        // ID 3 from the Mac capture with only the X/Y Input flags changed.
        val expected = """
            05 01 09 01 a1 01 85 03 09 01 a1 00
            05 09 19 01 29 05 15 00 25 01 75 01 95 05 81 02
            75 03 95 01 81 01
            05 01 09 30 09 31 15 00 26 ff 7f 75 10 95 02 81 22
            09 38 15 81 25 7f 75 08 95 01 81 06 c0 c0
        """.trim().split(Regex("\\s+")).map { it.toInt(16).toByte() }.toByteArray()

        assertArrayEquals(expected, HidDescriptors.ABSOLUTE)
    }

    @Test
    fun relativeClickButtonsFollowAbsoluteButtonsOnMac() {
        assertArrayEquals(
            HidDescriptors.KEYBOARD + HidDescriptors.ABSOLUTE + HidDescriptors.MOUSE,
            HidDescriptors.REPORT_MAP,
        )
    }
}
