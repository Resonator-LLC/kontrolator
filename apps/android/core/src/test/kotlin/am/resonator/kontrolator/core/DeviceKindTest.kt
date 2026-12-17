//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.

package am.resonator.kontrolator.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceKindTest {
    @Test
    fun `computers by minor class`() {
        assertEquals(DeviceKind.LAPTOP, DeviceKind.fromClassOfDevice(0x010C))
        assertEquals(DeviceKind.DESKTOP, DeviceKind.fromClassOfDevice(0x0104))
        assertEquals(DeviceKind.TABLET, DeviceKind.fromClassOfDevice(0x011C)) // an iPad
        assertEquals(DeviceKind.LAPTOP, DeviceKind.fromClassOfDevice(0x0100)) // computer, unspecified
    }

    @Test
    fun `phones TVs and what cannot be driven`() {
        assertEquals(DeviceKind.PHONE, DeviceKind.fromClassOfDevice(0x020C))
        assertEquals(DeviceKind.TV, DeviceKind.fromClassOfDevice(0x043C))
        assertEquals(DeviceKind.OTHER, DeviceKind.fromClassOfDevice(0x0418)) // headphones
        assertEquals(DeviceKind.OTHER, DeviceKind.fromClassOfDevice(0x0704)) // wristwatch
        assertEquals(DeviceKind.OTHER, DeviceKind.fromClassOfDevice(0x0580)) // a mouse
        assertFalse(DeviceKind.OTHER.drivable)
        assertTrue(DeviceKind.TENTACLE.drivable)
    }

    @Test
    fun `no class at all is still listed`() {
        assertEquals(DeviceKind.LAPTOP, DeviceKind.fromClassOfDevice(null))
        assertEquals(DeviceKind.DESKTOP, DeviceKind.fromClassOfDevice(0x1F00))
        assertEquals(DeviceKind.DESKTOP, DeviceKind.fromClassOfDevice(0x0000))
    }
}
