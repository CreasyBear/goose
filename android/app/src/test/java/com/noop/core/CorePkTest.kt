package com.noop.core

import android.app.Application
import com.noop.biohack.CaffeineRiskTier
import com.noop.biohack.DoseEvent
import com.noop.biohack.InMemoryBiohackStore
import com.noop.biohack.JournalCatalogDescriptor
import com.noop.biohack.JournalSentenceParser
import com.noop.biohack.PkCoreAdapter
import com.noop.biohack.evaluateActiveCaffeineNowMg
import com.noop.biohack.pk.DoseDay
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.FedState
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.KineticModel
import com.noop.biohack.pk.MultiCompoundYAxisMode
import com.noop.biohack.pk.PkBodyContext
import com.noop.biohack.pk.PkCaffeineOnBoard
import com.noop.biohack.pk.PkCompoundCategory
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkCurveResult
import com.noop.biohack.pk.PkDoseInput
import com.noop.biohack.pk.PkDosePreviewCurves
import com.noop.biohack.pk.PkEngine
import com.noop.biohack.pk.PkEpochSeries
import com.noop.biohack.pk.PkEthanolModel
import com.noop.biohack.pk.PkForecast
import com.noop.biohack.pk.PkPresentationCurves
import com.noop.biohack.pk.PkProvenance
import com.noop.biohack.pk.PkProvenanceTier
import com.noop.biohack.pk.PkSteadyState
import com.noop.biohack.pk.PkSteadyStateView
import com.noop.biohack.pk.PkTrialProtocolAdvice
import com.noop.biohack.pk.Route
import com.noop.biohack.pk.UnitFamily
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.math.abs
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implements

/**
 * End-to-end host-JVM JNI and wire contract verification for [CoreRuntime.callPure], [CorePk],
 * [PkCoreAdapter], and `:app`'s `com.noop.biohack.pk.*` pure-call adapters (`ADR-002`).
 */
class CorePkTest {

    private val baseEpoch: Long = 1_760_000_000L

    @After
    fun tearDown() {
        CorePk.callSeam = null
        CoreRuntime.setHostPureJniEnabledForTest(true)
    }

    // -------------------------------------------------------------------------
    // 1. CoreRuntime.callPure Guard & Unloaded-Core Refusal Contract
    // -------------------------------------------------------------------------

    @Test
    fun callPureRejectsNonPkOpsAndReturnsCoreNotLoadedWhenHostJniIsDisabled() {
        assertThrows(IllegalArgumentException::class.java) {
            CoreRuntime.callPure("biohack.snapshot24h", "{}")
        }
        assertThrows(IllegalArgumentException::class.java) {
            CoreRuntime.callPure("goose.todayCore", "{}")
        }
        assertThrows(IllegalArgumentException::class.java) {
            CoreRuntime.callPure("read.body", "{}")
        }

        CoreRuntime.setHostPureJniEnabledForTest(false)
        assertFalse(CorePk.available)
        assertEquals("""{"error":"coreNotLoaded"}""", CoreRuntime.callPure("pk.steadyState", "{}"))

        val err = assertThrows(CorePkUnavailable::class.java) {
            CorePk.recommendedLookbackSec(5.5)
        }
        assertTrue(err.message!!.contains("coreNotLoaded"))

        // PkCoreAdapter.assessCaffeineAtBedtimeOrNull degrades cleanly to null when core is unloaded
        val events = listOf(DoseEvent("c1", "caffeine", "Caffeine", 150.0, baseEpoch, 5.5))
        assertNull(PkCoreAdapter.assessCaffeineAtBedtimeOrNull(events, baseEpoch + 6 * 3_600L))
    }

    // -------------------------------------------------------------------------
    // 2. Wire Encoding Contracts (callSeam Inspection)
    // -------------------------------------------------------------------------

    @Test
    fun wireEncodingPreservesCatalogRouteOverridesUserOverrideAtDefaultHalfLifeAndClearBelowTriState() {
        val captured = ArrayList<Pair<String, JSONObject>>()
        CorePk.callSeam = { op, raw ->
            captured.add(op to JSONObject(raw))
            """{"kind":"nonKinetic","compoundId":"vitamin_d3","nonKinetic":{"reason":"stub"}}"""
        }

        val dose = listOf(PkDoseInput("c1", "caffeine", DoseQuantity(100.0, DoseUnit.MG), baseEpoch))

        // 1. Catalog spec travels by compoundId alone (no customSpec), preserving Swift routeOverrides
        CorePk.curve(ClinicalCatalog.CAFFEINE, dose, baseEpoch, baseEpoch + 3_600L)
        val firstArgs = captured.last().second
        assertEquals("caffeine", firstArgs.getJSONObject("spec").getString("compoundId"))
        assertFalse(firstArgs.getJSONObject("spec").has("customSpec"))
        assertFalse(firstArgs.getJSONObject("spec").has("overrideHalfLifeHours"))
        assertFalse("null threshold must omit clearBelowThresholdCanonical", firstArgs.has("clearBelowThresholdCanonical"))

        // 2. Personal USER_OVERRIDE equal to default 5.5 h MUST still travel as overrideHalfLifeHours=5.5
        val overrideAt55 = ClinicalCatalog.CAFFEINE.withUserOverrideHalfLife(5.5)
        CorePk.curve(
            spec = overrideAt55,
            doses = dose,
            startEpochSec = baseEpoch,
            endEpochSec = baseEpoch + 3_600L,
            clearBelowThresholdCanonical = CorePk.NO_CLEAR_BELOW,
            bodyContext = PkBodyContext(weightKg = 82.5, sex = "female"),
        )
        val secondArgs = captured.last().second
        assertEquals(5.5, secondArgs.getJSONObject("spec").getDouble("overrideHalfLifeHours"), 1e-9)
        assertEquals(false, secondArgs.getBoolean("clearBelowThresholdCanonical"))
        assertEquals(82.5, secondArgs.getDouble("bodyWeightKg"), 1e-9)
        assertEquals("female", secondArgs.getString("bodySex"))

        // 3. USER_CUSTOM spec travels with full customSpec payload
        val customSpec = PkCompoundSpec(
            id = "custom_x",
            name = "Custom X",
            category = PkCompoundCategory.CUSTOM,
            defaultRoute = Route.ORAL,
            defaultFormulation = Formulation.IMMEDIATE_RELEASE,
            unitFamily = UnitFamily.MASS,
            defaultDose = DoseQuantity(50.0, DoseUnit.MG),
            model = KineticModel.Bateman1Comp(halfLifeHours = 4.0, timeToPeakHours = 1.0),
            provenance = PkProvenance(PkProvenanceTier.USER_CUSTOM, "User custom"),
            qualitativeNotes = "Custom",
        )
        CorePk.curve(customSpec, emptyList(), baseEpoch, baseEpoch + 3_600L, clearBelowThresholdCanonical = 25.0)
        val thirdArgs = captured.last().second
        assertTrue(thirdArgs.getJSONObject("spec").has("customSpec"))
        assertEquals(25.0, thirdArgs.getDouble("clearBelowThresholdCanonical"), 1e-9)
    }

