package com.noop.ui.today

import com.noop.analytics.ChargeEvidence
import com.noop.analytics.ChargeProvenance
import com.noop.analytics.ChargeReason
import com.noop.biohack.DoseEvent
import com.noop.biohack.DueVial
import com.noop.biohack.PkPendingScheduleItem
import com.noop.biohack.format.GooseDoseAction
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseMissing
import com.noop.biohack.format.GooseStrapState
import com.noop.biohack.format.button
import com.noop.biohack.format.chooseVial
import com.noop.biohack.format.doseRow
import com.noop.biohack.format.dosesDue
import com.noop.biohack.format.dueSince
import com.noop.biohack.format.savedAt
import com.noop.biohack.format.savedInPart
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.Route
import com.noop.ble.LiveState
import com.noop.ble.control.StrapOperationalTruth
import com.noop.core.CoreBiohack.DueSlotPhase
import com.noop.core.CoreGooseWire
import com.noop.core.CoreGooseWire.CoreTodaySnapshot
import com.noop.core.CoreRead
import com.noop.core.CoreUsualRange
import com.noop.core.CoreUsualRange.Range
import com.noop.data.CannedDue
import com.noop.data.DueCounts
import com.noop.domain.DatasetKey
import com.noop.domain.TimedDatum
import com.noop.ui.StrapStatusChrome
import com.noop.ui.biohack.CHOOSE_A_VIAL
import com.noop.ui.designsystem.GooseStrapWording
import com.noop.ui.designsystem.components.GooseMark
import com.noop.ui.designsystem.components.GooseRowKind
import com.noop.ui.designsystem.components.GooseShown
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What Today says about the day's doses, readings and strap, from the stored state it is given. */
class TodayTruthTest {
    private val golden = TodayTestDay.golden("00_zero_compounds")
    private val utc = ZoneId.of("UTC")
    private val now = golden.today.nowEpochSec
    private val calm = TodayGolden.snapshot(golden)

    private fun slot(key: String, at: Long = now - 600, phase: DueSlotPhase = DueSlotPhase.DUE) = PkPendingScheduleItem(
        scheduleId = key, slotKey = key, compoundId = "caffeine", compoundName = "Caffeine", doseQuantity = DoseQuantity(100.0, DoseUnit.MG),
        scheduledEpochSec = at, stepIndex = 0, stepLabel = "", route = Route.ORAL, phase = phase,
        formulation = Formulation.IMMEDIATE_RELEASE, halfLifeHours = 5.0,
    )

    private fun injected(key: String, vials: List<DueVial>) = slot(key).copy(
        compoundId = "bpc157_sc", compoundName = "BPC-157", doseQuantity = DoseQuantity(0.25, DoseUnit.MG), route = Route.SUBCUTANEOUS,
        usableVials = vials, drawLot = vials.singleOrNull()?.lot,
    )

    private fun due(items: List<PkPendingScheduleItem>, settled: Set<String> = emptySet()) = TodayDueLayout.due(items, emptyMap(), now, settled)

    private fun card(
        items: List<PkPendingScheduleItem>, choices: Map<String, GooseDueChoices.Vial> = emptyMap(), part: GooseDueChoices.Part? = null,
        settled: Set<String> = emptySet(),
    ) = TodayDueCard.make(due(items, settled), choices, part, emptyList(), now, LocalDate.parse(golden.biologicalDay), utc) { GooseMark.NoCurve }

    private fun core(change: (CoreTodaySnapshot) -> CoreTodaySnapshot) = TodayGolden.core(golden).let { it.copy(core = change(it.core)) }

    // TODAY-020
    @Test
    fun aDoseTakenFromAScheduleIsMarkedOnTheDial() {
        val base = core { day ->
            day.copy(doseMarks = listOf(CoreTodaySnapshot.DoseMark("caffeine", now - 7_200), CoreTodaySnapshot.DoseMark("caffeine", now - 3_600)))
        }
        fun stored(id: String, at: Long, schedule: String?) =
            DoseEvent(id, "caffeine", "Caffeine", 100.0, at, 5.0, scheduleId = schedule, utcOffsetSeconds = 0)
        val marks = TodayDialModel.doses(
            base.core, TodayLevels(base), listOf(stored("by-hand", now - 7_200, null), stored("from-schedule", now - 3_600, "morning")), utc,
        )
        assertEquals(listOf(now - 7_200, now - 3_600), marks.map { it.at })
        assertTrue("each mark says its dose", marks.all { it.spoken.startsWith("100 mg Caffeine, ") })
        // One whose row was not read is still on the dial.
        assertEquals(2, TodayDialModel.doses(base.core, TodayLevels(base), emptyList(), utc).size)
    }

