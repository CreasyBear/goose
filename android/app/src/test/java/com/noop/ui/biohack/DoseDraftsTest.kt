package com.noop.ui.biohack

import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.Route
import com.noop.biohack.pk.ScheduleStepKind
import com.noop.biohack.pk.StepAdvanceMode
import com.noop.biohack.pk.TitrationStep
import com.noop.core.CoreBiohack
import com.noop.data.AdherenceScopeWindowDto
import com.noop.data.DoseUnitCode
import com.noop.data.RouteCode
import com.noop.ui.capture.CaptureSaveFailure
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What a tray hands the core for its one save, and what Program Studio hands the store for an edit or a new draft. */
class DoseDraftsTest {
    private val due = StagedIntakeItem.Dose(
        "dose:due", ClinicalCatalog.TIRZEPATIDE_SC, "Tirzepatide", DoseQuantity(2.5, DoseUnit.MG), route = Route.SUBCUTANEOUS,
        scheduleId = "s", scheduleSlotKey = "sched:s:2026-12-01", scheduleStepIndex = 1, lotId = "lot_a",
    )
    private val loose = StagedIntakeItem.Dose(
        "dose:caffeine", ClinicalCatalog.CAFFEINE, "Caffeine", DoseQuantity(100.0, DoseUnit.MG), count = 2,
    )
    private val whenDraft = CoreBiohack.DoseWhenDraftWire.At(1_000)

    @Test fun aDraftSaysWhatTheTrayShows() {
        val draft = loose.toDraft(whenDraft, "UTC", null)
        assertEquals(loose.occurrenceId, draft.requestId)
        assertEquals("two of 100 mg", CoreBiohack.DoseAmountDraftWire.Known(200.0, "MG"), draft.amount)
        assertNull(draft.slot)
        assertEquals(CoreBiohack.LotDecisionWire.NotRecorded, draft.lot)
        val scheduled = due.toDraft(whenDraft, "UTC", "program")
        assertEquals(CoreBiohack.DoseSlotRefWire("s", "sched:s:2026-12-01", "program", 1), scheduled.slot)
        assertEquals(CoreBiohack.LotDecisionWire.Confirmed("lot_a"), scheduled.lot)
    }

    @Test fun aRefusalBeforeTheSaveNamesTheDoseItIsAbout() {
        val drafts = listOf(loose.toDraft(whenDraft, "UTC", null), due.toDraft(whenDraft, "UTC", "program"))
        fun answer(vararg refusals: CoreBiohack.DoseRefusalWire) = CoreBiohack.StackShortfallsResponse(emptyList(), refusals.toList())
        val taken = answer(CoreBiohack.DoseRefusalWire("slotAlreadyLogged", due.compoundSpec.id, doseIndex = 1))
        assertEquals("Tirzepatide: The scheduled dose is already logged", refusedBeforeSave(taken, drafts) { null })
        val short = CoreBiohack.StackShortfallsResponse(
            listOf(CoreBiohack.StackShortfallWire(1, due.compoundSpec.id, "Tirzepatide", "lot_a", "Vial A")), emptyList(),
        )
        assertEquals("Tirzepatide: Vial A has too little left", refusedBeforeSave(short, drafts) { null })
        assertNull(refusedBeforeSave(answer(), drafts) { null })
        assertNull("the time has its own line", refusedBeforeSave(answer(CoreBiohack.DoseRefusalWire("futureTime", doseIndex = 0)), drafts) { null })
    }

    /** It came back as 0.25 mg when the compound was measured by mass. */
    @Test fun aRestoredTrayKeepsTheUnitItsAmountWasTypedIn() {
        val drawn = loose.copy(quantity = DoseQuantity(0.25, DoseUnit.ML), count = 1)
        val kept = IntakeStagingPersistence.encode(IntakeStagingState.Staging(listOf(drawn), 1_000))
        val back = IntakeStagingPersistence.decode(kept) as IntakeStagingState.Staging
        assertEquals(DoseQuantity(0.25, DoseUnit.ML), (back.items.single() as StagedIntakeItem.Dose).quantity)
    }

