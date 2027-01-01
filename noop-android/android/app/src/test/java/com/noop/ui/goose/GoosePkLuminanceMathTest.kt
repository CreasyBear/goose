package com.noop.ui.goose

import com.noop.core.CorePk
import com.noop.ui.biohack.createDoseEventForSpec
import com.noop.domain.TimedDatum
import com.noop.ui.designsystem.GooseDarkTokens


import com.noop.ui.daytimeline.GooseDayChartMath
import com.noop.ui.daytimeline.GooseDayOnBoardMath
import com.noop.ui.daytimeline.GooseUnifiedDayProfileMath
import com.noop.ui.biohack.*
import com.noop.ui.designsystem.GooseCompoundColors
import com.noop.biohack.InMemoryBiohackStore
import com.noop.biohack.Pk24hSnapshot
import com.noop.biohack.PkNocturnalSleepRaw
import com.noop.biohack.PkSnapshotLoader
import com.noop.biohack.PkTelemetrySource
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSourceKind
import com.noop.biohack.pk.EthanolSamplePoint
import com.noop.biohack.pk.PkBodyContext
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkCurveResult
import com.noop.biohack.pk.PkSamplePoint
import com.noop.core.CoreRead
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import com.noop.ui.daytimeline.UNIFIED_CROWN_HEIGHT_DP
import com.noop.ui.daytimeline.UNIFIED_LOWER_HEIGHT_DP
import com.noop.ui.daytimeline.UNIFIED_MEAL_STRIP_HEIGHT_DP
import com.noop.ui.daytimeline.UNIFIED_RAIL_ROW_GAP_DP

internal class PkDisplayFixture(
    private val meals: List<Long> = emptyList(),
    sleep: PkNocturnalSleepRaw? = null,
) {
    val day: LocalDate = LocalDate.of(2026, 12, 1)
    val zone = ZoneOffset.UTC
    val store = InMemoryBiohackStore()
    val catalog = CorePk.loadCatalog("""
            slug	name	aliases	psychoactive_class	route	dose_unit	typical_dose	onset_min_min	onset_max_min	comeup_min_min	comeup_max_min	peak_min_min	peak_max_min	offset_min_min	offset_max_min	total_min_min	total_max_min	after_min_min	after_max_min
            modafinil	Modafinil	Provigil	Stimulant	ORAL	mg	100	60	120	0	0	120	240	240	480	600	900	60	720
        """.trimIndent())
    val modafinil = catalog.first { it.id == "modafinil" }
    val loader = PkSnapshotLoader(store, object : PkTelemetrySource {
        override fun readBodyContext() = PkBodyContext(75.0, "male")
        override fun readMealEpochsForDays(dayKeys: List<String>) = meals
        override fun readDailySeries(metric: CoreRead.Metric, fromDayIso: String, toDayIso: String) = emptyMap<String, Double>()
        override fun readNocturnalSleepAndHr(day: LocalDate, zone: ZoneId) = sleep
    }, Dispatchers.Unconfined, catalogProvider = { catalog })

    fun at(hour: Int, minute: Int = 0, offsetDays: Long = 0) = day.plusDays(offsetDays).atTime(hour, minute).toEpochSecond(zone)
    fun dose(spec: PkCompoundSpec, epoch: Long, amount: Double = spec.defaultDose.amount, id: String = spec.id,
             source: DoseSourceKind = DoseSourceKind.MANUAL, unknown: Boolean = false) =
        createDoseEventForSpec(id, spec, DoseQuantity(amount, spec.defaultDose.unit), epoch, doseUnknown = unknown)
            .copy(sourceKind = source).also { store.logDose(it) }

    suspend fun snapshot() = loader.load24hSnapshot(day, zone)
    fun onBoard(snapshot: Pk24hSnapshot, bedtime: Long? = null) = GooseDayOnBoardMath.build(
        snapshot, snapshot.windowStartEpochSec, snapshot.windowEndEpochSec, bedtime, zone,
    )!!

    // Exercise the shared alpha scale at the midpoint of each actual day-clock interval.
    fun lane(snapshot: Pk24hSnapshot): PkLuminanceLaneModel {
        val model = onBoard(snapshot)
        val input = GoosePkLuminanceMath.laneInputsFrom24h(snapshot).single()
        val scale = GoosePkLuminanceMath.resolvePkLaneReferenceScale(
            model.sampleEpochs.maxOf { GoosePkLuminanceMath.samplePkCurveAt(input.curve, it)?.high ?: 0.0 },
            input.doseReference, input.curve,
        )
        val values = model.sampleEpochs.zipWithNext { a, b ->
            val amount = GoosePkLuminanceMath.samplePkCurveAt(input.curve, (a + b) / 2)?.nominal
            GoosePkLuminanceMath.alphaForNormalized((amount ?: 0.0) / scale)
        }
        return PkLuminanceLaneModel(input.compoundId, input.label, values.toFloatArray())
    }
    fun profile(snapshot: Pk24hSnapshot) = GooseUnifiedDayProfileMath.prepare(
        GooseDayChartMath.prepareDayChart(day, zone, listOf(TimedDatum(at(12), 70.0))), snapshot,
    )
}

