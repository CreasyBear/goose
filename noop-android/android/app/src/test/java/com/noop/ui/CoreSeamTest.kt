package com.noop.ui

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.noop.biohack.BiohackJsonCodec
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.InMemoryBiohackStore
import com.noop.biohack.PkProgram
import com.noop.biohack.ProgramKind
import com.noop.biohack.FakeCoreBiohackSeam
import com.noop.biohack.levelUnitLabel
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.ScheduleStepKind
import com.noop.biohack.pk.StepAdvanceMode
import com.noop.core.CoreBiohack
import com.noop.core.CoreDoseRules
import com.noop.core.CoreGoose
import com.noop.core.CoreGooseWire
import com.noop.data.DueGroupDto
import com.noop.data.DueReads
import com.noop.data.GoldenSnapshot
import com.noop.data.GoldenSnapshotContract
import com.noop.data.InjectionSiteCode
import com.noop.data.InventoryLotDto
import com.noop.data.JournalCoreBundle
import com.noop.data.JournalCoreReads
import com.noop.data.ProgramKindCode
import com.noop.data.ProgramSummaryDto
import com.noop.data.StackRecipeDto
import com.noop.domain.JournalCatalogItem
import com.noop.domain.JournalKind
import com.noop.domain.loadJournalCatalogItems
import com.noop.domain.saveJournalCatalogItems
import com.noop.ui.biohack.EditableTitrationStep
import com.noop.ui.biohack.ProgramShape
import com.noop.ui.biohack.StudioCadence
import com.noop.ui.biohack.StudioScheduleIdentity
import com.noop.ui.biohack.assembleStudioDraft
import com.noop.ui.biohack.studioStart
import com.noop.ui.biohack.studioSteps
import com.noop.ui.designsystem.components.GooseMark
import com.noop.ui.designsystem.GooseCompoundColors
import com.noop.ui.designsystem.GooseDarkTokens
import com.noop.ui.journal.JournalPage
import com.noop.ui.journal.JournalSources
import com.noop.ui.presenter.DosesUiModel
import com.noop.ui.today.DueRows
import com.noop.ui.today.TodayDueLayout
import com.noop.ui.today.TodayGolden
import com.noop.ui.today.TodayLevels
import com.noop.ui.trends.TrendsBloodwork
import com.noop.ui.trends.TrendsHistory
import com.noop.ui.trends.ExposurePhysiologyModel
import java.io.File
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Stage C · Android seams: the live wiring, the 12-hue compound palette and the schema v6 persistence the three
 * Door handovers left open. Core answers are fed through `CoreBiohack.callSeam` with the golden contract's own
 * wire shapes, so the bridge is proven without the JNI library.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CoreSeamTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()

    @After
    fun clearSeam() {
        CoreBiohack.callSeam = null
        CoreGoose.callSeam = null
    }

    private fun golden(id: String): GoldenSnapshot {
        var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir.parentFile != null && !File(dir, "spec/golden-snapshots").isDirectory) dir = dir.parentFile
        return GoldenSnapshotContract.decode(File(dir, "spec/golden-snapshots/$id.json").readText())
    }

    private val json = GoldenSnapshotContract.json

    // ---- one colour for each compound -------------------------------------------------------------------------------

    /** Every page that draws a compound draws it in the colour of its place, and in no other when two of them share one. */
    @Test
    fun aCompoundHasOneColourOnEveryPage() {
        val tokens = GooseDarkTokens
        val s = golden("01_twelve_simultaneous_multi_route")
        val history = TrendsHistory.fromGolden(s)
        val trends = ExposurePhysiologyModel.fromGolden(s.trends, 21, history.compounds, history.calibration.isCalibrated)
        val ribbon = trends.spec(tokens = tokens).lanes.first { it.id == ExposurePhysiologyModel.EXPOSURE_ID }.series
        val src = JournalSources.fromGolden(s)
        val week = JournalPage.weekLoad(src, tokens)!!.spec.lanes.flatMap { it.series }
        val river = JournalPage.phosphorRiverSpec(
            src, com.noop.ui.designsystem.instruments.PhosphorRiverMode.Overlay, tokens,
            choice = CoreBiohack.LevelChoice(src.dayCore!!.channels.map { it.compoundId }.take(4), emptyList()),
        )!!.curves
        val drawn = (ribbon + week).map { it.id to it.colorOverride } + river.map { it.id to it.color }
        assertTrue(ribbon.isNotEmpty() && week.size >= 4 && river.isNotEmpty())
        drawn.forEach { (id, color) -> assertEquals(id, GooseCompoundColors.forCompound(id, tokens), color) }
        assertTrue("two of twelve share one of four colours, and both keep it", drawn.map { it.second }.toSet().size < drawn.map { it.first }.toSet().size)
        val sema = com.noop.biohack.pk.ClinicalCatalog.SEMAGLUTIDE_SC.id
        val onToday = TodayLevels(TodayGolden.core(s)).mark(sema) as GooseMark.Place
        assertEquals(GooseCompoundColors.forCompound(sema, tokens), tokens.compoundPalette[onToday.n % tokens.compoundPalette.size])
        assertTrue(GooseCompoundColors.forCompound(sema, tokens) in tokens.compoundPalette)
        assertEquals("a compound with no place has no colour of its own", tokens.core21.textTertiary, GooseCompoundColors.forCompound("never_logged_x7", tokens))
    }

    // ---- CoreBiohack journal bridge --------------------------------------------------------------------------------

    private fun coreAnswers(s: GoldenSnapshot): (String, String) -> String? = { op, _ ->
        when (op) {
            CoreBiohack.DUE_GROUPS -> JSONObject()
                .put("dayIso", s.biologicalDay)
                .put("dueGroups", org.json.JSONArray(json.encodeToString(kotlinx.serialization.builtins.ListSerializer(DueGroupDto.serializer()), s.today.dueGroups)))
                .put("dueCount", s.today.dueGroups.sumOf { it.items.size })
                .put("overdueCount", 0)
                .put("comingUpCount", 0)
                .put("activeLotStatuses", org.json.JSONArray())
                .put("slots", org.json.JSONArray(s.today.dueGroups.flatMap { g ->
                    g.items.map { i ->
                        JSONObject().put("slotKey", i.slotKey).put("scheduleId", i.scheduleId).put("dueAtEpochSec", g.dueAtEpochSec)
                            .put("phase", "DUE").put("stepIndex", 0).put("usableLots", org.json.JSONArray())
                    }
                }))
                .put("scheduleStates", org.json.JSONArray())
                .toString()
            CoreBiohack.VIAL_LOTS -> JSONObject()
                .put("lots", org.json.JSONArray(json.encodeToString(kotlinx.serialization.builtins.ListSerializer(InventoryLotDto.serializer()), s.substances.inventoryLots)))
                .toString()
            CoreBiohack.ADHERENCE_CALENDAR -> json.encodeToString(com.noop.data.AdherenceSummaryDto.serializer(), s.adherenceSummary)
            CoreBiohack.STACK_RECIPES -> """{"recipes":[{"id":"r1","name":"AM stack","signature":"sig","timingLabel":"Morning","defaultHourMin":480,"active":true,"pinned":false,"items":[{"compoundId":"caffeine","doseAmount":100.0,"doseUnit":"MG","route":"ORAL","formulation":"IMMEDIATE_RELEASE","timingOffsetMinutes":0}]}]}"""
            CoreBiohack.SNAPSHOT_24H -> null
            CoreBiohack.PROGRAM_HORIZON -> """{"programId":"p","fromDayIso":"2026-01-01","toDayIso":"2026-01-28","adherence7dPct":90.0,"adherence28dPct":85.0,"programAdherencePct":88.0,"schedules":[{"scheduleId":"s","compoundId":"tirzepatide_sc","overallPeakCanonical":12.5,"overallTroughCanonical":3.5}]}"""
            CoreBiohack.PROGRAM_RESPONSE_ROLLUP -> rollupWire(s)
            CoreBiohack.DOOR_BUNDLE -> doorBundleWire(s)
            else -> null
        }
    }

    private fun doorBundleWire(s: GoldenSnapshot): String = json.encodeToString(
        CoreBiohack.DoorBundleResponse.serializer(),
        CoreBiohack.DoorBundleResponse(
            dayIso = s.biologicalDay,
            dueGroups = s.today.dueGroups,
            activeLotAlerts = s.today.activeLotAlerts,
            inventoryLots = s.substances.inventoryLots,
            stackRecipes = listOf(StackRecipeDto("r1", "AM stack", "sig", "Morning", 480, 1)),
            programs = listOf(
                ProgramSummaryDto(
                    id = "p1",
                    title = "Tirzepatide · On/off cycle",
                    kind = ProgramKindCode.CYCLE,
                    startDayIso = "2026-01-01",
                    endDayIso = null,
                    active = true,
                    cycleOnDays = 5,
                    cycleOffDays = 2,
                    adherencePct = 88.0,
                    peakCanonical = 12.5,
                    troughCanonical = 3.5,
                    trialStatusBadge = null,
                ),
            ),
            programRollups = s.programRollups.take(1).map {
                it.copy(bodyWeightDelta = it.bodyWeightDelta.copy(deltaMean = -1.44, isAbstained = false))
            },
            adherenceSummary = s.adherenceSummary,
            siteRecommendations = s.substances.siteRecommendations,
        ),
    )

    private fun rollupWire(s: GoldenSnapshot): String {
        val r = s.programRollups.first()
        fun delta(d: com.noop.data.MetricDeltaDto) = JSONObject(json.encodeToString(com.noop.data.MetricDeltaDto.serializer(), d))
        val weight = r.bodyWeightDelta.copy(deltaMean = -1.44, isAbstained = false)
        return JSONObject()
            .put("programId", r.programId).put("title", r.title).put("startDayIso", r.startDayIso).put("endDayIso", JSONObject.NULL)
            .put("preProgramBaselineDays", r.preProgramBaselineDays).put("onProgramMetricDays", r.onProgramMetricDays)
            .put("progressBanner", JSONObject.NULL).put("dosesTaken", r.dosesTaken).put("dosesPlanned", r.dosesPlanned)
            .put("adherencePct", r.adherencePct ?: JSONObject.NULL)
            .put("overallRhrDelta", delta(r.rhrDelta)).put("overallHrvDelta", delta(r.hrvDelta))
            .put("overallRecoveryDelta", delta(r.recoveryDelta)).put("overallDeepDelta", delta(r.deepDelta))
            .put("overallRemDelta", delta(r.remDelta)).put("overallStressDelta", delta(r.remDelta))
            .put("bodyWeightKgDelta", delta(weight)).put("stepRollups", org.json.JSONArray())
            .put("biomarkerDeltas", org.json.JSONArray()).put("trialStatusBadge", JSONObject.NULL).put("trialState", JSONObject.NULL)
            .toString()
    }

    @Test
    fun journalOpsDecodeOntoTheGoldenContract() = runBlocking {
        val s = golden("01_twelve_simultaneous_multi_route")
        CoreBiohack.callSeam = coreAnswers(s)
        val due = CoreBiohack.dueGroups(CoreBiohack.DueGroupsArgs(nowEpochSec = s.today.nowEpochSec))
        assertEquals(s.today.dueGroups, due.dueGroups)
        val lots = CoreBiohack.vialLots(CoreBiohack.VialLotsArgs(nowEpochSec = s.today.nowEpochSec))
        assertEquals(s.substances.inventoryLots, lots.lots)
        val cal = CoreBiohack.adherenceCalendar(CoreBiohack.AdherenceCalendarArgs(fromDayIso = "2026-01-01", toDayIso = "2026-01-02", nowEpochSec = 0))
        assertEquals(s.adherenceSummary, cal)
        val rollup = CoreBiohack.programResponseRollup(CoreBiohack.ProgramResponseRollupArgs(programId = "x", nowEpochSec = 0)).toRollupDto()
        assertEquals(-1.44, rollup.bodyWeightDeltaKg!!, 1e-9)
        val recipes = CoreBiohack.stackRecipes(CoreBiohack.StackRecipesArgs(nowEpochSec = 0))
        assertEquals("AM stack", recipes.recipes.single().name)
        // snapshot24h now carries Core's programs, scored lots and site advice instead of dropping them.
        val snap = JSONObject(CoreGooseWire.encode(CoreGooseWire.CoreSubstancesSnapshot(0, 1, 0, emptyList(), emptyList(), 0.0, emptyList(), emptyList(), emptyList()).let { it }).toString())
            .put("sampleCount", 0)
            .put("programs", org.json.JSONArray(json.encodeToString(kotlinx.serialization.builtins.ListSerializer(com.noop.data.ProgramSummaryDto.serializer()), s.substances.programs)))
            .put("inventoryLots", org.json.JSONArray(json.encodeToString(kotlinx.serialization.builtins.ListSerializer(InventoryLotDto.serializer()), s.substances.inventoryLots)))
            .put("siteRecommendations", JSONObject().put("sched-1", "ABDOMEN_UR"))
        val decoded = CoreBiohack.decodeSnapshot24h(snap)
        assertEquals(s.substances.programs, decoded.programs)
        assertEquals(s.substances.inventoryLots, decoded.inventoryLots)
        assertEquals(InjectionSiteCode.ABDOMEN_UR, decoded.siteRecommendations["sched-1"])
    }

    /** The words of the core's `DaySlot`, `SlotResult` and `FilledSlotWire`, as the bridge writes them. */
    @Test
    fun aDaysSlotsHaveTheirTimesAndWhatBecameOfThem() = runBlocking {
        val sent = mutableListOf<JSONObject>()
        CoreBiohack.callSeam = { op, args ->
            sent += JSONObject(args)
            when (op) {
                CoreBiohack.DAY_SLOTS -> """{"slots":[{"slotKey":"sched:am:2026-12-19","scheduleId":"am","programId":"p","compoundId":"caffeine",
                    "amount":150,"unit":"MG","dueAtSec":1797670800,"dayIso":"2026-12-19","stepIndex":0,"result":"takenLate","doseId":"d",
                    "loggedByHand":[{"doseId":"h","takenAtSec":1797660000}]},{"slotKey":"sched:pm:2026-12-19","scheduleId":"pm","compoundId":"caffeine",
                    "amount":50,"unit":"MG","dueAtSec":1797680800,"dayIso":"2026-12-19","stepIndex":1,"result":"skipped","loggedByHand":[]}],
                    "unreadable":["old"]}"""
                else -> """{"slots":[{"slotKey":"sched:am:2026-12-19","compoundId":"caffeine","dueAtEpochSec":1797670800,"amount":150,"unit":"MG",
                    "filledBy":0},{"slotKey":"sched:pm:2026-12-19","compoundId":"caffeine","dueAtEpochSec":1797680800,"amount":50,"unit":"MG"}]}"""
            }
        }
        val raw = CoreBiohack.wire.decodeFromString(CoreBiohack.DaySlotsResponse.serializer(), CoreBiohack.callSeam!!(CoreBiohack.DAY_SLOTS, "{}")!!)
        assertEquals(listOf(CoreBiohack.SlotResultCode.takenLate, CoreBiohack.SlotResultCode.skipped), raw.slots.map { it.result })
        assertEquals(listOf(1797670800L, 1797680800L), raw.slots.map { it.dueAtSec })
        assertEquals(listOf("d", null), raw.slots.map { it.doseId })
        assertEquals("h", raw.slots.first().loggedByHand.single().doseId)
        assertEquals(listOf("old"), raw.unreadable)

        val draft = CoreBiohack.DoseDraftWire(
            requestId = "r", compoundId = "caffeine", compoundName = "Caffeine", amount = CoreBiohack.DoseAmountDraftWire.Known(150.0, "MG"),
            route = "ORAL", formulation = "IMMEDIATE_RELEASE", zoneId = "UTC",
        )
        val filled = CoreBiohack.slotsFilledBy("/none.sqlite", null, 1_797_675_000L, listOf(draft))
        assertEquals(listOf(0, null), filled.slots.map { it.filledBy })
        assertEquals("r", sent.last().getJSONArray("drafts").getJSONObject(0).getString("requestId"))
    }

    @Test
    fun aDriftedWireThrowsInsteadOfReadingZero() = runBlocking {
        CoreBiohack.callSeam = { _, _ -> """{"lots":[{"id":"x"}]}""" }
        val failed = runCatching { CoreBiohack.vialLots(CoreBiohack.VialLotsArgs(nowEpochSec = 0)) }
        assertTrue(failed.isFailure)
    }

    @Test
    fun journalCoreBundleFillsLiveDoorTwoAndDoorOneFromTheCore() = runBlocking {
        val s = golden("01_twelve_simultaneous_multi_route")
        CoreBiohack.callSeam = coreAnswers(s)
        val store = InMemoryBiohackStore(emitMutationSignal = false)
        store.upsertProgram(PkProgram("p1", "Tirzepatide · On/off cycle", ProgramKind.CYCLE, "2026-01-01", cycleOnDays = 5, cycleOffDays = 2))
        val bundle = JournalCoreReads.load(store, "/tmp/goose_biohack.sqlite", ZoneOffset.UTC, s.today.nowEpochSec, s.biologicalDay, snapshot = null)
        assertTrue(bundle.fromCore)
        assertEquals(s.today.dueGroups, bundle.dueGroups)
        assertEquals(s.substances.inventoryLots, bundle.lots)
        assertEquals(s.adherenceSummary, bundle.adherence)
        assertEquals(88.0, bundle.programs.single().adherencePct!!, 1e-9)
        assertEquals(12.5, bundle.programs.single().peakCanonical!!, 1e-9)
        assertEquals(-1.44, bundle.rollups.single().bodyWeightDeltaKg!!, 1e-9)
        assertEquals("AM stack", bundle.stackRecipes.single().name)

        // Both doors live: one due list, with the advised site and the vial of each slot as the core gave them.
        val due = DueReads.day(CoreBiohack.dueGroups(CoreBiohack.DueGroupsArgs(nowEpochSec = s.today.nowEpochSec)), ClinicalCatalog.ALL)
        val item = s.today.dueGroups.flatMap { it.items }.first { it.recommendedSite != null }
        assertEquals(s.today.dueGroups.sumOf { it.items.size }, due.items.size)
        val model = DosesUiModel(
            selectedDate = LocalDate.parse(s.biologicalDay), journalCore = bundle, nowEpochSec = s.today.nowEpochSec, due = due,
            scheduledSuggestions = DueRows.suggestions(due, emptyList(), ZoneOffset.UTC),
        )
        val src = JournalSources.fromLive(model, ZoneOffset.UTC)
        assertEquals(s.substances.inventoryLots.size, src.lots.size)
        assertEquals(bundle.programs, src.programs)
        assertEquals(s.adherenceSummary, src.adherence)
        assertEquals(item.recommendedSite, src.due.flatMap { it.items }.first { it.compoundId == item.compoundId }.site)
        assertTrue(JournalPage.dueRows(src).single().site != null)
        val today = TodayDueLayout.due(due.items.map { it.copy(phase = CoreBiohack.DueSlotPhase.DUE) }, emptyMap(), s.today.nowEpochSec)
        assertEquals(item.recommendedSite, today.first { it.id == item.slotKey }.item.site)
    }

    @Test
    fun withoutTheNativeCoreOnlyAndroidsOwnProgramsAreListed() = runBlocking {
        val store = InMemoryBiohackStore(emitMutationSignal = false)
        store.upsertProgram(PkProgram("p1", "Magnesium · Daily stack", ProgramKind.STACK, "2026-01-01"))
        val bundle = JournalCoreReads.load(store, "/tmp/x.sqlite", ZoneOffset.UTC, 0L, "2026-01-02", snapshot = null)
        assertFalse(bundle.fromCore)
        assertEquals(listOf("p1"), bundle.programs.map { it.id })
        assertNull("no Core-scored adherence is invented", bundle.programs.single().adherencePct)
        assertTrue(bundle.rollups.isEmpty())
        assertEquals(JournalCoreBundle().adherence, bundle.adherence)
    }

    @Test
    fun liveBloodworkIntervalsComeFromTheWearersOwnPanels() {
        val panels = listOf(
            com.noop.biohack.BiomarkerPanel("a", "2026-01-01", "Lab", listOf(com.noop.biohack.BiomarkerReading("apob", "ApoB", 110.0, "mg/dL", "2026-01-01"))),
            com.noop.biohack.BiomarkerPanel("b", "2026-03-01", "Lab", listOf(com.noop.biohack.BiomarkerReading("apob", "ApoB", 88.0, "mg/dL", "2026-03-01"))),
        )
        val rollup = golden("01_twelve_simultaneous_multi_route").programRollups.first().copy(startDayIso = "2026-02-01", endDayIso = null)
        val intervals = TrendsBloodwork.intervals(panels, listOf(rollup))
        val apob = intervals.single()
        assertEquals(-22.0, apob.absoluteDelta!!, 1e-9)
        assertEquals("2026-01-01", apob.previousDate)
        assertEquals(listOf(rollup.programId), apob.activeProgramIds)
        assertNull("no dose mean is invented", apob.meanDailyDoseCanonical)
    }

    // ---- Schema v6: programs, cycles, trials, custom behaviours ----------------------------------------------------

    @Test
    fun programStudioBuildsTheCycleAndTheTrialItSaves() {
        val spec = ClinicalCatalog.MAGNESIUM_GLYCINATE
        val rows = listOf(EditableTitrationStep.of(DoseQuantity(200.0, DoseUnit.MG), 28))
        fun draft(shape: ProgramShape, id: String, route: com.noop.biohack.pk.Route = spec.defaultRoute) =
            checkNotNull(assembleStudioDraft(
                null, StudioScheduleIdentity("s$id", "p$id"), LocalDate.of(2026, 1, 1), ZoneOffset.UTC,
                spec, shape, StudioCadence.Daily, "08:00", "08:00", rows, "5", "2", "7", "14", route,
            ).first)
        val cycle = draft(ProgramShape.OnOffCycle, "1")
        assertEquals(5, cycle.cycleOnDays)
        assertEquals(2, cycle.cycleOffDays)
        assertEquals("p1", cycle.programId)
        val trial = draft(ProgramShape.NofOneTrial, "2")
        assertEquals(listOf(ScheduleStepKind.WASHOUT, ScheduleStepKind.ACTIVE, ScheduleStepKind.WASHOUT), trial.steps.map { it.stepKind })
        assertEquals(listOf(7, 14, 7), trial.steps.map { it.durationDays })
        // Stored as the form shows them, and as what is usual for the compound where the user left them alone.
        assertEquals(spec.defaultRoute to spec.defaultFormulation, cycle.route to cycle.formulation)
        val picked = draft(ProgramShape.OnOffCycle, "3", com.noop.biohack.pk.Route.SUBLINGUAL)
        assertEquals(com.noop.biohack.pk.Route.SUBLINGUAL to spec.defaultFormulation, picked.route to picked.formulation)
    }

    /** PROGRAMS-009, PROGRAMS-013: a titration waits for its doses, says so in the store and to the core, and keeps saying so when read back. */
    @Test
    fun aTitrationFromTheFormWaitsForItsDosesAndAnEditKeepsIt() {
        val spec = ClinicalCatalog.SEMAGLUTIDE_SC
        val rows = listOf(0.25, 0.5).map { EditableTitrationStep.of(DoseQuantity(it, DoseUnit.MG), 28) }
        val (steps, error) = studioSteps(rows, weekly = true)
        assertNull(error)
        fun build(shape: ProgramShape) = checkNotNull(assembleStudioDraft(
            null, StudioScheduleIdentity("s1", "p1"), LocalDate.of(2026, 1, 1), ZoneOffset.UTC,
            spec, shape, StudioCadence.Weekly, "08:00", "08:00", rows, "5", "2", "7", "14",
        ).first)
        val titration = build(ProgramShape.SteppedTitration)
        assertEquals(steps.map { it.doseQuantity }, titration.steps.map { it.doseQuantity })
        assertEquals(StepAdvanceMode.ACTUAL_DOSE_ALIGNED, titration.stepAdvanceMode)
        assertEquals(StepAdvanceMode.CALENDAR, build(ProgramShape.OnOffCycle).stepAdvanceMode)

        val stored = BiohackJsonCodec.encodeSchedule(titration)
        assertEquals("ACTUAL_DOSE_ALIGNED", JSONObject(stored).getString("stepAdvanceMode"))
        assertEquals(titration, BiohackJsonCodec.decodeSchedule(stored))
        assertFalse("a schedule that goes by date is stored as it always was", JSONObject(BiohackJsonCodec.encodeSchedule(build(ProgramShape.OnOffCycle))).has("stepAdvanceMode"))
        val wire = CoreGooseWire.ScheduleRecord.of(titration)
        assertEquals("ACTUAL_DOSE_ALIGNED", CoreGooseWire.encode(wire).getString("stepAdvanceMode"))
        assertEquals(wire, CoreGooseWire.decodeSchedule(CoreGooseWire.encode(wire)))
        // The core gets the program as stored: its own first day and each step's minute, so it works neither out.
        val dated = titration.copy(startDayIso = "2026-01-02", steps = titration.steps.map { it.copy(targetLocalMin = 60) })
        val sent = CoreGooseWire.encode(CoreGooseWire.ScheduleRecord.of(dated))
        assertEquals("2026-01-02", sent.getString("startDayIso"))
        assertEquals(60, sent.getJSONArray("steps").getJSONObject(0).getInt("targetLocalMin"))
    }

    /** PROGRAMS-013, PROGRAMS-047: a step in µg of a compound listed in mg is edited and saved in µg, to the last digit. */
    @Test
    fun anEditedStepKeepsItsOwnUnit() {
        val row = EditableTitrationStep.of(DoseQuantity(62.55, DoseUnit.MCG), 28)
        assertEquals("62.55", row.dose.amountText)
        val (steps, _) = studioSteps(listOf(row), weekly = false)
        assertEquals(DoseQuantity(62.55, DoseUnit.MCG), steps.single().doseQuantity)
        assertEquals("62.55 µg daily", steps.single().label)
        assertEquals("Step 1: enter valid positive dose and duration days.", studioSteps(listOf(row.copy(dose = row.dose.copy(amountText = ""))), false).second)
    }

    /** PROGRAMS-047, SUPPLY-035: tapping another unit gives the same dose or an empty field. The number never stays as it was. */
    @Test
    fun aUnitTapConvertsOrClearsThroughTheCore() = runBlocking {
        CoreGoose.callSeam = { op, args ->
            val sent = JSONObject(args)
            assertEquals(CoreDoseRules.UNIT_CHANGE, op)
            assertEquals("0.25", sent.getString("amountText"))
            if (sent.getString("toUnit") == "MCG") """{"amountText":"250","unit":"MCG","amount":250}""" else """{"amountText":"","unit":"ML"}"""
        }
        val entry = CoreDoseRules.DoseEntry("0.25", DoseUnit.MG)
        assertEquals(CoreDoseRules.DoseEntry("250", DoseUnit.MCG), CoreDoseRules.changeUnit(entry, DoseUnit.MCG))
        assertEquals(CoreDoseRules.DoseEntry("", DoseUnit.ML), CoreDoseRules.changeUnit(entry, DoseUnit.ML))
        CoreGoose.callSeam = { _, _ -> null }
        assertEquals("with no answer the field empties", CoreDoseRules.DoseEntry("", DoseUnit.MCG), CoreDoseRules.changeUnit(entry, DoseUnit.MCG))
    }

    /** TODAY-068: a schedule made for 01:00 starts in the small hours that close its day, and opens again on that same day. */
    @Test
    fun aScheduleForOneInTheMorningStartsAtTheEndOfItsDay() {
        val day = LocalDate.of(2026, 12, 8)
        val one = studioStart(day, 60, ZoneOffset.UTC)
        assertEquals("2026-12-09T01:00:00Z", java.time.Instant.ofEpochSecond(one).toString())
        assertEquals(day, com.noop.domain.logicalDay(java.time.Instant.ofEpochSecond(one).atZone(ZoneOffset.UTC)))
        assertEquals("2026-12-08T04:00:00Z", java.time.Instant.ofEpochSecond(studioStart(day, 240, ZoneOffset.UTC)).toString())
    }

    /** DOSES-103: the engine solves a compound dosed in µg in mg, so its level is labelled mg. */
    @Test
    fun aLevelIsLabelledInTheUnitItsNumberIsIn() {
        val inMicrograms = ClinicalCatalog.MELATONIN_IR.copy(defaultDose = DoseQuantity(300.0, DoseUnit.MCG))
        assertEquals("mg", inMicrograms.levelUnitLabel())
        assertEquals("g/dL", ClinicalCatalog.ETHANOL.levelUnitLabel())
    }

    @Test
    fun customBehavioursLiveInSqliteAndPrefsCustomsMigrateOnce() {
        FakeCoreBiohackSeam.install()
        val store = BiohackStoreProvider.openOrShut(app)
        store.replaceCustomBehaviours(emptyList())
        val custom = JournalCatalogItem("Did you cold plunge?", kind = JournalKind.Numeric("min"), sortIndex = 12, custom = true)
        val starter = JournalCatalogItem("Did you take magnesium?", displayName = "Magnesium", sortIndex = 1)
        // A catalogue saved before this change kept its custom behaviour in preferences only.
        com.noop.prefs.NoopPrefs.of(app).edit().putString("noop.journalCatalogV2", com.noop.domain.encodeJournalCatalog(listOf(starter, custom))).commit()
        val loaded = loadJournalCatalogItems(app)
        assertTrue(loaded.any { it.canonical == custom.canonical && it.custom && it.kind == JournalKind.Numeric("min") })
        assertEquals(listOf(custom.canonical), store.listCustomBehaviours().map { it.prompt })
        val blob = com.noop.prefs.NoopPrefs.of(app).getString("noop.journalCatalogV2", null)!!
        assertFalse("preferences no longer hold the custom behaviour", blob.contains("cold plunge"))
        // A save writes customs to SQLite and removing one deletes its row.
        saveJournalCatalogItems(app, listOf(starter))
        assertTrue(store.listCustomBehaviours().isEmpty())
        assertFalse(loadJournalCatalogItems(app).any { it.custom })
    }

    @After
    fun tearDownFakeBiohackSeam() {
        FakeCoreBiohackSeam.uninstall()
    }
}