    @Test fun oneTrayIsOneSaveAndAChangedTrayIsAnother() {
        assertEquals(stackRequestId(listOf(due, loose)), stackRequestId(listOf(due, loose.copy(note = "later"))))
        assertNotEquals(stackRequestId(listOf(due, loose)), stackRequestId(listOf(loose)))
    }

    @Test fun aRetryAfterATakeBackRenamesOnlyWhatWasTakenBack() {
        val receipt = UndoableCommitReceipt(
            "r", "2026-12-01", 0, summaryLabel = "Intake partly saved", insertedDoseIds = listOf("dose:x"), insertedFoodIds = emptyList(),
        )
        val retry = CaptureSaveFailure(receipt, IllegalStateException(), rolledBack = true, takenBackItems = setOf(due.occurrenceId))
            .retryDraft(IntakeStagingState.Staging(listOf(due, loose), 1_000)) as IntakeStagingState.Staging
        val ids = retry.items.map { (it as StagedIntakeItem.Dose).occurrenceId }
        assertNotEquals(due.occurrenceId, ids[0])
        assertEquals("saved before, so it keeps the id the core knows it by", loose.occurrenceId, ids[1])
    }

    private val perth: ZoneId = ZoneId.of("Australia/Perth")
    private val sampleToday: LocalDate = LocalDate.of(2026, 12, 22)

    /**
     * Sample Creatine schedule (`spec/sample-person.json:259`, `journal-v6-sample.sql:121,146`):
     * 5 g at 07:30 (`targetLocalMin = 450`), Monday through Saturday (`cycleOnDays = 6, cycleOffDays = 1`,
     * anchored on Monday `2026-11-23`), paused (`active = false`).
     */
    private fun pausedCreatineSchedule(
        scheduleId: String = "creatine",
        programId: String? = "creatine",
        startDayIso: String? = null,
        note: String = "",
    ): DoseSchedule = DoseSchedule(
        id = scheduleId,
        compoundId = ClinicalCatalog.CREATINE_MONOHYDRATE.id,
        startEpochSec = 1_795_390_200L, // 2026-11-23T07:30+08:00 (Monday)
        active = false,
        steps = listOf(
            TitrationStep(
                stepIndex = 0,
                doseQuantity = DoseQuantity(5.0, DoseUnit.G),
                intervalHours = 24.0,
                durationDays = 28,
                targetLocalMin = 450,
            ),
        ),
        route = Route.ORAL,
        programId = programId,
        cycleOnDays = 6,
        cycleOffDays = 1,
        cycleAnchorDayIso = "2026-11-23",
        startDayIso = startDayIso,
        note = note,
    )

    private fun overviewForSchedule(
        schedule: DoseSchedule,
        id: String = schedule.programId ?: schedule.id,
        isProgram: Boolean = schedule.programId != null,
        title: String = "Creatine Monohydrate",
    ): CoreBiohack.ProgramOverviewDto {
        val spec = checkNotNull(ClinicalCatalog.findByIdOrAlias(schedule.compoundId))
        val firstStep = schedule.steps.first()
        val started = schedule.startDayIso ?: schedule.cycleAnchorDayIso ?: "2026-11-23"
        val window = AdherenceScopeWindowDto(taken = 17, due = 18, fromDay = started, toDay = sampleToday.toString())
        val distinctIntervals = schedule.steps.map { it.intervalHours }.distinct()
        return CoreBiohack.ProgramOverviewDto(
            id = id,
            title = title,
            isProgram = isProgram,
            stands = if (schedule.active) CoreBiohack.ProgramStands.Running else CoreBiohack.ProgramStands.Paused,
            firstDoseAtEpochSec = schedule.startEpochSec,
            startedDayIso = started,
            lastDayIso = null,
            doses = listOf(
                CoreBiohack.ProgramOverviewDose(
                    scheduleId = schedule.id,
                    compoundId = spec.id,
                    compoundName = spec.name,
                    amount = firstStep.doseQuantity.amount,
                    unit = DoseUnitCode.valueOf(firstStep.doseQuantity.unit.name),
                    route = RouteCode.valueOf(schedule.route.name),
                ),
            ),
            howOften = CoreBiohack.ProgramHowOften(
                intervalHours = distinctIntervals.singleOrNull(),
                cycleOnDays = schedule.cycleOnDays,
                cycleOffDays = schedule.cycleOffDays,
            ),
            timesMinutes = schedule.steps.mapNotNull { it.targetLocalMin }.distinct().sorted(),
            taken28 = window,
            takenSoFar = window,
            missedDays = 1,
            steps = schedule.steps.mapIndexed { idx, st ->
                CoreBiohack.ProgramStepDto(
                    number = idx + 1,
                    amount = st.doseQuantity.amount,
                    unit = DoseUnitCode.valueOf(st.doseQuantity.unit.name),
                    doses = st.durationDays,
                    logged = 0,
                    isNow = idx == 0,
                )
            },
            stepState = CoreBiohack.ProgramStepState.Last,
            trialParts = emptyList(),
        )
    }

