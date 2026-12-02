package com.noop.protocol

import com.noop.data.BatteryRow
import com.noop.data.DynAccelDiag
import com.noop.data.EcgWaveformRow
import com.noop.data.EventEntry
import com.noop.data.GravityRow
import com.noop.data.HrRow
import com.noop.data.PpgHrRow
import com.noop.data.PpgWaveformRow
import com.noop.data.RespRow
import com.noop.data.RrRow
import com.noop.data.SkinTempRow
import com.noop.data.SleepStateRow
import com.noop.data.V18AuxRow
import com.noop.data.V18AuxSlot
import com.noop.data.Spo2Row
import com.noop.data.StepRow
import com.noop.data.StreamBatch
import com.noop.data.StreamPersistence

/**
 * How stale the strap RTC must be before the `(wall - device)` offset is applied to a historical record's
 * own unix second. BELOW this the offset is discarded and the raw stamp is kept verbatim, so an everyday
 * drift of seconds-to-minutes never reaches stored timestamps. Shared with [ChunkClockDiag] so the strap
 * log's `corr=on|off` cannot disagree with what the decoder actually did. Twin of the Swift
 * `histStaleClockThresholdSec`.
 */
const val HIST_STALE_CLOCK_THRESHOLD_SEC = 86_400   // 1 day

/**
 * #891: packet types an offload legitimately carries that [extractHistoricalStreams] has no rows for, so
 * reaching the `else` branch is expected rather than a finding. Both decode to zero rows BY DESIGN —
 * CONSOLE_LOGS is strap-side debug text, METADATA is envelope bookkeeping — and counting them on every sync
 * would bury the one signal [com.noop.data.StreamBatch.unhandledPacketTypes] exists to surface. Nothing else
 * is excluded, including named-but-unhandled types like `HISTORICAL_IMU_DATA_STREAM(52)`: those are exactly
 * the interesting ones. Keep in lockstep with Swift's `expectedUnhandledHistoricalTypes`.
 */
val EXPECTED_UNHANDLED_HISTORICAL_TYPES: Set<String> = setOf("METADATA", "CONSOLE_LOGS")

/*
 * Historical (offload) decode for the WHOOP 4.0 — the type-47 HISTORICAL_DATA path.
 *
 * Faithful port of three macOS Swift pieces:
 *   - the `postHooks["historical_data"]` decoder (Packages/WhoopProtocol/.../PostHooks.swift),
 *     which decodes a type-47 record's biometric block using the per-version field table baked
 *     into whoop_protocol.json (V24/V12 = full DSP block; V5/V7/V9 = generic HR/RR only),
 *   - `classifyHistoricalMeta` (Packages/WhoopProtocol/.../HistoricalMeta.swift), the METADATA
 *     classifier the offload state machine uses, and
 *   - `extractHistoricalStreams` (Packages/WhoopProtocol/.../HistoricalStreams.swift), which turns
 *     a batch of parsed offload frames into datastore rows.
 *
 * WHY this lives here and not in [Framing.parseFrame]: the live [Framing] decoder deliberately
 * does NOT decode type-47 (it only handles REALTIME_DATA / EVENT / COMMAND_RESPONSE / METADATA),
 * exactly like the Swift live path. Historical records are decoded only during a backfill, so the
 * type-47 decoder is kept on the offload path to mirror the Swift split precisely.
 *
 * The frame envelope is identical to Framing.kt's: [0]=0xAA, [1..2]=len u16 LE, [3]=crc8(len),
 * [4]=packet type (47 here), [5]=record VERSION (NOT a sequence byte for type-47 — the schema
 * note says "Version = seq byte (frame[5])"), [6..]=record. Field offsets in the version table
 * are FRAME-ABSOLUTE (= openwhoop data offset + 7). All multi-byte values are little-endian.
 */

// MARK: - plausible-timestamp bounds (#547)

/**
 * Lowest unix-second a real WHOOP record can carry (2023-11). A bad strap clock/flash (pikapik, #547)
 * emits records whose `unix` decodes to scattered garbage — far-past (year 2024/2019/…), a year-2027
 * spike (1_827_642_881), and even a FUTURE date. Those land in the DB verbatim and pollute the
 * day-windowed analytics (one ~12 h block re-attributed to every day; a future row surfacing as
 * "last night · 12 Jul"). Reuses the same 1.7 B floor already used to validate GET_DATA_RANGE words
 * (WhoopBleClient.dataRangeNewestUnix). Below this → drop the record.
 */
const val MIN_PLAUSIBLE_UNIX: Long = 1_700_000_000L

/**
 * How far past the offload wall-clock a record may be stamped (#547). A historical record can NEVER
 * post-date its own capture, so anything more than one day ahead of "now" is a bad-clock artefact —
 * drop it. One day of slack absorbs benign timezone/RTC skew without admitting a future-dated row.
 */
const val FUTURE_MARGIN: Long = 86_400L

/**
 * SESSION-RELATIVE slack (#547): how far OUTSIDE the strap's own GET_DATA_RANGE oldest/newest markers a
 * record may still be stamped before it's treated as wandering-clock pollution. The strap reports its
 * banked history span [oldest, newest] for THIS sync; a real record cannot predate the oldest banked marker
 * nor post-date the newest by more than benign skew, so a record dated MONTHS off the strap's OWN window is
 * a bad-clock artefact even when it clears the absolute 2023-11 floor (e.g. a 2024-12-25 record against a
 * 2026 strap window). 7 days absorbs marker jitter / a still-banking newest edge / DST while still catching
 * the months-off garbage. Kept in lockstep with Swift `HistoricalStreams.swift` SESSION_RANGE_MARGIN.
 */
const val SESSION_RANGE_MARGIN: Long = 7L * 86_400L

/**
 * #520: the stillness cut for the `dynamic_acceleration` diagnostic. Borrowed from
 * `SleepStager.gravityStillThresholdG` (0.01 g) as a REFERENCE point, not because the two measure the same
 * thing — the stager thresholds a per-sample DELTA between consecutive gravity vectors, while this field is
 * an ABSOLUTE gravity-removed magnitude at one instant. Both approach 0 when the wrist is still, so the same
 * cut is a sensible starting point, but a matching still-fraction would not prove the two are equivalent.
 * Duplicated as a literal rather than imported — this is the wire layer and must not depend on the analytics
 * layer. If the stager's constant moves, move this one with it. Twin of Swift `dynAccelStillThresholdG`.
 */
const val DYN_ACCEL_STILL_THRESHOLD_G: Double = 0.01

// MARK: - little-endian readers (null when out of range; mirror PostHooks.swift u8/u16/u32/f32)

private fun ByteArray.histU8(off: Int, limit: Int): Int? =
    if (off >= 0 && off + 1 <= limit) this[off].toInt() and 0xFF else null

private fun ByteArray.histU16(off: Int, limit: Int): Int? =
    if (off >= 0 && off + 2 <= limit) (this[off].toInt() and 0xFF) or ((this[off + 1].toInt() and 0xFF) shl 8)
    else null

/** Signed little-endian i16 (two's complement) -> Int. null when out of range. Mirrors Swift `readI16`. */
private fun ByteArray.histI16(off: Int, limit: Int): Int? {
    if (off < 0 || off + 2 > limit) return null
    val u = (this[off].toInt() and 0xFF) or ((this[off + 1].toInt() and 0xFF) shl 8)
    return if (u >= 0x8000) u - 0x10000 else u
}

/**
 * Unsigned little-endian u32 -> Long. null when out of range.
 *
 * THE RETURN TYPE IS LOAD-BEARING: keep a u32 in the Long (unsigned) domain all the way to the
 * decoded map. Kotlin's Int is 32-bit where Swift's is 64-bit, so `toInt()` on a value with bit 31
 * set decodes to a NEGATIVE number here and the full unsigned value in Swift from byte-identical
 * bytes — a cross-platform divergence the per-platform fixture-hex tests cannot see (the wire bytes
 * match and each suite asserts its own platform's answer). PR #848 hit this in the v18 storage codec
 * and PR #869 in `record_index@11`; for `unix` the consequence is worse than a wrong number, because
 * a negative timestamp fails the #547 `plausible()` floor and [extractHistoricalStreams] drops the
 * record outright — total, silent history loss on Android only, from 2038-01-19 onward.
 *
 * Read a u32 into an Int ONLY where the field is provably bounded below 2^31; otherwise carry the
 * Long. Reading it out of a parsed map needs `longOrNull`, NOT `intOrNull` — the latter re-narrows
 * with `toInt()` and silently undoes this.
 */
private fun ByteArray.histU32(off: Int, limit: Int): Long? {
    if (off < 0 || off + 4 > limit) return null
    return (this[off].toLong() and 0xFFL) or
        ((this[off + 1].toLong() and 0xFFL) shl 8) or
        ((this[off + 2].toLong() and 0xFFL) shl 16) or
        ((this[off + 3].toLong() and 0xFFL) shl 24)
}

/**
 * Re-widen a 32-bit value that was narrowed to `Int` back into the UNSIGNED 0..4294967295 domain.
 *
 * Kotlin's `Int` is 32-bit and Swift's is 64-bit, so any u32 with bit 31 set (`record_index` late in a
 * strap's life, `unknown_f32_113` whenever the float is negative) reads NEGATIVE on this side and
 * POSITIVE on Swift's from byte-identical input. Anywhere such a value crosses into a stored or compared
 * number rather than staying as raw bytes, it goes through here first so the two platforms agree.
 */
private fun Int?.asU32(): Long? = this?.toLong()?.and(0xFFFF_FFFFL)

/**
 * IEEE-754 float32 LE -> Double (exact, NO rounding). null when out of range.
 * Port of PostHooks.swift `f32`: read the 4 bytes as a u32 bit-pattern, reinterpret as Float,
 * then widen to Double. Kotlin's `Float.fromBits(Int)` is the exact analog of
 * `Float(bitPattern:)`; widening Float -> Double is value-preserving.
 */
private fun ByteArray.histF32(off: Int, limit: Int): Double? {
    val bits = histU32(off, limit) ?: return null
    return Float.fromBits(bits.toInt()).toDouble()
}

/**
 * One decoded type-47 field-layout VERSION. Frame-absolute offsets, lifted verbatim from the
 * `HISTORICAL_DATA.versions` table in whoop_protocol.json. `rrFirstOff` is where the (up to 4)
 * u16 R-R intervals begin. A null DSP-block offset means that field is absent for the version.
 */
private data class HistVersion(
    val unixOff: Int,
    val hrOff: Int,
    val rrCountOff: Int,
    val rrFirstOff: Int,
    // Full DSP biometric block (V24 / V12 only); null on the generic V5/V7/V9 records.
    val spo2RedOff: Int? = null,
    val spo2IrOff: Int? = null,
    val skinTempRawOff: Int? = null,
    val respRateRawOff: Int? = null,
    val gravityXOff: Int? = null,
    val gravityYOff: Int? = null,
    val gravityZOff: Int? = null,
)

