package com.noop.ui.today

import com.noop.ui.glossary.GooseDataSourceKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/** The Kotlin half of the merge contract; `SourceMergePolicyTests.swift` asserts the same rules and fixture digest. */
class GooseSourceMergeTest {
    private val day = "2026-03-10"

    private fun sample(
        metric: GooseMetricKind,
        value: Double,
        source: GooseMetricSourceKind,
        day: String = this.day,
        method: HrvMethod? = if (metric == GooseMetricKind.HRV) HrvMethod.RMSSD else null,
        at: Long = 1_773_100_800L,
        device: String? = null,
        unit: GooseMetricUnit = metric.unit,
    ) = MetricSample(day, metric, value, MetricProvenance(source, device, unit, method, at))

    private fun plusDays(iso: String, days: Int): String = LocalDate.parse(iso).plusDays(days.toLong()).toString()

    // Precedence

    @Test
    fun sourcePrecedencePerMetric() {
        val order = listOf(
            GooseMetricSourceKind.PRIMARY_STRAP, GooseMetricSourceKind.WHOOP_ARCHIVE, GooseMetricSourceKind.APPLE_HEALTH,
            GooseMetricSourceKind.CSV_IMPORT,
        )
        for (metric in GooseMetricKind.entries) {
            for (drop in order.indices) {
                val present = order.drop(drop)
                val samples = present.mapIndexed { offset, source -> sample(metric, 10.0 + offset, source) }
                val result = SourceMergePolicy.merge(samples.reversed())
                assertEquals("$metric", 1, result.merged.size)
                assertEquals("$metric", present[0], result.merged[0].provenance.source)
                assertEquals("$metric", 10.0, result.merged[0].value, 0.0)
                assertEquals(present.size, result.merged[0].candidateCount)
            }
        }
        assertEquals(listOf(0, 1, 2, 2, 3), GooseMetricSourceKind.entries.map { it.precedenceTier })
        assertEquals(
            listOf(
                GooseDataSourceKind.PRIMARY_STRAP, GooseDataSourceKind.IMPORTED_HISTORY, GooseDataSourceKind.HEALTH_CONNECT,
                GooseDataSourceKind.HEALTH_CONNECT, GooseDataSourceKind.IMPORTED_HISTORY,
            ),
            GooseMetricSourceKind.entries.map { it.displayKind },
        )
    }

    @Test
    fun precedenceIsPerDayAndPerMetric() {
        val result = SourceMergePolicy.merge(
            listOf(
                sample(GooseMetricKind.RESTING_HR, 52.0, GooseMetricSourceKind.PRIMARY_STRAP),
                sample(GooseMetricKind.RESTING_HR, 55.0, GooseMetricSourceKind.APPLE_HEALTH),
                sample(GooseMetricKind.SPO2, 96.0, GooseMetricSourceKind.APPLE_HEALTH),
                sample(GooseMetricKind.RESTING_HR, 57.0, GooseMetricSourceKind.APPLE_HEALTH, day = "2026-03-11"),
                sample(GooseMetricKind.SLEEP, 431.0, GooseMetricSourceKind.CSV_IMPORT, day = "2026-03-11"),
            ),
        )
        assertEquals(GooseMetricSourceKind.PRIMARY_STRAP, result.headline(day, GooseMetricKind.RESTING_HR)?.provenance?.source)
        assertEquals(GooseMetricSourceKind.APPLE_HEALTH, result.headline(day, GooseMetricKind.SPO2)?.provenance?.source)
        assertEquals(57.0, result.headline("2026-03-11", GooseMetricKind.RESTING_HR)?.value)
        assertEquals(GooseMetricSourceKind.CSV_IMPORT, result.headline("2026-03-11", GooseMetricKind.SLEEP)?.provenance?.source)
        assertNull(result.headline("2026-03-11", GooseMetricKind.SPO2))
        assertNull(result.headline("2026-03-12", GooseMetricKind.RESTING_HR))
        assertEquals(listOf(day, day, "2026-03-11", "2026-03-11"), result.merged.map { it.dayIso })
        assertEquals(
            listOf(GooseMetricKind.RESTING_HR, GooseMetricKind.SPO2, GooseMetricKind.SLEEP, GooseMetricKind.RESTING_HR),
            result.merged.map { it.metric },
        )
    }

