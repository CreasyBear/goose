package com.noop.biohack

import com.noop.biohack.GoldenJson.doc
import com.noop.biohack.GoldenJson.j
import com.noop.biohack.twin.SplitMix64
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

/**
 * R6-01b-6 golden fixtures for the Swift `GooseBiohack/Stats` port, computed by the real Kotlin code in this module and
 * written to `noop-android/Tools/parity_cases/biohack_stats/`. Every input is synthetic.
 *
 * Regenerate: `GOOSE_WRITE_STATS_GOLDEN=1 ./gradlew -p noop-android/android :biohack-core:test --tests '*StatsGoldenFixtureTest*'`.
 * Without the variable the test checks all four committed fixtures against the Kotlin code by parsed value
 * ([GoldenJson.assertSameValues]: discrete values exact, doubles to H7), so an edit to `JournalImpactEngine`,
 * `Nof1ProtocolEngine` or `CausalInterferometerMath` cannot leave the Swift goldens silently stale (D37 B2).
 */
class StatsGoldenFixtureTest {

    @Test
    fun goldenFixtures() {
        GoldenJson.writeOrVerify(
            GoldenJson.dir("biohack_stats"),
            "GOOSE_WRITE_STATS_GOLDEN",
            linkedMapOf(
                "xorwow_golden.json" to xorWowFixture(),
                "splitmix64_golden.json" to splitMixFixture(),
                "interferometer_golden.json" to interferometerFixture(),
                "stats_golden.json" to statsFixture(),
            ),
        )
    }

    @Test
    fun washoutBreachCountUsesLatestObservationPerDay() {
        var trial = Nof1ProtocolEngine.createFrozenTrial(
            trialId = "T-1", hypothesisId = "H-1", hypothesisStatement = "Test", competingHypothesis = "H0",
            compound = "Test compound", doseMg = 100.0, timingRule = "Pre-bed",
            primaryMetric = PrimaryMetric.HRV_MS, expectedDirection = EffectDirection.INCREASE, frozenAtEpochSec = 1L,
        ).copy(state = ProtocolState.WASHOUT)
        val breach = DailyTrialObservation("2025-02-06", metricValue = 50.0, doseTaken = true)
        repeat(3) { trial = Nof1ProtocolEngine.recordObservation(trial, breach) }
        assertEquals(1, trial.washoutBreachCount)

        trial = Nof1ProtocolEngine.recordObservation(trial, breach.copy(doseTaken = false))
        assertEquals(0, trial.washoutBreachCount)
        assertEquals(1, trial.consecutiveCleanWashoutDays)
    }

    // ---- H1 XorWow -----------------------------------------------------------------------------------------------------

    private val xorSeeds: List<Long> = buildList {
        addAll(listOf(0L, 1L, -1L, 2L, 15L, 42L, 99L, 123L, 2026L, 4242L, 202601L, 5150L, 9090L, 777L, 1234L, 20261207L))
        addAll(listOf(Long.MAX_VALUE, Long.MIN_VALUE, Int.MAX_VALUE.toLong(), Int.MIN_VALUE.toLong(), 0x1_0000_0000L,
            -0x1_0000_0000L, 0xFFFF_FFFFL, 0x7FFF_FFFF_0000_0000L, -0x61c8864680b583ebL, 0x60075EL))
        var s = 0x5EED_1234_ABCDL
        while (size < 50) {
            s = SplitMix64.mix(s, size.toLong())
            add(s)
        }
    }
    private val xorBounds = intArrayOf(1, 2, 3, 4, 5, 7, 10, 16, 31, 64, 100, 365, 1000, 1024, 65_537, 1 shl 20, 1_000_003,
        1 shl 30, (1 shl 30) + 1, Int.MAX_VALUE)

    private fun xorWowFixture(): String {
        val bounded = xorSeeds.map { seed ->
            xorBounds.map { bound -> Random(seed).let { r -> IntArray(10) { r.nextInt(bound) } } }
        }
        val streams = xorSeeds.map { seed ->
            fun r() = Random(seed)
            val mixed = r().let { rng -> IntArray(40) { k -> rng.nextInt(xorBounds[k % xorBounds.size]) } }
            linkedMapOf(
                "seed" to seed,
                "nextInt" to r().let { rng -> IntArray(8) { rng.nextInt() } },
                "nextLong" to r().let { rng -> LongArray(8) { rng.nextLong() } },
                "nextDoubleBits" to r().let { rng -> LongArray(8) { rng.nextDouble().toRawBits() } },
                "nextBoolean" to r().let { rng -> List(8) { rng.nextBoolean() } },
                "mixedBounded" to mixed,
            )
        }
        val intSeeds = listOf(0, 1, -1, 15, 48, 42, Int.MAX_VALUE, Int.MIN_VALUE).map { seed ->
            fun r() = Random(seed)
            linkedMapOf(
                "seed" to seed,
                "nextInt" to r().let { rng -> IntArray(8) { rng.nextInt() } },
                "mixedBounded" to r().let { rng -> IntArray(40) { k -> rng.nextInt(xorBounds[k % xorBounds.size]) } },
                "nextDoubleBits" to r().let { rng -> LongArray(8) { rng.nextDouble().toRawBits() } },
                "nextBoolean" to r().let { rng -> List(8) { rng.nextBoolean() } },
            )
        }
        return doc(linkedMapOf(
            "generator" to "kotlin.random.Random(seed: Long) / Random(seed: Int), kotlin-stdlib (StatsGoldenFixtureTest)",
            "seeds" to xorSeeds,
            "bounds" to xorBounds,
            "nextIntBounded" to bounded,
            "streams" to streams,
            "intSeeds" to intSeeds,
        ))
    }

    // ---- H2 SplitMix64 -------------------------------------------------------------------------------------------------

    private fun splitMixFixture(): String {
        val seeds = listOf(0L, 1L, -1L, 42L, 2026L, 123_456_789L, -987_654_321L, Long.MAX_VALUE, Long.MIN_VALUE, -0x61c8864680b583ebL)
        val indices = listOf(0L, 1L, 2L, 17L, 31L, -1L, 1000L, Long.MAX_VALUE, Long.MIN_VALUE, (20_000L shl 20) xor 77L)
        val cases = seeds.flatMap { seed ->
            indices.map { index ->
                val mix = SplitMix64.mix(seed, index)
                linkedMapOf("seed" to seed, "index" to index, "mix" to mix, "mixInt" to mix.toInt(),
                    "laneShift" to ((mix ushr 16) and 0x7L).toInt() - 3,
                    "unitDoubleBits" to SplitMix64.unitDouble(seed, index).toRawBits())
            }
        }
        return doc(linkedMapOf("generator" to "com.noop.biohack.twin.SplitMix64 (StatsGoldenFixtureTest)", "cases" to cases))
    }