/**
 * V24 layout (this WHOOP 4.0; verified on 762 device records per the schema note). V12 shares the
 * exact same DSP layout ("ref":"24"). Offsets are FRAME-ABSOLUTE, copied from whoop_protocol.json.
 */
private val HIST_V24 = HistVersion(
    unixOff = 11,
    hrOff = 21,
    rrCountOff = 22,
    rrFirstOff = 23,
    spo2RedOff = 68,
    spo2IrOff = 70,
    skinTempRawOff = 72,
    respRateRawOff = 80,
    gravityXOff = 40,
    gravityYOff = 44,
    gravityZOff = 48,
)

/** Generic HR/RR-only record (V5; V7/V9 share it via "ref":"5"). No DSP sensor block. */
private val HIST_V5 = HistVersion(
    unixOff = 11,
    hrOff = 21,
    rrCountOff = 22,
    rrFirstOff = 23,
)

/** Resolve a record version (frame[5]) to its field layout, or null if the layout is unmapped. */
private fun histVersionLayout(version: Int): HistVersion? = when (version) {
    24, 12 -> HIST_V24
    5, 7, 9 -> HIST_V5
    else -> null
}

/**
 * Decode a single type-47 HISTORICAL_DATA frame into the same flat parsed-map keys the Swift
 * `postHooks["historical_data"]` produces. Returns null when the frame is not a valid type-47
 * record (wrong SOF/too short/failed CRC/unmapped version) — callers skip those, matching the
 * Swift `if !r.ok || r.crcOK == false { continue }` + unmapped-layout guard.
 *
 * Keys emitted (only when present in the frame): `hist_version`, `unix`, `heart_rate`, `rr_count`,
 * `rr_intervals` (List<Int>), `spo2_red`, `spo2_ir`, `skin_temp_raw`, `resp_rate_raw`, `gravity_x`,
 * `gravity_y`, `gravity_z`. These match the keys [extractHistoricalStreams] reads.
 */
fun decodeHistorical(frame: ByteArray, family: DeviceFamily = DeviceFamily.WHOOP4): Map<String, Any?>? {
    if (frame.size < 8 || frame[0] != 0xAA.toByte()) return null

    // Integrity gate: the FULL verdict from the shared Framing parser — header checksum, payload
    // CRC32 and the structural length together — so a garbled or forged offload frame can never
    // inject rows. `ok` alone is now that verdict, so the old extra `crcOk == false` clause would be
    // a second, weaker copy of the same question. parseFrame leaves type-47's `parsed` empty (the
    // live decoder skips type-47), so we decode the record ourselves below.
    //
    // Returning null for a rejected frame is ALSO what gets it archived: [rejectedHistoricalRecords]
    // reads exactly this outcome, so a frame the tightened verdict now refuses is preserved raw
    // before the trim ack rather than dropped (D8).
    val checked = Framing.verifyFrame(frame, family)
    if (!checked.ok) return null

    // D7: named inner fields come only from payload bytes — the record's own CRC32 trailer is never
    // decoded as a field. The verdict above already fixed the frame's exact length, so this is the
    // trailer start; it is still derived through the one shared helper rather than assumed.
    val limit = Framing.payloadLimit(frame, family)

    // WHOOP 5.0/MG has the longer puffin envelope (record @8), so its v18 layout is decoded separately
    // at its own absolute offsets (port of Swift decodeWhoop5Historical). WHOOP 4 below is unchanged.
    if (family == DeviceFamily.WHOOP5) return decodeWhoop5Historical(frame, limit)
    if (family != DeviceFamily.WHOOP4) return null
    if (frame[4].toInt() and 0xFF != PacketType.HISTORICAL_DATA.rawValue) return null

    val version = frame[5].toInt() and 0xFF

    // WHOOP 4.0 **v25** historical layout (issue #30). RE'd from 45 real records on v1.92+ full dumps
    // (faklei / FrankdeJong / tchoucker15): an 84-byte record with `unix` @11 (u32 LE) and the DSP
    // gravity vector @73/75/77 as 3×i16 LE / 16384 — |gravity| ≈ 1 g on 45/45 records. Bytes 23-72 are
    // the optical PPG waveform; per-second HR is NOT stored in v25 (PPG-derived), so this yields motion
    // + timestamp — exactly what the sleep stager gates on. Additive + version-gated; v18/v24/v26
    // untouched. Mirrors Swift PostHooks "historical_data" v25 case.
    if (version == 25 && frame.size >= 79) {
        val out = LinkedHashMap<String, Any?>()
        out["hist_version"] = version
        // Long, not Int — see [histU32]. Pinned by `whoop4_v25_synthetic_unix_high_bit`.
        frame.histU32(11, limit)?.let { out["unix"] = it }
        fun grav(off: Int): Double? {
            val u = frame.histU16(off, limit) ?: return null
            return (if (u >= 32768) u - 65536 else u).toDouble() / 16384.0   // i16 LE, ±2 g full-scale
        }
        val gx = grav(73); val gy = grav(75); val gz = grav(77)
        if (gx != null && gy != null && gz != null) {
            val mag = Math.sqrt(gx * gx + gy * gy + gz * gz)
            if (mag in 0.5..1.5) {   // a real DSP orientation vector is ~1 g; reject garbage
                out["gravity_x"] = gx; out["gravity_y"] = gy; out["gravity_z"] = gz
            }
        }
        out["rr_intervals"] = ArrayList<Int>()
        return out
    }

    // Unmapped firmware version: instead of dropping the whole record (→ no HR/R-R/gravity → no sleep,
    // and on Android this previously meant ZERO data for a strap on newer firmware — the macOS
    // issue-#30 fix that never reached Android; the likely cause of #77 on some WHOOP 4 straps), fall
    // back to the canonical v24 DSP layout. Firmware versions overwhelmingly share it (V12 == V24). We
    // accept the fallback ONLY if it decodes to physically-real data (validated at the end) so a wrong
    // layout can never store garbage. Mapped versions are unaffected. Mirrors Swift PostHooks
    // "historical_data" (PostHooks.swift). (#30 / #77)
    val mapped = histVersionLayout(version)
    val usingFallback = mapped == null
    val layout = mapped ?: HIST_V24

    val out = LinkedHashMap<String, Any?>()
    out["hist_version"] = version

    // unix is the record's REAL unix seconds (no clock offset needed for type-47).
    // Long, not Int — see [histU32]. Pinned by `whoop4_v24_synthetic_unix_high_bit`.
    frame.histU32(layout.unixOff, limit)?.let { out["unix"] = it }
    frame.histU8(layout.hrOff, limit)?.let { out["heart_rate"] = it }
    val rrn = frame.histU8(layout.rrCountOff, limit) ?: 0
    out["rr_count"] = rrn

    // Up to 4 R-R intervals (u16, ms). Drop 0 ms placeholders, matching PostHooks (`v != 0`).
    val rrVals = ArrayList<Int>()
    for (i in 0 until minOf(rrn, 4)) {
        val v = frame.histU16(layout.rrFirstOff + i * 2, limit)
        if (v != null && v != 0) rrVals.add(v)
    }
    out["rr_intervals"] = rrVals

    // Full DSP block (V24/V12 only). Each read is guarded; absent fields are simply not emitted.
    layout.spo2RedOff?.let { off -> frame.histU16(off, limit)?.let { out["spo2_red"] = it } }
    layout.spo2IrOff?.let { off -> frame.histU16(off, limit)?.let { out["spo2_ir"] = it } }
    layout.skinTempRawOff?.let { off -> frame.histU16(off, limit)?.let { out["skin_temp_raw"] = it } }
    layout.respRateRawOff?.let { off -> frame.histU16(off, limit)?.let { out["resp_rate_raw"] = it } }
    layout.gravityXOff?.let { off -> frame.histF32(off, limit)?.let { out["gravity_x"] = it } }
    layout.gravityYOff?.let { off -> frame.histF32(off, limit)?.let { out["gravity_y"] = it } }
    layout.gravityZOff?.let { off -> frame.histF32(off, limit)?.let { out["gravity_z"] = it } }

    // Validate the v24-layout guess for an unmapped version: gravity is the DSP-separated orientation
    // vector, so |gravity| ≈ 1 g on a real record regardless of motion, and HR is physiological. If the
    // guess doesn't fit this firmware the decoded values are random — drop the record rather than store
    // garbage (same outcome as before the fallback). Mapped versions skip this entirely. (#30 / #77)
    if (usingFallback) {
        val gx = (out["gravity_x"] as? Double) ?: Double.NaN
        val gy = (out["gravity_y"] as? Double) ?: Double.NaN
        val gz = (out["gravity_z"] as? Double) ?: Double.NaN
        val mag = Math.sqrt(gx * gx + gy * gy + gz * gz)
        val hr = (out["heart_rate"] as? Int) ?: 0
        if (!(mag in 0.8..1.2 && hr in 25..230)) return null
    }

    return out
}

/**
 * The WHOOP 5/MG type-47 `hist_version` values THIS platform has a real field map for. Every other
 * version reaches no decoder at all: [decodeWhoop5Historical] returns null and nothing but the raw bytes
 * of the record can preserve it.
 *
 * This is the single source of truth for "does NOOP-Android understand this layout": the version gates in
 * [decodeWhoop5Historical] and the v26 branch of [extractHistoricalStreams] read nothing else, and
 * [rejectedHistoricalRecords] uses it to decide which records must be archived raw. Keeping one set means
 * the two can never disagree — the failure mode this replaced was a record from an unmapped layout that
 * happened to decode a plausible `unix` and `gravity_x`/`heart_rate` slipping past the archive filter, so
 * its bytes were kept nowhere at all and the strap freed them on the very next trim ack.
 *
 * ⚠️ DELIBERATELY NARROWER THAN THE SWIFT `mappedWhoop5HistoricalVersions`, which is `[18, 20, 21, 26]`.
 * Swift's `decodeWhoop5Historical` dispatches v20 (raw optical block) and v21 (raw 6-axis IMU) through
 * `decodeWhoop5HistoricalV2021`; the Kotlin historical path has no such branch — `Whoop5RawOptical` and
 * `Whoop5RawImu` exist here but are wired to the LIVE deep-buffer route in `WhoopBleClient`, not to the
 * type-47 historical dispatch. Claiming 20/21 here would assert a field map Android does not have, which
 * is precisely the "it holds by accident" class of bug this constant was introduced to close. The archive
 * OUTCOME is unchanged either way today: an unmapped 5/MG version already decodes to null on Android and
 * so was already archived by the decode-outcome route. Add a version here only when a decoder for it
 * lands on this side. Pinned by `UnmappedHistoricalLayoutTest`.
 */
val MAPPED_WHOOP5_HISTORICAL_VERSIONS: Set<Int> = setOf(16, 18, 20, 21, 26)

