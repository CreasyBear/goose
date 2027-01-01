package com.noop.ui.today

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.noop.biohack.PkPendingScheduleItem
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.Route
import com.noop.core.CoreBiohack
import com.noop.core.CoreGooseWire
import com.noop.core.CoreRead
import com.noop.core.Float32Samples
import com.noop.data.DueCounts
import com.noop.data.GoldenSnapshot
import com.noop.data.GoldenSnapshotContract
import com.noop.domain.DatasetKey
import com.noop.domain.GooseLogic
import com.noop.prefs.TemperatureUnit
import com.noop.ui.RecoveryUiState
import com.noop.ui.StrapStatusChrome
import com.noop.ui.presenter.TodayUiModel
import com.noop.ui.recovery.GooseDeviationRadarMath
import java.time.LocalDate
import java.time.ZoneId

/** The fixture shell's Today door, so a test can tell the real page is mounted over a golden file. */
const val TODAY_DOOR1_FIXTURE_TAG = "today.door1.fixture"

/**
 * Today over one golden snapshot: the page itself, given the file's day in place of the presenter's. A fixture is read-only: there is no
 * store in its process, so nothing can be taken or undone, no row opens a page, and there is no goose and no Pond.
 */
@Composable
fun TodayFixtureScreen(snapshot: GoldenSnapshot, modifier: Modifier = Modifier) {
    val model = remember(snapshot) { TodayGolden.model(snapshot) }
    GooseTodayScreen(model = model, onEvent = {}, choices = null, modifier = modifier.testTag(TODAY_DOOR1_FIXTURE_TAG))
}

/** A golden file as Today reads it. The file's own numbers go through, and nothing is worked out here. */
internal object TodayGolden {
    fun core(s: GoldenSnapshot): TodayCoreBase {
        val t = s.today
        return TodayCoreBase(
            core = CoreGooseWire.CoreTodaySnapshot(
                dayIso = t.dayIso, windowStartEpochSec = t.streamWindowStartEpochSec, windowEndEpochSec = t.streamWindowEndEpochSec,
                nowEpochSec = t.nowEpochSec, bedtimeEpochSec = t.bedtimeEpochSec,
                channels = t.channels.map { channel ->
                    CoreGooseWire.CoreTodaySnapshot.Channel(
                        compoundId = channel.compoundId, slot = channel.slot, weight = channel.weight.toFloat(),
                        peakInHistoryCanonical = channel.peakInHistoryCanonical,
                        samples = Float32Samples(GoldenSnapshotContract.samples(channel.samples)),
                        rawCanonicalSamples = Float32Samples(GoldenSnapshotContract.samples(channel.rawCanonicalSamples)),
                        dosesLeftOut = channel.dosesLeftOut,
                    )
                },
                milestones = emptyList(),
                sleepArc = t.sleepArc?.let { CoreGooseWire.Span(it.startEpochSec, it.endEpochSec) },
                caffeineActiveNowMg = t.caffeine.activeNowMg, caffeineAtBedtimeMg = t.caffeine.atBedtimeMg,
                momentumStreakDays = t.momentum.streakDays, momentumMetToday = t.momentum.metToday, momentumMetLast7 = t.momentum.metLast7,
                dueCheckIns = emptyList(), twinLevel = t.twin.level, twinLifetimeXp = t.twin.lifetimeXp,
                twinUnlockedGearMask = t.twin.unlockedGearMask, landmarkTiers = t.twin.landmarks.map { it.tier },
                doseMarks = t.doseMarks.map { CoreGooseWire.CoreTodaySnapshot.DoseMark(it.compoundId, it.takenAtEpochSec) },
                // A golden file holds the core's on-board rows, and no list beside them.
                onBoard = CoreGooseWire.OnBoardAnswer(s.substances.onBoard.map { it.compoundId }),
            ),
            doses = emptyList(), mealEpochsSec = emptyList(),
        )
    }

