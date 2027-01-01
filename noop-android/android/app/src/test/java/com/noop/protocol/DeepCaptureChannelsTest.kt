package com.noop.protocol

import com.noop.data.V18AuxCodec
import com.noop.data.V18AuxRow
import com.noop.data.V18AuxSlot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * How the v18 fields that no other row has are packed into one (Swift
 * `DeepCaptureChannelsTests` twin).
 *
 * The numbers are those of a real worn 5/MG frame, and IDENTICAL to the Swift twin's.
 */
class DeepCaptureChannelsTest {

    private val ts = 1_780_916_150L

    // ── The remaining v18 slots ──────────────────────────────────────────────────────────────────────

    /**
     * The retired keys must not come back by accident: nothing may read `hr_fixed_8_8` or
     * `optical_baseline_106`, and no slot may re-fuse a byte pair into a 2-byte field.
     */
    @Test
    fun retiredU16ReadingsAreNotResurrected() {
        val retired = setOf("hr_fixed_8_8", "optical_baseline_106")
        for (slot in V18AuxSlot.entries) {
            assertFalse("$slot reads ${slot.decoderKey}, a key #861 retired", slot.decoderKey in retired)
        }
        for (slot in listOf(V18AuxSlot.HR_QUALITY_FLAGS, V18AuxSlot.HEART_RATE_ALT,
                            V18AuxSlot.OPTICAL_BASELINE_A, V18AuxSlot.OPTICAL_BASELINE_B)) {
            assertEquals("$slot is a single wire byte, never half of a u16", 1, slot.width)
        }
    }

    /**
     * The decoded domain must hold an unsigned 32-bit slot. Kotlin's `Int` is 32-bit, so slot values are
     * `Long`; Swift's `Int` is 64-bit and needs no widening. A 32-bit domain on either side silently
     * flips a bit-31 slot negative while the stored bytes stay identical.
     */
    @Test
    fun decodedDomainHoldsAFullU32() {
        assertEquals(4, V18AuxSlot.entries.maxOf { it.width })
        val r = V18AuxRow(ts = 0, recordIndex = 0xFFFF_FFFFL, unknownF32Bits = 0xC0A7_619DL)
        assertEquals(4_294_967_295L, r.recordIndex)
        assertEquals(3_232_194_973L, r.unknownF32Bits)
    }

    @Test
    fun slotValuesOrderMatchesTheSlotEnum() {
        val a = V18AuxRow(
            ts = 1, recordIndex = 10L, rrCount = 11L, cardiacFlags = 12L, hrQualityFlags = 13L,
            heartRateAlt = 14L, rrPacked = 15L, cardiacStatus = 16L, stepCadence = 17L,
            statusWord = 18L, statusWord1 = 19L, statusWord2 = 20L, auxByte82 = 21L,
            opticalBaselineA = 22L, opticalBaselineB = 23L, opticalAmpA = 24L, opticalAmpB = 25L,
            unknownF32Bits = 26L,
        )
        assertEquals(V18AuxSlot.entries.size, a.slotValues.size)
        // Slot i must round-trip to position i — this is what makes the persisted bitmap meaningful.
        assertEquals((10L..26L).toList(), a.slotValues)
        assertEquals(a, V18AuxRow.fromSlotValues(1, a.slotValues))
        // Indices must be a dense 0..<n range in declaration order (bitmap bit positions).
        assertEquals(V18AuxSlot.entries.indices.toList(), V18AuxSlot.entries.map { it.index })
    }

    @Test
    fun shortSlotListLeavesTheTailAbsent() {
        val a = V18AuxRow.fromSlotValues(1, listOf(7L, 8L))
        assertEquals(7L, a.recordIndex)
        assertEquals(8L, a.rrCount)
        assertNull(a.unknownF32Bits)
        assertNull(a.opticalAmpA)
    }

    // ── What must NOT change ─────────────────────────────────────────────────────────────────────────