    private fun isCycleDoseDay(schedule: DoseSchedule, day: LocalDate): Boolean {
        val on = requireNotNull(schedule.cycleOnDays)
        val off = requireNotNull(schedule.cycleOffDays)
        val anchor = LocalDate.parse(requireNotNull(schedule.cycleAnchorDayIso))
        val offset = ChronoUnit.DAYS.between(anchor, day)
        val slot = Math.floorMod(offset, (on + off).toLong()).toInt()
        return slot < on
    }

    private fun assertMondayThroughSaturdayCycle(schedule: DoseSchedule) {
        assertEquals(6, schedule.cycleOnDays)
        assertEquals(1, schedule.cycleOffDays)
        assertEquals("2026-11-23", schedule.cycleAnchorDayIso)
        val monday = LocalDate.of(2026, 11, 23)
        assertEquals(DayOfWeek.MONDAY, monday.dayOfWeek)
        for (offset in 0L..5L) {
            val day = monday.plusDays(offset)
            assertTrue("$day (${day.dayOfWeek}) must be an active cycle day", isCycleDoseDay(schedule, day))
        }
        val sunday = monday.plusDays(6)
        assertEquals(DayOfWeek.SUNDAY, sunday.dayOfWeek)
        assertFalse("$sunday (SUNDAY) must be the 1 off day", isCycleDoseDay(schedule, sunday))
    }

    private fun editScheduleThroughStudio(
        editingSchedule: DoseSchedule,
        amount: Double,
        unit: DoseUnit,
        startTimeText: String? = null,
    ): DoseSchedule {
        val spec = checkNotNull(ClinicalCatalog.findByIdOrAlias(editingSchedule.compoundId))
        val identity = resolveStudioScheduleIdentity(
            editingSchedule = editingSchedule,
            compoundId = spec.id,
            newScheduleId = { error("must not mint new scheduleId when editing existing schedule") },
            newProgramId = { error("must not mint new programId when editing existing schedule") },
        )
        val shape = initialStudioShape(editingSchedule, spec)
        val cadence = initialStudioCadence(editingSchedule, spec)
        val seedTime = seedStudioStartTime(editingSchedule, perth)
        val nonWashoutSteps = editingSchedule.steps.filter { it.stepKind != ScheduleStepKind.WASHOUT }
        val stepRows = nonWashoutSteps.mapIndexed { idx, step ->
            val doseAmount = if (idx == 0) amount else step.doseQuantity.amount
            val doseUnit = if (idx == 0) unit else step.doseQuantity.unit
            EditableTitrationStep.of(DoseQuantity(doseAmount, doseUnit), step.durationDays)
        }
        val (draft, err) = assembleStudioDraft(
            editingSchedule = editingSchedule,
            identity = identity,
            selectedDate = sampleToday,
            zone = perth,
            selectedSpec = spec,
            shape = shape,
            cadence = cadence,
            startTimeText = startTimeText ?: seedTime,
            seedTime = seedTime,
            stepRows = stepRows,
            onDaysText = (editingSchedule.cycleOnDays ?: 5).toString(),
            offDaysText = (editingSchedule.cycleOffDays ?: 2).toString(),
            washoutDaysText = (editingSchedule.steps.firstOrNull { it.stepKind == ScheduleStepKind.WASHOUT }?.durationDays ?: 7).toString(),
            activeDaysText = (nonWashoutSteps.firstOrNull()?.durationDays ?: 14).toString(),
            route = editingSchedule.route,
            formulation = editingSchedule.formulation,
        )
        assertNull(err)
        return checkNotNull(draft)
    }

