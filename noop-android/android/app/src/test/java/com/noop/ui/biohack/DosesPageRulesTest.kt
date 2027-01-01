package com.noop.ui.biohack

import com.noop.ui.journal.JournalComing
import com.noop.ui.journal.JournalDoses
import com.noop.ui.journal.JournalUntaken
import com.noop.biohack.pk.Route
import android.app.Application
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import com.noop.biohack.DoseEvent
import com.noop.biohack.InMemoryBiohackStore
import com.noop.biohack.PkProgram
import com.noop.biohack.ProgramKind
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.TitrationStep
import com.noop.core.CoreBiohack
import com.noop.data.AdherenceDayDto
import com.noop.data.AdherenceState
import com.noop.data.AdherenceSummaryDto
import com.noop.data.CannedDue
import com.noop.data.DoseUnitCode
import com.noop.data.DueReads
import com.noop.data.JournalCoreReads
import com.noop.data.JournalStore
import com.noop.ui.capture.CaptureTimeState
import com.noop.ui.capture.boundEditedDoseEpochSec
import com.noop.ui.capture.LiveDosePreviewMath
import com.noop.ui.capture.dosePreviewSamples
import com.noop.ui.capture.noCurveWords
import com.noop.ui.capture.resolveCaptureTimeState
import com.noop.ui.designsystem.GooseDarkTokens
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.instruments.PhosphorRiverMode
import com.noop.corebridge.BehavioursAdapter
import com.noop.ui.journal.JournalPage
import com.noop.ui.journal.JournalSources
import com.noop.ui.presenter.DosesCurveSeries
import com.noop.ui.presenter.DosesUiModel
import com.noop.ui.presenter.GooseRoute
import com.noop.ui.strain.doseHistory
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.noop.ui.today.DueRows
import com.noop.ui.today.vialLine