internal fun locatePkDisplaySources(): File =
    listOf("src", "app/src", "android/app/src", "noop-android/android/app/src")
        .map { File(it, "main/java/com/noop/ui") }.first { it.isDirectory }

class GoosePkLuminanceMathTest {
    @Test fun dayClockHasExactly96IntervalsPerLaneAndAlphasStayInsideDeclaredRange() = runBlocking {
        val f = PkDisplayFixture()
        f.dose(ClinicalCatalog.CAFFEINE, f.at(8))
        val alphas = f.lane(f.snapshot()).alphas
        assertEquals(96, alphas.size)
        assertTrue(alphas.all { it == 0f || it in 0.06f..0.92f })
        assertTrue(alphas.any { it == 0f })
        assertTrue(alphas.any { it > 0f })
        assertTrue(alphas.toSet().size <= 17)
    }

    @Test fun alphaIsZeroBelowPresenceEpsAndMonotonicAbove() {
        val alpha = (0..1000).map { GoosePkLuminanceMath.alphaForNormalized(it / 1000.0) }
        assertTrue(alpha.take(20).all { it == 0f })
        assertTrue(alpha[20] > 0f)
        assertTrue(alpha.zipWithNext().all { (a, b) -> a <= b })
        assertEquals(0.92f, alpha.last(), 1e-6f)
    }

    @Test fun residualCarryoverRendersFaintNotFullBrightness() = runBlocking {
        val carryover = PkDisplayFixture()
        carryover.dose(ClinicalCatalog.CAFFEINE, carryover.at(20, offsetDays = -1), 150.0)
        val sameDay = PkDisplayFixture()
        sameDay.dose(ClinicalCatalog.CAFFEINE, sameDay.at(8), 150.0)
        val dim = carryover.lane(carryover.snapshot()).alphas.max()
        val bright = sameDay.lane(sameDay.snapshot()).alphas.max()
        // The chart covers the logical day (04:00 to 04:00), so less of an evening dose from the day before is left in it.
        assertEquals(0.46133333f, dim, 1e-6f)
        assertTrue("Same-day max alpha $bright", bright > 0.80f)
        val earlier = PkDisplayFixture()
        earlier.dose(ClinicalCatalog.CAFFEINE, earlier.at(13, offsetDays = -1), 150.0)
        val faint = earlier.lane(earlier.snapshot()).alphas.max()
        assertTrue("Earlier carryover max alpha $faint", faint < 0.45f)
    }

    @Test fun zeroDosesAndNonKineticOnlyDaysProduceNoKineticSeries() = runBlocking {
        val f = PkDisplayFixture()
        assertNull(f.profile(f.snapshot()).onBoard)
        f.dose(ClinicalCatalog.MAGNESIUM_GLYCINATE, f.at(8))
        val snapshot = f.snapshot()
        assertTrue(f.onBoard(snapshot).series.isEmpty())
        assertTrue(f.profile(snapshot).hasLowerRail)
    }

    @Test fun weeklyDepotNeverBecomesAnIntradayCurve() = runBlocking {
        val f = PkDisplayFixture()
        f.dose(ClinicalCatalog.TIRZEPATIDE_SC, f.at(8, offsetDays = -2), 5.0)
        val profile = f.profile(f.snapshot())
        assertTrue(profile.onBoard?.series.orEmpty().isEmpty())
        assertNotNull(profile.weeklyDepot)
        assertTrue(profile.hasLowerRail)
    }

    @Test fun overflowKeepsEveryHiddenCurveAtEverySample() = runBlocking {
        val f = PkDisplayFixture()
        val specs = listOf(ClinicalCatalog.CAFFEINE, ClinicalCatalog.L_THEANINE, ClinicalCatalog.ETHANOL,
            ClinicalCatalog.MELATONIN_IR, ClinicalCatalog.NICOTINE_BUCCAL)
        specs.forEachIndexed { i, spec -> f.dose(spec, f.at(8 + i * 2)) }
        val snap = f.snapshot()
        val model = f.onBoard(snap)
        val preview = GooseDayOnBoardMath.callouts(model.series, expanded = false)
        assertEquals(2, preview.shown.size)
        assertEquals("+3 more", preview.more)
        val expanded = GooseDayOnBoardMath.callouts(model.series, expanded = true).shown
        assertEquals(specs.map { it.id }.toSet(), expanded.map { it.compoundId }.toSet())
        assertEquals(97, model.sampleEpochs.size)
        expanded.drop(2).forEach { series ->
            val curve = snap.curvesByCompoundId.getValue(series.compoundId)
            val samples = model.sampleEpochs.map { GoosePkLuminanceMath.samplePkCurveAt(curve, it)?.nominal }
            val peak = samples.filterNotNull().max()
            assertEquals(samples.map { it?.div(peak) }, series.shares)
        }
    }