    @Test
    fun theSameTierTakesTheLaterMeasurementThenAFixedOrder() {
        val spo2 = GooseMetricKind.SPO2
        val earlier = sample(spo2, 95.0, GooseMetricSourceKind.APPLE_HEALTH, at = 100)
        val later = sample(spo2, 97.0, GooseMetricSourceKind.HEALTH_CONNECT, at = 200)
        assertEquals(97.0, SourceMergePolicy.merge(listOf(earlier, later)).merged[0].value, 0.0)
        assertEquals(97.0, SourceMergePolicy.merge(listOf(later, earlier)).merged[0].value, 0.0)
        val apple = sample(spo2, 95.0, GooseMetricSourceKind.APPLE_HEALTH, at = 100)
        val connect = sample(spo2, 97.0, GooseMetricSourceKind.HEALTH_CONNECT, at = 100)
        assertEquals(GooseMetricSourceKind.APPLE_HEALTH, SourceMergePolicy.merge(listOf(connect, apple)).merged[0].provenance.source)
        val a = sample(spo2, 95.0, GooseMetricSourceKind.APPLE_HEALTH, at = 100, device = "watch-a")
        val b = sample(spo2, 97.0, GooseMetricSourceKind.APPLE_HEALTH, at = 100, device = "watch-b")
        val none = sample(spo2, 93.0, GooseMetricSourceKind.APPLE_HEALTH, at = 100)
        assertEquals("watch-a", SourceMergePolicy.merge(listOf(b, a)).merged[0].provenance.deviceId)
        assertNull(SourceMergePolicy.merge(listOf(b, none, a)).merged[0].provenance.deviceId)
        val low = sample(spo2, 94.0, GooseMetricSourceKind.APPLE_HEALTH, at = 100, device = "watch-a")
        assertEquals(94.0, SourceMergePolicy.merge(listOf(a, low, b, a)).merged[0].value, 0.0)
        assertEquals(94.0, SourceMergePolicy.merge(listOf(low, a, b)).merged[0].value, 0.0)
    }

    // RMSSD and SDNN stay apart

    /** Negative control: Apple Health SDNN beside strap RMSSD neither replaces it nor reaches the RMSSD baseline. */
    @Test
    fun appleSdnnNeverOverwritesStrapRmssd() {
        val hrv = GooseMetricKind.HRV
        val strap = sample(hrv, 62.0, GooseMetricSourceKind.PRIMARY_STRAP, at = 1_000, device = "strap-1")
        val apple = sample(hrv, 41.0, GooseMetricSourceKind.APPLE_HEALTH, method = HrvMethod.SDNN, at = 9_000, device = "watch-1")
        for (samples in listOf(listOf(strap, apple), listOf(apple, strap), listOf(apple, strap, apple, apple))) {
            val result = SourceMergePolicy.merge(samples)
            assertEquals(2, result.merged.size)
            val headline = checkNotNull(result.headline(day, hrv))
            assertEquals(62.0, headline.value, 0.0)
            assertEquals(strap.provenance, headline.provenance)
            assertEquals(HrvMethod.RMSSD, headline.provenance.method)
            assertEquals("the RMSSD pool holds the strap value alone", listOf(headline), result.baselinePool(hrv))
            assertEquals(1, result.isolated.size)
            assertEquals(41.0, result.isolated[0].value, 0.0)
            assertEquals("the SDNN value keeps its own provenance", apple.provenance, result.isolated[0].provenance)
            assertFalse(result.isolated[0].isHeadline)
            assertFalse(result.isolated[0].isBaselineEligible)
            assertTrue(result.rejected.isEmpty())
        }
        assertFalse(SourceMergePolicy.compete(strap, apple))
        assertTrue(SourceMergePolicy.compete(strap, sample(hrv, 60.0, GooseMetricSourceKind.WHOOP_ARCHIVE)))
    }

    @Test
    fun sdnnNeverDisplacesAnyRmssdWhateverTheSource() {
        val csv = sample(GooseMetricKind.HRV, 58.0, GooseMetricSourceKind.CSV_IMPORT)
        val apple = sample(GooseMetricKind.HRV, 44.0, GooseMetricSourceKind.APPLE_HEALTH, method = HrvMethod.SDNN, at = 2_000_000_000L)
        val result = SourceMergePolicy.merge(listOf(apple, csv))
        assertEquals(58.0, result.headline(day, GooseMetricKind.HRV)?.value)
        assertEquals(listOf(58.0), result.baselinePool(GooseMetricKind.HRV).map { it.value })
    }

