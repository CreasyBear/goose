package com.noop.protocol

/** Sensor-contact state carried by the standard BLE Heart Rate Measurement flags. */
enum class StandardHrContact(val storageValue: String) {
    UNSUPPORTED("unsupported"),
    SUPPORTED_NOT_DETECTED("supported_not_detected"),
    SUPPORTED_DETECTED("supported_detected"),

    ;

    companion object {
        fun fromMeasurementFlags(flags: Int): StandardHrContact = when {
            flags and 0x04 == 0 -> UNSUPPORTED
            flags and 0x02 == 0 -> SUPPORTED_NOT_DETECTED
            else -> SUPPORTED_DETECTED
        }

        fun fromStorageValue(value: String): StandardHrContact? = entries.firstOrNull {
            it.storageValue == value
        }
    }
}

/**
 * Decoded stream rows — the durable, compact local record produced from parsed frames.
 *
 * Ported from the Swift reference (Streams.swift). `ts` is wall-clock unix seconds throughout.
 * These are pure data carriers with no Android/Room dependency; the data layer maps them onto
 * Room entities (HrSample, RrInterval, EventRow, BatterySample) as needed.
 */

/** A heart-rate sample at wall-clock unix seconds [ts]. */
data class HrSample(val ts: Int, val bpm: Int)

/**
 * The sensor channel or transport that produced an R-R interval.
 *
 * WHOOP 5 exposes one beat train over several labelled transports. WHOOP 4 type-47 history uses code 8;
 * its standard BLE and legacy rows keep null.
 * An Oura ring has more than one optical channel: the green-quality tag (0x80) and the SpO2 tag (0x6E) both
 * decode to R-R and both were stored, so the table held roughly TWO complete copies of every night —
 * not duplicate rows to de-duplicate, but the SAME heartbeats measured twice. Labelling the channel is
 * what lets scoring read one copy while both stay on disk as each other's cross-check.
 *
 * [code] is the DURABLE, cross-platform storage value for `rrInterval.srcChannel` and must stay in
 * lockstep with Swift `RRSourceChannel` — it is written to SQLite and crosses the `.noopbak` boundary,
 * so it is a wire format, not an implementation detail. Never renumber a case; only append.
 */
enum class RrSourceChannel(val code: Int) {
    /**
     * Oura 0x80 `green_ibi_quality_event` — the green-LED beat train, gated on the ring's own
     * `quality == 1` flag and a 300-2000 ms physiological window, running the whole night.
     */
    GREEN_QUALITY(1),

    /**
     * Oura 0x6E `spo2_ibi_and_amplitude_event` — the SpO2/red-channel beat train, on an 8 ms
     * quantisation grid with no quality gate, and present ONLY while SpO2 measurement is running.
     */
    SPO2_IBI(2),

    /** Oura 0x60 `ibi_and_amplitude_event` — the bit-packed IBI+amplitude family. */
    IBI_AMPLITUDE(3),

    /**
     * Oura 0x44 `ibi_event` — the SAME bit-packed layout family as 0x60, decoded by the same routine,
     * but a DIFFERENT tag on the wire.
     *
     * Split out (#1071 follow-up) because both tags used to stamp [IBI_AMPLITUDE], which made them
     * indistinguishable once stored: a capture showing that channel over-covering its own wall-clock
     * could not say whether one tag repeats beats or two tags report the same beats to each other. That
     * is the question the channel choice for scoring rests on, and no stored night could answer it.
     * Labelling only — both are read exactly as before.
     */
    IBI_BARE(4),
    /** WHOOP 5 v18 history, converted from wire ticks to milliseconds. */
    WHOOP5_HISTORICAL(5),
    /** WHOOP 5 type-40 live transport, converted from wire ticks to milliseconds. */
    WHOOP5_REALTIME(6),
    /** WHOOP 5 standard BLE 0x2A37, already converted to milliseconds. */
    WHOOP5_STANDARD(7),
    /** WHOOP 4.0 type-47 historical stream, distinguished from its unlabelled live BLE feed. */
    WHOOP4_HISTORICAL(8),
    /** WHOOP 4.0 type-40 realtime RR, timestamped from its record clock. */
    WHOOP4_REALTIME(9),
    /** WHOOP 4.0 standard BLE 0x2A37 RR, timestamped on notification receipt. */
    WHOOP4_STANDARD(10),
    ;

    val isWhoop5Transport: Boolean get() = code in 5..7

    /** The ring's beat trains (0x80, 0x6E, 0x60, 0x44), as opposed to a WHOOP transport. */
    val isOura: Boolean get() = code in 1..4

