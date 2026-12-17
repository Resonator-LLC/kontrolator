//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  DeviceKind.kt
//
//  What a Bluetooth device in the connect list is, for its icon and for
//  whether it belongs in the list at all. A tentacle is known by its own
//  advertisement (the kontrolator BLE service); everything else is read from
//  the Bluetooth Class of Device the phone reports for a paired device.
//
//  Only devices this phone can drive are listed: computers, tablets, phones
//  and TVs (as a keyboard and trackpad), and tentacles. Headphones, watches,
//  mice and the like are paired with the phone for their own reasons and are
//  left out, because a Connect button on them could only fail.

package am.resonator.kontrolator.core

enum class DeviceKind {
    TENTACLE, LAPTOP, DESKTOP, TABLET, PHONE, TV, OTHER;

    /** False for the paired gear a keyboard can never drive (audio, wearables, input devices). */
    val drivable: Boolean get() = this != OTHER

    companion object {
        // Bluetooth Assigned Numbers, Class of Device: major class in bits 8-12,
        // minor in bits 2-7. android.bluetooth.BluetoothClass.getDeviceClass()
        // returns both (major | minor), which is what [classOfDevice] expects.
        private const val MAJOR_MASK = 0x1F00
        private const val MAJOR_MISC = 0x0000
        private const val MAJOR_COMPUTER = 0x0100
        private const val MAJOR_PHONE = 0x0200
        private const val MAJOR_AUDIO_VIDEO = 0x0400
        private const val MAJOR_UNCATEGORIZED = 0x1F00

        private const val COMPUTER_DESKTOP = 0x0104
        private const val COMPUTER_SERVER = 0x0108
        private const val COMPUTER_LAPTOP = 0x010C
        private const val COMPUTER_HANDHELD = 0x0110
        private const val COMPUTER_PALM = 0x0114
        private const val COMPUTER_TABLET = 0x011C // added to the spec after Android named its constants
        private const val AV_TV = 0x043C // video display and loudspeaker
        private const val AV_MONITOR = 0x0438

        /**
         * The kind of a paired device from its Class of Device; null (the stack
         * would not say) is treated as a computer, since a host that paired with
         * this phone as a keyboard is the common case and hiding it would hide
         * the one device the person came for.
         */
        fun fromClassOfDevice(classOfDevice: Int?): DeviceKind {
            if (classOfDevice == null) return LAPTOP
            return when (classOfDevice and MAJOR_MASK) {
                MAJOR_COMPUTER -> when (classOfDevice) {
                    COMPUTER_LAPTOP -> LAPTOP
                    COMPUTER_DESKTOP, COMPUTER_SERVER -> DESKTOP
                    COMPUTER_TABLET, COMPUTER_HANDHELD, COMPUTER_PALM -> TABLET
                    else -> LAPTOP
                }
                MAJOR_PHONE -> PHONE
                MAJOR_AUDIO_VIDEO -> if (classOfDevice == AV_TV || classOfDevice == AV_MONITOR) TV else OTHER
                // Some hosts (Linux boxes, a Pi) report no class at all.
                MAJOR_MISC, MAJOR_UNCATEGORIZED -> DESKTOP
                else -> OTHER
            }
        }
    }
}