    // ---- H4 / H6 interferometer ----------------------------------------------------------------------------------------

    private fun welchJson(w: WelchEffectSummary) = linkedMapOf(
        "meanWith" to w.meanWith, "meanWithout" to w.meanWithout, "meanDiff" to w.meanDiff, "ciLow" to w.ciLow,
        "ciHigh" to w.ciHigh, "nWith" to w.nWith, "nWithout" to w.nWithout, "tone" to w.tone,
    )

    private fun ar1(rng: java.util.Random, n: Int, rho: Double, mean: Double, scale: Double): FloatArray {
        var cur = rng.nextGaussian()
        return FloatArray(n) {
            cur = rho * cur + rng.nextGaussian()
            (mean + scale * cur).toFloat()
        }
    }

    private fun interferometerFixture(): String {
        val nan = Double.NaN
        val holm = listOf(
            doubleArrayOf(0.04, 0.01, 0.03),
            doubleArrayOf(0.02, 0.02, 0.02, 0.01),
            doubleArrayOf(0.0, -0.0, 0.0, -0.0),
            doubleArrayOf(nan, 0.5, nan, 0.001, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY),
            doubleArrayOf(1.0, 1.0, 0.049999999999999996, 0.05, 0.05000000000000001),
            doubleArrayOf(0.3),
            doubleArrayOf(),
        ).map { p -> linkedMapOf("rawP" to p, "order" to CausalInterferometerMath.holmOrder(p)) }

        val tCases = listOf(0.0, 1e-9, 0.5, 1.0, 1.96, 2.5, 4.0, 12.0, 60.0, Double.POSITIVE_INFINITY, nan).flatMap { t ->
            listOf(0.5, 1.0, 2.0, 3.7, 9.0, 29.5, 120.0, 999.0, 5000.0, 0.0, nan).map { df ->
                linkedMapOf("absT" to t, "df" to df, "p" to JournalImpactEngine.studentTTwoSidedP(t, df))
            }
        }
        val critCases = listOf(0.05, 0.025, 0.0166666, 0.01, 1e-9, 0.5).flatMap { a ->
            listOf(1.0, 2.0, 4.5, 19.0, 87.3, 999.0, 0.0, nan).map { df ->
                linkedMapOf("alpha" to a, "df" to df, "crit" to CausalInterferometerMath.studentTCritical(a, df))
            }
        }

        val rng = java.util.Random(0x6B1A5L)
        val sampleSets = buildList {
            add(floatArrayOf())
            add(floatArrayOf(55f))
            add(floatArrayOf(55f, 55f, 55f))
            add(floatArrayOf(-0f, 0f, 0f, -0f))
            add(floatArrayOf(50f, 52f, 54f, 55f, 58f))
            add(floatArrayOf(48f, 52f, 50f, 49f, 51f, Float.NaN, Float.POSITIVE_INFINITY))
            add(floatArrayOf(1f, 1f, 1f, 1f, 1f, 1f, 9f))
            add(floatArrayOf(62.5f, 62.5f, 63f, 61.75f, 1e-3f, -40.125f))
            repeat(8) { add(FloatArray(5 + rng.nextInt(60)) { (60.0 + 8.0 * rng.nextGaussian()).toFloat() }) }
            add(FloatArray(90) { (it % 7).toFloat() * 0.1f + 3.3f })
        }
        val silverman = sampleSets.map { s -> linkedMapOf("samples" to s, "bandwidth" to CausalInterferometerMath.silvermanBandwidth(s)) }
        val grids = listOf(
            FloatArray(64) { 40f + it * 0.5f },
            FloatArray(32) { 40f + it },
            floatArrayOf(55f, 55f, 55f),
            floatArrayOf(Float.NaN, 50f, 51f, Float.NEGATIVE_INFINITY, 52f),
            floatArrayOf(),
        )
        val kde = sampleSets.flatMapIndexed { i, s ->
            listOf(grids[i % grids.size], FloatArray(64) { -2f + it * (130f / 63f) }).map { g ->
                linkedMapOf("samples" to s, "grid" to g, "density" to CausalInterferometerMath.evaluateSilvermanKde(s, g))
            }
        }

        val pairs = buildList {
            add(floatArrayOf(48f, 52f, 50f, 49f, 51f) to floatArrayOf(47f, 53f, 50f, 48f, 52f))
            add(floatArrayOf(50f, 50f, 50f) to floatArrayOf(50f, 50f, 50f))
            add(floatArrayOf(65f) to floatArrayOf(40f, 42f, 41f))
            add(floatArrayOf() to floatArrayOf(1f, 2f))
            add(floatArrayOf(62f, 64f, 63f, 65f, 61f) to floatArrayOf(48f, 50f, 49f, 47f, 51f))
            add(floatArrayOf(48f, 50f, 49f, 47f, 51f) to floatArrayOf(62f, 64f, 63f, 65f, 61f))
            add(floatArrayOf(51f, 51f, 51f) to floatArrayOf(50f, 50f, 50f, 50f))
            repeat(10) {
                val shift = rng.nextGaussian() * 4.0
                add(FloatArray(3 + rng.nextInt(40)) { (60.0 + shift + 6.0 * rng.nextGaussian()).toFloat() } to
                    FloatArray(3 + rng.nextInt(80)) { (60.0 + 6.0 * rng.nextGaussian()).toFloat() })
            }
            add(FloatArray(1200) { (60.0 + rng.nextGaussian()).toFloat() } to FloatArray(1500) { (60.2 + rng.nextGaussian()).toFloat() })
        }
        val welch = pairs.flatMap { (w, wo) ->
            MetricPolarity.entries.map { pol ->
                linkedMapOf("with" to w, "without" to wo, "polarity" to pol,
                    "result" to welchJson(CausalInterferometerMath.computeWelchEffect(w, wo, pol)))
            }
        }

        fun tab(key: String, w: FloatArray, wo: FloatArray, pol: MetricPolarity, chrono: List<Pair<Long, Float>> = emptyList()) =
            InterferometerTabSeries(key, w, wo, pol, chrono)
        val tabSets = buildList {
            repeat(12) { trial ->
                add(listOf("hrv" to MetricPolarity.HIGHER_IS_FAVORABLE, "rhr" to MetricPolarity.LOWER_IS_FAVORABLE,
                    "deep" to MetricPolarity.HIGHER_IS_FAVORABLE).mapIndexed { k, (key, pol) ->
                    val series = ar1(rng, 90, 0.35 + 0.05 * k, 60.0 + (if (trial % 3 == 0 && k == 0) 6.0 else 0.0), 6.0)
                    val chrono = when (trial % 4) {
                        0 -> series.mapIndexed { d, v -> d.toLong() to v }
                        1 -> series.mapIndexed { d, v -> 1_760_000_000L + d * 86_400L + (if (d % 5 == 0) 3_600L else 0L) to v }
                        2 -> series.mapIndexed { d, v -> (d / 2).toLong() to v }.filterIndexed { i, _ -> i % 3 != 1 }
                        else -> emptyList()
                    }
                    tab(key, series.copyOfRange(0, 20 + trial), series.copyOfRange(20 + trial, 90), pol, chrono)
                })
            }
            val high13 = FloatArray(13) { 80f + (it % 2) }
            val high14 = FloatArray(14) { 80f + (it % 2) }
            val low = FloatArray(20) { 50f + (it % 2) }
            add(listOf(tab("hrv", high13, low, MetricPolarity.HIGHER_IS_FAVORABLE), tab("rhr", low, low, MetricPolarity.LOWER_IS_FAVORABLE),
                tab("deep", low, low, MetricPolarity.HIGHER_IS_FAVORABLE)))
            add(listOf(tab("hrv", high14, low, MetricPolarity.HIGHER_IS_FAVORABLE), tab("rhr", low, low, MetricPolarity.LOWER_IS_FAVORABLE),
                tab("deep", low, low, MetricPolarity.HIGHER_IS_FAVORABLE)))
            add(listOf(tab("a", floatArrayOf(1f), floatArrayOf(2f), MetricPolarity.HIGHER_IS_FAVORABLE),
                tab("b", floatArrayOf(5f, 5f, 5f), floatArrayOf(5f, 5f, 5f, 5f, 5f), MetricPolarity.LOWER_IS_FAVORABLE),
                tab("c", floatArrayOf(7f, 7f, 7f), floatArrayOf(5f, 5f, 5f, 5f, 5f), MetricPolarity.LOWER_IS_FAVORABLE),
                tab("d", FloatArray(30) { 3f + it % 3 }, FloatArray(30) { 3f + it % 3 }, MetricPolarity.HIGHER_IS_FAVORABLE,
                    List(30) { it.toLong() to (3f + it % 3) } + listOf(5L to Float.NaN, 3L to 99f))))
        }
        val adjusted = tabSets.flatMapIndexed { i, tabs ->
            val alphas = if (i == 0) listOf(0.05, 0.2, nan, 1.5) else listOf(0.05)
            alphas.map { alpha ->
                val out = CausalInterferometerMath.computeAdjustedInterferometerEffects(tabs, CausalInterferometerMath.MIN_NIGHTS, alpha)
                linkedMapOf(
                    "alpha" to alpha,
                    "minWithNights" to CausalInterferometerMath.MIN_NIGHTS,
                    "tabs" to tabs.map { t ->
                        linkedMapOf("metricKey" to t.metricKey, "with" to t.withSamples, "without" to t.withoutSamples,
                            "polarity" to t.polarity, "chrono" to t.chronologicalSeries)
                    },
                    "result" to out.map { (key, e) ->
                        linkedMapOf("metricKey" to key, "welch" to welchJson(e.welch),
                            "lag1Rho" to e.lag1Rho, "ar1Vif" to e.ar1Vif, "adjustedCiLow" to e.adjustedCiLow,
                            "adjustedCiHigh" to e.adjustedCiHigh, "rawTwoSidedP" to e.rawTwoSidedP, "holmAdjustedP" to e.holmAdjustedP,
                            "isPowered" to e.isPowered, "tone" to e.tone)
                    },
                )
            }
        }
        return doc(linkedMapOf(
            "generator" to "com.noop.biohack.CausalInterferometerMath / JournalImpactEngine.studentTTwoSidedP (StatsGoldenFixtureTest)",
            "holm" to holm, "studentT" to tCases, "studentTCritical" to critCases, "silverman" to silverman, "kde" to kde,
            "welch" to welch, "adjusted" to adjusted,
        ))
    }

