package com.noop.ui.goose

import com.noop.ui.presenter.canCacheBiohackLoad
import com.noop.ui.presenter.loadSnapshot
import com.noop.ui.presenter.rememberGooseSnapshot

import com.noop.data.GooseScreenSnapshotCache
import com.noop.data.GooseSnapshotKeyInputs
import com.noop.data.GooseSnapshotKeys


import com.noop.ui.trends.approxBytes
import android.app.Application
import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composition
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import com.noop.biohack.BiohackMutationSignal
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class GooseScreenSnapshotBindingTest {
    @Test fun mountedScreenKeepsPriorSnapshotUntilRevisionReloadCommits() = runTest {
        val cache = GooseScreenSnapshotCache()
        val inputs = GooseSnapshotKeyInputs("UTC", "test-reader", 1, 0, 0, 0)
        val initialKey = GooseSnapshotKeys.sleep(inputs, 100, 101, napDetectionOn = false)
        cache.put(initialKey, "prior snapshot", approxBytes = 64)
        var revision by mutableLongStateOf(initialKey.coreRevision)
        val reload = CompletableDeferred<String>()
        val displayed = mutableListOf<String>()
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext + clock)
        val composition = Composition(object : AbstractApplier<Unit>(Unit) {
            override fun insertTopDown(index: Int, instance: Unit) = Unit
            override fun insertBottomUp(index: Int, instance: Unit) = Unit
            override fun move(from: Int, to: Int, count: Int) = Unit
            override fun remove(index: Int, count: Int) = Unit
            override fun onClear() = Unit
        }, recomposer)
        val runner = launch(clock) { recomposer.runRecomposeAndApplyChanges() }
        fun frame() {
            Snapshot.sendApplyNotifications()
            runCurrent()
            clock.sendFrame(testScheduler.currentTime * 1_000_000)
            runCurrent()
        }
        try {
            composition.setContent {
                val key = initialKey.copy(coreRevision = revision)
                var snapshot by rememberGooseSnapshot<String>(cache, key)
                LaunchedEffect(key) {
                    snapshot = cache.loadSnapshot(key, approxBytes = { 64 }) { reload.await() }
                }
                val text = snapshot ?: "Loading"
                SideEffect { displayed.add(text) }
            }
            frame()
            assertEquals(listOf("prior snapshot"), displayed.distinct())

            revision++
            frame()
            assertEquals(listOf("prior snapshot"), displayed.distinct())

            reload.complete("fresh snapshot")
            runCurrent()
            frame()
            assertEquals(listOf("prior snapshot", "fresh snapshot"), displayed.distinct())
        } finally {
            composition.dispose()
            recomposer.cancel()
            runner.join()
        }
    }

    @Test fun biohackCommitDuringLoadRequiresAnotherPassBeforeCaching() {
        val startGeneration = BiohackMutationSignal.generation.value
        val inputs = GooseSnapshotKeyInputs("UTC", "test-reader", 1, startGeneration, 0, 0)
        val key = GooseSnapshotKeys.today(inputs, 100, 100, "")
        assertTrue(key.canCacheBiohackLoad(startGeneration))

        BiohackMutationSignal.noteCommitted()
        val newGeneration = BiohackMutationSignal.generation.value
        assertFalse(key.canCacheBiohackLoad(startGeneration))
        assertFalse(key.canCacheBiohackLoad(newGeneration))
        assertTrue(key.copy(biohackGeneration = newGeneration).canCacheBiohackLoad(newGeneration))
    }
}