    // TODAY-049, TODAY-051
    @Test
    fun everyCompoundOnBoardIsListedAndCountedPastTheFourThatAreDrawn() {
        val full = TodayGolden.core(TodayTestDay.golden("01_twelve_simultaneous_multi_route"))
        val names = full.core.channels.map { TodayLevels.canonical(it.compoundId) }.distinct()
        // The core sends twelve curves. A compound past them is on board all the same.
        val base = full.copy(core = full.core.copy(onBoard = CoreGooseWire.OnBoardAnswer(names + "ashwagandha"), moreChannelIds = listOf("ashwagandha")))
        val levels = TodayLevels(base)
        val drawn = names.takeLast(4)
        // The core chooses among all curves of the day, also one that is long over.
        val choice = com.noop.core.CoreBiohack.LevelChoice(drawn, names.dropLast(4) + "not_on_board")
        val onBoard = TodayOnBoard(base.core, levels, choice, isToday = true, now = base.core.nowEpochSec, zone = utc)
        assertEquals("the drawn ones stand first", drawn + names.dropLast(4) + "ashwagandha", onBoard.rows.map { it.id })
        assertTrue("one without its curve has a row and no number", onBoard.rows.last().shown is GooseShown.Missing)
        assertEquals("what the plot leaves out has its row below", onBoard.rows.drop(drawn.size).map { it.name }, onBoard.others)
    }

    /** The five of the Health monitor, by the core's ranges. The iPhone counts the same five. */
    @Test
    fun theHealthMonitorRowCountsEveryReadingThatHasARange() {
        val day = calm.day!!.copy(hrv = 91.0, restingHr = 52, respRate = 14.2, skinTempDev = 0.9, spo2 = 97.0)
        val ranges = mapOf(
            "hrv" to Range.Own(55.0, 95.0, 28), "restingHr" to Range.Own(48.0, 56.0, 28), "respRate" to Range.Own(13.0, 15.0, 28),
            "skinTemp" to Range.Own(-0.4, 0.4, 28), "spo2" to Range.General(95.0, 100.0),
        )
        fun row(read: CoreRead.Day, byKey: Map<String, Range>) = TodayVitals.row(
            TodayGolden.facts(golden, calm.copy(day = read)).copy(reads = TodayReads(ranges = TodayAnswer.Known(CoreUsualRange.Ranges(byKey)))),
        )
        assertEquals(GooseRowKind.Link("4 of 5 in range"), row(day, ranges))
        assertEquals("a reading that is not there is not counted", GooseRowKind.Link("3 of 4 in range"), row(day.copy(spo2 = null), ranges))
        assertEquals("nor is a reading of nothing", GooseRowKind.Link("3 of 4 in range"), row(day.copy(spo2 = 0.0), ranges))
        assertEquals(
            GooseRowKind.Value(GooseShown.Missing(GooseMissing.TooFewNights(3, 7))),
            row(day.copy(spo2 = null), listOf("hrv", "restingHr", "respRate", "skinTemp").associateWith { Range.TooFew(3, 7) }),
        )
        assertEquals(GooseRowKind.Value(GooseShown.Loading), TodayVitals.row(TodayGolden.facts(golden).copy(reads = TodayReads())))
    }

    // TODAY-049
    @Test
    fun theWearersOwnCompoundIsSentToTheCoreWithTheDay() {
        fun sent(own: List<PkCompoundSpec>) = CoreGooseWire.encode(
            CoreGooseWire.TodayInputs(zone = CoreGooseWire.ZoneRecord.UTC, nowEpochSec = 0L, doses = emptyList(), customCompounds = own),
        )
        assertEquals("my_blend", sent(listOf(ClinicalCatalog.CAFFEINE.copy(id = "my_blend"))).getJSONArray("customCompounds").getJSONObject(0).getString("id"))
        assertFalse(sent(emptyList()).has("customCompounds"))
    }

    // TODAY-023
    @Test
    fun aGapInTheHeartRateIsNeverBorrowedFromItsNeighbour() {
        val at = now - 3_600
        val heart = listOf(TimedDatum(at - 300, null), TimedDatum(at, 61.0), TimedDatum(at + 1_200, 90.0))
        assertEquals(61.0, TodayDialModel.heartRate(at + 299, heart))
        for (moment in listOf(at - 1, at + 300, at + 1_199, at - 900)) assertNull("$moment", TodayDialModel.heartRate(moment, heart))
        assertTrue(TodayDialModel.read(at + 600, heart, null, null).isEmpty())
    }

