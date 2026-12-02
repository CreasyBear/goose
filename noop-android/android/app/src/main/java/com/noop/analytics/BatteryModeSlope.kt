package com.noop.analytics

import com.noop.data.BatteryProvenance
import com.noop.data.BatterySample

/** Acquisition mode under which a battery reading was observed (#99). */
enum class AcquisitionMode(val wireTag: String) {
    LIVE_STREAMING("live_streaming"),
    PASSIVE_BANKING("passive_banking"),
    UNKNOWN("unknown"),
}

/** A normalised SoC observation tagged with its acquisition mode. */
data class ModeSoc(
    val ts: Long,
    val pct: Double,
    val mode: AcquisitionMode,
)

/**
 * Per-acquisition-mode discharge slope reporting (#99).
 *
 * Delegates every slope fit and runtime estimate verbatim to [BatteryEstimator.estimate] and
 * [BatteryEstimator.measuredRatePctPerHour] — zero new estimator, zero change to [BatteryEstimator].
 */
object BatteryModeSlope {

    data class Result(
        val mode: AcquisitionMode,
        /** Verbatim [BatteryEstimator.estimate] result for the selected contiguous run. */
        val estimate: BatteryEstimator.Estimate,
        /** Exact uncapped discharge slope (%/h) from [BatteryEstimator.measuredRatePctPerHour]; null when RATED. */
        val measuredRatePctPerHour: Double?,
        val samples: Int,
        val spanHours: Double,
    )

    private fun sourceRank(source: String): Int = when (source) {
        BatteryProvenance.EVENT -> 0
        BatteryProvenance.COMMAND -> 1
        BatteryProvenance.STD_2A19 -> 2
        else -> Int.MAX_VALUE
    }

    internal fun observedPct(reading: BatterySample): Double? =
        reading.normalizedPct?.takeIf { it.isFinite() && it in 0.0..100.0 }

    /**
     * Derive the acquisition mode at [tsSec] from persisted link intervals (`noop_link_ledger.db`):
     * - before [ledgerStartMs] (or when no ledger exists): [AcquisitionMode.UNKNOWN]
     * - inside any interval in [unknownLinksMs] (including a different strap): [AcquisitionMode.UNKNOWN]
     * - inside a selected strap interval in [liveLinksMs]: [AcquisitionMode.LIVE_STREAMING]
     * - otherwise at/after [ledgerStartMs]: [AcquisitionMode.PASSIVE_BANKING]
     */
    fun modeAt(
        tsSec: Long,
        liveLinksMs: List<LongRange>,
        ledgerStartMs: Long?,
        unknownLinksMs: List<LongRange> = emptyList(),
    ): AcquisitionMode {
        return when {
            ledgerStartMs == null || tsSec < ledgerStartMs / 1000L -> AcquisitionMode.UNKNOWN
            unknownLinksMs.any { tsSec in it.first / 1000L..it.last / 1000L } -> AcquisitionMode.UNKNOWN
            liveLinksMs.any { tsSec in it.first / 1000L..it.last / 1000L } -> AcquisitionMode.LIVE_STREAMING
            else -> AcquisitionMode.PASSIVE_BANKING
        }
    }

    /**
     * Select one known source in a contiguous run so source offsets cannot mimic charge or discharge.
     * Chooses the most observed source, breaking ties in favor of event, then command, then 2A19.
     */
    internal fun selectCanonicalSource(readings: List<BatterySample>): List<BatterySample> {
        val valid = readings.filter { sourceRank(it.source) != Int.MAX_VALUE && observedPct(it) != null }
        if (valid.isEmpty()) return emptyList()
        val bySource = valid.groupBy { it.source }
        val winner = bySource.entries
            .sortedWith(
                compareByDescending<Map.Entry<String, List<BatterySample>>> { it.value.size }
                    .thenBy { sourceRank(it.key) }
                    .thenBy { it.key },
            )
            .first()
            .value
        return winner.sortedBy { it.ts }
    }