    @Test
    fun pausedSampleCreatineDraftPreservesMonToSatCyclePausedStateAndIdentityAcrossReopen() {
        val sampleCreatine = pausedCreatineSchedule(scheduleId = "creatine", programId = "creatine", startDayIso = null)
        val overview = overviewForSchedule(sampleCreatine)
        assertEquals(CoreBiohack.ProgramStands.Paused, overview.stands)
        assertNull("paused 6-on/1-off Creatine must be editable", ProgramWords(overview, perth, sampleToday).notEditable)

        val resolved = resolveEditableProgramSchedule(overview, listOf(sampleCreatine), ClinicalCatalog.ALL)
        assertTrue(resolved is ProgramScheduleResolution.Eligible)
        val target = (resolved as ProgramScheduleResolution.Eligible).schedule
        assertFalse(target.active)
        assertEquals(28, target.steps.single().durationDays)
        assertEquals(StepAdvanceMode.CALENDAR, target.stepAdvanceMode)
        assertEquals("07:30", seedStudioStartTime(target, perth))
        assertEquals(StudioCadence.Daily, initialStudioCadence(target, ClinicalCatalog.CREATINE_MONOHYDRATE))
        assertMondayThroughSaturdayCycle(target)

        // First edit: update dose 5 g -> 3 g and time 07:30 -> 08:00 while paused (cycle 6/1 unchanged).
        val firstDraft = editScheduleThroughStudio(target, amount = 3.0, unit = DoseUnit.G, startTimeText = "08:00")
        assertEquals("creatine", firstDraft.id)
        assertEquals("creatine", firstDraft.programId)
        assertFalse("editing a paused schedule must never implicitly resume it", firstDraft.active)
        assertEquals(1_795_390_200L, firstDraft.startEpochSec)
        assertNull("schedule without stored startDayIso does not invent one on the page", firstDraft.startDayIso)
        assertEquals(24.0, firstDraft.steps.single().intervalHours, 1e-9)
        assertEquals("unchanged 6/1 cycle must preserve stored durationDays=28", 28, firstDraft.steps.single().durationDays)
        assertEquals(StepAdvanceMode.CALENDAR, firstDraft.stepAdvanceMode)
        assertEquals(480, firstDraft.steps.single().targetLocalMin)
        assertMondayThroughSaturdayCycle(firstDraft)

        // Reopen / retry edit back to 5 g at 07:30: identity, paused state, durationDays=28, stepAdvanceMode, and Mon-Sat cycle remain intact.
        val reopenedDraft = editScheduleThroughStudio(firstDraft, amount = 5.0, unit = DoseUnit.G, startTimeText = "07:30")
        assertEquals("creatine", reopenedDraft.id)
        assertEquals("creatine", reopenedDraft.programId)
        assertFalse(reopenedDraft.active)
        assertEquals(DoseQuantity(5.0, DoseUnit.G), reopenedDraft.steps.single().doseQuantity)
        assertEquals(24.0, reopenedDraft.steps.single().intervalHours, 1e-9)
        assertEquals(28, reopenedDraft.steps.single().durationDays)
        assertEquals(StepAdvanceMode.CALENDAR, reopenedDraft.stepAdvanceMode)
        assertEquals(450, reopenedDraft.steps.single().targetLocalMin)
        assertMondayThroughSaturdayCycle(reopenedDraft)
    }