    // ---- Stats engines -------------------------------------------------------------------------------------------------

    private fun bootstrapJson(r: BlockBootstrapResult) = linkedMapOf(
        "metric" to r.metric, "pointEstimate" to r.pointEstimate, "ciLower95" to r.ciLower95, "ciUpper95" to r.ciUpper95,
        "baselineMeanResidual" to r.baselineMeanResidual, "activeMeanResidual" to r.activeMeanResidual,
        "baselineCount" to r.baselineCount, "activeCount" to r.activeCount, "blockLengthDays" to r.blockLengthDays,
        "bootstrapIterations" to r.bootstrapIterations, "practicalThreshold" to r.practicalThreshold,
        "isConfirmedIncrease" to r.isConfirmedFor(EffectDirection.INCREASE), "isConfirmedDecrease" to r.isConfirmedFor(EffectDirection.DECREASE),
        "isNegativeIncrease" to r.isNegativeFor(EffectDirection.INCREASE), "isNegativeDecrease" to r.isNegativeFor(EffectDirection.DECREASE),
    )

    private fun balanceJson(b: JournalCovariateBalance) = linkedMapOf(
        "measures" to b.measures.map { linkedMapOf("covariate" to it.covariate, "yesCovered" to it.yesCovered, "noCovered" to it.noCovered, "smd" to it.smd) },
        "driver" to b.driver?.covariate,
    )