    // -------------------------------------------------------------------------
    // 3. Real Host-JVM JNI Round-Trips Across All 12 pk.* Ops & :app Adapters
    // -------------------------------------------------------------------------

    @Test
    fun curveWindowDistinguishesOralDepotBolusMealAndMissingStrength() {
        val start = 1_793_511_000L
        val end = start + 3_600L
        val oral = PkDoseInput("one", "caffeine", DoseQuantity(100.0, DoseUnit.MG), start)
        fun project(dose: PkDoseInput, meals: List<Long> = emptyList()) = CorePk.projectCurve(
            ClinicalCatalog.CAFFEINE, listOf(dose), start, end, stepSec = 600L,
            mealEpochsSec = meals, window = start..end, plotEndEpochSec = end,
        )

        val fasted = project(oral)
        val mass = fasted.curve as PkCurveResult.SystemicMassCurve
        val window = requireNotNull(fasted.window)
        assertEquals(PkProvenanceTier.PEER_REVIEWED_CLINICAL, mass.provenanceTier)
        assertEquals("mg", window.start.unitLabel)
        assertEquals(start, window.start.epochSec)
        assertEquals(end, window.end.epochSec)
        assertEquals(0.0, window.start.nominal, 0.0)
        assertEquals(99.0, mass.points.first().totalCanonical, 1e-9)
        assertTrue(mass.points[1].centralCanonical > 0.0)
        val fed = project(oral, listOf(start)).curve as PkCurveResult.SystemicMassCurve
        assertEquals(0.0, fed.points[1].centralCanonical, 0.0)
        assertEquals(49, fasted.plot.size)
        assertEquals(window.end.nominal.toFloat(), fasted.plot.last(), 0f)

        val iv = oral.copy(route = Route.IV_BOLUS, overrideHalfLifeHours = 1.0)
        val bolus = requireNotNull(project(iv, listOf(start)).window)
        assertEquals(100.0, bolus.start.nominal, 1e-9)
        assertEquals(50.0, bolus.end.nominal, 1e-9)
        val vial = oral.copy(quantity = DoseQuantity(2.0, DoseUnit.ML))
        for (dose in listOf(vial, oral.copy(quantity = DoseQuantity(1.0, DoseUnit.IU)), oral.copy(doseUnknown = true))) {
            val missing = project(dose)
            assertNotNull(missing.dosesLeftOutText)
            assertNull(missing.window)
            assertTrue(missing.plot.isEmpty())
        }
        assertEquals(window, project(vial.copy(heldMg = 100.0)).window)
    }

    @Test
    fun hostJniAnswersCaffeineBedtimeOnBoardDosePreviewSteadyStateAndTrialAdvice() {
        assertTrue("Host pure JNI library must load on macOS/Linux test JVM", CorePk.available)

        val t0800 = baseEpoch
        val t1400 = t0800 + 6L * 3_600L
        val t2300 = t0800 + 15L * 3_600L
        val events = listOf(
            DoseEvent("c1", "caffeine", "Caffeine", 150.0, t0800, 5.5, fedState = FedState.FASTED),
            DoseEvent("c2", "caffeine", "Caffeine", 120.0, t1400, 5.5, fedState = FedState.FASTED),
        )

        // V02 Bateman bedtime assessment via PkCoreAdapter
        val bateman = requireNotNull(PkCoreAdapter.assessCaffeineAtBedtimeBateman(events, t2300))
        assertEquals(62.1925, bateman.base.residualMgAtBedtime, 1e-4)
        assertEquals(CaffeineRiskTier.MODERATE, bateman.base.riskTier)
        assertEquals(270.0, bateman.base.totalDailyMg, 1e-6)
        assertEquals(16.7315, (bateman.clearBelowCautionEpochSec!! - t0800) / 3_600.0, 1e-3)

        // Instantaneous bedtime assessment + 300 mg morning late-caffeine check
        val late300 = PkCoreAdapter.assessCaffeineAtBedtime(
            doses = listOf(DoseEvent("c300", "caffeine", "Caffeine", 300.0, t0800, 5.5)),
            bedtimeEpochSec = t0800 + (12.25 * 3_600.0).toLong(),
        )
        assertEquals(CaffeineRiskTier.MODERATE, late300.riskTier)
        assertTrue(late300.residualMgAtBedtime >= 50.0)

        // M1 mixed fed/fasted clearance via PkCoreAdapter
        val ceA = requireNotNull(
            PkCoreAdapter.assessCaffeineAtBedtimeBateman(
                doses = listOf(
                    DoseEvent("a1", "caffeine", "Caffeine", 115.0, t0800, 5.5, fedState = FedState.FED),
                    DoseEvent("a2", "caffeine", "Caffeine", 28.0, t0800 + 11L * 3_600L, 5.5, fedState = FedState.FASTED),
                ),
                bedtimeEpochSec = t0800 + 12L * 3_600L,
            ),
        )
        assertEquals(52.5623, ceA.base.residualMgAtBedtime, 1e-3)
        assertEquals(25.24, (ceA.clearBelowCautionEpochSec!! - (t0800 + 12L * 3_600L)) / 60.0, 0.25)

        // Caffeine on board & dose preview adapters
        val inputs = events.map { it.toPkDoseInput() }
        val activeMg = PkCaffeineOnBoard.atEpochMg(inputs, emptyList(), t1400 + 2_700L, ClinicalCatalog.CAFFEINE)
        assertEquals(173.1381, activeMg, 1e-3)

        val preview = CorePk.dosePreview(
            spec = ClinicalCatalog.CAFFEINE,
            existingDoses = inputs.take(1),
            proposedDose = inputs[1],
            mealEpochsSec = emptyList(),
            startEpochSec = t1400,
            bedtimeEpochSec = t2300,
            steps = 36,
        )
        assertTrue(preview.isKinetic)
        assertEquals(37, preview.baseline.size)
        assertEquals(37, preview.projected.size)
        assertTrue(preview.bedtimeTotalDisplay!! > preview.bedtimeBaselineDisplay!!)

        val previewSeries = PkDosePreviewCurves.evaluate(
            spec = ClinicalCatalog.CAFFEINE,
            priorDoses = inputs.take(1),
            proposedDose = inputs[1],
            takenAtEpochSec = t1400,
            bedtimeEpochSec = t2300,
            bodyContext = PkBodyContext(),
            mealEpochsSec = emptyList(),
        )
        assertNotNull(previewSeries.proposedOnly)
        assertNotNull(previewSeries.bedtimeCombined)
        assertEquals(PkDosePreviewCurves.PLOT_POINTS + 1, previewSeries.combinedPlotPoints.size)
        assertEquals(PkDosePreviewCurves.PLOT_POINTS + 1, previewSeries.baselinePlotPoints.size)
        assertTrue(previewSeries.bedtimeCombined!!.points.single().centralCanonical > previewSeries.bedtimePriorCanonical!!)

        // Steady state & N-of-1 trial advice adapters
        val ss = PkSteadyStateView.evaluate(0.5, 0.89, 168.0, 48.0, 168.0)
        assertEquals(2.0, ss.accumulationRatio, 1e-5)
        assertEquals(0.768548, ss.steadyStatePeakCanonical, 1e-4)

        assertEquals(2, PkEngine.adviseTrialProtocol("caffeine").recommendedWashoutDays)
        assertEquals(37, PkTrialProtocolAdvice.advise("semaglutide_sc", null, null, 7).recommendedWashoutDays)
        assertEquals(30, PkEngine.adviseTrialProtocol("creatine").recommendedWashoutDays)
        assertEquals(6L * 200L * 3_600L, PkSteadyState.recommendedLookbackSec(200.0))
        assertEquals(PkSteadyState.recommendedLookbackSec(168.0), PkPresentationCurves.recommendedLookbackSec(168.0))
    }