    /**
     * Nothing already reachable from a banked field is banked a second time.
     *
     * The name matters (#979). Most of these ARE stored under their own column, but two are not:
     * `motion_wear_quality@63` is the same byte as `activity_class` under a second name, and
     * `spo2_candidate_82` is a gated 70-100 view of `auxByte82`. Neither is persisted in its own
     * right — both are RECOVERABLE from a byte that is, which is equally good grounds for refusing to
     * bank them and not the same claim. The old name asserted each "already has a durable home",
     * which reads as "SpO2 is being stored" and is not true. Twin of the Swift
     * `testNoSlotDuplicatesAFieldAlreadyReachable`.
     */
    @Test
    fun noSlotDuplicatesAFieldAlreadyReachable() {
        val recoverableFromABankedField = setOf(
            "unix", "heart_rate", "rr_intervals", "gravity_x", "gravity_y", "gravity_z",
            "dynamic_acceleration", "skin_temp_raw", "temp_aux_1_raw", "temp_aux_2_raw",
            "step_motion_counter", "activity_class", "motion_wear_quality", "sleep_state",
            "sleep_state_byte", "spo2_candidate_82", "ppg_waveform",
        )
        for (slot in V18AuxSlot.entries) {
            assertFalse(
                "${slot.decoderKey} is already reachable from a banked field — banking it twice is waste",
                slot.decoderKey in recoverableFromABankedField,
            )
        }
    }

    // ── Codec (byte-identical to the Swift V18AuxCodec) ──────────────────────────────────────────────

    @Test
    fun codecHeaderShapeAndSize() {
        val full = V18AuxRow(
            ts = 0, recordIndex = 1L, rrCount = 2L, cardiacFlags = 3L, hrQualityFlags = 4L,
            heartRateAlt = 5L, rrPacked = 6L, cardiacStatus = 7L, stepCadence = 8L, statusWord = 9L,
            statusWord1 = 10L, statusWord2 = 11L, auxByte82 = 12L, opticalBaselineA = 13L,
            opticalBaselineB = 14L, opticalAmpA = 15L, opticalAmpB = 16L, unknownF32Bits = 17L,
        )
        val blob = V18AuxCodec.pack(full)
        assertEquals(V18AuxCodec.FORMAT_VERSION, blob[0].toInt() and 0xFF)
        // Bitmap is a u32 LE with every slot's bit set. It is a u32 and not a u16 because there are 17
        // slots: bit 16 has nowhere to live in two bytes, and a bitmap that silently dropped it would
        // stop banking `unknown_f32_113` on both platforms at once.
        var bitmap = 0
        for (b in 0 until 4) bitmap = bitmap or ((blob[1 + b].toInt() and 0xFF) shl (8 * b))
        assertEquals((1 shl V18AuxSlot.entries.size) - 1, bitmap)
        assertTrue("a u16 bitmap would no longer fit", V18AuxSlot.entries.size > 16)
        // 5-byte header + the sum of the declared slot widths — a full row is 32 bytes.
        assertEquals(5 + V18AuxSlot.entries.sumOf { it.width }, blob.size)
        assertEquals(32, blob.size)
        assertEquals(full, V18AuxCodec.unpack(blob, 0))
    }

    @Test
    fun emptyRowPacksToEmptyArray() {
        assertTrue(V18AuxCodec.pack(V18AuxRow(ts = 0)).isEmpty())
        assertTrue(V18AuxRow(ts = 0).isEmpty)
    }

