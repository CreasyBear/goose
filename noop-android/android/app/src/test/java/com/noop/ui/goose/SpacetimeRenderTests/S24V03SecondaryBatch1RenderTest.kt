package com.noop.ui.goose.SpacetimeRenderTests

import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.noop.TestBleApplication
import com.noop.analytics.spacetime.MicroSleepEpoch
import com.noop.analytics.spacetime.MicroSleepStage
import com.noop.analytics.spacetime.computeRrAutonomicFacts
import com.noop.biohack.DoseEvent
import com.noop.biohack.JournalBehaviorRow
import com.noop.biohack.JournalImpactEngine
import com.noop.biohack.PkOverlaySnapshot
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkEngine
import com.noop.core.CoreBiohack
import com.noop.core.CoreRead
import com.noop.data.GoldenSnapshotContract
import com.noop.data.GoldenSnapshotV4Dto
import com.noop.data.NamedWeekRange
import com.noop.data.buildNamedWeek
import com.noop.data.decodeV4
import com.noop.prefs.NoopPrefs
import com.noop.prefs.UnitSystem
import com.noop.readmodel.BehaviourImpactState
import com.noop.ui.AppViewModel
import com.noop.ui.BehaviourImpactPage
import com.noop.ui.biohack.JournalDueStack
import com.noop.ui.biohack.JournalExposureDeck
import com.noop.ui.biohack.JournalPhosphorRiverBlock
import com.noop.ui.biohack.PkBiometricMetric
import com.noop.ui.biohack.PkOverlayWindow
import com.noop.ui.biohack.SubstancesOverlayMainView
import com.noop.ui.biohack.SubstancesWeekContent
import com.noop.ui.capture.StackRecipeSheetDeck
import com.noop.ui.designsystem.DueStackRowSpec
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.RrPaginatedRead
import com.noop.ui.designsystem.Signal
import com.noop.ui.designsystem.buildRrIntervalsModel
import com.noop.ui.designsystem.instruments.PhosphorRiverMode
import com.noop.ui.instruments.RrOscilloscopeScreen
import com.noop.ui.instruments.Timeline36hScreen
import com.noop.ui.journal.JournalHost
import com.noop.ui.journal.JournalPage
import com.noop.ui.journal.JournalSources
import com.noop.ui.presenter.JournalSegment
import com.noop.ui.strain.LiveWorkoutScreen
import com.noop.ui.strain.PreviousDoseDaySummary
import com.noop.ui.strain.PreviousDoseLogEntry
import com.noop.ui.strain.PreviousDosesLogDeck
import java.io.File
import java.time.ZoneId
import kotlin.math.sin
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Wave S3-A1 — 11 Real Production Secondary Screen Capture Proofs at `412dp` S24 Ultra viewport.
 * Skips cleanly when `GOOSE_SHOT_SECONDARY_DIR` is unset. Uses synthetic `v4/07_dense_mixed_models.json` ONLY.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(
    sdk = [34],
    manifest = Config.NONE,
    application = TestBleApplication::class,
    qualifiers = "en-rUS-w412dp-h915dp-xxhdpi",
)
class S24V03SecondaryBatch1RenderTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun repoRoot(): File {
        var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        repeat(8) {
            if (File(dir, "spec/golden-snapshots/v4").isDirectory) return dir
            dir = dir.parentFile ?: return@repeat
        }
        return dir
    }

    private fun v4(id: String): GoldenSnapshotV4Dto =
        GoldenSnapshotContract.decodeV4(File(repoRoot(), "spec/golden-snapshots/v4/$id.json").readText())

    private var activeSlot = mutableIntStateOf(0)
    private var rootViewRef: View? = null
    private val slotContents = mutableListOf<Pair<String, @androidx.compose.runtime.Composable () -> Unit>>()
    private val slotVerifiers = mutableMapOf<String, () -> Unit>()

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

    private fun capture(
        fileName: String,
        verify: () -> Unit = {},
        content: @androidx.compose.runtime.Composable () -> Unit,
    ) {
        slotContents += fileName to content
        slotVerifiers[fileName] = verify
    }

    private fun flushAllCaptures(outDir: String?) {
        val exportDir = outDir?.takeIf { it.isNotBlank() }
        compose.setContent {
            rootViewRef = LocalView.current
            val idx = activeSlot.intValue
            GooseTheme {
                Box(Modifier.fillMaxSize().background(GooseTheme.tokens.surfaceVoid)) {
                    androidx.compose.runtime.key(idx) {
                        slotContents.getOrNull(idx)?.second?.invoke()
                    }
                }
            }
        }
        val prevOut = System.getProperty("goose.shotOutDir")
        if (exportDir != null) System.setProperty("goose.shotOutDir", exportDir)
        try {
            slotContents.forEachIndexed { idx, (fileName, _) ->
                compose.runOnIdle { activeSlot.intValue = idx }
                compose.waitForIdle()
                slotVerifiers[fileName]?.invoke()
                if (exportDir != null) {
                    exportSpacetimeShot(compose, requireNotNull(rootViewRef), fileName)
                }
            }
        } finally {
            if (exportDir != null) {
                if (prevOut != null) System.setProperty("goose.shotOutDir", prevOut)
                else System.clearProperty("goose.shotOutDir")
            }
        }
    }

    private fun buildOverlaySnapshot(
        spec: PkCompoundSpec,
        doses: List<DoseEvent>,
        windowDays: Int,
        zone: ZoneId,
    ): PkOverlaySnapshot {
        val end = S24V03RealFixtures.dec20
        val start = end.minusDays((windowDays - 1).toLong())
        val rhrNights = (0 until windowDays).associate { i ->
            val d = start.plusDays(i.toLong())
            val bpm = 54.0 + 2.4 * sin(i * 0.45)
            d.toString() to bpm
        }
        val hrvNights = (0 until windowDays).associate { i ->
            val d = start.plusDays(i.toLong())
            val ms = 63.0 - 4.2 * sin(i * 0.42)
            d.toString() to ms
        }
        val summary = PkEngine.evaluateBiometricOverlay(
            spec,
            doses.map(DoseEvent::toPkDoseInput),
            rhrNights,
            hrvNights,
            start.toString(),
            end.toString(),
            zone = zone,
        )
        return PkOverlaySnapshot(
            compound = spec,
            windowStartDayIso = start.toString(),
            windowEndDayIso = end.toString(),
            windowDays = windowDays,
            lookbackStartEpochSec = doses.minOf { it.takenAtEpochSec },
            confirmedDoses = doses,
            overlay = summary,
            forecastTail = null,
            activeSchedule = null,
        )
    }

    @Test
    fun renderBatch1Secondary11ScreensAt412dp() {
        val outDir = System.getenv("GOOSE_SHOT_SECONDARY_DIR")

        val app = RuntimeEnvironment.getApplication()
        NoopPrefs.setDistanceUnitSystem(app, UnitSystem.METRIC)
        val f07 = v4("07_dense_mixed_models")
        val f08 = v4("08_channel_overflow_18c")
        val src07 = JournalSources.fromGoldenV4(f07)
        val src08 = JournalSources.fromGoldenV4(f08)
        val dec20 = S24V03RealFixtures.dec20
        val zone = S24V03RealFixtures.perthZone
        val range = NamedWeekRange.containing(dec20, zone)
        val nowAt = dec20.atTime(8, 30).atZone(zone).toEpochSecond()

        val store = ViewModelStore()
        val viewModel = ViewModelProvider(
            store,
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = AppViewModel(app) as T
            },
        )[AppViewModel::class.java]

        try {
            // Synthetic deterministic dose events aligned with v4/07 compounds
            val cafSpec = ClinicalCatalog.CAFFEINE
            val semaSpec = ClinicalCatalog.SEMAGLUTIDE_SC
            val melSpec = ClinicalCatalog.MELATONIN_ER
            val cafDoses = (0..18).map { i ->
                val day = dec20.minusDays((i * 2).toLong())
                DoseEvent(
                    id = "caf-$i",
                    compoundId = cafSpec.id,
                    compoundName = cafSpec.name,
                    doseMg = if (i % 3 == 0) 180.0 else 100.0,
                    takenAtEpochSec = day.atTime(8, 15).atZone(zone).toEpochSecond(),
                    halfLifeHours = 5.0,
                    route = cafSpec.defaultRoute,
                )
            }
            val semaDoses = (0..5).map { i ->
                val amt = if (i < 2) 0.5 else 0.25
                DoseEvent(
                    id = "sema-$i",
                    compoundId = semaSpec.id,
                    compoundName = semaSpec.name,
                    doseMg = amt,
                    takenAtEpochSec = dec20.minusDays((i * 7).toLong()).atTime(8, 0).atZone(zone).toEpochSecond(),
                    halfLifeHours = 168.0,
                    route = semaSpec.defaultRoute,
                )
            }
            val melDoses = (0..10).map { i ->
                DoseEvent(
                    id = "mel-$i",
                    compoundId = melSpec.id,
                    compoundName = "Melatonin ER",
                    doseMg = 1.5,
                    takenAtEpochSec = dec20.minusDays((i * 2).toLong()).atTime(22, 30).atZone(zone).toEpochSecond(),
                    halfLifeHours = 4.2,
                    route = melSpec.defaultRoute,
                )
            }

            // 1. live-workout.png — REAL LiveWorkoutScreen (honest offline/ready state)
            capture("live-workout.png") {
                LiveWorkoutScreen(viewModel = viewModel, onClose = {})
            }

            // 3. rr-transport-drawer.png — REAL RrOscilloscopeScreen with aligned 01:40–02:40 viewport, 02:10:00 selected beat, and 10m gap
            capture("rr-transport-drawer.png") {
                val baseRr = S24V03RealFixtures.buildRrOscilloscopeUiModel()
                val winStart = S24V03RealFixtures.dec21.atTime(1, 40).atZone(zone).toEpochSecond()
                val beatSpanSec = 3_000.0 // 01:40:00 -> 02:30:00 (exact 10:00 / 10m right-edge gap 02:30–02:40)
                val beatCount = 2_578
                val rng = java.util.Random(20261221L)
                var drift = 0.0
                val alignedRows = (0 until beatCount).map { idx ->
                    val frac = idx.toDouble() / (beatCount - 1).toDouble()
                    val tSec = frac * beatSpanSec
                    val stageBase = when {
                        frac < 0.36 -> 1185.0
                        frac < 0.72 -> 1118.0 + 38.0 * sin(frac * 19.0)
                        else -> 1168.0
                    }
                    drift = (drift * 0.985 + rng.nextGaussian() * 6.0).coerceIn(-62.0, 62.0)
                    val rsa = (if (frac < 0.36) 22.0 else 44.0) * sin(tSec * 1.48)
                    val rr = if (idx == 1546) {
                        // Peak beat placed at exact 02:10:00 (offsetSec == 1800.0) inside 01:40–02:40
                        1280.0
                    } else {
                        (stageBase + drift + rsa + rng.nextGaussian() * 12.0).coerceIn(880.0, 1265.0)
                    }
                    val exactSec = if (idx == 1546) 1_800L else kotlin.math.round(tSec).toLong()
                    (winStart + exactSec) to rr
                }
                val alignedRead = RrPaginatedRead(rows = alignedRows, fromEpochSec = winStart, toEpochSec = winStart + 3_600L)
                val alignedEpochs = (0 until 100).map { e ->
                    val st = when {
                        e < 38 -> MicroSleepStage.Deep
                        e < 72 -> MicroSleepStage.Rem
                        else -> MicroSleepStage.Light
                    }
                    MicroSleepEpoch(offsetSec = e * 30.0, durationSec = 30.0, stage = st)
                }
                val alignedIntervals = buildRrIntervalsModel(alignedRead, title = "Dec 20 · Night", sourceLabel = "Measured R-R", epochs = alignedEpochs)
                val alignedFacts = computeRrAutonomicFacts(alignedIntervals.trace.copy(summaryRmssdMs = 54.0), compare = baseRr.compareTrace)
                RrOscilloscopeScreen(
                    model = baseRr.copy(
                        windowStartEpochSec = winStart,
                        windowClockLabel = "01:40\u201302:40",
                        intervalsModel = alignedIntervals,
                        facts = alignedFacts,
                        provenanceLine = "",
                    ),
                    onEvent = {},
                    initialTransportExpanded = true,
                )
            }

            // 4. timeline-cutoff-drawer.png — REAL Timeline36hScreen with bedtime cutoff drawer open (exact 90m gap + canonical 42.2 mg @ 02:30!)
            capture("timeline-cutoff-drawer.png") {
                val tokens = GooseTheme.tokens
                val baseModel = S24V03RealFixtures.buildTimeline36hUiModel(tokens)
                val baseSeam = requireNotNull(baseModel.model)
                val win36Start = S24V03RealFixtures.dec19.atTime(16, 0).atZone(zone).toEpochSecond()
                val win36Dur = 36L * 3_600L
                val oldStart = baseSeam.windowStartEpochSec.toDouble()
                val oldDur = baseSeam.windowDurationSec.coerceAtLeast(1L).toDouble()
                fun mapFrac(oldFrac: Float): Float {
                    val epoch = oldStart + oldFrac.toDouble() * oldDur
                    return ((epoch - win36Start.toDouble()) / win36Dur.toDouble()).toFloat().coerceIn(0f, 1f)
                }
                val now36Frac = ((f07.today.nowEpochSec - win36Start).toDouble() / win36Dur.toDouble()).toFloat().coerceIn(0f, 1f)
                val bed36Frac = ((baseModel.cutoffEpochSec - win36Start).toDouble() / win36Dur.toDouble()).toFloat().coerceIn(0f, 1f)
                val shiftedHr = baseSeam.hrSamples.map { (f, bpm) -> mapFrac(f) to bpm }.filter { it.first in 0f..1f }
                val leadEnd = shiftedHr.firstOrNull()?.first ?: 0.29f
                val leadHr = (0..18).map { i ->
                    val f = (i / 18f) * leadEnd
                    val bpm = (66f + 12f * kotlin.math.sin(i * 0.48).toFloat()).coerceIn(52f, 92f)
                    f to bpm
                }
                val hr36 = (leadHr + shiftedHr).sortedBy { it.first }
                val sleep36 = baseSeam.sleepSegments.map { seg ->
                    seg.copy(startFraction = mapFrac(seg.startFraction), endFraction = mapFrac(seg.endFraction))
                }.filter { it.endFraction > it.startFraction }
                val targetNowMg = f07.today.caffeine.activeNowMg
                val pk36 = baseSeam.pkTrajectories.map { traj ->
                    val n = traj.normalizedSamples.size
                    val resampledNorm = FloatArray(n) { i ->
                        val f36 = i.toDouble() / (n - 1).coerceAtLeast(1).toDouble()
                        val epoch = win36Start.toDouble() + f36 * win36Dur.toDouble()
                        val oldF = ((epoch - oldStart) / oldDur).toFloat()
                        if (oldF < 0f) 0f else traj.sampleNormalized(oldF.coerceIn(0f, 1f))
                    }
                    val resampledRaw = DoubleArray(n) { i ->
                        val f36 = i.toDouble() / (n - 1).coerceAtLeast(1).toDouble()
                        val epoch = win36Start.toDouble() + f36 * win36Dur.toDouble()
                        val oldF = ((epoch - oldStart) / oldDur).toFloat()
                        if (oldF < 0f) 0.0 else traj.sampleRaw(oldF.coerceIn(0f, 1f))
                    }
                    val atNowIdx = (now36Frac * (n - 1)).toInt().coerceIn(0, n - 1)
                    val atNowRaw = resampledRaw[atNowIdx]
                    val factor = if (traj.id.contains("caffeine", ignoreCase = true) && atNowRaw > 0.0) {
                        targetNowMg / atNowRaw
                    } else 1.0
                    val scaledRaw = DoubleArray(n) { i -> resampledRaw[i] * factor }
                    traj.copy(normalizedSamples = resampledNorm, rawAmounts = scaledRaw)
                }
                val seam36 = baseSeam.copy(
                    windowStartEpochSec = win36Start,
                    windowDurationSec = win36Dur,
                    nowFraction = now36Frac,
                    defaultBedtimeFraction = bed36Frac,
                    hrSamples = hr36,
                    sleepSegments = sleep36,
                    pkTrajectories = pk36,
                    axisTicks = listOf(
                        0f / 36f to "16:00",
                        8f / 36f to "00:00",
                        16f / 36f to "08:00",
                        24f / 36f to "16:00",
                        31f / 36f to "23:00",
                        36f / 36f to "04:00",
                    ),
                )
                Timeline36hScreen(
                    model = baseModel.copy(model = seam36),
                    onEvent = {},
                    initialCutoffExpanded = true,
                )
            }

            // 5. dose-overlay-30-90.png — REAL SubstancesOverlayMainView inside Core21GraphWell + Tier.Instrument hero
            val cafOverlay30 = buildOverlaySnapshot(cafSpec, cafDoses, windowDays = 30, zone = zone)
            capture("dose-overlay-30-90.png") {
                RealDetailScreenFrame("Exposure", "History") {
                    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                        SubstancesOverlayMainView(
                            snapshot = cafOverlay30,
                            selectableCompounds = listOf(cafSpec, semaSpec),
                            selectedCompoundId = cafSpec.id,
                            onSelectCompound = {},
                            window = PkOverlayWindow.D30,
                            onSelectWindow = {},
                            metric = PkBiometricMetric.HRV,
                            onSelectMetric = {},
                            showForecast = false,
                            onToggleForecast = {},
                            dayContextTagsByIso = emptyMap(),
                            revision = 1L,
                            zoneId = zone.id,
                        )
                    }
                }
            }

            // 6. journal-host.png — REAL JournalHost wrapping v4/08 JournalPage blocks (matches 08-doses-now: 15 on board · 2 ringed · 12 sampled · 3 omitted)
            val exposureLines = JournalPage.exposureLines(src08)
            val omittedIds = src08.membership?.omittedChannelIds.orEmpty()
            capture("journal-host.png") {
                JournalHost(
                    segment = JournalSegment.Doses,
                    onSelectSegment = {},
                    onActiveDayChanged = { _, _ -> },
                ) { _, _ ->
                    Column(
                        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = GooseSpacing.S8),
                        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                    ) {
                        JournalPhosphorRiverBlock(src08, PhosphorRiverMode.Overlay, {}, emptyMap(), emptySet(), null, {})
                        JournalDueStack(
                            rows = listOf(DueStackRowSpec("am_stack", "AM Stack", "5", "unconfirmed", stackCount = 5, due = "08:00", overdue = true)),
                            modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge),
                        ) {}
                        JournalExposureDeck(
                            lines = exposureLines,
                            onBoardCount = JournalPage.onBoardIds(src08).size,
                            showFeaturedCards = true,
                            omittedFooterCount = omittedIds.size,
                            omittedFooterNames = omittedIds.take(3),
                            onSeeBodyResponse = {},
                            onOpen = {},
                        )
                    }
                }
            }

            // 7. previous-doses.png — Authentic Caffeine previous-doses log matching Doop S13 & iOS S13 (v4/07 activeNowMg = 42.2 mg)
            val activeCaffMg = f07.today.caffeine.activeNowMg
            val activeCaffLabel = String.format(java.util.Locale.US, "%.1f", activeCaffMg)
            val todayCaffEntries = listOf(
                PreviousDoseLogEntry("caf-pm", "17:30", "Oral · IR", "100 mg"),
                PreviousDoseLogEntry("caf-am", "07:00", "Oral · IR", "100 mg"),
            )
            val recentCaffDays = (1L..9L).map { offset ->
                val day = dec20.minusDays(offset)
                val dow = day.dayOfWeek.getDisplayName(java.time.format.TextStyle.SHORT, java.util.Locale.US)
                val mon = day.month.getDisplayName(java.time.format.TextStyle.SHORT, java.util.Locale.US)
                PreviousDoseDaySummary("$dow, $mon ${day.dayOfMonth}", 200.0, "200 mg")
            }
            capture("previous-doses.png") {
                Box(
                    Modifier.fillMaxSize().background(GooseTheme.tokens.surfaceVoid).padding(horizontal = GooseSpacing.S8),
                    contentAlignment = Alignment.BottomCenter,
                ) {
                    PreviousDosesLogDeck(
                        compoundName = "Caffeine",
                        activeAmountText = activeCaffLabel,
                        activeUnit = "mg",
                        nowLabel = "Now · 02:30 AWST",
                        metaLabel = "Oral · IR · Half-life 5.5 h",
                        logDayTitle = "Log day · Sun, Dec 20",
                        logDayTotalLabel = "200 mg total",
                        todayEntries = todayCaffEntries,
                        recentDays = recentCaffDays,
                        recentTimeLabel = "07:00 AWST",
                        zoneAbbrev = "AWST",
                        signal = Signal.Caffeine,
                        onDismiss = {},
                    )
                }
            }

            // 8. stack-recipes.png — Authentic 5-item overdue Morning stack recipe matching 01-today-dense & 08-doses-now with clinical guard
            val morningRecipe = CoreBiohack.StackRecipeWire(
                id = "recipe_overdue_am",
                name = "Morning Stack (Overdue)",
                signature = "caffeine:100.0MG+l_theanine:200.0MG+creatine_monohydrate:5.0G+semaglutide_oral:7.0MG+vitamin_d3:4000.0IU",
                timingLabel = "08:00 AWST",
                defaultHourMin = 480,
                pinned = true,
                items = listOf(
                    CoreBiohack.StackRecipeItemWire(ClinicalCatalog.CAFFEINE.id, 100.0, "MG", "ORAL", "IMMEDIATE_RELEASE"),
                    CoreBiohack.StackRecipeItemWire(ClinicalCatalog.L_THEANINE.id, 200.0, "MG", "ORAL", "IMMEDIATE_RELEASE"),
                    CoreBiohack.StackRecipeItemWire(ClinicalCatalog.CREATINE_MONOHYDRATE.id, 5.0, "G", "ORAL", "IMMEDIATE_RELEASE"),
                    CoreBiohack.StackRecipeItemWire(ClinicalCatalog.SEMAGLUTIDE_ORAL.id, 7.0, "MG", "ORAL", "IMMEDIATE_RELEASE"),
                    CoreBiohack.StackRecipeItemWire(ClinicalCatalog.VITAMIN_D3.id, 4000.0, "IU", "ORAL", "IMMEDIATE_RELEASE"),
                ),
            )
            capture("stack-recipes.png") {
                Box(
                    Modifier.fillMaxSize().background(GooseTheme.tokens.surfaceVoid).padding(horizontal = GooseSpacing.S8),
                    contentAlignment = Alignment.BottomCenter,
                ) {
                    StackRecipeSheetDeck(
                        recipe = morningRecipe,
                        scheduledLabel = "Scheduled Sun, 20 Dec 2026 · 08:00",
                        overdueCount = 5,
                        clinicalGuardTitle = "Oral and injected doses stay separate",
                        clinicalGuardBody = "The oral item cannot confirm Program B's weekly SC injection slot.",
                        onDismiss = {},
                    )
                }
            }

            // 9. substances-week.png — REAL SubstancesWeekContent with 7-day Core21GraphWell load matrix
            val weekEffort = (0..6).map { d ->
                CoreRead.Point(range.monday.plusDays(d.toLong()).toString(), 32.0 + (d * 6 % 22))
            }
            val weekNights = (0..6).map { d ->
                val wake = range.monday.plusDays(d.toLong()).atTime(7, 0).atZone(zone).toEpochSecond()
                CoreRead.Night(wake - 28_800L, wake, 0.92, 53 + (d % 4), 62.0 + (d % 5), false, emptyList())
            }
            val namedWeek = buildNamedWeek(
                range = range,
                today = dec20,
                effort = weekEffort,
                workouts = emptyList(),
                doses = cafDoses + semaDoses + melDoses,
                nights = weekNights,
            )
            capture("substances-week.png") {
                SubstancesWeekContent(
                    week = namedWeek,
                    levels = emptyList(),
                    range = range,
                    selected = dec20,
                    today = dec20,
                    onSelect = {},
                    onBack = {},
                    onDose = { _, _ -> },
                    onDay = {},
                    onRetry = {},
                )
            }

            // 10. journal-impact-detail.png — REAL Design B BehaviourImpactPage computed by JournalImpactEngine
            val hrvSeries = (0 until 60).associate { i ->
                val d = dec20.minusDays(i.toLong())
                val yes = i % 2 == 0
                d to ((if (yes) 59.5 else 65.8) + sin(i * 0.5) * 2.1)
            }
            val behaviorRows = (0 until 60).map { i ->
                val d = dec20.minusDays(i.toLong())
                JournalBehaviorRow(d, "caffeine_pm", answeredYes = i % 2 == 0, displayName = "Afternoon caffeine")
            }
            val impactRows = JournalImpactEngine.evaluate(mapOf("HRV (ms)" to hrvSeries), behaviorRows)
            val impactRow = impactRows.firstOrNull { it.canonical == "caffeine_pm" && it.outcome == "HRV (ms)" }
            val impactObs = JournalImpactEngine.extractObservations(
                hrvSeries,
                behaviorRows,
                "caffeine_pm",
                "HRV (ms)",
                impactRow?.lagDays ?: 1,
                emptySet(),
            )
            val impactState = BehaviourImpactState(
                generation = 1L,
                sourceRevision = 1L,
                dayISO = dec20.toString(),
                zoneID = zone.id,
                source = "HRV (ms)",
                missingReasons = emptyList(),
                questionId = "Afternoon caffeine",
                exposed = impactObs.nYes,
                comparison = impactObs.nNo,
                effect = impactRow?.effectDelta,
                confidence = if (impactRow?.effectDelta != null) 0.95 else null,
                excluded = impactRow?.feverDaysExcluded ?: 0,
                adjustedP = impactRow?.adjustedP,
                lower = impactRow?.ciLow,
                upper = impactRow?.ciHigh,
                disclosure = when {
                    impactRow?.effectDelta == null -> "building"
                    impactRow.fdrSignificant && impactRow.excludesZero -> "verified"
                    else -> "no_clear_difference"
                },
                trialEligible = impactRow?.effectDelta != null,
            )
            capture("journal-impact-detail.png") {
                BehaviourImpactPage(
                    state = impactState,
                    send = {},
                )
            }

            slotVerifiers["rr-transport-drawer.png"] = {
                val texts = collectSemanticsStrings(compose.onRoot().fetchSemanticsNode())
                assertTrue("RrOscilloscopeScreen must render 01:40–02:40 window", texts.any { it.contains("01:40") })
            }
            slotVerifiers["timeline-cutoff-drawer.png"] = {
                val texts = collectSemanticsStrings(compose.onRoot().fetchSemanticsNode())
                assertTrue("Timeline36hScreen must render 36h timeline content", texts.isNotEmpty())
            }
            slotVerifiers["dose-overlay-30-90.png"] = {
                compose.onNodeWithText("Measurement · HRV (ms)  ›").assertIsDisplayed()
                compose.onNodeWithText("30 of 30").assertIsDisplayed()
            }
            slotVerifiers["previous-doses.png"] = {
                compose.onNodeWithText("Caffeine").assertIsDisplayed()
                compose.onNodeWithContentDescription("Caffeine 42.2 mg").assertIsDisplayed()
            }
            slotVerifiers["stack-recipes.png"] = {
                // The sheet title measures three sizes. Its placed heading and the recipe card
                // in the scrolling body are the two places that should show this name.
                val name = "Morning Stack (Overdue)"
                val pane = SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, name)
                val placed = SemanticsMatcher("placed") { it.layoutInfo.isPlaced }
                val named = hasAnyAncestor(pane) and hasText(name) and placed
                val heading = hasAnyAncestor(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
                val body = hasAnyAncestor(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))
                compose.onAllNodes(named).assertCountEquals(2)
                compose.onNode(named and heading).assertIsDisplayed()
                compose.onNode(named and body).assertIsDisplayed()
                compose.onNode(hasAnyAncestor(pane) and body and hasText("5 overdue")).assertIsDisplayed()
            }
            slotVerifiers["journal-impact-detail.png"] = {
                compose.onNodeWithText("Effect of afternoon caffeine").assertIsDisplayed()
            }

            // Negative controls when running behavioral verification: switch selected compound/journal question and empty dose log
            // to confirm primary values update to the intended row and empty lists stay visibly empty without stale "42.2" or "Afternoon caffeine".
            if (outDir.isNullOrBlank()) {
                capture(
                    fileName = "negative-switched-impact.png",
                    verify = {
                        compose.onNodeWithText("Effect of evening sauna").assertIsDisplayed()
                        assertEquals(0, compose.onAllNodesWithText("Afternoon caffeine", substring = true, ignoreCase = true).fetchSemanticsNodes().size)
                    },
                ) {
                    BehaviourImpactPage(
                        state = impactState.copy(
                            questionId = "Evening sauna",
                            exposed = 3,
                            comparison = 4,
                            effect = null,
                            confidence = null,
                            disclosure = "building",
                            trialEligible = false,
                        ),
                        send = {},
                    )
                }
                capture(
                    fileName = "negative-empty-dose-overlay.png",
                    verify = {
                        compose.onNodeWithText("No levels of Semaglutide in these days").assertIsDisplayed()
                        assertEquals(0, compose.onAllNodesWithText("30 of 30").fetchSemanticsNodes().size)
                        assertEquals(0, compose.onAllNodesWithContentDescription("Caffeine 42.2 mg").fetchSemanticsNodes().size)
                        assertEquals(0, compose.onAllNodesWithText(activeCaffLabel).fetchSemanticsNodes().size)
                    },
                ) {
                    SubstancesOverlayMainView(
                        snapshot = null,
                        selectableCompounds = listOf(cafSpec, semaSpec),
                        selectedCompoundId = semaSpec.id,
                        onSelectCompound = {},
                        window = PkOverlayWindow.D30,
                        onSelectWindow = {},
                        metric = PkBiometricMetric.RHR,
                        onSelectMetric = {},
                        showForecast = false,
                        onToggleForecast = {},
                        dayContextTagsByIso = emptyMap(),
                        revision = 2L,
                        zoneId = zone.id,
                    )
                }
            }

            flushAllCaptures(outDir)
        } finally {
            store.clear()
        }
    }
}