/**
 * Decode a WHOOP 5.0/MG type-47 **version-16** record, the flash-banked raw ECG record (#2847). Twin of
 * the Swift `decodeWhoop5HistoricalV16`.
 *
 * `TOGGLE_LABRADOR_RAW_SAVE(125)=1` banks an MG's ECG generation to flash as these, and they arrive in the
 * ordinary history offload rather than on a live channel, which is why every realtime listen in #891
 * reported silence while the strap was in fact recording. @ayiskakov found the record carries the ECG,
 * @meta1971 confirmed the layout and the 500-samples-per-strap-second throughput, and @bhelm had specified
 * the frame in `docs/PROTOCOL_ECG.md` before anyone had decoded one.
 *
 * This function reads NO offsets of its own. [Whoop5Ecg.parseR16] is the decoder, it is CRC-gated, and
 * `Whoop5EcgR16Test` pins it byte-for-byte; all that happens here is publishing what it already read. A
 * record that fails either puffin CRC decodes to nothing.
 *
 * `unix` is read from the record's own `strapSeconds`, which sits at @15, the slot v18/v20/v21/v26 all
 * carry unix in. That the two are the same quantity is an INFERENCE from the layout and not a measurement:
 * no capture in this repository pairs an R16 record with a known wall clock. What makes it safe to act on
 * is the failure mode, not the confidence: the #547 plausibility gate checks every record's own ts, so a
 * record whose @15 is not a real unix second is dropped by the extraction and falls to the raw archive
 * exactly as it does today.
 *
 * Nothing here is named `heart_rate` or `gravity_*`, and that is not an oversight. `averageHR` is the
 * strap's own session average over a reading, not a per-second wrist rate, so publishing it under the
 * scoring funnel's name would feed a recovery input from a signal nobody has validated for it. Under
 * `ecg_avg_hr` it is readable and inert.
 *
 * The record's BYTES do not travel through this map. The Swift twin has to carry them in `parsed` as a
 * byte array, because its `extractHistoricalStreams` is handed `ParsedFrame`s rather than frames; this one
 * is handed the frames, so [extractHistoricalStreams] reads the inner record straight out of one.
 */
private fun decodeWhoop5HistoricalV16(frame: ByteArray, limit: Int): Map<String, Any?>? {
    if (frame.histU8(8, limit) != PacketType.HISTORICAL_DATA.rawValue) return null
    if (frame.histU8(9, limit) != Whoop5Ecg.R16_REVISION) return null
    val p = Whoop5Ecg.r16FromFrame(frame) ?: return null
    val out = LinkedHashMap<String, Any?>()
    out["hist_version"] = Whoop5Ecg.R16_REVISION
    // Long, not Int: an unsigned 32-bit field, and a narrowed unix goes NEGATIVE past 2038 and fails the
    // #547 floor. See [histU32], and the two synthetic high-bit fixtures in decoder_oracle.json.
    out["unix"] = p.strapSeconds
    out["ecg_sequence"] = p.sequence
    out["ecg_sample_count"] = p.sampleCount
    out["ecg_signal_quality"] = p.signalQualityRaw
    out["ecg_progress"] = p.progress.raw
    out["ecg_avg_hr"] = p.averageHR
    out["ecg_leads_off_count"] = p.leadsOffCountRaw
    return out
}

/**
 * WHOOP 5/MG historical layouts v20 (optical) and v21 (raw 6-axis IMU). Port of the Swift
 * `decodeWhoop5HistoricalV2021`, which this platform has had the decoders for all along:
 * [Whoop5RawOptical] and [Whoop5RawImu] existed here but were wired only to the live deep-buffer route,
 * never to the type-47 historical dispatch, so an offloaded v20 or v21 record decoded to null.
 *
 * Both versions reuse the v18 record header: layout version @9, a marker byte @10 (0x81 on v20, 0x80 on
 * v21), the monotonic record index @11 and the unix time @15.
 *
 * What this does NOT do is make those nights stageable. Neither layout carries a per-second heart rate
 * or a gravity vector; they carry raw sensor channels that no engine reads, and mapping those channels
 * to a physiological value is the open work on #1992. What it does give is the same decode both
 * platforms have, a real unix and record index for records that previously yielded nothing at all, and
 * the raw arrays on the device for analysis.
 *
 * The reject archive still keeps these records. Its decode-outcome test asks whether a record yielded a
 * unix AND either a heart rate or gravity, not merely whether it decoded, so a record that decodes into
 * unread channels is still archived. That ordering is deliberate: had the archive still asked "did it
 * decode at all", this port would have silently stopped preserving the very bytes the channel mapping
 * needs. `whoop5V20StillArchivedAfterItDecodes` pins it.
 */
private fun decodeWhoop5HistoricalV2021(frame: ByteArray, version: Int, limit: Int): Map<String, Any?>? {
    val out = LinkedHashMap<String, Any?>()
    out["hist_version"] = version
    frame.histU8(10, limit)?.let { out["layout_marker"] = it }
    // Long, not Int, for both: these are UNSIGNED 32-bit fields and Kotlin's Int is 32-bit where Swift's
    // is 64-bit, so narrowing makes a value with bit 31 set decode differently on the two platforms from
    // byte-identical bytes. Same rule the v18 branch above documents at length.
    frame.histU32(11, limit)?.let { out["record_index"] = it }
    frame.histU32(15, limit)?.let { out["unix"] = it }

    if (version == 21) {
        // TWO blocks of three 100-sample i16 channels: accelerometer (@28/@228/@428) then gyroscope
        // (@640/@840/@1040). Emitted as RAW i16 arrays with no scaling, exactly as Swift does; the
        // physical scales (1/4096 g/LSB accel, 2000/32768 dps/LSB gyro) belong to Whoop5RawImu.decode.
        // A channel is emitted only when all 100 samples are readable, so a truncated record yields the
        // header fields and no half-arrays.
        for ((name, start) in WHOOP5_V21_CHANNELS) {
            val samples = ArrayList<Int>(100)
            for (i in 0 until 100) {
                val v = frame.histI16(start + i * 2, limit) ?: break
                samples.add(v)
            }
            if (samples.size == 100) out[name] = samples
        }
        out["sensor_channel_samples"] = 100
        return out
    }

    // version == 20: five repeated optical-measurement blocks, each one shared header plus two channel
    // slots. The two channels in a block are a detector/readout pair for ONE measurement configuration,
    // not two wavelengths, and no wavelength or absolute unit is asserted here. See Whoop5RawOptical for
    // the evidence behind the 25-sample block length and the 20-bit-in-i32 sample container.
    val optical = Whoop5RawOptical.decode(frame) ?: return out
    out["sensor_block_count"] = optical.blocks.size
    var present = 0
    for (block in optical.blocks) {
        out["block_b${block.index}_header"] = block.rawHeader
        out["block_b${block.index}_sample_count"] = block.sampleCount
        if (block.sampleCount <= 0) continue
        for ((channelIndex, channel) in block.channels.withIndex()) {
            out["channel_b${block.index}_$channelIndex"] = channel.samples
            present++
        }
    }
    out["sensor_channel_samples"] = optical.blocks.maxOfOrNull { it.sampleCount } ?: 0
    out["sensor_channels_present"] = present
    return out
}

/** v21's six raw IMU channels and their absolute offsets. Twin of the Swift `channels` table. */
private val WHOOP5_V21_CHANNELS: List<Pair<String, Int>> = listOf(
    "accel_x" to 28, "accel_y" to 228, "accel_z" to 428,
    "gyro_x" to 640, "gyro_y" to 840, "gyro_z" to 1040,
)

/**
 * True when [frame] is a WHOOP 5/MG type-47 record whose layout version has NO field map on this
 * platform — the records that are never re-derivable from anything NOOP stores. Non-type-47 and
 * too-short frames are false. Twin of the Swift `isUnmappedWhoop5HistoricalRecord`.
 */
fun isUnmappedWhoop5HistoricalRecord(frame: ByteArray): Boolean {
    if (frame.size <= 9 || (frame[8].toInt() and 0xFF) != PacketType.HISTORICAL_DATA.rawValue) return false
    return (frame[9].toInt() and 0xFF) !in MAPPED_WHOOP5_HISTORICAL_VERSIONS
}

/**
 * WHOOP 5.0/MG type-47 "v18" historical decode. The puffin envelope is longer, so the record starts at
 * byte 8 (type@8, version@9) and fields sit at their WHOOP5-ABSOLUTE offsets — NOT the WHOOP4 V24 layout
 * shifted by +4 (that decodes to garbage on v18). Offsets verified against real worn/off-wrist frames
 * (the data is the arbiter): unix@15, hr@22, rr@24+, gravity@45/49/53, and per-second fields each gated
 * to a physical range so a wrong offset on unmapped firmware stores nothing; further fields (aux thermal
 * @69/71, status words @75/77/79, the @81 band-flag nibbles, aux byte @82) are read off the same real
 * frames. Mirrors Swift `decodeWhoop5Historical`, and emits the same keys [extractHistoricalStreams] reads.
 * v26 (PPG) and other
 * versions aren't stored, so they return null here (skipped), matching the Swift raw-region treatment.
 */
