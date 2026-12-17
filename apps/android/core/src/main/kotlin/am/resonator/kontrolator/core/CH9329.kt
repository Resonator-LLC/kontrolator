//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  CH9329.kt
//
//  TEMPORARY. This file exists only until kontrolator-ffi ships the Rust encoder
//  (stage1.md Amendment 3). Keep it self-contained and free of app dependencies so
//  swapping it out is a one-file deletion. Behaviour-identical port of the iOS
//  CH9329Encoder.swift — the golden byte vectors in CH9329EncoderTest are shared.
//
//  Frame contract: docs/ble-protocol.md §Frames characteristic + Addendum A/A.1.
//  A frame is [0x57, 0xAB, 0x00, CMD, LEN, DATA…, SUM], SUM = (Σ preceding) & 0xFF.

package am.resonator.kontrolator.core

object CH9329 {

    // MARK: Framing

    val header = byteArrayOf(0x57, 0xAB.toByte(), 0x00)

    object Command {
        const val GET_INFO = 0x01
        const val KEYBOARD = 0x02
        const val MOUSE_ABS = 0x04
        const val MOUSE_REL = 0x05
        const val RESET = 0x0F
    }

    /** Checksum over every byte preceding it, truncated to 8 bits. */
    fun checksum(bytes: ByteArray): Byte {
        var sum = 0
        for (b in bytes) sum += b.toInt() and 0xFF
        return (sum and 0xFF).toByte()
    }

    /** Build one complete frame. `data` must be at most 255 bytes (LEN is one byte). */
    fun frame(command: Int, data: ByteArray = ByteArray(0)): ByteArray {
        require(data.size <= 255) { "CH9329 LEN is a single byte" }
        val body = ByteArray(header.size + 2 + data.size + 1)
        header.copyInto(body)
        body[3] = command.toByte()
        body[4] = data.size.toByte()
        data.copyInto(body, 5)
        body[body.size - 1] = checksum(body.copyOfRange(0, body.size - 1))
        return body
    }

    // MARK: Commands

    /** 0x0F RESET — the bridge releases all keys and buttons and clears state. */
    fun reset(): ByteArray = frame(Command.RESET)

    /** 0x01 GET_INFO — the probe every link answers before it may call itself ready. */
    fun getInfo(): ByteArray = frame(Command.GET_INFO)

    /** 0x05 MOUSE_REL — 5 data bytes: [0x01, buttons, dx, dy, wheel], deltas int8. */
    fun mouseRelative(buttons: Int = 0, dx: Int = 0, dy: Int = 0, wheel: Int = 0): ByteArray {
        require(dx in -128..127 && dy in -128..127 && wheel in -128..127) { "deltas are int8" }
        return frame(
            Command.MOUSE_REL,
            byteArrayOf(0x01, buttons.toByte(), dx.toByte(), dy.toByte(), wheel.toByte()),
        )
    }

    /**
     * 0x04 MOUSE_ABS — 7 data bytes: [0x02, buttons, xL, xH, yL, yH, wheel].
     * x/y are in 4096ths of the screen, little-endian. Used by the pilotator's
     * `point` action since 0.4.4 (InputCoordinator.pointAbsolute).
     */
    fun mouseAbsolute(buttons: Int = 0, x: Int, y: Int, wheel: Int = 0): ByteArray {
        val cx = x.coerceIn(0, 4095)
        val cy = y.coerceIn(0, 4095)
        return frame(
            Command.MOUSE_ABS,
            byteArrayOf(
                0x02,
                buttons.toByte(),
                (cx and 0xFF).toByte(), (cx shr 8).toByte(),
                (cy and 0xFF).toByte(), (cy shr 8).toByte(),
                wheel.toByte(),
            ),
        )
    }

    // MARK: Mouse buttons (bitfield)

    object MouseButtons {
        const val NONE = 0x00
        const val LEFT = 0x01
        const val RIGHT = 0x02
        const val MIDDLE = 0x04
    }

    // MARK: Keyboard modifiers (bitfield, HID boot report byte 0)

