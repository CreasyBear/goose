package com.noop.ui.goose

import com.noop.biohack.BiomarkerPanel
import com.noop.biohack.BiomarkerReading
import com.noop.biohack.DoseEvent
import com.noop.biohack.InMemoryBiohackStore
import com.noop.biohack.PkNocturnalSleepRaw
import com.noop.biohack.PkSnapshotLoader
import com.noop.biohack.PkTelemetrySource
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.DoseWikiCatalogParser
import com.noop.biohack.pk.MultiCompoundYAxisMode
import com.noop.biohack.pk.PkBodyContext
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.PkCurveResult
import com.noop.biohack.pk.PkEthanolModel
import com.noop.biohack.pk.PkForecast
import com.noop.biohack.pk.PkProvenanceTier
import com.noop.biohack.pk.Route
import com.noop.biohack.pk.TitrationStep
import com.noop.biohack.pk.UnitFamily
import com.noop.core.CoreRead
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * Lane 3 falsifier & UI presentation test suite (`PK-F09`, `PK-F12`, `PK-F14`, `PK-F15`):
 * - `PK-F12`: 6-week GLP-1 lookback produces exact non-zero steady-state left edge on 30d/90d overlay.
 * - Single-compound exact units (`mg`/`µg`/`g/dL`) vs. non-stacked multi-compound `% of Peak` mode.
 * - 24h scrub hit math and formatted monospace cursor readout (`"14:45 · 173 mg active · 3 mg depot ..."`).
 * - Conservative ethanol clearance disclaimer (`"Population estimate — not a sobriety or driving test."`).
 * - Honest Creatine saturation & Tissue-Store / Homeostatic refusal cards.
 * - Confirmed-only schedule history vs. optional 14-day dashed forecast tail (`"Projected if adherent"`).
 * - `PK-F09`: Static epistemic copy & architectural guard over all Lane 3 PK UI Kotlin sources.
 */
class GoosePkModelsAndEpistemicTest {

    private class FakeTelemetry(
        private val body: PkBodyContext = PkBodyContext(weightKg = 75.0, sex = "male"),
        private val meals: List<Long> = emptyList(),
        private val rhr: Map<String, Double> = emptyMap(),
        private val hrv: Map<String, Double> = emptyMap(),
        private val sleep: PkNocturnalSleepRaw? = null,
    ) : PkTelemetrySource {
        override fun readBodyContext(): PkBodyContext = body
        override fun readMealEpochsForDays(dayKeys: List<String>): List<Long> = meals
        override fun readDailySeries(metric: CoreRead.Metric, fromDayIso: String, toDayIso: String): Map<String, Double> =
            when (metric) {
                CoreRead.Metric.RestingHr -> rhr
                CoreRead.Metric.Hrv -> hrv
                else -> emptyMap()
            }
        override fun readNocturnalSleepAndHr(day: LocalDate, zone: ZoneId): PkNocturnalSleepRaw? = sleep
    }

    private fun locateGooseDir(): File {
        val candidates = listOf(
            File("src/main/java/com/noop/ui/goose"),
            File("app/src/main/java/com/noop/ui/goose"),
            File("android/app/src/main/java/com/noop/ui/goose"),
            File("noop-android/android/app/src/main/java/com/noop/ui/goose"),
        )
        return requireNotNull(candidates.firstOrNull { it.isDirectory }) {
            "Unable to locate com/noop/ui/goose directory"
        }
    }