private fun decodeWhoop5Historical(frame: ByteArray, limit: Int): Map<String, Any?>? {
    if (frame.histU8(8, limit) != PacketType.HISTORICAL_DATA.rawValue) return null
    val version = frame.histU8(9, limit) ?: return null
    // One gate, one list: every version this function maps must appear in
    // [MAPPED_WHOOP5_HISTORICAL_VERSIONS], and every version in that set must be handled here or (v26)
    // by [decodeWhoop5HistoricalV26] from [extractHistoricalStreams]. That set is what decides whether a
    // record gets archived raw, so the two cannot be allowed to drift; `UnmappedHistoricalLayoutTest`
    // pins the lockstep against the decoder's actual behaviour.
    if (version == 20 || version == 21) return decodeWhoop5HistoricalV2021(frame, version, limit)
    if (version == 16) return decodeWhoop5HistoricalV16(frame, limit)
    if (version != 18) return null

    val out = LinkedHashMap<String, Any?>()
    out["hist_version"] = version
    // @11 a per-record counter: +1 every record, independent of unix (advances across gaps); seen on
    // two straps. @11 is only the low byte — read the full u32 LE.
    // Emitted as a Long, NOT narrowed to Int: this is an UNSIGNED 32-bit field and Kotlin's Int is
    // 32-bit while Swift's is 64-bit, so `toInt()` made a value with bit 31 set decode to
    // -1_062_772_323 here and 3_232_194_973 in Swift from byte-identical bytes — a cross-platform
    // decode divergence the per-platform fixture-hex tests cannot see (same bytes, each suite asserting
    // its own answer). PR #848 hit the same 32-vs-64-bit split in the storage codec. Pinned on both
    // platforms by the `whoop5_v18_synthetic_record_index_high_bit` fixture in decoder_oracle.json.
    frame.histU32(11, limit)?.let { out["record_index"] = it }
    // Same unsigned-domain rule, and here it is not merely a wrong number: a narrowed `unix` goes
    // NEGATIVE past 2038-01-19, fails the #547 plausibility floor, and the record is dropped — see
    // [histU32]. Pinned by `whoop5_v18_synthetic_unix_high_bit`.
    frame.histU32(15, limit)?.let { out["unix"] = it }
    frame.histU8(22, limit)?.let { out["heart_rate"] = it }
    val rrn = frame.histU8(23, limit) ?: 0
    out["rr_count"] = rrn
    val rrVals = ArrayList<Int>()
    val rawTicks = ArrayList<Int>()
    for (i in 0 until minOf(rrn, 4)) {
        if (24 + i * 2 + 2 > limit) break
        val v = frame.histU16(24 + i * 2, limit)
        if (v != null && v != 0) {
            rawTicks.add(v)
            rrVals.add(Whoop5RR.milliseconds(v))
        }
    }
    out["rr_intervals"] = rrVals
    out["rr_raw_ticks"] = rawTicks
    out["rr_source_channel"] = RrSourceChannel.WHOOP5_HISTORICAL.code
    // Bytes adjacent to the HR/R-R fields: @36 is a FLAG byte and @37 a duplicate heart rate — not the
    // two halves of one fixed-point HR; the others are carried raw (meaning not pinned).
    frame.histU8(33, limit)?.let { out["cardiac_flags"] = it }
    // @36 was read as the low half of a u16 `hr_fixed_8_8` with bpm = value/256. Over 18,650 real v18
    // records that model is false. Bit 4 is NEVER set (0/18,650 — a genuine 8.8 fraction sets it ~50% of
    // the time, and it is the ONLY bit never set); 95.02% of values land in 0x80–0x8F where uniform would
    // be 6.25%, over just 40 distinct values, sd 26.5 vs 73.9 for a uniform byte. The "corr 0.989 with
    // hr@22" that justified the old name was circular — the u16 is literally hr@22 (carried at @37) plus
    // this flag byte over 256, so the residual is a flat +0.504 ± 0.189. Bit 7 reads as a VALIDITY bit:
    // with it clear (n=748) rr_count == 0 in 70.32% of records vs 19.82% with it set, and the @108/@109
    // sentinel fires in 69.65% vs 1.32%. The remaining bits are unpinned, so the byte ships raw.
    frame.histU8(36, limit)?.let { out["hr_quality_flags"] = it }   // bit7 = valid, bit4 never set
    // @37 duplicates heart_rate@22 — equal in 99.575% of records (18,523/18,602), differing only by
    // -6…+2, and it only tracks HR while @36 bit7 is set (99.74% exact vs 94.12% when clear).
    frame.histU8(37, limit)?.let { out["heart_rate_alt"] = it }
    frame.histU16(38, limit)?.let { out["rr_packed"] = it }
    frame.histU8(40, limit)?.let { out["cardiac_status"] = it }
    frame.histF32(45, limit)?.let { out["gravity_x"] = it }
    frame.histF32(49, limit)?.let { out["gravity_y"] = it }
    frame.histF32(53, limit)?.let { out["gravity_z"] = it }

    // Per-second fields beyond HR/gravity, each gated to a physically-real range (cross-validated
    // worn vs off-wrist). Optical/perfusion @69/71 still doesn't decode consistently and is left raw.
    frame.histF32(41, limit)?.let { if (it.isFinite() && it in 0.0..8.0) out["dynamic_acceleration"] = it }
    frame.histU16(57, limit)?.let { out["step_motion_counter"] = it }
    // @59 a per-step cadence-like byte (never 0; lower when moving faster). Raw — no unit asserted.
    frame.histU8(59, limit)?.let { out["step_cadence"] = it }
    frame.histU8(63, limit)?.let { if (it in 0..2) out["motion_wear_quality"] = it }
    // @63 also reads as a small validated ACTIVITY-CLASS enum (community finding, #316): 0=still, 1=walk,
    // 2=run, 0xFF=invalid. A lightweight, no-cloud per-record activity readout that rides alongside the
    // step counter. Only the four known codes are surfaced — anything else (incl. 0xFF) stores nothing so
    // an unmapped firmware can't inject garbage.
    frame.histU8(63, limit)?.let { if (it == 0 || it == 1 || it == 2) out["activity_class"] = it }
    // Auxiliary thermal readings adjacent to the main skin-temperature register, read off a digital
    // skin-temperature sensor. Carried raw; °C = raw/10. Signed i16, gated to a plausible thermal range
    // so a wrong offset on an unmapped layout stores nothing rather than garbage.
    frame.histI16(69, limit)?.let { if ((it / 10.0) in 0.0..60.0) out["temp_aux_1_raw"] = it }
    frame.histI16(71, limit)?.let { if ((it / 10.0) in 0.0..60.0) out["temp_aux_2_raw"] = it }
    // skin temp: raw u16 (the store keeps it raw, /100 at display). Gate on a plausible thermal range:
    // °C = raw/100 — gives physiological worn temperatures (median ~34 °C across two straps), whereas a
    // /128 reading lands at a non-physiological ~27 °C. The gate is only a garbage filter; the absolute
    // scale lives in the consumer.
    frame.histU16(73, limit)?.let { if ((it / 100.0) in 5.0..45.0) out["skin_temp_raw"] = it }
    // @75 a 16-bit status word; NOT a deep-sleep marker (low nibble 0 across observed records, equal
    // awake/asleep — the "80=deep" reading is a misread).
    frame.histU16(75, limit)?.let { out["status_word"] = it }
    // @77 / @79 two further 16-bit status words adjacent to @75; carried raw, meaning not pinned.
    frame.histU16(77, limit)?.let { out["status_word_1"] = it }
    frame.histU16(79, limit)?.let { out["status_word_2"] = it }
    // @81 packs several band flags into one byte. High nibble (bits 4-5) tracks a scored night:
    // 0 wake / 1 still / 2 asleep / 3 up. bits 2-3 a wake-quality field; bits 0-1 an on-wrist flag.
    // Deep/REM/light are computed off-band, not here.
    frame.histU8(81, limit)?.let {
        out["sleep_state"] = (it shr 4) and 3
        out["wake_quality"] = (it shr 2) and 3
        out["onwrist"] = it and 3
        // The WHOLE byte, unmasked. The three fields above are the nibbles this project has interpreted;
        // this key is the strap's own byte VERBATIM so all 8 bits survive to storage — including b6-7,
        // which read 0 across every capture held here and therefore have no interpretation at all yet. A
        // per-nibble store would make those bits permanently unrecoverable, because the strap trims its
        // banked history the moment an offload is acked. Instrumentation only: nothing scores this.
        out["sleep_state_byte"] = it
    }
    // @82 a single raw byte adjacent to the flag byte; nonzero only while sleep_state = asleep.
    // #103 SpO2 candidate: a decompile-sourced decode (gen5.rs `spo2_pct`, reimplemented here as a
    // protocol fact with attribution, like the other RE work) reads @82 (= inner 74) as a strap-computed
    // SpO2 % scalar, tri-mode: 70–100 = a real %, bit-7 values (0x80/0xA0…) = saturation sentinels,
    // other sub-70 nonzero = diagnostic codes, populated only during sleep. Evidence is SPLIT: an
    // 8-night independent validation with real spread (corr +0.99, ~0.4 %/night) meets the cross-night
    // bar, but the two capture nights checked on the original #103 device moved OPPOSITE to the app
    // value — unresolved. So this ships as an INSTRUMENTATION CANDIDATE only: the in-band value is
    // decoded and surfaced raw for multi-device correlation against the app's own nightly SpO2. It must
    // never back a shipped SpO2 metric, never write spo2Pct/spo2_red/spo2_ir, and never feed a
    // downstream gate (recovery/illness) until the cross-device contradiction is resolved. Mirror of
    // Swift Interpreter (@82 block).
    frame.histU8(82, limit)?.let {
        out["aux_byte_82"] = it
        if (it in 70..100) out["spo2_candidate_82"] = it
    }
    // ── The @82–119 "optical/tail" span, reverse-engineered over 18,602 real v18 records (a third strap's
    // overnight R22 stream) + cross-checked on two fixture devices: it is ~85% ZERO PADDING (83–103,
    // 110–112, 117–119 constant 0x00; @104 a constant 0x01 marker). Only the byte pairs @106/@107 and
    // @108/@109 plus the @113 float carry data, and none is physiologically ground-truth-named (no
    // SpO2/respiratory reference), so each is carried RAW. Mirror of Swift decodeWhoop5Historical.
    //
    // @106/@107 were read as ONE u16 LE. They cannot be: across 18,599 consecutive-second pairs the HIGH
    // byte changed while the LOW byte stayed frozen in 3,514 of them (18.89%), and the corpus holds ZERO
    // low-byte wrap events — a real u16 cannot step its high byte without a carry. The apparent u16 deltas
    // are exactly 256·Δ@107 + Δ@106 (they cluster at 0, ±1, ±255, ±256, ±257, ±513). These are two
    // correlated but independent u8 channels (corr +0.73; they move in OPPOSITE directions in 5.8% of the
    // pairs where both move), structurally parallel to the @108/@109 pair. 0 — not 128 — is the off-wrist
    // marker: both bytes read 0 in exactly the 8 records that also carry HR == 0, while 128 occurs
    // unremarkably while worn (@106 in 10 records, @107 in 103). Magnitudes are device-specific (102–255 /
    // 119–247 on the R22 strap vs 20–66 / 34–81 on another), so no scale is asserted.
    frame.histU8(106, limit)?.let { out["optical_baseline_a"] = it }
    frame.histU8(107, limit)?.let { out["optical_baseline_b"] = it }
    // @108/@109 a tightly-coupled PAIR (equal ~24% of records, within ±2 ~80%). 128 is a RECORD-level
    // sentinel, not a per-channel one: amp_a == 128 in 757 records and amp_b == 128 in 757 — the SAME 757,
    // never one without the other. They do NOT rise with HR; that reading (~34 at HR 40–49 → ~58 at 80–89)
    // was an averaging artifact of counting the 128 sentinel as a number, and with sentinels excluded the
    // trend is flat-to-declining (32.45 → 29.52). The real monotone trend is with MOTION: ~32.7 while
    // still (dyn_acc < 0.02 g) → 37.4 at 0.05–0.2 g. Amplitude/quality-like; carried raw, NOT named
    // SpO2/perfusion without on-device ground truth.
    //
    // The sentinel itself is a usable per-second SIGNAL-QUALITY flag: it fires on 4.02% of worn seconds
    // and predicts the band's own beat-detection failure (rr_count == 0) at 79.44% vs 19.40% — a 4.09×
    // lift that SURVIVES holding motion constant (4.11× within dyn_acc < 0.009 g), where shuffled and
    // circular-shift nulls all sit at ~1.0×. It is the same quality condition @36 bit7 reports.
    frame.histU8(108, limit)?.let { out["optical_amp_a"] = it }
    frame.histU8(109, limit)?.let { out["optical_amp_b"] = it }
    // @113 a float32 (observed range ~ -5.3..0, 0 = unset); purpose unknown, carried raw. EMPIRICAL.
    frame.histF32(113, limit)?.let { if (it.isFinite()) out["unknown_f32_113"] = it }
    // PROVENANCE / lossless-tail note (A10): this decoder maps only the fields above; bytes past @113
    // up to the CRC32 trailer are NOT consumed here and are NOT a per-field loss. The Backfiller hands
    // the VERBATIM frame (header..tail..CRC) to [RawHistoryArchive] for any record it can't turn into
    // rows, and to the raw-capture batch when that research toggle is on, so the untouched trailing
    // bytes survive on disk for a future re-decode. The `frame` ByteArray itself is never truncated by
    // this function, so a caller that retains it keeps the full record. VERIFIED fields (physiologically
    // cross-checked vs the strap's live 2A37 HR / |gravity|~1g): unix, heart_rate, rr, gravity, skin_temp.
    // EMPIRICAL / not-pinned: status words, aux bytes, unknown_f32_113.
    return out
}