    @Test
    fun anSdnnOnlyDayHasNoHrvAndKeepsTheSdnnUnderItsOwnName() {
        val result = SourceMergePolicy.merge(
            listOf(
                sample(GooseMetricKind.HRV, 44.0, GooseMetricSourceKind.APPLE_HEALTH, method = HrvMethod.SDNN),
                sample(GooseMetricKind.HRV, 47.0, GooseMetricSourceKind.CSV_IMPORT, method = HrvMethod.SDNN),
            ),
        )
        assertNull(result.headline(day, GooseMetricKind.HRV))
        assertTrue(result.baselinePool(GooseMetricKind.HRV).isEmpty())
        val sdnn = result.isolated.single()
        assertEquals(44.0, sdnn.value, 0.0)
        assertEquals(HrvMethod.SDNN, sdnn.provenance.method)
        assertEquals(2, sdnn.candidateCount)
    }

    /** Negative control: pooling every HRV value, as a method-blind merge would, changes the baseline mean. */
    @Test
    fun aMethodBlindPoolWouldShiftTheBaseline() {
        val samples = ArrayList<MetricSample>()
        for (index in 0 until 14) {
            val iso = plusDays(day, index)
            samples += sample(GooseMetricKind.HRV, 60.0 + index % 3, GooseMetricSourceKind.PRIMARY_STRAP, day = iso)
            samples += sample(GooseMetricKind.HRV, 38.0 + index % 5, GooseMetricSourceKind.APPLE_HEALTH, day = iso, method = HrvMethod.SDNN)
        }
        val result = SourceMergePolicy.merge(samples)
        val pool = result.baselinePool(GooseMetricKind.HRV)
        assertEquals(14, pool.size)
        assertTrue(pool.all { it.provenance.method == HrvMethod.RMSSD && it.provenance.source == GooseMetricSourceKind.PRIMARY_STRAP })
        val blind = result.merged.filter { it.metric == GooseMetricKind.HRV }.map { it.value }
        assertEquals(28, blind.size)
        assertTrue(pool.sumOf { it.value } / 14 - blind.sum() / 28 > 9)
    }

    // No double counting, no order dependence

    @Test
    fun severalSourcesOnOneDayCountOnce() {
        val samples = ArrayList<MetricSample>()
        for (index in 0 until 30) {
            val iso = plusDays(day, index)
            GooseMetricSourceKind.entries.forEachIndexed { offset, source ->
                samples += sample(GooseMetricKind.SLEEP, 420.0 + offset, source, day = iso)
                samples += sample(GooseMetricKind.STRAIN, 9.0 + offset, source, day = iso)
            }
        }
        val result = SourceMergePolicy.merge(samples)
        val sleep = result.merged.filter { it.metric == GooseMetricKind.SLEEP }
        assertEquals(30, sleep.size)
        assertEquals("five feeds, one night of sleep per day", 30 * 420.0, sleep.sumOf { it.value }, 0.0)
        assertTrue(result.merged.all { it.candidateCount == 5 && it.provenance.source == GooseMetricSourceKind.PRIMARY_STRAP })
        assertEquals(60, result.merged.size)
    }

    @Test
    fun shuffledAndReversedInputsMergeToTheSameBytes() {
        val samples = MergeFixture.mixed(60)
        val expected = SourceMergePolicy.merge(samples)
        val bytes = MergeFixture.canonical(expected)
        assertTrue(expected.rejected.isNotEmpty())
        assertTrue(expected.isolated.isNotEmpty())
        assertTrue(expected.merged.any { it.candidateCount > 1 })
        assertEquals(bytes, MergeFixture.canonical(SourceMergePolicy.merge(samples.reversed())))
        val rng = MergeFixture.Lcg(7)
        repeat(40) { round ->
            val shuffled = samples.toMutableList()
            for (index in shuffled.size - 1 downTo 1) {
                val other = rng.next(index + 1)
                val held = shuffled[index]
                shuffled[index] = shuffled[other]
                shuffled[other] = held
            }
            val result = SourceMergePolicy.merge(shuffled)
            assertEquals("round $round", expected.merged, result.merged)
            assertEquals("round $round", bytes, MergeFixture.canonical(result))
        }
    }

    /** Negative control: on the same fixture a last-write-wins merge does depend on order, so the test above can fail. */
    @Test
    fun aLastWriteWinsMergeIsOrderDependentOnTheSameFixture() {
        fun lastWrite(samples: List<MetricSample>): Map<String, Double> {
            val out = HashMap<String, Double>()
            for (s in samples) if (s.value.isFinite()) out["${s.dayIso}|${s.metric.name}"] = s.value
            return out
        }
        val samples = MergeFixture.mixed(60)
        assertNotEquals(lastWrite(samples), lastWrite(samples.reversed()))
    }