    @Test
    fun hostJniAnswersAllFiveCurveFamiliesRibbonCollapseMultiCompoundAndEpochSeries() {
        // 1. SystemicMass ribbon + USER_OVERRIDE collapse + unknown-dose honesty
        val dose = listOf(PkDoseInput("c1", "caffeine", DoseQuantity(200.0, DoseUnit.MG), baseEpoch, fedState = FedState.FASTED))
        val popCurve = PkEngine.evaluateCurve(ClinicalCatalog.CAFFEINE, dose, baseEpoch, baseEpoch + 12L * 3_600L, 1_800L)
            as PkCurveResult.SystemicMassCurve
        assertFalse(popCurve.isRibbonCollapsed)
        assertEquals(2.5..10.0, popCurve.halfLifeRangeHoursUsed)
        assertTrue(popCurve.points.all { it.centralLowCanonical!! <= it.centralCanonical + 1e-12 && it.centralCanonical <= it.centralHighCanonical!! + 1e-12 })

        val ovrCurve = PkEngine.evaluateCurve(
            ClinicalCatalog.CAFFEINE.withUserOverrideHalfLife(8.0),
            dose,
            baseEpoch,
            baseEpoch + 12L * 3_600L,
            1_800L,
        ) as PkCurveResult.SystemicMassCurve
        assertTrue(ovrCurve.isRibbonCollapsed)
        assertEquals(PkProvenanceTier.USER_OVERRIDE, ovrCurve.provenanceTier)
        assertTrue(ovrCurve.points.last().centralCanonical > popCurve.points.last().centralCanonical + 20.0)

        val unkCurve = PkEngine.evaluateCurve(
            ClinicalCatalog.CAFFEINE,
            listOf(PkDoseInput("u1", "caffeine", DoseQuantity(0.0, DoseUnit.MG), baseEpoch, doseUnknown = true)),
            baseEpoch,
            baseEpoch + 3_600L,
        ) as PkCurveResult.SystemicMassCurve
        assertTrue(unkCurve.hasUnknownDose)
        assertEquals(0.0, unkCurve.peakCanonical, 1e-12)

        // 2. Ethanol BAC curve (V07 75 kg male + fast < nominal < slow clearance)
        val ethCurve = PkEngine.evaluateCurve(
            compound = ClinicalCatalog.ETHANOL,
            doses = listOf(PkDoseInput("e1", "ethanol", DoseQuantity(28.0, DoseUnit.G), baseEpoch)),
            startEpochSec = baseEpoch,
            endEpochSec = baseEpoch + 6L * 3_600L,
            stepSec = 3_600L,
            bodyContext = PkBodyContext(weightKg = 75.0, sex = "male"),
        ) as PkCurveResult.EthanolBacCurve
        assertEquals(0.05490, ethCurve.points[0].zeroOrderGdL, 1e-4)
        assertEquals(PkEthanolModel.EPISTEMIC_DISCLAIMER, ethCurve.disclaimer)
        assertTrue(ethCurve.clearedByFastEpochSec!! < ethCurve.michaelisMentenClearedByEpochSec!!)
        assertTrue(ethCurve.michaelisMentenClearedByEpochSec!! < ethCurve.clearedBySlowEpochSec!!)

        // 3. Creatine 28-day TissueSaturation timeline (100%) & NonKinetic Vitamin D3
        val crDoses = (0 until 28).map { d ->
            PkDoseInput("cr_$d", "creatine_monohydrate", DoseQuantity(5.0, DoseUnit.G), baseEpoch + d * 86_400L)
        }
        val crCurve = PkEngine.evaluateCurve(ClinicalCatalog.CREATINE_MONOHYDRATE, crDoses, baseEpoch, baseEpoch + 27L * 86_400L)
            as PkCurveResult.SaturationTimeline
        assertEquals(100.0, crCurve.currentSaturationPct, 1e-6)
        assertEquals(30, crCurve.estimatedWashoutDays)

        val vitDCurve = PkEngine.evaluateCurve(
            ClinicalCatalog.VITAMIN_D3,
            listOf(PkDoseInput("v1", "vitamin_d3", DoseQuantity(4_000.0, DoseUnit.IU), baseEpoch)),
            baseEpoch,
            baseEpoch + 86_400L,
        )
        assertTrue(vitDCurve is PkCurveResult.NonKinetic)

        // 4. PhaseEnvelope curve from bundled pk-dosewiki-cc0.tsv
        val tsv = listOf(File("src/main/assets/pk-dosewiki-cc0.tsv"), File("noop-android/android/app/src/main/assets/pk-dosewiki-cc0.tsv"))
            .first { it.isFile }
            .readText(Charsets.UTF_8)
        assertEquals(ClinicalCatalog.ALL, CorePk.loadCatalog(null))
        val merged = CorePk.loadCatalog(tsv)
        assertEquals(ClinicalCatalog.ALL, merged.take(20))
        val references = merged.drop(20)
        assertEquals(419, references.size)
        assertEquals(439, merged.map { it.compoundId }.toSet().size)
        assertEquals(references.map { it.id }.sorted(), references.map { it.id })
        for (spec in references) {
            assertEquals(PkProvenanceTier.DOSEWIKI_CC0, spec.provenance.sourceTier)
            assertEquals("dose.wiki (CC0)", spec.provenance.sourceTier.label)
            assertTrue(spec.model is KineticModel.PhaseEnvelope)
            assertNull(spec.halfLifeHours)
            assertNull(spec.provenance.halfLifeRangeHours)
            assertEquals("Duration phase window (dose.wiki CC0) — not blood concentration.", spec.qualitativeNotes)
            assertTrue(spec.defaultDose.amount > 0.0)
            assertEquals(spec.unitFamily, spec.defaultDose.family)
            assertThrows(IllegalArgumentException::class.java) { spec.withUserOverrideHalfLife(5.0) }
        }
        val modafinil = references.first { it.id == "modafinil" }
        val peCurve = PkEngine.evaluateCurve(
            compound = modafinil,
            doses = listOf(PkDoseInput("m1", modafinil.id, modafinil.defaultDose, baseEpoch, route = modafinil.defaultRoute)),
            startEpochSec = baseEpoch - 1_800L,
            endEpochSec = baseEpoch + 20L * 3_600L,
            stepSec = 600L,
        ) as PkCurveResult.PhaseEnvelopeCurve
        assertTrue(peCurve.peakIntensity >= 0.99)
        assertTrue(peCurve.offsetEndFastEpochSec!! <= peCurve.offsetEndNominalEpochSec!!)
        assertTrue(peCurve.offsetEndNominalEpochSec!! <= peCurve.offsetEndSlowEpochSec!!)

        // 5. Multi-compound 24h & PkForecast.buildMultiCompoundSeries + PkEpochSeries.channel
        val semaDose = listOf(PkDoseInput("s1", "semaglutide_sc", DoseQuantity(0.5, DoseUnit.MG), baseEpoch - 86_400L, Route.SUBCUTANEOUS))
        val multi = PkEngine.evaluateMultiCompound24h(
            compoundsWithDoses = listOf(
                ClinicalCatalog.CAFFEINE to dose,
                ClinicalCatalog.SEMAGLUTIDE_SC to semaDose,
                ClinicalCatalog.VITAMIN_D3 to emptyList(),
            ),
            startEpochSec = baseEpoch,
            endEpochSec = baseEpoch + 86_400L,
            stepSec = 1_800L,
        )
        assertEquals(MultiCompoundYAxisMode.NORMALIZED_PCT_OF_PEAK, multi.yAxisMode)
        assertEquals(2, multi.series.size)
        for (s in multi.series) {
            assertEquals(100.0, s.points.maxOf { it.second }, 1e-6)
        }
        val rebuilt = PkForecast.buildMultiCompoundSeries(listOf(ClinicalCatalog.CAFFEINE to popCurve))
        assertEquals(MultiCompoundYAxisMode.EXACT_SINGLE_COMPOUND, rebuilt.yAxisMode)

        val grid = LongArray(25) { baseEpoch + it * 1_800L }
        val rawLevels = PkEpochSeries.levels(
            spec = ClinicalCatalog.CAFFEINE,
            doses = dose,
            epochsSec = grid,
            mealEpochsSec = emptyList(),
        )
        val historyPeak = PkEpochSeries.historyPeak(
            spec = ClinicalCatalog.CAFFEINE,
            doses = dose,
            startEpochSec = baseEpoch,
            endEpochSec = baseEpoch + 86_400L,
            mealEpochsSec = emptyList(),
        )
        assertEquals(25, rawLevels.size)
        assertTrue(historyPeak > 170.0)
        assertEquals(PkPresentationCurves.levelAt(ClinicalCatalog.CAFFEINE, dose, baseEpoch + 1_800L)!!, rawLevels[1], 1e-6)
    }