    @Test
    fun singleCompoundExactUnitsVsMultiCompoundNormalizedPctOfPeakAndScrubReadout() = runBlocking {
        val zone = ZoneOffset.UTC
        val day = LocalDate.of(2026, 12, 1)
        val store = InMemoryBiohackStore()

        // V02 stacked caffeine: 150 mg @ 08:00 + 120 mg @ 14:00 -> 14:45 central ~173.1 mg, depot ~2.7 mg
        val t0800 = day.atTime(8, 0).atZone(zone).toEpochSecond()
        val t1400 = day.atTime(14, 0).atZone(zone).toEpochSecond()
        store.logDose(
            createDoseEventForSpec(
                id = "c1",
                spec = PkCompoundCatalog.CAFFEINE,
                quantity = DoseQuantity(150.0, DoseUnit.MG),
                takenAtEpochSec = t0800,
            ),
        )
        store.logDose(
            createDoseEventForSpec(
                id = "c2",
                spec = PkCompoundCatalog.CAFFEINE,
                quantity = DoseQuantity(120.0, DoseUnit.MG),
                takenAtEpochSec = t1400,
            ),
        )

        val loader = PkSnapshotLoader(store, FakeTelemetry(), Dispatchers.Unconfined)
        val singleSnap = loader.load24hSnapshot(day = day, zone = zone, stepSec = 900L)
        val singleModel = buildPk24hChartModel(singleSnap, emptySet(), zone)

        assertEquals(MultiCompoundYAxisMode.EXACT_SINGLE_COMPOUND, singleModel.yAxisMode)
        assertEquals("mg", singleModel.yAxisUnitLabel)
        assertEquals(1, singleModel.series.size)
        assertTrue("Caffeine 50 mg & 100 mg reference lines expected", singleModel.referenceLines.size >= 2)
        assertNotNull("Clear-by header label expected", singleModel.headerClearByLabel)
        assertTrue(singleModel.headerClearByLabel!!.contains("Clear <50 mg by"))

        // Scrub index at 14:45 (14 * 4 + 3 = 59 for 15-min steps starting at 00:00)
        val idx1445 = singleModel.sampleEpochs.indexOf(day.atTime(14, 45).atZone(zone).toEpochSecond())
        assertTrue("Expected 14:45 sample epoch", idx1445 >= 0)
        val readout = build24hScrubReadout(singleModel, singleSnap, idx1445, zone)
        assertNotNull(readout)
        assertEquals("14:45", readout!!.timeLabel)
        assertTrue("Expected '173 mg active' in ${readout.formattedLine}", readout.formattedLine.contains("173 mg active"))
        assertTrue("Expected depot in ${readout.formattedLine}", readout.formattedLine.contains("depot"))
        assertTrue("Expected clear-by in ${readout.formattedLine}", readout.formattedLine.contains("Clear <50 mg by"))

        // Add L-Theanine 200 mg @ 10:00 -> 2+ kinetic compounds automatically switch to non-stacked % of Peak
        store.logDose(
            createDoseEventForSpec(
                id = "th1",
                spec = PkCompoundCatalog.L_THEANINE,
                quantity = DoseQuantity(200.0, DoseUnit.MG),
                takenAtEpochSec = day.atTime(10, 0).atZone(zone).toEpochSecond(),
            ),
        )
        val multiSnap = loader.load24hSnapshot(day = day, zone = zone, stepSec = 900L)
        val multiModel = buildPk24hChartModel(multiSnap, emptySet(), zone)
        assertEquals(MultiCompoundYAxisMode.NORMALIZED_PCT_OF_PEAK, multiModel.yAxisMode)
        assertEquals("% peak", multiModel.yAxisUnitLabel)
        assertEquals(2, multiModel.series.size)
        assertEquals(100.0, multiModel.yMax, 1e-6)
        assertTrue(multiModel.series.all { s -> s.centralPoints.all { it.second in 0.0..100.0 } })

        // Filtering down to 1 chip switches back to exact units
        val filteredSingle = buildPk24hChartModel(multiSnap, setOf(PkCompoundCatalog.CAFFEINE.id), zone)
        assertEquals(MultiCompoundYAxisMode.EXACT_SINGLE_COMPOUND, filteredSingle.yAxisMode)
        assertEquals("mg", filteredSingle.yAxisUnitLabel)
    }