    private fun impactRowJson(r: JournalImpactRow) = linkedMapOf(
        "canonical" to r.canonical, "displayName" to r.displayName, "outcome" to r.outcome, "nYes" to r.nYes, "nNo" to r.nNo,
        "lagDays" to r.lagDays, "effectDelta" to r.effectDelta, "ciLow" to r.ciLow, "ciHigh" to r.ciHigh,
        "excludesZero" to r.excludesZero, "fdrSignificant" to r.fdrSignificant, "feverDaysExcluded" to r.feverDaysExcluded,
        "status" to when (val s = r.status) {
            is JournalImpactStatus.Building -> linkedMapOf("building" to listOf(s.nYes, s.nNo, s.target))
            JournalImpactStatus.Ranked -> "Ranked"
        },
        "pValue" to r.pValue, "adjustedP" to r.adjustedP, "balance" to balanceJson(r.balance), "byRejected" to r.byRejected,
    )

    private fun series(m: Map<LocalDate, Double>) = m.entries.map { it.key to it.value }

    private fun obsJson(o: DailyTrialObservation) = linkedMapOf(
        "date" to o.date, "value" to o.metricValue, "doseTaken" to o.doseTaken, "confounders" to o.confounders.toList(),
    )

    private fun trialJson(t: TrialRecord) = linkedMapOf(
        "state" to t.state,
        "trialId" to t.protocol.trialId, "hypothesisId" to t.protocol.hypothesisId,
        "hypothesisStatement" to t.protocol.hypothesisStatement, "competingHypothesis" to t.protocol.competingHypothesis,
        "compound" to t.protocol.compound, "doseMg" to t.protocol.doseMg, "timingRule" to t.protocol.timingRule,
        "primaryMetric" to t.protocol.primaryMetric, "expectedDirection" to t.protocol.expectedDirection, "notes" to t.protocol.notes,
        "washoutBreachCount" to t.washoutBreachCount, "adherencePct" to t.adherencePct,
        "baselineConfounderOverlapPct" to t.baselineConfounderOverlapPct, "activeConfounderOverlapPct" to t.activeConfounderOverlapPct,
        "consecutiveCleanWashoutDays" to t.consecutiveCleanWashoutDays,
        "baselineDates" to t.baselineObservations.map { it.date }, "activeDates" to t.activeObservations.map { it.date },
        "washoutDates" to t.washoutObservations.map { it.date },
        "transitions" to t.transitions.map { linkedMapOf("from" to it.from, "to" to it.to, "timestampSec" to it.timestampSec, "note" to it.note) },
        "evidence" to t.evidence?.let { e ->
            linkedMapOf("evidenceId" to e.evidenceId, "verdict" to e.verdict, "effect" to bootstrapJson(e.effect), "adherencePct" to e.adherencePct,
                "confounderOverlapPct" to e.confounderOverlapPct, "observedConfounders" to e.observedConfounders.sorted(),
                "washoutCleanDays" to e.washoutCleanDays, "auditedAtEpochSec" to e.auditedAtEpochSec, "rationale" to e.rationale,
                "singleBlockWarning" to e.singleBlockWarning, "requiresCrossover" to e.requiresCrossover)
        },
    )

