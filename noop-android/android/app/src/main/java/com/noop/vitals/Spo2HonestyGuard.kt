package com.noop.vitals

/**
 * Pure-Kotlin SpO2 Window Aggregator & Epistemic Honesty Guard (Issue #72).
 *
 * Clean-room implementation following the `LeonardSEO/wearable5.0` MIT windowing pattern:
 * - **`spo2Windows` aggregator**: groups calibrated 1-second SpO2 readings into contiguous
 *   windows with inter-sample gap `<= 2 s` and `>= 5` valid seconds per window, computing
 *   each window's exact median.
 * - **Explicit night states (`Spo2NightState`)**: cleanly distinguishes `ABSENT`, `ZERO_VALID`,
 *   `TOGGLE_OFF`, `IMPORTED_CSV_ONLY`, and `VALID_CALIBRATED` — never collapsing a turned-off
 *   toggle or absent stream into a fabricated percentage.
 * - **Hard guard invariant**: raw uncalibrated optical ratio-of-ratios (`relativeR`) lives in an
 *   isolated research type ([RawOpticalRatioSample] / [RawOpticalResearchSummary]) that CANNOT
 *   be converted to or written into `spo2Pct`. Any attempt to construct a calibrated SpO2 sample
 *   or fabricate `spo2Pct` from uncalibrated optical ratios is rejected with
 *   [Spo2CalibrationViolationException].
 */
object Spo2HonestyGuard {

    const val FORMULA_VERSION: String = "goose-spo2-honesty-v1"

    enum class Spo2NightState {
        /** Strap reported >= 1 qualifying calibrated SpO2 window. */
        VALID_CALIBRATED,

        /** SpO2 toggle was enabled (or unknown), but zero SpO2 records arrived for the night. */
        ABSENT,

        /** SpO2 records arrived, but zero qualifying windows (`>= 5` valid seconds, gap `<= 2 s`) survived. */
        ZERO_VALID,

        /** SpO2 collection was explicitly disabled on the strap/settings. */
        TOGGLE_OFF,

        /** No calibrated strap SpO2 windows; value originates from Android Health Connect OxygenSaturationRecord. */
        IMPORTED_HEALTH_CONNECT,

        /** No live/offloaded strap SpO2 windows; value originates solely from WHOOP CSV import. */
        IMPORTED_CSV_ONLY,
    }

    enum class Spo2Provenance {
        /** Factory-calibrated SpO2 percentage emitted directly by strap firmware. */
        CALIBRATED_STRAP_FIRMWARE,

        /** Imported SpO2 percentage from Android Health Connect (`OxygenSaturationRecord`). */
        HEALTH_CONNECT,

        /** Imported historical SpO2 percentage from official WHOOP CSV export. */
        WHOOP_CSV_IMPORT,

        /**
         * Uncalibrated raw optical ratio-of-ratios (`R = (AC_red/DC_red) / (AC_ir/DC_ir)`).
         * FORBIDDEN as a source for `spo2Pct`.
         */
        UNCALIBRATED_RAW_OPTICAL,
    }

    /**
     * Thrown whenever code attempts to fabricate `spo2Pct` from uncalibrated raw optical ratios
     * or write an uncalibrated provenance into a calibrated SpO2 value.
     */
    class Spo2CalibrationViolationException(message: String) : IllegalArgumentException(message)

    // ─────────────────────────────────────────────────────────────────────────
    // Isolated Research Type for Uncalibrated Optical Ratio-of-Ratios (relativeR)
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Isolated research-only raw optical sample. Intentionally exposes NO `spo2Pct` field
     * and NO conversion method to [CalibratedSpo2Sample] or percentage SpO2.
     */
    data class RawOpticalRatioSample(
        val timestampSec: Long,
        val redAc: Double,
        val redDc: Double,
        val irAc: Double,
        val irDc: Double,
    ) {
        /**
         * Uncalibrated ratio-of-ratios `R = (redAc / redDc) / (irAc / irDc)`.
         * Strictly a dimensionless optical research observable — NOT a blood oxygen percentage.
         */
        val relativeR: Double?
            get() {
                if (!redAc.isFinite() || !redDc.isFinite() || !irAc.isFinite() || !irDc.isFinite()) return null
                if (redDc <= 0.0 || irDc <= 0.0 || irAc <= 0.0 || redAc < 0.0) return null
                return (redAc / redDc) / (irAc / irDc)
            }
    }

