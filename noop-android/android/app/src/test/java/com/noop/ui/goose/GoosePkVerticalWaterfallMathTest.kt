package com.noop.ui.goose


import com.noop.ui.strain.matches
import com.noop.ui.today.LiveDosePreviewMath
import com.noop.ui.biohack.*
import com.noop.ui.designsystem.PkWaterfallMoveEffect
import com.noop.ui.designsystem.PkWaterfallMoveEvent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import com.noop.biohack.PkCompoundOverride
import com.noop.biohack.PkNocturnalSleepRaw
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSourceKind
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.PkCurveResult
import com.noop.biohack.pk.PkEthanolModel
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class GoosePkVerticalWaterfallMathTest {
    private val math = GoosePkVerticalWaterfallMath

    @Test fun defaultHorizonIs0600To0200AndExtendsForEarlyDoseAndLateBedtimeWithinCaps() {
        val f = PkDisplayFixture()
        assertEquals(f.at(6) to f.at(2, offsetDays = 1), math.resolveDayHorizon(f.day, f.zone, emptyList(), f.at(23)))
        assertEquals(f.at(4) to f.at(5, offsetDays = 1),
            math.resolveDayHorizon(f.day, f.zone, listOf(f.at(5, 15)), f.at(1, 30, 1)))
        assertEquals(f.at(0) to f.at(6, offsetDays = 1),
            math.resolveDayHorizon(f.day, f.zone, listOf(f.at(0, 15)), f.at(5, 45, 1)))
    }

    @Test fun horizonIsDstSafe() = runBlocking {
        val snapshot = PkDisplayFixture().snapshot()
        val zone = ZoneId.of("Europe/London")
        for ((month, day) in listOf(3 to 29, 10 to 25)) {
            val date = LocalDate.of(2026, month, day)
            val early = date.atStartOfDay(zone).plusMinutes(15).toEpochSecond()
            val model = math.buildDayModel(snapshot.copy(day = date,
                todayDoses = listOf(PkDisplayFixture().dose(PkCompoundCatalog.CAFFEINE, early)),
                plannedBedtimeEpochSec = null), zone, early)
            assertEquals(date.atStartOfDay(zone).toEpochSecond(), model.startEpochSec)
            assertEquals(date.plusDays(1).atTime(2, 0).atZone(zone).toEpochSecond(), model.endEpochSec)
            val hours = if (month == 3) 25f else 27f
            assertEquals(hours * 28f + 16f, model.heightDp, 0.001f)
        }
    }

    @Test fun lanesKeepNativeUnitsAndNeverPercentOfPeak() = runBlocking {
        val f = PkDisplayFixture()
        val specs = listOf(PkCompoundCatalog.CAFFEINE, PkCompoundCatalog.L_THEANINE, PkCompoundCatalog.ETHANOL, f.modafinil)
        for ((i, spec) in specs.withIndex()) f.dose(spec, f.at(8 + i))
        val lanes = f.model().lanes
        assertEquals(listOf("mg", "mg", "g/dL", "% phase"), lanes.map { it.unitLabel })
        assertTrue(lanes.none { it.scaleChipLabel.contains("peak", ignoreCase = true) })
    }

    @Test fun laneEnvelopeIsNonCrossingLowLeNominalLeHighAtEverySample() = runBlocking {
        val f = PkDisplayFixture()
        for (spec in listOf(PkCompoundCatalog.CAFFEINE, PkCompoundCatalog.ETHANOL, f.modafinil)) f.dose(spec, f.at(8))
        val model = f.model()
        assertEquals(3, model.lanes.size)
        for (lane in model.lanes) {
            assertEquals(model.sampleEpochs.size, lane.high.size)
            assertTrue(lane.high.indices.all { lane.low[it] <= lane.nominal[it] && lane.nominal[it] <= lane.high[it] })
            assertTrue(lane.high.indices.any { lane.low[it] < lane.high[it] })
        }
    }

    @Test fun plumeSolidEdgeIsGatedStrictlyToUserOverride() = runBlocking {
        val f = PkDisplayFixture()
        val dose = f.dose(PkCompoundCatalog.CAFFEINE, f.at(8))
        val population = f.model().lanes.single()
        assertFalse(population.isCollapsed)
        assertFalse(math.pkPlumeDrawsSolidEdge(population.isCollapsed))
        f.store.upsertCompoundOverride(PkCompoundOverride(dose.compoundId, 5.0))
        val personal = f.model().lanes.single()
        assertTrue(personal.isCollapsed)
        assertTrue(math.pkPlumeDrawsSolidEdge(personal.isCollapsed))
        assertArrayEquals(personal.low, personal.high, 0.0)
    }

    @Test fun phaseEnvelopeScaleIsExactly100AndCarriesCc0Disclaimer() = runBlocking {
        val f = PkDisplayFixture()
        val dose = f.dose(f.modafinil, f.at(8))
        val detail = f.loader.loadDoseActivityDetail(dose.id, f.day, f.zone)!!
        val model = math.buildDoseDetailModel(detail, f.zone, emptyList(), null)
        val lane = model.lanes.single()
        assertEquals(100.0, lane.scaleMax, 0.0)
        assertEquals("≤100%", lane.scaleChipLabel)
        assertEquals("DURATION PHASE WINDOW (CC0)", model.rangeLegend)
        assertEquals(PkCurveResult.PHASE_ENVELOPE_DISCLAIMER, model.disclaimer)
        assertTrue(listOf(lane.low, lane.nominal, lane.high).all { values -> values.all { it in 0.0..100.0 } })
    }

    @Test fun ethanolReadoutUsesTwoDecimalBacAndModelCarriesSobrietyDisclaimer() = runBlocking {
        val f = PkDisplayFixture()
        f.dose(PkCompoundCatalog.ETHANOL, f.at(20, 15), 28.0)
        val model = f.model()
        val lane = model.lanes.single()
        val peak = lane.nominal.indices.maxBy { lane.nominal[it] }
        val readout = math.buildScrubReadout(model, model.lanes, model.sampleEpochs[peak], f.zone)
        assertTrue(readout, Regex("Alcohol 0\\.\\d{2}(–0\\.\\d{2})? g/dL").containsMatchIn(readout))
        assertEquals("g/dL", lane.unitLabel)
        assertEquals(PkEthanolModel.EPISTEMIC_DISCLAIMER, model.disclaimer)
    }

    @Test fun weeklyDepotIsACurveOnTheSharedAxesButNeverMovable() = runBlocking {
        val f = PkDisplayFixture()
        f.dose(PkCompoundCatalog.TIRZEPATIDE_SC, f.at(8, offsetDays = -2), 5.0)
        val dose = f.dose(PkCompoundCatalog.TIRZEPATIDE_SC, f.at(8), 5.0, id = "weekly-today")
        f.dose(PkCompoundCatalog.CAFFEINE, f.at(14))
        val latest = f.model()
        assertFalse(latest.events.single { it.doseId == dose.id }.isMovable)
        assertEquals(setOf("caffeine", PkCompoundCatalog.TIRZEPATIDE_SC.id), latest.lanes.map { it.compoundId }.toSet())
        f.store.deleteDose(dose.id)
        val carried = f.model()
        assertEquals("Tirzepatide · D2 peak", carried.depotLabel)
        assertTrue(carried.lanes.any { it.compoundId == PkCompoundCatalog.TIRZEPATIDE_SC.id })
    }

    @Test fun doseCalloutsCarryTimeNameAndPeakAndSleepOnsetLevelsListEveryCompound() = runBlocking {
        val f = PkDisplayFixture()
        f.dose(PkCompoundCatalog.CAFFEINE, f.at(8), 95.0)
        f.dose(PkCompoundCatalog.TIRZEPATIDE_SC, f.at(8, offsetDays = -3), 5.0)
        val model = f.model()
        val coffee = model.events.single { it.kind == PkWaterfallEventKind.DOSE }
        assertTrue(coffee.title, coffee.title.startsWith("8:00\u00A0AM Caffeine"))
        assertTrue(coffee.detail.orEmpty(), coffee.detail.orEmpty().startsWith("peak "))
        assertFalse("one fact per call-out", coffee.detail.orEmpty().contains("·"))
        assertTrue(model.lanes.all { lane -> lane.nominal.any { it > 0.0 } })
        val levels = math.sleepOnsetLevels(model, f.zone)
        assertEquals(model.lanes.map { it.compoundId }, levels.map { it.first.compoundId })
        assertTrue(levels.all { it.second.isNotBlank() })
    }

    @Test fun bedtimeCaffeineIsOneFigureOnTheDayAndTheLogSheet() = runBlocking {
        for (halfLifeOverride in listOf<Double?>(null, 9.0)) {
            val f = PkDisplayFixture()
            val lateLastNight = f.dose(PkCompoundCatalog.CAFFEINE, f.at(22, offsetDays = -1), 400.0, id = "last-night")
            val morning = f.dose(PkCompoundCatalog.CAFFEINE, f.at(8), 600.0)
            halfLifeOverride?.let { f.store.upsertCompoundOverride(com.noop.biohack.PkCompoundOverride(PkCompoundCatalog.CAFFEINE.id, it)) }
            val model = f.model()
            val bed = requireNotNull(model.bedtimeEpochSec)
            val dayFigure = math.sleepOnsetLevels(model, f.zone).single { it.first.compoundId == PkCompoundCatalog.CAFFEINE.id }.second
            val preview = LiveDosePreviewMath.compute(
                PkCompoundCatalog.CAFFEINE, DoseQuantity(0.0001, DoseUnit.MG), f.at(13), existingDoses = listOf(morning),
                plannedBedtimeEpochSec = bed, zone = f.zone,
                overrides = f.store.listCompoundOverrides().associateBy { it.compoundId.lowercase() },
                lookbackDoses = listOf(lateLastNight, morning),
            )
            val sheet = preview.bedtimeWarningLabel.orEmpty().substringAfter(": ").substringBefore(",")
            assertEquals("override=$halfLifeOverride day=$dayFigure sheet=${preview.bedtimeWarningLabel}", dayFigure.substringBefore(" ·"), sheet)
        }
    }

    @Test fun twoDosesOfOneCompoundShareOnePeakCalloutAndKeepOnlyTheirOwnFacts() = runBlocking {
        val f = PkDisplayFixture()
        f.dose(PkCompoundCatalog.CAFFEINE, f.at(8), 120.0)
        f.dose(PkCompoundCatalog.CAFFEINE, f.at(13), 80.0, id = "caffeine-2")
        val model = f.model()
        val doses = model.events.filter { it.kind == PkWaterfallEventKind.DOSE }
        assertTrue(doses.all { it.detail == null })
        val peaks = model.events.filter { it.kind == PkWaterfallEventKind.PEAK }
        assertEquals(1, peaks.size)
        assertTrue(peaks.single().title, peaks.single().title.startsWith("Caffeine peak "))
    }

    @Test fun carriedDepotGetsOneLevelCalloutAtTheTopAndNoIdleLineUnderTheChart() = runBlocking {
        val f = PkDisplayFixture()
        f.dose(PkCompoundCatalog.TIRZEPATIDE_SC, f.at(8, offsetDays = -3), 5.0)
        val model = f.model()
        val level = model.events.single { it.kind == PkWaterfallEventKind.LEVEL }
        assertEquals(model.startEpochSec, level.epochSec)
        assertTrue(level.title, level.title.startsWith("Tirzepatide "))
        assertEquals("", model.restLine)
    }

    @Test fun measuredSleepWithANadirOffsetDrawsAnRhrNadirEvent() = runBlocking {
        val f = PkDisplayFixture()
        f.dose(PkCompoundCatalog.CAFFEINE, f.at(14))
        val snap = f.snapshot()
        val night = snap.nocturnalNadir.copy(sleepStartEpochSec = f.at(23), rhrNadirOffsetHours = 2.0, nadirDelayed = false)
        val event = math.buildDayModel(snap.copy(nocturnalNadir = night), f.zone, f.at(23))
            .events.single { it.kind == PkWaterfallEventKind.NADIR }
        assertEquals(f.at(1, offsetDays = 1), event.epochSec)
        assertEquals("2h after onset", event.detail)
        assertTrue(f.model().events.none { it.kind == PkWaterfallEventKind.NADIR })
    }

    @Test fun nonKineticAndUnknownDosesGetEventRowsButNoLane() = runBlocking {
        val f = PkDisplayFixture()
        f.dose(PkCompoundCatalog.MAGNESIUM_GLYCINATE, f.at(8))
        f.dose(PkCompoundCatalog.CAFFEINE, f.at(9), unknown = true)
        val model = f.model()
        assertFalse(model.isEmpty)
        assertTrue(model.lanes.isEmpty())
        val doses = model.events.filter { it.kind == PkWaterfallEventKind.DOSE }
        assertEquals(listOf("intake · no curve", "amount unrecorded"), doses.map { it.detail })
        assertTrue(doses.none { it.isMovable })
    }

    @Test fun fiveCompoundDayCapsVisibleLanesAtFourWithoutHorizontalCollision() {
        for (width in listOf(288f, 358f, 800f)) for (count in 1..5) {
            val columns = math.resolveColumns(width, count)
            assertTrue(columns.visibleLanes in 1..minOf(count, 4))
            if (count >= 4) assertEquals(4, columns.visibleLanes)
            assertTrue(columns.laneW in 24f..128f)
            assertTrue(columns.gutterW >= 100f)
            val bounds = (0 until columns.visibleLanes).map { i ->
                val x = columns.fieldLeft + i * (columns.laneW + PK_WATERFALL_LANE_GAP_DP)
                x to x + columns.laneW
            }
            assertTrue(bounds.all { (a, b) -> a >= columns.spineW && b <= columns.gutterLeft + 0.001f })
            bounds.zipWithNext().forEach { (a, b) -> assertEquals(6f, b.first - a.second, 0.001f) }
            assertEquals(width, columns.gutterLeft + columns.gutterW, 0.001f)
        }
    }

    @Test fun relaxEventOffsetsEnforcesMinGapPreservesOrderAndStaysInBounds() {
        for (cluster in listOf(FloatArray(8) { 160f }, FloatArray(8) { 548f + it })) {
            val y = math.relaxEventOffsets(cluster, 32f, 8f, 560f)
            assertTrue(y.all { it in 8f..560f })
            assertTrue((1..y.lastIndex).all { y[it] - y[it - 1] >= 32f })
            assertArrayEquals(y, math.relaxEventOffsets(cluster, 32f, 8f, 560f), 0f)
        }
    }

    @Test fun snapToDetentLandsOnLocalQuarterHoursAcrossOddOffsets() {
        for (name in listOf("UTC", "Asia/Kolkata", "Asia/Kathmandu")) {
            val zone = ZoneId.of(name)
            val raw = LocalDate.of(2026, 12, 1).atTime(13, 52, 30).atZone(zone).toEpochSecond()
            val local = Instant.ofEpochSecond(math.snapToDetent(raw)).atZone(zone)
            assertEquals(14, local.hour)
            assertEquals(0, local.minute)
            assertEquals(0, local.second)
        }
    }

    @Test fun moveReducerEmitsCommitOnlyFromConfirmSave() {
        val random = Random(37)
        repeat(2000) {
            var state = PkWaterfallMoveState()
            repeat(20) {
                val event = when (random.nextInt(6)) {
                    0 -> PkWaterfallMoveEvent.Arm("dose-${random.nextInt(3)}", 900)
                    1 -> PkWaterfallMoveEvent.DragTo(random.nextLong(9000), 0L..7200L)
                    2 -> PkWaterfallMoveEvent.Release
                    3 -> PkWaterfallMoveEvent.Reset
                    4 -> PkWaterfallMoveEvent.DatasetChanged
                    else -> PkWaterfallMoveEvent.Disarm
                }
                val (next, effect) = math.reducePkWaterfallMove(state, event)
                assertFalse(effect is PkWaterfallMoveEffect.CommitDoseTime)
                state = next
            }
        }
        val armed = PkWaterfallMoveState("dose", 900)
        val valid = math.reducePkWaterfallMove(armed, PkWaterfallMoveEvent.DragTo(1860, 0L..3600L)).first
        val save = PkWaterfallMoveEvent.ConfirmSave(3600, true)
        for ((state, event) in listOf(
            PkWaterfallMoveState() to save, armed to save, armed.copy(previewEpochSec = 900) to save,
            valid to save.copy(nowEpochSec = 1799), valid to save.copy(canCommit = false),
        )) assertEquals(state to null, math.reducePkWaterfallMove(state, event))
        assertEquals(PkWaterfallMoveState() to PkWaterfallMoveEffect.CommitDoseTime("dose", 1800),
            math.reducePkWaterfallMove(valid, save))
    }

    @Test fun plumeAlphasStayLegibleOnCompiledPalette() {
        val surface = GooseDarkTokens.surfaceInstrument
        fun contrast(a: Color, b: Color): Float {
            val scores = listOf(a.luminance(), b.luminance())
            return (scores.max() + 0.05f) / (scores.min() + 0.05f)
        }
        for ((index, ink) in GooseDarkTokens.compoundPalette.withIndex()) {
            val penumbra = ink.copy(alpha = PK_PLUME_PENUMBRA_ALPHA).compositeOver(surface)
            val core = ink.copy(alpha = PK_PLUME_CORE_ALPHA).compositeOver(penumbra)
            assertTrue("compound[$index] penumbra contrast ${contrast(penumbra, surface)}", contrast(penumbra, surface) >= 1.15f)
            assertTrue("compound[$index] core contrast ${contrast(core, penumbra)}", contrast(core, penumbra) >= 1.5f)
        }
    }

    @Test fun previewMovedDoseShiftsOnlyThatLaneAndNeverTouchesTheStore() = runBlocking {
        val f = PkDisplayFixture()
        val coffee = f.dose(PkCompoundCatalog.CAFFEINE, f.at(14), 150.0)
        f.dose(PkCompoundCatalog.L_THEANINE, f.at(15))
        val snap = f.snapshot()
        val model = math.buildDayModel(snap, f.zone, f.at(23))
        val before = f.store.dosesForWindow(model.startEpochSec, model.endEpochSec)
        val preview = math.previewMovedDose(model, snap, coffee.id, f.at(15, 30), f.zone, f.at(23))!!
        assertEquals(before, f.store.dosesForWindow(model.startEpochSec, model.endEpochSec))
        assertTrue(preview.bedtimeAfter!!.nominal > preview.bedtimeBefore!!.nominal)
        assertTrue(preview.summary, Regex("Caffeine 2:00\u00A0PM → 3:30\u00A0PM · Bedtime .+ \\(\\+.+ mg\\)").matches(preview.summary))
        val previewLanes = model.lanes.map { if (it.compoundId == preview.lane.compoundId) preview.lane else it }
        assertNotSame(model.lanes.first(), previewLanes.first())
        assertSame(model.lanes.last(), previewLanes.last())
    }

    @Test fun previewHonoursFedStateAndSaturableEthanol() = runBlocking {
        val base = PkDisplayFixture()
        val f = PkDisplayFixture(meals = listOf(base.at(14)))
        val coffee = f.dose(PkCompoundCatalog.CAFFEINE, f.at(10))
        val drink = f.dose(PkCompoundCatalog.ETHANOL, f.at(18), 28.0)
        f.dose(PkCompoundCatalog.ETHANOL, f.at(20), 28.0, id = "drink-2")
        val snap = f.snapshot()
        val model = math.buildDayModel(snap, f.zone, f.at(23))
        fun peakEpoch(id: String, move: Long): Pair<Long, Long> {
            val lane = model.lanes.first { it.compoundId == id }
            val preview = math.previewMovedDose(model, snap, id, move, f.zone, f.at(23))!!
            return model.sampleEpochs[lane.nominal.indices.maxBy { lane.nominal[it] }] to
                model.sampleEpochs[preview.lane.nominal.indices.maxBy { preview.lane.nominal[it] }]
        }
        val (fasted, fed) = peakEpoch(coffee.id, f.at(14, 15))
        assertTrue(fed - f.at(14, 15) > fasted - coffee.takenAtEpochSec)
        val preview = math.previewMovedDose(model, snap, drink.id, f.at(19, 30), f.zone, f.at(23))!!
        assertFalse(model.lanes.first { it.compoundId == drink.compoundId }.nominal.contentEquals(preview.lane.nominal))
        assertTrue(preview.bedtimeAfter!!.high > preview.bedtimeBefore!!.high)
    }

    @Test fun foodDerivedAndFutureMovesPreviewButCannotCommit() = runBlocking {
        val f = PkDisplayFixture()
        val food = f.dose(PkCompoundCatalog.CAFFEINE, f.at(14), source = DoseSourceKind.FOOD_LOG_MEASURED)
        val snap = f.snapshot()
        val model = math.buildDayModel(snap, f.zone, f.at(16))
        val event = model.events.single { it.doseId == food.id }
        assertTrue(event.isMovable)
        assertFalse(event.canCommit)
        assertEquals(PK_WATERFALL_FOOD_LOCK, event.lockLabel)
        val preview = math.previewMovedDose(model, snap, food.id, f.at(15), f.zone, f.at(16))!!
        assertFalse(preview.canCommit)
        assertEquals(PK_WATERFALL_FOOD_LOCK, preview.blockLabel)
        val future = math.previewMovedDose(model, snap, food.id, f.at(17), f.zone, f.at(16))!!
        assertFalse(future.canCommit)
        assertEquals("FUTURE · PREVIEW ONLY", future.blockLabel)
    }

    @Test fun moveBoundsStayInsideDoseDayAndHorizon() = runBlocking {
        val f = PkDisplayFixture()
        val dose = f.dose(PkCompoundCatalog.CAFFEINE, f.at(8))
        val model = f.model()
        val bounds = math.resolveMoveBounds(model, dose, f.zone)
        assertEquals(f.at(6), bounds.first)
        assertEquals(f.at(0, offsetDays = 1) - 1, bounds.last)
        val clipped = model.copy(endEpochSec = f.at(10))
        assertEquals(f.at(6)..f.at(9), math.resolveMoveBounds(clipped, dose, f.zone))
    }

    @Test fun detailModelFitsScaleClipsHorizonAndKeepsMeasuredNadirAndHrReadout() = runBlocking {
        val clock = PkDisplayFixture()
        val start = clock.at(23)
        val end = clock.at(6, 30, 1)
        val nadir = clock.at(3, offsetDays = 1)
        val hr = listOf(start to 64.0, nadir to 51.0, end to 62.0)
        val f = PkDisplayFixture(sleep = PkNocturnalSleepRaw(start, end, hr))
        val dose = f.dose(PkCompoundCatalog.CAFFEINE, f.at(16, 15), 110.0)
        val detail = f.loader.loadDoseActivityDetail(dose.id, f.day, f.zone)!!
        val model = math.buildDoseDetailModel(detail, f.zone, hr, nadir)
        assertEquals(detail.windowStartEpochSec, model.startEpochSec)
        assertTrue(model.endEpochSec <= detail.windowEndEpochSec)
        assertTrue(model.dpPerHour in 12f..28f)
        val event = model.events.single { it.kind == PkWaterfallEventKind.NADIR }
        assertTrue(event.isMeasured)
        assertEquals(nadir, event.epochSec)
        assertTrue(math.buildScrubReadout(model, model.lanes, nadir, f.zone).contains(" · HR 51 bpm"))
    }

    @Test fun plannedBedtimeIsLabelledPlannedAndMeasuredSleepIsLabelledSleep() = runBlocking {
        val f = PkDisplayFixture()
        f.dose(PkCompoundCatalog.CAFFEINE, f.at(14))
        val snap = f.snapshot()
        val planned = f.model().events.single { it.kind == PkWaterfallEventKind.BEDTIME }
        assertEquals("Bedtime 11:00\u00A0PM", planned.title)
        assertFalse(planned.isMeasured)
        val measured = snap.copy(nocturnalNadir = snap.nocturnalNadir.copy(sleepStartEpochSec = f.at(23, 12)))
        val event = math.buildDayModel(measured, f.zone, f.at(23)).events.single { it.kind == PkWaterfallEventKind.BEDTIME }
        assertEquals("Sleep 11:12\u00A0PM", event.title)
        assertTrue(event.isMeasured)
        assertTrue(event.detail.orEmpty().contains("Caffeine"))
    }

    @Test fun emptyDayModelIsEmptyAndCarryoverOnlyDayIsNot() = runBlocking {
        val f = PkDisplayFixture()
        assertTrue(f.model().isEmpty)
        f.dose(PkCompoundCatalog.CAFFEINE, f.at(20, offsetDays = -1), 150.0)
        val model = f.model()
        assertFalse(model.isEmpty)
        assertTrue(model.events.none { it.kind == PkWaterfallEventKind.DOSE })
        assertEquals("caffeine", model.lanes.single().compoundId)
    }

    @Test fun waterfallAndStripSourcesObeyWriteCopyAndDrawGuards() {
        val dir = locatePkDisplaySources()
        val fileNames = listOf("GoosePkLuminanceStrip.kt", "GoosePkLuminanceMath.kt",
            "GoosePkVerticalWaterfall.kt", "GoosePkVerticalWaterfallMath.kt")
        val copyBans = listOf("tap to", "scrub trace", "safe to drive", "legal to drive", "sobriety confirmed",
            "stored locally only", "zero cloud upload", "runCatching")
        val writeBans = listOf("BiohackStore", "BiohackStoreProvider", "updateDose", "logDose", "deleteDose",
            "Dispatchers.IO", "LocalContext")
        for (name in fileNames) {
            val src = waveDSource(dir, name)
            copyBans.forEach { assertFalse("$name contains $it", src.contains(it, ignoreCase = true)) }
            if (name.contains("VerticalWaterfall")) writeBans.forEach { assertFalse("$name contains $it", src.contains(it)) }
            if (name.endsWith("Math.kt")) assertFalse(src.contains("androidx.compose")) else {
                assertTrue(src.contains(".drawWithCache {"))
                assertTrue(src.contains(".drawBehind {"))
                for (banned in listOf("PathEffect", "Brush.", "Canvas(", "verticalGradient")) assertFalse(src.contains(banned))
            }
        }
        val waterfall = waveDSource(dir, "GoosePkVerticalWaterfall.kt")
        assertTrue(waterfall.contains("BackHandler("))
        assertTrue(waterfall.contains("Orientation.Vertical"))
        assertFalse(File(dir, "GoosePkRibbonChart.kt").exists())
        val move = Regex(Regex.escape(".copy(takenAtEpochSec ="))
        assertEquals(1, move.findAll(waveDSource(dir, "GoosePkScreen.kt")).count())
        assertFalse(move.containsMatchIn(waveDSource(dir, "GoosePkDoseDetailScreen.kt")))
    }
}