    private fun statsFixture(): String {
        val nan = Double.NaN
        val inf = Double.POSITIVE_INFINITY
        val fdr = listOf(
            listOf(.03, .04, .8, .9),
            listOf(Double.NEGATIVE_INFINITY, .018, inf, nan, -.2, 1.5, .018),
            listOf(.01, Double.NEGATIVE_INFINITY, .01),
            listOf(0.0, -0.0, 0.0, 1.0, 1.0),
            listOf(.001, .002, .003, .004, .005, .2, .3, .04, .04, .04),
            emptyList(),
            List(40) { k -> ((k * 37) % 101) / 1000.0 },
        ).flatMap { p ->
            listOf(.05, .10).map { q ->
                val by = FalseDiscoveryRate.benjaminiYekutieli(p, q)
                linkedMapOf("p" to p, "q" to q, "byAdjusted" to by.adjusted, "byRejected" to by.rejected,
                    "bhAdjusted" to FalseDiscoveryRate.adjusted(p), "bhRejected" to FalseDiscoveryRate.rejected(p, q))
            }
        }

        val bootstrap = listOf(
            Triple(listOf(-0.8, 0.2, 0.5, -0.3, 0.1, -0.4, 0.6, -0.2, 0.3, 0.0, -0.5, 0.5),
                listOf(1.1, 1.3, 0.9, 1.2, 1.0, 1.4, 0.8, 1.1, 1.2, 1.0, 1.3, 0.9), 4242L),
            Triple(listOf(1.0, 2.0), listOf(3.0), 42L),
            Triple(listOf(5.0, -5.0, 2.5, -2.5, 0.0), listOf(-1.0, -2.0, -3.0, -4.0, -5.0, -6.0, -7.0), 42L),
            Triple(List(37) { sin(it.toDouble()) * 4.0 }, List(23) { -9.0 + (it % 5) }, -7L),
        ).flatMap { (b, a, seed) ->
            listOf(1, 3, 50).map { block ->
                linkedMapOf("base" to b, "act" to a, "metric" to PrimaryMetric.HRV_MS, "seed" to seed, "blockLength" to block, "iterations" to 2000,
                    "result" to bootstrapJson(BlockBootstrapStats.movingBlockBootstrap(b, a, PrimaryMetric.HRV_MS, block, 2000, seed)))
            }
        }

        val day0 = LocalDate.of(2026, 1, 1)
        fun dated(n: Int, f: (Int) -> Double) = List(n) { DatedMetric(day0.plusDays(it.toLong()).toString(), f(it)) }
        val detrendInputs = listOf(
            dated(60) { 60.0 + it * 0.2 } to emptySet(),
            dated(60) { if (it >= 40) 560.0 + it * 0.2 else 60.0 + it * 0.2 } to setOf(day0.plusDays(10).toString(), day0.plusDays(11).toString()),
            (dated(150) { 65.0 + sin(it * 0.3) } + List(25) { DatedMetric(day0.plusDays(195L + it).toString(), 77.0 + (it % 3)) }) to emptySet(),
            (dated(20) { if (it == 7) nan else it.toDouble() } + listOf(DatedMetric("not-a-date", 3.0), DatedMetric("2026-02-30", 4.0),
                DatedMetric(day0.plusDays(5).toString(), 99.0))) to setOf(day0.plusDays(3).toString()),
            listOf("2026-03-01", "2026-01-15", "2026-02-01", "2026-01-20", "2026-01-02", "2026-01-10", "2026-01-12", "2026-01-13",
                "2026-01-14", "2026-01-16", "2026-01-25", "2026-04-20").mapIndexed { i, d -> DatedMetric(d, i * 1.5 - 3.0) } to emptySet(),
        )
        val detrend = detrendInputs.flatMapIndexed { i, (s, ex) ->
            val params = if (i == 4) listOf(intArrayOf(7, 30, 2, 7), intArrayOf(30, 60, 7, 30)) else listOf(intArrayOf(30, 60, 7, 30), intArrayOf(10, 20, 3, 5))
            params.map { (w, fb, minPrior, gap) ->
                linkedMapOf("series" to s.map { it.date to it.value }, "windowDays" to w, "fallbackWindowDays" to fb, "minPriorDays" to minPrior,
                    "maxGapDays" to gap, "excluded" to ex.toList(),
                    "points" to BlockBootstrapStats.detrendCausalTrailingMedian(s, w, ex, fb, minPrior, gap).map { p ->
                        linkedMapOf("date" to p.date, "rawValue" to p.rawValue, "causalBaseline" to p.causalBaseline, "residual" to p.residual,
                            "abstained" to p.abstained, "priorCount" to p.priorCount, "usedFallbackWindow" to p.usedFallbackWindow)
                    })
            }
        }

        val estimate = listOf(-20.0 to 99L, 6.0 to 123L).map { (effect, seed) ->
            val rng = Random(2026L)
            val start = LocalDate.of(2024, 11, 1)
            val base = mutableListOf<String>()
            val act = mutableListOf<String>()
            val s = (0 until 730).map { day ->
                val date = start.plusDays(day.toLong()).toString()
                val noise = (rng.nextDouble() - 0.5) * 3.0
                val on = day in 700 until 714
                if (day in 672 until 700) base.add(date)
                if (on) act.add(date)
                DatedMetric(date, 55.0 + 0.05 * day + 4.0 * sin(2.0 * PI * day / 365.0) + noise + if (on) effect else 0.0)
            }
            val fever = setOf(start.plusDays(690).toString(), start.plusDays(705).toString())
            linkedMapOf("series" to s.map { it.date to it.value }, "baselineDates" to base, "activeDates" to act, "feverDates" to fever.toList(),
                "metric" to PrimaryMetric.HRV_MS, "seed" to seed,
                "result" to bootstrapJson(BlockBootstrapStats.estimateDetrendedEffect(s, base.toSet(), act.toSet(), PrimaryMetric.HRV_MS,
                    seed = seed, feverDates = fever)))
        }

        val dates = (0L until 24).map { LocalDate.of(2025, 1, 2).plusDays(it) }
        val prior = dates.withIndex().associate { (i, d) -> d.minusDays(1) to (i % 2 + if (i < 10) -1.0 else 0.0) }
        val balanceCases = listOf(
            Triple(dates.take(10), dates.drop(10), mapOf(JournalCovariate.Hrv to prior)),
            Triple(dates.take(10), dates.drop(10), mapOf(JournalCovariate.Hrv to prior,
                JournalCovariate.RestingHr to prior.mapValues { (d, v) -> if (d.plusDays(1) in dates.take(10)) v + 4.0 else v })),
            Triple(dates.take(10), dates.drop(10), mapOf(JournalCovariate.Hrv to prior.mapValues { 4.0 },
                JournalCovariate.RestingHr to prior.plus(dates.first().minusDays(1) to nan),
                JournalCovariate.SleepMinutes to prior.mapValues { (d, v) -> v * 30 + d.dayOfMonth })),
            Triple(dates.take(12), dates.drop(12), mapOf(JournalCovariate.SleepMinutes to prior.mapValues { (d, v) -> -v * 2 },
                JournalCovariate.Hrv to prior.mapValues { (_, v) -> v * 2 })),
        )
        val balance = balanceCases.flatMap { (yes, no, cov) ->
            listOf(0.35, 0.0, 5.0).map { thr ->
                linkedMapOf("yes" to yes, "no" to no, "threshold" to thr,
                    "series" to cov.mapKeys { it.key.name }.mapValues { series(it.value) },
                    "result" to balanceJson(JournalCovariateBalance.evaluate(yes, no, cov, thr)))
            }
        }

        val impactCases = buildList {
            run {
                val days = (0L..100).map(LocalDate.of(2024, 1, 1)::plusDays)
                val rng = Random(15)
                val rows = days.drop(20).map { JournalBehaviorRow(it, "habit", rng.nextBoolean()) }
                val yes = rows.filter { it.answeredYes == true }.map { it.date }.toSet()
                add(linkedMapOf("outcome" to days.associateWith { rng.nextDouble() + if (it in yes) .12 else 0.0 }) to
                    Triple(rows, emptySet<LocalDate>(), emptyMap<JournalCovariate, Map<LocalDate, Double>>()))
            }
            run {
                val start = LocalDate.of(2024, 1, 1)
                val rng = Random(48)
                val days = (0L..99).map(start::plusDays)
                val outcomes = listOf("b", "a").associateWith { days.associateWith { rng.nextDouble() } }
                // An unlogged row is dropped and a later row for the same day replaces the earlier answer.
                val rows = listOf("y", "x").flatMap { key -> days.drop(20).map { JournalBehaviorRow(it, key, rng.nextBoolean(), key.uppercase()) } } +
                    listOf(JournalBehaviorRow(days[30], "x", null), JournalBehaviorRow(days[31], "x", true, "Ex"))
                val prior = days.filterIndexed { i, _ -> i % 4 != 0 }.associateWith { rng.nextDouble() }
                add(outcomes to Triple(rows, setOf(days[50], days[51].plusDays(1)), mapOf(JournalCovariate.Hrv to prior)))
            }
            run {
                val start = LocalDate.of(2025, 1, 1)
                val rng = Random(5150L)
                val hrv = LinkedHashMap<LocalDate, Double>()
                val rows = ArrayList<JournalBehaviorRow>()
                val habit = (50 until 260).filter { it % 5 == 0 }.map { start.plusDays(it.toLong()) }.toSet()
                for (i in 0 until 270) {
                    val d = start.plusDays(i.toLong())
                    hrv[d] = 72.0 - 10.0 * (i / 365.0) + (rng.nextDouble() - 0.5) * 4.0 + if (d.minusDays(1) in habit) -8.0 else 0.0
                    if (i in 50 until 260) {
                        rows.add(JournalBehaviorRow(d, "late_alcohol", d in habit, "Late Alcohol"))
                        if (i in 60 until 66) rows.add(JournalBehaviorRow(d, "sparse_habit", true, "Sparse Habit"))
                        else if (i in 66 until 90) rows.add(JournalBehaviorRow(d, "sparse_habit", false, "Sparse Habit"))
                        if (i in 100 until 130) rows.add(JournalBehaviorRow(d, "unlogged_only", null, "Unlogged Only"))
                        for (decoy in 1..4) if ((i + decoy) % 2 == 0) rows.add(JournalBehaviorRow(d, "decoy_$decoy", rng.nextBoolean(), "Decoy $decoy"))
                    }
                }
                hrv[start.plusDays(120)] = nan
                add(linkedMapOf("hrv" to hrv, "empty" to emptyMap<LocalDate, Double>()) to
                    Triple(rows, setOf(start.plusDays(140), start.plusDays(141)), emptyMap<JournalCovariate, Map<LocalDate, Double>>()))
            }
        }
        val impact = impactCases.map { (outcomes, rest) ->
            val (rows, fever, cov) = rest
            linkedMapOf(
                "outcomes" to outcomes.mapValues { series(it.value) },
                "rows" to rows.map { listOf(it.date.toString(), it.canonical, it.answeredYes, it.displayName) },
                "fever" to fever.sorted(), "seed" to 42L, "iterations" to 2000, "fdrQ" to 0.10, "threshold" to 0.35,
                "covariates" to cov.mapKeys { it.key.name }.mapValues { series(it.value) },
                "result" to JournalImpactEngine.evaluate(outcomes, rows, fever, covariates = cov).map(::impactRowJson),
                "observations" to outcomes.keys.sorted().flatMap { name ->
                    rows.map { it.canonical }.distinct().sorted().take(3).flatMap { canonical ->
                        (0..2).map { lag ->
                            val o = JournalImpactEngine.extractObservations(outcomes.getValue(name), rows, canonical, name, lag, fever)
                            val (on, off) = o.observations.partition { it.answeredYes }
                            val nw = JournalImpactEngine.neweyWestStudentT(on.map { it.behaviorDate to it.residualValue },
                                off.map { it.behaviorDate to it.residualValue })
                            linkedMapOf("outcome" to name, "canonical" to canonical, "lag" to lag, "displayName" to o.displayName,
                                "nYes" to o.nYes, "nNo" to o.nNo, "meanYesResidual" to o.meanYesResidual, "meanNoResidual" to o.meanNoResidual,
                                "effectDelta" to o.effectDelta, "feverExcludedDates" to o.feverExcludedDates.sorted(),
                                "points" to o.observations.map { listOf(it.behaviorDate.toString(), it.outcomeDate.toString(), it.answeredYes, it.rawValue, it.residualValue) },
                                "neweyWestT" to nw.first, "neweyWestP" to nw.second)
                        }
                    }
                },
            )
        }

        return doc(linkedMapOf(
            "generator" to "com.noop.biohack FalseDiscoveryRate / BlockBootstrapStats / JournalCovariateBalance / JournalImpactEngine / " +
                "Nof1ProtocolEngine / BiomarkerVault (StatsGoldenFixtureTest)",
            "fdr" to fdr, "bootstrap" to bootstrap, "detrend" to detrend, "estimate" to estimate, "balance" to balance, "impact" to impact,
            "nof1" to nof1Cases(), "promote" to promoteCases(), "nof1Ids" to idCases(), "vault" to vaultCases(),
        ))
    }

