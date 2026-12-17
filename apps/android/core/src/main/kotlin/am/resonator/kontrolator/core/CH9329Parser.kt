//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  CH9329Parser.kt
//
//  Incoming half of the frame contract: the bridge answers GET_INFO over TCP and
//  over the BLE Responses characteristic (Addendum A/C). Resync rule is the
//  bridge's, mirrored: on garbage, discard up to the next 0x57 0xAB.
//
//  Kept out of CH9329.kt so that file stays the single temporary unit
//  kontrolator-ffi replaces.

package am.resonator.kontrolator.core

class CH9329Parser {

    /**
     * A validated inbound frame. `command` has the response bit set by the bridge
     * (GET_INFO 0x01 comes back as 0x81).
     */
    data class Frame(val command: Int, val data: ByteArray, val raw: ByteArray) {
        override fun equals(other: Any?): Boolean =
            other is Frame && command == other.command &&
                data.contentEquals(other.data) && raw.contentEquals(other.raw)

        override fun hashCode(): Int = raw.contentHashCode()
    }

    private var buffer = mutableListOf<Byte>()

    /** Bytes dropped to resync — diagnostics only, mirrors the bridge's counter. */
    var discardedBytes = 0
        private set

    /** Feed received bytes; get back every complete, checksum-valid frame they completed. */
    fun consume(bytes: ByteArray): List<Frame> {
        buffer.addAll(bytes.asList())
        val frames = mutableListOf<Frame>()

        while (true) {
            val start = resyncIndex()
            if (start == null) {
                // No header anywhere: everything buffered is garbage except a
                // possible trailing 0x57 that may begin a header next read.
                val keep = if (buffer.lastOrNull() == 0x57.toByte()) 1 else 0
                discardedBytes += buffer.size - keep
                buffer = buffer.takeLast(keep).toMutableList()
                break
            }
            if (start > 0) {
                discardedBytes += start
                repeat(start) { buffer.removeAt(0) }
            }
            // Need header(3) + cmd + len before the length is known.
            if (buffer.size < 5) break
            val length = buffer[4].toInt() and 0xFF
            val total = 5 + length + 1
            if (buffer.size < total) break

            val candidate = ByteArray(total) { buffer[it] }
            val expected = CH9329.checksum(candidate.copyOfRange(0, total - 1))
            if (candidate[total - 1] == expected) {
                frames.add(
                    Frame(
                        command = candidate[3].toInt() and 0xFF,
                        data = candidate.copyOfRange(5, 5 + length),
                        raw = candidate,
                    ),
                )
                repeat(total) { buffer.removeAt(0) }
            } else {
                // Bad checksum: this was not a frame. Drop the header and resync.
                discardedBytes += 2
                repeat(2) { buffer.removeAt(0) }
            }
        }
        return frames
    }

    /** Index of the next `0x57 0xAB` header, or null if the buffer holds none. */
    private fun resyncIndex(): Int? {
        if (buffer.size < 2) return null
        for (index in 0..buffer.size - 2) {
            if (buffer[index] == 0x57.toByte() && buffer[index + 1] == 0xAB.toByte()) return index
        }
        return null
    }

    companion object {
        /** GET_INFO response command byte (0x01 | response bit). */
        const val GET_INFO_RESPONSE = 0x81

        /**
         * Interpret a GET_INFO reply. Observed from kontrolator_gadgetd on the Pi:
         * `57 AB 00 81 08 30 00 00 00 00 00 00 00 BB` — version 0x30, target-connected 0.
         * data[0] = version, data[1] = target connected, data[2] = lock-LED indicators.
         */
        fun info(frame: Frame): BridgeInfo? {
            if (frame.command != GET_INFO_RESPONSE || frame.data.size < 2) return null
            return BridgeInfo(
                implementation = BridgeInfo.Implementation.fromVersionByte(frame.data[0].toInt() and 0xFF),
                targetConnected = frame.data[1].toInt() != 0,
                raw = frame.raw,
            )
        }
    }
}