    @Test
    fun fixtureDigestMatchesIos() {
        val result = SourceMergePolicy.merge(MergeFixture.mixed(60))
        assertEquals(MergeFixture.MERGED_COUNT, result.merged.size)
        assertEquals(MergeFixture.REJECTED_COUNT, result.rejected.size)
        assertEquals(MergeFixture.DIGEST, MergeFixture.fnv1a64(MergeFixture.canonical(result)))
    }

    // Refusals

    @Test
    fun invalidSamplesAreRefusedWithTheirProvenance() {
        val rhr = GooseMetricKind.RESTING_HR
        val strap = GooseMetricSourceKind.PRIMARY_STRAP
        val good = sample(rhr, 52.0, GooseMetricSourceKind.CSV_IMPORT)
        val bad = listOf(
            sample(rhr, 40.0, strap, day = "2026-02-30") to SourceMergeRejection.INVALID_DAY,
            sample(rhr, 40.0, strap, day = "2026-3-10") to SourceMergeRejection.INVALID_DAY,
            sample(rhr, 40.0, strap, day = "10/03/2026") to SourceMergeRejection.INVALID_DAY,
            sample(rhr, Double.NaN, strap) to SourceMergeRejection.NON_FINITE,
            sample(rhr, Double.POSITIVE_INFINITY, strap) to SourceMergeRejection.NON_FINITE,
            sample(GooseMetricKind.SKIN_TEMP_DEV, 97.9, strap, unit = GooseMetricUnit.PERCENT) to SourceMergeRejection.UNIT_MISMATCH,
            sample(GooseMetricKind.HRV, 40.0, strap, method = null, at = 0) to SourceMergeRejection.METHOD_MISSING,
            sample(rhr, 40.0, strap, method = HrvMethod.SDNN) to SourceMergeRejection.METHOD_NOT_APPLICABLE,
        )
        val result = SourceMergePolicy.merge(bad.map { it.first } + good)
        assertEquals(1, result.merged.size)
        assertEquals(
            "a refused strap sample never outranks a valid import",
            GooseMetricSourceKind.CSV_IMPORT, result.merged[0].provenance.source,
        )
        assertEquals(bad.size, result.rejected.size)
        for ((sample, reason) in bad) {
            assertTrue("$reason", result.rejected.any { MergeFixture.sameBits(it.sample, sample) && it.reason == reason })
        }
        val reversed = SourceMergePolicy.merge((listOf(good) + bad.map { it.first }).reversed())
        assertEquals(MergeFixture.canonical(result), MergeFixture.canonical(reversed))
        assertTrue(SourceMergePolicy.merge(emptyList()).merged.isEmpty())
    }

    @Test
    fun calendarDays() {
        assertEquals(20_240_229L, SourceMergePolicy.dayNumber("2024-02-29"))
        assertNull(SourceMergePolicy.dayNumber("2026-02-29"))
        assertNull(SourceMergePolicy.dayNumber("1900-02-29"))
        assertEquals(20_000_229L, SourceMergePolicy.dayNumber("2000-02-29"))
        assertNull(SourceMergePolicy.dayNumber("2026-04-31"))
        assertNull(SourceMergePolicy.dayNumber("2026-13-01"))
        assertNull(SourceMergePolicy.dayNumber("2026-00-10"))
        assertNull(SourceMergePolicy.dayNumber("2026-03-1０"))
        assertNull(SourceMergePolicy.dayNumber(""))
    }
}

/** The multi-source fixtures `SourceMergePolicyTests.swift` builds draw for draw. */
internal object MergeFixture {
    const val MERGED_COUNT = 529
    const val REJECTED_COUNT = 12
    const val DIGEST = "e4b372381175251"

    private val START: LocalDate = LocalDate.of(2026, 1, 1)
    private const val START_EPOCH_SEC = 1_767_225_600L
    private val DEVICES = listOf(null, "strap-a", "strap-b", "watch-é")

    /** The 64-bit LCG (Knuth's MMIX constants) of the Swift test, on wrapping `Long` arithmetic. */
    class Lcg(private var state: Long) {
        fun next(bound: Int): Int {
            state = state * 6_364_136_223_846_793_005L + 1_442_695_040_888_963_407L
            return ((state ushr 33) % bound).toInt()
        }
    }