    /**
     * Isolated research summary of raw optical ratio-of-ratios. Cannot be written into `spo2Pct`.
     */
    data class RawOpticalResearchSummary(
        val sampleCount: Int,
        val validRatioCount: Int,
        val medianRelativeR: Double?,
        val warning: String = "Uncalibrated raw optical ratio-of-ratios; cannot be converted to SpO2%",
    )

    // ─────────────────────────────────────────────────────────────────────────
    // Calibrated SpO2 Models & Windowing
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * One calibrated 1-second SpO2 record. Construction rejects [Spo2Provenance.UNCALIBRATED_RAW_OPTICAL]
     * via [Spo2CalibrationViolationException].
     */
    data class CalibratedSpo2Sample(
        val timestampSec: Long,
        /** Reported SpO2 percentage (nullable or 0.0 when strap emits a zero/invalid sentinel). */
        val spo2Pct: Double?,
        val provenance: Spo2Provenance = Spo2Provenance.CALIBRATED_STRAP_FIRMWARE,
    ) {
        init {
            if (provenance == Spo2Provenance.UNCALIBRATED_RAW_OPTICAL) {
                throw Spo2CalibrationViolationException(
                    "Hard guard violation: cannot store UNCALIBRATED_RAW_OPTICAL inside CalibratedSpo2Sample.spo2Pct"
                )
            }
        }
    }

    data class Config(
        /** Maximum gap (seconds) between consecutive valid readings inside one `spo2Windows` window. */
        val maxGapSec: Long = 2L,
        /** Minimum number of valid seconds required for a qualifying window. */
        val minValidSecondsPerWindow: Int = 5,
        /** Minimum plausible calibrated SpO2 percentage. */
        val minValidSpo2Pct: Double = 70.0,
        /** Maximum plausible calibrated SpO2 percentage. */
        val maxValidSpo2Pct: Double = 100.0,
    )

    data class Spo2Window(
        val startEpochSec: Long,
        val endEpochSec: Long,
        val validSeconds: Int,
        val medianSpo2Pct: Double,
        val minSpo2Pct: Double,
        val maxSpo2Pct: Double,
    )