    /** Fit real rows within ledger intervals, even if an intervening mode observed no samples. */
    internal fun perModeFromReadings(
        readings: List<BatterySample>,
        ratedHours: Double,
        liveLinksMs: List<LongRange>,
        ledgerStartMs: Long?,
        unknownLinksMs: List<LongRange>,
    ): Map<AcquisitionMode, Result> {
        if (ledgerStartMs == null) return emptyMap()
        val boundaries = (liveLinksMs + unknownLinksMs)
            .flatMap { listOf(it.first / 1000L, it.last / 1000L + 1) }.distinct().sorted()
        val results = mutableMapOf<AcquisitionMode, Result>()
        val run = mutableListOf<BatterySample>()
        var mode = AcquisitionMode.UNKNOWN
        var interval = Int.MIN_VALUE
        fun finishRun() {
            val pairs = selectCanonicalSource(run).map { it.ts to checkNotNull(observedPct(it)) }
            if (pairs.isNotEmpty()) recordRun(results, mode, pairs, ratedHours)
            run.clear()
        }
        for ((ts, rows) in readings.groupBy { it.ts }.toSortedMap()) {
            val index = boundaries.binarySearch(ts).let { if (it >= 0) it + 1 else -it - 1 }
            if (index != interval) {
                finishRun()
                interval = index
                mode = modeAt(ts, liveLinksMs, ledgerStartMs, unknownLinksMs)
            }
            if (mode == AcquisitionMode.UNKNOWN) continue
            if (rows.any { it.source == BatteryProvenance.EVENT && it.charging == true }) {
                finishRun()
            } else {
                run.addAll(rows)
            }
        }
        finishRun()
        return results
    }

    /**
     * Partition [samples] into contiguous runs of constant [AcquisitionMode] (skipping [AcquisitionMode.UNKNOWN])
     * and evaluate each run through [BatteryEstimator.estimate] and [BatteryEstimator.measuredRatePctPerHour].
     * Per mode, returns the newest run with [BatteryEstimator.Source.MEASURED], else the newest run
     * (with [Result.measuredRatePctPerHour] == null).
     */
    fun perMode(samples: List<ModeSoc>, ratedHours: Double): Map<AcquisitionMode, Result> {
        val results = mutableMapOf<AcquisitionMode, Result>()
        val run = mutableListOf<Pair<Long, Double>>()
        var mode = AcquisitionMode.UNKNOWN
        for ((_, observations) in samples.groupBy { it.ts }.toSortedMap()) {
            val sample = observations.first()
            val unambiguous = observations.all { it == sample } && sample.pct in 0.0..100.0
            if (mode != sample.mode || !unambiguous) {
                recordRun(results, mode, run, ratedHours)
                run.clear()
            }
            mode = sample.mode
            if (unambiguous && mode != AcquisitionMode.UNKNOWN) run.add(sample.ts to sample.pct)
        }
        recordRun(results, mode, run, ratedHours)
        return results
    }

    private fun recordRun(
        results: MutableMap<AcquisitionMode, Result>,
        mode: AcquisitionMode,
        pairs: List<Pair<Long, Double>>,
        ratedHours: Double,
    ) {
        if (pairs.isEmpty()) return
        val fit = BatteryEstimator.dischargeFitWindow(pairs)
        if ((1 until fit.size).any { fit[it].second > fit[it - 1].second + BatteryEstimator.chargeStepPct }) {
            // The last top-up can hide an earlier one inside the fitted window. Split only when
            // the incumbent fit actually crosses a charge, preserving its normal top-up behavior.
            var start = 0
            for (i in 1 until pairs.size) {
                if (pairs[i].second > pairs[i - 1].second + BatteryEstimator.chargeStepPct) {
                    recordRun(results, mode, pairs.subList(start, i), ratedHours)
                    start = i
                }
            }
            recordRun(results, mode, pairs.subList(start, pairs.size), ratedHours)
            return
        }
        val measured = BatteryEstimator.fitRunRatePctPerHour(fit)
        if (measured == null && results[mode]?.measuredRatePctPerHour != null) return
        val evidence = if (measured == null) pairs else fit
        results[mode] = Result(
            mode, BatteryEstimator.estimateFromRate(pairs.last().second, ratedHours, measured), measured, evidence.size,
            (evidence.last().first.toDouble() - evidence.first().first.toDouble()) / 3600.0,
        )
    }
}