    @Test
    fun pkF12_sixWeekGlp1LookbackPreservesNonZeroLeftEdgeAndSeparatesConfirmedHistoryFromForecastTail() = runBlocking {
        val endDay = LocalDate.of(2026, 12, 1)
        val startDay = endDay.minusDays(29) // 30-day window
        val store = InMemoryBiohackStore()

        // Seed 6 prior weekly doses of Semaglutide SC 0.5 mg BEFORE startDay + weekly doses inside window
        // with step-up to 1.0 mg mid-window
        val firstDoseDay = startDay.minusDays(42)
        var d = firstDoseDay
        var idx = 0
        while (!d.isAfter(endDay)) {
            val isStepUp = !d.isBefore(startDay.plusDays(14))
            val doseMg = if (isStepUp) 1.0 else 0.5
            store.logDose(
                createDoseEventForSpec(
                    id = "sema_$idx",
                    spec = PkCompoundCatalog.SEMAGLUTIDE_SC,
                    quantity = DoseQuantity(doseMg, DoseUnit.MG),
                    takenAtEpochSec = d.atTime(8, 0).atZone(ZoneOffset.UTC).toEpochSecond(),
                ),
            )
            idx++
            d = d.plusDays(7)
        }

        // Active schedule for optional 14-day dashed forecast tail ("Projected if adherent")
        val schedule = DoseSchedule(
            id = "sched_sema",
            compoundId = PkCompoundCatalog.SEMAGLUTIDE_SC.id,
            startEpochSec = firstDoseDay.atTime(8, 0).atZone(ZoneOffset.UTC).toEpochSecond(),
            active = true,
            steps = listOf(
                TitrationStep(0, DoseQuantity(0.5, DoseUnit.MG), 168.0, 56, "0.5 mg weekly"),
                TitrationStep(1, DoseQuantity(1.0, DoseUnit.MG), 168.0, 28, "1.0 mg weekly"),
            ),
            route = Route.SUBCUTANEOUS,
        )
        store.upsertSchedule(schedule)

        val rhrSeries = (0 until 30).associate { offset ->
            startDay.plusDays(offset.toLong()).toString() to (52.0 + if (offset >= 14) 3.2 else 0.0)
        }
        val hrvSeries = (0 until 30).associate { offset ->
            startDay.plusDays(offset.toLong()).toString() to (66.0 - if (offset >= 14) 5.5 else 0.0)
        }

        val loader = PkSnapshotLoader(store, FakeTelemetry(rhr = rhrSeries, hrv = hrvSeries), Dispatchers.Unconfined)
        val snap = loader.loadBiometricOverlay(
            compoundId = PkCompoundCatalog.SEMAGLUTIDE_SC.id,
            endDay = endDay,
            windowDays = 30,
            includeForecast = true,
        )
        assertNotNull(snap)

        // PK-F12: Left edge at windowStart MUST be non-zero steady-state trough (~0.46+ mg), NOT 0.0!
        val modelWithForecast = buildPkOverlayChartModel(snap!!, PkBiometricMetric.RHR, showForecast = true)
        assertTrue(
            "PK-F12: Expected non-zero left-edge trough from 6-week lookback, got ${modelWithForecast.days.first().pkTroughCanonical}",
            modelWithForecast.days.first().pkTroughCanonical > 0.35,
        )
        assertTrue(modelWithForecast.hasSteadyStateCarryoverAtStart)

        // Confirmed history sits strictly in [0, historyEndXFraction]; forecast sits strictly in (historyEndXFraction, 1]
        assertTrue(modelWithForecast.showForecastTail)
        assertEquals(PkForecast.PROJECTED_ADHERENT_LABEL, modelWithForecast.forecastLabel)
        assertTrue(modelWithForecast.historyEndXFraction < 0.95f)
        assertTrue(modelWithForecast.forecastPoints.isNotEmpty())
        assertTrue(modelWithForecast.titrationMarkers.isNotEmpty())

        // Scrubbing inside forecast region reports isProjected = true + "Projected if adherent"
        val forecastReadout = buildOverlayScrubReadout(modelWithForecast, 0.98f)
        assertNotNull(forecastReadout)
        assertTrue(forecastReadout!!.isProjected)
        assertTrue(forecastReadout.primaryLine.contains("Projected if adherent"))
        assertNull(forecastReadout.biometricYValue)

        // Turning forecast OFF hides projected tail completely (history spans full 0..1)
        val modelHistoryOnly = buildPkOverlayChartModel(snap, PkBiometricMetric.HRV, showForecast = false)
        assertFalse(modelHistoryOnly.showForecastTail)
        assertEquals(1f, modelHistoryOnly.historyEndXFraction, 1e-6f)
        assertTrue(modelHistoryOnly.forecastPoints.isEmpty())
    }

