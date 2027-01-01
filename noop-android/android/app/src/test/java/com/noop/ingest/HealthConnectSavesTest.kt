package com.noop.ingest

import android.app.Application
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.HeartRateVariabilityRmssdRecord
import androidx.health.connect.client.records.NutritionRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.RespiratoryRateRecord
import androidx.health.connect.client.records.RestingHeartRateRecord
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.Vo2MaxRecord
import com.noop.data.DailyMetric
import com.noop.data.WorkoutRow
import com.noop.ingest.HealthConnectGroup.Meals
import com.noop.ingest.HealthConnectGroup.Recovery
import com.noop.ingest.HealthConnectGroup.Sleep
import com.noop.ingest.HealthConnectGroup.Vo2Max
import com.noop.ingest.HealthConnectGroup.Workouts
import com.noop.ui.device.healthConnectDetail
import com.noop.ui.device.healthConnectProblem
import java.time.ZoneId
import kotlin.reflect.KClass
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** One answer to what goes out to Health Connect, for the page and for the writers, and what the page says from it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class HealthConnectSavesTest {

    /** Each kind of record that a writer inserts by itself, and the group a page names it by. */
    private val alone: List<Pair<KClass<out Record>, HealthConnectGroup>> = listOf(
        RestingHeartRateRecord::class to Recovery, HeartRateVariabilityRmssdRecord::class to Recovery,
        RespiratoryRateRecord::class to Recovery, HeartRateRecord::class to Recovery,
        SleepSessionRecord::class to Sleep, ExerciseSessionRecord::class to Workouts, Vo2MaxRecord::class to Vo2Max,
        NutritionRecord::class to Meals,
    )

    private fun permission(record: KClass<out Record>) = HealthPermission.getWritePermission(record)
    private fun allow(vararg records: KClass<out Record>) = records.map(::permission).toSet()
    private val everything = alone.map { permission(it.first) }.toSet() + permission(DistanceRecord::class)
    private val night = HealthConnectWriter.PERMISSIONS
    private val workout = HealthConnectWriter.EXERCISE_PERMISSIONS
    private val meals = FoodHealthConnect.WRITE

    /** Every set of permissions with every pair of switches. What goes out is what one insert of one kind can bring in. */
    @Test
    fun theAnswerIsRightForEveryMix() {
        val all = everything.toList()
        for (bits in 0 until (1 shl all.size)) {
            val allowed = all.filterIndexed { index, _ -> bits and (1 shl index) != 0 }.toSet()
            for (body in listOf(true, false)) for (food in listOf(true, false)) {
                val goes = alone.filter { (record, group) -> permission(record) in allowed && if (group == Meals) food else body }
                    .map { it.second }.distinct()
                val saves = HealthConnectSaves.of(body, food, allowed)
                assertEquals("body $body, meals $food, $allowed", goes, saves.going)
                assertEquals(goes.isNotEmpty(), saves.goesOut)
                // A switch that is on while something is held back says what, but for VO2 max.
                val held = body && !allowed.containsAll(night + workout) || food && !allowed.containsAll(meals)
                if (goes.isNotEmpty()) assertEquals(held, healthConnectProblem(saves, refused = false) != null)
            }
        }
    }

    private fun says(body: Boolean, food: Boolean, allowed: Set<String>?, refused: Boolean = false): Triple<Boolean, String, String?> {
        val saves = HealthConnectSaves.of(body, food, allowed)
        return Triple(saves.goesOut, healthConnectDetail(saves), healthConnectProblem(saves, refused))
    }

    private val offers = "Recovery, sleep, workouts and logged meals"
    private val nothing = "Nothing is saved there. Health Connect does not allow it."
    private fun without(what: String) = "Not saved there: $what. Health Connect does not allow it."

    /** The table of the hand-over. */
    @Test
    fun theRowSaysWhatGoesOutAndWhatIsHeldBack() {
        // Both switched on.
        assertEquals(Triple(true, "Recovery, sleep, workouts, VO2 max and logged meals", null), says(true, true, everything))
        assertEquals(Triple(true, offers, null), says(true, true, night + workout + meals))
        assertEquals(Triple(true, "Recovery, sleep and workouts", without("logged meals")), says(true, true, night + workout))
        assertEquals(Triple(true, "Recovery and sleep", without("workouts and logged meals")), says(true, true, night))
        assertEquals(Triple(true, "Logged meals", without("recovery, sleep and workouts")), says(true, true, meals))
        assertEquals(Triple(false, offers, nothing), says(true, true, emptySet()))
        // The body alone.
        assertEquals(Triple(true, "Recovery, sleep and workouts", null), says(true, false, night + workout + meals))
        assertEquals(
            Triple(true, "Workouts", without("recovery, sleep and the distance of workouts")),
            says(true, false, allow(ExerciseSessionRecord::class)),
        )
        assertEquals(
            Triple(true, "Recovery", without("sleep, workouts and some of recovery")),
            says(true, false, allow(RestingHeartRateRecord::class)),
        )
        assertEquals(Triple(true, "VO2 max", without("recovery, sleep and workouts")), says(true, false, allow(Vo2MaxRecord::class)))
        assertEquals(Triple(false, offers, nothing), says(true, false, allow(DistanceRecord::class)))
        assertEquals(Triple(false, offers, nothing), says(true, false, meals))
        // The meals alone. Their setting is on from the start, so without a tap it is no reason for a line.
        assertEquals(Triple(true, "Logged meals", null), says(false, true, night + workout + meals))
        assertEquals(Triple(false, offers, null), says(false, true, night + workout))
        assertEquals(Triple(false, offers, null), says(false, true, emptySet()))
        // Neither, and what a refusal just now adds.
        assertEquals(Triple(false, offers, null), says(false, false, everything))
        assertEquals(Triple(false, offers, nothing), says(false, false, emptySet(), refused = true))
    }

    /** No answer is not a no. The next save asks again. */
    @Test
    fun withoutAnAnswerWhatIsSwitchedOnCanStillGoOut() {
        assertEquals(Triple(true, "Logged meals", null), says(false, true, null))
        assertEquals(HealthConnectShare.Unknown, HealthConnectSaves.of(false, true, null)[Meals])
        assertFalse(HealthConnectSaves.of(false, false, null).goesOut)
    }

    /** What the page counts on: a vital goes with its own kind, and needs its own permission. */
    @Test
    fun eachVitalIsInsertedWithItsOwnKind() {
        val day = DailyMetric(deviceId = "my-whoop-noop", day = "2026-11-28", restingHr = 46, avgHrv = 60.0, respRateBpm = 14.8)
        val days = listOf(day, day.copy(day = "2026-11-27"))
        val candidates = HealthConnectWriter.buildDailyVitalCandidates(days, emptyMap(), ZoneId.of("UTC"))
        val inserts = candidates.groupBy { it.metric }.values.map { of -> of.map { it.build(1)::class }.distinct() }
        assertEquals(3, inserts.size)
        for (kinds in inserts) assertTrue(permission(kinds.single()) in HealthConnectWriter.RECOVERY_PERMISSIONS)
    }

    /** A distance that is not allowed costs only the distance, and it never goes without its workout. */
    @Test
    fun aWorkoutGoesWithoutItsDistanceAndNeverTheOtherWayRound() {
        val row = WorkoutRow(
            deviceId = "my-whoop", startTs = 1_000L, endTs = 2_000L, sport = "Running", source = "manual", distanceM = 5_000.0,
        )
        val records = HealthConnectWriter.buildExerciseRecords(row, 56)
        fun insert(refused: KClass<out Record>?): Pair<List<KClass<out Record>>, WritebackResult> {
            val went = mutableListOf<KClass<out Record>>()
            val result = runBlocking {
                HealthConnectWriter.insertInOrder(records) {
                    if (it::class == refused) throw SecurityException()
                    went.add(it::class)
                }
            }
            return went to result
        }
        assertEquals(listOf(ExerciseSessionRecord::class, DistanceRecord::class) to WritebackResult(2, emptyList()), insert(null))

        val (session, held) = insert(DistanceRecord::class)
        assertEquals(listOf(ExerciseSessionRecord::class), session)
        assertEquals(1, held.written)
        assertEquals(listOf(WritebackFailure.PERMISSION_DENIED), held.failures)

        val (none, refused) = insert(ExerciseSessionRecord::class)
        assertTrue(none.isEmpty())
        assertEquals(0, refused.written)
        assertNull(refused.failures.singleOrNull { it != WritebackFailure.PERMISSION_DENIED })
    }
}