    /** The open doses of the file. It holds no vials for them and no phase, so the phase is that of its clock. */
    fun due(s: GoldenSnapshot): List<PkPendingScheduleItem> {
        val slots = s.today.dueCheckIns.associateBy { it.slotKey }
        return s.today.dueGroups.flatMap { it.items }.map { item ->
            val slot = slots.getValue(item.slotKey)
            PkPendingScheduleItem(
                scheduleId = item.scheduleId, slotKey = item.slotKey, compoundId = item.compoundId, compoundName = item.compoundName,
                doseQuantity = DoseQuantity(item.amount, DoseUnit.valueOf(item.unit.name)), scheduledEpochSec = slot.scheduledEpochSec,
                stepIndex = slot.stepIndex, stepLabel = item.stepLabel, route = Route.valueOf(item.route.name),
                formulation = Formulation.valueOf(item.formulation.name),
                halfLifeHours = 0.0, phase = DueRows.phaseWithoutCore(slot.scheduledEpochSec, s.today.nowEpochSec), site = item.recommendedSite,
            )
        }
    }

    fun snapshot(s: GoldenSnapshot): GooseTodaySnapshot {
        val day = LocalDate.parse(s.biologicalDay)
        val metrics = s.today.metrics
        val due = due(s)
        val waiting = due.count { it.phase == CoreBiohack.DueSlotPhase.COMING_UP }
        return ofDay(
            day, ZoneId.of(s.timeZoneId),
            CoreRead.Day(
                day = s.biologicalDay, charge = metrics.recoveryPct,
                // The store keeps strain as 0 to 100.
                effort = metrics.dayStrain?.let { it / GooseLogic.EFFORT_TO_WHOOP_FACTOR },
                rest = null, sleepMinutes = metrics.sleepMinutes, deepMinutes = null, remMinutes = null, lightMinutes = null, efficiency = null,
                restingHr = metrics.restingHrBpm?.toInt(), hrv = metrics.hrvMs, respRate = metrics.respRateBpm, spo2 = metrics.spo2Pct,
                skinTempDev = metrics.skinTempDevC, steps = null,
            ),
        ).copy(
            bedtimeEpochSec = s.today.bedtimeEpochSec, pendingSchedules = due, dueCounts = DueCounts(due = due.size - waiting, comingUp = waiting),
            todayCore = core(s), calibrationStatus = GooseCalibrationStatus(s.calibration.currentNights),
        )
    }

    /** A day with its readings and nothing logged. */
    fun ofDay(date: LocalDate, zone: ZoneId, day: CoreRead.Day?) = GooseTodaySnapshot(
        datasetKey = DatasetKey("golden", "today", date.toString(), zone.id, 1L), date = date, day = day,
        baselines = emptyMap(), hrPoints = emptyList(), journalCount = 0, provenance = null, chargeProvenance = null,
    )

    fun model(s: GoldenSnapshot, read: GooseTodaySnapshot = snapshot(s)): TodayUiModel =
        model(read, ZoneId.of(s.timeZoneId), s.today.nowEpochSec, s.calibration.currentNights)

    /** The page of one day that was read, with no shell and no store behind it. */
    fun model(snapshot: GooseTodaySnapshot, zone: ZoneId, now: Long, storedDays: Int) = TodayUiModel(
        selectedDate = snapshot.date, today = snapshot.date, isSample = true, zone = zone, nowEpochSec = now, snapshot = snapshot, day = snapshot.day,
        recoveryState = RecoveryUiState.Loading, dayWorkouts = emptyList(), daysCount = storedDays,
        vitalsModel = GooseDeviationRadarMath.evaluate(snapshot.date, emptyList(), temp = TemperatureUnit.CELSIUS),
        strapChrome = StrapStatusChrome(paired = false),
    )

    /** What the rows and the dial are made from. */
    fun facts(s: GoldenSnapshot, read: GooseTodaySnapshot? = snapshot(s), failed: Boolean = false, reads: TodayReads = TodayReads()) =
        TodayFacts(read, failed = failed, isToday = true, storedDays = s.calibration.currentNights, reads = reads)
}