    @Test
    fun ethanolConservativeDisclaimerAndNonKineticTissueHonestyCardsAreEnforced() = runBlocking {
        val zone = ZoneOffset.UTC
        val day = LocalDate.of(2026, 12, 1)
        val store = InMemoryBiohackStore()

        // 2 US standard drinks (28 g ethanol) @ 19:00 for 75 kg male -> conservative clear by 23:00
        store.logDose(
            createDoseEventForSpec(
                id = "eth1",
                spec = PkCompoundCatalog.ETHANOL,
                quantity = DoseQuantity(28.0, DoseUnit.G),
                takenAtEpochSec = day.atTime(19, 0).atZone(zone).toEpochSecond(),
            ),
        )
        // Creatine 5 g daily for 14 days
        for (offset in 0 until 14) {
            store.logDose(
                createDoseEventForSpec(
                    id = "cr_$offset",
                    spec = PkCompoundCatalog.CREATINE_MONOHYDRATE,
                    quantity = DoseQuantity(5.0, DoseUnit.G),
                    takenAtEpochSec = day.minusDays(offset.toLong()).atTime(8, 0).atZone(zone).toEpochSecond(),
                ),
            )
        }
        // Vitamin D3 2000 IU (ACTIVITY family) + Magnesium Bisglycinate 200 mg
        store.logDose(
            createDoseEventForSpec(
                id = "vd1",
                spec = PkCompoundCatalog.VITAMIN_D3,
                quantity = DoseQuantity(2000.0, DoseUnit.IU),
                takenAtEpochSec = day.atTime(8, 0).atZone(zone).toEpochSecond(),
            ),
        )
        store.logDose(
            createDoseEventForSpec(
                id = "mg1",
                spec = PkCompoundCatalog.MAGNESIUM_GLYCINATE,
                quantity = DoseQuantity(200.0, DoseUnit.MG),
                takenAtEpochSec = day.atTime(21, 0).atZone(zone).toEpochSecond(),
            ),
        )
        store.saveBiomarkerPanel(
            BiomarkerPanel(
                panelId = "p1",
                date = "2026-11-15",
                labName = "Ref Lab",
                readings = listOf(BiomarkerReading("vitamin_d", "Vitamin D", 64.0, "ng/mL", "2026-11-15")),
            ),
        )

        val loader = PkSnapshotLoader(store, FakeTelemetry(), Dispatchers.Unconfined)
        val snap = loader.load24hSnapshot(day = day, zone = zone, stepSec = 900L)
        val chart = buildPk24hChartModel(snap, emptySet(), zone)

        // Only Ethanol appears on the 24h kinetic plot; Creatine / Vit D3 / Mg are refused from plasma decay!
        assertEquals(1, chart.series.size)
        assertEquals(PkCompoundCatalog.ETHANOL.id, chart.series.single().compoundId)
        assertEquals("g/dL", chart.yAxisUnitLabel)
        assertEquals(PkEthanolModel.EPISTEMIC_DISCLAIMER, chart.ethanolDisclaimer)
        assertTrue(chart.headerClearByLabel!!.contains("Cleared by 23:00"))

        val linked = mapOf(
            PkCompoundCatalog.VITAMIN_D3.id to BiomarkerReading("vitamin_d", "Vitamin D", 64.0, "ng/mL", "2026-11-15"),
        )
        val cards = buildPkHonestyCards(snap.allCompounds, snap.curvesByCompoundId, snap.todayDoses, linked, zone)
        val creatineCard = cards.firstOrNull { it.kind == PkHonestyCardKind.CREATINE_SATURATION }
        val vitDCard = cards.firstOrNull { it.kind == PkHonestyCardKind.TISSUE_STORE }
        val mgCard = cards.firstOrNull { it.kind == PkHonestyCardKind.HOMEOSTATIC_INTAKE }
        val ethCard = cards.firstOrNull { it.kind == PkHonestyCardKind.ETHANOL_SATURABLE }

        assertNotNull(creatineCard)
        assertTrue(creatineCard!!.headline.contains("muscle saturation"))
        assertNotNull(vitDCard)
        assertTrue(vitDCard!!.headline.contains("64 ng/mL"))
        assertTrue(vitDCard.footer.contains("No acute plasma half-life"))
        assertNotNull(mgCard)
        assertTrue(mgCard!!.headline.contains("absorption window"))
        assertNotNull(ethCard)
        assertTrue(ethCard!!.detail.contains("not a sobriety"))
    }

    @Test
    fun customCompoundValidationAndBodyLoadRouteSerializationRoundTrip() {
        val valid = validateCustomCompoundDraft(
            name = "Theobromine",
            unitFamily = UnitFamily.MASS,
            defaultUnit = DoseUnit.MG,
            defaultAmountText = "100",
            modelChoice = CustomCompoundModelChoice.BATEMAN_1COMP,
            tmaxHoursText = "2.5",
            halfLifeHoursText = "7.0",
            bioavailabilityText = "0.95",
        )
        assertTrue(valid.isValid)
        assertNotNull(valid.spec)
        assertEquals(PkProvenanceTier.USER_CUSTOM, valid.spec!!.provenance.sourceTier)
        assertTrue(valid.solverSummary!!.contains("ka "))

        val crossFamilyInvalid = validateCustomCompoundDraft(
            name = "BadUnit",
            unitFamily = UnitFamily.ACTIVITY,
            defaultUnit = DoseUnit.MG,
            defaultAmountText = "50",
            modelChoice = CustomCompoundModelChoice.HOMEOSTATIC_NON_KINETIC,
            tmaxHoursText = "1.0",
            halfLifeHoursText = "4.0",
            bioavailabilityText = "1.0",
        )
        assertFalse(crossFamilyInvalid.isValid)
        assertNull(crossFamilyInvalid.spec)

        // GooseRoute.BodyLoadPk serialization preserves tab cleanly across process recreation
        for (tab in GoosePkTab.entries) {
            val route = GooseRoute.BodyLoadPk(initialTab = tab)
            val encoded = encodeRoute(route)
            assertNotNull(encoded)
            val decoded = decodeRoute(encoded!!, emptyList())
            assertEquals(route, decoded)
        }
    }

