package com.noop.ui.goose

import com.noop.biohack.DoseEvent
import com.noop.biohack.InMemoryBiohackStore
import com.noop.biohack.PkDoseNightContext
import com.noop.biohack.PkNocturnalSleepRaw
import com.noop.biohack.PkSnapshotLoader
import com.noop.biohack.PkTelemetrySource
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSourceKind
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.DoseWikiCatalogParser
import com.noop.biohack.pk.PkBodyContext
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.PkCurveResult
import com.noop.biohack.pk.PkDayBodyOutcome
import com.noop.biohack.pk.PkEthanolModel
import com.noop.biohack.pk.PkSimilarDayMatch
import com.noop.core.CoreRead
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

class GoosePkActivityUiModelTest {

    private class StubTelemetry : PkTelemetrySource {
        override fun readBodyContext(): PkBodyContext = PkBodyContext(weightKg = 75.0, sex = "male")
        override fun readMealEpochsForDays(dayKeys: List<String>): List<Long> = emptyList()
        override fun readDailySeries(metric: CoreRead.Metric, fromDayIso: String, toDayIso: String): Map<String, Double> = emptyMap()
        override fun readNocturnalSleepAndHr(day: LocalDate, zone: ZoneId): PkNocturnalSleepRaw? = null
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
    fun activityRowTrailingValuesAreAlwaysTimeAnchoredAndRespectModelHonesty() = runBlocking {
        val zone = ZoneOffset.UTC
        val day = LocalDate.of(2026, 12, 1)
        val store = InMemoryBiohackStore()

        // Afternoon Caffeine (should anchor to bedtime "at bed")
        store.logDose(
            createDoseEventForSpec(
                id = "caf_pm",
                spec = PkCompoundCatalog.CAFFEINE,
                quantity = DoseQuantity(110.0, DoseUnit.MG),
                takenAtEpochSec = day.atTime(16, 15).atZone(zone).toEpochSecond(),
            ),
        )
        // Morning Espresso via Food Log (should anchor "now" when evaluated midday)
        store.logDose(
            DoseEvent(
                id = "caf_am",
                compoundId = PkCompoundCatalog.CAFFEINE.id,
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
                compoundId = PkCompoundCatalog.ETHANOL.id,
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
                    spec = PkCompoundCatalog.CREATINE_MONOHYDRATE,
                    quantity = DoseQuantity(5.0, DoseUnit.G),
                    takenAtEpochSec = day.minusDays(offset.toLong()).atTime(8, 0).atZone(zone).toEpochSecond(),
                ),
            )
        }
        // Magnesium (HomeostaticIntake -> NO sparkline)
        store.logDose(
            createDoseEventForSpec(
                id = "mg_eve",
                spec = PkCompoundCatalog.MAGNESIUM_GLYCINATE,
                quantity = DoseQuantity(200.0, DoseUnit.MG),
                takenAtEpochSec = day.atTime(21, 30).atZone(zone).toEpochSecond(),
            ),
        )
        // Unknown dose (no fabricated curve)
        store.logDose(
            createDoseEventForSpec(
                id = "unk_1",
                spec = PkCompoundCatalog.L_THEANINE,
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
        assertTrue("Food log source badge expected: ${cafAm.subtitle}", cafAm.subtitle.contains("Food log (est.)"))

        // Rule #4: Human-first Alcohol title + 2-decimal BAC
        val eth = byId["eth_eve"]!!
        assertEquals("Alcohol · 2× Craft IPA (28 g)", eth.title)
        assertTrue("Expected g/dL at bed in ${eth.anchoredTrailingValue}", eth.anchoredTrailingValue.contains("g/dL at bed"))
        assertFalse("Must not use 3-decimal BAC", Regex("""0\.\d{3}""").containsMatchIn(eth.anchoredTrailingValue))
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
    fun consumerHeadersBiometricSeriesLabelsAndNightPendingAreHonest() {
        // Rule #1: Biometric series labels strictly RHR (bpm) / HRV (ms) — never "MG RHR"
        assertEquals("RHR (bpm)", PkBiometricMetric.RHR.seriesLegendLabel)
        assertEquals("HRV (ms)", PkBiometricMetric.HRV.seriesLegendLabel)
        assertFalse(PkBiometricMetric.RHR.seriesLegendLabel.contains("MG"))
        assertFalse(PkBiometricMetric.HRV.seriesLegendLabel.contains("MG"))

        // Rule #4: Consumer curve headers avoid clinical jargon
        val ethCurve = PkCurveResult.EthanolBacCurve(
            compoundId = PkCompoundCatalog.ETHANOL.id,
            points = emptyList(),
            peakZeroOrderBacGdL = 0.0,
            peakMichaelisMentenBacGdL = 0.0,
            zeroOrderClearedByEpochSec = null,
            michaelisMentenClearedByEpochSec = null,
            clearedByEpochSec = null,
            disclaimer = PkEthanolModel.EPISTEMIC_DISCLAIMER,
        )
        assertEquals("Clearance estimate", formatConsumerCurveHeader(ethCurve))

        // Night pending honesty
        assertTrue(isDoseNightPending(PkDoseNightContext()))
        assertFalse(isDoseNightPending(PkDoseNightContext(restingHrBpm = 54.0)))
    }

    @Test
    fun allNewLane3aFilesPassCopyTokenArchitectureAndFreshReaderGuards() {
        val gooseDir = locateGooseDir()
        val newFiles = listOf(
            "GoosePkLuminanceMath.kt",
            "GoosePkLuminanceStrip.kt",
            "GoosePkVerticalWaterfallMath.kt",
            "GoosePkVerticalWaterfall.kt",
            "GoosePkActivityRow.kt",
            "GoosePkDoseDetailScreen.kt",
            "GoosePkSurfaceContextPanels.kt",
        )
        val touchedFiles = newFiles + listOf(
            "GoosePkModels.kt",
            "GooseUnifiedDayProfileChart.kt",
            "GooseUnifiedDayProfileMath.kt",
            "GooseLongitudinalOverlayMath.kt",
            "GoosePkScreen.kt",
        )

        val forbiddenPatterns = listOf(
            Regex("""\btap\s+to\b""", RegexOption.IGNORE_CASE),
            Regex("""\bscrub\s+trace\b""", RegexOption.IGNORE_CASE),
            Regex("""safe\s+to\s+drive""", RegexOption.IGNORE_CASE),
            Regex("""legal\s+to\s+drive""", RegexOption.IGNORE_CASE),
            Regex("""sobriety\s+confirmed""", RegexOption.IGNORE_CASE),
            Regex("""stored\s+locally\s+only""", RegexOption.IGNORE_CASE),
            Regex("""zero\s+cloud\s+upload""", RegexOption.IGNORE_CASE),
            Regex("""\bMG\s+RHR\b"""),
            Regex("""\bMG\s+HRV\b"""),
            Regex("""\bColor\s*\(\s*0[xX]"""),
            Regex("""\bColor\.(White|Black|Red|Green|Blue|Yellow|Gray)\b"""),
            Regex("""\bfontSize\s*=\s*[^\n,]*\.sp\b"""),
        )

        for (fileName in touchedFiles) {
            val file = File(gooseDir, fileName)
            assertTrue("Expected $fileName to exist", file.isFile)
            val src = file.readText(Charsets.UTF_8)
            for (rx in forbiddenPatterns) {
                assertFalse(
                    "Guard violation in $fileName matching '${rx.pattern}'",
                    rx.containsMatchIn(src),
                )
            }
            assertFalse("$fileName must not use runCatching in suspend code", src.contains("runCatching"))
        }

        assertFalse(File(gooseDir, "GoosePkRibbonChart.kt").exists())

        // Verify Rule #1 & Move 1 hollow-core depot band in unified GooseChartPrimitives + GooseLongitudinalOverlayMath
        assertFalse("Duplicate GoosePkBiometricOverlayChart.kt must be retired", File(gooseDir, "GoosePkBiometricOverlayChart.kt").exists())
        val overlayMathSrc = File(gooseDir, "GooseLongitudinalOverlayMath.kt").readText(Charsets.UTF_8)
        assertFalse("Overlay must not label biometric series as 'MG RHR'/'MG HRV'", overlayMathSrc.contains("\"MG \${model.metric.label}\""))
        val primitivesSrc = File(gooseDir, "GooseChartPrimitives.kt").readText(Charsets.UTF_8)

        // Rule #6 ("Also that day") in GoosePkActivityRow.kt & GoosePkDoseDetailScreen.kt
        val rowSrc = File(gooseDir, "GoosePkActivityRow.kt").readText(Charsets.UTF_8)
        assertTrue(rowSrc.contains("Also that day"))
        assertTrue("Move 5: Today rows must use GoosePkHorizonBar", rowSrc.contains("GoosePkHorizonBar("))
        val detailSrc = File(gooseDir, "GoosePkDoseDetailScreen.kt").readText(Charsets.UTF_8)
        assertTrue(detailSrc.contains("Also that day"))
        assertTrue(detailSrc.contains("Night pending"))
        assertTrue("Move 4: Dose detail must render 7D USUAL baseline header", detailSrc.contains("PkSevenDayUsualBar("))
        assertTrue("Move 4: Dose detail must partition confounded matches under divider", detailSrc.contains("WITH OTHER FACTORS"))

        // Verify L1 (updated plotX/rightGutterPx + dp-scaled pin snap radius) & Move 1 (hollow-core gating)
        val unifiedSrc = File(gooseDir, "GooseUnifiedDayProfileChart.kt").readText(Charsets.UTF_8)
        assertTrue("L1: Unified chart pointerInput must track plotX via rememberUpdatedState", unifiedSrc.contains("rememberUpdatedState(plotX)"))
        assertTrue(File(gooseDir, "GoosePkVerticalWaterfallMath.kt").readText().contains("fun pkPlumeDrawsSolidEdge("))
        assertTrue("Move 1: Unified multi-week chart must render hollow-core depot band", primitivesSrc.contains("depotBandPath"))

        // Verify M1 (ethanol disclaimer on workout panel) & Move 3 (one time axis per screen, docked in SleepScrubber)
        val panelSrc = File(gooseDir, "GoosePkSurfaceContextPanels.kt").readText(Charsets.UTF_8)
        assertTrue("M1: Workout panel must reference PkEthanolModel.EPISTEMIC_DISCLAIMER", panelSrc.contains("PkEthanolModel.EPISTEMIC_DISCLAIMER"))
        val sleepScrubberSrc = File(gooseDir, "GooseSleepScrubber.kt").readText(Charsets.UTF_8)
        assertTrue(sleepScrubberSrc.contains("GoosePkLuminanceStrip("))
        assertFalse(sleepScrubberSrc.contains("GoosePkAlignedWindowRibbon"))
        val workoutPanelBlock = panelSrc.substringAfter("fun GooseWorkoutPkContextPanel").substringBefore("fun formatOvernightPkSummaryAtEpoch")
        assertFalse("Move 3: Workout panel must not draw mismatched mini-ribbon chart", workoutPanelBlock.contains("GoosePkAlignedWindowRibbon"))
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
        val merged = DoseWikiCatalogParser.mergeWithClinicalCatalog(
            PkCompoundCatalog.ALL,
            DoseWikiCatalogParser.parseTsv(fixtureTsv),
        )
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
                compoundId = PkCompoundCatalog.ETHANOL.id,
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
        val alcoholChip = chart.availableKineticCompounds.first { it.first == PkCompoundCatalog.ETHANOL.id }
        assertEquals("Alcohol", alcoholChip.second)

        // H1 + L2: PhaseEnvelope active-compound peak summary & 24h rest peak line
        val modafinilSeries = chart.series.first { it.compoundId == "modafinil" }
        assertTrue(modafinilSeries.isPhaseEnvelope)
        val activePeak = formatActiveCompoundPeakSummary(modafinilSeries)
        assertEquals("Peak phase (100% rel.)", activePeak)
        assertFalse("PhaseEnvelope must never print mg: $activePeak", activePeak.contains("mg", ignoreCase = true))

        val restLine = format24hRestPeakLine(modafinilSeries, chart.yAxisUnitLabel)
        assertEquals("Modafinil · 100% peak intensity", restLine)
        assertFalse("Must never contain double percent '% %': $restLine", restLine.contains("% %"))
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
                spec = PkCompoundCatalog.CAFFEINE,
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
                compoundId = PkCompoundCatalog.ETHANOL.id,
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
    fun similarDayBaselineGaugeAndCleanFirstPartitioningWorkHonestyFirst() {
        // Move 4: Baseline formatting, dot gauge centering/clamping, and clean-first partitioning
        val baseline = PkSevenDayUsualBaseline(
            deepMinutes = 88.4,
            restingHrBpm = 52.6,
            hrvMs = 68.2,
            recoveryPct = 79.6,
        )
        assertEquals("Usual: Deep 88m · RHR 53 · HRV 68 · Chg 80%", formatSevenDayUsualLine(baseline))
        assertEquals(null, formatSevenDayUsualLine(PkSevenDayUsualBaseline()))

        assertEquals(0.5f, computeBaselineDotPosition(52.0, 52.0, 12.0)!!, 1e-4f)
        assertEquals(0.92f, computeBaselineDotPosition(120.0, 52.0, 12.0)!!, 1e-4f)
        assertEquals(0.08f, computeBaselineDotPosition(10.0, 52.0, 12.0)!!, 1e-4f)
        assertEquals(null, computeBaselineDotPosition(null, 52.0, 12.0))

        val baseDose = createDoseEventForSpec(
            id = "d_ref",
            spec = PkCompoundCatalog.CAFFEINE,
            quantity = DoseQuantity(100.0, DoseUnit.MG),
            takenAtEpochSec = 1_700_000_000L,
        )
        val confounded = PkSimilarDayMatch(
            referenceDose = baseDose.copy(id = "d_conf"),
            matchTierLabel = "Close match",
            timeDiffMinutes = 15,
            doseDiffPct = 0.0,
            outcome = PkDayBodyOutcome(dayIso = "2026-11-28", confounders = setOf("Alcohol")),
        )
        val clean = PkSimilarDayMatch(
            referenceDose = baseDose.copy(id = "d_clean"),
            matchTierLabel = "Close match",
            timeDiffMinutes = 20,
            doseDiffPct = 0.05,
            outcome = PkDayBodyOutcome(dayIso = "2026-11-25", confounders = emptySet()),
        )
        val (cleanList, confoundedList) = partitionSimilarDaysCleanFirst(listOf(confounded, clean))
        assertEquals(listOf("d_clean"), cleanList.map { it.referenceDose.id })
        assertEquals(listOf("d_conf"), confoundedList.map { it.referenceDose.id })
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
                spec = PkCompoundCatalog.CAFFEINE,
                quantity = DoseQuantity(120.0, DoseUnit.MG),
                takenAtEpochSec = day.atTime(8, 0).atZone(zone).toEpochSecond(),
            ),
        )
        store.logDose(
            createDoseEventForSpec(
                id = "caf_2",
                spec = PkCompoundCatalog.CAFFEINE,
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
        val cafRows = rows.filter { it.compoundId == PkCompoundCatalog.CAFFEINE.id }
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