/** What the Doses pages say and offer, as data: due, levels, days, amounts and which curves are drawn. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DosesPageRulesTest {
    init {
        Snapshot.sendApplyNotifications()
    }

    @get:Rule
    val compose = createComposeRule()

    private val zone: ZoneId = ZoneOffset.UTC
    private val day = LocalDate.of(2026, 12, 8)
    private val dates = GooseDateFormats(locale = Locale.US)
    private fun at(hour: Int, minute: Int = 0, on: LocalDate = day) = on.atTime(hour, minute).atZone(zone).toEpochSecond()

    private fun dose(
        id: String, compound: String = "caffeine", amount: Double = 100.0, takenAt: Long = at(9), unit: DoseUnit = DoseUnit.MG,
        unknown: Boolean = false, offset: Int? = 0,
    ) = DoseEvent(
        id, compound, compound, if (unknown) 0.0 else DoseQuantity(amount, unit).toCanonical(), takenAt, 5.0,
        doseAmount = if (unknown) 0.0 else amount, doseUnit = unit, doseUnknown = unknown, utcOffsetSeconds = offset,
    )

    private fun level(id: String, now: Double) = JournalPage.OnBoardLevel(id, "mg", now, null, 5.0, null)

    private fun source(
        channels: List<JournalPage.DayChannel> = emptyList(), onBoard: List<JournalPage.OnBoardLevel> = emptyList(),
        doses: List<DoseEvent> = emptyList(), due: List<JournalPage.DueStack> = emptyList(), now: Long = at(9), caffeineAtBed: Double = 48.0,
    ) = JournalPage.JournalSource(
        origin = JournalPage.Origin.Live, nowEpochSec = now, zone = zone, bedtimeEpochSec = at(23), onBoard = onBoard, overlay = null,
        due = due, doses = doses.map(JournalSources::loggedDose), lots = emptyList(), programs = emptyList(), rollups = emptyList(),
        schedules = emptyList(), adherence = null,
        dayCore = JournalPage.DayCore(caffeineAtBed, at(23), at(4), at(4, on = day.plusDays(1)), channels),
    )

    private fun channels(count: Int) = ClinicalCatalog.ALL.take(count).mapIndexed { i, spec ->
        JournalPage.DayChannel(spec.id, List(24) { hour -> if (hour >= i) 10f + i else 0f })
    }

    private fun track(id: String, samples: List<Float>, now: Double = 0.0) = DosesCurveSeries(
        id, id, "mg", samples.maxOrNull()?.toDouble() ?: 0.0, now, 0f, 5.0, at(4), 3_600L, samples, samples, samples,
    )

    // ---- due

    /** DOSES-104: a 21:00 dose is coming up at 09:00 and due at 21:00. */
    @Test fun aDoseLaterTodayIsNotOfferedAsDueNow() {
        val schedule = DoseSchedule(
            id = "s", compoundId = "caffeine", startEpochSec = at(21, on = day.minusDays(3)),
            steps = listOf(TitrationStep(0, DoseQuantity(0.125, DoseUnit.MG), 24.0, 60)),
        )
        val store = InMemoryBiohackStore().apply { upsertSchedule(schedule) }
        fun rows(now: Long) = runBlocking {
            val due = DueReads.day(CannedDue.source(store, zone), ClinicalCatalog.ALL, now)
            JournalPage.dueRows(source(due = JournalSources.liveDue(DueRows.suggestions(due, listOf(schedule), zone), due.groups), now = now))
        }
        assertTrue(rows(at(9)).isEmpty())
        assertEquals("s", rows(at(21, 5)).single().id.removePrefix("due."))
        assertEquals("DOSES-100: the row names the amount it will log", "0.125", rows(at(21, 5)).single().dose)
    }

    /** DOSES-069, SUPPLY-049: the row names the one vial Take draws from. With two it names none, says so, and Take draws from none. */
    @Test fun theDueRowNamesTheVialItDrawsFrom() = runBlocking {
        val schedule = DoseSchedule(
            id = "s", compoundId = "tirzepatide_sc", startEpochSec = at(8, on = day.minusDays(3)),
            steps = listOf(TitrationStep(0, DoseQuantity(2.5, DoseUnit.MG), 24.0, 60)),
        )
        val store = InMemoryBiohackStore().apply { upsertSchedule(schedule) }
        suspend fun read(vararg vials: com.noop.core.CoreBiohack.DueDoseLotWire): Pair<String?, com.noop.biohack.PkPendingScheduleItem> {
            val due = DueReads.day(CannedDue.source(store, zone, mapOf("s" to vials.toList())), ClinicalCatalog.ALL, at(9))
            val rows = JournalPage.dueRows(source(due = JournalSources.liveDue(DueRows.suggestions(due, listOf(schedule), zone), due.groups)))
            return rows.single().draw to due.items.single()
        }
        val a = CannedDue.vial("lot_a", "Vial A")
        val (oneLine, one) = read(a)
        assertEquals("Vial A · 25 U", oneLine)
        assertEquals("lot_a", one.toConfirmDoseEvent(at(9), zone).lotId)
        val (twoLine, two) = read(a, CannedDue.vial("lot_b", "Vial B"))
        assertEquals("2 vials", twoLine)
        assertTrue(two.needsVial)
        val (sameName, twins) = read(a, CannedDue.vial("lot_b", "Vial A", remaining = 4.0))
        assertEquals("2 vials", sameName)
        assertEquals("two of one name are told apart by what is left", "Vial A (4 mg left) · 25 U", twins.drawnFrom(twins.usableVials.single { it.lot.lotId == "lot_b" }).vialLine())
        assertEquals("No vial", twins.drawnFrom(null).vialLine())
        fun until(id: String, expires: Long?, left: Double) = com.noop.biohack.DueVial(CannedDue.vial(id, id, remaining = left), expires)
        assertEquals("first to expire, then least left", listOf("soon", "low", "full"),
            DueReads.useFirstOnTop(listOf(until("full", null, 9.0), until("low", null, 2.0), until("soon", 5L, 9.0))).map { it.lot.lotId })
        val (noLine, none) = read()
        assertNull(noLine)
        assertNull(none.toConfirmDoseEvent(at(9), zone).lotId)
        assertEquals("with no known strength the draw is in the vial's own unit", "Vial C · 2.5 mg", read(CannedDue.vial("lot_c", "Vial C", units = null)).first)
    }

    /** PROGRAMS-011: the card says how many of the step's doses are logged, and a step that ends by date says nothing. */
    @Test fun aProgramCardCountsTheDosesOfItsStep() {
        val schedule = DoseSchedule(
            id = "s", compoundId = "semaglutide_sc", startEpochSec = at(8, on = day.minusDays(3)),
            steps = listOf(
                TitrationStep(0, DoseQuantity(0.25, DoseUnit.MG), 168.0, 28, "0.25 mg weekly"),
                TitrationStep(1, DoseQuantity(0.5, DoseUnit.MG), 168.0, 28, "0.5 mg weekly"),
            ),
        )
        fun phase(logged: Int?, needed: Int?): String {
            val state = CannedDue.state(schedule, day.toString(), logged, needed)
            val facts = JournalSources.liveSchedules(listOf(schedule), mapOf("s" to state))
            return JournalPage.programCards(source().copy(schedules = facts)).single().phase
        }
        assertEquals("0.25 mg weekly · 2 of 4 doses logged · Weekly", phase(2, 4))
        assertEquals("0.25 mg weekly · Weekly", phase(null, null))
        val unread = JournalSources.liveSchedules(listOf(schedule), emptyMap())
        assertEquals("with no answer from the core no step is named", "Weekly", JournalPage.programCards(source().copy(schedules = unread)).single().phase)
    }

    /** The sample's BPC-157 is a program whose own schedule has the program's id. Shown twice, it ended the app. */
    @Test fun aProgramAndItsOwnScheduleAreOneCard() {
        fun program(id: String) = JournalCoreReads.summaryOf(PkProgram(id = id, title = "BPC-157", kind = ProgramKind.CYCLE, startDayIso = day.toString()))
        fun schedule(id: String, programId: String?) = JournalPage.ScheduleFacts(
            id = id, compoundId = "bpc_157", stepCount = 1, currentStepLabel = null, intervalHours = 24.0, programId = programId,
        )
        val one = JournalPage.programCards(source().copy(programs = listOf(program("bpc_157")), schedules = listOf(schedule("bpc_157", "bpc_157")))).single()
        assertEquals("bpc_157", one.id)
        assertTrue(one.phase, one.phase.endsWith(" · Daily"))
        // Two programs of one compound are two cards, and so is a schedule of no program or of one that is over.
        val more = JournalPage.programCards(
            source().copy(
                programs = listOf(program("first"), program("second"), program("over").copy(active = false)),
                schedules = listOf(schedule("a", "first"), schedule("b", "second"), schedule("c", "over"), schedule("d", null)),
            ),
        )
        assertEquals(listOf("first", "second", "c", "d"), more.map { it.id })
    }

    /** DOSES-110: one Undo takes back every dose of the stack, and only then is it due again. */
    @Test fun oneUndoTakesBackAWholeStack() = runBlocking {
        var undone = 0
        var dueAgain = 0
        val receipt = scheduledTakeReceipt(listOf("a", "b"), day.toString(), "Caffeine + L-Theanine", 1_000L, { undone++; undone > 1 }) { dueAgain++ }
        assertEquals(listOf("a", "b"), receipt.insertedDoseIds)
        assertEquals(IntakeUndoResult.WindowExpired, receipt.undo(nowEpochMs = 60_000L))
        assertEquals(0, undone)
        assertTrue("a refused undo is not called done", receipt.undo(nowEpochMs = 2_000L) is IntakeUndoResult.Failed)
        assertEquals("and the stack is not due again", 0, dueAgain)
        assertEquals(IntakeUndoResult.Undone(2, 0, 0), receipt.undo(nowEpochMs = 2_000L))
        assertEquals(1, dueAgain)
    }

    // ---- levels

    /** DOSES-013: an amount nobody recorded gives no level. It never reads as zero. */
    @Test fun anUnrecordedDoseIsNotAZeroLevel() {
        val line = JournalPage.exposureLines(
            source(doses = listOf(dose("d", unknown = true, takenAt = at(8)))).copy(withoutLevelIds = listOf("caffeine")),
        ).single()
        assertNull(line.amountText)
        assertEquals("Amount not recorded", line.noAmountText)
    }

    /** DOSES-057: a compound the core can give no level is listed, with no level and the reason. */
    @Test fun aCompoundWithNoModelIsListedWithTheReason() {
        val line = JournalPage.exposureLines(
            source(doses = listOf(dose("d", "magnesium_glycinate"))).copy(withoutLevelIds = listOf("magnesium_glycinate")),
        ).single()
        assertNull(line.amountText)
        assertEquals("No level can be worked out", line.next)
        assertEquals("Last 09:00", line.lastDoseText)
    }

    /** DOSES-056, DOSES-080: a day that is over is read at its own bedtime. A running day has no such instant. */
    @Test fun aPastDaysLevelsAreForThatDay() {
        val bed = at(23)
        assertNull(JournalStore.pastDayLevelInstant(day, zone, bed, at(12)))
        assertNull("still the same day at 03:59", JournalStore.pastDayLevelInstant(day, zone, bed, at(3, 59, day.plusDays(1))))
        assertEquals(bed, JournalStore.pastDayLevelInstant(day, zone, bed, at(9, on = day.plusDays(4))))

        val now = at(9, on = day.plusDays(4))
        val src = source(
            onBoard = listOf(level("caffeine", 12.0)), now = now,
            doses = listOf(dose("then", takenAt = at(8)), dose("since", takenAt = at(8, on = day.plusDays(3)))),
            due = listOf(JournalPage.DueStack("due.s", "Now", null, "Overdue 08:00", listOf(JournalPage.DueStack.Item("caffeine", "Caffeine", 100.0, "mg", null, null)))),
        ).copy(levelAtEpochSec = bed)
        val line = JournalPage.exposureLines(src).single()
        assertEquals("a later day's dose is not this day's last", at(8), line.lastDoseEpochSec)
        assertNull("what is due today says nothing about that day", line.next)
        assertNull("and there is no now on its chart", JournalPage.phosphorRiverSpec(src.copy(dayCore = src.dayCore!!.copy(channels = channels(1))), PhosphorRiverMode.Overlay, GooseDarkTokens, choice = choiceOf(channels(1)))!!.nowHour)
    }

    /** DOSES-059: headline, chart marker and bedtime row print one number, on an open night too. */
    @Test fun theAmountAtBedIsOneNumberEverywhere() {
        val tracks = listOf(track("caffeine", List(24) { 47.2f }), track("l_theanine", List(24) { 3f }))
        val dayChannels = listOf(
            JournalPage.DayChannel("caffeine", List(24) { 47.2f }),
            JournalPage.DayChannel("l_theanine", List(24) { 3f }),
        )
        val src = source(channels = dayChannels, caffeineAtBed = 48.0)
        val model = DosesUiModel(
            selectedDate = day,
            isToday = true,
            nowEpochSec = at(9),
            bedtimeEpochSec = at(23),
            todayCore = src.dayCore,
            tracks = tracks,
        )
        val liveSrc = JournalSources.fromLive(model, zone)
        val hero = JournalPage.bedHero(liveSrc)!!
        assertEquals("48", hero.amount)
        assertEquals("mg", hero.unit)
        assertEquals(
            "bed · 48 mg",
            JournalPage.phosphorRiverSpec(liveSrc, PhosphorRiverMode.Overlay, GooseDarkTokens, choice = choiceOf(dayChannels))!!.bedLabel,
        )

        val plot = JournalPage.todayLoad(liveSrc, GooseDarkTokens)!!
        compose.setContent {
            GooseTheme {
                DosesActiveLoad(
                    src = liveSrc,
                    day = model.selectedDate,
                    past = !model.isToday,
                    range = JournalPage.LoadRange.Today,
                    onRange = {},
                    chips = model.tracks.map { it.compoundId to JournalPage.shortName(it.compoundId) },
                    selectedCompoundIds = emptySet(),
                    onToggleCompound = {},
                    meals = emptyList(),
                )
            }
        }
        compose.waitForIdle()
        compose.onNodeWithContentDescription(plot.spec.spoken, substring = true).performTouchInput {
            down(Offset(width * (19f / 24f), center.y))
            up()
        }
        compose.waitForIdle()
        val reading = compose.onNodeWithTag(DOSES_READING_TAG).fetchSemanticsNode()
            .config[SemanticsProperties.Text].joinToString("") { it.text }
        assertTrue(reading, reading.startsWith("23:00\u00A0· "))
        assertTrue(reading, "L-Theanine\u00A03.0\u00A0mg" in reading)
    }

    // ---- chart

    /** A choice as the core would answer it: these drawn, those not. Which is which is the core's rule, tested there. */
    private fun choiceOf(drawn: List<JournalPage.DayChannel>, notDrawn: List<JournalPage.DayChannel> = emptyList()) =
        com.noop.core.CoreBiohack.LevelChoice(drawn.map { it.compoundId }, notDrawn.map { it.compoundId })

    /** DOSES-062, DOSES-058: both modes draw the same compounds, and every other one is named with a reason. */
    @Test fun curvesAndRiverDrawTheSameCompoundsAndNameTheRest() {
        val src = source(channels = channels(6), onBoard = listOf(level("vitamin_d3", 5.0))).copy(withoutLevelIds = listOf("omega_3"))
        val choice = choiceOf(channels(6).take(4), channels(6).drop(4))
        fun ids(mode: PhosphorRiverMode) = JournalPage.phosphorRiverSpec(src, mode, GooseDarkTokens, choice = choice)!!.curves.map { it.id }
        assertEquals(choice.drawn, ids(PhosphorRiverMode.Overlay))
        assertEquals(ids(PhosphorRiverMode.Overlay), ids(PhosphorRiverMode.StackedLanes))

        val selection = JournalPage.riverSelection(src, choice = choice)
        assertEquals(2, selection.leftOff.count { it.reason == JournalPage.NOT_IN_PLOT })
        assertEquals("no curve sampled", selection.leftOff.single { it.compoundId == "vitamin_d3" }.reason)
        assertEquals(JournalPage.NO_LEVEL, selection.leftOff.single { it.compoundId == "omega_3" }.reason)
    }

    /** DOSES-064: no two curves on the plot share a name or a colour that is not theirs. */
    @Test fun noTwoCurvesLookAlike() {
        val src = source(channels = channels(15))
        val twins = listOf("semaglutide_oral", "semaglutide_sc", "melatonin_ir", "melatonin_er")
        val choice = com.noop.core.CoreBiohack.LevelChoice(twins, emptyList())
        val curves = JournalPage.phosphorRiverSpec(src, PhosphorRiverMode.Overlay, GooseDarkTokens, choice = choice)!!.curves
        assertEquals(twins.toSet(), curves.map { it.id }.toSet())
        assertEquals(4, curves.map { it.label }.toSet().size)
        curves.forEach { assertEquals(it.id, com.noop.ui.designsystem.GooseCompoundColors.forCompound(it.id, GooseDarkTokens), it.color) }
    }

    /** DOSES-109: the preview starts at the dose, ends where the model ends, and holds only the model's points. */
    @Test fun thePreviewHoldsOnlyWhatTheModelGave() {
        val caffeine = ClinicalCatalog.CAFFEINE
        val preview = LiveDosePreviewMath.compute(caffeine, caffeine.defaultDose, at(9), existingDoses = listOf(dose("earlier", takenAt = at(6))), zone = zone)
        val samples = dosePreviewSamples(preview.combinedCurvePoints, preview.plotHorizonSec)
        assertEquals(preview.combinedCurvePoints.map { it.toDouble() }, samples.map { it.second })
        assertEquals("nothing before the dose", 0L, samples.first().first)
        assertEquals(preview.plotHorizonSec * 1_000L, samples.last().first)
        assertTrue(preview.plotHorizonSec >= 12 * 3_600L)
    }

    /** DOSES-025: no curve is said in words, and the words name the reason. */
    @Test fun aPreviewWithNoCurveSaysSo() {
        val magnesium = ClinicalCatalog.MAGNESIUM_GLYCINATE
        val preview = LiveDosePreviewMath.compute(magnesium, magnesium.defaultDose, at(9), zone = zone)
        assertTrue(preview.combinedCurvePoints.isEmpty())
        assertEquals("No curve for this compound", noCurveWords(preview, hasAmount = true))
        assertEquals("No curve without an amount", noCurveWords(preview, hasAmount = false))
    }

    // ---- navigation

    /** DOSES-050: after a day is chosen, no page behind this one is still on the old day. */
    @Test fun aChosenDayReachesThePagesBehind() {
        val trail = listOf(encodePkPageTrailEntry(GoosePkTab.BODY_LOAD_24H, day), encodePkPageTrailEntry(GoosePkTab.CALENDAR, day))
        val chosen = day.minusDays(4)
        assertEquals(listOf(GoosePkTab.BODY_LOAD_24H to chosen, GoosePkTab.CALENDAR to chosen), pageTrailOnDay(trail, chosen).map { decodePkPageTrailEntry(it) })
    }

    // ---- amounts, days and detail

    /** DOSES-100: what was logged is what is printed, in the unit it was logged in. */
    @Test fun aSmallLoggedAmountIsPrintedInFull() {
        for ((amount, text) in listOf(0.125 to "0.125 mg", 0.001 to "0.001 mg", 100.0 to "100 mg", 12.55 to "12.55 mg")) {
            val d = dose("d", amount = amount)
            assertEquals(text, DoseQuantity(amount, DoseUnit.MG).formatLogged())
            assertEquals(text, d.recordedQuantity())
            assertEquals(text, pkDoseAmountText(d))
            assertTrue(formatConsumerDoseTitle(d).startsWith("$text "))
            val intake = BehavioursAdapter.DoseIntakeFact(
                id = d.id,
                compoundId = d.compoundId,
                amount = if (d.doseUnknown) null else d.doseAmount,
                unit = d.doseUnit.symbol,
                takenAtEpochSec = d.takenAtEpochSec,
                utcOffsetSeconds = d.utcOffsetSeconds,
            )
            assertEquals("$text 09:00", BehavioursAdapter.deriveDoseBehaviours(listOf(intake), day.toString(), zone).single().detail)
        }
    }

    /** DOSES-094: a dose stays on the day and the clock it was taken on, and says so when that is not this phone's. */
    @Test fun aDoseKeepsItsOwnClockAndDayAfterTravel() {
        // 22:00 on the 8th in Tokyo is 13:00 UTC; 05:00 on the 9th in Tokyo is 20:00 UTC on the 8th.
        val evening = dose("e", takenAt = at(13), offset = 9 * 3_600)
        val morning = dose("m", takenAt = at(20), offset = 9 * 3_600)
        assertEquals("22:00 local time", formatDoseClock(evening, zone, dates))
        assertEquals(day, doseDay(evening, zone))
        assertEquals(day.plusDays(1), doseDay(morning, zone))
        assertEquals("at home nothing is added", "13:00", formatDoseClock(evening.copy(utcOffsetSeconds = 0), zone, dates))
    }

    /** DOSES-105: a 01:00 dose opened from previous doses and moved to 01:30 stays on its date. */
    @Test fun anAfterMidnightDoseKeepsItsDateWhenItsTimeIsEdited() {
        val d = dose("late", takenAt = at(1))
        val opened = doseHistory("late", listOf(d), null, null, 1L, zone).anchor.destination as GooseRoute.DoseDetail
        assertEquals("the 04:00 day is the evening before", day.minusDays(1).toEpochDay(), opened.epochDay)
        val edited = resolveCaptureTimeState(doseEditDay(d, zone), LocalTime.of(1, 30), zone, logical = true)
        assertEquals(at(1, 30), (edited as CaptureTimeState.Resolved).instant.epochSecond)
    }

    /** DOSES-081: newest first whatever the amount, with the open dose always among them. */
    @Test fun recentDosesAreByTimeAlone() {
        val open = dose("open", takenAt = at(9, on = day.minusDays(30)))
        val newer = (1..6).map { dose("n$it", amount = 10.0 * it, takenAt = at(9, on = day.minusDays(it.toLong()))) }
        assertEquals(listOf("n1", "n2", "n3", "n4", "open"), JournalStore.recentDosesNewestFirst(open, newer.shuffled() + open).map { it.id })
        assertEquals(listOf("n1", "n2"), JournalStore.recentDosesNewestFirst(newer[1], newer.take(1)).map { it.id })
        // The lists of the pages have the same order, the open dose or not.
        assertEquals(listOf("n1", "n2", "n3", "n4", "n5", "n6", "open"), (newer.shuffled() + open).sortedWith(JournalDoses.LATEST_FIRST).map { it.id })
    }

    /** DOSES-092, SHARED-017: a dose with no amount has no number. */
    @Test fun aDoseWithNoAmountSaysSo() {
        assertEquals("Amount not recorded", JournalDoses.amount(dose("d", unknown = true)).text)
        assertEquals("100 mg", JournalDoses.amount(dose("d", amount = 100.0)).text)
    }

    /** DOSES-084 to 087: an edit changes what the form shows, and nothing else of the dose. */
    private fun slot(schedule: String, day: LocalDate, hour: Int, result: CoreBiohack.SlotResultCode, doseId: String? = null) = CoreBiohack.DaySlotWire(
        slotKey = "sched:$schedule:$day", scheduleId = schedule, compoundId = "bpc_157", amount = 250.0, unit = DoseUnitCode.MCG,
        dueAtSec = at(hour, on = day), dayIso = day.toString(), stepIndex = 0, result = result, doseId = doseId,
    )

    /** What became of a due dose is the core's answer, with its time, also for one that was skipped or taken late. */
    @Test fun whatBecameOfADueDoseIsTheCoresAnswer() {
        val answer = JournalUntaken.of(
            listOf(
                slot("a", day, 7, CoreBiohack.SlotResultCode.missed), slot("b", day, 8, CoreBiohack.SlotResultCode.skipped),
                slot("c", day, 9, CoreBiohack.SlotResultCode.takenLate, doseId = "dose-c"), slot("d", day, 10, CoreBiohack.SlotResultCode.taken, doseId = "dose-d"),
                slot("e", day, 23, CoreBiohack.SlotResultCode.comingUp), slot("f", day, 11, CoreBiohack.SlotResultCode.due),
            ),
        )
        assertEquals(listOf(at(7)), answer.missed.map { it.dueAt })
        assertEquals(listOf(at(8)), answer.skipped.map { it.dueAt })
        assertEquals(mapOf("dose-c" to at(9)), answer.late.mapValues { it.value.dueAt })
    }

    /** Coming up is the next dose of each program from the moment of the page: one of this evening is of today and not of two days on. */
    @Test fun theNextDoseOfAProgramIsTheFirstThatIsStillToCome() {
        val next = JournalComing.next(
            listOf(
                slot("a", day, 21, CoreBiohack.SlotResultCode.comingUp), slot("a", day.plusDays(1), 21, CoreBiohack.SlotResultCode.comingUp),
                slot("b", day, 22, CoreBiohack.SlotResultCode.skipped), slot("b", day.plusDays(1), 22, CoreBiohack.SlotResultCode.comingUp),
            ),
            now = at(20),
        )
        assertEquals(mapOf("a" to at(21), "b" to at(22, on = day.plusDays(1))), next.associate { it.scheduleId to it.dueAtSec })
    }

    /** `92% in 28 days`, and both counts where the core gives no share. A dose of today that is still open is in neither. */
    @Test fun theCalendarsRowHasTheCoresShareOrBothCounts() {
        fun summary(share: Double?, vararg days: Triple<LocalDate, Int, Int>) = AdherenceSummaryDto(
            fromDayIso = day.minusDays(83).toString(), toDayIso = day.plusDays(6).toString(), adherence7dPct = null, adherence28dPct = share,
            programAdherencePct = null, totalDueItems = 0, totalTakenItems = 0, completeDays = 0, partialDays = 0, missedDays = 0, cycleOffDays = 0,
            washoutDays = 0, meanAbsTimingDeltaMinutes = null,
            days = days.map { (on, taken, due) ->
                AdherenceDayDto(on.toString(), AdherenceState.COMPLETE, dueCount = due, takenCount = taken, unscheduledCount = 0, meanTimingDeltaMinutes = null,
                    sitesUsed = emptyList(), titrationStepUpLabel = null)
            },
        )
        assertEquals("92% in 28 days", JournalDoses.takenInMonth(summary(91.6, Triple(day, 2, 3)), day))
        assertEquals("2 of 3 in 28 days", JournalDoses.takenInMonth(summary(null, Triple(day.minusDays(1), 1, 2), Triple(day, 1, 2), Triple(day.minusDays(28), 5, 5)), day))
        assertEquals("None", JournalDoses.takenInMonth(summary(null), day))
    }

    /** "Now" has room at its right in the history of a compound: a sixth of the days, and never more than 15. */
    @Test fun aHistoryGoesOnASixthPastToday() {
        assertEquals(listOf(1L, 5L, 15L, 15L), listOf(7L, 30L, 90L, 400L).map(::doseDaysAhead))
    }

    @Test fun anEditKeepsWhatItDoesNotShow() {
        val stored = dose("d", "semaglutide_sc", amount = 0.25, offset = 9 * 3_600).copy(
            route = Route.SUBCUTANEOUS, injectionSite = "LEFT_QUAD", injectionSiteSource = "acceptedSuggestion", lotId = "vial-a", presetId = "preset-a",
            scheduleId = "s", externalRefId = "sched:s:2026-12-08", scheduleStepIndex = 2, note = "calm",
        )
        val form = DoseEdit.of(stored, usual = DoseUnit.MG)
        assertEquals("nothing was changed", stored, form.over(stored, zone))
        val more = form.copy(entry = form.entry.copy(amountText = "0,5")).over(stored, zone)
        assertEquals("a decimal comma is a number", stored.copy(doseAmount = 0.5, doseMg = 0.5), more)
        val later = form.copy(takenAt = stored.takenAtEpochSec - 86_400).over(stored, zone)
        assertEquals("another time is one on this phone's clock", 0, later.utcOffsetSeconds)
        assertEquals("the slot it fills stays", stored.externalRefId, later.externalRefId)
        val oral = form.copy(route = Route.ORAL).over(stored, zone)
        assertNull("no site without a needle", oral.injectionSite)
        assertNull(oral.lotId)
        assertNull(oral.presetId)
    }

    /** A dose that a meal gave is not logged again without the meal. One of a program is. */
    @Test fun aDoseOfAMealIsNotRepeated() {
        assertTrue(JournalDoses.isOfAMeal(dose("d").copy(externalRefId = "food:1")))
        assertEquals(false, JournalDoses.isOfAMeal(dose("d").copy(externalRefId = "sched:s:2026-12-08")))
        assertEquals(false, JournalDoses.isOfAMeal(dose("d")))
    }


    /** DOSES-086: a dose can be moved past midnight, and never into the future. */
    @Test fun aSavedDoseCanBeSteppedAcrossMidnightButNotIntoTheFuture() {
        val evening = at(23, 55)
        val now = evening + 86_400
        assertEquals(now, boundEditedDoseEpochSec(now + 86_400, evening, now))
        assertEquals(evening + 600, boundEditedDoseEpochSec(evening + 600, evening, now))
    }

    /** A button of the ruler moves by about a fifth of the amount, on a round number. */
    @Test
    fun theRulerMovesByRoundSteps() {
        val steps = listOf(120.0 to 25.0, 250.0 to 50.0, 0.25 to 0.05, 5.0 to 1.0, 2000.0 to 250.0, 0.0 to 1.0, Double.NaN to 1.0)
        for ((amount, step) in steps) assertEquals("$amount", step, com.noop.ui.capture.rulerStep(amount), 1e-12)
    }
}
