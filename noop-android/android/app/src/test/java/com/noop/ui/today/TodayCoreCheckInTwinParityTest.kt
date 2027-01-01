package com.noop.ui.today

import android.app.Application
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.TitrationStep
import com.noop.biohack.twin.ActivityUnlockLedger
import com.noop.biohack.twin.ArchiveWorkoutInput
import com.noop.core.CoreGooseWire
import com.noop.ui.biohack.createDoseEventForSpec
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * R6-02c-2, D48-1: Today takes its due check-ins and the twin's gear from Swift `goose.todayCore`.
 *
 * Scenario C (`today_core_C_*`) sends active schedules (daily, weekly, titrated, one inactive), doses that confirm slots by
 * `externalRefId` and by `scheduleId` proximity, Momentum days and a ten-day twin archive. The output is the real Swift
 * `CoreTodaySnapshot(TodaySnapshot.build(_:))` answer from the archived `Packages/GooseAppState`. The tests check that
 * Swift's due check-ins reach the rows through [TodayCoreStream.pendingSchedules] (Sample Mode's due list) as they are, for
 * the app has no slot rule of its own to compare them with, and that Swift's ledger (level, XP, gear) equals
 * `ActivityUnlockLedger` on the same rows.
 *
 * Regenerate after a deliberate scenario change: `GOOSE_WRITE_TODAY_CORE_INPUTS=1`, run this class, then answer each
 * input with the `GooseAppState` build on the host.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TodayCoreCheckInTwinParityTest {

    private companion object {
        val ZONE: ZoneId = ZoneId.of("UTC")
        val DAY: LocalDate = LocalDate.of(2026, 12, 1)
        fun at(d: LocalDate, h: Int, m: Int = 0) = d.atTime(h, m).atZone(ZONE).toEpochSecond()
        val NOW = at(DAY, 10)

        fun step(i: Int, spec: PkCompoundSpec, amount: Double, hours: Double, days: Int, label: String = "") =
            TitrationStep(i, DoseQuantity(amount, spec.defaultDose.unit), hours, days, label)

        fun sched(id: String, spec: PkCompoundSpec, start: Long, vararg steps: TitrationStep, active: Boolean = true) =
            DoseSchedule(id, spec.id, start, active, steps.toList(), spec.defaultRoute, spec.defaultFormulation)

        val SCHEDULES = listOf(
            sched("caf-am", ClinicalCatalog.CAFFEINE, at(LocalDate.of(2026, 11, 20), 8), step(0, ClinicalCatalog.CAFFEINE, 100.0, 24.0, 90)),
            sched("mel-pm", ClinicalCatalog.MELATONIN_IR, at(LocalDate.of(2026, 11, 1), 22), step(0, ClinicalCatalog.MELATONIN_IR, 1.0, 24.0, 90)),
            sched("sema-wk", ClinicalCatalog.SEMAGLUTIDE_SC, at(LocalDate.of(2026, 11, 24), 9), step(0, ClinicalCatalog.SEMAGLUTIDE_SC, 0.5, 168.0, 120)),
            sched("tirz-wk", ClinicalCatalog.TIRZEPATIDE_SC, at(LocalDate.of(2026, 11, 17), 10), step(0, ClinicalCatalog.TIRZEPATIDE_SC, 5.0, 168.0, 120)),
            sched("thea-off", ClinicalCatalog.L_THEANINE, at(LocalDate.of(2026, 11, 1), 9), step(0, ClinicalCatalog.L_THEANINE, 200.0, 24.0, 90), active = false),
            sched(
                "caf-titrate", ClinicalCatalog.CAFFEINE, at(LocalDate.of(2026, 11, 29), 7),
                step(0, ClinicalCatalog.CAFFEINE, 50.0, 24.0, 2, "Start"), step(1, ClinicalCatalog.CAFFEINE, 75.0, 24.0, 30, "Week 2"),
            ),
        )

        /** Melatonin's slot confirmed early by its key; tirzepatide's weekly slot logged 14 h before its tick. */
        val DOSES = listOf(
            createDoseEventForSpec("caf-y", ClinicalCatalog.CAFFEINE, DoseQuantity(100.0, DoseUnit.MG), at(DAY.minusDays(1), 8), scheduleId = "caf-am"),
            createDoseEventForSpec("mel-key", ClinicalCatalog.MELATONIN_IR, DoseQuantity(1.0, DoseUnit.MG), at(DAY, 9)).copy(externalRefId = "sched:mel-pm:2026-12-01", scheduleId = "mel-pm"),
            createDoseEventForSpec("tirz-near", ClinicalCatalog.TIRZEPATIDE_SC, DoseQuantity(5.0, DoseUnit.MG), at(DAY.minusDays(1), 20), scheduleId = "tirz-wk"),
            createDoseEventForSpec("sema-prev", ClinicalCatalog.SEMAGLUTIDE_SC, DoseQuantity(0.5, DoseUnit.MG), at(LocalDate.of(2026, 11, 24), 9), scheduleId = "sema-wk"),
        )

        val MOMENTUM = (0 until 7).map { k -> CoreGooseWire.MomentumDay(DAY.minusDays(6L - k).toString(), k in 2..5) }

        /** Ten days of the twin ledger: worn nights, verified sleep, a rest-mode day, PK days, one off-wrist day. */
        val ARCHIVE = (0 until 10).map { k ->
            val d = DAY.minusDays(9L - k).toString()
            if (k == 4) CoreGooseWire.ArchiveDay(d, wristValid = false)
            else CoreGooseWire.ArchiveDay(
                dayIso = d, wristValid = true, hrvMs = 50.0 + k, restingHrBpm = 55 - k % 3, sleepMinutes = 400.0 + 10 * k,
                sleepHrCoverage = 0.9, dayStrain = if (k == 6) 4.0 else 10.0 + k, restModeHonored = k == 6,
                bedtimeCaffeineMg = if (k % 2 == 0) 5.0 else 40.0, hasConfirmedPkDose = k % 3 == 0,
            )
        }

        val FIXTURES = File("src/test/resources/goose_core")

        fun inputs() = TodayCoreStream.buildInputs(
            day = DAY, nowEpochSec = NOW, plannedBedtimeEpochSec = null,
            doses = DOSES.map { it.toPkDoseInput() },
            externalRefIds = DOSES.mapNotNull { d -> d.externalRefId?.let { d.id to it } }.toMap(),
            mealEpochsSec = listOf(at(DAY, 7, 30)), schedules = SCHEDULES.filter { it.active }, mainNight = null, nadirEpochSec = null,
            zone = CoreGooseWire.ZoneRecord.UTC, momentumDays = MOMENTUM, archive = ARCHIVE,
        )
    }

    private fun fixture(name: String): JSONObject =
        JSONObject(checkNotNull(javaClass.classLoader?.getResourceAsStream("goose_core/$name")) { "missing $name" }.use {
            it.readBytes().toString(Charsets.UTF_8)
        })

    /** Key-order-free form of a JSON value (org.json's key order differs between the JVM and Robolectric builds). */
    private fun canonical(v: Any?): Any? = when (v) {
        is JSONObject -> v.keys().asSequence().toSortedSet().associateWith { canonical(v.get(it)) }
        is org.json.JSONArray -> List(v.length()) { canonical(v.get(it)) }
        is Number -> v.toDouble()
        else -> v
    }

    private fun core() = CoreGooseWire.decodeCoreToday(fixture("today_core_C_output.json"))

    @Test
    fun inputBuilderStillProducesThePinnedArguments() {
        if (System.getenv("GOOSE_WRITE_TODAY_CORE_INPUTS") == "1") {
            FIXTURES.mkdirs()
            File(FIXTURES, "today_core_C_input.json").writeText(CoreGooseWire.encode(inputs()).toString(2) + "\n")
        }
        val pinned = fixture("today_core_C_input.json")
        assertEquals("arguments drifted from the pinned input", canonical(pinned), canonical(CoreGooseWire.encode(inputs())))
        assertEquals(inputs(), CoreGooseWire.decodeTodayInputs(pinned))
        assertTrue(inputs().schedules.isNotEmpty() && inputs().momentumDays.isNotEmpty() && inputs().archive.size == 10)
    }

    @Test
    fun swiftDueCheckInsReachTheRowsAsTheyAre() {
        val swift = TodayCoreStream.pendingSchedules(core(), SCHEDULES.filter { it.active }, ClinicalCatalog.ALL)
        // Exact slot keys confirm a dose. A nearby dose without the key leaves the slot due.
        assertEquals(listOf("caf-am", "caf-titrate", "sema-wk", "tirz-wk"), swift!!.map { it.scheduleId }.sorted())
        assertEquals("Week 2", swift.single { it.scheduleId == "caf-titrate" }.stepLabel)
        // A slot naming a schedule that was not sent gives no list at all.
        assertNull(TodayCoreStream.pendingSchedules(core(), SCHEDULES.filter { it.id != "sema-wk" }, ClinicalCatalog.ALL))
    }

    @Test
    fun swiftTwinLedgerEqualsTheKotlinLedger() {
        val c = core()
        val kotlin = ActivityUnlockLedger.evaluate(ARCHIVE.map(TodayCoreStream::archiveRecordOf).sortedBy { it.civilDateIso })
        assertEquals(kotlin.level, c.twinLevel)
        assertEquals(kotlin.lifetimeXp, c.twinLifetimeXp)
        assertEquals(kotlin.unlockedGearMask, c.twinUnlockedGearMask)
        assertTrue("the archive earns XP", c.twinLifetimeXp > 0)
        // Momentum: met on 11-27..11-30, not yet today, so the streak ends yesterday.
        assertEquals(false, c.momentumMetToday)
        assertEquals(4, c.momentumStreakDays)
        assertEquals(4, c.momentumMetLast7)
    }

    @Test
    fun todayGearTakesSwiftOnlyForTheRowItWasSent() {
        val row = TodayCoreStream.archiveRecordOf(ARCHIVE.last()).copy(chargePct = 71.0)
        val base = TodayCoreBase(core(), emptyList(), emptyList(), archive = listOf(TodayCoreStream.archiveDayOf(row)))
        val kotlinMask = ActivityUnlockLedger.evaluate(listOf(row)).unlockedGearMask
        assertNotEquals("the control needs the two answers to differ", kotlinMask, core().twinUnlockedGearMask)
        assertEquals(core().twinUnlockedGearMask, TodayCoreStream.todayGearMask(row, base))
        // Workouts never cross the wire, a different row is a different question, and no snapshot is no Swift: Kotlin.
        val workout = ArchiveWorkoutInput("Running", "strap", NOW - 3_600, NOW, 3_600.0)
        assertEquals(ActivityUnlockLedger.evaluate(listOf(row.copy(workouts = listOf(workout)))).unlockedGearMask,
            TodayCoreStream.todayGearMask(row.copy(workouts = listOf(workout)), base))
        assertEquals(ActivityUnlockLedger.evaluate(listOf(row.copy(sleepMinutes = 1.0))).unlockedGearMask,
            TodayCoreStream.todayGearMask(row.copy(sleepMinutes = 1.0), base))
        assertEquals(kotlinMask, TodayCoreStream.todayGearMask(row, null))
    }
}