    @Test
    fun allFourAdmittedIntervalsPreserveExactCadencePausedStateAndDistinctIdsAcrossEditAndReopen() {
        val expectedCaptions = mapOf(
            24.0 to "Daily at 07:30",
            48.0 to "Every 2 days at 07:30",
            72.0 to "Every 3 days at 07:30",
            168.0 to "Weekly on Mon at 07:30",
        )
        for (hours in listOf(24.0, 48.0, 72.0, 168.0)) {
            val tag = hours.toInt()
            val scheduleId = "sched-creatine-$tag"
            val programId = "prog-creatine-$tag"
            val steadyPaused = DoseSchedule(
                id = scheduleId,
                compoundId = ClinicalCatalog.CREATINE_MONOHYDRATE.id,
                startEpochSec = 1_795_390_200L,
                active = false,
                steps = listOf(
                    TitrationStep(
                        stepIndex = 0,
                        doseQuantity = DoseQuantity(5.0, DoseUnit.G),
                        intervalHours = hours,
                        durationDays = 28,
                        targetLocalMin = 450,
                    ),
                ),
                route = Route.ORAL,
                programId = programId,
                startDayIso = "2026-11-23",
                note = "steady-$tag",
            )
            val overview = overviewForSchedule(steadyPaused, id = programId, isProgram = true)
            assertNull("interval ${hours}h must be editable on ProgramsPage", ProgramWords(overview, perth, sampleToday).notEditable)

            val resolved = resolveEditableProgramSchedule(overview, listOf(steadyPaused), ClinicalCatalog.ALL)
            assertTrue("interval ${hours}h must resolve as Eligible", resolved is ProgramScheduleResolution.Eligible)
            val target = (resolved as ProgramScheduleResolution.Eligible).schedule

            val cadence = initialStudioCadence(target, ClinicalCatalog.CREATINE_MONOHYDRATE)
            assertEquals(hours, cadence.intervalHours, 1e-9)
            assertEquals(expectedCaptions[hours], cadence.summaryAt("07:30", " on Mon"))

            // Amount-only edit must never collapse 48h -> 24h or 72h -> 168h.
            val amountEdited = editScheduleThroughStudio(target, amount = 3.5, unit = DoseUnit.G)
            assertEquals(scheduleId, amountEdited.id)
            assertEquals(programId, amountEdited.programId)
            assertNotEquals(amountEdited.id, amountEdited.programId)
            assertFalse(amountEdited.active)
            assertEquals("2026-11-23", amountEdited.startDayIso)
            assertEquals("steady-$tag", amountEdited.note)
            assertEquals(DoseQuantity(3.5, DoseUnit.G), amountEdited.steps.single().doseQuantity)
            assertEquals("amount-only edit must preserve exact ${hours}h interval", hours, amountEdited.steps.single().intervalHours, 1e-9)
            assertEquals(28, amountEdited.steps.single().durationDays)
            assertEquals(StepAdvanceMode.CALENDAR, amountEdited.stepAdvanceMode)
            assertEquals(450, amountEdited.steps.single().targetLocalMin)

            // Reopen and edit time (07:30 -> 08:15): exact intervalHours, durationDays, and stepAdvanceMode still preserved.
            val timeEdited = editScheduleThroughStudio(amountEdited, amount = 4.0, unit = DoseUnit.G, startTimeText = "08:15")
            assertEquals(scheduleId, timeEdited.id)
            assertEquals(programId, timeEdited.programId)
            assertFalse(timeEdited.active)
            assertEquals(hours, timeEdited.steps.single().intervalHours, 1e-9)
            assertEquals(28, timeEdited.steps.single().durationDays)
            assertEquals(StepAdvanceMode.CALENDAR, timeEdited.stepAdvanceMode)
            assertEquals(495, timeEdited.steps.single().targetLocalMin)

            // Multi-step stepped titration preserves BOTH CALENDAR and ACTUAL_DOSE_ALIGNED stepAdvanceMode and step durations.
            for (mode in listOf(StepAdvanceMode.CALENDAR, StepAdvanceMode.ACTUAL_DOSE_ALIGNED)) {
                val titrationScheduleId = "sched-titration-$tag-${mode.name.lowercase()}"
                val titrationProgramId = "prog-titration-$tag-${mode.name.lowercase()}"
                val titrationPaused = DoseSchedule(
                    id = titrationScheduleId,
                    compoundId = ClinicalCatalog.SEMAGLUTIDE_SC.id,
                    startEpochSec = 1_795_390_200L,
                    active = false,
                    steps = listOf(
                        TitrationStep(0, DoseQuantity(0.25, DoseUnit.MG), hours, 28, targetLocalMin = 450),
                        TitrationStep(1, DoseQuantity(0.5, DoseUnit.MG), hours, 56, targetLocalMin = 450),
                    ),
                    route = Route.SUBCUTANEOUS,
                    programId = titrationProgramId,
                    stepAdvanceMode = mode,
                    startDayIso = "2026-11-23",
                )
                val editedTitration = editScheduleThroughStudio(titrationPaused, amount = 0.3, unit = DoseUnit.MG)
                assertEquals(titrationScheduleId, editedTitration.id)
                assertEquals(titrationProgramId, editedTitration.programId)
                assertFalse(editedTitration.active)
                assertEquals("amount-only edit must preserve stored stepAdvanceMode=$mode", mode, editedTitration.stepAdvanceMode)
                assertEquals(listOf(hours, hours), editedTitration.steps.map { it.intervalHours })
                assertEquals(listOf(28, 56), editedTitration.steps.map { it.durationDays })
                assertEquals(listOf(0.3, 0.5), editedTitration.steps.map { it.doseQuantity.amount })

                val reopenedTitration = editScheduleThroughStudio(editedTitration, amount = 0.35, unit = DoseUnit.MG, startTimeText = "09:00")
                assertEquals(mode, reopenedTitration.stepAdvanceMode)
                assertEquals(listOf(hours, hours), reopenedTitration.steps.map { it.intervalHours })
                assertEquals(listOf(28, 56), reopenedTitration.steps.map { it.durationDays })
            }
        }
    }