    @Test
    fun hostJniAnswersDstBiometricOverlayAndDoses124VolumeResilience() {
        // DST 23h biological day in America/New_York
        val ny = ZoneId.of("America/New_York")
        val dstDay = LocalDate.of(2026, 3, 7)
        val dayStart = DoseDay.startSec(dstDay, ny)
        val dayEnd = DoseDay.startSec(dstDay.plusDays(1), ny)
        assertEquals(82_800L, dayEnd - dayStart)

        val overlay = PkEngine.evaluateBiometricOverlay(
            compound = ClinicalCatalog.CAFFEINE,
            confirmedDoses = listOf(
                PkDoseInput("d1", "caffeine", DoseQuantity(100.0, DoseUnit.MG), dstDay.minusDays(1).atTime(20, 0).atZone(ny).toEpochSecond()),
                PkDoseInput("d2", "caffeine", DoseQuantity(120.0, DoseUnit.MG), dstDay.atTime(8, 0).atZone(ny).toEpochSecond()),
            ),
            dailyRhrBpm = emptyMap(),
            dailyHrvMs = emptyMap(),
            windowStartDayIso = dstDay.toString(),
            windowEndDayIso = dstDay.toString(),
            zone = ny,
        )
        assertEquals(1, overlay.days.size)
        assertTrue(overlay.days.single().pkMeanCanonical > 0.0)

        // London BST local-TZ firstDoseDay pre-start RHR attribution
        val london = ZoneId.of("Europe/London")
        val bst1 = Instant.parse("2026-06-15T03:30:00Z").epochSecond
        val bst2 = Instant.parse("2026-06-22T03:30:00Z").epochSecond
        val londonOv = PkEngine.evaluateBiometricOverlay(
            compound = ClinicalCatalog.SEMAGLUTIDE_SC,
            confirmedDoses = listOf(
                PkDoseInput("s1", "semaglutide_sc", DoseQuantity(0.25, DoseUnit.MG), bst1),
                PkDoseInput("s2", "semaglutide_sc", DoseQuantity(0.50, DoseUnit.MG), bst2),
            ),
            dailyRhrBpm = mapOf("2026-06-14" to 52.0, "2026-06-15" to 56.0, "2026-06-22" to 58.0),
            dailyHrvMs = emptyMap(),
            windowStartDayIso = "2026-06-14",
            windowEndDayIso = "2026-06-23",
            zone = london,
        )
        assertEquals(52.0, londonOv.preStartBaselineRhrBpm!!, 1e-6)
        assertEquals("0.25 mg → 0.5 mg", londonOv.days.first { it.dayIso == "2026-06-22" }.titrationStepLabel)

        // doses-124: TwinCaffeineReadout & PkCoreAdapter handle wrong-unit IU / unmeasured mL doses without crashing, and count measured mL heldMg
        val badDoses = listOf(
            DoseEvent("bad_ml", "caffeine", "Caffeine", 0.0, baseEpoch, 5.5, doseAmount = 2.0, doseUnit = DoseUnit.ML),
            DoseEvent("bad_iu", "caffeine", "Caffeine", 0.0, baseEpoch, 5.5, doseAmount = 500.0, doseUnit = DoseUnit.IU),
        )
        val badStore = InMemoryBiohackStore(emitMutationSignal = false).apply {
            badDoses.forEach(::logDose)
        }
        assertEquals(0.0, evaluateActiveCaffeineNowMg(badStore, baseEpoch + 2_700L), 1e-9)
        val badBedtime = PkCoreAdapter.assessCaffeineAtBedtimeBatemanFull(badDoses, baseEpoch + 8 * 3_600L)
        assertNull(badBedtime.assessment)
        assertEquals(2, badBedtime.dosesLeftOutCount)

        val measuredMlEvent = DoseEvent(
            id = "good_ml",
            compoundId = "caffeine",
            compoundName = "Caffeine",
            doseMg = 200.0,
            takenAtEpochSec = baseEpoch,
            halfLifeHours = 5.5,
            doseAmount = 2.0,
            doseUnit = DoseUnit.ML,
            fedState = FedState.FASTED,
            lotId = "lot_caf_100mg_per_ml",
        )
        assertEquals(200.0, measuredMlEvent.heldMg!!, 1e-9)
        val goodStore = InMemoryBiohackStore(emitMutationSignal = false).apply {
            logDose(measuredMlEvent)
        }
        assertEquals(180.1423, evaluateActiveCaffeineNowMg(goodStore, baseEpoch + 2_700L), 1e-3)
        val goodBedtime = requireNotNull(
            PkCoreAdapter.assessCaffeineAtBedtimeBateman(
                doses = listOf(measuredMlEvent),
                bedtimeEpochSec = baseEpoch + (5.5 * 3_600.0).toLong(),
            ),
        )
        assertEquals(101.5360, goodBedtime.base.residualMgAtBedtime, 1e-3)
    }