    // ---- N-of-1 --------------------------------------------------------------------------------------------------------

    private fun nof1Cases(): List<Map<String, Any?>> {
        val start = LocalDate.of(2026, 3, 1)
        data class Scenario(
            val name: String, val metric: PrimaryMetric, val direction: EffectDirection, val effect: Double, val adherence: Double,
            val baselineConf: List<Set<ConfounderType>>, val activeConf: List<Set<ConfounderType>>, val history: Int, val seed: Long,
            val crossover: Int = 1, val maxOverlap: Double = 25.0, val activeDays: Int = 14,
        )
        val scenarios = listOf(
            Scenario("confirmed", PrimaryMetric.HRV_MS, EffectDirection.INCREASE, 9.0, 1.0, emptyList(), emptyList(), 60, 42L),
            Scenario("negative", PrimaryMetric.HRV_MS, EffectDirection.INCREASE, -6.0, 1.0, emptyList(), emptyList(), 60, 7L, crossover = 2),
            Scenario("rhr_decrease", PrimaryMetric.RHR_BPM, EffectDirection.DECREASE, -4.0, 0.95, emptyList(),
                listOf(setOf(ConfounderType.ALCOHOL)), 45, 42L),
            Scenario("inconclusive", PrimaryMetric.DEEP_SLEEP_MIN, EffectDirection.INCREASE, 2.0, 1.0, emptyList(), emptyList(), 0, 3L),
            Scenario("confounded_baseline", PrimaryMetric.RECOVERY_PCT, EffectDirection.INCREASE, 5.0, 1.0,
                List(5) { setOf(ConfounderType.FEVER) }, emptyList(), 30, 42L),
            Scenario("confounded_active", PrimaryMetric.HRV_MS, EffectDirection.INCREASE, 5.0, 1.0, emptyList(),
                List(6) { setOf(if (it % 2 == 0) ConfounderType.TRAVEL else ConfounderType.LATE_MEAL) }, 30, 42L),
            Scenario("low_adherence", PrimaryMetric.HRV_MS, EffectDirection.INCREASE, 5.0, 0.5, emptyList(), emptyList(), 30, 42L),
            Scenario("fever_mixed", PrimaryMetric.HRV_MS, EffectDirection.DECREASE, -7.0, 0.86,
                listOf(setOf(ConfounderType.FEVER, ConfounderType.ILLNESS)), listOf(setOf(ConfounderType.EXTREME_STRAIN)), 40, 11L,
                maxOverlap = 50.0),
            Scenario("too_short_history", PrimaryMetric.HRV_MS, EffectDirection.INCREASE, 4.0, 1.0, emptyList(), emptyList(), 0, 42L,
                activeDays = 3),
        )
        return scenarios.mapIndexed { si, sc ->
            val rng = Random(1000L + si)
            fun value(day: Int, on: Boolean) = 60.0 + 0.03 * day + (rng.nextDouble() - 0.5) * 4.0 + if (on) sc.effect else 0.0
            val history = List(sc.history) { DatedMetric(start.minusDays((sc.history - it).toLong()).toString(), value(it - sc.history, false)) }
            val baseline = List(14) { d ->
                DailyTrialObservation(start.plusDays(d.toLong()).toString(), value(d, false), false, sc.baselineConf.getOrElse(d) { emptySet() })
            }
            val active = List(sc.activeDays) { d ->
                DailyTrialObservation(start.plusDays(14L + d).toString(), value(14 + d, true), d < sc.activeDays * sc.adherence,
                    sc.activeConf.getOrElse(d) { emptySet() })
            }
            val washout = List(8) { d ->
                DailyTrialObservation(start.plusDays(14L + sc.activeDays + d).toString(), value(28 + d, false), if (d == 0) true else false)
            }
            var t = Nof1ProtocolEngine.createFrozenTrial("T-${101 + si}", "H-${101 + si}", "Test ${sc.name}", "H0", "Compound ${sc.name}",
                100.0 + si, "Pre-bed", sc.metric, sc.direction, 14, sc.activeDays.coerceAtLeast(3), 7, 80.0, sc.maxOverlap,
                1_760_000_000L + si, "", sc.crossover)
            var now = 1_760_000_000L + si * 1000
            t = Nof1ProtocolEngine.beginBaselineGate(t, now)
            baseline.forEach { t = Nof1ProtocolEngine.recordObservation(t, it) }
            t = Nof1ProtocolEngine.recordObservation(t, baseline[3].copy(metricValue = baseline[3].metricValue + 1.0))
            t = Nof1ProtocolEngine.startActiveStack(t, ++now)
            active.reversed().forEach { t = Nof1ProtocolEngine.recordObservation(t, it) }
            t = Nof1ProtocolEngine.beginWashout(t, ++now)
            washout.forEach { t = Nof1ProtocolEngine.recordObservation(t, it) }
            t = Nof1ProtocolEngine.enterVerdictAudit(t, ++now)
            t = Nof1ProtocolEngine.finalizeVerdict(t, "E-${101 + si}", history, ++now, seed = sc.seed)
            linkedMapOf(
                "name" to sc.name, "metric" to sc.metric, "direction" to sc.direction, "crossoverBlocks" to sc.crossover,
                "maxConfounderOverlapPct" to sc.maxOverlap, "activeDaysRequired" to sc.activeDays.coerceAtLeast(3), "seed" to sc.seed,
                "history" to history.map { it.date to it.value }, "baseline" to baseline.map(::obsJson),
                "baselineFix" to obsJson(baseline[3].copy(metricValue = baseline[3].metricValue + 1.0)),
                "active" to active.map(::obsJson), "washout" to washout.map(::obsJson), "trial" to trialJson(t),
            )
        }
    }