    @Test
    fun standaloneLegacyPausedScheduleDraftKeepsNullProgramIdAndExactIntervalAcrossReopen() {
        for (hours in listOf(24.0, 48.0, 72.0, 168.0)) {
            val standaloneId = "sched-standalone-${hours.toInt()}"
            val standalone = DoseSchedule(
                id = standaloneId,
                compoundId = ClinicalCatalog.CREATINE_MONOHYDRATE.id,
                startEpochSec = 1_795_390_200L,
                active = false,
                steps = listOf(
                    TitrationStep(0, DoseQuantity(5.0, DoseUnit.G), hours, 28, targetLocalMin = 450),
                ),
                route = Route.ORAL,
                programId = null,
                startDayIso = "2026-11-23",
                note = "legacy standalone ${hours.toInt()}h",
            )
            val overview = overviewForSchedule(standalone, id = standaloneId, isProgram = false)
            val resolved = resolveEditableProgramSchedule(overview, listOf(standalone), ClinicalCatalog.ALL)
            val target = (resolved as ProgramScheduleResolution.Eligible).schedule
            assertNull(target.programId)

            val firstEdit = editScheduleThroughStudio(target, amount = 2.5, unit = DoseUnit.G, startTimeText = "07:15")
            assertEquals(standaloneId, firstEdit.id)
            assertNull("standalone edit must preserve null programId instead of fabricating program_*", firstEdit.programId)
            assertFalse(firstEdit.active)
            assertEquals("2026-11-23", firstEdit.startDayIso)
            assertEquals("legacy standalone ${hours.toInt()}h", firstEdit.note)
            assertEquals(hours, firstEdit.steps.single().intervalHours, 1e-9)
            assertEquals(28, firstEdit.steps.single().durationDays)
            assertEquals(StepAdvanceMode.CALENDAR, firstEdit.stepAdvanceMode)
            assertEquals(435, firstEdit.steps.single().targetLocalMin)

            val secondEdit = editScheduleThroughStudio(firstEdit, amount = 3.0, unit = DoseUnit.G)
            assertEquals(standaloneId, secondEdit.id)
            assertNull(secondEdit.programId)
            assertFalse(secondEdit.active)
            assertEquals(hours, secondEdit.steps.single().intervalHours, 1e-9)
            assertEquals(28, secondEdit.steps.single().durationDays)
            assertEquals(StepAdvanceMode.CALENDAR, secondEdit.stepAdvanceMode)
            assertEquals(DoseQuantity(3.0, DoseUnit.G), secondEdit.steps.single().doseQuantity)
        }
    }

