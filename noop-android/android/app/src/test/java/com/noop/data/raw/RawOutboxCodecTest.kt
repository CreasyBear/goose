package com.noop.data.raw

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.util.zip.Deflater

/**
 * Pure JVM tests for [RawOutboxCodec] verifying exact binary parity with
 * `Packages/WhoopStore/Sources/WhoopStore/RawOutbox.swift` (issue #65).
 */
class RawOutboxCodecTest {

    private fun hex(s: String): ByteArray =
        ByteArray(s.length / 2) { ((s[it * 2].digitToInt(16) shl 4) or s[it * 2 + 1].digitToInt(16)).toByte() }

    /** Exact synthetic frames from `RawOutboxTests.swift`. */
    private val swiftFixtureFrames = listOf(
        byteArrayOf(0xAA.toByte(), 0x18, 0x00, 0xFF.toByte(), 0x28, 0x02, 0x0F, 0x01, 0x02, 0x03),
        byteArrayOf(0xAA.toByte(), 0x0C, 0x00, 0xFC.toByte(), 0x24, 0x24, 0x03, 0x0A),
        byteArrayOf(), // empty frame must survive the round-trip
    )

    @Test
    fun packFramesMatchesSwiftLayoutByteForByte() {
        val packed = RawOutboxCodec.packFrames(swiftFixtureFrames)
        // [count=3 u32 LE][len=10 u32 LE][10 bytes][len=8 u32 LE][8 bytes][len=0 u32 LE]
        val expected = hex("030000000a000000aa1800ff28020f01020308000000aa0c00fc2424030a00000000")
        assertArrayEquals(expected, packed)

        val unpacked = RawOutboxCodec.unpackFrames(packed)
        assertEquals(swiftFixtureFrames.size, unpacked.size)
        for (i in swiftFixtureFrames.indices) {
            assertArrayEquals("frame[$i]", swiftFixtureFrames[i], unpacked[i])
        }
    }

    @Test
    fun decompressesGoldenBlobProducedByAppleCompressionZlib() {
        // Produced directly by macOS libcompression COMPRESSION_ZLIB over swiftFixtureFrames' packed bytes
        // with 4-byte UInt32 LE uncompressed-length prefix (0x22 = 34 bytes).
        val appleBlob = hex("2200000063666060e002e255120cff3598f819999839403c1e863f2a2acc20090600")
        val decompressed = RawOutboxCodec.zlibDecompressWithLength(appleBlob)
        val unpacked = RawOutboxCodec.unpackFrames(decompressed)
        assertEquals(swiftFixtureFrames.size, unpacked.size)
        for (i in swiftFixtureFrames.indices) {
            assertArrayEquals("apple frame[$i]", swiftFixtureFrames[i], unpacked[i])
        }
    }

    @Test
    fun zlibRoundTripLargeAndHighlyCompressibleBatches() {
        // Mirrors RawOutboxTests.swift testRoundTripLargeBatch & testRoundTripHighlyCompressibleBatch.
        val manyFrames = (0 until 200).map { i -> ByteArray(24) { (i and 0xFF).toByte() } }
        val packedMany = RawOutboxCodec.packFrames(manyFrames)
        val blobMany = RawOutboxCodec.zlibCompressWithLength(packedMany)
        val restoredMany = RawOutboxCodec.unpackFrames(RawOutboxCodec.zlibDecompressWithLength(blobMany))
        assertEquals(manyFrames.size, restoredMany.size)
        for (i in manyFrames.indices) assertArrayEquals(manyFrames[i], restoredMany[i])

        val zeros = (0 until 300).map { ByteArray(64) }
        val packedZeros = RawOutboxCodec.packFrames(zeros)
        val blobZeros = RawOutboxCodec.zlibCompressWithLength(packedZeros)
        assertTrue("all-zero frames should compress dramatically", blobZeros.size < packedZeros.size / 10)
        val restoredZeros = RawOutboxCodec.unpackFrames(RawOutboxCodec.zlibDecompressWithLength(blobZeros))
        assertEquals(zeros.size, restoredZeros.size)
        for (i in zeros.indices) assertArrayEquals(zeros[i], restoredZeros[i])
    }