    /** Gaps, duplicates, both HRV methods from the health stores and imports, and a few samples the merge must refuse. */
    fun mixed(days: Int): List<MetricSample> {
        val rng = Lcg(20_261_215L)
        val out = ArrayList<MetricSample>()
        for (index in 0 until days) {
            val iso = START.plusDays(index.toLong()).toString()
            GooseMetricKind.entries.forEachIndexed { metricIndex, metric ->
                for (source in GooseMetricSourceKind.entries) {
                    if (rng.next(4) == 0) continue
                    var method: HrvMethod? = null
                    if (metric == GooseMetricKind.HRV) {
                        val sdnn = source == GooseMetricSourceKind.APPLE_HEALTH || (source == GooseMetricSourceKind.CSV_IMPORT && rng.next(2) == 0)
                        method = if (sdnn) HrvMethod.SDNN else HrvMethod.RMSSD
                    }
                    val value = (10 * (metricIndex + 1)).toDouble() + rng.next(1000).toDouble() / 8
                    val at = START_EPOCH_SEC + index * 86_400L + rng.next(86_400)
                    val provenance = MetricProvenance(source, DEVICES[rng.next(4)], metric.unit, method, at)
                    out += MetricSample(iso, metric, value, provenance)
                    if (rng.next(10) == 0) out += MetricSample(iso, metric, value + 1, provenance.copy(measuredAtEpochSec = at + 60))
                }
            }
            if (index % 17 == 3) {
                val strap = MetricProvenance(GooseMetricSourceKind.PRIMARY_STRAP, null, GooseMetricUnit.MILLISECONDS, null, START_EPOCH_SEC)
                out += MetricSample(iso, GooseMetricKind.HRV, 55.0, strap)
                out += MetricSample(iso, GooseMetricKind.SPO2, Double.NaN, strap.copy(unit = GooseMetricUnit.PERCENT))
                out += MetricSample(iso, GooseMetricKind.RESTING_HR, 48.0, strap)
            }
        }
        return out
    }

    /** Every source reporting every metric every day: `days * 40` samples in `days * 9` slots. */
    fun dense(days: Int): List<MetricSample> {
        val out = ArrayList<MetricSample>(days * 40)
        for (index in 0 until days) {
            val iso = START.plusDays(index.toLong()).toString()
            GooseMetricKind.entries.forEachIndexed { metricIndex, metric ->
                GooseMetricSourceKind.entries.forEachIndexed { sourceIndex, source ->
                    val method = if (metric != GooseMetricKind.HRV) null else if (source.precedenceTier == 2) HrvMethod.SDNN else HrvMethod.RMSSD
                    out += MetricSample(
                        iso, metric, (10 * metricIndex + sourceIndex).toDouble() + 0.5,
                        MetricProvenance(source, "device-$sourceIndex", metric.unit, method, START_EPOCH_SEC + index * 86_400L),
                    )
                }
            }
        }
        return out
    }

    /** Field-for-field equality with the value compared by bits, so a NaN sample equals itself. */
    fun sameBits(a: MetricSample, b: MetricSample): Boolean =
        a.dayIso == b.dayIso && a.metric == b.metric && a.provenance == b.provenance && a.value.toRawBits() == b.value.toRawBits()

    private fun line(dayIso: String, metric: GooseMetricKind, value: Double, p: MetricProvenance): String =
        "$dayIso|${metric.name}|${java.lang.Long.toHexString(value.toRawBits())}|${p.source.name}|${p.deviceId ?: "-"}|" +
            "${p.unit.name}|${p.method?.name ?: "-"}|${p.measuredAtEpochSec}"

    /** One line per merged value, then one per refusal: the bytes two platforms must agree on. */
    fun canonical(result: SourceMergeResult): String = buildString {
        for (m in result.merged) {
            append("M|").append(line(m.dayIso, m.metric, m.value, m.provenance))
            append('|').append(if (m.isHeadline) 1 else 0).append('|').append(m.candidateCount).append('\n')
        }
        for (r in result.rejected) {
            append("R|").append(r.reason.name).append('|')
            append(line(r.sample.dayIso, r.sample.metric, r.sample.value, r.sample.provenance)).append('\n')
        }
    }

    /** FNV-1a over UTF-8. */
    fun fnv1a64(text: String): String {
        var hash = 0xcbf29ce484222325uL.toLong()
        for (byte in text.toByteArray(Charsets.UTF_8)) hash = (hash xor (byte.toLong() and 0xFF)) * 0x100000001b3L
        return java.lang.Long.toHexString(hash)
    }
}