    // -------------------------------------------------------------------------
    // 4. End-to-End Production JournalSentenceParser + Real CorePk Assessor on Unchanged Golden Sentences
    // -------------------------------------------------------------------------

    @Test
    fun productionJournalSentenceParserAndPkCoreAdapterMatchAllGoldenSentencesEndToEnd() {
        assertTrue("Host pure JNI library must load on macOS/Linux test JVM", CorePk.available)

        val goldenFile = listOf(
            "../../Tools/parity_cases/biohack_twin/journal_sailing_golden.json",
            "../Tools/parity_cases/biohack_twin/journal_sailing_golden.json",
            "Tools/parity_cases/biohack_twin/journal_sailing_golden.json",
            "noop-android/Tools/parity_cases/biohack_twin/journal_sailing_golden.json",
        ).map(::File).firstOrNull { it.isFile }
        assertNotNull("Unable to locate committed journal_sailing_golden.json", goldenFile)

        val journalObj = JSONObject(goldenFile!!.readText(Charsets.UTF_8)).getJSONObject("journal")
        val zonesByName = mapOf<String, ZoneId>(
            "UTC" to ZoneOffset.UTC,
            "+10:00" to ZoneOffset.ofHours(10),
            "-03:30" to ZoneOffset.ofHoursMinutes(-3, -30),
            "Australia/Sydney" to ZoneId.of("Australia/Sydney"),
        )

        val catalogsArr = journalObj.getJSONArray("catalogs")
        val catalogs = List(catalogsArr.length()) { v ->
            val itemsArr = catalogsArr.getJSONArray(v)
            List(itemsArr.length()) { k ->
                val row = itemsArr.getJSONArray(k)
                val aliasesArr = row.getJSONArray(2)
                JournalCatalogDescriptor(
                    canonical = row.getString(0),
                    displayName = row.getString(1),
                    aliases = List(aliasesArr.length()) { a -> aliasesArr.getString(a) },
                    isNumeric = row.getBoolean(3),
                    unit = if (row.isNull(4)) null else row.getString(4),
                )
            }
        }

        val casesArr = journalObj.getJSONArray("cases")
        assertEquals("Expected all 102 unchanged golden sentences in journal_sailing_golden.json", 102, casesArr.length())

        var caffeineCaseCount = 0
        var lateCaffeineYesCount = 0
        var lateCaffeineNoCount = 0

        for (i in 0 until casesArr.length()) {
            val c = casesArr.getJSONObject(i)
            val sentence = c.getString("sentence")
            val date = LocalDate.parse(c.getString("date"))
            val zoneName = c.getString("zone")
            val zone = requireNotNull(zonesByName[zoneName]) { "Unknown golden zone: $zoneName" }
            val bedtime = c.getLong("bedtime")
            val catalog = catalogs[c.getInt("catalog")]

            val draft = JournalSentenceParser.parse(
                sentence = sentence,
                date = date,
                zone = zone,
                plannedBedtimeEpochSec = bedtime,
                catalog = catalog,
                caffeineAssessor = PkCoreAdapter::assessCaffeineAtBedtimeOrNull,
            )
            assertEquals("case[$i] rawSentence", sentence, draft.rawSentence)

            val expectedDraft = c.getJSONObject("draft")

            // 1. Proposals (including real CorePk instantaneous 5.5 h bedtime caffeine decay -> Late caffeine YES/NO)
            val expProposals = expectedDraft.getJSONArray("proposals")
            assertEquals("case[$i] ($sentence) proposals count", expProposals.length(), draft.journalProposals.size)
            for (pIdx in 0 until expProposals.length()) {
                val expP = expProposals.getJSONArray(pIdx)
                val actP = draft.journalProposals[pIdx]
                assertEquals("case[$i] proposal[$pIdx].canonical", expP.getString(0), actP.canonical)
                assertEquals("case[$i] proposal[$pIdx].displayName", expP.getString(1), actP.displayName)
                assertEquals("case[$i] ($sentence) proposal[$pIdx].answeredYes", expP.getBoolean(2), actP.answeredYes)
                if (expP.isNull(3)) {
                    assertNull("case[$i] proposal[$pIdx].numericValue", actP.numericValue)
                } else {
                    assertNotNull("case[$i] proposal[$pIdx].numericValue", actP.numericValue)
                    assertEquals("case[$i] proposal[$pIdx].numericValue", expP.getDouble(3), actP.numericValue!!, 1e-9)
                }
                val expNote = if (expP.isNull(4)) null else expP.getString(4)
                assertEquals("case[$i] proposal[$pIdx].noteSnippet", expNote, actP.noteSnippet)
                assertEquals("case[$i] proposal[$pIdx].sourceClause", expP.getString(5), actP.sourceClause)
                assertEquals("case[$i] proposal[$pIdx].origin", expP.getString(6), actP.origin.name)

                if (actP.canonical == JournalSentenceParser.CANONICAL_LATE_CAFFEINE && draft.caffeineDoses.isNotEmpty()) {
                    if (actP.answeredYes) lateCaffeineYesCount++ else lateCaffeineNoCount++
                }
            }

            // 2. Extracted caffeine doses
            val expCaf = expectedDraft.getJSONArray("caffeine")
            assertEquals("case[$i] caffeineDoses count", expCaf.length(), draft.caffeineDoses.size)
            if (draft.caffeineDoses.isNotEmpty()) caffeineCaseCount++
            for (dIdx in 0 until expCaf.length()) {
                val expD = expCaf.getJSONArray(dIdx)
                val actD = draft.caffeineDoses[dIdx]
                assertEquals("case[$i] caffeine[$dIdx].count", expD.getInt(0), actD.count)
                assertEquals("case[$i] caffeine[$dIdx].doseMgEach", expD.getDouble(1), actD.doseMgEach, 1e-9)
                assertEquals("case[$i] caffeine[$dIdx].inferredEpochSec", expD.getLong(2), actD.inferredEpochSec)
                assertEquals("case[$i] caffeine[$dIdx].label", expD.getString(3), actD.label)
            }

            // 3. Meal timing
            if (expectedDraft.isNull("meal")) {
                assertNull("case[$i] mealTiming", draft.mealTiming)
            } else {
                val expMeal = expectedDraft.getJSONArray("meal")
                val actMeal = requireNotNull(draft.mealTiming) { "case[$i] expected non-null mealTiming" }
                assertEquals("case[$i] meal.inferredEpochSec", expMeal.getLong(0), actMeal.inferredEpochSec)
                assertEquals("case[$i] meal.classification", expMeal.getString(1), actMeal.classification?.name)
                assertEquals("case[$i] meal.countsAsConfounder", expMeal.getBoolean(2), actMeal.countsAsConfounder)
            }

            // 4. Unmatched clauses + public mood helpers
            val expUnmatchedArr: JSONArray = expectedDraft.getJSONArray("unmatched")
            val expUnmatched = List(expUnmatchedArr.length()) { u -> expUnmatchedArr.getString(u) }
            assertEquals("case[$i] unmatchedClauses", expUnmatched, draft.unmatchedClauses)

            if (c.isNull("mood")) {
                assertNull("case[$i] mood", JournalSentenceParser.extractMoodScore(sentence))
            } else {
                val actMood = requireNotNull(JournalSentenceParser.extractMoodScore(sentence)) { "case[$i] expected mood" }
                assertEquals("case[$i] mood", c.getDouble("mood"), actMood, 1e-9)
            }
            assertEquals("case[$i] isMood", c.getBoolean("isMood"), JournalSentenceParser.isMoodClause(sentence))
        }

        assertEquals("Expected 35 caffeine-bearing golden sentences", 35, caffeineCaseCount)
        assertEquals("Expected 18 YES late-caffeine golden sentences", 18, lateCaffeineYesCount)
        assertEquals("Expected 17 NO late-caffeine golden sentences", 17, lateCaffeineNoCount)
    }