    @Test
    fun newScheduleDraftGeneratesFreshProgramAndScheduleIdsStartsActiveAndSupportsAllFourIntervals() {
        val spec = ClinicalCatalog.CREATINE_MONOHYDRATE
        val identity = resolveStudioScheduleIdentity(editingSchedule = null, compoundId = spec.id)
        assertNotNull("new draft must mint a non-null programId", identity.programId)
        assertTrue(identity.programId!!.startsWith("program_"))
        assertTrue(identity.scheduleId.startsWith("sched_${spec.id}_"))

        for (cadence in StudioCadence.entries) {
            val (draft, err) = assembleStudioDraft(
                editingSchedule = null,
                identity = identity,
                selectedDate = sampleToday,
                zone = perth,
                selectedSpec = spec,
                shape = ProgramShape.DailyStack,
                cadence = cadence,
                startTimeText = "07:30",
                seedTime = "08:00",
                stepRows = listOf(EditableTitrationStep.of(DoseQuantity(5.0, DoseUnit.G), 28)),
                onDaysText = "6",
                offDaysText = "1",
                washoutDaysText = "7",
                activeDaysText = "14",
            )
            assertNull(err)
            val built = checkNotNull(draft)
            assertTrue("new draft starts active", built.active)
            assertEquals(identity.scheduleId, built.id)
            assertEquals(identity.programId, built.programId)
            assertEquals("2026-12-22", built.startDayIso)
            assertEquals(cadence.intervalHours, built.steps.single().intervalHours, 1e-9)
            assertEquals(450, built.steps.single().targetLocalMin)
        }
    }