    /**
     * Nightly SpO2 evaluation with explicit [Spo2NightState] and enforced honesty invariants.
     */
    data class Spo2NightResult(
        val state: Spo2NightState,
        /** Nightly calibrated SpO2 percentage, or strictly `null` for ABSENT / ZERO_VALID / TOGGLE_OFF. */
        val spo2Pct: Double?,
        val provenance: Spo2Provenance?,
        val windows: List<Spo2Window>,
        val totalInputRecords: Int,
        val validSecondCount: Int,
        /** Isolated research-only optical ratio summary; never feeds into [spo2Pct]. */
        val researchOpticalSummary: RawOpticalResearchSummary? = null,
        /** Freshness age in days for [Spo2NightState.IMPORTED_HEALTH_CONNECT] or [Spo2NightState.IMPORTED_CSV_ONLY]; null for all other states. */
        val ageDays: Int? = null,
    ) {
        init {
            if (provenance == Spo2Provenance.UNCALIBRATED_RAW_OPTICAL && spo2Pct != null) {
                throw Spo2CalibrationViolationException(
                    "Hard guard violation: spo2Pct cannot carry UNCALIBRATED_RAW_OPTICAL provenance"
                )
            }
            if (state in NON_VALUE_STATES && spo2Pct != null) {
                throw IllegalArgumentException(
                    "Honesty invariant violation: state $state must have spo2Pct == null, got $spo2Pct"
                )
            }
            if (state !in IMPORTED_AGE_STATES && ageDays != null) {
                throw IllegalArgumentException(
                    "Honesty invariant violation: ageDays applies only to imported SpO2 states, got $ageDays for $state"
                )
            }
        }

        companion object {
            private val NON_VALUE_STATES = setOf(
                Spo2NightState.ABSENT,
                Spo2NightState.ZERO_VALID,
                Spo2NightState.TOGGLE_OFF,
            )
            private val IMPORTED_AGE_STATES = setOf(
                Spo2NightState.IMPORTED_HEALTH_CONNECT,
                Spo2NightState.IMPORTED_CSV_ONLY,
            )
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Hard Guard API
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Validates that a provenance token is permitted to populate `spo2Pct`.
     * Rejects [Spo2Provenance.UNCALIBRATED_RAW_OPTICAL] with [Spo2CalibrationViolationException].
     */
    fun requireCalibratedProvenance(provenance: Spo2Provenance) {
        if (provenance == Spo2Provenance.UNCALIBRATED_RAW_OPTICAL) {
            throw Spo2CalibrationViolationException(
                "Uncalibrated raw optical ratio-of-ratios (relativeR) cannot be converted to or written into spo2Pct"
            )
        }
    }

    /**
     * Explicit hard-guard trap proving that converting an uncalibrated [RawOpticalRatioSample]
     * into `spo2Pct` is structurally prohibited.
     */
    fun attemptFabricateSpo2FromRawOptical(sample: RawOpticalRatioSample): Nothing {
        throw Spo2CalibrationViolationException(
            "Rejected attempt to fabricate spo2Pct from uncalibrated RawOpticalRatioSample " +
                "(ts=${sample.timestampSec}, relativeR=${sample.relativeR})"
        )
    }

    /**
     * Explicit hard-guard trap proving that applying an empirical formula to an uncalibrated
     * `relativeR` to populate `spo2Pct` is prohibited without factory sensor calibration curves.
     */
    fun attemptFabricateSpo2FromRelativeR(relativeR: Double): Nothing {
        throw Spo2CalibrationViolationException(
            "Rejected attempt to fabricate spo2Pct from uncalibrated relativeR=$relativeR; " +
                "raw optical ratios live strictly in RawOpticalResearchSummary"
        )
    }

    /**
     * Summarizes raw optical ratio samples strictly inside the isolated [RawOpticalResearchSummary]
     * research type without ever producing a percentage SpO2.
     */
    fun summarizeRawOpticalResearch(samples: List<RawOpticalRatioSample>): RawOpticalResearchSummary {
        val ratios = samples.mapNotNull { it.relativeR }
        return RawOpticalResearchSummary(
            sampleCount = samples.size,
            validRatioCount = ratios.size,
            medianRelativeR = if (ratios.isNotEmpty()) exactMedian(ratios.toDoubleArray()) else null,
        )
    }

    // ─────────────────────────────────────────────────────────────────────────
    // `spo2Windows` Aggregator (`wearable5.0` MIT Pattern)
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Aggregates calibrated 1-second SpO2 samples into contiguous windows where consecutive valid
     * samples are separated by `<= config.maxGapSec` (default `2 s`) and each qualifying window
     * contains `>= config.minValidSecondsPerWindow` (default `5`) valid seconds.
     */
    fun spo2Windows(
        samples: List<CalibratedSpo2Sample>,
        config: Config = Config(),
    ): List<Spo2Window> {
        // Filter strictly to valid calibrated percentages and deduplicate by second (keeping last reading).
        val validBySec = sortedMapOf<Long, Double>()
        for (s in samples) {
            requireCalibratedProvenance(s.provenance)
            val pct = s.spo2Pct ?: continue
            if (pct.isFinite() && pct in config.minValidSpo2Pct..config.maxValidSpo2Pct) {
                validBySec[s.timestampSec] = pct
            }
        }
        if (validBySec.isEmpty()) return emptyList()

        val entries = validBySec.entries.toList()
        val windows = ArrayList<Spo2Window>()

        var runStartIdx = 0
        for (i in 1..entries.size) {
            val isEnd = i == entries.size
            val gapExceeded = !isEnd && (entries[i].key - entries[i - 1].key > config.maxGapSec)
            if (isEnd || gapExceeded) {
                val count = i - runStartIdx
                if (count >= config.minValidSecondsPerWindow) {
                    val vals = DoubleArray(count) { k -> entries[runStartIdx + k].value }
                    var minV = Double.POSITIVE_INFINITY
                    var maxV = Double.NEGATIVE_INFINITY
                    for (v in vals) {
                        if (v < minV) minV = v
                        if (v > maxV) maxV = v
                    }
                    windows.add(
                        Spo2Window(
                            startEpochSec = entries[runStartIdx].key,
                            endEpochSec = entries[i - 1].key,
                            validSeconds = count,
                            medianSpo2Pct = exactMedian(vals),
                            minSpo2Pct = minV,
                            maxSpo2Pct = maxV,
                        )
                    )
                }
                runStartIdx = i
            }
        }

        return windows
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Explicit Night Evaluation
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Evaluates a night's SpO2 state with strict separation of missing/off/Health-Connect/CSV states
     * and complete isolation of raw optical ratio samples.
     */
    fun evaluateNight(
        strapSamples: List<CalibratedSpo2Sample>,
        spo2ToggleEnabled: Boolean = true,
        importedCsvSpo2Pct: Double? = null,
        rawOpticalResearchSamples: List<RawOpticalRatioSample> = emptyList(),
        config: Config = Config(),
        importedCsvAgeDays: Int? = null,
        healthConnectSpo2Pct: Double? = null,
        healthConnectAgeDays: Int? = null,
    ): Spo2NightResult {
        val researchSummary = if (rawOpticalResearchSamples.isNotEmpty()) {
            summarizeRawOpticalResearch(rawOpticalResearchSamples)
        } else {
            null
        }

        // 1. Toggle explicitly OFF takes strict precedence BEFORE inspecting strap windows.
        if (!spo2ToggleEnabled) {
            return Spo2NightResult(
                state = Spo2NightState.TOGGLE_OFF,
                spo2Pct = null,
                provenance = null,
                windows = emptyList(),
                totalInputRecords = strapSamples.size,
                validSecondCount = 0,
                researchOpticalSummary = researchSummary,
                ageDays = null,
            )
        }

        val validHealthConnect = healthConnectSpo2Pct
            ?.takeIf { it.isFinite() && it in 50.0..config.maxValidSpo2Pct }
            ?.takeIf { healthConnectAgeDays == null || healthConnectAgeDays in 0..7 }

        val validImportedCsv = importedCsvSpo2Pct
            ?.takeIf { it.isFinite() && it in 50.0..config.maxValidSpo2Pct }

        val windows = spo2Windows(strapSamples, config)
        val validSeconds = windows.sumOf { it.validSeconds }

        if (windows.isNotEmpty()) {
            val windowMedians = DoubleArray(windows.size) { windows[it].medianSpo2Pct }
            return Spo2NightResult(
                state = Spo2NightState.VALID_CALIBRATED,
                spo2Pct = exactMedian(windowMedians),
                provenance = Spo2Provenance.CALIBRATED_STRAP_FIRMWARE,
                windows = windows,
                totalInputRecords = strapSamples.size,
                validSecondCount = validSeconds,
                researchOpticalSummary = researchSummary,
                ageDays = null,
            )
        }

        // 2. If no calibrated strap windows exist, prefer fresh Health Connect OxygenSaturationRecord (`HC`).
        if (validHealthConnect != null) {
            return Spo2NightResult(
                state = Spo2NightState.IMPORTED_HEALTH_CONNECT,
                spo2Pct = validHealthConnect,
                provenance = Spo2Provenance.HEALTH_CONNECT,
                windows = emptyList(),
                totalInputRecords = strapSamples.size,
                validSecondCount = 0,
                researchOpticalSummary = researchSummary,
                ageDays = healthConnectAgeDays?.coerceAtLeast(0),
            )
        }

        // 3. Otherwise fall back to imported WHOOP CSV (`CSV`) with explicit freshness age.
        if (validImportedCsv != null) {
            return Spo2NightResult(
                state = Spo2NightState.IMPORTED_CSV_ONLY,
                spo2Pct = validImportedCsv,
                provenance = Spo2Provenance.WHOOP_CSV_IMPORT,
                windows = emptyList(),
                totalInputRecords = strapSamples.size,
                validSecondCount = 0,
                researchOpticalSummary = researchSummary,
                ageDays = importedCsvAgeDays?.coerceAtLeast(0),
            )
        }

        // 3. Explicit missing diagnosis: ABSENT vs ZERO_VALID.
        val state = if (strapSamples.isEmpty()) Spo2NightState.ABSENT else Spo2NightState.ZERO_VALID

        return Spo2NightResult(
            state = state,
            spo2Pct = null,
            provenance = null,
            windows = emptyList(),
            totalInputRecords = strapSamples.size,
            validSecondCount = 0,
            researchOpticalSummary = researchSummary,
            ageDays = null,
        )
    }

    internal fun exactMedian(values: DoubleArray): Double {
        if (values.isEmpty()) return Double.NaN
        val sorted = values.copyOf()
        sorted.sort()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2.0
    }
}