    // -------------------------------------------------------------------------
    // 5. Multi-ClassLoader Single Defining HostPurePkJni Owner & Failure Diagnostics
    // -------------------------------------------------------------------------

    @Test
    fun distinctChildClassLoadersShareSingleDefiningHostJniOwnerWithPlainJvm() {
        assertTrue("Host pure JNI failed: ${CoreRuntime.lastHostLoadFailure}", CorePk.available)
        assertNull(CoreRuntime.lastHostLoadFailure)

        val plainLoader = requireNotNull(CoreRuntime::class.java.classLoader)
        val rootOwner = requireNotNull(CoreRuntime.hostPureJniDefiningClassForTest())
        assertEquals("com.noop.core.HostPurePkJni", rootOwner.name)

        val plainCounts = CorePkSandboxWitness.recordAndSnapshot("plain:CorePkTest", plainLoader, rootOwner)
        assertEquals("Every ClassLoader in the worker must share one defining HostPurePkJni Class", 1, plainCounts[1])

        val childLoaderA = IsolatedCoreRuntimeClassLoader(source = plainLoader, parent = plainLoader)
        val childLoaderB = IsolatedCoreRuntimeClassLoader(source = plainLoader, parent = plainLoader)
        assertNotSame(childLoaderA, childLoaderB)

        val runtimeClassA = childLoaderA.loadClass("com.noop.core.CoreRuntime")
        val runtimeClassB = childLoaderB.loadClass("com.noop.core.CoreRuntime")
        assertNotSame(CoreRuntime::class.java, runtimeClassA)
        assertNotSame(CoreRuntime::class.java, runtimeClassB)
        assertNotSame(runtimeClassA, runtimeClassB)

        val localHostJniA = Class.forName("com.noop.core.HostPurePkJni", false, childLoaderA)
        val localHostJniB = Class.forName("com.noop.core.HostPurePkJni", false, childLoaderB)
        assertNotSame(rootOwner, localHostJniA)
        assertNotSame(rootOwner, localHostJniB)
        assertNotSame(localHostJniA, localHostJniB)

        for ((label, runtimeClass, loader) in listOf(
            Triple("childA", runtimeClassA, childLoaderA),
            Triple("childB", runtimeClassB, childLoaderB),
        )) {
            val instance = runtimeClass.getField("INSTANCE").get(null)
            val available = runtimeClass.getMethod("getPureAvailable").invoke(instance) as Boolean
            val lastFailure = runtimeClass.getMethod("getLastHostLoadFailure").invoke(instance) as? String
            val owner = runtimeClass.getMethod("hostPureJniDefiningClassForTest").invoke(instance) as? Class<*>
            val rawLookback = runtimeClass
                .getMethod("callPure", String::class.java, String::class.java)
                .invoke(instance, "pk.recommendedLookback", """{"maxHalfLifeHours":5.5}""") as String

            assertTrue("$label pureAvailable failed: $lastFailure", available)
            assertNull("$label must have null lastHostLoadFailure", lastFailure)
            assertSame("$label must delegate to the single root defining HostPurePkJni Class", rootOwner, owner)
            assertEquals(3_888_000L, JSONObject(rawLookback).getLong("lookbackSec"))

            val counts = CorePkSandboxWitness.recordAndSnapshot("child:$label", loader, requireNotNull(owner))
            assertEquals("Defining HostPurePkJni Class count must remain 1", 1, counts[1])
        }
    }

