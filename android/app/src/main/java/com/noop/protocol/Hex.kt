package com.noop.protocol

/*
 * Hex.kt - the hex encoder the per-frame diagnostic paths use.
 *
 * `joinToString("") { "%02x".format(it) }` reads well and is fine for a one-off line, but it runs
 * String.format ONCE PER BYTE: each call parses the format string and allocates a Formatter, plus a
 * String per byte for joinToString to concatenate. The captures write one line per frame for the whole
 * offload, and a deep-buffer frame is 2140 bytes, so that is ~2140 Formatter allocations per frame.
 *
 * A nibble lookup into one preallocated CharArray does the same job with a single allocation.
 * Byte-for-byte identical output: lowercase, two digits, no separator.
 */

private val HEX_DIGITS = "0123456789abcdef".toCharArray()

/**
 * Lowercase, two digits per byte, no separator. Identical output to the `%02x` join it replaces.
 *
 * NOT named `toHexString`: the stdlib has an `@ExperimentalStdlibApi ByteArray.toHexString()` with the
 * same arity since Kotlin 1.9. An explicit import outranks a default one so ours would still win, but
 * that is a resolution subtlety to be relying on the day the stdlib one stabilises, and both return
 * lowercase unseparated hex, so a silent swap would not fail a single test.
 */
internal fun ByteArray.toHexLower(): String {
    val out = CharArray(size * 2)
    var i = 0
    for (b in this) {
        val v = b.toInt() and 0xFF
        out[i++] = HEX_DIGITS[v ushr 4]
        out[i++] = HEX_DIGITS[v and 0x0F]
    }
    return String(out)
}

/** No frame of a strap is longer than this but for the high-rate ones, which are in no log. */
private const val MOST_BYTES_IN_A_LOG = 512

/** The bytes that [hex] says. Null when it is empty, has an odd length or another sign in it, or is longer than any frame in a log. */
internal fun hexToBytes(hex: String): ByteArray? {
    val s = hex.trim()
    if (s.isEmpty() || s.length % 2 != 0 || s.length / 2 > MOST_BYTES_IN_A_LOG) return null
    val out = ByteArray(s.length / 2)
    for (i in out.indices) {
        val high = Character.digit(s[2 * i], 16)
        val low = Character.digit(s[2 * i + 1], 16)
        if (high < 0 || low < 0) return null
        out[i] = ((high shl 4) or low).toByte()
    }
    return out
}