    @Test
    fun programPageScheduleLookupFailsClosedOnMissingAmbiguousMismatchedAndUnsupportedCadenceSchedules() {
        val valid = pausedCreatineSchedule(scheduleId = "sched-creatine-1", programId = "prog-creatine-1", startDayIso = "2026-11-23")
        val overview = overviewForSchedule(valid, id = "prog-creatine-1", isProgram = true)

        // 1. Empty program.doses -> NoProgramDose
        val noDoses = resolveEditableProgramSchedule(overview.copy(doses = emptyList()), listOf(valid), ClinicalCatalog.ALL)
        assertEquals(
            ProgramScheduleResolution.Rejected.Reason.NoProgramDose,
            (noDoses as ProgramScheduleResolution.Rejected).reason,
        )

        // 2. Missing schedule -> MissingSchedule
        val missing = resolveEditableProgramSchedule(overview, emptyList(), ClinicalCatalog.ALL)
        assertEquals(
            ProgramScheduleResolution.Rejected.Reason.MissingSchedule,
            (missing as ProgramScheduleResolution.Rejected).reason,
        )

        // 3. Duplicate / ambiguous scheduleId -> AmbiguousScheduleId
        val duplicate = resolveEditableProgramSchedule(overview, listOf(valid, valid.copy(note = "duplicate")), ClinicalCatalog.ALL)
        assertEquals(
            ProgramScheduleResolution.Rejected.Reason.AmbiguousScheduleId,
            (duplicate as ProgramScheduleResolution.Rejected).reason,
        )

        // 4. Wrong programId or detached null programId -> ProgramMismatch
        val wrongProgram = resolveEditableProgramSchedule(overview, listOf(valid.copy(programId = "prog-other")), ClinicalCatalog.ALL)
        assertEquals(
            ProgramScheduleResolution.Rejected.Reason.ProgramMismatch,
            (wrongProgram as ProgramScheduleResolution.Rejected).reason,
        )
        val detachedFromProgram = resolveEditableProgramSchedule(overview, listOf(valid.copy(programId = null)), ClinicalCatalog.ALL)
        assertEquals(
            ProgramScheduleResolution.Rejected.Reason.ProgramMismatch,
            (detachedFromProgram as ProgramScheduleResolution.Rejected).reason,
        )

        // 5. Standalone overview whose schedule acquired a non-null programId -> ProgramMismatch
        val standaloneOverview = overview.copy(id = "sched-creatine-1", isProgram = false)
        val joinedProgram = resolveEditableProgramSchedule(standaloneOverview, listOf(valid), ClinicalCatalog.ALL)
        assertEquals(
            ProgramScheduleResolution.Rejected.Reason.ProgramMismatch,
            (joinedProgram as ProgramScheduleResolution.Rejected).reason,
        )

        // 6. Wrong compoundId -> CompoundMismatch
        val wrongCompound = resolveEditableProgramSchedule(
            overview,
            listOf(valid.copy(compoundId = ClinicalCatalog.CAFFEINE.id)),
            ClinicalCatalog.ALL,
        )
        assertEquals(
            ProgramScheduleResolution.Rejected.Reason.CompoundMismatch,
            (wrongCompound as ProgramScheduleResolution.Rejected).reason,
        )

        // 7. Compound deleted / unavailable from offered compounds -> CompoundUnavailable
        val withoutCreatine = ClinicalCatalog.ALL.filter { it.id != ClinicalCatalog.CREATINE_MONOHYDRATE.id }
        val unavailable = resolveEditableProgramSchedule(overview, listOf(valid), withoutCreatine)
        assertEquals(
            ProgramScheduleResolution.Rejected.Reason.CompoundUnavailable,
            (unavailable as ProgramScheduleResolution.Rejected).reason,
        )

        // 8. Unsupported cadence / structure -> UnsupportedCadence (and assembleStudioDraft also rejects directly)
        val nonAdmitted36h = valid.copy(
            cycleOnDays = null,
            cycleOffDays = null,
            steps = listOf(TitrationStep(0, DoseQuantity(5.0, DoseUnit.G), 36.0, 28, targetLocalMin = 450)),
        )
        val mixedIntervals = nonAdmitted36h.copy(
            steps = listOf(
                TitrationStep(0, DoseQuantity(2.5, DoseUnit.G), 24.0, 14, targetLocalMin = 450),
                TitrationStep(1, DoseQuantity(5.0, DoseUnit.G), 48.0, 14, targetLocalMin = 450),
            ),
        )
        val taperStep = nonAdmitted36h.copy(
            steps = listOf(TitrationStep(0, DoseQuantity(5.0, DoseUnit.G), 24.0, 14, stepKind = ScheduleStepKind.TAPER, targetLocalMin = 450)),
        )
        val distinctStepTimes = nonAdmitted36h.copy(
            steps = listOf(
                TitrationStep(0, DoseQuantity(2.5, DoseUnit.G), 24.0, 14, targetLocalMin = 450),
                TitrationStep(1, DoseQuantity(5.0, DoseUnit.G), 24.0, 14, targetLocalMin = 900),
            ),
        )
        val zeroOffCycle = valid.copy(cycleOnDays = 7, cycleOffDays = 0)
        val asymmetricTrial = nonAdmitted36h.copy(
            steps = listOf(
                TitrationStep(0, DoseQuantity(5.0, DoseUnit.G), 24.0, 7, stepKind = ScheduleStepKind.WASHOUT, targetLocalMin = 450),
                TitrationStep(1, DoseQuantity(5.0, DoseUnit.G), 24.0, 14, stepKind = ScheduleStepKind.ACTIVE, targetLocalMin = 450),
                TitrationStep(2, DoseQuantity(5.0, DoseUnit.G), 24.0, 10, stepKind = ScheduleStepKind.WASHOUT, targetLocalMin = 450),
            ),
        )
        for (uneditable in listOf(nonAdmitted36h, mixedIntervals, taperStep, distinctStepTimes, zeroOffCycle, asymmetricTrial)) {
            val rejected = resolveEditableProgramSchedule(overview, listOf(uneditable), ClinicalCatalog.ALL)
            assertEquals(
                ProgramScheduleResolution.Rejected.Reason.UnsupportedCadence,
                (rejected as ProgramScheduleResolution.Rejected).reason,
            )
            val (directDraft, directErr) = assembleStudioDraft(
                editingSchedule = uneditable,
                identity = StudioScheduleIdentity(uneditable.id, uneditable.programId),
                selectedDate = sampleToday,
                zone = perth,
                selectedSpec = ClinicalCatalog.CREATINE_MONOHYDRATE,
                shape = initialStudioShape(uneditable, ClinicalCatalog.CREATINE_MONOHYDRATE),
                cadence = initialStudioCadence(uneditable, ClinicalCatalog.CREATINE_MONOHYDRATE),
                startTimeText = "07:30",
                seedTime = "07:30",
                stepRows = listOf(EditableTitrationStep.of(DoseQuantity(5.0, DoseUnit.G), 28)),
                onDaysText = "6",
                offDaysText = "1",
                washoutDaysText = "7",
                activeDaysText = "14",
            )
            assertNull(directDraft)
            assertNotNull(directErr)
        }
    }
}