    @Test
    fun androidExclusionAndFirstFailureDiagnosticAreSurfacedWithoutMutatingSharedOwner() {
        val sourceLoader = requireNotNull(CoreRuntime::class.java.classLoader)
        val hideParent = ParentHidingHostPurePkJniClassLoader(sourceLoader)

        // 1. Android / Dalvik exclusion must return false before any host lookup and record no host failure.
        val origVmName = System.getProperty("java.vm.name")
        try {
            System.setProperty("java.vm.name", "Dalvik")
            val dalvikLoader = IsolatedCoreRuntimeClassLoader(source = sourceLoader, parent = hideParent)
            val dalvikRuntime = dalvikLoader.loadClass("com.noop.core.CoreRuntime")
            val dalvikInstance = dalvikRuntime.getField("INSTANCE").get(null)

            val available = dalvikRuntime.getMethod("getPureAvailable").invoke(dalvikInstance) as Boolean
            val definingOwner = dalvikRuntime.getMethod("hostPureJniDefiningClassForTest").invoke(dalvikInstance)
            val lastFailure = dalvikRuntime.getMethod("getLastHostLoadFailure").invoke(dalvikInstance)
            val rawRefusal = dalvikRuntime
                .getMethod("callPure", String::class.java, String::class.java)
                .invoke(dalvikInstance, "pk.steadyState", "{}") as String

            assertFalse(available)
            assertNull(definingOwner)
            assertNull(lastFailure)
            assertEquals("""{"error":"coreNotLoaded"}""", rawRefusal)
        } finally {
            restoreSystemProperty("java.vm.name", origVmName)
        }

        // 2. Host load failure must record exact first failure cause and surface it in error JSON ("error", "said", "detail").
        val emptyDir = Files.createTempDirectory("corepk-missing-pkg").toFile()
        val origUserDir = System.getProperty("user.dir")
        try {
            System.setProperty("user.dir", emptyDir.absolutePath)
            val failLoader = IsolatedCoreRuntimeClassLoader(source = sourceLoader, parent = hideParent)
            val failRuntime = failLoader.loadClass("com.noop.core.CoreRuntime")
            val failInstance = failRuntime.getField("INSTANCE").get(null)

            val available = failRuntime.getMethod("getPureAvailable").invoke(failInstance) as Boolean
            val failure = failRuntime.getMethod("getLastHostLoadFailure").invoke(failInstance) as? String
            val rawError = failRuntime
                .getMethod("callPure", String::class.java, String::class.java)
                .invoke(failInstance, "pk.steadyState", "{}") as String

            assertFalse(available)
            assertNotNull("Expected non-null first-failure diagnostic when Package.swift is absent", failure)
            assertTrue("Diagnostic must include exception class name: $failure", failure!!.contains("java.lang.IllegalStateException"))
            assertTrue("Diagnostic must name missing Package.swift: $failure", failure.contains("Package.swift"))

            val errJson = JSONObject(rawError)
            assertEquals("coreNotLoaded: $failure", errJson.getString("error"))
            assertEquals(failure, errJson.getString("said"))
            assertEquals(failure, errJson.getString("detail"))
        } finally {
            restoreSystemProperty("user.dir", origUserDir)
            emptyDir.deleteRecursively()
        }

        // Shared host JNI owner remains intact and operational after isolated failure probe.
        assertTrue(CorePk.available)
        assertEquals(3_888_000L, CorePk.recommendedLookbackSec(5.5))
    }

    private fun restoreSystemProperty(key: String, value: String?) {
        if (value == null) System.clearProperty(key) else System.setProperty(key, value)
    }
}

/**
 * Child [ClassLoader] that redefines `:ble-native` `CoreRuntime` / `HostPurePkJni` bytecode in its own loader space
 * while delegating parent resolution to [parent] and all non-reloaded framework/library classes to [source].
 */
private class IsolatedCoreRuntimeClassLoader(
    private val source: ClassLoader,
    parent: ClassLoader?,
) : ClassLoader(parent) {
    override fun loadClass(name: String, resolve: Boolean): Class<*> {
        val reload = name.startsWith("com.noop.core.CoreRuntime") ||
            name.startsWith("com.noop.core.HostPurePkJni") ||
            name.startsWith("com.noop.core.SwiftCore") ||
            name.startsWith("com.noop.core.CoreShadow") ||
            name.startsWith("com.noop.core.CoreStoreLatch") ||
            name.startsWith("com.noop.core.CoreReader")
        if (!reload) {
            return source.loadClass(name)
        }
        return synchronized(this) {
            findLoadedClass(name) ?: run {
                val path = name.replace('.', '/') + ".class"
                val bytes = requireNotNull(source.getResourceAsStream(path)) { "Missing class resource $path" }
                    .use { it.readBytes() }
                defineClass(name, bytes, 0, bytes.size)
            }
        }.also { if (resolve) resolveClass(it) }
    }
}

/**
 * Parent [ClassLoader] stub that hides `com.noop.core.HostPurePkJni*` so an [IsolatedCoreRuntimeClassLoader] acts as
 * an independent root defining loader without mutating the test worker's shared loaded `HostPurePkJni`.
 */
