package com.noop.ui.goose

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import com.noop.biohack.DoseEvent
import com.noop.biohack.InMemoryBiohackStore
import com.noop.biohack.PkNocturnalSleepRaw
import com.noop.biohack.PkOverlaySnapshot
import com.noop.biohack.PkSnapshotLoader
import com.noop.biohack.PkTelemetrySource
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSourceKind
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.PkBodyContext
import com.noop.biohack.pk.PkCurveResult
import com.noop.biohack.pk.PkEthanolModel
import com.noop.biohack.pk.Route
import com.noop.core.CorePk
import com.noop.core.CoreRead
import com.noop.ui.biohack.*
import com.noop.ui.designsystem.GooseTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GoosePkActivityUiModelTest {
    init {
        Snapshot.sendApplyNotifications()
    }

    @get:Rule val compose = createComposeRule()

    private class StubTelemetry(
        private val rhr: Map<String, Double> = emptyMap(),
    ) : PkTelemetrySource {
        override fun readBodyContext(): PkBodyContext = PkBodyContext(weightKg = 75.0, sex = "male")
        override fun readMealEpochsForDays(dayKeys: List<String>): List<Long> = emptyList()
        override fun readDailySeries(metric: CoreRead.Metric, fromDayIso: String, toDayIso: String): Map<String, Double> =
            if (metric == CoreRead.Metric.RestingHr) rhr else emptyMap()
        override fun readNocturnalSleepAndHr(day: LocalDate, zone: ZoneId): PkNocturnalSleepRaw? = null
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
    fun activityRowTrailingValuesAreAlwaysTimeAnchoredAndRespectModelHonesty() = runBlocking {
        val zone = ZoneOffset.UTC
        val day = LocalDate.of(2026, 12, 1)
        val store = InMemoryBiohackStore()

        // Afternoon Caffeine (should anchor to bedtime "at bed")
        store.logDose(
            createDoseEventForSpec(
                id = "caf_pm",
                spec = ClinicalCatalog.CAFFEINE,
                quantity = DoseQuantity(110.0, DoseUnit.MG),
                takenAtEpochSec = day.atTime(16, 15).atZone(zone).toEpochSecond(),
            ),
        )
        // Morning Espresso via Food Log (should anchor "now" when evaluated midday)
        store.logDose(
            DoseEvent(
                id = "caf_am",
                compoundId = ClinicalCatalog.CAFFEINE.id,
                compoundName = "Caffeine",
                doseMg = 120.0,
                takenAtEpochSec = day.atTime(8, 15).atZone(zone).toEpochSecond(),
                halfLifeHours = 5.0,
                doseAmount = 120.0,
                doseUnit = DoseUnit.MG,
                sourceKind = DoseSourceKind.FOOD_LOG_ESTIMATED,
            ),
        )
        // Evening Alcohol 2× Craft IPA (human-first title + 2-decimal BAC + time anchor)
        store.logDose(
            DoseEvent(
                id = "eth_eve",
                compoundId = ClinicalCatalog.ETHANOL.id,
                compoundName = "Ethanol",
                doseMg = 28_000.0,
                takenAtEpochSec = day.atTime(20, 15).atZone(zone).toEpochSecond(),
                halfLifeHours = 0.0,
                doseAmount = 28.0,
                doseUnit = DoseUnit.G,
                note = "2× Craft IPA",
                sourceKind = DoseSourceKind.FOOD_LOG_MEASURED,
            ),
        )
        // Creatine (20-segment saturation bar, never decay curve)
        for (offset in 0 until 14) {
            store.logDose(
                createDoseEventForSpec(
                    id = "cre_$offset",
                    spec = ClinicalCatalog.CREATINE_MONOHYDRATE,
                    quantity = DoseQuantity(5.0, DoseUnit.G),
                    takenAtEpochSec = day.minusDays(offset.toLong()).atTime(8, 0).atZone(zone).toEpochSecond(),
                ),
            )
        }
        // Magnesium (HomeostaticIntake -> NO sparkline)
        store.logDose(
            createDoseEventForSpec(
                id = "mg_eve",
                spec = ClinicalCatalog.MAGNESIUM_GLYCINATE,
                quantity = DoseQuantity(200.0, DoseUnit.MG),
                takenAtEpochSec = day.atTime(21, 30).atZone(zone).toEpochSecond(),
            ),
        )
        // Unknown dose (no fabricated curve)
        store.logDose(
            createDoseEventForSpec(
                id = "unk_1",
                spec = ClinicalCatalog.L_THEANINE,
                quantity = DoseQuantity(0.0, DoseUnit.MG),
                takenAtEpochSec = day.atTime(15, 0).atZone(zone).toEpochSecond(),
                doseUnknown = true,
            ),
        )

        val loader = PkSnapshotLoader(store, StubTelemetry(), Dispatchers.Unconfined)
        val snap = loader.load24hSnapshot(day = day, zone = zone, stepSec = 900L)
        val nowMidday = day.atTime(11, 0).atZone(zone).toEpochSecond()
        val rows = buildPkActivityRowModelsFromSnapshot(snap, nowEpochSec = nowMidday, zone = zone)
        val byId = rows.associateBy { it.doseId }

        // Rule #2: Every kinetic trailing value is anchored with time (never bare "est.")
        val cafPm = byId["caf_pm"]!!
        assertTrue("Afternoon caffeine must anchor to bed: ${cafPm.anchoredTrailingValue}", cafPm.anchoredTrailingValue.endsWith("at bed"))
        assertFalse("Must never show bare 'est.'", cafPm.anchoredTrailingValue.endsWith("est."))
        assertEquals(PkActivityRowVisualKind.KINETIC_RIBBON, cafPm.visualKind)

        val cafAm = byId["caf_am"]!!
        assertTrue("Morning caffeine evaluated midday must anchor 'now': ${cafAm.anchoredTrailingValue}", cafAm.anchoredTrailingValue.endsWith("now"))
        assertTrue("Food log source badge expected: ${cafAm.subtitle}", cafAm.subtitle.contains("Estimated"))
        assertFalse("Retired 5th label must not appear: ${cafAm.subtitle}", cafAm.subtitle.contains("Food log (est.)"))

        // Rule #4: Human-first Alcohol title + the one level rule (two significant figures, `0.016`, never `0.0163`)
        val eth = byId["eth_eve"]!!
        assertEquals("28 g Alcohol, 2× Craft IPA", eth.title)
        assertTrue("Expected g/dL at bed in ${eth.anchoredTrailingValue}", eth.anchoredTrailingValue.contains("g/dL at bed"))
        assertFalse("A BAC keeps two significant figures: ${eth.anchoredTrailingValue}",
            Regex("""0\.0*[1-9]\d{2,}""").containsMatchIn(eth.anchoredTrailingValue))
        assertEquals(PkActivityRowVisualKind.KINETIC_RIBBON, eth.visualKind)

        // Creatine uses 20-segment saturation bar, never kinetic decay
        val cre = byId["cre_0"]!!
        assertEquals(PkActivityRowVisualKind.CREATINE_SATURATION, cre.visualKind)
        assertTrue(cre.anchoredTrailingValue.contains("sat. now"))

        // Magnesium omits sparkline cleanly
        val mg = byId["mg_eve"]!!
        assertEquals(PkActivityRowVisualKind.NONE, mg.visualKind)
        assertTrue(mg.anchoredTrailingValue.contains("at 21:30"))

        // Unknown dose omits sparkline cleanly
        val unk = byId["unk_1"]!!
        assertEquals(PkActivityRowVisualKind.NONE, unk.visualKind)
        assertEquals("Unrecorded", unk.anchoredTrailingValue)
    }

    @Test
    fun consumerHeadersAndBiometricSeriesLabelsAreHonest() {
        // Rule #1: Biometric series labels strictly RHR (bpm) / HRV (ms) — never "MG RHR"
        assertEquals("RHR (bpm)", PkBiometricMetric.RHR.seriesLegendLabel)
        assertEquals("HRV (ms)", PkBiometricMetric.HRV.seriesLegendLabel)
        assertFalse(PkBiometricMetric.RHR.seriesLegendLabel.contains("MG"))
        assertFalse(PkBiometricMetric.HRV.seriesLegendLabel.contains("MG"))

        // Rule #4: Consumer curve headers avoid clinical jargon
        val ethCurve = PkCurveResult.EthanolBacCurve(
            compoundId = ClinicalCatalog.ETHANOL.id,
            points = emptyList(),
            peakZeroOrderBacGdL = 0.0,
            peakMichaelisMentenBacGdL = 0.0,
            zeroOrderClearedByEpochSec = null,
            michaelisMentenClearedByEpochSec = null,
            clearedByEpochSec = null,
            disclaimer = PkEthanolModel.EPISTEMIC_DISCLAIMER,
        )
        assertEquals("Dose taken", formatConsumerCurveHeader(ethCurve))
    }

    @Test
    fun allNewLane3aFilesPassCopyTokenArchitectureAndFreshReaderGuards() {
        val zone = ZoneOffset.UTC
        val day = LocalDate.of(2026, 12, 1)
        val nowMidday = day.atTime(17, 0).atZone(zone).toEpochSecond()
        val rhrByDay = (0L..13L).associate { back ->
            day.minusDays(back).toString() to (51.0 + (back % 3))
        }
        val store = InMemoryBiohackStore()

        runBlocking {
            // Seed one modeled kinetic dose (Caffeine 120 mg @ 15:30) and one non-kinetic intake event (Magnesium 200 mg @ 21:00).
            store.logDose(
                createDoseEventForSpec(
                    id = "caf_modeled",
                    spec = ClinicalCatalog.CAFFEINE,
                    quantity = DoseQuantity(120.0, DoseUnit.MG),
                    route = Route.ORAL, utcOffsetSeconds = 0,
                    takenAtEpochSec = day.atTime(15, 30).atZone(zone).toEpochSecond(),
                ),
            )
            store.logDose(
                createDoseEventForSpec(
                    id = "mg_inactive",
                    spec = ClinicalCatalog.MAGNESIUM_GLYCINATE,
                    quantity = DoseQuantity(200.0, DoseUnit.MG),
                    route = Route.ORAL, utcOffsetSeconds = 0,
                    takenAtEpochSec = day.atTime(21, 0).atZone(zone).toEpochSecond(),
                ),
            )
        }

        val loader = PkSnapshotLoader(store, StubTelemetry(rhr = rhrByDay), Dispatchers.Unconfined)
        val initial24h = runBlocking { loader.load24hSnapshot(day, zone, stepSec = 900L) }
        val initialRows = buildPkActivityRowModelsFromSnapshot(initial24h, nowEpochSec = nowMidday, zone = zone)
        val initialOverlay = runBlocking {
            loader.loadBiometricOverlay(
                compoundId = ClinicalCatalog.CAFFEINE.id,
                endDay = day,
                windowDays = PkOverlayWindow.D30.days,
                zone = zone,
            )
        }

        var activeRows by mutableStateOf(initialRows)
        var activeOverlay by mutableStateOf<PkOverlaySnapshot?>(initialOverlay)
        var openedDoseId by mutableStateOf<String?>(null)

        compose.setContent {
            GooseTheme {
                Column {
                    SubstancesOverlayMainView(
                        snapshot = activeOverlay,
                        selectableCompounds = listOf(ClinicalCatalog.CAFFEINE, ClinicalCatalog.MAGNESIUM_GLYCINATE),
                        selectedCompoundId = ClinicalCatalog.CAFFEINE.id,
                        onSelectCompound = {},
                        window = PkOverlayWindow.D30,
                        onSelectWindow = {},
                        metric = PkBiometricMetric.RHR,
                        onSelectMetric = {},
                        showForecast = false,
                        onToggleForecast = {},
                        dayContextTagsByIso = emptyMap(),
                        revision = 1L,
                        zoneId = "UTC",
                    )
                    if (activeRows.isEmpty()) {
                        Text("No doses logged")
                    } else {
                        activeRows.forEach { row ->
                            DoseActivityItem(
                                model = row,
                                onClick = { openedDoseId = row.doseId },
                            )
                        }
                    }
                }
            }
        }
        compose.waitForIdle()

        // Positive: modeled Caffeine row exposes time-anchored estimate + provenance, Magnesium exposes non-kinetic intake row,
        // SubstancesOverlayMainView renders honest RHR (bpm) legend (never "MG RHR"), and tapping Caffeine opens its exact detail ID.
        // The fixture has no sleep or plan. Read the 23:00 sample independently of row anchoring and formatting.
        val curve = initial24h.curvesByCompoundId.getValue("caffeine") as PkCurveResult.SystemicMassCurve
        val bed = curve.points.single { it.epochSec == day.atTime(23, 0).toEpochSecond(zone) }
        val low = requireNotNull(bed.centralLowCanonical)
        val high = requireNotNull(bed.centralHighCanonical)
        assertTrue(low >= 10 && low < bed.centralCanonical && bed.centralCanonical < high)
        val atBed = "${Math.rint(low).toInt()} to ${Math.rint(high).toInt()} mg at bed"
        compose.onNodeWithText("120 mg Caffeine").assertIsDisplayed()
        compose.onNodeWithText(atBed).assertIsDisplayed()
        compose.onNodeWithText("15:30 · Manual entry", substring = true).assertIsDisplayed()
        compose.onNodeWithText("200 mg Magnesium Bisglycinate").assertIsDisplayed()
        compose.onNodeWithText("200 mg at 21:00").assertIsDisplayed()
        compose.onNodeWithText("Measurement · RHR (bpm)  ›").assertIsDisplayed()
        compose.onNodeWithText("14 of 30").assertIsDisplayed()

        val forbiddenPatterns = listOf(
            Regex("""\btap\s+to\b""", RegexOption.IGNORE_CASE),
            Regex("""\bscrub\s+trace\b""", RegexOption.IGNORE_CASE),
            Regex("""safe\s+to\s+drive""", RegexOption.IGNORE_CASE),
            Regex("""legal\s+to\s+drive""", RegexOption.IGNORE_CASE),
            Regex("""sobriety\s+confirmed""", RegexOption.IGNORE_CASE),
            Regex("""\bMG\s+RHR\b"""),
            Regex("""\bMG\s+HRV\b"""),
        )
        val mountedCopy = collectSemanticsStrings(compose.onRoot().fetchSemanticsNode())
        for (copy in mountedCopy) {
            for (rx in forbiddenPatterns) {
                assertFalse("Rendered PK UI emitted forbidden copy '${rx.pattern}': $copy", rx.containsMatchIn(copy))
            }
        }

        compose.onNodeWithText("120 mg Caffeine").performClick()
        compose.waitForIdle()
        assertEquals("caf_modeled", openedDoseId)

        // Negative control: remove the doses from the store and reload -> strip and rows mark missing / no data and retain zero prior estimates.
        val cleared24h = runBlocking {
            store.deleteDose("caf_modeled")
            store.deleteDose("mg_inactive")
            loader.load24hSnapshot(day, zone, stepSec = 900L)
        }
        val clearedRows = buildPkActivityRowModelsFromSnapshot(cleared24h, nowEpochSec = nowMidday, zone = zone)
        assertTrue(clearedRows.isEmpty())

        compose.runOnIdle {
            activeRows = clearedRows
            activeOverlay = null
        }
        compose.waitForIdle()
        compose.onNodeWithText("No doses logged").assertIsDisplayed()
        compose.onNodeWithText("No levels of Caffeine in these days").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("120 mg Caffeine").fetchSemanticsNodes().size)
        assertEquals(0, compose.onAllNodesWithText(atBed).fetchSemanticsNodes().size)
        assertEquals(0, compose.onAllNodesWithText("14 of 30").fetchSemanticsNodes().size)
    }

    @Test
    fun phaseEnvelopeNeverPrintsMgPeakAndConsumerCopyUsesAlcoholAndCleanPercent() = runBlocking {
        // H1 + L2: PhaseEnvelope never renders "100 mg peak" or double "% %", and 24h chip uses "Alcohol"
        val zone = ZoneOffset.UTC
        val day = LocalDate.of(2026, 12, 1)
        val fixtureTsv = """
            slug	name	aliases	psychoactive_class	route	dose_unit	typical_dose	onset_min_min	onset_max_min	comeup_min_min	comeup_max_min	peak_min_min	peak_max_min	offset_min_min	offset_max_min	total_min_min	total_max_min	after_min_min	after_max_min
            modafinil	Modafinil	Provigil	Stimulant	ORAL	mg	100	60	120	0	0	120	240	240	480	600	900	60	720
        """.trimIndent()
        val merged = CorePk.loadCatalog(fixtureTsv)
        val store = InMemoryBiohackStore()
        store.logDose(
            DoseEvent(
                id = "dw_h1",
                compoundId = "modafinil",
                compoundName = "Modafinil",
                doseMg = 100.0,
                takenAtEpochSec = day.atTime(9, 0).atZone(zone).toEpochSecond(),
                halfLifeHours = 0.0,
                doseAmount = 100.0,
                doseUnit = DoseUnit.MG,
            ),
        )
        store.logDose(
            DoseEvent(
                id = "eth_l2",
                compoundId = ClinicalCatalog.ETHANOL.id,
                compoundName = "Ethanol",
                doseMg = 28_000.0,
                takenAtEpochSec = day.atTime(20, 0).atZone(zone).toEpochSecond(),
                halfLifeHours = 0.0,
                doseAmount = 28.0,
                doseUnit = DoseUnit.G,
            ),
        )
        val loader = PkSnapshotLoader(store, StubTelemetry(), Dispatchers.Unconfined, catalogProvider = { merged })
        val snap = loader.load24hSnapshot(day, zone, stepSec = 900L)
        val chart = buildPk24hChartModel(snap, emptySet(), zone)

        // L2: Ethanol filter chip must read "Alcohol", never clinical "Ethanol"
        val alcoholChip = chart.availableKineticCompounds.first { it.first == ClinicalCatalog.ETHANOL.id }
        assertEquals("Alcohol", alcoholChip.second)

        // H1 + L2: PhaseEnvelope active-compound peak summary & 24h rest peak line
        val modafinilSeries = chart.series.first { it.compoundId == "modafinil" }
        assertTrue(modafinilSeries.isPhaseEnvelope)
        val activePeak = formatActiveCompoundPeakSummary(modafinilSeries)
        assertEquals("Peak phase (100% rel.)", activePeak)
        assertFalse("PhaseEnvelope must never print mg: $activePeak", activePeak.contains("mg", ignoreCase = true))
    }

    @Test
    fun workoutPanelRequiresEthanolDisclaimerWhenAlcoholActive() = runBlocking {
        // M1: Mandatory sobriety disclaimer whenever ethanol is active during workout window
        val zone = ZoneOffset.UTC
        val day = LocalDate.of(2026, 12, 1)
        val store = InMemoryBiohackStore()
        store.logDose(
            createDoseEventForSpec(
                id = "caf_w",
                spec = ClinicalCatalog.CAFFEINE,
                quantity = DoseQuantity(100.0, DoseUnit.MG),
                takenAtEpochSec = day.atTime(8, 0).atZone(zone).toEpochSecond(),
            ),
        )
        val loader = PkSnapshotLoader(store, StubTelemetry(), Dispatchers.Unconfined)
        val cafOnly = loader.loadActiveAtWindow(
            startEpochSec = day.atTime(9, 0).atZone(zone).toEpochSecond(),
            endEpochSec = day.atTime(10, 0).atZone(zone).toEpochSecond(),
            day = day,
            zone = zone,
        )
        assertFalse(workoutPanelRequiresEthanolDisclaimer(cafOnly))

        store.logDose(
            DoseEvent(
                id = "eth_w",
                compoundId = ClinicalCatalog.ETHANOL.id,
                compoundName = "Ethanol",
                doseMg = 28_000.0,
                takenAtEpochSec = day.atTime(18, 0).atZone(zone).toEpochSecond(),
                halfLifeHours = 0.0,
                doseAmount = 28.0,
                doseUnit = DoseUnit.G,
            ),
        )
        val withAlcohol = loader.loadActiveAtWindow(
            startEpochSec = day.atTime(19, 0).atZone(zone).toEpochSecond(),
            endEpochSec = day.atTime(20, 0).atZone(zone).toEpochSecond(),
            day = day,
            zone = zone,
        )
        assertTrue(workoutPanelRequiresEthanolDisclaimer(withAlcohol))
    }

    @Test
    fun sharedClockHorizonBarAndMultiDoseSuperpositionMathAreExact() = runBlocking {
        // Move 5: Shared [06:00 -> 02:00] clock fractions & multi-dose bedtime superposition summary
        val zone = ZoneOffset.UTC
        val day = LocalDate.of(2026, 12, 1)
        val span = computeSharedClockHorizonSpan(
            day = day,
            takenAtEpochSec = day.atTime(16, 0).atZone(zone).toEpochSecond(),
            peakEndEpochSec = day.atTime(18, 0).atZone(zone).toEpochSecond(),
            clearFastEpochSec = day.atTime(22, 0).atZone(zone).toEpochSecond(),
            clearSlowEpochSec = day.plusDays(1).atTime(2, 0).atZone(zone).toEpochSecond(),
            bedtimeEpochSec = day.atTime(23, 0).atZone(zone).toEpochSecond(),
            zone = zone,
        )
        assertEquals(0.50f, span.startFraction, 1e-4f)       // 16:00 is 10h / 20h
        assertEquals(0.60f, span.peakEndFraction, 1e-4f)     // 18:00 is 12h / 20h
        assertEquals(0.80f, span.clearFastFraction, 1e-4f)   // 22:00 is 16h / 20h
        assertEquals(1.00f, span.clearSlowFraction, 1e-4f)   // 02:00 next day is 20h / 20h
        assertEquals(0.85f, span.bedtimeTickFraction, 1e-4f) // 23:00 is 17h / 20h
        assertTrue(span.startFraction <= span.peakEndFraction)
        assertTrue(span.peakEndFraction <= span.clearFastFraction)
        assertTrue(span.clearFastFraction <= span.clearSlowFraction)

        // Two caffeine doses on the same day must populate superposedBedtimeSummary ("Total ... at bed")
        val store = InMemoryBiohackStore()
        store.logDose(
            createDoseEventForSpec(
                id = "caf_1",
                spec = ClinicalCatalog.CAFFEINE,
                quantity = DoseQuantity(120.0, DoseUnit.MG),
                takenAtEpochSec = day.atTime(8, 0).atZone(zone).toEpochSecond(),
            ),
        )
        store.logDose(
            createDoseEventForSpec(
                id = "caf_2",
                spec = ClinicalCatalog.CAFFEINE,
                quantity = DoseQuantity(110.0, DoseUnit.MG),
                takenAtEpochSec = day.atTime(16, 0).atZone(zone).toEpochSecond(),
            ),
        )
        val loader = PkSnapshotLoader(store, StubTelemetry(), Dispatchers.Unconfined)
        val snap = loader.load24hSnapshot(day, zone, stepSec = 900L)
        val rows = buildPkActivityRowModelsFromSnapshot(
            snapshot = snap,
            nowEpochSec = day.atTime(18, 0).atZone(zone).toEpochSecond(),
            zone = zone,
        )
        val cafRows = rows.filter { it.compoundId == ClinicalCatalog.CAFFEINE.id }
        assertEquals(2, cafRows.size)
        assertTrue("Expected horizonSpan on both caffeine rows", cafRows.all { it.horizonSpan != null })
        val latestSummary = cafRows.first().superposedBedtimeSummary
        assertTrue(
            "Expected latest caffeine row to carry superposedBedtimeSummary ('Total ... at bed'), got: $latestSummary",
            latestSummary != null && latestSummary.startsWith("Total ") && latestSummary.endsWith("at bed"),
        )
        assertEquals("Earlier caffeine row should not duplicate superposed summary", null, cafRows.last().superposedBedtimeSummary)
    }
}