/**
 * WHOOP 5.0/MG type-47 **layout v26** PPG-waveform decode (#156). Mirror of Swift
 * `decodeWhoop5HistoricalV26`. v26 is NOT a per-second biometric summary like v18 — it is a 24 Hz
 * optical PPG buffer: **24 little-endian i16 samples at frame bytes [27:75]**, one record per second,
 * with the record's own unix u32 LE @15 (the v18 slot). WHOOP stores no per-second HR in v26 (HR is
 * PPG-derived on-device), so the win here is the waveform itself, which [PpgHr] turns into HR.
 *
 * Returns the record's wall-second [unix] and the 24 raw ADC [samples], or null when the frame is not
 * a v26 HISTORICAL_DATA record or the waveform region is truncated. The raw per-burst counter @21
 * (`burst_index`, NOT a channel id; PR#553) is carried beside the waveform
 * so durable rows retain their burst boundaries. The footer after [75] remains intentionally unmapped.
 */
data class V26HistoricalRecord(
    val unix: Long,
    val samples: List<Int>,
    val burstIndex: Int?,
    val baseCode: Long?,
)

/**
 * Typed single-pass decode of a verified `HISTORICAL_DATA` (type-47) record (RC-H6 T3-1).
 *
 * Replaces 4+ redundant `Framing.parseFrame` + `LinkedHashMap<String, Any?>` decodes per packet
 * across `extractHistoricalStreams`, `Backfiller` layout/duplicate tallies, `Spo2ReTrace`,
 * `ImplausibleTsClassifier`, and `rejectedHistoricalRecords` while preserving exact field values.
 */
data class DecodedHistoricalRecord(
    val histVersion: Int,
    val unix: Long? = null,
    val recordIndex: Long? = null,
    val heartRate: Int? = null,
    val rrCount: Int? = null,
    val rrIntervals: List<Int> = emptyList(),
    val rrSourceChannel: Int? = null,
    val spo2Red: Int? = null,
    val spo2Ir: Int? = null,
    val skinTempRaw: Int? = null,
    val tempAux1Raw: Int? = null,
    val tempAux2Raw: Int? = null,
    val respRateRaw: Int? = null,
    val gravityX: Double? = null,
    val gravityY: Double? = null,
    val gravityZ: Double? = null,
    val dynamicAcceleration: Double? = null,
    val stepMotionCounter: Int? = null,
    val stepCadence: Int? = null,
    val activityClass: Int? = null,
    val sleepState: Int? = null,
    val sleepStateByte: Int? = null,
    val cardiacFlags: Int? = null,
    val hrQualityFlags: Int? = null,
    val heartRateAlt: Int? = null,
    val rrPacked: Int? = null,
    val cardiacStatus: Int? = null,
    val statusWord: Int? = null,
    val statusWord1: Int? = null,
    val statusWord2: Int? = null,
    val auxByte82: Int? = null,
    val opticalBaselineA: Int? = null,
    val opticalBaselineB: Int? = null,
    val opticalAmpA: Int? = null,
    val opticalAmpB: Int? = null,
    val unknownF32_113: Double? = null,
) {
    val carriesSignal: Boolean
        get() = heartRate != null || gravityX != null
}

/**
 * Single-pass verified + decoded representation of one frame in a historical chunk (RC-H6 T3-1).
 */
class DecodedHistoricalFrame(
    val frame: ByteArray,
    val rawType: Int,
    val isBankedHighRate: Boolean,
    val check: FrameCheck?,
    val payloadLimit: Int,
    val histVersion: Int?,
    val historicalRecord: DecodedHistoricalRecord?,
    val v26Record: V26HistoricalRecord?,
    val v16EcgInner: List<Int>?,
    val v16EcgParsed: LabradorR16?,
    val v16IsShapeValid: Boolean,
    val parsedOther: ParsedFrame?,
)

private fun decodeWhoop4HistoricalRecordVerified(frame: ByteArray, limit: Int): DecodedHistoricalRecord? {
    if (frame.size < 8 || frame[0] != 0xAA.toByte()) return null
    if (frame[4].toInt() and 0xFF != PacketType.HISTORICAL_DATA.rawValue) return null
    val version = frame[5].toInt() and 0xFF
    if (version == 25 && frame.size >= 79) {
        val unix = frame.histU32(11, limit)
        fun grav(off: Int): Double? {
            val u = frame.histU16(off, limit) ?: return null
            return (if (u >= 32768) u - 65536 else u).toDouble() / 16384.0
        }
        val gx = grav(73)
        val gy = grav(75)
        val gz = grav(77)
        val validGrav = gx != null && gy != null && gz != null &&
            Math.sqrt(gx * gx + gy * gy + gz * gz) in 0.5..1.5
        return DecodedHistoricalRecord(
            histVersion = version,
            unix = unix,
            gravityX = if (validGrav) gx else null,
            gravityY = if (validGrav) gy else null,
            gravityZ = if (validGrav) gz else null,
        )
    }

    val mapped = histVersionLayout(version)
    val usingFallback = mapped == null
    val layout = mapped ?: HIST_V24
    val unix = frame.histU32(layout.unixOff, limit)
    val hr = frame.histU8(layout.hrOff, limit)
    val rrn = frame.histU8(layout.rrCountOff, limit) ?: 0
    val rrVals = ArrayList<Int>(minOf(rrn, 4))
    for (i in 0 until minOf(rrn, 4)) {
        val v = frame.histU16(layout.rrFirstOff + i * 2, limit)
        if (v != null && v != 0) rrVals.add(v)
    }
    val spo2Red = layout.spo2RedOff?.let { frame.histU16(it, limit) }
    val spo2Ir = layout.spo2IrOff?.let { frame.histU16(it, limit) }
    val skinTempRaw = layout.skinTempRawOff?.let { frame.histU16(it, limit) }
    val respRateRaw = layout.respRateRawOff?.let { frame.histU16(it, limit) }
    val gx = layout.gravityXOff?.let { frame.histF32(it, limit) }
    val gy = layout.gravityYOff?.let { frame.histF32(it, limit) }
    val gz = layout.gravityZOff?.let { frame.histF32(it, limit) }

    if (usingFallback) {
        val mag = Math.sqrt(
            (gx ?: Double.NaN) * (gx ?: Double.NaN) +
                (gy ?: Double.NaN) * (gy ?: Double.NaN) +
                (gz ?: Double.NaN) * (gz ?: Double.NaN),
        )
        if (!(mag in 0.8..1.2 && (hr ?: 0) in 25..230)) return null
    }

    return DecodedHistoricalRecord(
        histVersion = version,
        unix = unix,
        heartRate = hr,
        rrCount = rrn,
        rrIntervals = rrVals,
        spo2Red = spo2Red,
        spo2Ir = spo2Ir,
        skinTempRaw = skinTempRaw,
        respRateRaw = respRateRaw,
        gravityX = gx,
        gravityY = gy,
        gravityZ = gz,
    )
}

private fun decodeWhoop5HistoricalRecordV18Verified(frame: ByteArray, limit: Int): DecodedHistoricalRecord {
    val recordIndex = frame.histU32(11, limit)
    val unix = frame.histU32(15, limit)
    val heartRate = frame.histU8(22, limit)
    val rrn = frame.histU8(23, limit) ?: 0
    val rrVals = ArrayList<Int>(minOf(rrn, 4))
    for (i in 0 until minOf(rrn, 4)) {
        if (24 + i * 2 + 2 > limit) break
        val v = frame.histU16(24 + i * 2, limit)
        if (v != null && v != 0) {
            rrVals.add(Whoop5RR.milliseconds(v))
        }
    }
    val sleepByte = frame.histU8(81, limit)
    val actRaw = frame.histU8(63, limit)
    return DecodedHistoricalRecord(
        histVersion = 18,
        unix = unix,
        recordIndex = recordIndex,
        heartRate = heartRate,
        rrCount = rrn,
        rrIntervals = rrVals,
        rrSourceChannel = RrSourceChannel.WHOOP5_HISTORICAL.code,
        cardiacFlags = frame.histU8(33, limit),
        hrQualityFlags = frame.histU8(36, limit),
        heartRateAlt = frame.histU8(37, limit),
        rrPacked = frame.histU16(38, limit),
        cardiacStatus = frame.histU8(40, limit),
        gravityX = frame.histF32(45, limit),
        gravityY = frame.histF32(49, limit),
        gravityZ = frame.histF32(53, limit),
        dynamicAcceleration = frame.histF32(41, limit)?.takeIf { it.isFinite() && it in 0.0..8.0 },
        stepMotionCounter = frame.histU16(57, limit),
        stepCadence = frame.histU8(59, limit),
        activityClass = actRaw?.takeIf { it == 0 || it == 1 || it == 2 },
        tempAux1Raw = frame.histI16(69, limit)?.takeIf { (it / 10.0) in 0.0..60.0 },
        tempAux2Raw = frame.histI16(71, limit)?.takeIf { (it / 10.0) in 0.0..60.0 },
        skinTempRaw = frame.histU16(73, limit)?.takeIf { (it / 100.0) in 5.0..45.0 },
        statusWord = frame.histU16(75, limit),
        statusWord1 = frame.histU16(77, limit),
        statusWord2 = frame.histU16(79, limit),
        sleepState = sleepByte?.let { (it shr 4) and 3 },
        sleepStateByte = sleepByte,
        auxByte82 = frame.histU8(82, limit),
        opticalBaselineA = frame.histU8(106, limit),
        opticalBaselineB = frame.histU8(107, limit),
        opticalAmpA = frame.histU8(108, limit),
        opticalAmpB = frame.histU8(109, limit),
        unknownF32_113 = frame.histF32(113, limit)?.takeIf { it.isFinite() },
    )
}

/**
 * Verify and decode ONE offload frame in a single pass (RC-H6 T3-1).
 *
 * For `HISTORICAL_DATA` (type 47), runs [Framing.verifyFrame] ONCE and decodes the version-specific
 * payload (v18/v26/v16/v20/v21 on 5/MG, v24/v25/v5/fallback on 4.0) ONCE without allocating a
 * per-frame `LinkedHashMap`. Non-historical frames that require payload decoding (`EVENT`,
 * `REALTIME_RAW_DATA`, `COMMAND_RESPONSE`, unhandled types) are parsed at most once into
 * [DecodedHistoricalFrame.parsedOther].
 */