    companion object {
        /** The channel with this durable storage [code], or null for an unknown/absent one. */
        fun fromCode(code: Int?): RrSourceChannel? = entries.firstOrNull { it.code == code }
    }
}

/**
 * WHOOP 4.0 (v24) skin-temp mapping constants (#938). The single provisional slope + anchor live in ONE
 * place so the two-point-calibration TODO has an obvious home. Kept in lockstep with the Swift
 * `Whoop4SkinTemp`.
 */
object Whoop4SkinTemp {
    /** Worn resting raw register value the GLOBAL anchor pins (first reporter's steady worn baseline, ~826).
     *  Used as the fallback anchor when a device has too few in-band samples to learn its own (#938). */
    const val ANCHOR_RAW: Double = 826.0

    /** Physiological nocturnal wrist skin temperature the anchor raw maps to (°C). */
    const val ANCHOR_CELSIUS: Double = 33.0

    /** PROVISIONAL °C-per-raw-unit slope. TODO(#938): replace with the two-point anchor slope. */
    const val PROVISIONAL_SLOPE_C_PER_RAW: Double = 0.05

    // ── Per-device worn anchor (#938, second capture) ───────────────────────────────────────────────
    // The @72 skin-temp field is a raw ADC whose register OFFSET is per-device: two real 4.0 straps show
    // the IDENTICAL no-contact floor (~509) and 11-bit saturation ceiling (2047), but DIFFERENT worn
    // bands — the first strap ~760–865 (anchored ANCHOR_RAW=826), a second ~1100–1600 (nightly mean raw
    // ~1290). Under the single global anchor the second strap maps to 47–72 °C, so 100% of its samples
    // fail the 28–42 °C worn gate: kept=0, no nightly mean, no baseline, no skin-temp/illness signal. The
    // floor and ceiling agree across devices; only the worn offset differs → the anchor must be learned
    // per device from that device's own worn band. Safe because downstream use is deviation-from-own-
    // baseline (skinTempDevC) and the skin baseline is re-folded from the same scan window's nightly means
    // on every run, so a constant per-run offset cancels in the deviation.

    /** Lower raw bound of the plausible WORN band. Clear of the no-contact floor (~509–520 observed on
     *  two devices); banking stops at removal, so floor-and-below values are doff transients, never worn
     *  skin — excluding them keeps the learned anchor (a median of worn raws) from being dragged down. (#938) */
    const val WORN_MIN_RAW: Int = 550

    /** Upper raw bound of the plausible WORN band. Clear of the 11-bit register saturation (2047 observed
     *  pegged during device charging/fault) — a pegged raw is not a worn reading, so it must not enter the
     *  anchor median or the nightly mean. (#938) */
    const val WORN_MAX_RAW: Int = 2040

    /** Minimum in-band samples before a per-device anchor is trusted. Below this, callers fall back to the
     *  global reporter anchor ([ANCHOR_RAW]=826) so sparse-data behavior is byte-identical to today — a
     *  handful of stray worn raws must not define a device's whole ADC offset. (#938) */
    const val MIN_ANCHOR_SAMPLES: Int = 100

    /** Per-device worn anchor: median of the in-band raws across the caller's scan window, or null
     *  when fewer than [MIN_ANCHOR_SAMPLES] in-band samples exist (caller falls back to [ANCHOR_RAW]).
     *  Median (not mean) so doff/don transients and tails can't drag the anchor. (#938) */
    fun deviceAnchorRaw(raws: List<Int>): Double? {
        val inBand = raws.filter { it in WORN_MIN_RAW..WORN_MAX_RAW }.sorted()
        if (inBand.size < MIN_ANCHOR_SAMPLES) return null
        val n = inBand.size
        return if (n % 2 == 1) inBand[n / 2].toDouble()
        else (inBand[n / 2 - 1] + inBand[n / 2]) / 2.0
    }
}