    @Test
    fun m4_customNonMassIuAndMlBatemanCompoundsPreserveUnitFamilyIn24hAndOverlayReadouts() = runBlocking {
        val zone = ZoneOffset.UTC
        val day = LocalDate.of(2026, 12, 1)

        // 1. Custom ACTIVITY (IU) Bateman kinetic compound: 2000 IU @ 08:00
        val iuSpec = validateCustomCompoundDraft(
            name = "Custom Activity Factor",
            unitFamily = UnitFamily.ACTIVITY,
            defaultUnit = DoseUnit.IU,
            defaultAmountText = "2000",
            modelChoice = CustomCompoundModelChoice.BATEMAN_1COMP,
            tmaxHoursText = "1.0",
            halfLifeHoursText = "6.0",
            bioavailabilityText = "1.0",
        ).spec!!
        val iuStore = InMemoryBiohackStore()
        iuStore.upsertCustomCompound(iuSpec)
        iuStore.logDose(
            createDoseEventForSpec(
                id = "iu_1",
                spec = iuSpec,
                quantity = DoseQuantity(2000.0, DoseUnit.IU),
                takenAtEpochSec = day.atTime(8, 0).atZone(zone).toEpochSecond(),
            ),
        )
        iuStore.upsertSchedule(
            DoseSchedule(
                id = "sched_iu",
                compoundId = iuSpec.id,
                startEpochSec = day.atTime(8, 0).atZone(zone).toEpochSecond(),
                active = true,
                steps = listOf(TitrationStep(0, DoseQuantity(2000.0, DoseUnit.IU), 24.0, 28, "2000 IU daily")),
            ),
        )
        val iuLoader = PkSnapshotLoader(iuStore, FakeTelemetry(), Dispatchers.Unconfined)
        val iuSnap24 = iuLoader.load24hSnapshot(day = day, zone = zone, stepSec = 900L)
        val iuModel24 = buildPk24hChartModel(iuSnap24, emptySet(), zone)
        assertEquals("IU", iuModel24.yAxisUnitLabel)
        val iuPeakIdx = iuModel24.sampleEpochs.indexOf(day.atTime(9, 0).atZone(zone).toEpochSecond())
        val iuReadout24 = build24hScrubReadout(iuModel24, iuSnap24, iuPeakIdx, zone)!!
        assertTrue("Expected IU unit in 24h readout: ${iuReadout24.formattedLine}", iuReadout24.formattedLine.contains("IU active"))
        assertFalse("Must never mislabel IU as g/mg/µg: ${iuReadout24.formattedLine}", iuReadout24.formattedLine.contains(" g "))
        assertFalse("Must never mislabel IU as mg: ${iuReadout24.formattedLine}", iuReadout24.formattedLine.contains(" mg "))

        val iuOverlaySnap = iuLoader.loadBiometricOverlay(iuSpec.id, day, windowDays = 30, includeForecast = true)!!
        val iuOverlayModel = buildPkOverlayChartModel(iuOverlaySnap, PkBiometricMetric.RHR, showForecast = true)
        val iuHistoryReadout = buildOverlayScrubReadout(iuOverlayModel, iuOverlayModel.historyEndXFraction)!!
        assertTrue("Expected IU in overlay history readout: ${iuHistoryReadout.primaryLine}", iuHistoryReadout.primaryLine.contains("IU peak"))
        val iuForecastReadout = buildOverlayScrubReadout(iuOverlayModel, 0.98f)!!
        assertTrue("Expected IU in overlay forecast readout: ${iuForecastReadout.primaryLine}", iuForecastReadout.primaryLine.contains("IU est."))

        // 2. Custom VOLUME (mL) Bateman kinetic compound: 0.5 mL @ 08:00 (would mislabel as 500 µg under formatMassCanonical)
        val mlSpec = validateCustomCompoundDraft(
            name = "Custom Volume Extract",
            unitFamily = UnitFamily.VOLUME,
            defaultUnit = DoseUnit.ML,
            defaultAmountText = "0.5",
            modelChoice = CustomCompoundModelChoice.BATEMAN_1COMP,
            tmaxHoursText = "1.0",
            halfLifeHoursText = "4.0",
            bioavailabilityText = "1.0",
        ).spec!!
        val mlStore = InMemoryBiohackStore()
        mlStore.upsertCustomCompound(mlSpec)
        mlStore.logDose(
            createDoseEventForSpec(
                id = "ml_1",
                spec = mlSpec,
                quantity = DoseQuantity(0.5, DoseUnit.ML),
                takenAtEpochSec = day.atTime(8, 0).atZone(zone).toEpochSecond(),
            ),
        )
        val mlLoader = PkSnapshotLoader(mlStore, FakeTelemetry(), Dispatchers.Unconfined)
        val mlSnap24 = mlLoader.load24hSnapshot(day = day, zone = zone, stepSec = 900L)
        val mlModel24 = buildPk24hChartModel(mlSnap24, emptySet(), zone)
        assertEquals("mL", mlModel24.yAxisUnitLabel)
        val mlPeakIdx = mlModel24.sampleEpochs.indexOf(day.atTime(9, 0).atZone(zone).toEpochSecond())
        val mlReadout24 = build24hScrubReadout(mlModel24, mlSnap24, mlPeakIdx, zone)!!
        assertTrue("Expected mL unit in 24h readout: ${mlReadout24.formattedLine}", mlReadout24.formattedLine.contains("mL active"))
        assertFalse("Must never mislabel mL as µg: ${mlReadout24.formattedLine}", mlReadout24.formattedLine.contains("µg"))

        val mlOverlaySnap = mlLoader.loadBiometricOverlay(mlSpec.id, day, windowDays = 30, includeForecast = false)!!
        val mlOverlayModel = buildPkOverlayChartModel(mlOverlaySnap, PkBiometricMetric.RHR, showForecast = false)
        val mlOverlayReadout = buildOverlayScrubReadout(mlOverlayModel, 1.0f)!!
        assertTrue("Expected mL in overlay readout: ${mlOverlayReadout.primaryLine}", mlOverlayReadout.primaryLine.contains("mL peak"))
    }