fun decodeHistoricalFrame(
    frame: ByteArray,
    family: DeviceFamily = DeviceFamily.WHOOP4,
    isBankedHighRate: Boolean = false,
): DecodedHistoricalFrame {
    val rawType = if (family == DeviceFamily.WHOOP5) {
        frame.histU8(8, frame.size) ?: -1
    } else if (frame.size > 4) {
        frame[4].toInt() and 0xFF
    } else {
        -1
    }

    if (rawType == PacketType.HISTORICAL_DATA.rawValue) {
        val check = Framing.verifyFrame(frame, family)
        val limit = Framing.payloadLimit(frame, family)
        val version = if (family == DeviceFamily.WHOOP5) {
            frame.histU8(9, frame.size)
        } else {
            frame.histU8(5, frame.size)
        }
        val v16Shape = family == DeviceFamily.WHOOP5 && version == Whoop5Ecg.R16_REVISION &&
            Whoop5Ecg.isR16Record(frame)
        if (!check.ok) {
            return DecodedHistoricalFrame(
                frame = frame,
                rawType = rawType,
                isBankedHighRate = isBankedHighRate,
                check = check,
                payloadLimit = limit,
                histVersion = version,
                historicalRecord = null,
                v26Record = null,
                v16EcgInner = null,
                v16EcgParsed = null,
                v16IsShapeValid = v16Shape,
                parsedOther = null,
            )
        }
        if (family == DeviceFamily.WHOOP5) {
            val payloadVersion = frame.histU8(9, limit)
            var v26: V26HistoricalRecord? = null
            var v16Inner: List<Int>? = null
            var v16Parsed: LabradorR16? = null
            val rec: DecodedHistoricalRecord? = when (payloadVersion) {
                18 -> decodeWhoop5HistoricalRecordV18Verified(frame, limit)
                26 -> {
                    v26 = decodeWhoop5HistoricalV26(frame, limit)
                    null
                }
                Whoop5Ecg.R16_REVISION -> {
                    v16Inner = Whoop5Ecg.innerPayload(frame, Whoop5Ecg.RAW_TYPE_OFFSET)
                    v16Parsed = v16Inner?.let { Whoop5Ecg.parseR16(it) }
                    v16Parsed?.let { p ->
                        DecodedHistoricalRecord(
                            histVersion = Whoop5Ecg.R16_REVISION,
                            unix = p.strapSeconds,
                        )
                    }
                }
                20, 21 -> DecodedHistoricalRecord(
                    histVersion = payloadVersion,
                    recordIndex = frame.histU32(11, limit),
                    unix = frame.histU32(15, limit),
                )
                else -> null
            }
            return DecodedHistoricalFrame(
                frame = frame,
                rawType = rawType,
                isBankedHighRate = isBankedHighRate,
                check = check,
                payloadLimit = limit,
                histVersion = version,
                historicalRecord = rec,
                v26Record = v26,
                v16EcgInner = v16Inner,
                v16EcgParsed = v16Parsed,
                v16IsShapeValid = v16Shape,
                parsedOther = null,
            )
        }
        val rec = decodeWhoop4HistoricalRecordVerified(frame, limit)
        return DecodedHistoricalFrame(
            frame = frame,
            rawType = rawType,
            isBankedHighRate = isBankedHighRate,
            check = check,
            payloadLimit = limit,
            histVersion = version,
            historicalRecord = rec,
            v26Record = null,
            v16EcgInner = null,
            v16EcgParsed = null,
            v16IsShapeValid = false,
            parsedOther = null,
        )
    }

    val needsParse = when (rawType) {
        PacketType.REALTIME_RAW_DATA.rawValue,
        PacketType.EVENT.rawValue,
        PacketType.COMMAND_RESPONSE.rawValue -> true
        else -> {
            val name = if (family == DeviceFamily.WHOOP5) Framing.typeName(rawType)
            else PacketType.fromRaw(rawType)?.name ?: "type$rawType"
            name !in EXPECTED_UNHANDLED_HISTORICAL_TYPES
        }
    }
    val parsedOther = if (needsParse) Framing.parseFrame(frame, family) else null
    return DecodedHistoricalFrame(
        frame = frame,
        rawType = rawType,
        isBankedHighRate = isBankedHighRate,
        check = null,
        payloadLimit = frame.size,
        histVersion = null,
        historicalRecord = null,
        v26Record = null,
        v16EcgInner = null,
        v16EcgParsed = null,
        v16IsShapeValid = false,
        parsedOther = parsedOther,
    )
}

/** Single-pass decode of every raw frame in a historical chunk (RC-H6 T3-1). */
fun decodeHistoricalChunkFrames(
    rawFrames: List<ByteArray>,
    family: DeviceFamily = DeviceFamily.WHOOP4,
    isBankedHighRate: (ByteArray) -> Boolean = { false },
): List<DecodedHistoricalFrame> {
    val out = ArrayList<DecodedHistoricalFrame>(rawFrames.size)
    for (frame in rawFrames) {
        out.add(decodeHistoricalFrame(frame, family, isBankedHighRate(frame)))
    }
    return out
}

private fun decodeWhoop5HistoricalV26(frame: ByteArray, limit: Int): V26HistoricalRecord? {
    if (frame.histU8(8, limit) != PacketType.HISTORICAL_DATA.rawValue) return null
    if (frame.histU8(9, limit) != 26) return null
    // Long, not Int — see [histU32]. This path was never actually wrong (its one consumer re-widened
    // with `and 0xFFFFFFFFL`), but carrying the reader's own type removes the mask and the trap.
    val unix = frame.histU32(15, limit) ?: return null
    // #2019: the ABSOLUTE optical code the 24 values below are deltas FROM. The window is 25 samples,
    // not 24: sample 0 is this code and delta i produces sample i+1. Reading only the deltas and calling
    // them the waveform stored a derivative as if it were a signal, and threw away the DC level, which
    // is the half an SpO2 ratio-of-ratios needs. Verified on the captured frame in
    // `Whoop5PpgWaveformStreamTest`: 378,307 here, a valid 20-bit code, against 24 deltas that are every
    // one NEGATIVE, which no absolute optical reading can be. Long, not Int: unsigned 32-bit, see
    // [histU32].
    val baseCode = frame.histU32(23, limit)
    val samples = ArrayList<Int>(24)
    var off = 27
    while (off < 75) {
        val v = frame.histI16(off, limit) ?: break
        samples.add(v)
        off += 2
    }
    if (samples.isEmpty()) return null
    // Sixteen bits, not eight. The field is a per-burst COUNTER and a u8 wraps the moment it passes
    // 255; @21 has already been observed at 65 in a real capture, so wrapping is reachable rather than
    // hypothetical, and a wrapped counter is indistinguishable from a genuine low one.
    //
    // The evidence for the width is the LAYOUT, not our fixtures: 21..23 counter, 23..27 the absolute
    // base (#2019), 27..75 the 24 deltas, which accounts for every byte between the record header and
    // the samples with nothing left over. An independent decode of this record reads the same two bytes
    // as one u16 LE. Every v26 frame held here carries byte 22 = 0 with an index of 1, 2 or 65, so our
    // own captures CANNOT discriminate a u16 from a u8 beside a constant zero, and this is recorded as
    // the weaker half of the case rather than left implied. Reading it wide is the safe direction: for
    // every index under 256 the two readings agree exactly, and above it only the wide one is right.
    val rawBurstIndex = frame.histU16(21, limit)
    return V26HistoricalRecord(unix = unix, samples = samples,
        burstIndex = rawBurstIndex?.takeIf { it > 0 }, baseCode = baseCode)
}

/**
 * The HISTORICAL_DATA (type-47) record frames in [rawFrames] that NOOP cannot turn into rows — a CRC
 * failure, an unmapped firmware layout (5/MG: any `hist_version` outside
 * [MAPPED_WHOOP5_HISTORICAL_VERSIONS]), or a mapped layout whose envelope parsed but whose v24
 * plausibility gate (see [decodeHistorical]) rejected it. These are the record frames
 * [extractHistoricalStreams] silently drops: their biometric payload would otherwise be lost forever once
 * the strap trims the acked history.
 *
 * EXCLUDED (decode to zero rows BY DESIGN, never "lost" data — must NOT be counted):
 *   - CONSOLE_LOGS (type-50) frames — the strap's own diagnostics text channel. On WHOOP 4.0 the
 *     inner type byte is frame[4]; type-50 (0x32) is not type-47 so the family-aware type guard below
 *     already skips it. On WHOOP 5/MG the inner type byte is at frame[8].
 *   - INTACT WHOOP 5/MG v26 (raw PPG) records — stored in the dedicated waveform stream, so they do not
 *     belong in the rejected-record archive. A REJECTED v26 record banks no waveform either, so it is
 *     archived like any other rejected record.
 *   - INTACT WHOOP 5/MG v16 (flash-banked ECG, #2847) records — on exactly the same terms: banked whole
 *     in `ecgWaveformSample`, and the archive is the wrong home for a 1.5 KB record at one per second.
 *   - Non-record frames (METADATA, EVENT, etc.) — not type-47, so never returned.
 *
 * The Backfiller archives these raw bytes BEFORE acking the trim, so a user on an unmapped firmware
 * keeps their only copy (for a later release that maps the layout, and as the corpus that mapping
 * needs) instead of permanently losing it while the UI reports a healthy sync (#77 / #91).
 *
 * Pure function (no I/O) so it is unit-testable against captured frames.
 */
fun rejectedHistoricalRecords(
    rawFrames: List<ByteArray>,
    family: DeviceFamily = DeviceFamily.WHOOP4,
): List<ByteArray> = rejectedHistoricalRecordsFromDecoded(
    decodedFrames = decodeHistoricalChunkFrames(rawFrames, family),
    family = family,
)

/**
 * Single-pass variant of [rejectedHistoricalRecords] operating over [DecodedHistoricalFrame]s
 * decoded once per chunk (RC-H6 T3-1). Produces the exact same rejected raw frame list with zero
 * redundant CRC or layout decodes.
 */
fun rejectedHistoricalRecordsFromDecoded(
    decodedFrames: List<DecodedHistoricalFrame>,
    family: DeviceFamily = DeviceFamily.WHOOP4,
): List<ByteArray> {
    val out = ArrayList<ByteArray>()
    for (entry in decodedFrames) {
        if (entry.rawType != PacketType.HISTORICAL_DATA.rawValue) continue
        val rejected = when {
            family == DeviceFamily.WHOOP5 && entry.histVersion == 26 -> entry.check?.ok != true
            family == DeviceFamily.WHOOP5 && entry.histVersion == 16 ->
                !entry.v16IsShapeValid || entry.check?.ok != true
            family == DeviceFamily.WHOOP5 && isUnmappedWhoop5HistoricalRecord(entry.frame) -> true
            else -> {
                val decoded = entry.historicalRecord
                decoded == null || decoded.unix == null || (decoded.heartRate == null && decoded.gravityX == null)
            }
        }
        if (rejected) out.add(entry.frame)
    }
    return out
}

