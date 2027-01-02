package com.noop.ui.sleep

import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseMissing
import com.noop.core.CoreRead
import com.noop.core.NightRef
import com.noop.ui.designsystem.components.GooseNightStageKind
import com.noop.ui.designsystem.components.GooseShown
import com.noop.ui.recovery.RecoveryRead
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the page of a night says for what the core answers. The twin of the night's tests in `GooseSecondaryLoopTests.swift`. */
class SleepNightPageTest {
    private val date = LocalDate.of(2026, 12, 22)
    private val start = 1_797_000_000L

    private fun figures(
        day: LocalDate, asleep: Double, deep: Double?, rem: Double?, light: Double?, awake: Double?, heartRate: Int?, hrv: Double?, hours: Boolean = true,
        source: String = "computedFromStrap",
    ) = CoreRead.NightFigures(
        day.toString(), asleep, deep, rem, light, awake, heartRate, hrv,
        if (hours) CoreRead.LowestHeartRate(51.0, start + 15_900) else null, hours, source,
    )

    private val now = figures(date, 460.0, 84.0, 134.0, 242.0, 47.0, 53, 91.0)
    private val before = figures(date.minusDays(1), 432.0, 81.0, 118.0, 233.0, 36.0, 54, null)

    private fun night(minutes: Long, settled: Boolean = true, unstaged: Double = 0.0) = CoreRead.Night(
        start, start + minutes * 60, 0.907, 53, 91.0, false, emptyList(), dayIso = date.toString(), unstagedMinutes = unstaged, settled = settled,
    )

    private fun day(night: CoreRead.Night?, now: CoreRead.NightFigures?, before: CoreRead.NightFigures?, recorded: Int = 85) =
        SleepNightDay(date = date, night = CoreRead.NightOfDay(night, null, figures = now, figuresBefore = before), nightsRecorded = recorded)

    /** SLEEP-003 and 004: the stages and the time without one add up to the time in bed, and each share is of that. */
    @Test fun theStagesAddUpToTheTimeInBed() {
        val rows = SleepWords.stages(day(night(507), now, before), RecoveryRead.Done(SleepNightBefore())).associateBy { it.kind }
        assertEquals(GooseShown.Value(GooseFormatter.duration(84.0)), rows.getValue(GooseNightStageKind.Deep).shown)
        assertEquals("17% of night.", rows.getValue(GooseNightStageKind.Deep).note)
        assertEquals("48% of night.", rows.getValue(GooseNightStageKind.Light).note)
        assertEquals("9% of night.", rows.getValue(GooseNightStageKind.Awake).note)
    }

    /** SLEEP-007: a night that came as totals has its stages, no time awake, and no share of a time in bed that nobody knows. */
    @Test fun aNightStoredAsTotalsKeepsWhatItCameWith() {
        val totals = figures(date, 432.0, 81.0, 118.0, 233.0, null, 54, 86.0, hours = false, source = "healthImport")
        val shown = day(null, totals, null)
        val rows = SleepWords.stages(shown, RecoveryRead.Done(SleepNightBefore())).associateBy { it.kind }
        assertEquals(GooseShown.Value(GooseFormatter.duration(233.0)), rows.getValue(GooseNightStageKind.Light).shown)
        assertEquals("", rows.getValue(GooseNightStageKind.Light).note)
        assertEquals(GooseShown.Missing(GooseMissing.NotMeasured), rows.getValue(GooseNightStageKind.Awake).shown)
        assertEquals("Imported from WHOOP", SleepWords.source(shown))
        assertEquals(GooseShown.Value(GooseFormatter.duration(432.0)), SleepWords.asleep(shown))
    }

    /** SLEEP-009: a night that is still arriving has no figure anywhere on the page. */
    @Test fun aNightThatIsStillArrivingHasNoFigure() {
        val open = day(night(300, settled = false), now, before)
        assertEquals(GooseShown.Missing(GooseMissing.Settling), SleepWords.asleep(open))
        assertTrue(SleepWords.stages(open, RecoveryRead.Loading).all { it.shown == GooseShown.Missing(GooseMissing.Settling) })
        assertNull(open.asleepOn(date))
        assertEquals("Settling", SleepWords.whyNotCompared(open))
    }