/**
 * Convert a raw `skin_temp_raw` register value to °C, DEVICE-FAMILY-AWARE (#938).
 *
 * The two families bank skin temp on DIFFERENT scales, and applying one family's scale to the other is a
 * real decode bug: the historical `skin_temp_raw` field is a RAW ADC on the WHOOP 4.0 (v24 @72, "degC
 * computed server-side" per the schema) but a CENTIDEGREE register on the 5/MG (v18 @73). A single
 * family-blind `raw/100` sent every 4.0 night ~8 °C low, below the 28 °C worn gate, so skin temp and the
 * illness signal vanished (issue #938, reporter dpguglielmi's 4.0 capture).
 *
 * - [DeviceFamily.WHOOP5]: `raw / 100`. PROVEN on real 5/MG captures (Whoop5HistoricalTests: worn 3057 =
 *   30.6 °C, off-wrist 2247 = 22.5 °C). Unchanged.
 *
 * - [DeviceFamily.WHOOP4]: a single-anchor affine map. The 4.0 firmware (41.17.6.0) banks byte-72 at 1 Hz
 *   ON-WRIST ONLY, so there is ONE solid anchor and NO clean off-wrist room anchor from the strap. The
 *   reporter's doff/don capture gives a steady worn resting value of raw ~826 (worn steady ~830–865; a
 *   no-contact floor ~510–520 at removal, then banking stops). Under `/100` that reads ~8.3 °C — impossible
 *   for a wrist streaming a resting HR (~52 bpm). We anchor the worn value at a defensible nocturnal wrist
 *   skin temperature (33.0 °C ↔ the worn anchor raw) and carry a PROVISIONAL slope until a second
 *   calibration point exists. Because downstream use is a deviation from the user's OWN nightly baseline
 *   (skinTempDevC), the offset is what must be right to clear the absolute 28–42 °C worn gate + 20–42 °C
 *   baseline clamp; a slope error only rescales the deviation and stays directionally correct. All 4.0
 *   values APPROXIMATE.
 *
 *   PER-DEVICE ANCHOR (#938 second capture): [anchorRaw] is the raw that maps to 33.0 °C. It defaults to the
 *   global [Whoop4SkinTemp.ANCHOR_RAW] (826, first reporter's strap) so every existing caller is byte-
 *   identical, but the register OFFSET is per-device — a second real 4.0 strap shows the SAME floor (~509)
 *   and saturation (2047) yet a worn band of ~1100–1600 (nightly mean raw ~1290), which the global 826
 *   anchor maps to 47–72 °C (all samples fail the worn gate). The analytics caller therefore learns
 *   [anchorRaw] from the device's OWN worn median ([Whoop4SkinTemp.deviceAnchorRaw]) so the worn band lands
 *   in range; the constant offset cancels in the deviation-from-own-baseline the app consumes.
 *
 *   TODO(#938): replace the provisional slope with the exact two-point anchor once a second worn point at a
 *   markedly different ambient pins the ADC→°C transfer (including whether it is linear). Until then this is
 *   a defensible worn-range mapping, NOT a claimed-accurate absolute thermometer. Kept in lockstep with the
 *   Swift `skinTempCelsius(raw:family:anchorRaw:)`.
 */
fun skinTempCelsius(
    raw: Int,
    family: DeviceFamily,
    anchorRaw: Double = Whoop4SkinTemp.ANCHOR_RAW,
): Double = when (family) {
    DeviceFamily.WHOOP5 -> raw / 100.0
    DeviceFamily.WHOOP4 ->
        Whoop4SkinTemp.ANCHOR_CELSIUS +
            (raw - anchorRaw) * Whoop4SkinTemp.PROVISIONAL_SLOPE_C_PER_RAW
}

// MARK: - Heterogeneous parsed-map accessors (mirror Swift's ParsedValue.intValue/etc.)

internal fun Map<String, Any?>.intOrNull(key: String): Int? = when (val v = this[key]) {
    is Int -> v
    is Long -> v.toInt()
    else -> null
}

/**
 * Read a parsed-map value in the LONG (unsigned-u32-safe) domain. Use this, never [intOrNull], for a
 * field the decoder read with an unsigned u32 reader: [intOrNull]'s `is Long -> v.toInt()` branch
 * narrows to Kotlin's 32-bit Int, which sends any value with bit 31 set negative and re-opens the
 * cross-platform split against Swift's 64-bit Int. Swift needs no analogue — its `intValue` is
 * already 64-bit, which is exactly why the divergence is Android-only.
 */
internal fun Map<String, Any?>.longOrNull(key: String): Long? = when (val v = this[key]) {
    is Long -> v
    is Int -> v.toLong()
    else -> null
}

internal fun Map<String, Any?>.doubleOrNull(key: String): Double? = when (val v = this[key]) {
    is Double -> v
    is Int -> v.toDouble()
    is Long -> v.toDouble()
    else -> null
}

internal fun Map<String, Any?>.stringOrNull(key: String): String? = this[key] as? String

@Suppress("UNCHECKED_CAST")
internal fun Map<String, Any?>.intArrayOrNull(key: String): List<Int>? = this[key] as? List<Int>