    object Modifiers {
        const val NONE = 0x00
        const val LEFT_CONTROL = 0x01
        const val LEFT_SHIFT = 0x02
        const val LEFT_ALT = 0x04
        const val LEFT_GUI = 0x08
        const val RIGHT_CONTROL = 0x10
        const val RIGHT_SHIFT = 0x20
        const val RIGHT_ALT = 0x40
        const val RIGHT_GUI = 0x80
    }

    // MARK: Keyboard state

    /**
     * The six-slot HID boot-keyboard report, held as state so press/release pairs
     * stay consistent even when they interleave (a modifier held across a drag, a
     * key repeating while another is down).
     */
    class KeyboardState {

        companion object {
            const val SLOT_COUNT = 6
        }

        var modifiers: Int = 0
            private set

        /** Usages 0x00–0xFF; 0 = empty slot. */
        var slots = IntArray(SLOT_COUNT)
            private set

        /** True when all six slots are occupied — further presses are dropped. */
        val isFull: Boolean get() = slots.none { it == 0 }

        /**
         * Hold `usage` down. No-op if already held. Returns false if the report is
         * full (six keys down); the caller decides whether that is worth surfacing.
         */
        fun press(usage: Int): Boolean {
            if (usage == 0) return false
            if (usage in slots) return true
            val free = slots.indexOfFirst { it == 0 }
            if (free < 0) return false
            slots[free] = usage
            return true
        }

        /**
         * Release `usage`, compacting the remaining keys toward slot 0 so the report
         * is a stable function of the held set rather than of press order.
         */
        fun release(usage: Int) {
            if (usage == 0) return
            val held = slots.filter { it != 0 && it != usage }
            slots = IntArray(SLOT_COUNT) { held.getOrElse(it) { 0 } }
        }

        fun pressModifiers(modifier: Int) {
            modifiers = modifiers or modifier
        }

        fun releaseModifiers(modifier: Int) {
            modifiers = modifiers and modifier.inv()
        }

        /** Drop everything — pairs with the RESET frame. */
        fun releaseAll() {
            modifiers = 0
            slots = IntArray(SLOT_COUNT)
        }

        val anyKeyHeld: Boolean get() = slots.any { it != 0 }

        /** The 8 data bytes of a KB_GENERAL frame. */
        val report: ByteArray
            get() {
                val bytes = ByteArray(8)
                bytes[0] = modifiers.toByte()
                for (index in 0 until SLOT_COUNT) bytes[2 + index] = slots[index].toByte()
                return bytes
            }

        /** The KB_GENERAL frame for the current state. */
        val frame: ByteArray get() = frame(Command.KEYBOARD, report)

        fun copy(): KeyboardState {
            val other = KeyboardState()
            other.modifiers = modifiers
            other.slots = slots.copyOf()
            return other
        }
    }

    // MARK: HID usage codes

    /**
     * USB HID keyboard usage page (0x07) codes — only what v1's key bar and text
     * field need. Modifiers are not here; they live in `Modifiers`.
     */
    enum class Key(val usage: Int) {
        A(0x04), B(0x05), C(0x06), D(0x07), E(0x08), F(0x09), G(0x0A), H(0x0B), I(0x0C),
        J(0x0D), K(0x0E), L(0x0F), M(0x10), N(0x11), O(0x12), P(0x13), Q(0x14), R(0x15),
        S(0x16), T(0x17), U(0x18), V(0x19), W(0x1A), X(0x1B), Y(0x1C), Z(0x1D),
        ONE(0x1E), TWO(0x1F), THREE(0x20), FOUR(0x21), FIVE(0x22), SIX(0x23), SEVEN(0x24),
        EIGHT(0x25), NINE(0x26), ZERO(0x27),
        ENTER(0x28), ESCAPE(0x29), BACKSPACE(0x2A), TAB(0x2B), SPACE(0x2C),
        MINUS(0x2D), EQUAL(0x2E), LEFT_BRACKET(0x2F), RIGHT_BRACKET(0x30), BACKSLASH(0x31),
        NON_US_HASH(0x32), SEMICOLON(0x33), QUOTE(0x34), GRAVE(0x35), COMMA(0x36),
        PERIOD(0x37), SLASH(0x38),
        CAPS_LOCK(0x39),
        F1(0x3A), F2(0x3B), F3(0x3C), F4(0x3D), F5(0x3E), F6(0x3F), F7(0x40), F8(0x41),
        F9(0x42), F10(0x43), F11(0x44), F12(0x45),
        PRINT_SCREEN(0x46), SCROLL_LOCK(0x47), PAUSE(0x48), INSERT(0x49), HOME(0x4A),
        PAGE_UP(0x4B), FORWARD_DELETE(0x4C), END(0x4D), PAGE_DOWN(0x4E),
        RIGHT_ARROW(0x4F), LEFT_ARROW(0x50), DOWN_ARROW(0x51), UP_ARROW(0x52),
    }