    @Test fun bedtimeGateFlagsCautionOnHighBoundOnly() = runBlocking {
        val f = PkDisplayFixture()
        f.dose(ClinicalCatalog.CAFFEINE, f.at(14), 150.0)
        val snap = f.snapshot()
        val curve = snap.curvesByCompoundId.getValue(ClinicalCatalog.CAFFEINE.id)
        val sample = GoosePkLuminanceMath.samplePkCurveAt(curve, f.at(23))!!
        assertTrue(sample.nominal < 50.0 && sample.high >= 50.0)
        val caution = f.onBoard(snap, f.at(23))
        assertTrue(caution.series.single().cautionAtSleepOnset)
        // 23:00 is 19 hours into the logical day, which starts at 04:00.
        assertEquals(19f / 24f, caution.fractionOf(checkNotNull(caution.sleepOnsetEpochSec)), 0.001f)

        val light = PkDisplayFixture()
        light.dose(ClinicalCatalog.CAFFEINE, light.at(7), 40.0)
        val lightDay = light.snapshot()
        assertFalse(light.onBoard(lightDay, light.at(23)).series.single().cautionAtSleepOnset)
        // A bedtime after the logical day ends (04:00 the next morning) is outside the chart.
        assertNull(light.onBoard(lightDay, light.at(5, offsetDays = 1)).sleepOnsetEpochSec)
    }

    @Test fun samplePkCurveAtInterpolatesLinearlyOrdersBoundsAndReturnsNullOutsideRange() = runBlocking {
        val f = PkDisplayFixture()
        for (spec in listOf(ClinicalCatalog.CAFFEINE, ClinicalCatalog.ETHANOL, f.modafinil)) f.dose(spec, f.at(8))
        val curves = f.snapshot().curvesByCompoundId.values
        val points = listOf(PkSamplePoint(0, 0.25, 0.25, centralLowCanonical = 0.5, centralHighCanonical = 0.0),
            PkSamplePoint(100, 0.75, 0.75, centralLowCanonical = 1.0, centralHighCanonical = 0.5))
        assertEquals(3, curves.size)
        for (original in curves) {
            val curve = when (original) {
                is PkCurveResult.SystemicMassCurve -> original.copy(points = points)
                is PkCurveResult.PhaseEnvelopeCurve -> original.copy(points = points)
                is PkCurveResult.EthanolBacCurve -> original.copy(points = points.map {
                    EthanolSamplePoint(it.epochSec, 0.0, it.centralCanonical, it.centralLowCanonical, it.centralHighCanonical)
                })
                else -> error("Unexpected curve")
            }
            assertEquals(PkCurveSample(0.25, 0.5, 0.75), GoosePkLuminanceMath.samplePkCurveAt(curve, 50))
            assertNull(GoosePkLuminanceMath.samplePkCurveAt(curve, -1))
            assertNull(GoosePkLuminanceMath.samplePkCurveAt(curve, 101))
        }
    }

    @Test fun preSleepAdapterExcludesWeeklyAndUsesWarningRoleForEthanol() = runBlocking {
        val f = PkDisplayFixture()
        f.dose(ClinicalCatalog.TIRZEPATIDE_SC, f.at(8, offsetDays = -2), 5.0)
        f.dose(ClinicalCatalog.ETHANOL, f.at(22), 42.0)
        val sleep = f.loader.loadPreSleepContext(f.at(23), f.at(7, offsetDays = 1), f.day.plusDays(1), f.zone)
        assertTrue(sleep.activeCompounds.any { it.isLongActingWeekly } || sleep.weeklyDepots.isNotEmpty())
        val lane = GoosePkLuminanceMath.laneInputsFromPreSleep(sleep).single()
        assertEquals(ClinicalCatalog.ETHANOL.id, lane.compoundId)
        assertEquals(
            GooseCompoundColors.forCompound(ClinicalCatalog.ETHANOL.id, GooseDarkTokens),
            GooseCompoundColors.forCompound(lane.compoundId, GooseDarkTokens),
        )
        assertNull(lane.doseReference)
    }

    @Test fun lowerRailIsExactly17DpAndRowsSumToIt() {
        assertEquals(17f, UNIFIED_LOWER_HEIGHT_DP, 0f)
        assertEquals(UNIFIED_LOWER_HEIGHT_DP, UNIFIED_CROWN_HEIGHT_DP +
            UNIFIED_MEAL_STRIP_HEIGHT_DP + UNIFIED_RAIL_ROW_GAP_DP, 0f)
        assertEquals(1f, UNIFIED_RAIL_ROW_GAP_DP, 0f)
    }

    @Test fun luminanceLaneEqualityIsContentBased() = runBlocking {
        val f = PkDisplayFixture()
        f.dose(ClinicalCatalog.CAFFEINE, f.at(8))
        val snap = f.snapshot()
        val a = f.lane(snap)
        val b = f.lane(snap)
        assertNotSame(a.alphas, b.alphas)
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
    }
}