    // TODAY-038, TODAY-046
    @Test
    fun aStackIsNeverCutAndTheCountTakesEveryOpenDose() {
        val items = (1..5).map { slot("nine-$it", now - 7_200) } + slot("noon", now - 3_600) + slot("three", now - 60)
        assertEquals("the earliest first", items.map { it.scheduledEpochSec }, due(items.reversed()).map { it.item.scheduledEpochSec })
        val card = card(items)!!
        assertEquals(GooseFormatter.dosesDue(7), card.title)
        assertEquals(items.map { it.slotKey }.toSet(), card.rows.map { it.id }.toSet())
        assertEquals(GooseFormatter.button(GooseDoseAction.Take, 7), card.take)
        // Two times on one card: each row says its own, and nothing over them speaks for all.
        assertTrue(card.status == null && card.lines.isEmpty() && card.rows.all { it.since != null })
    }

    // TODAY-038
    @Test
    fun aStackJustTakenLeavesTheCardBeforeTheListIsReadAgain() {
        val stack = listOf(slot("a"), slot("b"))
        assertEquals(listOf("b"), card(stack, settled = setOf("a"))!!.rows.map { it.id })
        assertNull(card(stack, settled = setOf("a", "b")))
        assertNull(card(emptyList()))
    }

    // TODAY-042
    @Test
    fun aPartSavedStackSaysHowManyAndOffersOnlyTheRest() {
        val stack = listOf(slot("a"), slot("b"), slot("c"))
        val saved = stack.take(2).map { GooseDueChoices.Part.Dose(it, "dose-${it.slotKey}", null) }
        val card = card(stack, part = GooseDueChoices.Part(saved, of = 3, at = now), settled = setOf("a", "b"))!!
        assertEquals(GooseFormatter.savedInPart(2, 3), card.title)
        assertEquals(listOf("a" to true, "b" to true, "c" to false), card.rows.map { it.id to it.isSaved })
        val amount = GooseFormatter.amount(100.0, DoseUnit.MG)
        assertEquals(GooseFormatter.savedAt(now, amount, null, utc), card.rows.first().detail)
        assertEquals("the missing one says so", TodayDueCard.NOT_SAVED, card.rows.last().problem)
        assertEquals("a second Take is of the missing dose only", GooseFormatter.button(GooseDoseAction.Take, amount), card.take)
        assertEquals("and Undo takes back the two", GooseFormatter.button(GooseDoseAction.Undo, 2), card.skip)
    }

    // DOSES-069
    @Test
    fun aDoseWithSeveralVialsIsTakenOnlyFromTheVialPicked() {
        val vials = listOf("a", "b").map { DueVial(CannedDue.vial("lot_$it", "Vial $it")) }
        val stack = listOf(slot("x"), injected("two-vials", vials))
        val open = card(stack)!!
        assertFalse("nothing can be taken until a vial is chosen", open.canTake)
        assertEquals(CHOOSE_A_VIAL, open.take)
        assertEquals(GooseFormatter.chooseVial(listOf(due(stack).first { it.id == "two-vials" }.name), 2), open.saved)
        val row = open.rows.first { it.id == "two-vials" }
        assertTrue("no vial is named by itself", row.vial?.draw == null && row.vial?.canBeUsed == 2)

        val picked = mapOf<String, GooseDueChoices.Vial>("two-vials" to GooseDueChoices.Vial.Lot("lot_b"))
        val one = due(stack).first { it.id == "two-vials" }
        assertTrue(card(stack, picked)!!.canTake)
        assertEquals("lot_b", TodayDueLayout.vial(one, picked["two-vials"])?.lot?.lotId)
        // What the tap stores draws from that vial, and none does when the user said so.
        assertEquals("lot_b", one.item.drawnFrom(TodayDueLayout.vial(one, picked["two-vials"])).toConfirmDoseEvent(now, utc).lotId)
        assertNull(one.item.drawnFrom(TodayDueLayout.vial(one, GooseDueChoices.Vial.NoVial)).toConfirmDoseEvent(now, utc).lotId)
        // A choice of a vial that can no longer give the dose is none.
        assertTrue(TodayDueLayout.needsVial(one, GooseDueChoices.Vial.Lot("lot_gone")))
    }