/**
 * A rejected history frame whose entire record PAYLOAD is zero — a valid header + trailing CRC wrapping
 * nothing. Such a frame carries no field layout to reverse-engineer, so the Backfiller skips its (large)
 * hex dump (#1007: a strap emitting these produced ~4 MB of all-00 in the strap log, ~8 dumps/chunk).
 * Only the payload between the ~21-byte header and the 4-byte trailing CRC is examined; the size guard
 * keeps a runt frame from ever reading as "empty". Mirrors the Swift `isEmptyRecordFrame`.
 */
fun isEmptyRecordFrame(frame: ByteArray): Boolean {
    if (frame.size <= 25) return false
    for (i in 21 until frame.size - 4) if (frame[i].toInt() != 0) return false
    return true
}

// MARK: - METADATA classification (port of HistoricalMeta.swift)

/** Classification of a METADATA frame (type 49) for the historical-offload state machine. */
sealed class HistoricalMeta {
    object Start : HistoricalMeta()

    /** HISTORY_END: [unix] = record unix seconds, [trim] = the trim cursor to ack/advance. */
    data class End(val unix: Long, val trim: Long) : HistoricalMeta()

    object Complete : HistoricalMeta()
    object Other : HistoricalMeta()
}

/**
 * Classify a parsed METADATA frame into the four cases the offload state machine needs.
 * Direct port of Swift `classifyHistoricalMeta`.
 *
 * Field mapping (whoop_protocol.json + Framing.decodeMetadata): `meta_type` is the
 * "NAME(rawValue)" enum label (e.g. "HISTORY_END(2)"); for HISTORY_END the metadata decoder
 * additionally stores `unix` and `trim_cursor`. We match by prefix so a raw-value change can't
 * break the classifier.
 *
 * Integrity gate (kept from Swift): only act on a frame whose FULL verdict is positive — header
 * checksum, payload CRC32 and structural length together. Without it a garbled or forged BLE peer
 * could forge HISTORY_END / HISTORY_COMPLETE and advance/ack the trim cursor for data we never
 * durably stored, and the two classes that used to slip through (a broken header checksum, a frame
 * so short its CRC32 could not be computed) are precisely the cheap ones to forge.
 */
fun classifyHistoricalMeta(p: ParsedFrame): HistoricalMeta {
    if (!p.ok) return HistoricalMeta.Other
    if (p.typeName != "METADATA") return HistoricalMeta.Other
    val metaName = p.parsed["meta_type"] as? String ?: return HistoricalMeta.Other
    return when {
        metaName.startsWith("HISTORY_START") -> HistoricalMeta.Start
        metaName.startsWith("HISTORY_COMPLETE") -> HistoricalMeta.Complete
        metaName.startsWith("HISTORY_END") -> {
            val unix = p.parsed.intOrNull("unix")
            val trim = p.parsed.intOrNull("trim_cursor")
            if (unix == null || trim == null) HistoricalMeta.Other
            // u32-on-the-wire; the Int values were already truncated to 32 bits on decode. Carry as
            // Long (unsigned-safe) so a value past 2^31 doesn't surface as negative downstream.
            else HistoricalMeta.End(unix = unix.toLong() and 0xFFFFFFFFL, trim = trim.toLong() and 0xFFFFFFFFL)
        }
        else -> HistoricalMeta.Other
    }
}

// MARK: - Historical extraction (port of HistoricalStreams.swift extractHistoricalStreams)

/**
 * Turn a batch of parsed offload frames into a [StreamBatch] of datastore rows. Direct port of
 * Swift `extractHistoricalStreams`.
 *
 * HR/R-R/SpO2/skinTemp/resp/gravity come from type-47 HISTORICAL_DATA records, each of which
 * carries its OWN real unix timestamp — so NO wall-clock offset is applied to them (the
 * [deviceClockRef]/[wallClockRef] args exist only for the REALTIME_RAW_DATA fallback below and to
 * mirror the Swift signature). EVENT timestamps are real RTC unix seconds (already wall-clock).
 * CRC-failed / non-ok frames are skipped.
 *
 * [rawFrames] are the verbatim BLE frames for this chunk; [decodeHistorical] re-validates + decodes
 * each. We take the frames (not pre-parsed records) because the live [Framing.parseFrame] doesn't
 * populate type-47 fields — the type-47 record is decoded here by [decodeHistorical].
 */
fun extractHistoricalStreams(
    rawFrames: List<ByteArray>,
    deviceClockRef: Int,
    wallClockRef: Int,
    family: DeviceFamily = DeviceFamily.WHOOP4,
    // #547 ingest gate "now": the true wall clock used ONLY to reject future-dated records. NOT
    // wallClockRef — that arg is the (device,wall) correlation and is 0 on the RawHistoryArchive replay
    // path (which would otherwise reject everything). Take the LATER of the supplied correlation wall and
    // the real clock so a test that passes a recent wallClockRef still has a sane upper bound, and the
    // replay path's wallClockRef=0 falls back to the real clock. Mirrors the Swift wallNow seam.
    wallNow: Long = maxOf(wallClockRef.toLong(), System.currentTimeMillis() / 1000L),
    // SESSION-RELATIVE bounds (#547): the strap's own GET_DATA_RANGE oldest/newest markers for THIS sync.
    // null on the replay/import/no-range paths — the gate then falls back to the absolute-only floor
    // (unchanged). Kept in lockstep with the Swift extractHistoricalStreams session args.
    sessionOldestUnix: Long? = null,
    sessionNewestUnix: Long? = null,
    // Opt-in "HR-from-PPG sub-lag interpolation" (Test Centre → Experimental algorithms, default false):
    // threaded straight into the v26 PPG-HR estimator below. The pure protocol package can't read prefs, so
    // the app-layer caller (Backfiller / archive replay / capture import) reads PuffinExperiment.ppgHrSubLagInterp
    // and passes it. Default false = byte-identical to today. Mirrors the Swift extractHistoricalStreams arg.
    ppgHrSubLagInterp: Boolean = false,
): StreamBatch = extractHistoricalStreamsFromDecoded(
    decodedFrames = decodeHistoricalChunkFrames(rawFrames, family),
    deviceClockRef = deviceClockRef,
    wallClockRef = wallClockRef,
    family = family,
    wallNow = wallNow,
    sessionOldestUnix = sessionOldestUnix,
    sessionNewestUnix = sessionNewestUnix,
    ppgHrSubLagInterp = ppgHrSubLagInterp,
)

/**
 * Single-pass variant of [extractHistoricalStreams] consuming pre-decoded [DecodedHistoricalFrame]s
 * (RC-H6 T3-1). Zero redundant CRC checks or `LinkedHashMap` allocations per `HISTORICAL_DATA` frame.
 */