    data class KeyPress(val key: Key, val shift: Boolean)

    /**
     * Map one character to the usage (and shift requirement) that produces it on a
     * US layout. Returns null for characters the target layout can't reach this
     * way — callers should skip rather than send a zero usage.
     */
    fun usageFor(character: Char): KeyPress? {
        when (character) {
            in 'a'..'z' -> return KeyPress(Key.entries[character - 'a'], false)
            in 'A'..'Z' -> return KeyPress(Key.entries[character - 'A'], true)
            in '1'..'9' -> return KeyPress(Key.entries[Key.ONE.ordinal + (character - '1')], false)
            else -> Unit
        }
        return when (character) {
            '0' -> KeyPress(Key.ZERO, false)
            '\n', '\r' -> KeyPress(Key.ENTER, false)
            '\t' -> KeyPress(Key.TAB, false)
            ' ' -> KeyPress(Key.SPACE, false)
            '-' -> KeyPress(Key.MINUS, false)
            '=' -> KeyPress(Key.EQUAL, false)
            '[' -> KeyPress(Key.LEFT_BRACKET, false)
            ']' -> KeyPress(Key.RIGHT_BRACKET, false)
            '\\' -> KeyPress(Key.BACKSLASH, false)
            ';' -> KeyPress(Key.SEMICOLON, false)
            '\'' -> KeyPress(Key.QUOTE, false)
            '`' -> KeyPress(Key.GRAVE, false)
            ',' -> KeyPress(Key.COMMA, false)
            '.' -> KeyPress(Key.PERIOD, false)
            '/' -> KeyPress(Key.SLASH, false)
            '!' -> KeyPress(Key.ONE, true)
            '@' -> KeyPress(Key.TWO, true)
            '#' -> KeyPress(Key.THREE, true)
            '$' -> KeyPress(Key.FOUR, true)
            '%' -> KeyPress(Key.FIVE, true)
            '^' -> KeyPress(Key.SIX, true)
            '&' -> KeyPress(Key.SEVEN, true)
            '*' -> KeyPress(Key.EIGHT, true)
            '(' -> KeyPress(Key.NINE, true)
            ')' -> KeyPress(Key.ZERO, true)
            '_' -> KeyPress(Key.MINUS, true)
            '+' -> KeyPress(Key.EQUAL, true)
            '{' -> KeyPress(Key.LEFT_BRACKET, true)
            '}' -> KeyPress(Key.RIGHT_BRACKET, true)
            '|' -> KeyPress(Key.BACKSLASH, true)
            ':' -> KeyPress(Key.SEMICOLON, true)
            '"' -> KeyPress(Key.QUOTE, true)
            '~' -> KeyPress(Key.GRAVE, true)
            '<' -> KeyPress(Key.COMMA, true)
            '>' -> KeyPress(Key.PERIOD, true)
            '?' -> KeyPress(Key.SLASH, true)
            else -> null
        }
    }

    /**
     * The press/release frame pair that types one character, or null if unmappable.
     * Each character is typed from a clean state so a dropped frame cannot leave a
     * modifier latched on the target.
     */
    fun typeFrames(character: Char): List<ByteArray>? {
        val press = usageFor(character) ?: return null
        val state = KeyboardState()
        if (press.shift) state.pressModifiers(Modifiers.LEFT_SHIFT)
        state.press(press.key.usage)
        val down = state.frame
        state.releaseAll()
        return listOf(down, state.frame)
    }
}