    // DOSES-104, DOSES-100
    @Test
    fun aDoseLaterTodayIsNotDueAndAnAmountIsNeverRounded() {
        val later = slot("a", now + 3_600, DueSlotPhase.COMING_UP)
        assertNull(card(listOf(later)))
        val small = later.copy(doseQuantity = DoseQuantity(0.125, DoseUnit.MG), phase = DueSlotPhase.DUE)
        val due = card(listOf(small))!!
        assertEquals("0.125 mg", due.rows.single().amount?.text)
        assertEquals(GooseFormatter.doseRow(GooseFormatter.amount(0.125, DoseUnit.MG), Route.ORAL), due.rows.single().detail)
        assertEquals(listOf(GooseFormatter.dueSince(small.scheduledEpochSec, utc, overdue = false)), due.lines)
        assertNull("due is no warning", due.status)
        val late = card(listOf(small.copy(phase = DueSlotPhase.OVERDUE)))!!
        assertEquals(GooseFormatter.dueSince(small.scheduledEpochSec, utc, overdue = true), late.status)
        // A snoozed dose is still due, and says until when.
        val snoozed = TodayDueLayout.due(listOf(small), mapOf("a" to now + 900), now)
        assertEquals(now + 900, snoozed.single().snoozedUntil)
    }

    // TODAY-058, and the owner's decision of 23 December: the same rule as Recovery
    @Test
    fun whileLastNightSettlesTheLastScoreStandsWithItsDayAndNoNumberStandsForToday() {
        val open = calm.copy(day = calm.day!!.copy(charge = null, sleepSettled = false), lastScored = LocalDate.of(2026, 12, 21) to 63.6)
        val facts = TodayGolden.facts(golden, open)
        assertEquals(GooseShown.Missing(GooseMissing.Settling), TodayMetrics.recovery(facts))
        assertEquals(LocalDate.of(2026, 12, 21) to 63.6, TodayMetrics.lastScore(facts))
        val settled = TodayGolden.facts(golden, open.copy(day = open.day!!.copy(sleepSettled = true)))
        assertNull("a settled night does not borrow an old score", TodayMetrics.lastScore(settled))
    }

    // TODAY-001, TODAY-003, TODAY-045
    @Test
    fun theDosesRowSaysWhyThereIsNoDose() {
        fun said(snapshot: GooseTodaySnapshot) = TodayLogged.doses(snapshot, snapshot.todayCore!!.core, utc)
        assertEquals("0 taken, no schedule", said(calm))
        val later = calm.copy(pendingSchedules = listOf(slot("a", now + 3_600, DueSlotPhase.COMING_UP)), dueCounts = DueCounts(comingUp = 1))
        assertEquals("0 taken, next at ${GooseFormatter.time(now + 3_600, utc)}", said(later))
        assertEquals("while one is due the row never reads as if nothing were left", "1 dose due", said(later.copy(dueCounts = DueCounts(due = 1, comingUp = 1))))
        // Nothing is said of doses that were not read.
        fun waits(read: TodayRead) = TodayGolden.facts(golden, calm.copy(todayCore = null, doseRead = read)).journalWaiting
        assertEquals(GooseShown.Loading, waits(TodayRead.Loading))
        assertEquals(GooseShown.Missing(GooseMissing.NotLoaded), waits(TodayRead.Failed))
    }

    // TODAY-003
    @Test
    fun aDayThatCouldNotBeReadIsNotAnEmptyDay() {
        val day = LocalDate.of(2026, 3, 10)
        val key = DatasetKey("strap", "today", day.toString(), utc.id, 1L)
        val failed = mergeTodayHeroSnapshot(null, key, day, TodayHeroLoadResult(null, emptyMap(), null, null, dayReadFailed = true))
        assertTrue(failed.dayReadFailed)
        assertEquals("the doses are still being read", TodayRead.Loading, failed.doseRead)
        assertEquals(GooseShown.Missing(GooseMissing.NotLoaded), TodayMetrics.recovery(TodayFacts(failed, failed = false, isToday = true)))
        val done = mergeTodaySecondarySnapshot(failed, day, key, TodaySecondaryLoadResult(doseReadFailed = true))
        assertEquals(TodayRead.Failed, done?.doseRead)
        val again = mergeTodayHeroSnapshot(done, key, day, TodayHeroLoadResult(null, emptyMap(), null, null))
        assertFalse("a read that works clears it", again.dayReadFailed)
        // Before the day is read every row has a bar, and no dash.
        assertTrue(TodayMetrics.rows(TodayFacts(null, failed = false, isToday = true)).all { it.shown == GooseShown.Loading })
    }

    private val noReadings = calm.copy(day = calm.day!!.copy(charge = null, hrv = null, sleepMinutes = null, effort = null))

