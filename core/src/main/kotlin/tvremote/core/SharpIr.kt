package tvremote.core

/**
 * Infrared codes of European Sharp Aquos TVs, for phones that have an IR emitter.
 *
 * Protocol: NEC with a 16-bit address (0x7F00), 38 kHz carrier. Codes from the Flipper-IRDB
 * files "TVs/Sharp/Aquos.ir" and "TVs/Sharp/Sharp_Aquos_32BG3E.ir" (NECext, address 00 7F).
 * There is no Home key in that set.
 */
object SharpIr {
    const val CARRIER_HZ = 38_000
    private const val ADDRESS = 0x7F00

    private val COMMANDS = mapOf(
        KeyCodes.POWER to 0x0A,
        KeyCodes.VOLUME_MUTE to 0x50,
        KeyCodes.TV_INPUT to 0x53,
        KeyCodes.VOLUME_UP to 0x1E,
        KeyCodes.VOLUME_DOWN to 0x5F,
        KeyCodes.CHANNEL_UP to 0x1F,
        KeyCodes.CHANNEL_DOWN to 0x5C,
        KeyCodes.MENU to 0x57,
        KeyCodes.DPAD_UP to 0x5E,
        KeyCodes.DPAD_DOWN to 0x56,
        KeyCodes.DPAD_LEFT to 0x5B,
        KeyCodes.DPAD_RIGHT to 0x58,
        KeyCodes.DPAD_CENTER to 0x5A,
        KeyCodes.BACK to 0x4E, // "Exit"
        KeyCodes.INFO to 0x0B,
    )

    /** On/off durations in microseconds for an Android key code, or null if it has no IR code. */
    fun patternFor(keyCode: Int): IntArray? = COMMANDS[keyCode]?.let { necPattern(ADDRESS, it) }

    /**
     * NEC frame: 9 ms burst, 4.5 ms space, then 32 bits, least significant bit first:
     * address low byte, address high byte, command, inverted command. Each bit is a 562 µs
     * burst followed by a 562 µs (0) or 1687 µs (1) space; a final burst ends the frame.
     */
    fun necPattern(address: Int, command: Int): IntArray {
        val bytes = intArrayOf(address and 0xFF, (address shr 8) and 0xFF, command and 0xFF, command.inv() and 0xFF)
        val out = ArrayList<Int>(2 + 64 + 1)
        out += 9000; out += 4500
        for (b in bytes) for (bit in 0 until 8) {
            out += 562
            out += if ((b shr bit) and 1 == 1) 1687 else 562
        }
        out += 562
        return out.toIntArray()
    }
}