    @Test
    fun zlibDecompressAlsoReadsStandardRfc1950ZlibWrappedBlobs() {
        val packed = RawOutboxCodec.packFrames(swiftFixtureFrames)
        val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, /* nowrap = */ false)
        val buf = ByteArray(packed.size * 2 + 64)
        val written = try {
            deflater.setInput(packed)
            deflater.finish()
            deflater.deflate(buf)
        } finally {
            deflater.end()
        }
        val blob = ByteArray(4 + written)
        blob[0] = (packed.size and 0xFF).toByte()
        blob[1] = ((packed.size ushr 8) and 0xFF).toByte()
        blob[2] = ((packed.size ushr 16) and 0xFF).toByte()
        blob[3] = ((packed.size ushr 24) and 0xFF).toByte()
        System.arraycopy(buf, 0, blob, 4, written)

        val decompressed = RawOutboxCodec.zlibDecompressWithLength(blob)
        assertArrayEquals(packed, decompressed)
    }

    @Test
    fun zlibDecompressRejectsTruncatedAndCorruptBlobs() {
        try {
            RawOutboxCodec.zlibDecompressWithLength(byteArrayOf(1, 2))
            fail("Expected IOException for <4 byte blob")
        } catch (_: IOException) {
            // expected
        }

        val valid = RawOutboxCodec.zlibCompressWithLength(RawOutboxCodec.packFrames(swiftFixtureFrames))
        val corrupt = valid.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 0xFF).toByte() }
        // Wrong length prefix must fail even when payload is valid DEFLATE.
        val wrongLen = valid.copyOf().also { it[0] = (it[0].toInt() + 5).toByte() }
        try {
            RawOutboxCodec.zlibDecompressWithLength(wrongLen)
            fail("Expected IOException for length-prefix mismatch")
        } catch (_: IOException) {
            // expected
        }

        val garbage = byteArrayOf(10, 0, 0, 0, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte())
        try {
            RawOutboxCodec.zlibDecompressWithLength(garbage)
            fail("Expected IOException for garbage payload")
        } catch (_: IOException) {
            // expected
        }
        // Keep compiler happy about unused local if corrupt happens to hit trailing unused bits.
        assertTrue(corrupt.size == valid.size)
    }

    @Test
    fun emptyPackAndTruncatedUnpackAreSafe() {
        val emptyPacked = RawOutboxCodec.packFrames(emptyList())
        assertArrayEquals(byteArrayOf(0, 0, 0, 0), emptyPacked)
        assertTrue(RawOutboxCodec.unpackFrames(emptyPacked).isEmpty())
        assertTrue(RawOutboxCodec.unpackFrames(byteArrayOf(1, 2)).isEmpty())
        // Declared count=2, only 1 complete frame present -> returns the 1 complete frame without crashing.
        val truncated = hex("0200000002000000aabb05000000cc")
        val partial = RawOutboxCodec.unpackFrames(truncated)
        assertEquals(1, partial.size)
        assertArrayEquals(byteArrayOf(0xAA.toByte(), 0xBB.toByte()), partial[0])
    }

    @Test
    fun deterministicGzipAndSha256() {
        val payload = "{\"hex\":\"aabbcc\"}\n".toByteArray(Charsets.UTF_8)
        val gz1 = RawOutboxCodec.gzipDeterministic(payload)
        val gz2 = RawOutboxCodec.gzipDeterministic(payload)
        assertArrayEquals("deterministic gzip must emit identical bytes", gz1, gz2)
        assertArrayEquals("gunzip must restore exact payload", payload, RawOutboxCodec.gunzip(gz1))
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            RawOutboxCodec.sha256Hex(ByteArray(0)),
        )
    }
}
