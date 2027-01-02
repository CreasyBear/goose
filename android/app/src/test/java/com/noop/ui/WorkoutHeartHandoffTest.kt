package com.noop.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.noop.TestBleApplication
import com.noop.analytics.WorkoutSport
import com.noop.ble.LiveCoreStandIn
import com.noop.ble.waitUntil
import com.noop.core.CoreRecord
import com.noop.core.HeartArrival
import com.noop.domain.GooseSessionClocks
import com.noop.protocol.StandardHrContact.SUPPORTED_DETECTED
import com.noop.protocol.StandardHrContact.SUPPORTED_NOT_DETECTED
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestBleApplication::class)
@LooperMode(LooperMode.Mode.PAUSED)
class WorkoutHeartHandoffTest {
    @get:Rule val models = ViewModelStoreRule()
    private val previous = CoreRecord.callSeam
    private val live = LiveCoreStandIn()
    private val checkpoints = CopyOnWriteArrayList<JSONObject>()
    private val contactChecks = CopyOnWriteArrayList<Long>()
    private val entered = CountDownLatch(1)
    private val release = CountDownLatch(1)
    private val start = 1_766_530_000_000L

    @After fun stop() {
        release.countDown()
        models.clearAll()
        CoreRecord.callSeam = previous
    }

    private fun running(blockGap: Boolean = false): AppViewModel {
        CoreRecord.callSeam = { op, args ->
            when (op) {
                "workout.readRunning" -> "null"
                "workout.saveRunning" -> { checkpoints += JSONObject(args); "{}" }
                "workout.finish" -> """{"error":"askShort","seconds":10}"""
                "live.read" -> {
                    val query = JSONObject(args)
                    val row = query.getJSONArray("readings").getJSONObject(0)
                    val at = row.getDouble("at")
                    val gap = query.getDouble("now") != at
                    if (!gap) contactChecks += Math.round(at * 1_000)
                    if (gap == blockGap) {
                        entered.countDown()
                        check(release.await(10, TimeUnit.SECONDS))
                    }
                    if (row.optString("contact") == SUPPORTED_NOT_DETECTED.storageValue) "{}" else live.answer(op, args)
                }
                else -> null
            }
        }
        val vm = ViewModelProvider(models.newStore(), object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                AppViewModel(RuntimeEnvironment.getApplication()) as T
        })[AppViewModel::class.java]
        vm.ble.assembly.projection._state.value = vm.ble.state.value.copy(connected = true)
        vm._activeWorkout.value = AppViewModel.ActiveWorkout(start, WorkoutSport.all.first(), false, deviceId = vm.deviceId)
        waitUntil("a subscribed heart consumer") { vm.ble.assembly.projection._heartArrivals.subscriptionCount.value > 0 }
        return vm
    }

    @Test fun flowingCollectorCheckpointsEverySecond() = checkpoint(stall = false)
    @Test fun stalledCollectorCheckpointsEverySecond() = checkpoint(stall = true)

    private fun AppViewModel.emit(ms: Long, bpm: Int, contact: Boolean = true, worn: Boolean = true) {
        val arrival = HeartArrival(bpm, emptyList(), start + ms, worn,
            if (contact) SUPPORTED_DETECTED else SUPPORTED_NOT_DETECTED)
        assertTrue(ble.assembly.projection._heartArrivals.tryEmit(arrival))
    }

    private fun stalled(): AppViewModel = running().also {
        it.emit(0, 90)
        waitUntil("blocked contact check") { entered.count == 0L }
    }

    @Test fun pauseAtReceiptExcludesOnlyThePausedSecond() {
        val vm = stalled()
        val w = requireNotNull(vm.activeWorkout.value)
        vm._activeWorkout.value = w.copy(pauses = listOf(AppViewModel.WorkoutPause(start + 1_000)))
        vm.emit(1_000, 90)
        vm._activeWorkout.value = w.copy(pauses = listOf(AppViewModel.WorkoutPause(start + 1_000, start + 2_000)))
        vm.emit(2_000, 90)
        release.countDown()
        waitUntil("resumed") { vm.activeWorkout.value?.samples?.lastOrNull()?.recvMs == start + 2_000 }
        assertEquals(listOf(start, start + 2_000), vm.activeWorkout.value!!.samples.map { it.recvMs })
    }

    @Test fun oldPacketsCannotSeedAReplacementWorkoutEvenAtTheSameStartTime() {
        val vm = stalled()
        vm.emit(1_000, 91)
        vm._activeWorkout.value = AppViewModel.ActiveWorkout(start, WorkoutSport.all.first(), false, deviceId = vm.deviceId)
        vm.emit(2_000, 130)
        release.countDown()
        waitUntil("new recording") { vm.activeWorkout.value?.samples?.lastOrNull()?.recvMs == start + 2_000 }
        assertEquals(130, vm.activeWorkout.value!!.samples.single().bpm)
    }

    @Test fun aReplacementRecordingStartsWithItsOwnMedianOnTheSameLink() {
        release.countDown()
        val vm = running()
        vm.emit(0, 150)
        waitUntil("first recording") { vm.activeWorkout.value?.samples?.size == 1 }
        vm._activeWorkout.value = AppViewModel.ActiveWorkout(start, WorkoutSport.all.first(), false, deviceId = vm.deviceId)
        vm.emit(1_000, 80)
        waitUntil("replacement recording") { vm.activeWorkout.value?.samples?.size == 1 }
        assertEquals(80, vm.activeWorkout.value!!.samples.single().bpm)
    }

    @Test fun endedLinkCannotEnterTheNextMedian() {
        val vm = stalled()
        vm.emit(1_000, 101)
        vm.lastZone = 4
        vm.ble.assembly.projection.endHeart()
        vm.emit(2_000, 120)
        release.countDown()
        waitUntil("next link") { vm.activeWorkout.value?.samples?.lastOrNull()?.recvMs == start + 2_000 }
        // The recording spans both links. Only the new link belongs to the live window.
        val samples = vm.activeWorkout.value!!.samples
        assertEquals(listOf(start, start + 1_000, start + 2_000), samples.map { it.recvMs })
        assertEquals(listOf(90, 101, 120), samples.map { it.bpm })
        assertEquals(listOf(120), vm.hrWindow.toList())
        assertEquals(start + 2_000, vm.heartReadings.last()?.atMs)
        assertEquals(120, vm.heartReadings.last()?.bpm)
        assertEquals(-1, vm.lastZone)
    }

    @Test fun beatsWithoutARateDoNotSplitTheRecordingMedian() {
        val vm = stalled()
        val beats = HeartArrival(null, listOf(700), start + 500, true, SUPPORTED_DETECTED)
        assertTrue(vm.ble.assembly.projection._heartArrivals.tryEmit(beats))
        vm.emit(1_000, 72)
        release.countDown()
        waitUntil("second rate") { vm.activeWorkout.value?.samples?.lastOrNull()?.recvMs == start + 1_000 }
        assertEquals(listOf(90, 90), vm.activeWorkout.value!!.samples.map { it.bpm })
        assertEquals(listOf(90, 72), vm.hrWindow.toList())
    }

    @Test fun differentWorkoutOwnerCannotTakeTheInFlightOrLaterReadings() {
        val vm = stalled()
        vm._activeWorkout.value = vm.activeWorkout.value!!.copy(deviceId = "other-strap")
        vm.emit(1_000, 100)
        vm.emit(2_000, 101)
        release.countDown()
        waitUntil("display continues for the live strap") { vm.heartReadings.last()?.atMs == start + 2_000 }
        assertTrue(vm.activeWorkout.value!!.samples.isEmpty())
    }

    @Test fun boundedBacklogCountsRefusalsWithoutEvictingAcceptedSeconds() {
        val vm = running()
        val inbox = WorkoutHeartInbox(limit = 2)
        val source = Any()
        repeat(100) {
            inbox.offer(vm, HeartArrival(90, emptyList(), start + it * 1_000L, true, SUPPORTED_DETECTED), source)
        }
        val packets = generateSequence { inbox.next() }.toList()
        assertEquals(98L, inbox.takeLossCount())
        assertEquals(listOf(start, start + 1_000), packets.filter { it.recording != null }.map { it.arrival.atMs })
        packets.forEach(inbox::processed)
        inbox.offer(vm, HeartArrival(91, emptyList(), start + 100_000, true, SUPPORTED_DETECTED), source)
        assertNotNull(inbox.next()!!.recording)
    }

    @Test fun contactAndMedianStillApplyOncePerSecond() {
        val vm = stalled()
        vm.emit(500, 120)
        vm.emit(1_000, 110)
        vm.emit(2_000, 130, contact = false)
        vm.emit(3_000, 140, worn = false)
        vm.emit(4_000, 100)
        release.countDown()
        waitUntil("last eligible rate") { vm.activeWorkout.value?.samples?.lastOrNull()?.recvMs == start + 4_000 }
        val samples = vm.activeWorkout.value!!.samples
        assertEquals(listOf(start, start + 1_000, start + 4_000), samples.map { it.recvMs })
        assertEquals(listOf(90, 110, 100), samples.map { it.bpm })
    }

    @Test fun finishWaitsForAdmittedReadingsAndRejectsLaterOnes() {
        val vm = stalled()
        vm.emit(1_000, 96)
        val held = requireNotNull(vm.activeWorkout.value)
        vm._activeWorkout.value = held.copy(endedAtMs = start + 2_000)
        assertTrue(vm.endWorkout())
        vm.emit(3_000, 120)
        assertTrue(checkpoints.isEmpty())
        release.countDown()
        waitUntil("finish answer") { vm.endNotice.value != null }
        val saved = checkpoints.single().getJSONArray("readings")
        assertEquals(listOf(start, start + 1_000),
            List(saved.length()) { Math.round(saved.getJSONObject(it).getDouble("at") * 1_000) })
    }

    private fun AppViewModel.disconnectAndFinish(): List<Pair<Long, Int>> {
        val projection = ble.assembly.projection
        projection.endHeart()
        projection._state.value = projection._state.value.linkEnded()
        val owner = requireNotNull(activeWorkout.value).deviceId
        val clock = GooseSessionClocks.fixed(Instant.ofEpochMilli(start + 5_000))
        assertTrue(GooseSessionClocks.withScoped(clock) { endWorkout() })
        assertTrue(checkpoints.isEmpty())
        release.countDown()
        waitUntil("Finish after link teardown") { endNotice.value != null }
        assertNull(heartReadings.last())
        assertTrue(hrWindow.isEmpty())
        val request = checkpoints.single()
        assertEquals(owner, request.getString("deviceId"))
        val rows = request.getJSONArray("readings")
        return List(rows.length()) { i ->
            val row = rows.getJSONObject(i)
            Math.round(row.getDouble("at") * 1_000) to row.getInt("bpm")
        }
    }

    @Test fun disconnectDuringContactKeepsAdmittedAndQueuedSecondsThroughFinish() {
        val vm = stalled()
        vm.emit(1_000, 101)
        vm.emit(2_000, 114)
        vm.emit(3_000, 150, contact = false)
        vm.emit(4_000, 160, worn = false)
        assertEquals(listOf(start to 90, start + 1_000 to 101, start + 2_000 to 101), vm.disconnectAndFinish())
        assertEquals(List(5) { start + it * 1_000L }, contactChecks)
    }

    @Test fun disconnectDuringGapCheckPreservesTheOriginalLinkMedianAtFinish() {
        val vm = running(blockGap = true)
        vm.emit(0, 90)
        waitUntil("first accepted sample") { vm.activeWorkout.value?.samples?.size == 1 }
        vm.emit(1_000, 74)
        waitUntil("blocked continuity check") { entered.count == 0L }
        vm.emit(2_000, 114)
        assertEquals(listOf(start to 90, start + 1_000 to 90, start + 2_000 to 90), vm.disconnectAndFinish())
    }

    @Test fun disconnectCannotTransferPendingSecondsToAnotherWorkoutOwner() {
        val vm = stalled()
        vm.emit(1_000, 101)
        vm._activeWorkout.value = vm.activeWorkout.value!!.copy(deviceId = "other-strap")
        assertTrue(vm.disconnectAndFinish().isEmpty())
    }

    @Test fun disconnectCannotTransferPendingSecondsToAnotherRecording() {
        val vm = stalled()
        vm.emit(1_000, 101)
        vm._activeWorkout.value = AppViewModel.ActiveWorkout(start, WorkoutSport.all.first(), false, deviceId = vm.deviceId)
        assertTrue(vm.disconnectAndFinish().isEmpty())
    }

    private fun checkpoint(stall: Boolean) {
        if (!stall) release.countDown()
        val vm = running()
        val seconds = (0..65).map { start + it * 1_000L }
        for ((index, at) in seconds.withIndex()) {
            // Supply virtual packet times at the projection's actual emission point. The raw store is separate.
            val packet = HeartArrival(90, emptyList(), at, true, SUPPORTED_DETECTED)
            assertTrue(vm.ble.assembly.projection._heartArrivals.tryEmit(packet))
            if (stall && index == 0) waitUntil("first live check in flight") { entered.count == 0L }
            if (!stall) waitUntil("sample $index") { vm.activeWorkout.value?.samples?.lastOrNull()?.recvMs == at }
        }
        release.countDown()
        waitUntil("the last arrival") { vm.activeWorkout.value?.samples?.lastOrNull()?.recvMs == seconds.last() }
        val workout = requireNotNull(vm.activeWorkout.value)
        assertNull(runBlocking { vm.keepRunningWorkout(workout) })
        val saved = checkpoints.single().getJSONArray("readings")
        val times = List(saved.length()) { Math.round(saved.getJSONObject(it).getDouble("at") * 1_000) }
        assertEquals("workout.saveRunning", seconds, times)
        assertEquals(seconds, workout.samples.map { it.recvMs })
        assertEquals(List(seconds.size) { 90 }, List(saved.length()) { saved.getJSONObject(it).getInt("bpm") })
    }
}