    private fun promoteCases(): List<Map<String, Any?>> {
        val base = JournalImpactRow("magnesium", "Magnesium", "HRV (ms)", 16, 18, 1, 5.4, 2.1, 8.7, true, true, 1,
            JournalImpactStatus.Ranked)
        val inputs = listOf(
            base,
            base.copy(canonical = "late_meal", displayName = "  ", outcome = "Resting HR", lagDays = 0, effectDelta = -2.25),
            base.copy(outcome = " Deep Sleep ", effectDelta = -0.04, fdrSignificant = false),
            base.copy(outcome = "Charge %", effectDelta = 0.05),
            base.copy(outcome = "Sleep (min)"),
            base.copy(nYes = 9),
            base.copy(effectDelta = null, status = JournalImpactStatus.Building(6, 12)),
            base.copy(effectDelta = Double.NaN),
        )
        return inputs.flatMap { row ->
            listOf(null to true, "  2h before bed " to false).map { (timing, open) ->
                val result = runCatching {
                    Nof1ProtocolEngine.promoteFromJournalImpact(row, "T-301", "H-301", 1_760_000_000L, timingRule = timing, openBaselineGate = open)
                }
                linkedMapOf(
                    "row" to impactRowJson(row), "timingRule" to timing, "openBaselineGate" to open,
                    "error" to result.exceptionOrNull()?.message, "trial" to result.getOrNull()?.let(::trialJson),
                )
            }
        }
    }

    private fun idCases(): Map<String, Any?> {
        fun trial(tid: String, hid: String) = Nof1ProtocolEngine.createFrozenTrial(tid, hid, "s", "c", "x", 1.0, "r",
            PrimaryMetric.HRV_MS, EffectDirection.INCREASE, frozenAtEpochSec = 1L)
        val trials = listOf(trial("T-104", "H-9"), trial(" T-230 ", "H-x"), trial("T--5", "H-+120"), trial("T-2147483648", "H-007"))
        return linkedMapOf(
            "trialIds" to trials.map { listOf(it.protocol.trialId, it.protocol.hypothesisId) },
            "next" to listOf(
                Nof1ProtocolEngine.nextMonotonicIdNumber(trials.take(1), emptyList()),
                Nof1ProtocolEngine.nextMonotonicIdNumber(trials, emptyList()),
                Nof1ProtocolEngine.nextMonotonicIdNumber(emptyList(), emptyList()),
                Nof1ProtocolEngine.nextMonotonicIdNumber(emptyList(), emptyList(), floor = 5),
            ),
            "outcomes" to listOf("HRV (ms)", "Resting HR", "RHR", "Deep Sleep", "Recovery %", "Charge", "Sleep (min)", "Unknown", "  hRv  ", "")
                .map { listOf(it, Nof1ProtocolEngine.primaryMetricForJournalOutcome(it)) },
        )
    }

    // ---- Biomarker vault -----------------------------------------------------------------------------------------------

    private fun readingJson(r: BiomarkerReading) = listOf(r.markerKey, r.displayName, r.value, r.unit, r.date, r.labName, r.qualifier)

    private fun panelJson(p: BiomarkerPanel) = linkedMapOf("panelId" to p.panelId, "date" to p.date, "labName" to p.labName,
        "readings" to p.readings.map(::readingJson))