fun extractHistoricalStreamsFromDecoded(
    decodedFrames: List<DecodedHistoricalFrame>,
    deviceClockRef: Int,
    wallClockRef: Int,
    family: DeviceFamily = DeviceFamily.WHOOP4,
    wallNow: Long = maxOf(wallClockRef.toLong(), System.currentTimeMillis() / 1000L),
    sessionOldestUnix: Long? = null,
    sessionNewestUnix: Long? = null,
    ppgHrSubLagInterp: Boolean = false,
): StreamBatch {
    var droppedImplausible = 0
    val unhandledTypes = mutableMapOf<String, Int>()
    val unhandledSamples = mutableMapOf<String, String>()
    var droppedOldest: Long? = null
    var droppedNewest: Long? = null
    val droppedRtcEvents = ArrayList<DroppedRtcEvent>()
    val dynAccel = DynAccelDiag()

    fun plausible(ts: Long): Boolean {
        if (ts < MIN_PLAUSIBLE_UNIX || ts > wallNow + FUTURE_MARGIN) return false
        val oldest = sessionOldestUnix
        val newest = sessionNewestUnix
        if (oldest == null || newest == null || oldest < MIN_PLAUSIBLE_UNIX || newest < oldest) return true
        return ts >= oldest - SESSION_RANGE_MARGIN && ts <= newest + SESSION_RANGE_MARGIN
    }

    fun wall(deviceTs: Int?): Int? = if (deviceTs == null) null else wallClockRef + (deviceTs - deviceClockRef)

    val staleThreshold = HIST_STALE_CLOCK_THRESHOLD_SEC
    val snapGranularity = 300            // 5 min
    val clockOffset = wallClockRef - deviceClockRef

    fun correctedWall(rawTs: Long): Long? {
        val candidate: Long = run {
            if (kotlin.math.abs(clockOffset) <= staleThreshold) return@run rawTs
            val snapped = (if (clockOffset >= 0) clockOffset + snapGranularity / 2
                           else clockOffset - snapGranularity / 2) / snapGranularity * snapGranularity
            val corrected = rawTs + snapped.toLong()
            if (corrected > wallClockRef + snapGranularity) rawTs else corrected
        }
        if (!plausible(candidate)) {
            droppedImplausible++
            droppedOldest = minOf(droppedOldest ?: candidate, candidate)
            droppedNewest = maxOf(droppedNewest ?: candidate, candidate)
            return null
        }
        return candidate
    }

    val hr = ArrayList<HrRow>()
    val rr = ArrayList<RrRow>()
    val spo2 = ArrayList<Spo2Row>()
    val skinTemp = ArrayList<SkinTempRow>()
    val steps = ArrayList<StepRow>()
    val sleepState = ArrayList<SleepStateRow>()
    val resp = ArrayList<RespRow>()
    val gravity = ArrayList<GravityRow>()
    val events = ArrayList<EventEntry>()
    val battery = ArrayList<BatteryRow>()
    val ppgSamples = ArrayList<PpgHr.Sample>()
    val ppgWaveform = ArrayList<PpgWaveformRow>()
    val ecgWaveform = ArrayList<EcgWaveformRow>()
    val v18Aux = ArrayList<V18AuxRow>()

    for (entry in decodedFrames) {
        val frame = entry.frame
        val t = entry.rawType
        when (t) {
            PacketType.HISTORICAL_DATA.rawValue -> {
                if (entry.check?.ok != true) continue
                if (family == DeviceFamily.WHOOP5) {
                    entry.v26Record?.let { rec ->
                        val baseTs = correctedWall(rec.unix)
                        if (baseTs != null) {
                            for (v in rec.samples) ppgSamples.add(PpgHr.Sample(ts = baseTs, value = v))
                            if (rec.samples.isNotEmpty()) {
                                ppgWaveform.add(
                                    PpgWaveformRow(baseTs, rec.samples, rec.burstIndex, rec.baseCode),
                                )
                            }
                        }
                    }
                    if (entry.histVersion == Whoop5Ecg.R16_REVISION) {
                        val inner = entry.v16EcgInner
                        val rec = entry.v16EcgParsed
                        val ecgTs = rec?.let { correctedWall(it.strapSeconds) }
                        if (rec != null && inner != null && ecgTs != null) {
                            ecgWaveform.add(
                                EcgWaveformRow(
                                    ts = ecgTs,
                                    sequence = rec.sequence,
                                    record = ByteArray(inner.size) { i -> inner[i].toByte() },
                                ),
                            )
                        }
                    }
                }
                val p = entry.historicalRecord ?: continue
                val rawTs = p.unix ?: continue
                val ts = correctedWall(rawTs) ?: continue
                val clockAdjusted = ts != rawTs

                p.heartRate?.let { bpm -> if (bpm != 0) hr.add(HrRow(ts, bpm, clockAdjusted = clockAdjusted)) }

                val rrChannel = RrSourceChannel.fromCode(p.rrSourceChannel)
                    ?: if (family == DeviceFamily.WHOOP4) RrSourceChannel.WHOOP4_HISTORICAL else null
                for (rrMs in p.rrIntervals) {
                    rr.add(RrRow(ts, rrMs, rrChannel, clockAdjusted = clockAdjusted))
                }

                p.spo2Red?.let { red ->
                    spo2.add(Spo2Row(ts, red = red, ir = p.spo2Ir ?: 0))
                }
                p.skinTempRaw?.let { raw ->
                    skinTemp.add(
                        SkinTempRow(
                            ts,
                            raw,
                            aux1Raw = p.tempAux1Raw,
                            aux2Raw = p.tempAux2Raw,
                        ),
                    )
                }
                p.stepMotionCounter?.let { c ->
                    steps.add(StepRow(ts, c, activityClass = p.activityClass))
                }
                p.sleepState?.let { st ->
                    sleepState.add(SleepStateRow(ts, st, rawByte = p.sleepStateByte))
                }
                p.respRateRaw?.let { raw -> resp.add(RespRow(ts, raw)) }
                p.gravityX?.let { gx ->
                    gravity.add(
                        GravityRow(
                            ts,
                            x = gx,
                            y = p.gravityY ?: 0.0,
                            z = p.gravityZ ?: 0.0,
                            dynAccel = p.dynamicAcceleration,
                        ),
                    )
                }
                p.dynamicAcceleration?.let { dynAccel.add(it, DYN_ACCEL_STILL_THRESHOLD_G) }

                if (p.histVersion == 18) {
                    val aux = V18AuxRow(
                        ts = ts,
                        recordIndex = p.recordIndex,
                        rrCount = p.rrCount?.toLong(),
                        cardiacFlags = p.cardiacFlags?.toLong(),
                        hrQualityFlags = p.hrQualityFlags?.toLong(),
                        heartRateAlt = p.heartRateAlt?.toLong(),
                        rrPacked = p.rrPacked?.toLong(),
                        cardiacStatus = p.cardiacStatus?.toLong(),
                        stepCadence = p.stepCadence?.toLong(),
                        statusWord = p.statusWord?.toLong(),
                        statusWord1 = p.statusWord1?.toLong(),
                        statusWord2 = p.statusWord2?.toLong(),
                        auxByte82 = p.auxByte82?.toLong(),
                        opticalBaselineA = p.opticalBaselineA?.toLong(),
                        opticalBaselineB = p.opticalBaselineB?.toLong(),
                        opticalAmpA = p.opticalAmpA?.toLong(),
                        opticalAmpB = p.opticalAmpB?.toLong(),
                        unknownF32Bits = p.unknownF32_113
                            ?.let { f -> f.toFloat().toRawBits() }.asU32(),
                    )
                    if (!aux.isEmpty) v18Aux.add(aux)
                }
            }

            PacketType.REALTIME_RAW_DATA.rawValue -> {
                val parsed = entry.parsedOther ?: Framing.parseFrame(frame, family)
                if (!parsed.ok) continue
                val ts = wall(parsed.parsed.intOrNull("timestamp")) ?: continue
                if (!plausible(ts.toLong())) { droppedImplausible++; continue }
                val clockAdjusted = deviceClockRef != wallClockRef
                parsed.parsed.intOrNull("heart_rate")?.let { bpm ->
                    hr.add(HrRow(ts.toLong(), bpm, clockAdjusted = clockAdjusted))
                }
                @Suppress("UNCHECKED_CAST")
                (parsed.parsed["rr_intervals"] as? List<Int>)?.forEach { rrMs ->
                    rr.add(RrRow(ts.toLong(), rrMs, clockAdjusted = clockAdjusted))
                }
            }

            PacketType.EVENT.rawValue -> {
                val parsed = entry.parsedOther ?: Framing.parseFrame(frame, family)
                if (!parsed.ok) continue
                val rawTs = parsed.parsed.intOrNull("event_timestamp")?.toLong() ?: continue
                val kind = (parsed.parsed["event"] as? String) ?: ""
                val ts = correctedWall(rawTs)
                if (ts == null) {
                    if (DroppedRtcEvent.isRtcStateKind(kind)) droppedRtcEvents.add(DroppedRtcEvent(kind, rawTs))
                    continue
                }
                if (kind == "BATTERY_LEVEL(3)") {
                    appendHistBattery(battery, ts, parsed.parsed, source = com.noop.data.BatteryProvenance.EVENT)
                }
                val payload = LinkedHashMap(parsed.parsed)
                payload.remove("event")
                payload.remove("event_timestamp")
                events.add(EventEntry(ts, kind, StreamPersistence.encodePayload(payload)))
            }

            PacketType.COMMAND_RESPONSE.rawValue -> {
                val parsed = entry.parsedOther ?: Framing.parseFrame(frame, family)
                if (!parsed.ok) continue
                if (parsed.parsed["resp_cmd"] != "GET_BATTERY_LEVEL(26)") continue
                appendHistBattery(battery, wallClockRef.toLong(), parsed.parsed,
                    source = com.noop.data.BatteryProvenance.COMMAND)
            }

            else -> {
                val name = if (family == DeviceFamily.WHOOP5) Framing.typeName(t)
                           else PacketType.fromRaw(t)?.name ?: "type$t"
                if (name !in EXPECTED_UNHANDLED_HISTORICAL_TYPES) {
                    val parsed = entry.parsedOther ?: Framing.parseFrame(frame, family)
                    if (parsed.ok) {
                        unhandledTypes[name] = (unhandledTypes[name] ?: 0) + 1
                        unhandledSamples.getOrPut(name) { frame.joinToString("") { b -> "%02x".format(b) } }
                    }
                }
            }
        }
    }

    val ppgHr = PpgHr.estimate(ppgSamples, subLagInterp = ppgHrSubLagInterp)
        .map { PpgHrRow(ts = it.ts, bpm = it.bpm, conf = it.conf) }

    return StreamBatch(
        hr = hr, rr = rr, events = events, battery = battery,
        spo2 = spo2, skinTemp = skinTemp, resp = resp, gravity = gravity, steps = steps,
        sleepState = sleepState,
        ppgHr = ppgHr,
        ppgWaveform = ppgWaveform,
        ecgWaveform = ecgWaveform,
        v18Aux = v18Aux,
        unhandledPacketTypes = unhandledTypes,
        unhandledPacketSamples = unhandledSamples,
        droppedImplausibleTs = droppedImplausible,
        droppedImplausibleOldestTs = droppedOldest,
        droppedImplausibleNewestTs = droppedNewest,
        droppedRtcEvents = droppedRtcEvents,
        dynAccel = dynAccel,
    )
}

/**
 * Append a [BatteryRow] from a parsed frame's `battery_pct`/`battery_mV`/`battery_charging` fields
 * (no-op when neither soc nor mv is present). Mirrors the live-path `appendBattery` in Streams.kt
 * (kept local here to avoid widening that internal helper's surface).
 */
private fun appendHistBattery(
    out: MutableList<BatteryRow>,
    ts: Long,
    p: Map<String, Any?>,
    source: String,
) {
    val soc = p.doubleOrNull("battery_pct")
    val mv = p.intOrNull("battery_mV")
    if (soc == null && mv == null) return
    val charging = p.intOrNull("battery_charging")?.let { it != 0 }
    out.add(BatteryRow(ts = ts, soc = soc, mv = mv, charging = charging, source = source))
}

/**
 * Reconstruct a WHOOP 5/MG v26 optical window from its stored parts. #2019.
 *
 * The strap sends a 25-sample window as one absolute ADC code plus 24 deltas, so this is the only way to
 * get back the signal the strap measured: `sample[0] = baseCode`, `sample[i+1] = sample[i] + delta[i]`.
 * NOOP stores the two as they arrive rather than folding them together, because the delta blob is
 * little-endian i16 and a real code (about 378,000 on the captured fixture) does not fit in one.
 *
 * Null when [baseCode] is null, which is the honest answer for a row written before the base was read:
 * a delta series cannot be inverted without its starting point, and returning the deltas, or a window
 * built from a fabricated zero, would present a signal nobody measured.
 *
 * CAVEAT: the deltas are SATURATED, clamped at the i16 bounds by the encoder, so a window containing a
 * clamped delta reconstructs only approximately. Nothing here can detect that after the fact; a delta at
 * exactly ±32,768 is the signal to distrust, and the captured fixture's largest magnitude is 1,833.
 *
 * Twin of the Swift `ppgWaveformAbsolute`.
 */
fun ppgWaveformAbsolute(baseCode: Long?, deltas: List<Int>): List<Long>? {
    if (baseCode == null) return null
    val out = ArrayList<Long>(deltas.size + 1)
    var acc = baseCode
    out.add(acc)
    for (d in deltas) {
        acc += d
        out.add(acc)
    }
    return out
}

/** A delta at either i16 rail: the encoder clamped it, so the window reconstructs only approximately. */
fun isSaturatedPpgDelta(delta: Int): Boolean = delta == Short.MIN_VALUE.toInt() || delta == Short.MAX_VALUE.toInt()

/**
 * The per-session v26 optical census, or null when the session carried no v26 windows (a 4.0, or a
 * 5/MG that banked none) so a log that has nothing to say stays quiet. #2019.
 *
 * Three things a strap log could not previously answer, all of which decide whether the banked windows
 * are usable for the channel-mapping work this stream exists for:
 *
 * - how many windows arrived at all;
 * - how many carried the absolute base. A window without one cannot be reconstructed, ever. On a
 *   well-formed record the base is always readable, so `withBase` below the window count means
 *   TRUNCATED records or a firmware that does not carry it at frame-abs 23, and either is worth
 *   knowing rather than silently banking un-reconstructable windows;
 * - how many windows hold a SATURATED delta. Those reconstruct only approximately, and the caveat is
 *   worthless without a way to see whether it ever fires.
 *
 * The base range is carried because it is the DC level over the session, which is the quantity the
 * whole stream is banked for and the one that used to be discarded entirely.
 *
 * Twin of the Swift `ppgWaveformCensusLine`.
 */
fun ppgWaveformCensusLine(
    windows: Int,
    withBase: Int,
    saturatedWindows: Int,
    baseMin: Long?,
    baseMax: Long?,
): String? {
    if (windows <= 0) return null
    val range = if (baseMin != null && baseMax != null) " base $baseMin..$baseMax" else " base n/a"
    val note = if (saturatedWindows > 0) " (a saturated window reconstructs only approximately)" else ""
    return "Backfill: v26 optical census: $windows window(s), $withBase with a base, " +
        "$saturatedWindows saturated,$range$note"
}