    @Test
    fun l4_caffeine85mgPeakNeverClamps100mgReferenceLineToTopBorder() = runBlocking {
        val zone = ZoneOffset.UTC
        val day = LocalDate.of(2026, 12, 1)
        val store = InMemoryBiohackStore()
        // 95 mg oral caffeine -> Bateman peak ~85.57 mg (inside [80, 89.2) mg window where 100 mg line is shown)
        store.logDose(
            createDoseEventForSpec(
                id = "caf_95",
                spec = PkCompoundCatalog.CAFFEINE,
                quantity = DoseQuantity(95.0, DoseUnit.MG),
                takenAtEpochSec = day.atTime(8, 0).atZone(zone).toEpochSecond(),
            ),
        )
        val loader = PkSnapshotLoader(store, FakeTelemetry(), Dispatchers.Unconfined)
        val snap = loader.load24hSnapshot(day = day, zone = zone, stepSec = 900L)
        val model = buildPk24hChartModel(snap, emptySet(), zone)

        val peak = model.series.single().peakDisplayValue
        assertTrue("Expected peak near 85 mg, got $peak", peak in 80.0..89.0)
        val highRef = model.referenceLines.firstOrNull { it.value == 100.0 }
        assertNotNull("Expected 100 mg high-risk reference line", highRef)
        assertTrue(
            "L4: yMax (${model.yMax}) must strictly exceed 100 mg reference line so it never clamps to top border",
            model.yMax > highRef!!.value + 5.0,
        )
    }

    @Test
    fun m2_canonicalAliasResolutionMapsLegacyAliasesAndPreservesCustomIds() {
        assertEquals(PkCompoundCatalog.MELATONIN_IR.id, resolveCanonicalPkCompoundId("melatonin"))
        assertEquals(PkCompoundCatalog.CREATINE_MONOHYDRATE.id, resolveCanonicalPkCompoundId("creatine"))
        assertEquals(PkCompoundCatalog.ETHANOL.id, resolveCanonicalPkCompoundId("alcohol"))
        assertEquals(PkCompoundCatalog.SEMAGLUTIDE_SC.id, resolveCanonicalPkCompoundId("ozempic"))
        assertEquals(PkCompoundCatalog.VITAMIN_D3.id, resolveCanonicalPkCompoundId("vitamin_d"))
        assertEquals("custom_theobromine", resolveCanonicalPkCompoundId("custom_theobromine"))
        assertNull(resolveCanonicalPkCompoundId("   "))
        assertNull(resolveCanonicalPkCompoundId(null))
    }