private class ParentHidingHostPurePkJniClassLoader(
    private val fallback: ClassLoader,
) : ClassLoader(null) {
    override fun loadClass(name: String, resolve: Boolean): Class<*> {
        if (name.startsWith("com.noop.core.HostPurePkJni")) {
            throw ClassNotFoundException(name)
        }
        return fallback.loadClass(name)
    }
}

/**
 * Shared witness resolved in the Gradle worker's root test [ClassLoader] so plain JUnit tests and multiple distinct
 * Robolectric `SandboxClassLoader` configurations prove they all delegate to the exact same `Class<HostPurePkJni>`.
 */
object CorePkSandboxWitness {
    private val seenLoaders: MutableSet<ClassLoader> =
        Collections.synchronizedSet(Collections.newSetFromMap(IdentityHashMap()))
    private val seenDefiningOwners: MutableSet<Class<*>> =
        Collections.synchronizedSet(Collections.newSetFromMap(IdentityHashMap()))
    private val robolectricLoadersByTag: MutableMap<String, ClassLoader> =
        Collections.synchronizedMap(HashMap())

    @JvmStatic
    fun recordAndSnapshot(tag: String, callerLoader: ClassLoader, definingOwner: Class<*>): IntArray {
        seenLoaders.add(callerLoader)
        seenDefiningOwners.add(definingOwner)
        if (tag.startsWith("robolectric:")) {
            robolectricLoadersByTag[tag] = callerLoader
        }
        val distinctRobolectricLoaders = Collections.newSetFromMap(IdentityHashMap<ClassLoader, Boolean>()).apply {
            addAll(robolectricLoadersByTag.values)
        }
        return intArrayOf(
            seenLoaders.size,
            seenDefiningOwners.size,
            robolectricLoadersByTag.size,
            distinctRobolectricLoaders.size,
        )
    }
}

class CorePkSandboxMarkerAlpha
class CorePkSandboxMarkerBeta

@Implements(CorePkSandboxMarkerAlpha::class, isInAndroidSdk = false)
class CorePkSandboxShadowAlpha

@Implements(CorePkSandboxMarkerBeta::class, isInAndroidSdk = false)
class CorePkSandboxShadowBeta

/**
 * Exercises two genuinely distinct Robolectric `SandboxClassLoader` instances in a single Gradle worker (forced via
 * distinct custom `@Implements` shadow configurations) and proves both sandboxes delegate `System.load` and JNI
 * `call` to the same ancestor defining `HostPurePkJni` class rather than falling back to local sandbox loading.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class CorePkRobolectricMultiSandboxTest {

    @After
    fun tearDown() {
        CorePk.callSeam = null
        CoreRuntime.setHostPureJniEnabledForTest(true)
    }

    @Test
    @Config(shadows = [CorePkSandboxShadowAlpha::class])
    fun robolectricSandboxAlphaSharesAncestorDefiningHostJniAndAnswersPkOps() {
        verifyRealRobolectricSandboxSharing("robolectric:alpha")
    }

    @Test
    @Config(shadows = [CorePkSandboxShadowBeta::class])
    fun robolectricSandboxBetaUsesDistinctSandboxLoaderAndSameAncestorDefiningHostJni() {
        verifyRealRobolectricSandboxSharing("robolectric:beta")
    }

    private fun verifyRealRobolectricSandboxSharing(tag: String) {
        val sandboxLoader = requireNotNull(CoreRuntime::class.java.classLoader)
        assertTrue(
            "expected Robolectric SandboxClassLoader subtype, got ${sandboxLoader.javaClass.name}",
            org.robolectric.internal.bytecode.SandboxClassLoader::class.java.isInstance(sandboxLoader),
        )
        val parentLoader = requireNotNull(sandboxLoader.parent)

        assertTrue("Host pure JNI failed in $tag: ${CoreRuntime.lastHostLoadFailure}", CorePk.available)
        assertNull("Expected null lastHostLoadFailure in $tag", CoreRuntime.lastHostLoadFailure)

        val definingOwner = requireNotNull(CoreRuntime.hostPureJniDefiningClassForTest())
        val sandboxLocalHostJni = Class.forName("com.noop.core.HostPurePkJni", false, sandboxLoader)
        val ancestorHostJni = Class.forName("com.noop.core.HostPurePkJni", false, parentLoader)

        assertNotSame("$tag must not fall back to SandboxClassLoader-local HostPurePkJni", sandboxLocalHostJni, definingOwner)
        assertNotSame("$tag defining owner must live in ancestor ClassLoader", sandboxLoader, definingOwner.classLoader)
        assertSame("$tag must resolve ancestor HostPurePkJni as its defining owner", ancestorHostJni, definingOwner)

        val rootWitnessClass = Class.forName("com.noop.core.CorePkSandboxWitness", true, parentLoader)
        val counts = rootWitnessClass
            .getMethod("recordAndSnapshot", String::class.java, ClassLoader::class.java, Class::class.java)
            .invoke(null, tag, sandboxLoader, definingOwner) as IntArray

        assertEquals("All sandboxes and plain JVM tests must share exactly 1 defining HostPurePkJni Class", 1, counts[1])
        assertEquals(
            "Each distinct Robolectric shadow config must allocate a distinct SandboxClassLoader",
            counts[2],
            counts[3],
        )

        // End-to-end JNI execution inside this Robolectric sandbox
        val t0800 = 1_760_000_000L
        val dose = listOf(PkDoseInput("c1", "caffeine", DoseQuantity(150.0, DoseUnit.MG), t0800, fedState = FedState.FASTED))
        val curve = PkEngine.evaluateCurve(
            compound = ClinicalCatalog.CAFFEINE,
            doses = dose,
            startEpochSec = t0800,
            endEpochSec = t0800 + 8L * 3_600L,
            stepSec = 3_600L,
        ) as PkCurveResult.SystemicMassCurve
        assertEquals(55.5712, curve.points.last().centralCanonical, 1e-2)

        val bedtime = requireNotNull(
            PkCoreAdapter.assessCaffeineAtBedtimeBateman(
                doses = listOf(DoseEvent("c1", "caffeine", "Caffeine", 150.0, t0800, 5.5, fedState = FedState.FASTED)),
                bedtimeEpochSec = t0800 + 15L * 3_600L,
            ),
        )
        assertEquals(CaffeineRiskTier.LOW, bedtime.base.riskTier)
        assertEquals(23.00, bedtime.base.residualMgAtBedtime, 0.05)
    }
}
