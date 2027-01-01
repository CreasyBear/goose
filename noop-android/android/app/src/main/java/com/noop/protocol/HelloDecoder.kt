package com.noop.protocol

/**
 * WHOOP 5/MG GET_HELLO (145) body decoder, laid out as docs/donor-facts.md F04-F07 (donor: whoop-rs
 * src/parse/responses.rs at 36e5be95e67e4f9eb78a1af062ee3fa26bdd8221, donor's own claim, never observed here).
 *
 * Rev-1 and rev-3 share a 107-byte prefix. The lock counter needs 111 bytes. The separately
 * observed 109-byte legacy shape (F09) remains evidence-only for firmware qualification.
 * A result of PENDING or a recognised revision with no data outside the identity region means wait.
 *
 * This is the only reader of a GET_HELLO body, and it is total: any length and any bytes return a [Hello].
 * The identity text blocks (body offsets 14 until 91; F06) are never read and never printed: the hex window
 * stops before offset 14 and the decoded fields start at 91, so nothing that could be a serial, MAC address or
 * key material is ever in the output.
 */
object HelloDecoder {

    const val MIN_BODY_LENGTH = 107
    const val IDENTITY_START = 14
    private const val LOCK_COUNTER_LENGTH = 111
    private const val LEGACY_UNKNOWN_LENGTH = 109
    private val REVISIONS = intArrayOf(1, 3)

    sealed class Firmware {
        data class Readable(val major: Int, val minor: Int, val patch: Int, val build: Long) : Firmware() {
            /** `major.minor.patch.build`, the build as the full unsigned 32-bit value. */
            val string: String get() = "$major.$minor.$patch.$build"
        }
        /** Firmware not decoded: how long the body was and the redacted leading bytes. */
        data class Unreadable(val length: Int, val hexWindow: String) : Firmware()
    }

    sealed class Hello {
        abstract val length: Int
        abstract val unknown: Boolean
        abstract val firmware: Firmware

        data class Decoded(
            override val length: Int,
            val revision: Int,
            val batteryTenthsPercent: Long,
            val unixSeconds: Long,
            override val firmware: Firmware.Readable,
            val preparationBits: Long,
            val charging: Boolean,
            val onWrist: Boolean,
            val lockState: HelloLockState?,
            val lockCounter: Long?,
        ) : Hello() {
            override val unknown: Boolean get() = false
            val batteryPercent: Double get() = batteryTenthsPercent / 10.0
            val firmwareString: String get() = firmware.string
        }

        /** F07: a reply that keeps its revision and is zero after it. Not yet answered; carries nothing. */
        data class Pending(override val length: Int) : Hello() {
            override val unknown: Boolean get() = false
            override val firmware: Firmware get() = Firmware.Unreadable(length, "")
        }

        data class Unknown(override val length: Int, val hexWindow: String) : Hello() {
            override val unknown: Boolean get() = true
            override val firmware: Firmware get() = Firmware.Unreadable(length, hexWindow)
        }
    }

    /** [body] is the GET_HELLO response body (the bytes after the command byte, before the CRC). */
    fun decode(body: ByteArray): Hello = decode(body, 0, body.size)

    /** Decodes a body bounded by the verified frame, without copying the identity bytes. */
    internal fun decode(bytes: ByteArray, start: Int, length: Int, result: Int? = null): Hello {
        if (result == 2) return Hello.Pending(length)
        val revision = if (length > 0) u8(bytes, start) else -1
        if (length < MIN_BODY_LENGTH || length == LEGACY_UNKNOWN_LENGTH || revision !in REVISIONS) {
            return Hello.Unknown(length, hex(bytes, start, minOf(length, IDENTITY_START)))
        }
        if (isPending(bytes, start, length)) return Hello.Pending(length)
        return Hello.Decoded(
            length = length,
            revision = revision,
            batteryTenthsPercent = u32(bytes, start + 1),
            unixSeconds = u32(bytes, start + 6),
            firmware = Firmware.Readable(u8(bytes, start + 91), u8(bytes, start + 92), u8(bytes, start + 93), u32(bytes, start + 94)),
            preparationBits = u32(bytes, start + 103),
            charging = u8(bytes, start + 5) != 0,
            onWrist = u8(bytes, start + 102) == 1,
            lockState = if (length >= LOCK_COUNTER_LENGTH) HelloLockState.fromByte(u8(bytes, start + 103)) else null,
            lockCounter = if (length >= LOCK_COUNTER_LENGTH) u32(bytes, start + 107) else null,
        )
    }

    /**
     * Hex of [frame] for a capture file. Any other frame is returned whole. A WHOOP 5/MG GET_HELLO (145)
     * command response keeps its envelope, response header and the first 14 body bytes, and the rest is
     * replaced by a byte count: nothing from the identity blocks onward is written. Keyed on the raw type
     * and command bytes, not on a CRC verdict, so a damaged 145 frame is cut the same way.
     */
    internal fun isResponse(frame: ByteArray): Boolean = frame.size > 10 && frame[0] == 0xAA.toByte() &&
        Framing.typeName(frame[8].toInt() and 0xFF) == "COMMAND_RESPONSE" && (frame[10].toInt() and 0xFF) == GET_HELLO

    fun captureHex(frame: ByteArray): String {
        val keep = if (isResponse(frame)) minOf(frame.size, BODY_START + IDENTITY_START) else frame.size
        val hex = hex(frame, 0, keep)
        return if (keep == frame.size) hex else "$hex..(${frame.size - keep} bytes withheld)"
    }

    private const val GET_HELLO = 145
    private const val BODY_START = 13

    private fun hex(b: ByteArray, start: Int, count: Int): String =
        buildString(count * 2) {
            for (i in start until start + count) {
                val v = u8(b, i)
                append("0123456789abcdef"[v ushr 4])
                append("0123456789abcdef"[v and 0xF])
            }
        }

    private fun isPending(bytes: ByteArray, start: Int, length: Int) =
        (start + 1 until start + IDENTITY_START).all { bytes[it].toInt() == 0 } &&
            (start + 91 until start + length).all { bytes[it].toInt() == 0 }

    private fun u8(b: ByteArray, at: Int) = b[at].toInt() and 0xFF
    private fun u32(b: ByteArray, at: Int) = (0..3).fold(0L) { acc, i -> acc or (u8(b, at + i).toLong() shl (8 * i)) }
}

/** Rev-3 GET_HELLO state byte. The uninitialised flag takes precedence. */
enum class HelloLockState {
    NOT_INITIALISED, LOCKED, UNLOCKED;

    companion object {
        internal fun fromByte(value: Int): HelloLockState = when {
            (value and 0x80) != 0 -> NOT_INITIALISED
            (value and 0x40) != 0 -> LOCKED
            else -> UNLOCKED
        }
    }
}