    @Test
    fun pkF09_and_pkF14_pkUiSourcesPassEpistemicCopyDrawCacheAndLazyColumnGuards() {
        val gooseDir = locateGooseDir()
        val pkUiFiles = listOf(
            "GoosePkLuminanceMath.kt",
            "GoosePkLuminanceStrip.kt",
            "GoosePkVerticalWaterfallMath.kt",
            "GoosePkVerticalWaterfall.kt",
            "GoosePkModels.kt",
            "GooseUnifiedDayProfileChart.kt",
            "GooseUnifiedDayProfileMath.kt",
            "GooseLongitudinalOverlayMath.kt",
            "GoosePkDoseSheet.kt",
            "GoosePkScreen.kt",
            "GooseTimingComponents.kt",
        )

        val forbiddenEpistemicPatterns = listOf(
            Regex("""safe\s+to\s+drive""", RegexOption.IGNORE_CASE),
            Regex("""legal\s+to\s+drive""", RegexOption.IGNORE_CASE),
            Regex("""sobriety\s+confirmed""", RegexOption.IGNORE_CASE),
            Regex("""\btake\s+\d+\s*(mg|mcg|µg|g|iu)\b""", RegexOption.IGNORE_CASE),
            Regex("""0\.6x|1\.8x""", RegexOption.IGNORE_CASE),
            Regex("""\btap\s+to\b""", RegexOption.IGNORE_CASE),
            Regex("""\bscrub\s+trace\b""", RegexOption.IGNORE_CASE),
        )

        for (fileName in pkUiFiles) {
            val file = File(gooseDir, fileName)
            assertTrue("Expected PK UI file $fileName to exist", file.isFile)
            val src = file.readText(Charsets.UTF_8)
            for (rx in forbiddenEpistemicPatterns) {
                assertFalse(
                    "PK-F09 epistemic violation in $fileName matching '${rx.pattern}'",
                    rx.containsMatchIn(src),
                )
            }
        }

        // PK-F14 + H1: Verify drawWithCache is wrapped inside remember(...) and scrubHolder is stable (unkeyed remember)
        val unifiedSrc = File(gooseDir, "GooseUnifiedDayProfileChart.kt").readText(Charsets.UTF_8)
        assertTrue(unifiedSrc.contains("val staticPlotModifier = remember("))
        assertTrue(unifiedSrc.contains("val scrubHolder = remember { UnifiedDayProfileScrubHolder() }"))
        assertTrue(unifiedSrc.contains(".drawWithCache {"))
        assertTrue(unifiedSrc.contains(".drawBehind {"))
        assertTrue(unifiedSrc.contains("systemGestureExclusion()"))
        assertTrue(unifiedSrc.contains("BackHandler(enabled = scrubHolder.isPinned || pinnedWindow != null)"))

        // Duplicate GoosePkBiometricOverlayChart.kt is retired in favor of GooseScrubbableChart + LongitudinalExposureOverlay
        assertFalse(
            "Duplicate GoosePkBiometricOverlayChart.kt must remain retired",
            File(gooseDir, "GoosePkBiometricOverlayChart.kt").exists(),
        )
        val primitivesSrc = File(gooseDir, "GooseChartPrimitives.kt").readText(Charsets.UTF_8)
        assertTrue(primitivesSrc.contains("val staticPlotModifier = remember("))
        assertTrue(primitivesSrc.contains("prepareLongitudinalOverlayDraw("))
        assertTrue(primitivesSrc.contains("drawLongitudinalOverlay("))
        assertTrue(primitivesSrc.contains(".drawWithCache {"))
        assertTrue(primitivesSrc.contains("systemGestureExclusion()"))

        // Verify GoosePkScreen uses LazyColumn with index-tie-broken keys, zero runCatching in suspend, and M1 includeForecast = true
        val screenSrc = File(gooseDir, "GoosePkScreen.kt").readText(Charsets.UTF_8)
        assertTrue(screenSrc.contains("LazyColumn("))
        assertTrue(screenSrc.contains("key = { idx,"))
        assertTrue(screenSrc.contains("includeForecast = true"))
        assertFalse("GoosePkScreen must not use runCatching in suspend loaders", screenSrc.contains("runCatching"))
        assertTrue("M1: GoosePkScreen must separate DOSE.WIKI REFERENCE header", screenSrc.contains("DOSE.WIKI REFERENCE"))

        // M1: Verify GoosePkDoseSheet virtualizes compound chip pickers via LazyRow (never unvirtualized 443-chip Row loops)
        val sheetSrc = File(gooseDir, "GoosePkDoseSheet.kt").readText(Charsets.UTF_8)
        assertTrue("M1: GoosePkDoseSheet must use LazyRow", sheetSrc.contains("LazyRow("))
        assertFalse("M1: GoosePkDoseSheet must not iterate allCompounds in unvirtualized Row", sheetSrc.contains("allCompounds.forEachIndexed"))
        assertFalse("M1: GoosePkDoseSheet must not iterate prioritized in unvirtualized Row", sheetSrc.contains("prioritized.forEachIndexed"))
    }