    private fun vaultCases(): Map<String, Any?> {
        val keys = listOf("crp", "hs-CRP", "custom_apob", "CUSTOM_free_testosterone", "custom_omega_3_index", "custom_am_cortisol", "bp_systolic",
            "custom_xyz", "Fasting Insulin", "LYMPH %", "%Neut", "a%b", "  __weird--Name__ ", "Vitamin D", "25-OH Vitamin D", "omega3", "ApoB",
            "", "   ", "naïve marker", "Ω-3 µg", "日本")
        val units = listOf("  MG/dL ", "µg/dL", "μg/dL", "ug/dL", "   ", "mg  /\tdL", "mmol/L", "%", "IU/L", "Ω")
        val csvs = listOf(
            """
            date,marker,value,unit,lab
            2026-11-01,ApoB,NaN,mg/dL,Lab X
            2026-11-01,hs-CRP,Infinity,mg/L,Lab X
            2026-11-01,Ferritin,-Infinity,ng/mL,Lab X
            2026-11-01,Vitamin D,1e999,ng/mL,Lab X
            2026-11-01,HbA1c,5.1f,%,Lab X
            2026-11-01,Omega-3 Index,9.2,%,Lab X
            """.trimIndent(),
            "# comment\r\nDrawn Date,Analyte,Result,Units,Provider\r\n2026-05-02,\"Ferritin, serum\",\"1,234.5\",ng/mL,\"Lab \"\"A\"\"\"\n" +
                "2026-01-01,Vitamin D,<20,ng/mL,\n2026-01-01,Free T,>= 300,pg/mL,Lab B\r2026-01-01,LDL %,  2.5  ,%\n2026-01-01,,3,x,y\n" +
                "2026-01-01,Cortisol,12,ug/dL,Lab B,extra\n2026-03-03,HbA1c,5.4,%",
            "marker,value\nApoB,90",
            "date,test,value\n2026-02-02,crp,0.8\n2026-02-01,hs crp,1.4\n2026-02-02,apob,72\n",
        )
        val primary = listOf(
            BiomarkerPanel("p_new", "2026-10-20", "Biohack Lab", listOf(BiomarkerReading("vitamin_d", "Vitamin D", 64.0, "ng/mL", "2026-10-20", "Biohack Lab"))),
            BiomarkerPanel("p_old", "2026-05-12", "Biohack Lab", listOf(BiomarkerReading("vitamin_d", "Vitamin D", 38.0, "ng/mL", "2026-05-12", "Biohack Lab"),
                BiomarkerReading("", "Fasting Insulin", 4.2, " uIU/mL ", " 2026-05-12 ", ""), BiomarkerReading("hs_crp", "hs-CRP", Double.NaN, "mg/L", "2026-05-12"))),
            BiomarkerPanel("p_mid", "2026-08-01", "", listOf(BiomarkerReading("crp", "C-reactive protein (CRP)", 0.5, "mg/L", "2026-08-01"),
                BiomarkerReading("custom_fasting_insulin", "", 0.0, "uIU/mL", "2026-08-01"))),
        )
        val secondary = listOf(
            BiomarkerPanel("c_new", "2026-10-20", "Lab Book CSV", listOf(BiomarkerReading("vitamin_d", "Vitamin D", 160.0, "nmol/L", "2026-10-20", "Lab Book CSV"),
                BiomarkerReading("ldl", "LDL cholesterol", 2.1, "mmol/L", "2026-10-20", "Lab Book CSV"))),
            BiomarkerPanel("c_dup", "2026-08-01", "Lab Book", listOf(BiomarkerReading("hs_crp", "hs-CRP", 0.7, "MG/L", "2026-08-01"),
                BiomarkerReading("fasting_insulin", "Fasting Insulin", 9.0, "uIU/mL", "2026-08-01"), BiomarkerReading("ldl", "LDL", 2.0, "mmol/L", "", "Lab Book"))),
            BiomarkerPanel("c_unit", "2026-05-12", "Aardvark", listOf(BiomarkerReading("vitamin_d", "Vitamin D", 95.0, "nmol/L", "2026-05-12", "Aardvark"))),
        )
        val merged = BiomarkerVault.mergePanelsUnitSafe(primary, secondary)
        val parsed = csvs.map(BiomarkerVault::parseCsv)
        return linkedMapOf(
            "keys" to keys.map { listOf(it, BiomarkerVault.canonicalMarkerKey(it), BiomarkerVault.specFor(it)?.key,
                BiomarkerVault.normalizedMarkerIdentity(it)) },
            "units" to units.map { listOf(it, BiomarkerVault.canonicalUnitToken(it), BiomarkerVault.areUnitsCompatible(it, "mg/dL"),
                BiomarkerVault.areUnitsCompatible(it, "ug/dl")) },
            "classify" to listOf("apob" to 75.0, "apob" to 80.0, "apob" to 131.0, "crp" to 2.0, "vitamin_d" to -1.0, "unknown" to 5.0,
                "Ferritin" to 70.0, "hba1c" to Double.NaN).map { (k, v) -> listOf(k, v, BiomarkerVault.classify(k, v)) },
            "format" to listOf(ReferenceRange(0.0, 130.0) to "mg/dL", ReferenceRange(null, 5.6) to "%", ReferenceRange(6.25, null) to "ug/dL",
                ReferenceRange() to "x", ReferenceRange(4.05, 1e19) to "u", ReferenceRange(-0.5, 0.15) to "v")
                .map { (r, u) -> listOf(r.min, r.max, u, r.format(u)) },
            "dedup" to (primary + secondary).flatMap { it.readings }.map { listOf(readingJson(it), BiomarkerVault.readingDedupKey(it)) },
            "csv" to csvs.zip(parsed).map { (text, panels) ->
                linkedMapOf("text" to text, "panels" to panels.map(::panelJson),
                    "deltas" to BiomarkerVault.computeLongitudinalDeltas(panels).map(::deltaJson))
            },
            "merge" to linkedMapOf("primary" to primary.map(::panelJson), "secondary" to secondary.map(::panelJson),
                "merged" to merged.map(::panelJson), "remerged" to BiomarkerVault.mergePanelsUnitSafe(merged, secondary).map(::panelJson),
                "deltas" to BiomarkerVault.computeLongitudinalDeltas(merged).map(::deltaJson)),
        )
    }

    private fun deltaJson(d: BiomarkerLongitudinalDelta) = linkedMapOf(
        "markerKey" to d.markerKey, "displayName" to d.displayName, "unit" to d.unit, "latestDate" to d.latestDate,
        "latestValue" to d.latestValue, "latestBand" to d.latestBand, "previousDate" to d.previousDate, "previousValue" to d.previousValue,
        "absoluteDelta" to d.absoluteDelta, "percentDelta" to d.percentDelta, "specKey" to d.spec?.key,
    )
}
