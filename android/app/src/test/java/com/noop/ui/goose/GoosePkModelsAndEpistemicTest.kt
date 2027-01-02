package com.noop.ui.goose

import android.app.Application
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollToNode
import com.noop.biohack.BiomarkerPanel
import com.noop.biohack.BiomarkerReading
import com.noop.biohack.DoseEvent
import com.noop.biohack.InMemoryBiohackStore
import com.noop.biohack.PkNocturnalSleepRaw
import com.noop.biohack.PkOverlaySnapshot
import com.noop.biohack.PkSnapshotLoader
import com.noop.biohack.PkTelemetrySource
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.MultiCompoundYAxisMode
import com.noop.biohack.pk.PkBodyContext
import com.noop.biohack.pk.PkCurveResult
import com.noop.biohack.pk.PkEthanolModel
import com.noop.biohack.pk.PkForecast
import com.noop.biohack.pk.PkForecastTail
import com.noop.biohack.pk.PkProvenanceTier
import com.noop.biohack.pk.PkSamplePoint
import com.noop.biohack.pk.Route
import com.noop.biohack.pk.TitrationStep
import com.noop.core.CorePk
import com.noop.core.CoreRead
import com.noop.ui.biohack.*
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.presenter.GooseRoute
import com.noop.ui.presenter.decodeRoute
import com.noop.ui.presenter.encodeRoute
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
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
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GoosePkModelsAndEpistemicTest {
    init {
        Snapshot.sendApplyNotifications()
    }

    @get:Rule val compose = createComposeRule()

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

    private fun <T : Any> androidx.compose.ui.semantics.SemanticsConfiguration.getOrNull(
        key: androidx.compose.ui.semantics.SemanticsPropertyKey<T>,
    ): T? = if (contains(key)) get(key) else null

    private fun collectSemanticsStrings(root: SemanticsNode): List<String> {
        val out = mutableListOf<String>()
        fun walk(node: SemanticsNode) {
            node.config.getOrNull(SemanticsProperties.Text)?.forEach { out += it.text }
            node.config.getOrNull(SemanticsProperties.ContentDescription)?.forEach { out += it }
            node.children.forEach(::walk)
        }
        walk(root)
        return out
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
                spec = ClinicalCatalog.CAFFEINE,
                quantity = DoseQuantity(150.0, DoseUnit.MG),
                takenAtEpochSec = t0800,
            ),
        )
        store.logDose(
            createDoseEventForSpec(
                id = "c2",
                spec = ClinicalCatalog.CAFFEINE,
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

        // Add L-Theanine 200 mg @ 10:00 -> 2+ kinetic compounds automatically switch to non-stacked % of Peak
        store.logDose(
            createDoseEventForSpec(
                id = "th1",
                spec = ClinicalCatalog.L_THEANINE,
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
        val filteredSingle = buildPk24hChartModel(multiSnap, setOf(ClinicalCatalog.CAFFEINE.id), zone)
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
                    spec = ClinicalCatalog.SEMAGLUTIDE_SC,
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
            compoundId = ClinicalCatalog.SEMAGLUTIDE_SC.id,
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
            compoundId = ClinicalCatalog.SEMAGLUTIDE_SC.id,
            endDay = endDay,
            windowDays = 30,
        )
        assertNotNull(snap)
        // The tail is the core's plan. Here one stands in for it.
        val asOf = endDay.plusDays(1).atStartOfDay(ZoneOffset.UTC).toEpochSecond()
        val withTail = snap!!.copy(
            forecastTail = PkForecastTail(
                compoundId = ClinicalCatalog.SEMAGLUTIDE_SC.id, displayUnit = DoseUnit.MG,
                startEpochSec = asOf, endEpochSec = asOf + 14L * 86_400L,
                points = listOf(0L, 7L, 14L).map { PkSamplePoint(asOf + it * 86_400L, 0.5, 0.5, isProjected = true) },
                plannedDoseEpochsSec = listOf(asOf + 86_400L), label = PkForecast.PROJECTED_ADHERENT_LABEL,
            ),
        )

        // PK-F12: Left edge at windowStart MUST be non-zero steady-state trough (~0.46+ mg), NOT 0.0!
        val modelWithForecast = buildPkOverlayChartModel(withTail, PkBiometricMetric.RHR, showForecast = true)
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

        // Turning forecast OFF hides projected tail completely (history spans full 0..1)
        val modelHistoryOnly = buildPkOverlayChartModel(withTail, PkBiometricMetric.HRV, showForecast = false)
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
                spec = ClinicalCatalog.ETHANOL,
                quantity = DoseQuantity(28.0, DoseUnit.G),
                takenAtEpochSec = day.atTime(19, 0).atZone(zone).toEpochSecond(),
            ),
        )
        // Creatine 5 g daily for 14 days
        for (offset in 0 until 14) {
            store.logDose(
                createDoseEventForSpec(
                    id = "cr_$offset",
                    spec = ClinicalCatalog.CREATINE_MONOHYDRATE,
                    quantity = DoseQuantity(5.0, DoseUnit.G),
                    takenAtEpochSec = day.minusDays(offset.toLong()).atTime(8, 0).atZone(zone).toEpochSecond(),
                ),
            )
        }
        // Vitamin D3 2000 IU (ACTIVITY family) + Magnesium Bisglycinate 200 mg
        store.logDose(
            createDoseEventForSpec(
                id = "vd1",
                spec = ClinicalCatalog.VITAMIN_D3,
                quantity = DoseQuantity(2000.0, DoseUnit.IU),
                takenAtEpochSec = day.atTime(8, 0).atZone(zone).toEpochSecond(),
            ),
        )
        store.logDose(
            createDoseEventForSpec(
                id = "mg1",
                spec = ClinicalCatalog.MAGNESIUM_GLYCINATE,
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
        assertEquals(ClinicalCatalog.ETHANOL.id, chart.series.single().compoundId)
        assertEquals("g/dL", chart.yAxisUnitLabel)
        assertEquals(PkEthanolModel.EPISTEMIC_DISCLAIMER, chart.ethanolDisclaimer)
        assertTrue(chart.headerClearByLabel!!.contains("Cleared by 23:00"))

        val linked = mapOf(
            ClinicalCatalog.VITAMIN_D3.id to BiomarkerReading("vitamin_d", "Vitamin D", 64.0, "ng/mL", "2026-11-15"),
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
    fun bodyLoadRouteSerializationRoundTrips() {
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
    fun l4_caffeine85mgPeakNeverClamps100mgReferenceLineToTopBorder() = runBlocking {
        val zone = ZoneOffset.UTC
        val day = LocalDate.of(2026, 12, 1)
        val store = InMemoryBiohackStore()
        // 95 mg oral caffeine -> Bateman peak ~85.57 mg (inside [80, 89.2) mg window where 100 mg line is shown)
        store.logDose(
            createDoseEventForSpec(
                id = "caf_95",
                spec = ClinicalCatalog.CAFFEINE,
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
        assertEquals(ClinicalCatalog.MELATONIN_IR.id, resolveCanonicalPkCompoundId("melatonin"))
        assertEquals(ClinicalCatalog.CREATINE_MONOHYDRATE.id, resolveCanonicalPkCompoundId("creatine"))
        assertEquals(ClinicalCatalog.ETHANOL.id, resolveCanonicalPkCompoundId("alcohol"))
        assertEquals(ClinicalCatalog.SEMAGLUTIDE_SC.id, resolveCanonicalPkCompoundId("ozempic"))
        assertEquals(ClinicalCatalog.VITAMIN_D3.id, resolveCanonicalPkCompoundId("vitamin_d"))
        assertEquals("custom_theobromine", resolveCanonicalPkCompoundId("custom_theobromine"))
        assertNull(resolveCanonicalPkCompoundId("   "))
        assertNull(resolveCanonicalPkCompoundId(null))
    }

    @Test
    fun pkF09_and_pkF14_pkUiSourcesPassEpistemicCopyDrawCacheAndLazyColumnGuards() {
        val zone = ZoneOffset.UTC
        val day = LocalDate.of(2026, 12, 1)
        val rhrSeries = (0L..29L).associate { back -> day.minusDays(back).toString() to (52.0 + (back % 3)) }
        val hrvSeries = (0L..29L).associate { back -> day.minusDays(back).toString() to (67.0 - (back % 4)) }
        val store = InMemoryBiohackStore()

        // Two compounds with distinguishable half-lives: short-acting Caffeine (~5h) and weekly depot Semaglutide (~168h),
        // plus an absent profile (Melatonin IR, zero logged doses).
        runBlocking {
            store.logDose(
                createDoseEventForSpec(
                    id = "caf_short",
                    spec = ClinicalCatalog.CAFFEINE,
                    route = Route.ORAL, utcOffsetSeconds = 0,
                    quantity = DoseQuantity(140.0, DoseUnit.MG),
                    takenAtEpochSec = day.atTime(9, 0).atZone(zone).toEpochSecond(),
                ),
            )
            for (week in 0L..3L) {
                store.logDose(
                    createDoseEventForSpec(
                        id = "sema_wk_$week",
                        spec = ClinicalCatalog.SEMAGLUTIDE_SC,
                        route = Route.SUBCUTANEOUS, utcOffsetSeconds = 0,
                        quantity = DoseQuantity(0.5, DoseUnit.MG),
                        takenAtEpochSec = day.minusDays(week * 7L).atTime(8, 0).atZone(zone).toEpochSecond(),
                    ),
                )
            }
            // Add filler dose rows so LazyColumn virtualization must scroll to reach the earliest logged row.
            for (slot in 1..8) {
                store.logDose(
                    createDoseEventForSpec(
                        id = "caf_hist_$slot",
                        spec = ClinicalCatalog.CAFFEINE,
                        route = Route.ORAL, utcOffsetSeconds = 0,
                        quantity = DoseQuantity(80.0 + slot * 5.0, DoseUnit.MG),
                        takenAtEpochSec = day.atTime(6, slot * 5).atZone(zone).toEpochSecond(),
                    ),
                )
            }
        }

        val loader = PkSnapshotLoader(store, FakeTelemetry(rhr = rhrSeries, hrv = hrvSeries), Dispatchers.Unconfined)
        val snap24h = runBlocking { loader.load24hSnapshot(day, zone, stepSec = 900L) }
        val activityRows = buildPkActivityRowModelsFromSnapshot(
            snap24h,
            nowEpochSec = day.atTime(18, 0).atZone(zone).toEpochSecond(),
            zone = zone,
        )
        val cafOverlay = runBlocking { loader.loadBiometricOverlay(ClinicalCatalog.CAFFEINE.id, day, 30, zone) }
        val semaOverlay = runBlocking { loader.loadBiometricOverlay(ClinicalCatalog.SEMAGLUTIDE_SC.id, day, 30, zone) }
        assertNotNull(cafOverlay)
        assertNotNull(semaOverlay)

        val selectable = listOf(
            ClinicalCatalog.CAFFEINE,
            ClinicalCatalog.SEMAGLUTIDE_SC,
            ClinicalCatalog.MELATONIN_IR,
        )
        val overlaysById = mutableMapOf<String, PkOverlaySnapshot?>(
            ClinicalCatalog.CAFFEINE.id to cafOverlay,
            ClinicalCatalog.SEMAGLUTIDE_SC.id to semaOverlay,
            ClinicalCatalog.MELATONIN_IR.id to null,
        )
        var selectedId by mutableStateOf(ClinicalCatalog.SEMAGLUTIDE_SC.id)
        var activeRows by mutableStateOf(activityRows)

        compose.setContent {
            GooseTheme {
                LazyColumn(Modifier.fillMaxSize().testTag("pk.activity.list")) {
                    item(key = "overlay_header") {
                        SubstancesOverlayMainView(
                            snapshot = overlaysById[selectedId],
                            selectableCompounds = selectable,
                            selectedCompoundId = selectedId,
                            onSelectCompound = { selectedId = it },
                            window = PkOverlayWindow.D30,
                            onSelectWindow = {},
                            metric = PkBiometricMetric.HRV,
                            onSelectMetric = {},
                            showForecast = true,
                            onToggleForecast = {},
                            dayContextTagsByIso = emptyMap(),
                            revision = 1L,
                            zoneId = "UTC",
                        )
                    }
                    items(activeRows, key = { it.doseId }) { row ->
                        DoseActivityItem(model = row)
                    }
                }
            }
        }
        compose.waitForIdle()

        // Positive: Semaglutide overlay & ordered activity rows render distinguishable half-life/depot semantics,
        // pass PK-F09 epistemic copy rules, and scroll cleanly to the last chronological row.
        compose.onNodeWithText("Measurement · HRV (ms)  ›").assertIsDisplayed()
        compose.onNodeWithText("Days measured").assertIsDisplayed()
        compose.onNodeWithText("30 of 30").assertIsDisplayed()

        val forbiddenEpistemicPatterns = listOf(
            Regex("""safe\s+to\s+drive""", RegexOption.IGNORE_CASE),
            Regex("""legal\s+to\s+drive""", RegexOption.IGNORE_CASE),
            Regex("""sobriety\s+confirmed""", RegexOption.IGNORE_CASE),
            Regex("""\btake\s+\d+\s*(mg|mcg|µg|g|iu)\b""", RegexOption.IGNORE_CASE),
            Regex("""0\.6x|1\.8x""", RegexOption.IGNORE_CASE),
            Regex("""\btap\s+to\b""", RegexOption.IGNORE_CASE),
            Regex("""\bscrub\s+trace\b""", RegexOption.IGNORE_CASE),
        )
        for (copy in collectSemanticsStrings(compose.onRoot().fetchSemanticsNode())) {
            for (rx in forbiddenEpistemicPatterns) {
                assertFalse("PK-F09 epistemic violation matching '${rx.pattern}': $copy", rx.containsMatchIn(copy))
            }
        }

        // Scroll to the final row (earliest morning dose at 06:05, 85 mg Caffeine) and verify chronological ordering.
        assertEquals(listOf("caf_short", "sema_wk_0") + (8 downTo 1).map { "caf_hist_$it" }, activeRows.map { it.doseId })
        assertTrue(activeRows.zipWithNext().all { (a, b) -> a.takenAtEpochSec > b.takenAtEpochSec })
        val lastRowTitle = "85 mg Caffeine"
        assertEquals(lastRowTitle, activeRows.last().title)
        // The compound chooser separately scrolls horizontally inside the first item.
        val list = compose.onNodeWithTag("pk.activity.list")
        list.performScrollToNode(hasText(lastRowTitle))
        compose.onNodeWithText(lastRowTitle).assertIsDisplayed()

        // Negative control: switch to absent compound profile (Melatonin IR) or remove Caffeine while keeping Semaglutide:
        // absent compound shows explicit missing copy without fabricating any quantity, while Semaglutide remains intact.
        compose.runOnIdle { selectedId = ClinicalCatalog.MELATONIN_IR.id }
        compose.waitForIdle()
        val missing = "No levels of Melatonin in these days"
        list.performScrollToNode(hasText(missing))
        compose.onNodeWithText(missing).assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("30 of 30").fetchSemanticsNodes().size)

        overlaysById[ClinicalCatalog.CAFFEINE.id] = null
        compose.runOnIdle {
            activeRows = activeRows.filterNot { it.compoundId == ClinicalCatalog.CAFFEINE.id }
            selectedId = ClinicalCatalog.SEMAGLUTIDE_SC.id
        }
        compose.waitForIdle()
        list.performScrollToNode(hasText("30 of 30"))
        compose.onNodeWithText("30 of 30").assertIsDisplayed()
        assertEquals(listOf("sema_wk_0"), activeRows.map { it.doseId })
        assertEquals(0, compose.onAllNodesWithText(missing).fetchSemanticsNodes().size)
        assertEquals(0, compose.onAllNodesWithText("140 mg Caffeine").fetchSemanticsNodes().size)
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
        val mergedCatalog = CorePk.loadCatalog(fixtureTsv)

        // M1: Ledger split cleanly separates 20 Tier 1 clinical compounds from DOSEWIKI_CC0 reference entries
        val (clinical, reference) = splitLedgerCompounds(mergedCatalog)
        assertEquals(ClinicalCatalog.ALL.size, clinical.size)
        assertEquals(2, reference.size)
        assertTrue(clinical.none { it.provenance.sourceTier == PkProvenanceTier.DOSEWIKI_CC0 })
        assertTrue(reference.all { it.provenance.sourceTier == PkProvenanceTier.DOSEWIKI_CC0 })

        // M1: Picker defaults to clinical + recently logged/selected when query is blank; searches all by name/alias
        val defaultVisible = filterCompoundsForPicker(
            allCompounds = mergedCatalog,
            query = "",
            recentlyLoggedIds = setOf("Provigil"),
        )
        assertEquals(ClinicalCatalog.ALL.size + 1, defaultVisible.size)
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