    private fun because(reason: ChargeReason) = ChargeProvenance(
        day = golden.biologicalDay, state = "none", modelVersion = null, modelOrdinal = null, constantsFingerprint = null, scoreRaw = null, preCapRaw = null,
        displayInt = null, band = null, reason = reason.wire, reasonCode = reason.storageCode, reasonDetail = null, confidence = "none", confidenceCode = 0,
        lowCausesMask = 0, lowCauses = emptyList(), flagsMask = 0, flags = emptyList(), compositeZ = null, anchorDay = null, hrvEpochDay = null,
        recoveryEpochDay = null, evidence = ChargeEvidence.EMPTY, terms = emptyList(), challengers = null,
    )

    private fun reasons(snapshot: GooseTodaySnapshot): List<GooseMissing?> = TodayGolden.facts(golden, snapshot).let { facts ->
        listOf(TodayMetrics.recovery(facts)) + TodayMetrics.rows(facts).take(3).map { it.shown }
    }.map { (it as? GooseShown.Missing)?.reason }

    // TODAY-054
    @Test
    fun everyDashHasAReason() {
        val noSleep = GooseMissing.NoSleep
        assertEquals("Recovery, Sleep, Strain, HRV", listOf(noSleep, noSleep, GooseMissing.NotEnoughHeartRate, noSleep), reasons(noReadings))
        val offWrist = reasons(noReadings.copy(chargeProvenance = because(ChargeReason.OFF_WRIST)))
        assertEquals(listOf(GooseMissing.NotWorn, GooseMissing.NotWorn, GooseMissing.NotEnoughHeartRate, GooseMissing.NotWorn), offWrist)
        // A night with sleep and too few beats lacks its HRV, and not its sleep.
        val slept = noReadings.copy(day = noReadings.day!!.copy(sleepMinutes = 420.0), chargeProvenance = because(ChargeReason.HRV_MISSING))
        assertEquals(listOf(GooseMissing.TooFewCleanBeats, null, GooseMissing.NotEnoughHeartRate, GooseMissing.TooFewCleanBeats), reasons(slept))
        val pending = GooseMissing.BeingWorkedOut
        assertEquals(listOf(pending, pending, pending, pending), reasons(noReadings.copy(scoresBeingWorkedOut = true)))
    }

    // TODAY-058
    @Test
    fun anOpenNightSaysSettlingOnEveryRowItFeeds() {
        for (day in listOf(calm.day!!, noReadings.day!!)) {
            val open = calm.copy(day = day.copy(charge = null, sleepSettled = false))
            val rows = TodayMetrics.rows(TodayGolden.facts(golden, open)).associateBy { it.kind }
            for (kind in listOf(TodayMetricKind.Sleep, TodayMetricKind.Hrv)) {
                val row = rows.getValue(kind)
                val said = (row.shown as? GooseShown.Missing)?.reason?.text ?: row.note
                assertEquals("$kind", GooseMissing.Settling.text, said)
            }
            assertEquals(GooseMissing.Settling, reasons(open).first())
        }
    }

    // TODAY-028, TODAY-030, TODAY-031, TODAY-032, TODAY-033
    @Test
    fun theStrapChipNamesTheStateOfTheLink() {
        fun state(live: LiveState, paired: Boolean = true, truth: StrapOperationalTruth.Status? = null) =
            GooseStrapWording.state(StrapStatusChrome.from(live, paired, truth))
        val off = LiveState()
        assertEquals(GooseStrapState.NonePaired, state(off, paired = false))
        assertEquals(GooseStrapState.NotConnected, state(off))
        assertEquals(GooseStrapState.BluetoothOff, state(off, truth = StrapOperationalTruth.Status.RADIO_OFF))
        assertEquals("with no strap, that comes first", GooseStrapState.NonePaired, state(off, paired = false, truth = StrapOperationalTruth.Status.RADIO_OFF))
        assertEquals(GooseStrapState.NotAllowed, state(off, truth = StrapOperationalTruth.Status.REVOKED))
        val linked = LiveState(connected = true, batteryPct = 84.0)
        assertEquals("the link is open, the strap has not answered", GooseStrapState.Connecting, state(linked))
        assertEquals(GooseStrapState.Connected(84.0), state(linked.copy(bonded = true)))
        assertEquals(GooseStrapState.Syncing, state(linked.copy(bonded = true, backfilling = true)))
        assertNull(StrapStatusChrome.from(linked, truth = StrapOperationalTruth.Status.UNKNOWN).blockedBy)
        assertNotNull(StrapStatusChrome.from(linked, truth = StrapOperationalTruth.Status.REVOKED).blockedBy)
    }
}