    @Test
    fun r2_m1_l2_doseWikiAliasDoseTicksAndSearchablePickerSplitClinicalFromReference() = runBlocking {
        val zone = ZoneOffset.UTC
        val day = LocalDate.of(2026, 12, 1)
        val fixtureTsv = """
            slug	name	aliases	psychoactive_class	route	dose_unit	typical_dose	onset_min_min	onset_max_min	comeup_min_min	comeup_max_min	peak_min_min	peak_max_min	offset_min_min	offset_max_min	total_min_min	total_max_min	after_min_min	after_max_min
            2c-b	2C-B	Nexus	Psychedelic	ORAL	mg	15	15	45	30	60	120	240	60	120	240	480	60	240
            modafinil	Modafinil	Provigil|Modalert	Stimulant|Eugeroic	ORAL	mg	100	60	120	0	0	120	240	240	480	600	900	60	720
        """.trimIndent()
        val doseWikiSpecs = DoseWikiCatalogParser.parseTsv(fixtureTsv)
        val mergedCatalog = DoseWikiCatalogParser.mergeWithClinicalCatalog(PkCompoundCatalog.ALL, doseWikiSpecs)

        // M1: Ledger split cleanly separates 20 Tier 1 clinical compounds from DOSEWIKI_CC0 reference entries
        val (clinical, reference) = splitLedgerCompounds(mergedCatalog)
        assertEquals(PkCompoundCatalog.ALL.size, clinical.size)
        assertEquals(2, reference.size)
        assertTrue(clinical.none { it.provenance.sourceTier == PkProvenanceTier.DOSEWIKI_CC0 })
        assertTrue(reference.all { it.provenance.sourceTier == PkProvenanceTier.DOSEWIKI_CC0 })

        // M1: Picker defaults to clinical + recently logged/selected when query is blank; searches all by name/alias
        val defaultVisible = filterCompoundsForPicker(
            allCompounds = mergedCatalog,
            query = "",
            recentlyLoggedIds = setOf("Provigil"),
        )
        assertEquals(PkCompoundCatalog.ALL.size + 1, defaultVisible.size)
        assertTrue(defaultVisible.any { it.id == "modafinil" })
        assertFalse(defaultVisible.any { it.id == "2c-b" })

        val aliasSearch = filterCompoundsForPicker(mergedCatalog, query = "Provigil")
        assertEquals("modafinil", aliasSearch.firstOrNull()?.id)
        val normSearch = filterCompoundsForPicker(mergedCatalog, query = "2c_b")
        assertEquals("2c-b", normSearch.firstOrNull()?.id)

        // L2: Logging dose.wiki compounds via alias ("Provigil") and normalized slug ("2c_b") produces doseTicks + PhaseEnvelope honesty cards
        val store = InMemoryBiohackStore()
        store.logDose(
            DoseEvent(
                id = "dw_alias_1",
                compoundId = "Provigil",
                compoundName = "Modafinil",
                doseMg = 100.0,
                takenAtEpochSec = day.atTime(8, 0).atZone(zone).toEpochSecond(),
                halfLifeHours = 0.0,
                doseAmount = 100.0,
                doseUnit = DoseUnit.MG,
            ),
        )
        store.logDose(
            DoseEvent(
                id = "dw_norm_2",
                compoundId = "2c_b",
                compoundName = "2C-B",
                doseMg = 15.0,
                takenAtEpochSec = day.atTime(12, 0).atZone(zone).toEpochSecond(),
                halfLifeHours = 0.0,
                doseAmount = 15.0,
                doseUnit = DoseUnit.MG,
            ),
        )

        val loader = PkSnapshotLoader(
            store = store,
            telemetry = FakeTelemetry(),
            ioDispatcher = Dispatchers.Unconfined,
            catalogProvider = { mergedCatalog },
        )
        val snap = loader.load24hSnapshot(day = day, zone = zone, stepSec = 900L)
        val chart = buildPk24hChartModel(snap, emptySet(), zone)

        val tickCompoundIds = chart.doseTicks.map { it.compoundId }.toSet()
        assertTrue("L2: Expected doseTick for alias 'Provigil' -> 'modafinil', got $tickCompoundIds", "modafinil" in tickCompoundIds)
        assertTrue("L2: Expected doseTick for normalized '2c_b' -> '2c-b', got $tickCompoundIds", "2c-b" in tickCompoundIds)

        val cards = buildPkHonestyCards(snap.allCompounds, snap.curvesByCompoundId, snap.todayDoses, emptyMap(), zone)
        val phaseCards = cards.filter { it.kind == PkHonestyCardKind.PHASE_ENVELOPE }
        assertEquals(2, phaseCards.size)
        assertTrue(phaseCards.all { it.detail == PkCurveResult.PHASE_ENVELOPE_DISCLAIMER })
    }
}