    /** SLEEP-012 and 013: the night of the day before stands beside this one, and never an older one. */
    @Test fun aNightIsComparedWithTheNightOfTheDayBeforeOrSaysThatThereIsNone() {
        val rows = SleepWords.compared(day(night(507), now, before)).associateBy { it.name }
        assertEquals("This night 7h 40m, +28 min", rows.getValue("Time asleep").line)
        assertEquals("This night 53 bpm, −1 bpm", rows.getValue("Resting heart rate").line)
        assertEquals(GooseShown.Missing(GooseMissing.NotMeasured), rows.getValue("HRV").before)
        assertNull(rows.getValue("HRV").line)

        assertEquals("No night on the day before.", SleepWords.whyNotCompared(day(night(507), now, null)))
        assertEquals("1 night recorded. Compare needs 2.", SleepWords.whyNotCompared(day(night(507), now, null, recorded = 1)))
        assertTrue(SleepWords.compared(day(night(507), now, null)).isEmpty())
        assertEquals("No sleep found", SleepWords.whyNotCompared(day(null, null, before)))
    }

    /** SRC-1: watch and platform health nights keep their true provenance instead of being mislabeled as WHOOP imports. */
    @Test fun watchAndImportedNightsNameTheirTrueSource() {
        fun ref(owner: String, origin: String = "healthImport") = NightRef(
            ownerId = owner, startTs = start, endTs = start + 507 * 60, originKind = origin,
            logicalDay = date.toString(), groupStartTs = start, groupEndTs = start + 507 * 60,
        )
        fun nightWithRef(owner: String, origin: String = "healthImport", edited: Boolean = false) = CoreRead.Night(
            start, start + 507 * 60, 0.907, 53, 91.0, edited, emptyList(), nightRef = ref(owner, origin), dayIso = date.toString(),
        )

        // Watch sessions whose NightRef carries generic originKind="healthImport" must resolve from ownerId / figures.source.
        assertEquals(
            "From Apple Health",
            SleepWords.source(day(nightWithRef("apple-health"), figures(date, 460.0, 84.0, 134.0, 242.0, 47.0, 53, null, source = "healthImport"), null)),
        )
        assertEquals(
            "From Health Connect",
            SleepWords.source(day(nightWithRef("health-connect"), figures(date, 460.0, 84.0, 134.0, 242.0, 47.0, 53, 88.0, source = "healthImport"), null)),
        )
        // Totals-only watch nights without a Night session resolve from figures.source.
        assertEquals(
            "From Apple Health",
            SleepWords.source(day(null, figures(date, 432.0, 81.0, 118.0, 233.0, null, 54, null, hours = false, source = "apple-health"), null)),
        )
        assertEquals(
            "From Health Connect",
            SleepWords.source(day(null, figures(date, 432.0, 81.0, 118.0, 233.0, null, 54, 86.0, hours = false, source = "health-connect"), null)),
        )
        // WHOOP archive import, strap, user-edited, and manual nights each keep their own label.
        assertEquals(
            "Imported from WHOOP",
            SleepWords.source(day(nightWithRef("my-whoop"), figures(date, 460.0, 84.0, 134.0, 242.0, 47.0, 53, 91.0, source = "healthImport"), null)),
        )
        assertEquals(
            "From your strap",
            SleepWords.source(day(nightWithRef("whoop-1234-noop", origin = "computedFromStrap"), now, null)),
        )
        assertEquals(
            "Edited by you",
            SleepWords.source(day(nightWithRef("whoop-1234-noop", origin = "computedFromStrap", edited = true), now, null)),
        )
        assertEquals(
            "Added by you",
            SleepWords.source(day(nightWithRef("my-whoop", origin = "manual"), figures(date, 420.0, null, null, null, null, null, null, source = "manual"), null)),
        )
    }
}
