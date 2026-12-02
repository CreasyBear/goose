package com.noop.data.raw

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.DataFormatException
import java.util.zip.Deflater
import java.util.zip.GZIPInputStream
import java.util.zip.Inflater

/**
 * Pure binary frame pack/unpack, zlib compression, SHA-256, and deterministic GZIP helpers for the
 * Android [RawOutboxStore] (issue #65).
 *
 * Binary parity with `Packages/WhoopStore/Sources/WhoopStore/RawOutbox.swift`:
 * - Frame pack layout: `[count u32 LE]{ [len u32 LE][bytes] } x count`.
 * - Compressed blob layout: `[uncompressedLen u32 LE][raw DEFLATE payload]`.
 *
 * Apple's `Compression.framework` `COMPRESSION_ZLIB` codec emits and consumes raw DEFLATE (RFC 1951,
 * without the 2-byte zlib header or 4-byte Adler-32 trailer), which corresponds to JVM
 * `Deflater(level, /* nowrap = */ true)` and `Inflater(/* nowrap = */ true)`. Using `nowrap = true`
 * guarantees 100% wire-level interoperability with Swift `RawOutbox.swift` with zero external
 * dependencies.
 */
object RawOutboxCodec {

    /**
     * Pack a list of raw BLE frames using the exact `RawOutbox.swift` wire layout:
     * `[count u32 LE]{ [len u32 LE][bytes] } x count`.
     */
    fun packFrames(frames: List<ByteArray>): ByteArray {
        var totalSize = 4
        for (frame in frames) {
            totalSize += 4 + frame.size
        }
        val out = ByteArray(totalSize)
        var off = 0
        putU32Le(out, off, frames.size)
        off += 4
        for (frame in frames) {
            putU32Le(out, off, frame.size)
            off += 4
            System.arraycopy(frame, 0, out, off, frame.size)
            off += frame.size
        }
        return out
    }

    /**
     * Inverse of [packFrames]. Truncated or short input returns whatever complete frames precede the
     * truncation (matching `RawOutbox.swift`'s `unpackFrames`).
     */
    fun unpackFrames(data: ByteArray): List<ByteArray> {
        if (data.size < 4) return emptyList()
        var off = 0
        val count = readU32Le(data, off)
        off += 4
        if (count <= 0L) return emptyList()
        val maxPossible = (data.size - 4) / 4
        val cap = minOf(count, maxPossible.toLong()).toInt()
        val out = ArrayList<ByteArray>(cap)
        var i = 0L
        while (i < count) {
            if (off + 4 > data.size) break
            val len = readU32Le(data, off)
            off += 4
            if (len < 0L || len > (data.size - off).toLong()) break
            val lenInt = len.toInt()
            out.add(data.copyOfRange(off, off + lenInt))
            off += lenInt
            i++
        }
        return out
    }

    /**
     * Compress [input] with raw DEFLATE (`Deflater(DEFAULT_COMPRESSION, nowrap = true)`) and prepend
     * its uncompressed length as a 4-byte little-endian unsigned integer, matching
     * `RawOutbox.swift`'s `zlibCompressWithLength`.
     */
    fun zlibCompressWithLength(input: ByteArray): ByteArray {
        val header = ByteArray(4)
        putU32Le(header, 0, input.size)
        if (input.isEmpty()) return header

        val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, /* nowrap = */ true)
        try {
            deflater.setInput(input)
            deflater.finish()
            val out = ByteArrayOutputStream(maxOf(64, input.size / 2 + 16))
            out.write(header)
            val buf = ByteArray(4096)
            while (!deflater.finished()) {
                val n = deflater.deflate(buf)
                if (n > 0) {
                    out.write(buf, 0, n)
                } else if (deflater.needsInput()) {
                    throw IOException("Deflater stalled before finishing")
                }
            }
            return out.toByteArray()
        } finally {
            deflater.end()
        }
    }

    /**
     * Decompress a blob produced by [zlibCompressWithLength] (or `RawOutbox.swift`'s
     * `zlibCompressWithLength`). Throws [IOException] if the header is missing or the payload is
     * corrupt / does not expand to the exact declared uncompressed length.
     */
    fun zlibDecompressWithLength(input: ByteArray): ByteArray {
        if (input.size < 4) throw IOException("Compressed raw batch blob shorter than 4-byte length prefix")
        val declaredLen = readU32Le(input, 0)
        if (declaredLen == 0L) return ByteArray(0)
        if (declaredLen > MAX_DECOMPRESSED_BYTES) {
            throw IOException("Declared uncompressed length $declaredLen exceeds safety ceiling")
        }
        val expected = declaredLen.toInt()
        if (input.size == 4) throw IOException("Compressed raw batch blob missing payload for $expected bytes")

        return try {
            inflateExact(input, offset = 4, length = input.size - 4, expected = expected, nowrap = true)
        } catch (rawErr: IOException) {
            // If a caller supplied RFC 1950 zlib-wrapped bytes (with 2-byte header + Adler-32),
            // allow clean read interoperability while still failing loudly on genuinely corrupt data.
            if (looksLikeZlibHeader(input, 4)) {
                inflateExact(input, offset = 4, length = input.size - 4, expected = expected, nowrap = false)
            } else {
                throw rawErr
            }
        }
    }

    private fun looksLikeZlibHeader(buf: ByteArray, off: Int): Boolean {
        if (off + 2 > buf.size) return false
        val cmf = buf[off].toInt() and 0xFF
        val flg = buf[off + 1].toInt() and 0xFF
        return (cmf and 0x0F) == 8 && ((cmf shl 8) or flg) % 31 == 0
    }

    private fun inflateExact(
        input: ByteArray,
        offset: Int,
        length: Int,
        expected: Int,
        nowrap: Boolean,
    ): ByteArray {
        val inflater = Inflater(nowrap)
        try {
            inflater.setInput(input, offset, length)
            val dst = ByteArray(expected)
            var total = 0
            while (total < expected && !inflater.finished()) {
                val n = inflater.inflate(dst, total, expected - total)
                if (n > 0) {
                    total += n
                } else if (inflater.needsInput() || inflater.needsDictionary()) {
                    break
                }
            }
            if (total != expected) {
                throw IOException("Decompressed length mismatch: expected $expected, got $total")
            }
            // Reject trailing uncompressed bytes past the declared length.
            if (!inflater.finished()) {
                val probe = ByteArray(1)
                val extra = inflater.inflate(probe)
                if (extra > 0) {
                    throw IOException("Decompressed payload exceeded declared length $expected")
                }
            }
            return dst
        } catch (e: DataFormatException) {
            throw IOException("Corrupt compressed raw batch payload: ${e.message}", e)
        } finally {
            inflater.end()
        }
    }

    /** Lowercase 64-character SHA-256 hex digest of [data]. */
    fun sha256Hex(data: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(data)
        val hex = CharArray(digest.size * 2)
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            hex[i * 2] = HEX_CHARS[v ushr 4]
            hex[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(hex)
    }

    /**
     * Compress [input] into a standard RFC 1952 GZIP byte stream with fixed header fields
     * (`mtime = 0`, `XFL = 0`, `OS = 0xFF`) so identical inputs always produce byte-identical `.gz`
     * outputs across OSes, timestamps, and JDK versions.
     */
    fun gzipDeterministic(input: ByteArray): ByteArray {
        val crc = CRC32().apply { update(input) }.value
        val out = ByteArrayOutputStream(maxOf(32, input.size / 2 + 24))
        // RFC 1952 10-byte GZIP header: ID1, ID2, CM=8, FLG=0, MTIME=0 (4B), XFL=0, OS=0xFF.
        out.write(
            byteArrayOf(
                0x1F.toByte(), 0x8B.toByte(), 0x08.toByte(), 0x00.toByte(),
                0x00.toByte(), 0x00.toByte(), 0x00.toByte(), 0x00.toByte(),
                0x00.toByte(), 0xFF.toByte(),
            ),
        )
        val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, /* nowrap = */ true)
        try {
            deflater.setInput(input)
            deflater.finish()
            val buf = ByteArray(4096)
            while (!deflater.finished()) {
                val n = deflater.deflate(buf)
                if (n > 0) {
                    out.write(buf, 0, n)
                } else if (deflater.needsInput()) {
                    throw IOException("GZIP deflater stalled before finishing")
                }
            }
        } finally {
            deflater.end()
        }
        // RFC 1952 8-byte trailer: CRC32 (u32 LE) + ISIZE (u32 LE mod 2^32).
        val trailer = ByteArray(8)
        putU32Le(trailer, 0, crc.toInt())
        putU32Le(trailer, 4, input.size)
        out.write(trailer)
        return out.toByteArray()
    }

    /** Decompress an RFC 1952 GZIP byte stream (inverse of [gzipDeterministic]). */
    fun gunzip(input: ByteArray): ByteArray =
        GZIPInputStream(ByteArrayInputStream(input)).use { it.readBytes() }

    private fun putU32Le(buf: ByteArray, off: Int, value: Int) {
        buf[off] = (value and 0xFF).toByte()
        buf[off + 1] = ((value ushr 8) and 0xFF).toByte()
        buf[off + 2] = ((value ushr 16) and 0xFF).toByte()
        buf[off + 3] = ((value ushr 24) and 0xFF).toByte()
    }

    private fun readU32Le(buf: ByteArray, off: Int): Long =
        (buf[off].toLong() and 0xFFL) or
            ((buf[off + 1].toLong() and 0xFFL) shl 8) or
            ((buf[off + 2].toLong() and 0xFFL) shl 16) or
            ((buf[off + 3].toLong() and 0xFFL) shl 24)

    private const val MAX_DECOMPRESSED_BYTES = 128L * 1024 * 1024
    private val HEX_CHARS = "0123456789abcdef".toCharArray()
}