    @Test
    fun malformedBlobsDegradeToAbsentRatherThanThrow() {
        assertTrue(V18AuxCodec.unpack(ByteArray(0), 5).isEmpty)
        assertTrue(V18AuxCodec.unpack(byteArrayOf(2, -1, -1), 5).isEmpty)                // header cut short
        assertTrue(V18AuxCodec.unpack(byteArrayOf(99, -1, -1, -1, -1, 1, 2), 5).isEmpty)  // future version
        // A v1 blob (the pre-#861 layout, u16 bitmap and fused @36/@106 u16 slots) is an UNKNOWN version
        // to a v2 reader, so it reads back as "nothing known" instead of being sliced against the wrong
        // slot table. The format never shipped, so the only such rows possible are on a local build.
        assertTrue(V18AuxCodec.unpack(byteArrayOf(1, -1, 0x7F, 1, 2, 3, 4), 5).isEmpty)
        // Truncated body: bitmap 0b0110 claims slots 1 and 2 (1 byte each) but only one body byte
        // follows — slot 1 decodes and slot 2 must read absent rather than borrowing a byte.
        val partial = V18AuxCodec.unpack(byteArrayOf(2, 0b0000_0110, 0, 0, 0, 42), 5)
        assertEquals(42L, partial.rrCount)
        assertNull(partial.cardiacFlags)
        assertEquals(5L, partial.ts)
    }

    /**
     * A 4-byte slot must survive at full width AND decode to the same NUMBER Swift decodes. Both fixtures
     * have bit 31 set, which is the case a 32-bit decoded domain gets wrong — the literals below are the
     * Swift suite's, verbatim.
     */
    @Test
    fun wideSlotsSurviveAtFullWidth() {
        val r = V18AuxRow(ts = 0, recordIndex = 4_275_878_552L, unknownF32Bits = 3_232_194_973L)
        val back = V18AuxCodec.unpack(V18AuxCodec.pack(r), 0)
        assertEquals(4_275_878_552L, back.recordIndex)   // 0xFEDCBA98
        assertEquals(3_232_194_973L, back.unknownF32Bits) // 0xC0A7619D
        assertTrue("both fixtures must exercise bit 31", back.recordIndex!! > Int.MAX_VALUE)
    }

    /**
     * The exact bytes the Swift codec produces for the real fixture's slots. Hard-coded rather than
     * derived, so a one-sided edit to either codec's layout fails HERE instead of silently writing blobs
     * the other platform cannot read out of a `.noopbak`.
     */
    @Test
    fun fixtureRowPacksToTheExactCrossPlatformBytes() {
        val a = V18AuxRow(
            ts = ts, recordIndex = 25_443_699L, rrCount = 2L, cardiacFlags = 0L, hrQualityFlags = 141L,
            heartRateAlt = 101L, rrPacked = 25_444L, cardiacStatus = 255L, stepCadence = 170L,
            statusWord = 1_792L, statusWord1 = 3_073L, statusWord2 = 3_074L, auxByte82 = 0L,
            opticalBaselineA = 101L, opticalBaselineB = 111L, opticalAmpA = 30L, opticalAmpB = 30L,
            unknownF32Bits = 3_232_194_973L,
        )
        val hex = V18AuxCodec.pack(a).joinToString("") { "%02x".format(it) }
        // The BODY is byte-for-byte what v1 wrote: splitting @36/@37 and @106/@107 out of their fused u16
        // slots emits the same two bytes in the same order (a LE u16 is its low byte then its high byte).
        // Only the header moved — version 1 -> 2, and a u16 bitmap -> u32 because 17 slots need 17 bits.
        assertEquals(
            "02ffff0100" +      // version 2, bitmap 0x0001FFFF u32 LE (all 17 slots present)
                "733d8401" +    // record_index      25443699 u32 LE
                "02" +          // rr_count          2
                "00" +          // cardiac_flags     0
                "8d" +          // hr_quality_flags  141 (0x8D) @36
                "65" +          // heart_rate_alt    101        @37
                "6463" +        // rr_packed         25444 u16 LE
                "ff" +          // cardiac_status    255
                "aa" +          // step_cadence      170
                "0007" +        // status_word       1792 u16 LE
                "010c" +        // status_word_1     3073 u16 LE
                "020c" +        // status_word_2     3074 u16 LE
                "00" +          // aux_byte_82       0
                "65" +          // optical_baseline_a 101       @106
                "6f" +          // optical_baseline_b 111       @107
                "1e" +          // optical_amp_a     30
                "1e" +          // optical_amp_b     30
                "9d61a7c0",     // unknown_f32_113 bits 0xC0A7619D u32 LE
            hex,
        )
    }
}
